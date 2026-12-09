use std::collections::{HashMap, HashSet};
use std::sync::OnceLock;

use crate::protocol::CandidateItem;

struct ScriptMap {
    chars: HashMap<char, &'static str>,
    phrases: HashMap<&'static str, &'static str>,
    starts: HashSet<char>,
    max: usize,
}

impl ScriptMap {
    fn new() -> Self {
        Self {
            chars: HashMap::new(),
            phrases: HashMap::new(),
            starts: HashSet::new(),
            max: 2,
        }
    }

    fn add(&mut self, key: &'static str, value: &'static str, phrase: bool) {
        let len = key.chars().count();
        if value.is_empty() || len == 0 || (phrase && len == 1) {
            return;
        }
        let first = key.chars().next().unwrap();
        if len == 1 {
            self.chars.insert(first, value);
        } else {
            self.phrases.insert(key, value);
            self.starts.insert(first);
            if phrase {
                self.max = self.max.max(len);
            }
        }
    }

    fn convert(&self, text: &str) -> String {
        if !text
            .chars()
            .any(|c| self.chars.contains_key(&c) || self.starts.contains(&c))
        {
            return text.into();
        }
        let mut out = String::with_capacity(text.len());
        let chars: Vec<_> = text.char_indices().collect();
        let mut i = 0;
        while i < chars.len() {
            let (start, c) = chars[i];
            if self.starts.contains(&c) {
                let possible = (2..=self.max.min(chars.len() - i)).rev();
                if let Some((n, replacement)) = possible
                    .filter_map(|n| {
                        let end = chars.get(i + n).map_or(text.len(), |&(pos, _)| pos);
                        self.phrases.get(&text[start..end]).map(|r| (n, *r))
                    })
                    .next()
                {
                    out.push_str(replacement);
                    i += n;
                    continue;
                }
            }
            if let Some(replacement) = self.chars.get(&c) {
                out.push_str(replacement);
            } else {
                out.push(c);
            }
            i += 1;
        }
        out
    }
}

fn tables() -> &'static [ScriptMap; 2] {
    static TABLES: OnceLock<[ScriptMap; 2]> = OnceLock::new();
    TABLES.get_or_init(|| {
        let mut maps = [ScriptMap::new(), ScriptMap::new()];
        for chunk in include_str!("../../../windows/engine/chinese_script_data.inc")
            .split("R\"NEXCC(")
            .skip(1)
        {
            let Some((data, _)) = chunk.split_once(")NEXCC\"") else {
                continue;
            };
            for line in data.lines() {
                let mut fields = line.splitn(3, '\t');
                if let (Some(tag), Some(key), Some(value)) =
                    (fields.next(), fields.next(), fields.next())
                {
                    match tag {
                        "TC" | "TP" => maps[0].add(key, value, tag == "TP"),
                        "SC" | "SP" => maps[1].add(key, value, tag == "SP"),
                        _ => {}
                    }
                }
            }
        }
        maps
    })
}

pub fn normalize_chinese_script(text: &str, script: &str) -> String {
    tables()[usize::from(script == "traditional")].convert(text)
}

pub fn normalize_candidate_script(candidate: &mut CandidateItem, script: &str) {
    if matches!(
        candidate.source.as_str(),
        "raw_fallback" | "rime_tool" | "mixed_en"
    ) || candidate.source.starts_with("en_")
        || (script != "traditional"
            && matches!(candidate.source.as_str(), "single_chars" | "single_char")
            && candidate.text.chars().count() == 1)
    {
        return;
    }
    candidate.text = normalize_chinese_script(&candidate.text, script);
}
