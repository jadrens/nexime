use std::collections::{HashMap, HashSet};
use std::path::PathBuf;

use serde_json::{Map, Value};

use crate::{
    common::ascii_whitespace,
    lexicon_db::{LexiconDb, Row},
    protocol::CandidateItem,
    schemas::{ExpandedInput, Schemas},
};

mod dag;
mod ranking;

#[derive(Default)]
pub struct LexiconPaths {
    pub rime_base_db: PathBuf,
    pub pinyin_lexicon_db: PathBuf,
    pub single_chars_json: PathBuf,
    pub custom_phrases_json: PathBuf,
    pub typo_graph_json: PathBuf,
}

#[derive(Clone, Default)]
struct CharEntry {
    text: String,
    weight: f64,
    codes: [Vec<String>; 4],
}

#[derive(Default)]
pub struct Lexicon {
    db: LexiconDb,
    chars: HashMap<String, Vec<CharEntry>>,
    initials: HashMap<String, Vec<CharEntry>>,
    metadata: HashMap<String, CharEntry>,
    weights: HashMap<(String, String), f64>,
    phrases: HashMap<String, Vec<String>>,
}

struct SpanWord {
    word: String,
    quality: f64,
    source: String,
}

fn read_object(path: &std::path::Path) -> Map<String, Value> {
    let Some(Value::Object(map)) = std::fs::read(path)
        .ok()
        .and_then(|data| serde_json::from_slice(&data).ok())
    else {
        return Map::new();
    };
    map
}

fn codes(value: Option<&Value>) -> Vec<String> {
    let mut seen = HashSet::new();
    value
        .and_then(Value::as_str)
        .unwrap_or("")
        .split(',')
        .map(|code| code.trim_matches(ascii_whitespace).to_ascii_lowercase())
        .filter(|code| !code.is_empty() && seen.insert(code.clone()))
        .collect()
}

fn split(input: &str, delimiter: char) -> impl Iterator<Item = &str> {
    input.split(delimiter).filter(|part| !part.is_empty())
}

fn lower_alpha(input: &str) -> bool {
    !input.is_empty() && input.bytes().all(|b| b.is_ascii_lowercase())
}

fn clean(input: &str) -> String {
    input.replace('\'', "").to_ascii_lowercase()
}

fn prefix_end(input: &str) -> String {
    let mut upper = input.as_bytes().to_vec();
    *upper.last_mut().unwrap() += 1;
    String::from_utf8(upper).unwrap()
}

fn fuzzy(input: &str) -> String {
    [
        ("zh", "z"),
        ("ch", "c"),
        ("sh", "s"),
        ("ang", "an"),
        ("eng", "en"),
        ("ing", "in"),
        ("lve", "lue"),
        ("nve", "nue"),
    ]
    .iter()
    .fold(input.to_owned(), |key, (from, to)| key.replace(from, to))
}

fn fuzzy_mismatches(row: &str, target: &[String], allow_ln: bool) -> Option<usize> {
    let row: Vec<_> = split(row, ' ').collect();
    if row.len() != target.len() {
        return None;
    }
    let canonical = |s: &str| {
        let mut key = fuzzy(s);
        if allow_ln && key.starts_with('n') {
            key.replace_range(..1, "l");
        }
        key
    };
    let mut count = 0;
    for (a, b) in row.into_iter().zip(target) {
        if a != b {
            if canonical(a) != canonical(b) {
                return None;
            }
            count += 1;
        }
    }
    Some(count)
}

fn check_boundaries(row: &str, expanded: &str) -> bool {
    if !expanded.contains('\'') {
        return true;
    }
    let positions = |parts: Vec<&str>| {
        parts
            .into_iter()
            .scan(0, |offset, part| {
                *offset += part.len();
                Some(*offset)
            })
            .collect::<Vec<_>>()
    };
    let mut expected = positions(split(expanded, '\'').collect());
    expected.pop();
    let actual = positions(split(row, ' ').collect());
    expected.iter().all(|x| actual.contains(x))
}

fn top_words(words: HashMap<String, SpanWord>, limit: usize) -> Vec<SpanWord> {
    let mut words: Vec<_> = words.into_values().collect();
    words.sort_by(|a, b| {
        b.quality
            .total_cmp(&a.quality)
            .then_with(|| a.word.cmp(&b.word))
    });
    words.truncate(limit);
    words
}

fn put_word(words: &mut HashMap<String, SpanWord>, word: SpanWord) {
    if words
        .get(&word.word)
        .is_none_or(|old| word.quality > old.quality)
    {
        words.insert(word.word.clone(), word);
    }
}

