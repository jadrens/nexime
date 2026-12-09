use std::collections::{HashMap, HashSet};

mod commands;
mod context;
mod workers;

use crate::{
    chinese_script::normalize_candidate_script,
    common::ascii_whitespace,
    config::UserConfig,
    lexicon::{Lexicon, LexiconPaths},
    plugin::PluginManager,
    protocol::*,
    schemas::{
        get_schema, has_schema, should_consume_semicolon_as_shuangpin, ExpandedInput, Schemas,
        ALL_SCHEMAS,
    },
    user_dict::UserDict,
};
use context::Context;
pub use workers::Engine;

const MAX_SESSIONS: usize = 128;

#[derive(Default)]
struct Compose {
    raw: String,
    expanded: ExpandedInput,
    preedit: String,
    aux: String,
    primary: Vec<CandidateItem>,
    asynchronous: Vec<CandidateItem>,
    async_cursor: Option<usize>,
    post_commit: bool,
    ai_latency_ms: Option<f64>,
    page: usize,
    cursor: usize,
    partial_text: String,
    partial_syllables: Vec<String>,
}

#[derive(Default)]
struct Session {
    instance: u64,
    seq: u64,
    generation: u64,
    private: bool,
    pending_shift: Option<(u32, u64)>,
    cursor: CursorRect,
    post_commit_pending: bool,
    context: Context,
    compose: Compose,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct CompositionToken {
    ic: String,
    instance: u64,
    generation: u64,
    raw: String,
}

pub struct Pipeline {
    pub config: UserConfig,
    pub plugins: PluginManager,
    schemas: Schemas,
    lexicon: Lexicon,
    dictionary: UserDict,
    sessions: HashMap<String, Session>,
    next_session_instance: u64,
    active_ic: String,
    english: bool,
    rolling_context: String,
    cloud_available: bool,
    inference_available: bool,
}

fn phonetic(source: &str) -> bool {
    matches!(
        source,
        "user_dict"
            | "sqlite_lexicon"
            | "lexicon_acg"
            | "sentence_dag"
            | "single_chars"
            | "custom_phrase"
            | "qwen_daemon"
    )
}

fn is_command(raw: &str) -> bool {
    raw.starts_with(['/', '='])
}

fn is_freeform(raw: &str) -> bool {
    let lower = raw.to_ascii_lowercase();
    lower.starts_with('=')
        || ["/calc", "/rmb", "/u", "/unicode"].iter().any(|cmd| {
            lower == *cmd
                || lower
                    .strip_prefix(cmd)
                    .is_some_and(|rest| rest.starts_with(' '))
        })
        || lower.starts_with('/')
            && lower.contains(' ')
            && !["/schema", "/ui", "/plugins", "/settings"]
                .iter()
                .any(|cmd| lower.starts_with(cmd))
}

impl Compose {
    fn move_async_focus(&mut self, key: Key) -> bool {
        let count = self.asynchronous.len();
        if count == 0 {
            return false;
        }
        match (key, self.async_cursor) {
            (Key::Down, _) => {
                self.async_cursor.get_or_insert(0);
            }
            (Key::Up, Some(_)) => self.async_cursor = None,
            (Key::Left, Some(i)) => self.async_cursor = Some((i + count - 1) % count),
            (Key::Right, Some(i)) => self.async_cursor = Some((i + 1) % count),
            _ => return false,
        }
        true
    }

    fn move_cursor(&mut self, page_size: usize, previous: bool) {
        let count = self.primary.len();
        if count > 0 {
            let next = (self.page * page_size + self.cursor + if previous { count - 1 } else { 1 })
                % count;
            self.page = next / page_size;
            self.cursor = next % page_size;
        }
    }
}

impl Pipeline {
    pub fn new(
        config: UserConfig,
        paths: &LexiconPaths,
        dictionary: UserDict,
        plugins: PluginManager,
    ) -> Self {
        let mut schemas = Schemas::default();
        let lexicon = Lexicon::open(paths, &mut schemas);
        Self {
            config,
            plugins,
            schemas,
            lexicon,
            dictionary,
            sessions: HashMap::new(),
            next_session_instance: 0,
            active_ic: String::new(),
            english: false,
            rolling_context: String::new(),
            cloud_available: false,
            inference_available: false,
        }
    }

    fn take_session(&mut self, ic: &str) -> Session {
        if let Some(session) = self.sessions.remove(ic) {
            return session;
        }
        if self.sessions.len() >= MAX_SESSIONS {
            if let Some(evicted) = self.sessions.keys().next().cloned() {
                self.sessions.remove(&evicted);
            }
        }
        self.next_session_instance = self.next_session_instance.wrapping_add(1);
        Session {
            instance: self.next_session_instance,
            ..Default::default()
        }
    }

