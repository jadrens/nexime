use std::collections::HashSet;

use serde_json::Value;

use crate::{common::is_hanzi, protocol::CandidateItem};

const MAX_RESPONSE_BYTES: usize = 32 * 1024;
const MAX_CANDIDATES: usize = 5;

pub trait CloudTransport {
    fn get(&self, host: &str, path: &str, cancelled: &dyn Fn() -> bool) -> Option<String>;
}

impl<F> CloudTransport for F
where
    F: Fn(&str, &str, &dyn Fn() -> bool) -> Option<String>,
{
    fn get(&self, host: &str, path: &str, cancelled: &dyn Fn() -> bool) -> Option<String> {
        self(host, path, cancelled)
    }
}

fn parse_cloud(
    body: &str,
    provider: &str,
    syllables: &[String],
    query: &str,
) -> Option<Vec<CandidateItem>> {
    if body.len() > MAX_RESPONSE_BYTES {
        return None;
    }
    let json = if provider == "bing" {
        body.get(body.find('{')?..=body.rfind('}')?)?
    } else {
        body
    };
    let root: Value = serde_json::from_str(json).ok()?;
    let lengths: &[Value];
    let words: Vec<&Value> = match provider {
        "google" => {
            if root[0] != "SUCCESS" {
                return None;
            }
            lengths = root[1][0][3]["matched_length"]
                .as_array()
                .map_or(&[], Vec::as_slice);
            root[1][0][1].as_array()?.iter().collect()
        }
        "baidu" => {
            lengths = &[];
            root["g"]
                .as_array()?
                .iter()
                .filter_map(|r| r.get("q"))
                .collect()
        }
        _ => {
            lengths = &[];
            root["AS"]["Results"]
                .as_array()?
                .iter()
                .filter_map(|r| r["Suggests"].as_array())
                .flatten()
                .filter_map(|r| r.get("Txt"))
                .collect()
        }
    };
    let mut seen = HashSet::new();
    Some(
        words
            .into_iter()
            .enumerate()
            .filter_map(|(i, word)| {
                let word = word.as_str()?.trim_matches([' ', '\t', '\r', '\n']);
                let han = word.chars().filter(|&c| is_hanzi(c)).count();
                if han == 0
                    || !word
                        .chars()
                        .all(|c| is_hanzi(c) || c.is_ascii_alphanumeric())
                {
                    return None;
                }
                let consumed = if let Some(matched) = lengths.get(i).filter(|v| !v.is_null()) {
                    let length = usize::try_from(matched.as_u64()?).ok()?;
                    if length == 0 {
                        return None;
                    }
                    let prefix = query.get(..length)?.replace('\'', "");
                    let mut expanded = String::new();
                    let index = syllables.iter().position(|s| {
                        expanded.push_str(s);
                        expanded.len() >= prefix.len()
                    })?;
                    if expanded != prefix {
                        return None;
                    }
                    index + 1
                } else if provider == "google" && han == word.chars().count() {
                    han.min(syllables.len())
                } else {
                    syllables.len()
                };
                if (provider != "google" && han != consumed) || !seen.insert(word) {
                    return None;
                }
                Some(CandidateItem {
                    text: word.into(),
                    source: "cloud_pinyin".into(),
                    comment: "云".into(),
                    consumed_syllables: consumed as i32,
                    ..CandidateItem::default()
                })
            })
            .collect(),
    )
}

pub fn lookup_cloud_pinyin(
    transport: &dyn CloudTransport,
    cancelled: &dyn Fn() -> bool,
    provider: &str,
    syllables: &[String],
    delimited: bool,
    filter: impl Fn(&mut Vec<CandidateItem>),
) -> Vec<CandidateItem> {
    if syllables.is_empty() || cancelled() {
        return Vec::new();
    }
    let clean = syllables.concat();
    if !clean.bytes().all(|b| b.is_ascii_lowercase()) {
        return Vec::new();
    }
    let google = if delimited {
        syllables.join("'")
    } else {
        clean.clone()
    };
    for name in ["baidu", "bing", "google"] {
        if cancelled() {
            return Vec::new();
        }
        if provider != "auto" && provider != name {
            continue;
        }
        let (host, path) = match name {
            "baidu" => ("www.baidu.com", format!("/sugrec?prod=pc&wd={clean}")),
            "bing" => (
                "api.bing.com",
                format!("/qsonhs.aspx?type=cb&mkt=zh-CN&q={clean}"),
            ),
            _ => (
                "inputtools.google.com",
                format!(
                "/request?text={}&itc=zh-t-i0-pinyin&num=5&cp=0&cs=1&ie=utf-8&oe=utf-8&app=nexime",
                google.replace('\'', "%27")
            ),
            ),
        };
        let Some(body) = transport.get(host, &path, cancelled) else {
            continue;
        };
        if cancelled() {
            continue;
        }
        let Some(mut words) = parse_cloud(
            &body,
            name,
            syllables,
            if name == "google" { &google } else { &clean },
        ) else {
            continue;
        };
        if !words.is_empty() {
            filter(&mut words);
        }
        if !words.is_empty() {
            words.truncate(MAX_CANDIDATES);
            for (i, word) in words.iter_mut().enumerate() {
                word.score = (MAX_CANDIDATES - i) as f64;
            }
            return words;
        }
    }
    Vec::new()
}