impl Lexicon {
    pub fn open(paths: &LexiconPaths, schemas: &mut Schemas) -> Self {
        let typo = read_object(&paths.typo_graph_json);
        if let Some(syllables) = typo.get("syllables").and_then(Value::as_array) {
            schemas.extend_valid_syllables(
                syllables
                    .iter()
                    .filter_map(Value::as_str)
                    .filter(|s| !s.is_empty() && !matches!(*s, "lue" | "nue"))
                    .map(str::to_owned),
            );
        }
        let mut lex = Self {
            db: LexiconDb::open(&paths.rime_base_db, &paths.pinyin_lexicon_db),
            ..Self::default()
        };
        let initials = "b p m f d t n l g k h j q x r z c s y w zh ch sh a e o";
        let mut by_initial: HashMap<_, HashMap<String, f64>> = initials
            .split_ascii_whitespace()
            .map(|initial| (initial, HashMap::new()))
            .collect();
        for (syllable, rows) in read_object(&paths.single_chars_json) {
            let Some(rows) = rows.as_array() else {
                continue;
            };
            let initial = ["zh", "ch", "sh"]
                .into_iter()
                .find(|init| syllable.starts_with(init))
                .or_else(|| syllable.get(..1))
                .unwrap_or("");
            let entries = lex.chars.entry(syllable.clone()).or_default();
            for row in rows
                .iter()
                .filter_map(Value::as_array)
                .filter(|r| r.len() >= 2)
            {
                let Some(text) = row[0].as_str() else {
                    continue;
                };
                let weight = row[1].as_f64().unwrap_or(1.0);
                let codes = if row.len() >= 6 {
                    std::array::from_fn(|i| codes(row.get(i + 2)))
                } else {
                    let all = codes(row.get(2));
                    let hint = codes(row.get(3));
                    [
                        if hint.is_empty() { all.clone() } else { hint },
                        all.clone(),
                        all.clone(),
                        all,
                    ]
                };
                let entry = CharEntry {
                    text: text.to_owned(),
                    weight,
                    codes,
                };
                let best = lex
                    .weights
                    .entry((syllable.clone(), text.to_owned()))
                    .or_insert(weight);
                *best = best.max(weight);
                if let Some(chars) = by_initial.get_mut(initial) {
                    let best = chars.entry(text.to_owned()).or_insert(weight);
                    *best = best.max(weight);
                }
                lex.metadata
                    .entry(text.to_owned())
                    .and_modify(|old| {
                        let prefer_new = weight > old.weight;
                        old.weight = old.weight.max(weight);
                        for (dst, src) in old.codes.iter_mut().zip(&entry.codes) {
                            if prefer_new && !src.is_empty() {
                                let mut merged = src.clone();
                                for code in dst.iter() {
                                    if !merged.contains(code) {
                                        merged.push(code.clone());
                                    }
                                }
                                *dst = merged;
                            } else {
                                for code in src {
                                    if !dst.contains(code) {
                                        dst.push(code.clone());
                                    }
                                }
                            }
                        }
                    })
                    .or_insert_with(|| entry.clone());
                entries.push(entry);
            }
        }
        for (initial, words) in by_initial {
            let mut entries: Vec<_> = words
                .into_iter()
                .map(|(text, weight)| CharEntry {
                    text,
                    weight,
                    ..CharEntry::default()
                })
                .collect();
            entries.sort_by(|a, b| {
                b.weight
                    .total_cmp(&a.weight)
                    .then_with(|| a.text.cmp(&b.text))
            });
            entries.truncate(120);
            lex.initials.insert(initial.into(), entries);
        }
        for (key, value) in read_object(&paths.custom_phrases_json) {
            let Some(items) = value.as_array() else {
                continue;
            };
            let items: Vec<_> = items
                .iter()
                .filter_map(Value::as_str)
                .filter(|s| !s.is_empty())
                .map(str::to_owned)
                .collect();
            if !items.is_empty() {
                lex.phrases.entry(key.to_ascii_lowercase()).or_insert(items);
            }
        }
        lex
    }

    pub fn has_base_db(&self) -> bool {
        self.db.has_base()
    }
    pub fn has_extended_db(&self) -> bool {
        self.db.has_extended()
    }
    pub fn single_char_syllable_count(&self) -> usize {
        self.chars.len()
    }