    fn page_size(&self) -> usize {
        self.config.page_size.max(1) as usize
    }

    fn reply(&self, ic: &str, session: &Session, handled: bool, commit: String) -> KeyReply {
        let mut reply = KeyReply {
            ic: ic.into(),
            seq: session.seq,
            handled,
            commit,
            cursor: session.cursor,
            sub_mode: if self.english { "En" } else { "中" }.into(),
            page_size: self.page_size() as i32,
            ..Default::default()
        };
        let s = &session.compose;
        if self.english
            || (s.raw.is_empty()
                && (!s.post_commit || session.private || s.asynchronous.is_empty()))
        {
            return reply;
        }
        let ps = self.page_size();
        let pages = s.primary.len().div_ceil(ps);
        let page = s.page.min(pages.saturating_sub(1));
        let start = page * ps;
        let primary = &s.primary[start..(start + ps).min(s.primary.len())];
        reply.visible = true;
        reply.preedit.clone_from(&s.preedit);
        reply.aux_up.clone_from(&s.aux);
        reply.ai_refined = s.ai_latency_ms.is_some();
        reply.ai_latency_ms = s.ai_latency_ms.unwrap_or(0.0);
        reply.total_candidates = s.primary.len() as i32;
        reply.total_pages = pages as i32;
        reply.page = page as i32;
        reply.cursor_in_page = s.cursor.min(primary.len().saturating_sub(1)) as i32;
        reply.page_candidates = primary.to_vec();
        reply.async_candidates.clone_from(&s.asynchronous);
        reply.async_cursor = s.async_cursor.map_or(-1, |i| i as i32);
        reply.reserve_async_row = !s.raw.is_empty()
            && !session.private
            && ((self.config.cloud_pinyin.enabled && self.cloud_available)
                || (self.config.ai_enabled && self.inference_available));
        reply
    }

    fn refresh(&self, session: &mut Session) {
        session.generation = session.generation.wrapping_add(1);
        session.post_commit_pending = false;
        let s = &mut session.compose;
        s.asynchronous.clear();
        s.async_cursor = None;
        s.post_commit = false;
        s.ai_latency_ms = None;
        s.page = 0;
        s.cursor = 0;
        if s.raw.is_empty() {
            *s = Compose::default();
            return;
        }
        if is_command(&s.raw) {
            s.expanded = ExpandedInput::default();
            s.preedit.clone_from(&s.raw);
            let name = s.raw[1..]
                .split(' ')
                .next()
                .unwrap_or("")
                .to_ascii_lowercase();
            let mode = if s.raw.starts_with('=') {
                "/calc".into()
            } else if name.is_empty() {
                "命令模式".into()
            } else {
                format!("/{name}")
            };
            s.aux = format!("{} [{mode}]", s.raw);
            s.primary = if name == "schema" {
                let mut candidates: Vec<_> = ALL_SCHEMAS
                    .iter()
                    .enumerate()
                    .map(|(index, schema)| {
                        let active = schema.id == self.config.schema_id;
                        CandidateItem {
                            id: format!("schema_{}", schema.id),
                            text: schema.name.into(),
                            comment: if active {
                                "当前方案"
                            } else {
                                schema.short_name
                            }
                            .into(),
                            badge: if active { "当前" } else { "" }.into(),
                            action: format!("schema:{}", schema.id),
                            source: "command".into(),
                            score: 100.0 - index as f64,
                            ..Default::default()
                        }
                    })
                    .collect();
                candidates.push(CandidateItem {
                    id: "schema_typo".into(),
                    text: if self.config.typo_tolerant {
                        "纠错:开"
                    } else {
                        "纠错:关"
                    }
                    .into(),
                    comment: "点击切换模糊音/邻键纠错".into(),
                    action: "toggle_typo".into(),
                    source: "command".into(),
                    score: 100.0 - candidates.len() as f64,
                    ..Default::default()
                });
                candidates
            } else {
                commands::candidates(&s.raw, &name, &self.config, &self.plugins)
            };
            return;
        }
        s.expanded = self
            .schemas
            .expand_input_by_schema(&s.raw, &self.config.schema_id);
        let aux = s.expanded.aux_filter.as_deref();
        let has_aux = aux.is_some_and(|filter| !filter.is_empty());
        let mut raw = if has_aux {
            Vec::new()
        } else {
            self.plugins.translate(&s.raw)
        };
        if !s.expanded.clean_pinyin.is_empty() {
            if !has_aux {
                raw.extend(self.dictionary.lookup(
                    &s.expanded.clean_pinyin,
                    s.expanded.is_shuangpin,
                    s.expanded.syllables.len(),
                    aux,
                    &self.schemas,
                ));
            }
            raw.extend(self.lexicon.translate(
                &s.expanded,
                &s.raw,
                self.config.typo_tolerant,
                &self.schemas,
            ));
        }
        let mut ranked: HashMap<String, CandidateItem> = HashMap::new();
        for mut candidate in raw {
            normalize_candidate_script(&mut candidate, &self.config.output_script);
            match ranked.entry(candidate.text.clone()) {
                std::collections::hash_map::Entry::Vacant(slot) => {
                    slot.insert(candidate);
                }
                std::collections::hash_map::Entry::Occupied(mut slot) => {
                    let old = slot.get_mut();
                    if candidate.score > old.score {
                        std::mem::swap(old, &mut candidate);
                    }
                    if old.comment.is_empty() {
                        old.comment = candidate.comment;
                    }
                    for source in ["user_dict", "lexicon_acg"] {
                        if old.source == source || candidate.source == source {
                            old.source = source.into();
                            break;
                        }
                    }
                }
            }
        }
        s.primary = ranked
            .into_values()
            .map(|mut c| {
                let count = c.text.chars().count();
                if count >= 2 && phonetic(&c.source) {
                    c.comment.clear();
                }
                if count == 1 && c.comment.is_empty() {
                    c.comment = self
                        .lexicon
                        .primary_aux_hint(&c.text, &self.config.schema_id)
                        .into();
                }
                c
            })
            .collect();
        s.primary.sort_by(|a, b| {
            b.score
                .total_cmp(&a.score)
                .then_with(|| a.text.cmp(&b.text))
        });
        if s.primary.is_empty() {
            s.primary.push(CandidateItem {
                id: format!("raw_{}", s.raw),
                text: s.raw.clone(),
                source: "raw_fallback".into(),
                score: 1.0,
                ..Default::default()
            });
        }
        s.preedit = [
            &s.expanded.inline_preedit,
            &s.expanded.display_preedit,
            &s.raw,
        ]
        .into_iter()
        .find(|text| !text.is_empty())
        .unwrap()
        .clone();
        let schema = get_schema(&self.config.schema_id);
        let clean = if s.expanded.clean_pinyin.is_empty() {
            &s.raw
        } else {
            &s.expanded.clean_pinyin
        };
        let head = if schema.is_shuangpin {
            format!("{} → {clean}", s.raw)
        } else {
            clean.clone()
        };
        s.aux = format!("{head} [{}]", schema.short_name);
    }

