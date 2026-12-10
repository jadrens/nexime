use std::collections::HashSet;

use serde_json::{json, Value};

use crate::common::{ascii_whitespace, is_hanzi};

const SYSTEM_PROMPT: &str = concat!(
    "你是输入法联想预测引擎。根据用户输入的上文，预测紧接着最可能输入的最多6个简短词、短语或标点符号",
    "（中文优先1-6字或全角标点如“？”“！”“，”“。”“～”“……”，英文1-3词或标点如\"?\"\"!\"）。",
    "若上文已是疑问句、感叹句或完整分句且末尾未加标点，请优先在候选中包含最匹配的标点符号（如“？”“！”）或语气词加标点（如“吗？”“呢？”“呀！”）。",
    "只返回JSON字符串数组，例如[\"？\",\"呢？\",\"词1\"]，不要任何解释、编号或重复上文末尾。",
);

pub fn build_chat_completions_body(
    model: &str,
    trailing_ctx: &str,
    include_enable_thinking: bool,
    append_no_think: bool,
) -> Value {
    let lower = model.to_ascii_lowercase();
    let reasoning = ["r1", "reasoner", "qwq", "think"]
        .iter()
        .any(|name| lower.contains(name));
    let suffix = if append_no_think { " /no_think" } else { "" };
    let mut body = json!({
        "model": model,
        "temperature": 0.2,
        "max_tokens": if reasoning { 256 } else { 160 },
        "messages": [
            {"role": "system", "content": format!("{SYSTEM_PROMPT}{suffix}")},
            {"role": "user", "content": format!("上文：{trailing_ctx}")},
        ]
    });
    if lower.contains("qwen3") && include_enable_thinking {
        body["enable_thinking"] = json!(false);
    }
    body
}

fn trim(text: &str) -> &str {
    text.trim_matches(ascii_whitespace)
}

fn strip_think(input: &str) -> String {
    let lowercase = input.to_ascii_lowercase();
    let mut output = String::new();
    let mut pos = 0;
    while let Some(offset) = lowercase[pos..].find("<think") {
        let start = pos + offset;
        let after = start + "<think".len();
        if lowercase
            .as_bytes()
            .get(after)
            .is_some_and(|&b| b != b'>' && !ascii_whitespace(char::from(b)))
        {
            output.push_str(&input[pos..after]);
            pos = after;
            continue;
        }
        output.push_str(&input[pos..start]);
        let Some(close) = lowercase[after..].find("</think>") else {
            pos = input.len();
            break;
        };
        pos = after + close + "</think>".len();
    }
    output.push_str(&input[pos..]);
    let lowercase = output.to_ascii_lowercase();
    let mut cleaned = String::new();
    let mut pos = 0;
    for (start, _) in lowercase.match_indices("</think>") {
        cleaned.push_str(&output[pos..start]);
        pos = start + "</think>".len();
    }
    cleaned.push_str(&output[pos..]);
    trim(&cleaned).to_owned()
}

fn strip_fence(input: &str) -> &str {
    let input = trim(input);
    let Some((_, fenced)) = input.split_once("```") else {
        return input;
    };
    let body = fenced
        .trim_start_matches(|c: char| c.is_ascii_alphanumeric() || c == ' ' || c == '\t')
        .trim_start_matches(['\r', '\n']);
    trim(body.split_once("```").map_or(body, |(text, _)| text))
}

fn strip_quotes(mut input: &str) -> &str {
    const PAIRS: [(&str, &str); 8] = [
        ("\"", "\""),
        ("'", "'"),
        ("`", "`"),
        ("“", "”"),
        ("‘", "’"),
        ("「", "」"),
        ("『", "』"),
        ("《", "》"),
    ];
    input = trim(input);
    while let Some(inner) = PAIRS
        .iter()
        .find_map(|(open, close)| input.strip_prefix(open)?.strip_suffix(close))
    {
        input = trim(inner);
    }
    input
}

fn items(value: &Value) -> Option<Vec<String>> {
    let entries = value.as_array().or_else(|| {
        ["suggestions", "candidates", "items", "words", "next"]
            .iter()
            .find_map(|key| value.get(key)?.as_array())
    })?;
    Some(
        entries
            .iter()
            .filter_map(|entry| {
                let text = entry.as_str().or_else(|| {
                    ["text", "word", "suggestion"]
                        .iter()
                        .find_map(|key| entry.get(key)?.as_str())
                })?;
                Some(text.to_owned())
            })
            .collect(),
    )
}

fn standalone_punctuation(s: &str) -> bool {
    matches!(
        s,
        "？" | "?"
            | "？？"
            | "？！"
            | "?!"
            | "！"
            | "!"
            | "！！"
            | "，"
            | ","
            | "。"
            | "."
            | "～"
            | "~"
            | "……"
            | "…"
            | "："
            | ":"
            | "；"
            | ";"
            | "、"
            | "——"
    )
}

