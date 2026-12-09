use std::{
    sync::{
        atomic::{AtomicU64, Ordering},
        mpsc::{self, Receiver, RecvTimeoutError, Sender},
        Arc, Mutex,
    },
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};

use crate::{
    chinese_script::normalize_candidate_script,
    cloud_pinyin::{lookup_cloud_pinyin, CloudTransport},
    llm_next_suggest::{AsyncSuggestions, LlmNextSuggester, Transport},
    protocol::{CandidateItem, KeyEventRequest, KeyReply},
};

use super::{CompositionToken, Pipeline};

struct CloudTask {
    token: CompositionToken,
    epoch: u64,
    due: Instant,
    provider: String,
    syllables: Vec<String>,
    delimited: bool,
}

pub struct Engine {
    pipeline: Arc<Mutex<Pipeline>>,
    cloud_epoch: Arc<AtomicU64>,
    cloud_queue: Option<Sender<Option<CloudTask>>>,
    cloud_worker: Option<JoinHandle<()>>,
    llm: Arc<LlmNextSuggester>,
    llm_worker: AsyncSuggestions,
    updates: Sender<KeyReply>,
}

impl Engine {
    pub fn new(
        pipeline: Pipeline,
        cloud: impl CloudTransport + Send + 'static,
        transport: impl Transport + 'static,
    ) -> (Self, Receiver<KeyReply>) {
        let pipeline = Arc::new(Mutex::new(pipeline));
        let cloud_epoch = Arc::new(AtomicU64::new(0));
        let (queue, tasks) = mpsc::channel();
        let (updates, receiver) = mpsc::channel();
        let cloud_worker = {
            let (pipeline, epoch, updates) =
                (pipeline.clone(), cloud_epoch.clone(), updates.clone());
            thread::spawn(move || run_cloud(&pipeline, &epoch, &tasks, &updates, &cloud))
        };
        let llm = Arc::new(LlmNextSuggester::new(transport));
        (
            Self {
                pipeline,
                cloud_epoch,
                cloud_queue: Some(queue),
                cloud_worker: Some(cloud_worker),
                llm_worker: AsyncSuggestions::new(llm.clone()),
                llm,
                updates,
            },
            receiver,
        )
    }

    #[cfg(windows)]
    pub fn winhttp(pipeline: Pipeline) -> (Self, Receiver<KeyReply>) {
        Self::new(pipeline, crate::winhttp::WinHttp, crate::winhttp::WinHttp)
    }

    pub fn handle_key(&mut self, request: &KeyEventRequest, now_ms: u64) -> KeyReply {
        let pipeline = self.pipeline.clone();
        let mut pipeline = pipeline.lock().unwrap();
        let previous = pipeline.composition_token();
        let reply = pipeline.handle_key(request, now_ms);
        let next = pipeline.composition_token();
        if previous != next {
            let epoch = self.cancel_workers();
            if let Some(token) = next {
                self.schedule(&pipeline, token, epoch);
            }
        }
        reply
    }

    pub fn reset(&mut self, ic: &str) {
        let pipeline = self.pipeline.clone();
        let mut pipeline = pipeline.lock().unwrap();
        if pipeline.active_ic == if ic.is_empty() { "default" } else { ic } {
            self.cancel_workers();
        }
        pipeline.reset(ic);
    }

    fn cancel_workers(&self) -> u64 {
        let epoch = self.cloud_epoch.fetch_add(1, Ordering::AcqRel) + 1;
        if let Some(queue) = &self.cloud_queue {
            let _ = queue.send(None);
        }
        self.llm_worker.cancel();
        epoch
    }