    pub fn composition_token(&self) -> Option<CompositionToken> {
        let s = self.sessions.get(&self.active_ic)?;
        (!s.private
            && !self.english
            && !is_command(&s.compose.raw)
            && (!s.compose.raw.is_empty() || s.post_commit_pending))
            .then(|| CompositionToken {
                ic: self.active_ic.clone(),
                instance: s.instance,
                generation: s.generation,
                raw: s.compose.raw.clone(),
            })
    }

    pub fn publish_async(
        &mut self,
        token: &CompositionToken,
        source: &str,
        candidates: Vec<CandidateItem>,
    ) -> Option<KeyReply> {
        self.publish_result(token, source, candidates, 0.0)
    }

    fn publish_result(
        &mut self,
        token: &CompositionToken,
        source: &str,
        candidates: Vec<CandidateItem>,
        latency_ms: f64,
    ) -> Option<KeyReply> {
        let enabled = match source {
            "cloud_pinyin" => self.config.cloud_pinyin.enabled && !token.raw.is_empty(),
            "qwen_daemon" => self.config.ai_enabled && !token.raw.is_empty(),
            "llm_next" => self.config.llm_suggest.enabled && token.raw.is_empty(),
            _ => false,
        };
        if !enabled || self.english || self.active_ic != token.ic {
            return None;
        }
        let mut session = self.sessions.remove(&token.ic)?;
        let reply = if session.private
            || session.instance != token.instance
            || session.generation != token.generation
            || session.compose.raw != token.raw
            || source == "cloud_pinyin" && !self.cloud_eligible(&session.compose.expanded)
            || source == "llm_next" && !session.post_commit_pending
        {
            None
        } else {
            let s = &mut session.compose;
            let focused = s
                .async_cursor
                .and_then(|i| s.asynchronous.get(i))
                .map(|c| c.id.clone());
            s.asynchronous.retain(|c| c.source != source);
            let length = s.expanded.syllables.len() as i32;
            let key = |c: &CandidateItem| {
                (
                    c.text.clone(),
                    if c.consumed_syllables > 0 {
                        c.consumed_syllables
                    } else {
                        length
                    },
                )
            };
            let mut seen: HashSet<_> = s
                .primary
                .iter()
                .filter(|c| c.source != "raw_fallback")
                .chain(s.asynchronous.iter())
                .map(key)
                .collect();
            for mut c in
                candidates
                    .into_iter()
                    .take(if source == "llm_next" { 6 } else { usize::MAX })
            {
                c.source = source.into();
                normalize_candidate_script(&mut c, &self.config.output_script);
                if !c.text.is_empty() && seen.insert(key(&c)) {
                    s.asynchronous.push(c);
                }
            }
            s.async_cursor = focused.and_then(|id| s.asynchronous.iter().position(|c| c.id == id));
            s.post_commit = source == "llm_next" && !s.asynchronous.is_empty();
            if source == "llm_next" {
                session.post_commit_pending = false;
                s.aux = if s.post_commit {
                    "AI 续写".into()
                } else {
                    String::new()
                };
            }
            if source != "cloud_pinyin" && !s.asynchronous.is_empty() {
                s.ai_latency_ms = Some(latency_ms);
            }
            session.seq = session.seq.wrapping_add(1);
            Some(self.reply(&token.ic, &session, true, String::new()))
        };
        self.sessions.insert(token.ic.clone(), session);
        reply
    }

