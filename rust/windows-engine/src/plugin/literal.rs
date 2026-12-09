use serde_json::{Map, Value};

struct Parser<'a>(&'a str);

fn ident(c: char) -> bool {
    c.is_ascii_alphanumeric() || matches!(c, '_' | '$' | '-')
}

impl<'a> Parser<'a> {
    fn spaces(&mut self) {
        loop {
            self.0 = self.0.trim_start_matches(crate::common::ascii_whitespace);
            self.0 = if let Some(rest) = self.0.strip_prefix("//") {
                rest.find('\n').map_or("", |i| &rest[i..])
            } else if let Some(rest) = self.0.strip_prefix("/*") {
                rest.split_once("*/").map_or("", |(_, rest)| rest)
            } else {
                break;
            };
        }
    }

    fn take(&mut self, prefix: &str) -> bool {
        if let Some(rest) = self.0.strip_prefix(prefix) {
            self.0 = rest;
            true
        } else {
            false
        }
    }

    fn peek(&self) -> Option<char> {
        self.0.chars().next()
    }

    fn bump(&mut self) -> Option<char> {
        let c = self.peek()?;
        self.0 = &self.0[c.len_utf8()..];
        Some(c)
    }

    fn run(&mut self, valid: impl Fn(char) -> bool) -> &'a str {
        let end = self.0.find(|c| !valid(c)).unwrap_or(self.0.len());
        let (run, rest) = self.0.split_at(end);
        self.0 = rest;
        run
    }

    fn quoted(&mut self) -> Option<String> {
        let quote = self.bump()?;
        let mut out = String::new();
        loop {
            let c = self.bump()?;
            if c == quote {
                return Some(out);
            }
            if c != '\\' {
                out.push(c);
                continue;
            }
            out.push(match self.bump()? {
                'n' => '\n',
                'r' => '\r',
                't' => '\t',
                'b' => '\x08',
                'f' => '\x0c',
                'u' => {
                    if let Some(cp) = self
                        .0
                        .get(..4)
                        .and_then(|s| u32::from_str_radix(s, 16).ok())
                    {
                        self.0 = &self.0[4..];
                        char::from_u32(cp).unwrap_or(char::REPLACEMENT_CHARACTER)
                    } else {
                        'u'
                    }
                }
                other => other,
            });
        }
    }

    fn expression(&mut self) -> Option<Value> {
        let mut nesting = [0i32; 3];
        loop {
            self.spaces();
            let Some(c) = self.peek() else { break };
            if matches!(c, '\'' | '"' | '`') {
                self.quoted()?;
                continue;
            }
            if matches!(c, ',' | '}' | ')' | ']') && nesting == [0; 3] {
                break;
            }
            match c {
                '{' => nesting[0] += 1,
                '}' => nesting[0] -= 1,
                '(' => nesting[1] += 1,
                ')' => nesting[1] -= 1,
                '[' => nesting[2] += 1,
                ']' => nesting[2] -= 1,
                _ => {}
            }
            self.bump();
        }
        Some(Value::String("__js_fn__".into()))
    }

    fn object(&mut self, depth: usize) -> Option<Value> {
        if depth > 48 || !self.take("{") {
            return None;
        }
        let mut fields = Map::new();
        loop {
            self.spaces();
            if self.take("}") {
                return Some(Value::Object(fields));
            }
            if self.take(",") {
                continue;
            }
            let before = self.0;
            let mut key = match self.peek()? {
                '\'' | '"' | '`' => self.quoted()?,
                c if ident(c) => self.run(ident).into(),
                _ => {
                    self.take("...");
                    self.expression()?;
                    if self.0 == before {
                        return None;
                    }
                    continue;
                }
            };
            self.spaces();
            if key == "async"
                && self
                    .peek()
                    .is_some_and(|c| c.is_ascii_alphabetic() || matches!(c, '_' | '$'))
            {
                key = self.run(ident).into();
                self.spaces();
            }
            let value = if self.take(":") {
                self.value(depth + 1)?
            } else if self.0.starts_with('(') {
                self.expression()?
            } else {
                Value::Null
            };
            fields.insert(key, value);
        }
    }

    fn array(&mut self, depth: usize) -> Option<Value> {
        if depth > 48 || !self.take("[") {
            return None;
        }
        let mut items = Vec::new();
        loop {
            self.spaces();
            if self.take("]") {
                return Some(Value::Array(items));
            }
            if self.take(",") {
                continue;
            }
            let before = self.0;
            items.push(self.value(depth + 1)?);
            if self.0 == before {
                return None;
            }
        }
    }

    fn value(&mut self, depth: usize) -> Option<Value> {
        self.spaces();
        Some(match self.peek()? {
            '{' => self.object(depth)?,
            '[' => self.array(depth)?,
            '\'' | '"' | '`' => Value::String(self.quoted()?),
            '/' => {
                self.bump();
                let mut pattern = String::new();
                let mut class = false;
                loop {
                    let c = self.bump()?;
                    match c {
                        '/' if !class => break,
                        '[' => class = true,
                        ']' => class = false,
                        '\\' => {
                            pattern.push(c);
                            pattern.push(self.bump()?);
                            continue;
                        }
                        _ => {}
                    }
                    pattern.push(c);
                }
                self.run(|c| c.is_ascii_alphabetic());
                Value::String(pattern)
            }
            c if c.is_ascii_digit() || matches!(c, '+' | '-') => {
                let signed = self.bump()?;
                let rest = self.run(|c| c.is_ascii_digit() || "_.eE+-".contains(c));
                let number = format!("{signed}{rest}").replace('_', "");
                let number = number.strip_prefix('+').unwrap_or(&number);
                number.parse::<i64>().map_or_else(
                    |_| {
                        number
                            .parse::<f64>()
                            .ok()
                            .and_then(serde_json::Number::from_f64)
                            .map_or(Value::from(0), Value::Number)
                    },
                    Value::from,
                )
            }
            _ => {
                let before = self.0;
                let id = self.run(ident);
                self.spaces();
                if !self.0.starts_with("=>") {
                    match id {
                        "true" => return Some(Value::Bool(true)),
                        "false" => return Some(Value::Bool(false)),
                        "null" | "undefined" => return Some(Value::Null),
                        _ => {}
                    }
                }
                self.0 = before;
                self.expression()?
            }
        })
    }
}

pub(super) fn parse(source: &str) -> Option<Value> {
    let mut p = Parser(source);
    p.spaces();
    p.object(0)
}

pub(super) fn find_root(source: &str) -> Option<&str> {
    for (i, marker) in source.match_indices("definePlugin") {
        let before = &source[..i];
        if before
            .chars()
            .next_back()
            .is_some_and(|c| ident(c) && c != '-')
            || before.trim_end().ends_with("function")
        {
            continue;
        }
        let mut p = Parser(&source[i + marker.len()..]);
        p.spaces();
        if p.take("(") {
            p.spaces();
            if p.0.starts_with('{') {
                return Some(p.0);
            }
        }
    }
    ["export default", "module.exports"]
        .into_iter()
        .find_map(|marker| {
            let (_, rest) = source.split_once(marker)?;
            Some(&rest[rest.find('{')?..])
        })
}
