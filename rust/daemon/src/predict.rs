use std::collections::{HashMap, HashSet, VecDeque};
use std::time::{Duration, Instant};

use serde::Serialize;

use crate::lexicon::{Lexicon, RecallItem};
use crate::pinyin::{parse_py_input, segment_chiboard_keys, segment_pinyin};

#[derive(Clone, Debug)]
pub struct Options {
    pub ctx: String,
    pub py: String,
    pub scheme: String,
    pub top_k: i32,
    pub hybrid: bool,
    pub typo_tolerant: bool,
    pub typo_penalty: f64,
    pub hints: Vec<String>,
}

impl Default for Options {
    fn default() -> Self {
        Self {
            ctx: String::new(),
            py: String::new(),
            scheme: "quanpin".into(),
            top_k: 5,
            hybrid: true,
            typo_tolerant: true,
            typo_penalty: 1.0,
            hints: Vec::new(),
        }
    }
}

#[derive(Clone, Debug, Default, Serialize)]
pub struct Prediction {
    pub ok: bool,
    pub candidates: Vec<String>,
    pub segments: Vec<String>,
    pub ms: f64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl Prediction {
    pub(crate) fn error(error: impl Into<String>) -> Self {
        Self {
            error: Some(error.into()),
            ..Default::default()
        }
    }
}

pub trait Inference: Send {
    fn ready(&self) -> bool;
    fn wake(&mut self) -> bool;
    fn sleep(&mut self);
    fn clear_cache(&mut self);
    fn beam(
        &mut self,
        opts: &Options,
        segments: &[String],
        limit: usize,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<Vec<(String, f64)>, String>;
    fn score(
        &mut self,
        candidates: &[String],
        cancelled: &dyn Fn() -> bool,
    ) -> Result<Vec<f64>, String>;
}

pub struct NoModel;

impl Inference for NoModel {
    fn ready(&self) -> bool {
        false
    }
    fn wake(&mut self) -> bool {
        false
    }
    fn sleep(&mut self) {}
    fn clear_cache(&mut self) {}
    fn beam(
        &mut self,
        _: &Options,
        _: &[String],
        _: usize,
        _: &dyn Fn() -> bool,
    ) -> Result<Vec<(String, f64)>, String> {
        Ok(Vec::new())
    }
    fn score(&mut self, candidates: &[String], _: &dyn Fn() -> bool) -> Result<Vec<f64>, String> {
        Ok(vec![0.0; candidates.len()])
    }
}

pub struct Engine {
    lex: Lexicon,
    model: Box<dyn Inference>,
    lexicon_only: bool,
    idle: Duration,
    active: Instant,
    cache: VecDeque<(String, Prediction)>,
}

impl Engine {
    pub fn new(lex: Lexicon, model: Box<dyn Inference>, idle: Duration) -> Self {
        Self {
            lex,
            model,
            lexicon_only: false,
            idle,
            active: Instant::now(),
            cache: VecDeque::new(),
        }
    }

    pub fn lexicon_only(lex: Lexicon) -> Self {
        let mut engine = Self::new(lex, Box::new(NoModel), Duration::ZERO);
        engine.lexicon_only = true;
        engine
    }

    pub fn sleeping(&self) -> bool {
        !self.model.ready()
    }
    pub fn wake(&mut self) -> bool {
        self.active = Instant::now();
        self.model.wake()
    }
    pub fn sleep(&mut self) {
        self.model.sleep();
        self.cache.clear();
        self.lex.release_memory();
    }
    pub fn clear_cache(&mut self) {
        self.cache.clear();
        self.model.clear_cache();
    }
    pub fn maybe_sleep(&mut self) {
        if !self.sleeping() && !self.idle.is_zero() && self.active.elapsed() >= self.idle {
            self.sleep();
        }
    }