    fn cloud_eligible(&self, input: &ExpandedInput) -> bool {
        input.aux_filter.is_none()
            && input.syllables.len() >= 2
            && input.clean_pinyin.len() >= 4
            && input
                .clean_pinyin
                .bytes()
                .all(|byte| byte.is_ascii_lowercase())
            && (input.clean_pinyin.len() <= 6
                || input.syllables.iter().all(|syl| {
                    self.schemas.valid_syllables().contains(syl)
                        || matches!(syl.as_str(), "lue" | "nue")
                }))
    }

    fn clear(session: &mut Session) {
        session.generation = session.generation.wrapping_add(1);
        session.compose = Compose::default();
        session.post_commit_pending = false;
    }

    fn record(&mut self, session: &mut Session, text: &str) {
        if !session.private {
            session.context.append(text, &mut self.rolling_context);
        }
    }

    pub fn active_context(&self) -> Option<String> {
        let session = self.sessions.get(&self.active_ic)?;
        (!session.private).then(|| {
            session
                .context
                .effective(&self.rolling_context, &session.compose.partial_text)
        })
    }

    fn select(&mut self, session: &mut Session, candidate: Option<CandidateItem>) -> String {
        let s = &mut session.compose;
        let Some(c) = candidate else {
            let commit = std::mem::take(&mut s.raw);
            self.record(session, &commit);
            Self::clear(session);
            return commit;
        };
        if !c.action.is_empty() {
            if let Some(replace) = c.action.strip_prefix("replace:") {
                s.raw = replace.into();
                self.refresh(session);
            } else {
                if let Some(schema) = c.action.strip_prefix("schema:").filter(|id| has_schema(id)) {
                    self.config.schema_id = schema.into();
                } else if c.action == "toggle_typo" {
                    self.config.typo_tolerant = !self.config.typo_tolerant;
                } else if c.action == "toggle_ai" {
                    self.config.ai_enabled = !self.config.ai_enabled;
                } else if let Some(id) = c.action.strip_prefix("plugin_toggle:") {
                    self.plugins.set_enabled(id, !self.plugins.is_enabled(id));
                    if s.raw.eq_ignore_ascii_case("/plugins") {
                        self.refresh(session);
                        return String::new();
                    }
                } else if let Some(theme) = c
                    .action
                    .strip_prefix("theme:")
                    .filter(|v| matches!(*v, "auto" | "light" | "dark"))
                {
                    self.config.theme = theme.into();
                } else if let Some(layout) = c
                    .action
                    .strip_prefix("layout:")
                    .filter(|v| matches!(*v, "horizontal" | "vertical"))
                {
                    self.config.layout = layout.into();
                } else if let Some(scale) = c
                    .action
                    .strip_prefix("ui_scale:")
                    .and_then(|v| v.parse::<f64>().ok())
                    .filter(|v| (0.75..=1.5).contains(v))
                {
                    self.config.ui_scale = (scale * 100.0).round() / 100.0;
                }
                Self::clear(session);
            }
            return String::new();
        }
        if !is_command(&s.raw) {
            let used = c.consumed_syllables.max(0) as usize;
            if used > 0 && used < s.expanded.syllables.len() {
                if let Some(span) = s.expanded.spans.get(used) {
                    if let Some(rest) = s.raw.get(span.raw_start..).filter(|_| span.raw_start != 0)
                    {
                        let rest = rest.trim_start_matches('\'');
                        if !rest.is_empty() && !rest.starts_with(['[', '`']) && rest != ";" {
                            s.raw = rest.into();
                            s.partial_text.push_str(&c.text);
                            s.partial_syllables
                                .extend_from_slice(&s.expanded.syllables[..used]);
                            self.record(session, &c.text);
                            self.refresh(session);
                            return c.text;
                        }
                    }
                }
            }
            if phonetic(&c.source) {
                let text = format!("{}{}", s.partial_text, c.text);
                let syllables: Vec<_> = s
                    .partial_syllables
                    .iter()
                    .chain(&s.expanded.syllables)
                    .cloned()
                    .collect();
                if text.chars().count() == syllables.len()
                    && syllables.iter().all(|syl| {
                        self.schemas.valid_syllables().contains(syl)
                            && (!s.expanded.is_shuangpin
                                || syl.len() != 1
                                || matches!(syl.as_str(), "a" | "e" | "o"))
                    })
                {
                    self.dictionary.record_commit(&syllables, &text);
                }
            }
        }
        self.record(session, &c.text);
        Self::clear(session);
        session.post_commit_pending = !session.private && !c.text.is_empty();
        c.text
    }

