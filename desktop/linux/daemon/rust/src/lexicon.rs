use std::collections::{BTreeSet, HashMap, HashSet};
use std::fs::File;
use std::path::{Path, PathBuf};

use rusqlite::{params, Connection, OpenFlags};
use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::pinyin::{
    fuzzy_canonical_str, is_hanzi, jianpin_of_syls, parse_py_input, segment_pinyin,
};
use crate::shuangpin::{typo_maps, TypoMap};

mod dag;

const EXACT: &str = "SELECT word, boost, syls, src FROM exact_entries WHERE py = ?";
const WORD: &str =
    "SELECT word, boost, syls, src FROM exact_entries WHERE py = ? AND word = ? LIMIT 1";
const JIANPIN: &str = "SELECT word, boost, syls, src FROM jianpin_entries WHERE jp = ?";
const FUZZY: &str = "SELECT word, boost, syls, src FROM fuzzy_entries WHERE fkey = ?";
const BASE: &str = "SELECT word, (1.56 - MIN(0.65, rank * 0.03)), syls, 'rime_ice' FROM base_words WHERE py = ? ORDER BY rank ASC LIMIT 24";
const BASE_WORD: &str = "SELECT word, (1.56 - MIN(0.65, rank * 0.03)), syls, 'rime_ice' FROM base_words WHERE py = ? AND word = ? LIMIT 1";

#[derive(Clone, Debug, Serialize, PartialEq)]
pub struct RecallItem {
    pub word: String,
    pub boost: f64,
    pub fuzzy_penalty: f64,
    pub n_abbrevs: usize,
    pub source: String,
}

impl RecallItem {
    fn score(&self) -> f64 {
        self.boost - self.fuzzy_penalty - 1.2 * self.n_abbrevs as f64
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Serialize)]
pub struct PhoneticMatch {
    pub matched: bool,
    pub n_abbrevs: usize,
    pub typo_cost: f64,
}

impl PhoneticMatch {
    fn cost(self) -> f64 {
        self.typo_cost + 1.2 * self.n_abbrevs as f64
    }
}

struct Row {
    word: String,
    boost: f64,
    syllables: Vec<String>,
    src: String,
}

#[derive(Deserialize)]
struct TypoGraph {
    syllables: BTreeSet<String>,
    reverse_typo_by_true: TypoMap,
}

pub struct Lexicon {
    db: Option<Connection>,
    exact: Option<&'static str>,
    word: Option<&'static str>,
    full: bool,
    graph: TypoGraph,
    shuangpin: [TypoMap; 3],
    readings: HashMap<char, Vec<String>>,
    single: HashMap<String, Vec<String>>,
}

pub(crate) fn data_home() -> PathBuf {
    std::env::var_os("XDG_DATA_HOME")
        .filter(|s| !s.is_empty())
        .map(PathBuf::from)
        .unwrap_or_else(|| {
            PathBuf::from(std::env::var_os("HOME").unwrap_or_else(|| "/tmp".into()))
                .join(".local/share")
        })
}

fn strip_ws(raw: &str) -> String {
    raw.chars()
        .filter(|c| !matches!(c, ' ' | '\t' | '\n' | '\r'))
        .collect()
}

fn respects_boundaries(syls: &[String], boundaries: &BTreeSet<usize>) -> bool {
    let ends: BTreeSet<_> = syls
        .iter()
        .scan(0, |pos, s| {
            *pos += s.len();
            Some(*pos)
        })
        .collect();
    boundaries.is_subset(&ends)
}

fn token_syllable(token: &str) -> Option<&str> {
    token.strip_prefix("<py:")?.strip_suffix('>')
}

fn incomplete(token: &str) -> bool {
    token_syllable(token).is_some_and(|s| s.len() == 1 || matches!(s, "zh" | "ch" | "sh"))
}

fn full_syllables(tokens: &[String]) -> Option<Vec<&str>> {
    if tokens.is_empty() {
        return None;
    }
    tokens
        .iter()
        .map(|t| {
            let s = token_syllable(t)?;
            (!s.is_empty()
                && (!incomplete(t) || matches!(s, "a" | "e" | "o"))
                && s.bytes().all(|c| c.is_ascii_lowercase()))
            .then_some(s)
        })
        .collect()
}

fn rich(src: &str) -> bool {
    matches!(src, "moegirl" | "thuocl" | "web_slang" | "zhwiki")
}

