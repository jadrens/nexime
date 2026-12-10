use crate::common::{ascii_whitespace, utf8_tail_codepoints};

use super::Key;

const LIMIT: usize = 96;

#[derive(Default)]
pub(super) struct Context {
    surrounding: String,
    rolling: String,
    double_quote_opened: bool,
    single_quote_opened: bool,
}

fn append_tail(buffer: &mut String, text: &str) {
    buffer.push_str(text);
    let skip = buffer.len() - utf8_tail_codepoints(buffer, LIMIT).len();
    buffer.drain(..skip);
}

impl Context {
    pub(super) fn update_surrounding(&mut self, text: &str, global: &str) {
        let text = utf8_tail_codepoints(text, LIMIT);
        if text.is_empty() {
            self.surrounding.clear();
            return;
        }
        let base = if self.rolling.is_empty() {
            global
        } else {
            &self.rolling
        };
        let normalize = |value: &str| {
            value
                .chars()
                .filter(|c| !ascii_whitespace(*c))
                .collect::<String>()
        };
        let normalized = normalize(text);
        if base.len() > text.len()
            && !normalized.is_empty()
            && normalize(base).ends_with(&normalized)
        {
            self.surrounding = utf8_tail_codepoints(base, LIMIT).into();
        } else {
            self.surrounding = text.into();
            self.rolling = text.into();
        }
    }

    pub(super) fn append(&mut self, text: &str, global: &mut String) {
        if text.is_empty() {
            return;
        }
        append_tail(&mut self.rolling, text);
        if !self.surrounding.is_empty() {
            append_tail(&mut self.surrounding, text);
        }
        append_tail(global, text);
    }

    pub(super) fn effective(&self, global: &str, partial: &str) -> String {
        let base = [&self.surrounding[..], &self.rolling, global]
            .into_iter()
            .find(|s| !s.is_empty())
            .unwrap_or("");
        let overlap = partial
            .char_indices()
            .map(|(i, ch)| i + ch.len_utf8())
            .rfind(|&i| base.ends_with(&partial[..i]))
            .unwrap_or(0);
        let mut out = base.to_owned();
        append_tail(&mut out, &partial[overlap..]);
        out
    }

    pub(super) fn track_passthrough(&mut self, key: Key, global: &mut String) {
        match key {
            Key::Backspace => {
                self.surrounding.pop();
                self.rolling.pop();
                global.pop();
            }
            Key::Space => self.append(" ", global),
            Key::Char(ch @ '!'..='~') => self.append(ch.encode_utf8(&mut [0; 4]), global),
            _ => {}
        }
    }

    pub(super) fn punctuation(&mut self, ch: char, composing: bool) -> Option<&'static str> {
        Some(match ch {
            ',' => "，",
            '.' => "。",
            '?' => "？",
            '!' => "！",
            ';' => "；",
            ':' => "：",
            '(' => "（",
            ')' => "）",
            '<' => "《",
            '>' => "》",
            '\\' => "、",
            '[' => "【",
            ']' => "】",
            '$' => "￥",
            '^' => "……",
            '_' => "——",
            '"' => {
                self.double_quote_opened = !self.double_quote_opened;
                if self.double_quote_opened {
                    "“"
                } else {
                    "”"
                }
            }
            '\'' if !composing => {
                self.single_quote_opened = !self.single_quote_opened;
                if self.single_quote_opened {
                    "‘"
                } else {
                    "’"
                }
            }
            _ => return None,
        })
    }
}