    fn entire(&mut self, session: &mut Session) -> String {
        let mut out = String::new();
        for _ in 0..16 {
            let s = &session.compose;
            if s.raw.is_empty() {
                break;
            }
            let candidate = s
                .primary
                .get(s.page * self.page_size() + s.cursor)
                .or_else(|| s.primary.first())
                .cloned();
            let action = candidate.as_ref().is_some_and(|c| !c.action.is_empty());
            out.push_str(&self.select(session, candidate));
            if action {
                break;
            }
        }
        out
    }

    pub fn handle_key(&mut self, req: &KeyEventRequest, now_ms: u64) -> KeyReply {
        let ic = if req.ic.is_empty() {
            "default"
        } else {
            &req.ic
        };
        if ic != self.active_ic {
            if let Some(previous) = self.sessions.get_mut(&self.active_ic) {
                previous.generation = previous.generation.wrapping_add(1);
                previous.compose.asynchronous.clear();
                previous.compose.async_cursor = None;
                previous.compose.post_commit = false;
                previous.pending_shift = None;
                previous.post_commit_pending = false;
            }
            self.active_ic = ic.into();
        }
        let mut session = self.take_session(ic);
        session.seq = session.seq.max(req.seq);
        if req.cursor.valid {
            session.cursor = req.cursor;
        }
        session.private = req.password || req.private_mode;
        session.context.update_surrounding(
            if session.private { "" } else { &req.ctx },
            &self.rolling_context,
        );
        if session.private {
            session.generation = session.generation.wrapping_add(1);
            session.compose.asynchronous.clear();
            session.compose.async_cursor = None;
            session.compose.post_commit = false;
            session.post_commit_pending = false;
        }
        let (handled, commit) = self.dispatch(&mut session, req, now_ms);
        let reply = self.reply(ic, &session, handled, commit);
        self.sessions.insert(ic.into(), session);
        reply
    }

    pub fn reset(&mut self, ic: &str) {
        if let Some(session) = self
            .sessions
            .get_mut(if ic.is_empty() { "default" } else { ic })
        {
            Self::clear(session);
            session.pending_shift = None;
        }
    }

