use std::collections::VecDeque;
use std::sync::{
    atomic::{AtomicU64, Ordering},
    Arc, Condvar, Mutex,
};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use crate::common::ascii_whitespace;
use crate::config::LlmSuggestConfig;
use crate::llm_next_prompt::{build_chat_completions_body, parse_suggestions_from_completion};

pub use crate::llm_next_url::normalize_chat_completions_url;

pub struct HttpRequest {
    pub url: String,
    pub api_key: String,
    pub body_json: String,
    pub timeout_ms: i32,
}

#[derive(Default)]
pub struct HttpResponse {
    pub ok: bool,
    pub cancelled: bool,
    pub status_code: u16,
    pub body: Vec<u8>,
}

pub trait Transport: Send + Sync {
    fn post(&self, request: &HttpRequest, cancelled: &dyn Fn() -> bool) -> HttpResponse;
}

struct CacheEntry {
    key: String,
    suggestions: Vec<String>,
    stored_at_ms: i64,
}

#[derive(Default)]
struct State {
    config: LlmSuggestConfig,
    cache: VecDeque<CacheEntry>,
    consecutive_failures: u32,
    circuit_open_until_ms: i64,
}

pub struct LlmNextSuggester {
    state: Mutex<State>,
    transport: Box<dyn Transport>,
    now_ms: Box<dyn Fn() -> i64 + Send + Sync>,
    max_cache_entries: usize,
    cache_ttl_ms: i64,
    circuit_strikes: u32,
    circuit_cooldown_ms: i64,
}

impl LlmNextSuggester {
    pub fn new(transport: impl Transport + 'static) -> Self {
        let start = Instant::now();
        Self::with_limits(
            transport,
            move || start.elapsed().as_millis() as i64,
            128,
            600_000,
            2,
            120_000,
        )
    }

    pub fn with_limits(
        transport: impl Transport + 'static,
        now_ms: impl Fn() -> i64 + Send + Sync + 'static,
        max_cache_entries: usize,
        cache_ttl_ms: i64,
        circuit_strikes: u32,
        circuit_cooldown_ms: i64,
    ) -> Self {
        Self {
            state: Mutex::default(),
            transport: Box::new(transport),
            now_ms: Box::new(now_ms),
            max_cache_entries: max_cache_entries.max(1),
            cache_ttl_ms: cache_ttl_ms.max(1),
            circuit_strikes: circuit_strikes.max(1),
            circuit_cooldown_ms: circuit_cooldown_ms.max(1),
        }
    }

    pub fn update_config(&self, mut config: LlmSuggestConfig) {
        let defaults = LlmSuggestConfig::default();
        if config.base_url.is_empty() {
            config.base_url = defaults.base_url;
        }
        if config.model.is_empty() {
            config.model = defaults.model;
        }
        config.timeout_ms = config.timeout_ms.clamp(300, 15_000);
        self.state.lock().unwrap().config = config;
    }

    pub fn config(&self) -> LlmSuggestConfig {
        self.state.lock().unwrap().config.clone()
    }

    pub fn clear_cache(&self) {
        self.state.lock().unwrap().cache.clear();
    }

    pub fn reset_circuit_breaker(&self) {
        let mut state = self.state.lock().unwrap();
        state.consecutive_failures = 0;
        state.circuit_open_until_ms = 0;
    }

    pub fn is_circuit_open(&self) -> bool {
        self.state.lock().unwrap().circuit_open_until_ms > (self.now_ms)()
    }

