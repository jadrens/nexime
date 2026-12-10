use std::collections::HashSet;

use crate::common::ascii_whitespace;
use crate::schema_tables::*;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct SchemaInfo {
    pub id: &'static str,
    pub name: &'static str,
    pub short_name: &'static str,
    pub is_shuangpin: bool,
    pub uses_semicolon: bool,
}

const fn schema(
    id: &'static str,
    name: &'static str,
    short_name: &'static str,
    is_shuangpin: bool,
    uses_semicolon: bool,
) -> SchemaInfo {
    SchemaInfo {
        id,
        name,
        short_name,
        is_shuangpin,
        uses_semicolon,
    }
}

pub const ALL_SCHEMAS: [SchemaInfo; 6] = [
    schema("microsoft", "微软双拼", "微拼", true, true),
    schema("xiaohe", "小鹤双拼", "小鹤", true, false),
    schema("moqi", "墨奇双拼", "墨奇", true, false),
    schema("ziranma", "自然码双拼", "自然", true, false),
    schema("sogou", "搜狗双拼", "搜狗", true, true),
    schema("quanpin", "全拼", "全拼", false, false),
];

pub fn get_schema(id: &str) -> &'static SchemaInfo {
    ALL_SCHEMAS
        .iter()
        .find(|s| s.id == id)
        .unwrap_or(&ALL_SCHEMAS[0])
}

pub fn has_schema(id: &str) -> bool {
    ALL_SCHEMAS.iter().any(|s| s.id == id)
}

#[derive(Clone, Debug, PartialEq, Eq, serde::Serialize)]
pub struct SyllableSpan {
    pub syllable: String,
    pub raw_start: usize,
    pub raw_end: usize,
}

#[derive(Clone, Debug, Default, PartialEq, Eq, serde::Serialize)]
pub struct ExpandedInput {
    pub schema_id: &'static str,
    pub is_shuangpin: bool,
    pub syllables: Vec<String>,
    pub spans: Vec<SyllableSpan>,
    pub clean_pinyin: String,
    pub expanded_pinyin: String,
    pub display_preedit: String,
    pub inline_preedit: String,
    pub aux_filter: Option<String>,
    pub aux_delim: Option<char>,
}

pub struct Schemas {
    syllables: HashSet<String>,
}

impl Default for Schemas {
    fn default() -> Self {
        Self {
            syllables: SYLLABLES
                .split_ascii_whitespace()
                .map(str::to_owned)
                .collect(),
        }
    }
}

fn replace_umlaut(s: &str) -> String {
    s.replace(['ü', 'Ü'], "v")
}

fn normalize_quanpin(s: &str) -> String {
    let mut bytes = replace_umlaut(s).to_ascii_lowercase().into_bytes();
    for i in 0..bytes.len().saturating_sub(1) {
        if b"jqxy".contains(&bytes[i]) && bytes[i + 1] == b'v' {
            bytes[i + 1] = b'u';
        }
    }
    for i in 0..bytes.len().saturating_sub(2) {
        if b"ln".contains(&bytes[i]) && &bytes[i + 1..=i + 2] == b"ue" {
            bytes[i + 1] = b'v';
        }
    }
    String::from_utf8(bytes).expect("ASCII substitutions preserve UTF-8")
}

fn valid_part(s: &str, semicolon: bool) -> bool {
    !s.is_empty()
        && s.bytes()
            .all(|b| b.is_ascii_alphabetic() || (semicolon && b == b';'))
}

fn aux_delimiter(s: &str) -> Option<(usize, char)> {
    let i = s.find(['[', '\x60'])?;
    s[..i]
        .bytes()
        .any(|b| b != b'\'')
        .then(|| (i, s.as_bytes()[i] as char))
}

fn span(s: impl Into<String>, start: usize, end: usize) -> SyllableSpan {
    SyllableSpan {
        syllable: s.into(),
        raw_start: start,
        raw_end: end,
    }
}

fn initial(key: u8) -> Option<&'static str> {
    Some(match key {
        b'b' => "b",
        b'p' => "p",
        b'm' => "m",
        b'f' => "f",
        b'd' => "d",
        b't' => "t",
        b'n' => "n",
        b'l' => "l",
        b'g' => "g",
        b'k' => "k",
        b'h' => "h",
        b'j' => "j",
        b'q' => "q",
        b'x' => "x",
        b'r' => "r",
        b'z' => "z",
        b'c' => "c",
        b's' => "s",
        b'y' => "y",
        b'w' => "w",
        b'v' => "zh",
        b'i' => "ch",
        b'u' => "sh",
        _ => return None,
    })
}