    fn dispatch(
        &mut self,
        session: &mut Session,
        req: &KeyEventRequest,
        now: u64,
    ) -> (bool, String) {
        let bare = req.key.rsplit('+').next().unwrap_or("");
        let key = decode(req.sym, bare);
        let shifted = req.states & MOD_SHIFT != 0;
        let modified = req.states & (MOD_CTRL | MOD_ALT | MOD_SUPER) != 0;
        let idle = || (false, String::new());
        let handled = || (true, String::new());
        if key == Key::Shift {
            let shift = if req.sym == SYM_SHIFT_R || bare == "Shift_R" {
                SYM_SHIFT_R
            } else {
                SYM_SHIFT_L
            };
            if !req.is_release {
                if modified || session.pending_shift.is_some_and(|(sym, _)| sym != shift) {
                    session.pending_shift = None;
                } else {
                    session.pending_shift.get_or_insert((shift, now));
                }
                return idle();
            }
            let press = session.pending_shift.take();
            if !modified
                && press.is_some_and(|(sym, time)| sym == shift && now.saturating_sub(time) <= 300)
            {
                let s = &mut session.compose;
                if !self.english
                    && !session.private
                    && !s.raw.is_empty()
                    && s.move_async_focus(if s.async_cursor.is_none() {
                        Key::Down
                    } else {
                        Key::Up
                    })
                {
                    return handled();
                }
                self.english = !self.english;
                let raw = if self.english {
                    std::mem::take(&mut session.compose.raw)
                } else {
                    String::new()
                };
                self.record(session, &raw);
                Self::clear(session);
                return (true, raw);
            }
            return idle();
        }
        session.pending_shift = None;
        if req.is_release {
            return idle();
        }
        let s = &mut session.compose;
        if s.raw.is_empty() {
            session.generation = session.generation.wrapping_add(1);
            session.post_commit_pending = false;
        }
        if req.sym == SYM_F4 || bare == "F4" || req.states & MOD_CTRL != 0 && key == Key::Char('`')
        {
            self.english = false;
            if s.raw == "/schema" {
                Self::clear(session);
            } else {
                s.raw = "/schema".into();
                self.refresh(session);
            }
            return handled();
        }
        let ps = self.page_size();
        if !self.english && !s.raw.is_empty() && req.states & (MOD_ALT | MOD_SUPER) == 0 {
            let ctrl = req.states & MOD_CTRL != 0;
            let letter = if ctrl {
                match key {
                    Key::Char(c) => Some(c.to_ascii_lowercase()),
                    _ => None,
                }
            } else {
                None
            };
            if letter == Some('k') || shifted && !ctrl && key == Key::Delete {
                if s.async_cursor.is_none() && !is_command(&s.raw) {
                    if let Some(c) = s.primary.get(s.page * ps + s.cursor) {
                        self.dictionary.delete_word(&c.text);
                    }
                }
                if s.async_cursor.is_none() {
                    self.refresh(session);
                }
                return handled();
            }
            match letter {
                Some('u' | 'g') => {
                    Self::clear(session);
                    return handled();
                }
                Some('h') => {
                    s.raw.pop();
                    self.refresh(session);
                    return handled();
                }
                Some('m') => {
                    let c = is_command(&s.raw)
                        .then(|| s.primary.get(s.page * ps + s.cursor))
                        .flatten()
                        .cloned();
                    return (true, self.select(session, c));
                }
                Some('n' | 'j' | 'p') => {
                    s.move_cursor(ps, letter == Some('p'));
                    return handled();
                }
                _ if letter == Some('w') || ctrl && key == Key::Backspace => {
                    s.raw = self
                        .schemas
                        .delete_previous_syllable(&s.raw, &self.config.schema_id);
                    self.refresh(session);
                    return handled();
                }
                _ => {}
            }
        }
        if modified || self.english {
            if s.post_commit {
                *s = Compose::default();
            }
            if !modified && !session.private {
                session
                    .context
                    .track_passthrough(key, &mut self.rolling_context);
            }
            return idle();
        }
        let digit = match key {
            Key::Char(c @ '0'..='9') if !shifted => Some(c as usize - '0' as usize),
            _ => None,
        };
        if s.move_async_focus(key) {
            return handled();
        }
        if !s.asynchronous.is_empty() {
            match (key, s.async_cursor) {
                (Key::Enter | Key::Space, Some(i)) if !shifted => {
                    let c = s.asynchronous[i].clone();
                    return (true, self.select(session, Some(c)));
                }
                (_, Some(_)) if digit.is_some_and(|d| d > 0) => {
                    if let Some(c) = s.asynchronous.get(digit.unwrap() - 1).cloned() {
                        return (true, self.select(session, Some(c)));
                    }
                    return handled();
                }
                _ => {}
            }
        }
        if s.post_commit {
            if let Some(c) = digit
                .filter(|d| *d > 0 && *d <= 6)
                .and_then(|d| s.asynchronous.get(d - 1))
                .cloned()
            {
                return (true, self.select(session, Some(c)));
            }
            *s = Compose::default();
            if key == Key::Escape {
                return handled();
            }
        }
        let composing = !s.raw.is_empty();
        let command = is_command(&s.raw);
        let freeform = command && is_freeform(&s.raw);
        let current = s.page * ps + s.cursor;
        if composing {
            match key {
                Key::Escape => {
                    Self::clear(session);
                    return handled();
                }
                Key::Backspace => {
                    s.raw.pop();
                    self.refresh(session);
                    return handled();
                }
                Key::Left | Key::Up | Key::Right | Key::Down | Key::Tab | Key::ReverseTab => {
                    let previous = matches!(key, Key::Left | Key::Up | Key::ReverseTab)
                        || key == Key::Tab && shifted;
                    s.move_cursor(ps, previous);
                    return handled();
                }
                Key::PageUp | Key::PageDown | Key::Char('-' | '=')
                    if (!freeform && !shifted) || matches!(key, Key::PageUp | Key::PageDown) =>
                {
                    let last = s.primary.len().div_ceil(ps).saturating_sub(1);
                    let next = if matches!(key, Key::PageUp | Key::Char('-')) {
                        s.page.saturating_sub(1)
                    } else {
                        (s.page + 1).min(last)
                    };
                    if next != s.page {
                        s.page = next;
                        s.cursor = 0;
                    }
                    return handled();
                }
                Key::Space | Key::Enter if !command || key == Key::Enter => {
                    let c = if key == Key::Space || command {
                        s.primary.get(current).cloned()
                    } else {
                        None
                    };
                    let commit = if key == Key::Enter && shifted && !command {
                        let formatted = s
                            .preedit
                            .split(|c| c == '\'' || ascii_whitespace(c))
                            .filter(|p| !p.is_empty())
                            .collect::<Vec<_>>()
                            .join(" ");
                        let text = if formatted.is_empty() {
                            s.raw.clone()
                        } else {
                            formatted
                        };
                        self.record(session, &text);
                        Self::clear(session);
                        text
                    } else {
                        self.select(session, c)
                    };
                    return (true, commit);
                }
                Key::Delete | Key::HomeEnd => return handled(),
                _ => {}
            }
            if let Some(d) = digit.filter(|_| !command) {
                if (1..=ps).contains(&d) {
                    let c = s.primary.get(s.page * ps + d - 1).cloned();
                    return if c.is_some() {
                        (true, self.select(session, c))
                    } else {
                        handled()
                    };
                }
                let selected = s.async_cursor.and_then(|i| s.asynchronous.get(i)).cloned();
                let mut text = selected.map_or_else(String::new, |c| self.select(session, Some(c)));
                text.push_str(&self.entire(session));
                let digit = char::from(b'0' + d as u8);
                self.record(session, digit.encode_utf8(&mut [0; 4]));
                text.push(digit);
                Self::clear(session);
                return (true, text);
            }
            if command && !freeform && s.raw != "/" {
                if let Some(d) = digit.filter(|d| (1..=ps).contains(d)) {
                    if let Some(c) = s.primary.get(s.page * ps + d - 1).cloned() {
                        return (true, self.select(session, Some(c)));
                    }
                }
            }
        }
        if command && key == Key::Space {
            if matches!(
                s.raw.to_ascii_lowercase().as_str(),
                "/sys"
                    | "/time"
                    | "/date"
                    | "/schema"
                    | "/ui"
                    | "/ai"
                    | "/settings"
                    | "/plugins"
                    | "/mail"
                    | "/sig"
                    | "/addr"
                    | "/help"
            ) {
                if let Some(c) = s.primary.get(current).cloned() {
                    return (true, self.select(session, Some(c)));
                }
            }
            s.raw.push(' ');
            self.refresh(session);
            return handled();
        }
        if let Key::Char(c) = key {
            if command
                || c.is_ascii_lowercase() && !shifted
                || !composing
                    && (c == '/'
                        || c == '='
                            && self.plugins.is_enabled("calc")
                            && self
                                .plugins
                                .setting("calc", "enableEqualPrefix")
                                .as_bool()
                                .unwrap_or(true))
                || composing
                    && (c.is_ascii_alphabetic()
                        || c == '\''
                        || !shifted
                            && (matches!(c, '[' | '`') && !s.raw.contains(['[', '`'])
                                || c == ';'
                                    && should_consume_semicolon_as_shuangpin(
                                        &s.raw,
                                        &self.config.schema_id,
                                    )))
            {
                if composing && !command && c == '\'' && s.raw.ends_with('\'') {
                    return handled();
                }
                s.raw.push(if composing && !command && shifted {
                    c.to_ascii_uppercase()
                } else {
                    c
                });
                self.refresh(session);
                return handled();
            }
            if !session.private
                && !composing
                && matches!(c, '.' | ':')
                && session
                    .context
                    .effective(&self.rolling_context, "")
                    .ends_with(|ch: char| ch.is_ascii_digit())
            {
                session
                    .context
                    .track_passthrough(key, &mut self.rolling_context);
                return idle();
            }
            if let Some(punct) = session.context.punctuation(c, composing) {
                let mut text = String::new();
                if composing {
                    let selected = s.async_cursor.and_then(|i| s.asynchronous.get(i)).cloned();
                    if let Some(candidate) = selected {
                        text.push_str(&self.select(session, Some(candidate)));
                    }
                    text.push_str(&self.entire(session));
                }
                text.push_str(punct);
                self.record(session, punct);
                Self::clear(session);
                return (true, text);
            }
        }
        if command {
            return handled();
        }
        if !session.private {
            session
                .context
                .track_passthrough(key, &mut self.rolling_context);
        }
        idle()
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Key {
    Shift,
    Escape,
    Backspace,
    Tab,
    ReverseTab,
    Enter,
    Space,
    Left,
    Right,
    Up,
    Down,
    PageUp,
    PageDown,
    Delete,
    HomeEnd,
    Char(char),
    Other,
}

fn decode(sym: u32, bare: &str) -> Key {
    use Key::*;
    match (sym, bare) {
        (SYM_SHIFT_L | SYM_SHIFT_R, _) | (_, "Shift" | "Shift_L" | "Shift_R") => Shift,
        (SYM_ESCAPE, _) | (_, "Escape" | "Esc") => Escape,
        (SYM_BACKSPACE, _) | (_, "BackSpace" | "Backspace") => Backspace,
        (SYM_ISO_LEFT_TAB, _) | (_, "ISO_Left_Tab") => ReverseTab,
        (SYM_TAB | 65417, _) | (_, "Tab" | "KP_Tab") => Tab,
        (SYM_RETURN | SYM_KP_ENTER, _) | (_, "Return" | "Enter" | "KP_Enter") => Enter,
        (SYM_SPACE | SYM_KP_SPACE, _) | (_, "space" | "Space" | "KP_Space" | " ") => Space,
        (SYM_LEFT | 65430, _) | (_, "Left" | "KP_Left") => Left,
        (SYM_RIGHT | 65432, _) | (_, "Right" | "KP_Right") => Right,
        (SYM_UP | 65431, _) | (_, "Up" | "KP_Up") => Up,
        (SYM_DOWN | 65433, _) | (_, "Down" | "KP_Down") => Down,
        (SYM_PAGE_UP | 65434, _) | (_, "Page_Up" | "Prior" | "KP_Page_Up" | "KP_Prior") => PageUp,
        (SYM_PAGE_DOWN | 65435, _) | (_, "Page_Down" | "Next" | "KP_Page_Down" | "KP_Next") => {
            PageDown
        }
        (SYM_DELETE | SYM_KP_DELETE, _) | (_, "Delete" | "KP_Delete") => Delete,
        (SYM_HOME | SYM_END | 65429 | 65436, _) | (_, "Home" | "End" | "KP_Home" | "KP_End") => {
            HomeEnd
        }
        (32..=126, _) => Char(sym as u8 as char),
        (SYM_KP_0..=SYM_KP_9, _) => Char((b'0' + (sym - SYM_KP_0) as u8) as char),
        (_, "apostrophe") => Char('\''),
        (_, "semicolon") => Char(';'),
        (_, "bracketleft") => Char('['),
        (_, "grave") => Char('`'),
        (_, "slash") => Char('/'),
        (_, "equal") => Char('='),
        (_, "minus") => Char('-'),
        (65450, _) | (_, "KP_Multiply" | "asterisk") => Char('*'),
        (65451, _) | (_, "KP_Add" | "plus") => Char('+'),
        (65452, _) | (_, "KP_Separator" | "comma") => Char(','),
        (65453, _) | (_, "KP_Subtract") => Char('-'),
        (65454, _) | (_, "KP_Decimal" | "period") => Char('.'),
        (65455, _) | (_, "KP_Divide") => Char('/'),
        (65469, _) | (_, "KP_Equal") => Char('='),
        (_, "exclam") => Char('!'),
        (_, "quotedbl") => Char('"'),
        (_, "numbersign") => Char('#'),
        (_, "dollar") => Char('$'),
        (_, "percent") => Char('%'),
        (_, "ampersand") => Char('&'),
        (_, "parenleft") => Char('('),
        (_, "parenright") => Char(')'),
        (_, "colon") => Char(':'),
        (_, "less") => Char('<'),
        (_, "greater") => Char('>'),
        (_, "question") => Char('?'),
        (_, "at") => Char('@'),
        (_, "backslash") => Char('\\'),
        (_, "bracketright") => Char(']'),
        (_, "asciicircum") => Char('^'),
        (_, "underscore") => Char('_'),
        (_, "braceleft") => Char('{'),
        (_, "bar") => Char('|'),
        (_, "braceright") => Char('}'),
        (_, "asciitilde") => Char('~'),
        (_, key) if key.len() == 1 => Char(key.as_bytes()[0] as char),
        _ => Other,
    }
}