fn strip_list_prefix(input: &str) -> &str {
    let input = trim(input);
    if let Some(rest) = input
        .strip_prefix(['-', '*'])
        .filter(|rest| rest.starts_with(ascii_whitespace))
    {
        return trim(rest);
    }
    if let Some(rest) = input.strip_prefix([
        '•', '·', '—', '–', '①', '②', '③', '④', '⑤', '⑥', '⑦', '⑧', '⑨', '⑩',
    ]) {
        return trim(rest);
    }
    let rest = input.trim_start_matches(|c: char| c.is_ascii_digit());
    if let Some(rest) = rest
        .trim_start_matches(' ')
        .strip_prefix(['.', ')', ':', '、', '：'])
        .filter(|_| rest.len() < input.len())
    {
        return trim(rest);
    }
    input
}

fn assistant_items(content: &str) -> Vec<String> {
    let no_think = strip_think(content);
    let cleaned = strip_fence(&no_think);
    if let Some(parsed) = serde_json::from_str(cleaned).ok().as_ref().and_then(items) {
        return parsed;
    }
    let array_items = cleaned
        .find('[')
        .zip(cleaned.rfind(']'))
        .filter(|(first, last)| first < last)
        .and_then(|(first, last)| serde_json::from_str(&cleaned[first..=last]).ok())
        .as_ref()
        .and_then(items);
    if let Some(parsed) = array_items {
        return parsed;
    }
    cleaned
        .lines()
        .filter_map(|line| {
            let mut item = strip_list_prefix(line);
            if !standalone_punctuation(item) {
                item = item.trim_end_matches([',', ';']);
                if let Some(rest) = ['，', '、', '；']
                    .iter()
                    .find_map(|&suffix| item.strip_suffix(suffix))
                {
                    item = rest;
                }
            }
            let item = trim(item);
            (!item.is_empty()).then(|| item.to_owned())
        })
        .collect()
}

fn extract_items(raw: &str) -> Vec<String> {
    let Ok(root) = serde_json::from_str::<Value>(raw) else {
        return assistant_items(raw);
    };
    let Some(choice) = root
        .get("choices")
        .and_then(Value::as_array)
        .and_then(|arr| arr.first())
    else {
        return items(&root).unwrap_or_default();
    };
    let content = match choice.get("message").filter(|message| message.is_object()) {
        Some(message) => match message.get("content") {
            Some(Value::String(text)) => text.clone(),
            Some(Value::Array(parts)) => parts
                .iter()
                .filter_map(|part| part.as_str().or_else(|| part.get("text")?.as_str()))
                .collect(),
            _ => String::new(),
        },
        None => choice
            .get("text")
            .and_then(Value::as_str)
            .unwrap_or_default()
            .to_owned(),
    };
    assistant_items(&content)
}

fn is_noise(candidate: &str, lower: &str) -> bool {
    candidate
        .bytes()
        .any(|b| b < 0x20 || b == 0x7f || b"{}[]`<>".contains(&b))
        || matches!(
            lower,
            "null" | "undefined" | "none" | "n/a" | "na" | "nil" | "empty" | "无" | "暂无" | "略"
        )
        || [
            "作为ai",
            "作为一个ai",
            "抱歉",
            "很抱歉",
            "无法预测",
            "以下是",
            "好的，",
            "好的,",
            "当然，",
            "当然,",
            "根据上文",
        ]
        .iter()
        .any(|prefix| lower.starts_with(prefix))
        || candidate.chars().count() > 24
        || (!standalone_punctuation(candidate)
            && !candidate.chars().any(|c| {
                c.is_ascii_alphanumeric()
                    || is_hanzi(c)
                    || matches!(c as u32, 0x00c0..=0x024f | 0x3040..=0x30ff | 0xac00..=0xd7af)
            }))
}

pub fn parse_suggestions_from_completion(
    raw_response: &str,
    trailing_ctx: &str,
    limit: usize,
) -> Vec<String> {
    if limit == 0 || trim(raw_response).is_empty() {
        return Vec::new();
    }
    let ctx = trim(trailing_ctx);
    let ctx_lower = ctx.to_ascii_lowercase();
    let strip_context_prefix = ctx.chars().count() >= 2;
    let mut seen = HashSet::new();
    extract_items(trim(raw_response))
        .into_iter()
        .filter_map(|item| {
            let normalized = strip_think(&item).replace(['\r', '\n', '\t'], " ");
            let mut candidate = strip_quotes(&normalized);
            if let Some(rest) = candidate
                .strip_prefix(ctx)
                .filter(|s| strip_context_prefix && !s.is_empty())
            {
                candidate = trim(rest);
            }
            let lower = candidate.to_ascii_lowercase();
            if candidate.is_empty()
                || is_noise(candidate, &lower)
                || (!ctx.is_empty()
                    && (ctx_lower == lower
                        || ctx.ends_with(candidate)
                        || (lower.len() >= 2 && ctx_lower.ends_with(&lower))))
                || !seen.insert(candidate.to_owned())
            {
                return None;
            }
            Some(candidate.to_owned())
        })
        .take(limit)
        .collect()
}