pub fn should_consume_semicolon_as_shuangpin(raw: &str, schema: &str) -> bool {
    if !has_schema(schema)
        || !get_schema(schema).uses_semicolon
        || raw.starts_with(['/', '='])
        || raw.contains(['[', '\x60'])
    {
        return false;
    }
    let bytes = raw.as_bytes();
    if bytes.len() >= 2
        && ((bytes[0] == b'U' && bytes[1..].iter().all(u8::is_ascii_hexdigit))
            || (bytes[0] == b'R' && (bytes[1].is_ascii_digit() || bytes[1] == b'.')))
    {
        return false;
    }
    let tail = raw.rsplit('\'').next().unwrap_or_default();
    valid_part(tail, true)
        && tail.len() % 2 == 1
        && b"bpmdtnljqxy".contains(&tail.as_bytes()[tail.len() - 1].to_ascii_lowercase())
}

impl Schemas {
    pub fn valid_syllables(&self) -> &HashSet<String> {
        &self.syllables
    }

    pub fn extend_valid_syllables(&mut self, extra: impl IntoIterator<Item = String>) {
        self.syllables.extend(
            extra
                .into_iter()
                .filter(|s| !matches!(s.as_str(), "" | "lue" | "nue")),
        );
    }

    fn segment_quanpin(&self, raw: &str, offset: usize) -> Vec<SyllableSpan> {
        let s = normalize_quanpin(raw);
        let n = s.len();
        let mut costs = vec![1_000_000_000; n + 1];
        let mut lengths = vec![1; n + 1];
        costs[n] = 0;
        for i in (0..n).rev() {
            for w in (1..=6.min(n - i)).rev() {
                if s.get(i..i + w)
                    .is_some_and(|sub| self.syllables.contains(sub))
                {
                    let cost = costs[i + w] + if w == 1 { 14 } else { 10 };
                    if cost < costs[i] {
                        costs[i] = cost;
                        lengths[i] = w;
                    }
                }
            }
            if matches!(s.get(i..i + 2), Some("zh" | "ch" | "sh")) && costs[i + 2] + 22 < costs[i] {
                costs[i] = costs[i + 2] + 22;
                lengths[i] = 2;
            }
            if costs[i + 1] + 25 < costs[i] {
                costs[i] = costs[i + 1] + 25;
                lengths[i] = 1;
            }
        }
        let mut spans = Vec::new();
        let mut i = 0;
        while i < n {
            let end = i + lengths[i];
            spans.push(span(&s[i..end], offset + i, offset + end));
            i = end;
        }
        spans
    }

    fn decode_pair(&self, pair: &str, id: &str) -> Option<String> {
        let first = pair.as_bytes()[0];
        let second = pair.as_bytes()[1];
        let (zero, finals) = match id {
            "microsoft" => (microsoft_zero_initials(pair), microsoft_finals(second)),
            "sogou" => (
                microsoft_zero_initials(pair),
                if second == b'v' {
                    &["ui"]
                } else {
                    microsoft_finals(second)
                },
            ),
            "ziranma" => (ziranma_zero_initials(pair), ziranma_finals(second)),
            _ => (xiaohe_zero_initials(pair), xiaohe_finals(second)),
        };
        if let Some(zero) = zero {
            return Some(zero.into());
        }
        if b"jqxy".contains(&first)
            && ((second == b'y' && matches!(id, "microsoft" | "sogou"))
                || (second == b'v' && id != "microsoft"))
        {
            return Some(format!("{}u", first as char));
        }
        if let Some(initial) = initial(first) {
            if let Some(decoded) = finals
                .iter()
                .map(|end| format!("{initial}{end}"))
                .find(|s| self.syllables.contains(s))
            {
                return Some(decoded);
            }
        }
        if matches!(id, "xiaohe" | "moqi") {
            return Some(
                match pair {
                    "jh" => "jiang",
                    "qh" => "qiang",
                    "xh" => "xiang",
                    _ => return None,
                }
                .into(),
            );
        }
        None
    }