fn effective_exact(row: &Row, hits: usize) -> f64 {
    let n = row.word.chars().filter(|&c| is_hanzi(c)).count();
    match n {
        0..=2 => row.boost,
        3 => (row.boost
            + if rich(&row.src) { 4.4 } else { 4.0 }
            + if (1..=3).contains(&hits) { 1.2 } else { 0.0 })
        .min(12.0),
        _ => (row.boost
            + if rich(&row.src) { 2.3 } else { 1.8 } * (n - 1) as f64
            + if (1..=3).contains(&hits) {
                1.5
            } else if hits <= 6 {
                0.7
            } else {
                0.0
            })
        .min(16.0),
    }
}

fn canonical_ln(s: &str) -> String {
    let mut result = fuzzy_canonical_str(s);
    if result.starts_with('n') {
        result.replace_range(..1, "l");
    }
    result
}

fn mismatch_count(stored: &[String], query: &[&str], allow_ln: bool) -> Option<usize> {
    if stored.len() != query.len() {
        return None;
    }
    stored.iter().zip(query).try_fold(0, |count, (a, &b)| {
        if a == b {
            Some(count)
        } else if fuzzy_canonical_str(a) == fuzzy_canonical_str(b)
            || (allow_ln && canonical_ln(a) == canonical_ln(b))
        {
            Some(count + 1)
        } else {
            None
        }
    })
}