    pub fn fetch(
        &self,
        rolling_context: &str,
        cancelled: &dyn Fn() -> bool,
        limit: usize,
    ) -> (Vec<String>, f64) {
        if limit == 0 || cancelled() {
            return (Vec::new(), 0.0);
        }
        let trimmed = rolling_context.trim_matches(ascii_whitespace);
        let start = trimmed.char_indices().rev().nth(79).map_or(0, |(i, _)| i);
        let context = &trimmed[start..];
        if context.is_empty() {
            return (Vec::new(), 0.0);
        }
        let (cfg, endpoint, cache_key) = {
            let mut state = self.state.lock().unwrap();
            let cfg = state.config.clone();
            let now = (self.now_ms)();
            if !cfg.enabled {
                return (Vec::new(), 0.0);
            }
            let Some(endpoint) = normalize_chat_completions_url(&cfg.base_url) else {
                return (Vec::new(), 0.0);
            };
            let model = cfg.model.trim_matches(ascii_whitespace);
            if model.is_empty() {
                return (Vec::new(), 0.0);
            }
            let key = format!("{endpoint}|{model}|{context}");
            if let Some(index) = state.cache.iter().position(|entry| entry.key == key) {
                let entry = state.cache.remove(index).unwrap();
                if now - entry.stored_at_ms < self.cache_ttl_ms {
                    let result = entry.suggestions.iter().take(limit).cloned().collect();
                    state.cache.push_front(entry);
                    return (result, 0.0);
                }
            }
            if state.circuit_open_until_ms > now {
                return (Vec::new(), 0.0);
            }
            state.circuit_open_until_ms = 0;
            (cfg, endpoint, key)
        };
        if cancelled() {
            return (Vec::new(), 0.0);
        }
        let api_key = cfg.api_key.trim_matches(ascii_whitespace);
        let api_key = if api_key.is_empty() {
            std::env::var("NEXIME_LLM_API_KEY")
                .unwrap_or_default()
                .trim_matches(ascii_whitespace)
                .to_owned()
        } else {
            api_key.to_owned()
        };
        let req = HttpRequest {
            url: endpoint,
            api_key,
            body_json: build_chat_completions_body(
                cfg.model.trim_matches(ascii_whitespace),
                context,
                true,
                false,
            )
            .to_string(),
            timeout_ms: cfg.timeout_ms,
        };
        let start = Instant::now();
        let mut response = self.transport.post(&req, cancelled);
        let latency = start.elapsed().as_secs_f64() * 1000.0;
        if response.cancelled || cancelled() {
            return (Vec::new(), latency);
        }
        if !response.ok || !(200..300).contains(&response.status_code) {
            let mut state = self.state.lock().unwrap();
            state.consecutive_failures += 1;
            if state.consecutive_failures >= self.circuit_strikes {
                state.circuit_open_until_ms = (self.now_ms)() + self.circuit_cooldown_ms;
                state.consecutive_failures = 0;
            }
            return (Vec::new(), latency);
        }
        response.body.truncate(262_144);
        let suggestions = parse_suggestions_from_completion(
            &String::from_utf8_lossy(&response.body),
            context,
            limit.max(6),
        );
        let mut state = self.state.lock().unwrap();
        state.consecutive_failures = 0;
        state.circuit_open_until_ms = 0;
        state.cache.retain(|entry| entry.key != cache_key);
        state.cache.push_front(CacheEntry {
            key: cache_key,
            suggestions: suggestions.clone(),
            stored_at_ms: (self.now_ms)(),
        });
        state.cache.truncate(self.max_cache_entries);
        (suggestions.into_iter().take(limit).collect(), latency)
    }
}

type Callback = Box<dyn FnOnce(u64, Vec<String>, f64) + Send>;

struct Task {
    context: String,
    generation: u64,
    epoch: u64,
    limit: usize,
    due: Instant,
    callback: Callback,
}

#[derive(Default)]
struct QueueState {
    pending: Option<Task>,
    stopped: bool,
}

#[derive(Default)]
struct Queue {
    state: Mutex<QueueState>,
    changed: Condvar,
    epoch: AtomicU64,
}

pub struct AsyncSuggestions {
    suggester: Arc<LlmNextSuggester>,
    queue: Arc<Queue>,
    worker: Option<JoinHandle<()>>,
}

impl AsyncSuggestions {
    pub fn new(suggester: Arc<LlmNextSuggester>) -> Self {
        Self {
            suggester,
            queue: Arc::default(),
            worker: None,
        }
    }

    pub fn request(
        &mut self,
        context: String,
        generation: u64,
        debounce_ms: i32,
        limit: usize,
        callback: impl FnOnce(u64, Vec<String>, f64) + Send + 'static,
    ) {
        let epoch = self.queue.epoch.fetch_add(1, Ordering::AcqRel) + 1;
        let mut state = self.queue.state.lock().unwrap();
        state.stopped = false;
        state.pending = Some(Task {
            context,
            generation,
            epoch,
            limit,
            due: Instant::now() + Duration::from_millis(debounce_ms.max(0) as u64),
            callback: Box::new(callback),
        });
        if self.worker.is_none() {
            let queue = Arc::clone(&self.queue);
            let suggester = Arc::clone(&self.suggester);
            self.worker = Some(thread::spawn(move || queue.run(&suggester)));
        }
        self.queue.changed.notify_one();
    }

    pub fn cancel(&self) {
        let mut state = self.queue.state.lock().unwrap();
        self.queue.epoch.fetch_add(1, Ordering::AcqRel);
        state.pending = None;
        self.queue.changed.notify_one();
    }

    pub fn shutdown(&mut self) {
        {
            let mut state = self.queue.state.lock().unwrap();
            self.queue.epoch.fetch_add(1, Ordering::AcqRel);
            state.stopped = true;
            state.pending = None;
            self.queue.changed.notify_all();
        }
        if let Some(worker) = self.worker.take() {
            let _ = worker.join();
        }
    }
}

impl Drop for AsyncSuggestions {
    fn drop(&mut self) {
        self.shutdown();
    }
}

impl Queue {
    fn run(&self, suggester: &LlmNextSuggester) {
        loop {
            let task = {
                let mut state = self.state.lock().unwrap();
                loop {
                    if state.stopped {
                        return;
                    }
                    if let Some(task) = &state.pending {
                        let remaining = task.due.saturating_duration_since(Instant::now());
                        if remaining.is_zero() {
                            break state.pending.take().unwrap();
                        }
                        (state, _) = self.changed.wait_timeout(state, remaining).unwrap();
                    } else {
                        state = self.changed.wait(state).unwrap();
                    }
                }
            };
            let cancelled = || self.epoch.load(Ordering::Acquire) != task.epoch;
            let (items, latency) = suggester.fetch(&task.context, &cancelled, task.limit);
            if !cancelled() {
                (task.callback)(task.generation, items, latency);
            }
        }
    }
}