    pub fn predict(&mut self, opts: &Options, cancelled: &dyn Fn() -> bool) -> Prediction {
        if cancelled() {
            return Prediction::error("cancelled");
        }
        let chiboard = opts.scheme == "chiboard";
        let segments = if chiboard {
            segment_chiboard_keys(&opts.py)
        } else {
            segment_pinyin(&opts.py, self.lex.syllables())
        };
        if segments.is_empty() {
            return Prediction {
                ok: true,
                ..Default::default()
            };
        }
        let direct = !opts.hybrid || chiboard;
        if (self.lexicon_only && direct) || (!self.lexicon_only && self.sleeping() && !self.wake())
        {
            return Prediction::error("Failed to wake model");
        }
        self.active = Instant::now();
        let key = format!(
            "{}\u{1f}{}\u{1f}{}\u{1f}{}|{}|{}|{}\u{1f}{}",
            opts.scheme,
            opts.ctx,
            opts.py,
            opts.top_k,
            u8::from(opts.hybrid),
            u8::from(opts.typo_tolerant),
            (opts.typo_penalty * 100.0).round(),
            opts.hints.join("\u{1e}")
        );
        if let Some(index) = self.cache.iter().position(|(cached, _)| *cached == key) {
            let entry = self.cache.remove(index).unwrap();
            let mut result = entry.1.clone();
            self.cache.push_front(entry);
            result.ms = 0.01;
            return result;
        }
        let started = Instant::now();
        let top_k = opts.top_k.clamp(1, 12) as usize;
        let beam_k = if direct { top_k } else { 4 };
        let result = self.predict_inner(opts, &segments, (top_k, beam_k), direct, cancelled);
        self.active = Instant::now();
        match result {
            Ok((candidates, cache)) => {
                let result = Prediction {
                    ok: true,
                    candidates,
                    segments,
                    ms: started.elapsed().as_secs_f64() * 1000.0,
                    error: None,
                };
                if cache {
                    self.cache.push_front((key, result.clone()));
                    self.cache.truncate(32);
                }
                result
            }
            Err(error) => Prediction {
                segments,
                ..Prediction::error(error)
            },
        }
    }

