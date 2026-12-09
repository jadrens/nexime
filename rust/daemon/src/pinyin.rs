use std::collections::BTreeSet;

#[derive(Debug, Default, PartialEq, Eq)]
pub struct ParsedPinyin {
    pub py_clean: String,
    pub chunks: Vec<String>,
    pub boundaries: BTreeSet<usize>,
}

pub fn normalize_umlaut_lower(raw: &str) -> String {
    raw.chars()
        .map(|c| match c {
            'ü' | 'Ü' => 'v',
            _ => c.to_ascii_lowercase(),
        })
        .collect()
}

pub fn norm_syl(raw: &str) -> String {
    normalize_umlaut_lower(raw)
        .chars()
        .filter(char::is_ascii_alphanumeric)
        .collect()
}

fn whitespace(c: char) -> bool {
    matches!(c, ' ' | '\t' | '\r' | '\n')
}

fn separator(c: char) -> bool {
    whitespace(c) || c == '\''
}

pub fn parse_py_input(raw: &str) -> ParsedPinyin {
    let mut result = ParsedPinyin {
        chunks: raw
            .split(separator)
            .map(norm_syl)
            .filter(|s| !s.is_empty())
            .collect(),
        ..Default::default()
    };
    for (index, chunk) in result.chunks.iter().enumerate() {
        result.py_clean.push_str(chunk);
        if index + 1 < result.chunks.len() {
            result.boundaries.insert(result.py_clean.len());
        }
    }
    result
}

fn tokenize(
    raw: &str,
    separator: fn(char) -> bool,
    mut letters: impl FnMut(&str, &mut Vec<String>),
) -> Vec<String> {
    let raw = normalize_umlaut_lower(raw);
    let mut iter = raw.char_indices().peekable();
    let mut tokens = Vec::new();
    while let Some((start, c)) = iter.next() {
        if separator(c) {
            continue;
        }
        let alpha = c.is_ascii_lowercase();
        while iter
            .peek()
            .is_some_and(|&(_, next)| !separator(next) && next.is_ascii_lowercase() == alpha)
        {
            iter.next();
        }
        let chunk = &raw[start..iter.peek().map_or(raw.len(), |&(i, _)| i)];
        if alpha {
            letters(chunk, &mut tokens);
        } else {
            tokens.push(chunk.to_owned());
        }
    }
    tokens
}

pub fn segment_pinyin(raw: &str, syllables: &BTreeSet<String>) -> Vec<String> {
    tokenize(raw, separator, |mut chunk, tokens| {
        while !chunk.is_empty() {
            let width = (2..=6.min(chunk.len()))
                .rev()
                .find(|&width| syllables.contains(&chunk[..width]))
                .unwrap_or(1);
            tokens.push(format!("<py:{}>", &chunk[..width]));
            chunk = &chunk[width..];
        }
    })
}

pub fn segment_chiboard_keys(raw: &str) -> Vec<String> {
    let mut tokens = Vec::new();
    for word in raw.split(whitespace).filter(|s| !s.is_empty()) {
        if !tokens.is_empty() {
            tokens.push(" ".to_owned());
        }
        tokens.extend(tokenize(
            word,
            |_| false,
            |chunk, tokens| {
                tokens.extend(chunk.chars().map(|c| format!("<py:{c}>")));
            },
        ));
    }
    tokens
}

pub fn fuzzy_canonical_str(clean: &str) -> String {
    let mut chars = clean.chars().peekable();
    let mut flat = String::new();
    while let Some(c) = chars.next() {
        flat.push(c);
        if matches!(c, 'z' | 'c' | 's') && chars.peek() == Some(&'h') {
            chars.next();
        }
    }
    let mut chars = flat.chars().peekable();
    let mut result = String::new();
    while let Some(c) = chars.next() {
        result.push(c);
        if matches!(c, 'a' | 'e' | 'i') && chars.peek() == Some(&'n') {
            result.push(chars.next().unwrap());
            if chars.peek() == Some(&'g') {
                chars.next();
            }
        }
    }
    result.replace("lve", "lue").replace("nve", "nue")
}

pub fn is_hanzi(c: char) -> bool {
    matches!(c as u32, 0x3007 | 0x3400..=0x4DBF | 0x4E00..=0x9FFF |
        0xF900..=0xFAFF | 0x20000..=0x2EE5F | 0x2F800..=0x2FA1F | 0x30000..=0x323AF)
}

pub fn jianpin_of_syls(word: &str, syllables: &[String]) -> String {
    word.chars()
        .zip(syllables)
        .filter_map(|(c, syllable)| match c {
            _ if is_hanzi(c) => syllable.chars().next(),
            _ if c.is_ascii_alphanumeric() => Some(c.to_ascii_lowercase()),
            _ => None,
        })
        .collect()
}

pub fn utf8_tail(s: &str, max_chars: usize) -> &str {
    &s[s.char_indices()
        .rev()
        .nth(max_chars)
        .map_or(0, |(i, c)| i + c.len_utf8())..]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_explicit_boundaries_and_umlaut() {
        let parsed = parse_py_input(" XI'an\tLÜ-4 ");
        assert_eq!(parsed.py_clean, "xianlv4");
        assert_eq!(parsed.chunks, ["xi", "an", "lv4"]);
        assert_eq!(parsed.boundaries, BTreeSet::from([2, 4]));
    }

    #[test]
    fn tokenizes_pinyin_and_chiboard() {
        let syllables = ["zhong".into(), "xi".into(), "an".into(), "xian".into()].into();
        assert_eq!(
            segment_pinyin("ZHONG xi'an xian 你!", &syllables),
            ["<py:zhong>", "<py:xi>", "<py:an>", "<py:xian>", "你!"]
        );
        assert_eq!(
            segment_chiboard_keys("  Nİ  lv'4 "),
            ["<py:n>", "İ", " ", "<py:l>", "<py:v>", "'4"]
        );
    }

    #[test]
    fn canonicalizes_fuzzy_pinyin_and_handles_hanzi_codepoints() {
        assert_eq!(
            fuzzy_canonical_str("zhangchengxinglvenve"),
            "zancenxinluenue"
        );
        assert_eq!(utf8_tail("A你好𠮷", 2), "好𠮷");
        assert_eq!(utf8_tail("A你好𠮷", 0), "");
        assert_eq!(
            jianpin_of_syls("𠮷A你", &["ji".into(), "a".into(), "ni".into()]),
            "jan"
        );
    }
}