    fn char_codes(&self, text: &str, schema: &str) -> &[String] {
        let Some(entry) = self.metadata.get(text) else {
            return &[];
        };
        let order: &[usize] = match schema {
            "microsoft" => &[0, 1],
            "xiaohe" => &[2, 1, 0],
            "ziranma" => &[3, 1, 0],
            _ => &[1, 0],
        };
        order
            .iter()
            .map(|&i| entry.codes[i].as_slice())
            .find(|codes| !codes.is_empty())
            .unwrap_or(&[])
    }

    pub fn primary_aux_hint(&self, text: &str, schema: &str) -> &str {
        self.char_codes(text, schema)
            .first()
            .map_or("", String::as_str)
    }

    fn matches_aux(&self, text: &str, aux: &str, schema: &str) -> bool {
        aux.is_empty()
            || self
                .char_codes(text, schema)
                .iter()
                .any(|code| code.starts_with(aux))
    }

    fn multi_aux(&self, text: &str, aux: &str, schema: &str) -> f64 {
        if aux.is_empty() || text.is_empty() {
            return 0.0;
        }
        let chars: Vec<_> = text
            .char_indices()
            .map(|(i, c)| &text[i..i + c.len_utf8()])
            .collect();
        if chars.len() == 1 {
            return if self.matches_aux(text, aux, schema) {
                120.0
            } else {
                0.0
            };
        }
        if aux.len() >= 2 {
            let mut aux_chars = aux.chars().peekable();
            for c in &chars {
                if let Some(&ch) = aux_chars.peek() {
                    if self.matches_aux(c, ch.encode_utf8(&mut [0; 4]), schema) {
                        aux_chars.next();
                    }
                }
            }
            if aux_chars.peek().is_none() {
                return 120.6;
            }
        }
        if self.matches_aux(chars.last().unwrap(), aux, schema) {
            return 120.4;
        }
        for (i, c) in chars[..chars.len() - 1].iter().enumerate() {
            if self.matches_aux(c, aux, schema) {
                return if i == 0 { 120.2 } else { 120.0 };
            }
        }
        0.0
    }

    fn incomplete(syllable: &str, shuangpin: bool, schemas: &Schemas) -> bool {
        !syllable.is_empty()
            && (matches!(syllable, "zh" | "ch" | "sh")
                || !schemas.valid_syllables().contains(syllable)
                || (shuangpin && syllable.len() == 1 && !matches!(syllable, "a" | "e" | "o")))
    }

    fn char_list(&self, syl: &str, sp: bool, schemas: &Schemas) -> (&[CharEntry], bool) {
        if !Self::incomplete(syl, sp, schemas) {
            if let Some(entries) = self.chars.get(syl).filter(|items| !items.is_empty()) {
                return (entries, false);
            }
        }
        (self.initials.get(syl).map_or(&[], Vec::as_slice), true)
    }

    fn quality(&self, row: &Row) -> f64 {
        let mut sum = 0.0;
        let mut min: f64 = 10.0;
        let mut count = 0usize;
        let mut syllables = split(&row.syllables, ' ');
        for ch in row.word.chars() {
            let c = ch.to_string();
            let weight = syllables
                .next()
                .and_then(|syl| self.weights.get(&(syl.into(), c.clone())).copied())
                .or_else(|| self.metadata.get(&c).map(|entry| entry.weight))
                .unwrap_or(0.5);
            let log = weight.max(0.5).log10();
            sum += log.min(4.05);
            min = min.min(log);
            count += 1;
        }
        if count == 0 {
            min = 0.5_f64.log10();
        }
        let b = row.weight;
        let mut q = match row.source.as_str() {
            "rime_ice" => {
                1.20 + ((b - 0.85) / 0.75).max(0.0) * 1.65
                    + if b >= 1.54 {
                        0.28
                    } else if b >= 1.48 {
                        0.10
                    } else {
                        0.0
                    }
            }
            "zhwiki" => {
                let t = ((b - 1.50) / 0.50).max(0.0);
                if b >= 1.99 {
                    2.45 + (t - 0.98) * 4.0
                } else {
                    0.72 + t * 1.05
                }
            }
            "thuocl" => 0.82 + ((b - 2.00) / 0.25).max(0.0) * 1.55,
            "moegirl" if b >= 2.70 => 2.32 + (b - 2.70) * 15.0,
            "moegirl" => 0.78 + ((b - 2.25) / 0.45).max(0.0) * 0.92,
            _ => 1.40,
        };
        q += sum / count.max(1) as f64 * 0.30 + min.min(3.55) * 0.24;
        q + count.saturating_sub(2) as f64 * 0.55
    }

    fn base_quality(row: &Row) -> f64 {
        2.75 + row.weight.max(1.0).log10() * 0.62
            + row.word.chars().count().saturating_sub(2) as f64 * 0.60
    }

