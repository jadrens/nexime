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
    inference::{Inference, PredictionRequest},
    llm_next_suggest::{AsyncSuggestions, LlmNextSuggester, Transport},
    protocol::{CandidateItem, KeyEventRequest, KeyReply},
    schemas::{get_schema, has_schema},
};
use serde_json::{json, Value};

use super::{CompositionToken, Pipeline};

struct CloudTask {
    token: CompositionToken,
    epoch: u64,
    due: Instant,
    provider: String,
    syllables: Vec<String>,
    delimited: bool,
}

struct InferenceTask {
    token: CompositionToken,
    epoch: u64,
    due: Instant,
    request: PredictionRequest,
    syllables: i32,
}

pub struct Engine {
    pipeline: Arc<Mutex<Pipeline>>,
    cloud_epoch: Arc<AtomicU64>,
    cloud_queue: Option<Sender<Option<CloudTask>>>,
    cloud_worker: Option<JoinHandle<()>>,
    inference_queue: Option<Sender<Option<InferenceTask>>>,
    inference_worker: Option<JoinHandle<()>>,
    llm: Arc<LlmNextSuggester>,
    llm_worker: AsyncSuggestions,
    updates: Sender<KeyReply>,
}

impl Engine {
    pub fn new(
        mut pipeline: Pipeline,
        cloud: impl CloudTransport + Send + 'static,
        transport: impl Transport + 'static,
    ) -> (Self, Receiver<KeyReply>) {
        pipeline.cloud_available = true;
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
                inference_queue: None,
                inference_worker: None,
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

    pub fn with_inference(mut self, mut inference: impl Inference + 'static) -> Self {
        self.cancel_workers();
        self.inference_queue.take();
        if let Some(worker) = self.inference_worker.take() {
            let _ = worker.join();
        }
        let (queue, tasks) = mpsc::channel();
        let (pipeline, epoch, updates) = (
            self.pipeline.clone(),
            self.cloud_epoch.clone(),
            self.updates.clone(),
        );
        self.inference_queue = Some(queue);
        self.inference_worker = Some(thread::spawn(move || {
            while let Some(task) = debounced_task(&tasks, |task: &InferenceTask| task.due) {
                let cancelled = || epoch.load(Ordering::Acquire) != task.epoch;
                if cancelled() {
                    continue;
                }
                let Some(prediction) = inference.predict(&task.request, &cancelled) else {
                    continue;
                };
                if cancelled() {
                    continue;
                }
                let candidates: Vec<_> = prediction
                    .candidates
                    .into_iter()
                    .enumerate()
                    .filter(|(_, text)| {
                        !text.is_empty() && !text.bytes().any(|b| b.is_ascii_alphabetic())
                    })
                    .map(|(i, text)| CandidateItem {
                        id: format!("qwen_{}_{i}", task.epoch),
                        text,
                        comment: "AI".into(),
                        badge: "AI".into(),
                        score: 205.0 - i as f64,
                        consumed_syllables: task.syllables,
                        ..Default::default()
                    })
                    .collect();
                if candidates.is_empty() {
                    continue;
                }
                let mut pipeline = pipeline.lock().unwrap();
                if !cancelled() {
                    if let Some(reply) = pipeline.publish_result(
                        &task.token,
                        "qwen_daemon",
                        candidates,
                        prediction.latency_ms,
                    ) {
                        let _ = updates.send(reply);
                    }
                }
            }
        }));
        self.pipeline.lock().unwrap().inference_available = true;
        self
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
        self.reset_for(ic, "");
    }

    pub(crate) fn reset_for(&mut self, ic: &str, reason: &str) -> String {
        let pipeline = self.pipeline.clone();
        let mut pipeline = pipeline.lock().unwrap();
        let ic = if ic.is_empty() { "default" } else { ic };
        if pipeline.active_ic == ic {
            self.cancel_workers();
        }
        let mut commit = String::new();
        if reason == "switch_im" {
            if let Some(mut s) = pipeline.sessions.remove(ic) {
                commit = std::mem::take(&mut s.compose.raw);
                pipeline.record(&mut s, &commit);
                pipeline.sessions.insert(ic.into(), s);
            }
        }
        pipeline.reset(ic);
        commit
    }

    pub(crate) fn select_candidate(&mut self, ic: &str, index: usize, id: &str) -> KeyReply {
        let ic = if ic.is_empty() { "default" } else { ic };
        let pipeline = self.pipeline.clone();
        let mut pipeline = pipeline.lock().unwrap();
        if !id.is_empty() && pipeline.active_ic != ic {
            return KeyReply::default();
        }
        let mut session = pipeline.take_session(ic);
        let candidate = if id.is_empty() {
            session.compose.primary.get(index)
        } else {
            session
                .compose
                .asynchronous
                .get(index)
                .filter(|c| c.id == id)
        }
        .cloned();
        let handled = candidate.is_some();
        let commit = if let Some(candidate) = candidate {
            session.seq = session.seq.wrapping_add(1);
            pipeline.select(&mut session, Some(candidate))
        } else {
            String::new()
        };
        let reply = pipeline.reply(ic, &session, handled, commit);
        pipeline.sessions.insert(ic.into(), session);
        if handled && ic == pipeline.active_ic {
            let epoch = self.cancel_workers();
            if let Some(token) = pipeline.composition_token() {
                self.schedule(&pipeline, token, epoch);
            }
        }
        reply
    }

    pub(crate) fn set_schema(&mut self, id: &str) -> String {
        let mut pipeline = self.pipeline.lock().unwrap();
        if has_schema(id) {
            pipeline.config.schema_id = id.into();
        }
        pipeline.config.schema_id.clone()
    }

    pub(crate) fn toggle_mode(&mut self) -> &'static str {
        let mut pipeline = self.pipeline.lock().unwrap();
        self.cancel_workers();
        pipeline.english = !pipeline.english;
        for session in pipeline.sessions.values_mut() {
            Pipeline::clear(session);
        }
        if pipeline.english {
            "En"
        } else {
            "中"
        }
    }