    fn schedule(&mut self, pipeline: &Pipeline, token: CompositionToken, epoch: u64) {
        let session = &pipeline.sessions[&token.ic];
        let input = &session.compose.expanded;
        if !token.raw.is_empty() {
            if pipeline.config.cloud_pinyin.enabled && pipeline.cloud_eligible(input) {
                let delimited = input.is_shuangpin
                    || token.raw.contains('\'')
                    || input
                        .syllables
                        .iter()
                        .skip(1)
                        .any(|syl| syl.starts_with(['a', 'o', 'e']));
                if let Some(queue) = &self.cloud_queue {
                    let _ = queue.send(Some(CloudTask {
                        token,
                        epoch,
                        due: Instant::now() + Duration::from_millis(180),
                        provider: pipeline.config.cloud_pinyin.provider.clone(),
                        syllables: input.syllables.clone(),
                        delimited,
                    }));
                }
            }
        } else if pipeline.config.llm_suggest.enabled {
            let context = session.context.effective(&pipeline.rolling_context, "");
            if context.is_empty() {
                return;
            }
            self.llm.update_config(pipeline.config.llm_suggest.clone());
            let (pipeline, updates) = (self.pipeline.clone(), self.updates.clone());
            self.llm_worker.request(
                context,
                token.generation,
                220,
                6,
                move |generation, words, latency| {
                    if words.is_empty() {
                        return;
                    }
                    let candidates = words
                        .into_iter()
                        .enumerate()
                        .map(|(i, text)| CandidateItem {
                            id: format!("llm_next_{generation}_{i}"),
                            text,
                            comment: "AI 续写".into(),
                            badge: "AI".into(),
                            score: 100.0 - i as f64,
                            ..Default::default()
                        })
                        .collect();
                    let mut pipeline = pipeline.lock().unwrap();
                    if let Some(reply) =
                        pipeline.publish_result(&token, "llm_next", candidates, latency)
                    {
                        let _ = updates.send(reply);
                    }
                },
            );
        }
    }
}

impl Drop for Engine {
    fn drop(&mut self) {
        self.cancel_workers();
        self.cloud_queue.take();
        if let Some(worker) = self.cloud_worker.take() {
            let _ = worker.join();
        }
    }
}

fn run_cloud(
    pipeline: &Mutex<Pipeline>,
    epoch: &AtomicU64,
    tasks: &Receiver<Option<CloudTask>>,
    updates: &Sender<KeyReply>,
    transport: &dyn CloudTransport,
) {
    let mut next = None;
    loop {
        let task: CloudTask = match next.take() {
            Some(task) => task,
            None => match tasks.recv() {
                Ok(Some(task)) => task,
                Ok(None) => continue,
                Err(_) => return,
            },
        };
        match tasks.recv_timeout(task.due.saturating_duration_since(Instant::now())) {
            Ok(replacement) => {
                next = replacement;
                continue;
            }
            Err(RecvTimeoutError::Disconnected) => return,
            Err(RecvTimeoutError::Timeout) => {}
        }
        let cancelled = || epoch.load(Ordering::Acquire) != task.epoch;
        let words = lookup_cloud_pinyin(
            transport,
            &cancelled,
            &task.provider,
            &task.syllables,
            task.delimited,
            |words| {
                let pipeline = pipeline.lock().unwrap();
                if cancelled() || pipeline.composition_token().as_ref() != Some(&task.token) {
                    words.clear();
                    return;
                }
                let compose = &pipeline.sessions[&task.token.ic].compose;
                let key = |item: &CandidateItem| {
                    (
                        item.text.clone(),
                        if item.consumed_syllables > 0 {
                            item.consumed_syllables
                        } else {
                            compose.expanded.syllables.len() as i32
                        },
                    )
                };
                let mut seen: std::collections::HashSet<_> = compose
                    .primary
                    .iter()
                    .filter(|item| item.source != "raw_fallback")
                    .chain(&compose.asynchronous)
                    .map(key)
                    .collect();
                words.retain_mut(|word| {
                    normalize_candidate_script(word, &pipeline.config.output_script);
                    seen.insert(key(word))
                });
            },
        );
        if words.is_empty() {
            continue;
        }
        let mut pipeline = pipeline.lock().unwrap();
        if cancelled() {
            continue;
        }
        let candidates = words
            .into_iter()
            .enumerate()
            .map(|(i, mut word)| {
                word.id = format!("cloud_{}_{i}", task.epoch);
                word
            })
            .collect();
        if let Some(reply) = pipeline.publish_async(&task.token, "cloud_pinyin", candidates) {
            let _ = updates.send(reply);
        }
    }
}