    fn predict_inner(
        &mut self,
        opts: &Options,
        segments: &[String],
        (top_k, beam_k): (usize, usize),
        direct: bool,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<(Vec<String>, bool), String> {
        let beams = self.model.beam(opts, segments, beam_k, cancelled);
        if cancelled() {
            return Err("cancelled".into());
        }
        let beams = beams?;
        if direct {
            return Ok((
                beams.into_iter().take(top_k).map(|(s, _)| s).collect(),
                true,
            ));
        }
        let pool = pool(&self.lex, opts, segments, &beams);
        if pool.is_empty() {
            return Ok((
                beams.into_iter().take(top_k).map(|(s, _)| s).collect(),
                false,
            ));
        }
        if pool.len() == 1 {
            return Ok((vec![pool[0].0.clone()], true));
        }
        if cancelled() {
            return Err("cancelled".into());
        }
        let mut scores: HashMap<_, _> = beams.into_iter().collect();
        let unscored: Vec<_> = pool
            .iter()
            .filter(|(w, _)| !scores.contains_key(w))
            .map(|(w, _)| w.clone())
            .collect();
        let extras = self.model.score(&unscored, cancelled);
        if cancelled() {
            return Err("cancelled".into());
        }
        let extras = extras?;
        if extras.len() != unscored.len() {
            return Err("Failed candidate scoring".into());
        }
        scores.extend(unscored.into_iter().zip(extras));
        Ok((rank(pool, &scores, top_k, segments.len()), true))
    }
}

#[derive(Clone, Copy, Default)]
struct Meta {
    boost: f64,
    fuzzy: f64,
    abbrev: f64,
    typo: f64,
}

impl Meta {
    fn net(self) -> f64 {
        self.boost - self.fuzzy - self.abbrev - self.typo
    }
    fn recalled(item: &RecallItem) -> Self {
        Self {
            boost: item.boost,
            fuzzy: item.fuzzy_penalty,
            abbrev: 1.2 * item.n_abbrevs as f64,
            typo: 0.0,
        }
    }
}

fn pool(
    lex: &Lexicon,
    opts: &Options,
    segments: &[String],
    beams: &[(String, f64)],
) -> Vec<(String, Meta)> {
    let recalls = lex.recall(&opts.py, segments, 20);
    let recalled: HashMap<_, _> = recalls.iter().map(|r| (r.word.as_str(), r)).collect();
    let clean = parse_py_input(&opts.py).py_clean;
    let classify = |c: &str, hint| {
        let exact = lex.match_pinyin_to_hanzi(c, &opts.py);
        if exact.matched {
            let mut boost = lex.lookup_exact_boost(c, &clean);
            if boost == 0.0 {
                boost = lex.lookup_subspan_boost(c, segments);
            }
            let recalled_boost = recalled
                .get(c)
                .filter(|r| r.fuzzy_penalty == 0.0)
                .map_or(0.0, |r| r.boost);
            return Some(Meta {
                boost: boost.max(recalled_boost),
                abbrev: 1.2 * exact.n_abbrevs as f64,
                ..Default::default()
            });
        }
        if opts.typo_tolerant {
            if hint {
                if let Some(fuzzy) = lex.match_pinyin_to_hanzi_fuzzy(c, &opts.py) {
                    return Some(Meta {
                        boost: lex.lookup_subspan_boost(c, segments),
                        fuzzy,
                        ..Default::default()
                    });
                }
            }
            let typo = lex.match_pinyin_to_hanzi_typo(c, &opts.py, 2, &opts.scheme);
            if typo.matched {
                return Some(Meta {
                    abbrev: 1.2 * typo.n_abbrevs as f64,
                    typo: (typo.typo_cost + if segments.len() >= 4 { 0.6 } else { 0.0 })
                        * opts.typo_penalty,
                    ..Default::default()
                });
            }
        }
        if hint {
            None
        } else {
            recalled.get(c).map(|r| Meta::recalled(r))
        }
    };
    let mut included = HashSet::new();
    let mut candidates = Vec::new();
    for (text, hint) in beams.iter().map(|(s, _)| (s.as_str(), false)).chain(
        opts.hints
            .iter()
            .map(|s| (s.trim_matches([' ', '\n', '\r', '\t']), true)),
    ) {
        if text.is_empty() || included.contains(text) {
            continue;
        }
        if let Some(meta) = classify(text, hint) {
            included.insert(text);
            candidates.push((text.to_owned(), meta));
        }
    }
    let mut extra: Vec<_> = recalls
        .iter()
        .filter(|item| !included.contains(item.word.as_str()))
        .map(|item| {
            let mut meta = Meta::recalled(item);
            if meta.boost == 0.0 && meta.fuzzy == 0.0 {
                meta.boost = lex.lookup_subspan_boost(&item.word, segments);
            }
            (item.word.clone(), meta)
        })
        .collect();
    extra.sort_by(|a, b| b.1.net().total_cmp(&a.1.net()).then_with(|| a.0.cmp(&b.0)));
    candidates.extend(
        extra
            .into_iter()
            .take(24_usize.saturating_sub(candidates.len())),
    );
    candidates
}

fn rank(
    pool: Vec<(String, Meta)>,
    scores: &HashMap<String, f64>,
    limit: usize,
    len: usize,
) -> Vec<String> {
    let mut ranked: Vec<_> = pool
        .into_iter()
        .map(|(text, meta)| {
            let score = scores[&text] + meta.net();
            let prefix =
                (text.chars().count() >= 4).then(|| text.chars().take(2).collect::<String>());
            (text, score, meta.typo > 0.0, prefix)
        })
        .collect();
    ranked.sort_by(|a, b| b.1.total_cmp(&a.1));
    let exact = ranked.iter().filter(|r| !r.2).count();
    let quota = match exact {
        0 => limit,
        1 => (limit - 1).clamp(1, 2),
        _ if len >= 4 => 1,
        _ => (limit / 2).clamp(1, 2),
    };
    let total = if exact > 0 {
        (limit - 1).clamp(1, 2)
    } else {
        limit
    };
    let mut picked = vec![false; ranked.len()];
    let mut result = Vec::new();
    let mut typo_count = 0;
    let mut prefixes = HashMap::<&str, usize>::new();
    for (typo_limit, prefix_limit) in [(quota, 1), (0, 2), (0, usize::MAX), (total, usize::MAX)] {
        for (i, (text, _, typo, prefix)) in ranked.iter().enumerate() {
            if result.len() == limit {
                return result;
            }
            let too_many = prefix
                .as_deref()
                .is_some_and(|p| prefixes.get(p).copied().unwrap_or(0) >= prefix_limit);
            if picked[i] || (*typo && typo_count >= typo_limit) || too_many {
                continue;
            }
            result.push(text.clone());
            picked[i] = true;
            typo_count += usize::from(*typo);
            if let Some(prefix) = prefix {
                *prefixes.entry(prefix).or_default() += 1;
            }
        }
    }
    result
}