impl Lexicon {
    pub fn open(
        sqlite: Option<&Path>,
        typo_graph: &Path,
    ) -> Result<Self, Box<dyn std::error::Error>> {
        let graph: TypoGraph = serde_json::from_reader(File::open(typo_graph)?)?;
        let db = sqlite
            .map(|path| Connection::open_with_flags(path, OpenFlags::SQLITE_OPEN_READ_ONLY))
            .transpose()?;
        let mut full = false;
        let mut exact = None;
        let mut word = None;
        let mut readings = HashMap::new();
        if let Some(conn) = &db {
            conn.execute_batch("PRAGMA cache_size = -8192; PRAGMA temp_store = MEMORY;")?;
            if [EXACT, WORD, JIANPIN, FUZZY]
                .iter()
                .all(|sql| conn.prepare_cached(sql).is_ok())
            {
                full = true;
                exact = Some(EXACT);
                word = Some(WORD);
            } else if [BASE, BASE_WORD]
                .iter()
                .all(|sql| conn.prepare_cached(sql).is_ok())
            {
                exact = Some(BASE);
                word = Some(BASE_WORD);
            }
            if let Ok(mut stmt) = conn.prepare("SELECT ch, readings FROM char_pinyin") {
                let rows =
                    stmt.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)))?;
                for (ch, rd) in rows.filter_map(Result::ok) {
                    let mut chars = ch.chars();
                    if let (Some(c), None) = (chars.next(), chars.next()) {
                        readings.entry(c).or_insert_with(|| {
                            rd.split_ascii_whitespace().map(str::to_owned).collect()
                        });
                    }
                }
            }
        }
        let local = sqlite
            .and_then(Path::parent)
            .filter(|p| !p.as_os_str().is_empty())
            .map(|p| p.join("single_chars.json"));
        let single = local
            .into_iter()
            .chain([data_home().join("nexime/single_chars.json")])
            .filter_map(|path| {
                serde_json::from_reader::<_, HashMap<String, Value>>(File::open(path).ok()?).ok()
            })
            .map(|dict| {
                dict.into_iter()
                    .filter_map(|(syllable, list)| {
                        let chars: Vec<String> = list
                            .as_array()?
                            .iter()
                            .filter_map(|entry| entry.as_array()?.first()?.as_str())
                            .filter(|ch| !ch.is_empty())
                            .take(4)
                            .map(str::to_owned)
                            .collect();
                        (!chars.is_empty()).then_some((syllable, chars))
                    })
                    .collect::<HashMap<_, _>>()
            })
            .find(|m| !m.is_empty())
            .unwrap_or_default();
        let shuangpin = typo_maps(&graph.syllables);
        Ok(Self {
            db,
            exact,
            word,
            full,
            graph,
            shuangpin,
            readings,
            single,
        })
    }

    pub fn syllables(&self) -> &BTreeSet<String> {
        &self.graph.syllables
    }

    pub fn release_memory(&self) {
        if let Some(conn) = &self.db {
            conn.flush_prepared_statement_cache();
            let _ = conn.release_memory();
        }
    }

    pub fn char_readings(&self, ch: char) -> &[String] {
        self.readings.get(&ch).map_or(&[], Vec::as_slice)
    }

    fn query(&self, sql: Option<&str>, key: &str, word: Option<&str>) -> Vec<Row> {
        if key.is_empty() {
            return Vec::new();
        }
        let (Some(db), Some(sql)) = (&self.db, sql) else {
            return Vec::new();
        };
        let Ok(mut stmt) = db.prepare_cached(sql) else {
            return Vec::new();
        };
        let read = |r: &rusqlite::Row<'_>| {
            Ok(Row {
                word: r.get(0)?,
                boost: r.get::<_, Option<f64>>(1)?.unwrap_or_default(),
                syllables: r
                    .get::<_, Option<String>>(2)?
                    .unwrap_or_default()
                    .split_ascii_whitespace()
                    .map(str::to_owned)
                    .collect(),
                src: r.get::<_, Option<String>>(3)?.unwrap_or_default(),
            })
        };
        let rows = match word {
            Some(word) => stmt.query_map(params![key, word], read),
            None => stmt.query_map([key], read),
        };
        rows.into_iter().flatten().filter_map(Result::ok).collect()
    }

    pub fn lookup_exact_boost(&self, candidate: &str, clean: &str) -> f64 {
        let rows = self.query(self.exact, clean, None);
        rows.iter()
            .find(|r| r.word == candidate)
            .map_or(0.0, |r| effective_exact(r, rows.len()))
    }

    pub fn lookup_subspan_boost(&self, candidate: &str, tokens: &[String]) -> f64 {
        let Some(syllables) = full_syllables(tokens).filter(|s| (3..=24).contains(&s.len())) else {
            return 0.0;
        };
        let chars: Vec<_> = strip_ws(candidate).chars().collect();
        let n = syllables.len();
        if chars.len() != n {
            return 0.0;
        }
        let mut dp = vec![0.0_f64; n + 1];
        for j in 1..=n {
            dp[j] = dp[j - 1];
            for len in 2..=6.min(j) {
                let i = j - len;
                let py = syllables[i..j].concat();
                let text: String = chars[i..j].iter().collect();
                let span = |r: &Row| {
                    let rich = rich(&r.src);
                    match len {
                        2 if r.src == "rime_ice" => (r.boost * 0.75).min(1.4),
                        2 => (r.boost * 0.55).min(1.5),
                        3 if rich => (r.boost + 2.2).min(5.0),
                        3 => (r.boost + 1.5).min(3.5),
                        _ if rich => (r.boost + 1.4 * (len - 1) as f64).min(7.5),
                        _ => (r.boost + 1.1 * (len - 1) as f64).min(6.0),
                    }
                };
                let boost = match self.query(self.word, &py, Some(&text)).first() {
                    Some(row) if row.syllables.is_empty() || row.syllables == syllables[i..j] => {
                        span(row)
                    }
                    None if len >= 3 && self.full => self
                        .query(Some(FUZZY), &fuzzy_canonical_str(&py), None)
                        .iter()
                        .find(|row| {
                            row.word == text
                                && mismatch_count(&row.syllables, &syllables[i..j], true)
                                    .is_some_and(|m| m <= 2)
                        })
                        .map_or(0.0, |r| 0.70 * span(r)),
                    _ => 0.0,
                };
                if boost > 0.0 {
                    dp[j] = dp[j].max(dp[i] + boost);
                }
            }
        }
        dp[n].min(12.0)
    }

    pub fn match_pinyin_to_hanzi(&self, candidate: &str, raw: &str) -> PhoneticMatch {
        let parsed = parse_py_input(raw);
        let candidate = strip_ws(candidate);
        if self
            .query(self.exact, &parsed.py_clean, None)
            .iter()
            .any(|r| r.word == candidate && respects_boundaries(&r.syllables, &parsed.boundaries))
        {
            return PhoneticMatch {
                matched: true,
                ..Default::default()
            };
        }
        self.match_pinyin_to_hanzi_typo(&candidate, raw, 0, "quanpin")
    }

    pub fn match_pinyin_to_hanzi_fuzzy(&self, candidate: &str, raw: &str) -> Option<f64> {
        let tokens = segment_pinyin(raw, self.syllables());
        let syls = full_syllables(&tokens)?;
        let chars: Vec<_> = strip_ws(candidate).chars().collect();
        if syls.len() != chars.len() {
            return None;
        }
        let mut misses = 0;
        for (&c, target) in chars.iter().zip(syls) {
            let readings = self.char_readings(c);
            if readings.iter().any(|s| s == target) {
                continue;
            }
            if !readings
                .iter()
                .any(|s| canonical_ln(s) == canonical_ln(target))
            {
                return None;
            }
            misses += 1;
        }
        (1..=3)
            .contains(&misses)
            .then(|| (1.6 * f64::from(misses)).min(4.5))
    }

    pub fn match_pinyin_to_hanzi_typo(
        &self,
        candidate: &str,
        raw: &str,
        max_typos: i32,
        scheme: &str,
    ) -> PhoneticMatch {
        let max_typos = max_typos.clamp(0, 8) as usize;
        let parsed = parse_py_input(raw);
        let clean = parsed.py_clean;
        let chars: Vec<_> = strip_ws(candidate).chars().collect();
        if clean.is_empty()
            || chars.is_empty()
            || chars.iter().any(|&c| {
                !c.is_ascii_alphanumeric() && !is_hanzi(c) && !self.readings.contains_key(&c)
            })
        {
            return PhoneticMatch::default();
        }
        let sp_map = match scheme {
            "microsoft" | "sogou" => Some(&self.shuangpin[0]),
            "xiaohe" | "moqi" => Some(&self.shuangpin[1]),
            "ziranma" => Some(&self.shuangpin[2]),
            _ => None,
        };
        let run = |allow_abbrev| {
            let mut dp = HashMap::from([(
                (clean.len(), 0),
                PhoneticMatch {
                    matched: true,
                    ..Default::default()
                },
            )]);
            for &c in chars.iter().rev() {
                let ascii = c.to_ascii_lowercase().to_string();
                let readings = self.char_readings(c);
                let mut steps = Vec::new();
                if c.is_ascii_alphanumeric() {
                    steps.push((ascii.as_str(), 0, 0, 0.0));
                } else {
                    steps.extend(readings.iter().map(|s| (s.as_str(), 0, 0, 0.0)));
                    if max_typos > 0 {
                        let mut neighbors = HashMap::<&str, f64>::new();
                        for s in readings {
                            for (token, pen) in self
                                .graph
                                .reverse_typo_by_true
                                .get(s)
                                .into_iter()
                                .flatten()
                                .chain(sp_map.and_then(|m| m.get(s)).into_iter().flatten())
                            {
                                neighbors
                                    .entry(token)
                                    .and_modify(|old| *old = old.min(*pen))
                                    .or_insert(*pen);
                            }
                        }
                        steps.extend(neighbors.into_iter().map(|(s, pen)| (s, 1, 0, pen)));
                    }
                    if allow_abbrev {
                        for s in readings {
                            if let Some(first) = s.get(..1) {
                                steps.push((first, 0, 1, 0.0));
                            }
                            if ["zh", "ch", "sh"].iter().any(|p| s.starts_with(p)) {
                                steps.push((&s[..2], 0, 1, 0.0));
                            }
                        }
                    }
                }
                let mut next: HashMap<_, PhoneticMatch> = HashMap::new();
                for (&(end, used), &tail) in &dp {
                    for &(token, typo, abbr, pen) in &steps {
                        if used + typo > max_typos {
                            continue;
                        }
                        let Some(start) = end.checked_sub(token.len()) else {
                            continue;
                        };
                        if start == clean.len()
                            || &clean[start..end] != token
                            || (!c.is_ascii_alphanumeric()
                                && (start + 1..end).any(|b| parsed.boundaries.contains(&b)))
                        {
                            continue;
                        }
                        let value = PhoneticMatch {
                            matched: true,
                            n_abbrevs: tail.n_abbrevs + abbr,
                            typo_cost: tail.typo_cost + pen,
                        };
                        next.entry((start, used + typo))
                            .and_modify(|old| {
                                if value.cost() < old.cost() {
                                    *old = value;
                                }
                            })
                            .or_insert(value);
                    }
                }
                dp = next;
            }
            (0..=max_typos)
                .filter_map(|used| dp.get(&(0, used)).copied())
                .min_by(|a, b| a.cost().total_cmp(&b.cost()))
        };
        run(false)
            .or_else(|| {
                (chars.len() == clean.len()
                    || segment_pinyin(raw, self.syllables())
                        .iter()
                        .any(|s| incomplete(s)))
                .then(|| run(true))
                .flatten()
            })
            .unwrap_or_default()
    }

    pub fn recall(&self, raw: &str, tokens: &[String], limit: usize) -> Vec<RecallItem> {
        let parsed = parse_py_input(raw);
        let clean = &parsed.py_clean;
        if self.db.is_none() || clean.is_empty() || limit == 0 {
            return Vec::new();
        }
        let mut recalled = HashMap::<String, RecallItem>::new();
        let insert = |map: &mut HashMap<String, RecallItem>, item: RecallItem| {
            let old = map.entry(item.word.clone()).or_insert_with(|| item.clone());
            if item.score() > old.score() {
                *old = item;
            }
        };
        let row_item = |row: Row, boost, fuzzy_penalty, n_abbrevs| RecallItem {
            word: row.word,
            boost,
            fuzzy_penalty,
            n_abbrevs,
            source: row.src,
        };
        let exact = self.query(self.exact, clean, None);
        let n_exact = exact.len();
        for row in exact {
            if respects_boundaries(&row.syllables, &parsed.boundaries) {
                let boost = effective_exact(&row, n_exact);
                insert(&mut recalled, row_item(row, boost, 0.0, 0));
            }
        }
        if self.full
            && (2..=10).contains(&clean.len())
            && clean.bytes().all(|c| c.is_ascii_lowercase())
            && (n_exact < 3
                || tokens.iter().any(|s| incomplete(s))
                || !clean.contains(['a', 'e', 'i', 'o', 'u']))
        {
            for row in self.query(Some(JIANPIN), clean, None) {
                if jianpin_of_syls(&row.word, &row.syllables) == *clean {
                    let (boost, count) = (row.boost, row.word.chars().count());
                    insert(&mut recalled, row_item(row, boost, 0.0, count));
                }
            }
        }
        let canonical = fuzzy_canonical_str(clean);
        let ends_n = |s: &str| ["an", "en", "in"].iter().any(|end| s.ends_with(end));
        let mut queries = vec![(clean.clone(), 2.5, true)];
        if canonical != *clean {
            queries.push((canonical, 2.5, true));
        }
        if clean.len() >= 4 && ends_n(clean) {
            queries.push((format!("{clean}g"), 2.4, false));
        }
        if clean.len() >= 5 {
            let short = &clean[..clean.len() - 1];
            queries.push((short.to_owned(), 2.6, true));
            if ends_n(short) {
                queries.push((format!("{short}g"), 2.6, false));
            }
        }
        if n_exact == 0 && clean.len() >= 6 {
            let mut offset = 0;
            for token in tokens {
                let syl = token_syllable(token).unwrap_or(token);
                if syl.len() == 1
                    && token_syllable(token).is_some()
                    && offset > 0
                    && offset < clean.len()
                {
                    queries.push((
                        format!("{}{}", &clean[..offset], &clean[offset + 1..]),
                        2.8,
                        true,
                    ));
                }
                offset += syl.len();
            }
        }
        let mut seen = HashSet::new();
        for (query, pen, use_fuzzy) in queries {
            if !seen.insert(query.clone()) {
                continue;
            }
            for row in self
                .query(self.exact, &query, None)
                .into_iter()
                .chain(self.query((self.full && use_fuzzy).then_some(FUZZY), &query, None))
            {
                if !recalled.contains_key(&row.word) {
                    let boost = row.boost;
                    insert(&mut recalled, row_item(row, boost, pen, 0));
                }
            }
        }
        if n_exact < 2 {
            if let Some(syls) = full_syllables(tokens) {
                for item in self.compose_long_text_dag(&syls, tokens) {
                    insert(&mut recalled, item);
                }
            }
        }
        let mut ranked: Vec<_> = recalled.into_values().collect();
        ranked.sort_by(|a, b| {
            b.score()
                .total_cmp(&a.score())
                .then_with(|| a.word.cmp(&b.word))
        });
        ranked.truncate(limit);
        ranked
    }
}