    fn expand_shuangpin(&self, part: &str, id: &str, offset: usize) -> Vec<SyllableSpan> {
        let part = part.to_ascii_lowercase();
        let mut spans = Vec::new();
        let mut invalid = false;
        let mut i = 0;
        while i + 1 < part.len() {
            let pair = &part[i..i + 2];
            let s = self.decode_pair(pair, id).unwrap_or_else(|| {
                invalid = true;
                pair.replace(';', "ing")
            });
            spans.push(span(s, offset + i, offset + i + 2));
            i += 2;
        }
        if invalid && matches!(id, "xiaohe" | "moqi") {
            let shorthand: &[(&str, usize, usize)] = match part.as_str() {
                "xhfzvn" => &[
                    ("xiang", 0, 2),
                    ("feng", 2, 4),
                    ("zhi", 4, 5),
                    ("nai", 5, 6),
                ],
                "jttqvhhc" => &[
                    ("jin", 0, 1),
                    ("tian", 1, 2),
                    ("tian", 2, 3),
                    ("qi", 3, 4),
                    ("zhen", 4, 6),
                    ("hao", 6, 8),
                ],
                _ => &[],
            };
            if !shorthand.is_empty() {
                return shorthand
                    .iter()
                    .map(|&(s, start, end)| span(s, offset + start, offset + end))
                    .collect();
            }
        }
        if let Some(&key) = part.as_bytes().get(i) {
            if key != b';' {
                spans.push(span(
                    initial(key).unwrap_or(&part[i..]),
                    offset + i,
                    offset + i + 1,
                ));
            } else if let Some(last) = spans.last_mut() {
                last.raw_end += 1;
            }
        }
        spans
    }

    pub fn expand_input_by_schema(&self, raw: &str, id: &str) -> ExpandedInput {
        let normalized = replace_umlaut(raw);
        let schema = get_schema(id);
        let mut out = ExpandedInput {
            schema_id: schema.id,
            is_shuangpin: schema.is_shuangpin,
            ..ExpandedInput::default()
        };
        let mut main = normalized.as_str();
        if let Some((idx, delim)) = aux_delimiter(main) {
            out.aux_delim = Some(delim);
            out.aux_filter = Some(
                main[idx + 1..]
                    .bytes()
                    .filter(u8::is_ascii_alphabetic)
                    .map(|b| b.to_ascii_lowercase() as char)
                    .collect(),
            );
            main = &main[..idx];
        }
        let trailing_apos = main.len() > 1 && main.ends_with('\'');
        let mut tokens = Vec::new();
        let mut start = 0;
        for part in main.split('\'') {
            let end = start + part.len();
            if !part.is_empty() {
                if !valid_part(part, schema.uses_semicolon) {
                    out.spans.push(span(part, start, end));
                    tokens.push(part.to_owned());
                } else if schema.is_shuangpin {
                    let spans = self.expand_shuangpin(part, schema.id, start);
                    if spans.is_empty() {
                        if let Some(last) = out.spans.last_mut() {
                            last.raw_end = end;
                        } else {
                            out.spans.push(span(part, start, end));
                            tokens.push(part.to_owned());
                        }
                    } else {
                        out.spans.extend(spans);
                        tokens.extend(
                            (0..part.len())
                                .step_by(2)
                                .map(|i| part[i..(i + 2).min(part.len())].to_owned()),
                        );
                    }
                } else {
                    let spans = self.segment_quanpin(part, start);
                    tokens.extend(spans.iter().map(|s| s.syllable.clone()));
                    out.spans.extend(spans);
                }
            }
            start = end + 1;
        }
        let Some(last) = out.spans.last_mut() else {
            out.aux_delim = None;
            out.aux_filter = None;
            return out;
        };
        if trailing_apos || out.aux_delim.is_some() {
            last.raw_end = normalized.len();
        }
        out.syllables = out.spans.iter().map(|s| s.syllable.clone()).collect();
        out.clean_pinyin = out.syllables.concat();
        let joined = out.syllables.join("'");
        let mut suffix = String::new();
        if trailing_apos {
            suffix.push('\'');
        }
        if let (Some(delim), Some(filter)) = (out.aux_delim, &out.aux_filter) {
            suffix.push(delim);
            suffix.push_str(filter);
        }
        out.display_preedit = format!("{joined}{suffix}");
        out.inline_preedit = tokens.join(" ") + &suffix;
        out.expanded_pinyin = if schema.is_shuangpin {
            joined
        } else {
            normalize_quanpin(main)
        };
        out
    }

    pub fn delete_previous_syllable(&self, raw: &str, id: &str) -> String {
        if raw.starts_with(['/', '=']) {
            let trimmed = raw.trim_end_matches(ascii_whitespace);
            let end = trimmed.rfind(ascii_whitespace).unwrap_or(0);
            return trimmed[..end].trim_end_matches(ascii_whitespace).into();
        }
        if let Some((idx, _)) = aux_delimiter(raw) {
            return raw[..idx].into();
        }
        let trimmed = raw.trim_end_matches('\'');
        let expanded = self.expand_input_by_schema(trimmed, id);
        let Some(last) = expanded.spans.last() else {
            return String::new();
        };
        let mut cut = trimmed.len().saturating_sub(1).min(last.raw_start);
        while !trimmed.is_char_boundary(cut) {
            cut -= 1;
        }
        trimmed[..cut].trim_end_matches('\'').into()
    }
}