    fn exact(&self, key: &str, limit: usize, accepts: impl Fn(&str) -> bool) -> Vec<SpanWord> {
        let mut map = HashMap::new();
        for row in self
            .db
            .base_exact(key)
            .into_iter()
            .filter(|r| accepts(&r.syllables))
        {
            let quality = Self::base_quality(&row);
            map.insert(
                row.word.clone(),
                SpanWord {
                    word: row.word,
                    quality,
                    source: row.source,
                },
            );
        }
        for row in self
            .db
            .ext_exact(key)
            .into_iter()
            .filter(|r| accepts(&r.syllables))
        {
            let quality = self.quality(&row);
            map.entry(row.word.clone()).or_insert(SpanWord {
                word: row.word,
                quality,
                source: row.source,
            });
        }
        top_words(map, limit)
    }

    fn span(&self, syllables: &[String], sp: bool, limit: usize) -> Vec<SpanWord> {
        let key = syllables.concat();
        if syllables.len() < 2 || !lower_alpha(&key) {
            return Vec::new();
        }
        let expected = syllables.join(" ");
        self.exact(&key, limit, |syl| {
            if sp {
                syl == expected
            } else {
                split(syl, ' ').count() >= 2
            }
        })
    }

    fn fuzzy_span(
        &self,
        syllables: &[String],
        sp: bool,
        limit: usize,
        schemas: &Schemas,
    ) -> Vec<SpanWord> {
        let key = syllables.concat();
        if syllables.len() < 2 || !lower_alpha(&key) {
            return Vec::new();
        }
        let mut map = HashMap::new();
        let add = |map: &mut HashMap<String, SpanWord>, lookup: &str, ln: bool, penalty: f64| {
            for row in self.db.ext_fuzzy(&fuzzy(lookup)) {
                if let Some(n @ 1..=2) = fuzzy_mismatches(&row.syllables, syllables, ln) {
                    let quality = self.quality(&row) - penalty * n as f64;
                    put_word(
                        map,
                        SpanWord {
                            word: row.word,
                            quality,
                            source: "lexicon_fuzzy".into(),
                        },
                    );
                }
            }
        };
        add(&mut map, &key, false, 0.75);
        if map.is_empty() && syllables.len() <= 4 {
            for (i, original) in syllables.iter().enumerate() {
                let mut alt = original.clone();
                let replacement = match alt.as_bytes().first() {
                    Some(b'l') => "n",
                    Some(b'n') => "l",
                    _ => continue,
                };
                alt.replace_range(..1, replacement);
                if !schemas.valid_syllables().contains(&alt) {
                    continue;
                }
                let mut slice = syllables.to_vec();
                slice[i] = alt;
                let exact = self.span(&slice, sp, 8);
                if exact.is_empty() {
                    add(&mut map, &slice.concat(), true, 0.95);
                } else {
                    for mut word in exact {
                        word.quality -= 0.95;
                        word.source = "lexicon_fuzzy".into();
                        put_word(&mut map, word);
                    }
                }
            }
        }
        top_words(map, limit)
    }

    fn trailing_span(&self, syllables: &[String], limit: usize) -> Vec<SpanWord> {
        let key = syllables.concat();
        if syllables.len() < 2 || !lower_alpha(&key) {
            return Vec::new();
        }
        let upper = prefix_end(&key);
        let (last, head) = syllables.split_last().unwrap();
        let accepts = |text: &str| {
            let row: Vec<_> = split(text, ' ').collect();
            row.len() == syllables.len()
                && row[..head.len()] == *head
                && row[head.len()].starts_with(last)
                && !(matches!(last.as_str(), "z" | "c" | "s")
                    && row[head.len()].as_bytes().get(1) == Some(&b'h'))
        };
        let mut map = HashMap::new();
        for row in self
            .db
            .base_prefix(&key, &upper)
            .into_iter()
            .filter(|r| accepts(&r.syllables))
        {
            let quality = Self::base_quality(&row) - 0.15;
            put_word(
                &mut map,
                SpanWord {
                    word: row.word,
                    quality,
                    source: row.source,
                },
            );
        }
        for row in self
            .db
            .ext_prefix(&key, &upper)
            .into_iter()
            .filter(|r| accepts(&r.syllables))
        {
            let quality = self.quality(&row) - 0.15;
            map.entry(row.word.clone()).or_insert(SpanWord {
                word: row.word,
                quality,
                source: row.source,
            });
        }
        top_words(map, limit)
    }
}