    pub(crate) fn status(&self) -> Value {
        let pipeline = self.pipeline.lock().unwrap();
        let cfg = &pipeline.config;
        json!({
            "type": "status", "ok": true,
            "schemaId": cfg.schema_id, "schemaName": get_schema(&cfg.schema_id).name,
            "englishMode": pipeline.english, "subMode": if pipeline.english { "En" } else { "中" },
            "typoTolerant": cfg.typo_tolerant, "uiScale": cfg.ui_scale, "theme": cfg.theme, "layout": cfg.layout,
            "lexiconBaseLoaded": pipeline.lexicon.has_base_db(), "lexiconExtLoaded": pipeline.lexicon.has_extended_db(),
            "singleCharSyllables": pipeline.lexicon.single_char_syllable_count(),
            "aiCompiled": false, "aiAvailable": false, "aiEnabled": cfg.ai_enabled,
            "aiSleeping": true, "modelPath": "",
        })
    }

    fn cancel_workers(&self) -> u64 {
        let epoch = self.cloud_epoch.fetch_add(1, Ordering::AcqRel) + 1;
        if let Some(queue) = &self.cloud_queue {
            let _ = queue.send(None);
        }
        if let Some(queue) = &self.inference_queue {
            let _ = queue.send(None);
        }
        self.llm_worker.cancel();
        epoch
    }

    fn schedule(&mut self, pipeline: &Pipeline, token: CompositionToken, epoch: u64) {
        let session = &pipeline.sessions[&token.ic];
        let input = &session.compose.expanded;
        if !token.raw.is_empty() {
            if let Some(queue) = &self.inference_queue {
                let syllables = input.syllables.len() as i32;
                let cfg = &pipeline.config;
                if cfg.ai_enabled
                    && syllables >= 2
                    && !token.raw.contains(['[', '`'])
                    && !input.aux_filter.as_ref().is_some_and(|aux| !aux.is_empty())
                {
                    let request = PredictionRequest {
                        context: session
                            .context
                            .effective(&pipeline.rolling_context, &session.compose.partial_text),
                        raw_pinyin: input.syllables.join("'"),
                        schema_id: match cfg.schema_id.as_str() {
                            "quanpin" => "quanpin",
                            "xiaohe" | "moqi" => "xiaohe",
                            "ziranma" => "ziranma",
                            _ => "microsoft",
                        }
                        .into(),
                        top_k: 5,
                        use_hybrid: true,
                        typo_tolerant: cfg.typo_tolerant,
                        hint_candidates: session
                            .compose
                            .primary
                            .iter()
                            .filter(|candidate| {
                                !matches!(
                                    candidate.source.as_str(),
                                    "raw_fallback" | "single_chars"
                                ) && (candidate.consumed_syllables <= 0
                                    || candidate.consumed_syllables >= syllables)
                                    && !candidate.text.is_empty()
                                    && !candidate.text.bytes().any(|b| b.is_ascii_alphabetic())
                            })
                            .take(3)
                            .map(|c| c.text.clone())
                            .collect(),
                    };
                    let _ = queue.send(Some(InferenceTask {
                        token: token.clone(),
                        epoch,
                        due: Instant::now()
                            + Duration::from_millis(cfg.ai_debounce_ms.max(0) as u64),
                        request,
                        syllables,
                    }));
                }
            }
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
        self.inference_queue.take();
        if let Some(worker) = self.cloud_worker.take() {
            let _ = worker.join();
        }
        if let Some(worker) = self.inference_worker.take() {
            let _ = worker.join();
        }
    }
}

fn debounced_task<T>(tasks: &Receiver<Option<T>>, deadline: impl Fn(&T) -> Instant) -> Option<T> {
    let mut next = None;
    loop {
        let task = match next.take() {
            Some(task) => task,
            None => match tasks.recv() {
                Ok(Some(task)) => task,
                Ok(None) => continue,
                Err(_) => return None,
            },
        };
        match tasks.recv_timeout(deadline(&task).saturating_duration_since(Instant::now())) {
            Ok(replacement) => {
                next = replacement;
                continue;
            }
            Err(RecvTimeoutError::Disconnected) => return None,
            Err(RecvTimeoutError::Timeout) => return Some(task),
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
    while let Some(task) = debounced_task(tasks, |task| task.due) {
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
