use crate::common::ascii_whitespace;

pub(super) fn evaluate(input: &str) -> Option<f64> {
    let mut parser = Parser(input);
    let value = parser.expression(0)?;
    (parser.rest().is_empty() && value.is_finite()).then_some(value)
}

struct Parser<'a>(&'a str);

impl<'a> Parser<'a> {
    fn rest(&mut self) -> &'a str {
        self.0 = self.0.trim_start_matches(ascii_whitespace);
        self.0
    }

    fn consume(&mut self, prefix: &str) -> bool {
        if let Some(rest) = self.rest().strip_prefix(prefix) {
            self.0 = rest;
            true
        } else {
            false
        }
    }

    fn take(&mut self, predicate: impl Fn(char) -> bool) -> &'a str {
        let input = self.0;
        self.0 = input.trim_start_matches(predicate);
        &input[..input.len() - self.0.len()]
    }

    fn expression(&mut self, depth: usize) -> Option<f64> {
        let mut result = self.term(depth)?;
        loop {
            if self.consume("+") {
                result += self.term(depth)?;
            } else if self.consume("-") {
                result -= self.term(depth)?;
            } else {
                return Some(result);
            }
        }
    }

    fn term(&mut self, depth: usize) -> Option<f64> {
        let mut result = self.unary(depth)?;
        loop {
            if !self.rest().starts_with("**") && self.consume("*") {
                result *= self.unary(depth)?;
            } else if self.consume("/") {
                let divisor = self.unary(depth)?;
                if divisor.abs() < 1e-18 {
                    return None;
                }
                result /= divisor;
            } else if self.consume("%") {
                let divisor = self.unary(depth)?;
                if divisor.abs() < 1e-18 {
                    return None;
                }
                result %= divisor;
            } else {
                return Some(result);
            }
        }
    }

    fn unary(&mut self, depth: usize) -> Option<f64> {
        if depth >= 64 {
            return None;
        }
        if self.consume("+") {
            return self.unary(depth + 1);
        }
        if self.consume("-") {
            return Some(-self.unary(depth + 1)?);
        }
        let base = self.primary(depth)?;
        if self.consume("^") || self.consume("**") {
            return Some(base.powf(self.unary(depth + 1)?));
        }
        Some(base)
    }

    fn primary(&mut self, depth: usize) -> Option<f64> {
        if self.consume("(") {
            let result = self.expression(depth + 1)?;
            return self.consume(")").then_some(result);
        }
        match self.rest().as_bytes().first()? {
            b'0'..=b'9' | b'.' => self.number(),
            b'a'..=b'z' | b'A'..=b'Z' | b'_' => self.identifier(depth),
            _ => None,
        }
    }

    fn number(&mut self) -> Option<f64> {
        let start = self.0;
        if matches!(
            start.as_bytes().get(..2),
            Some(b"0x" | b"0X" | b"0b" | b"0B")
        ) {
            let radix = if matches!(start.as_bytes()[1], b'x' | b'X') {
                16
            } else {
                2
            };
            self.0 = &start[2..];
            let digits = self.take(|c| c.is_digit(radix));
            if digits.is_empty() {
                return None;
            }
            let number = digits.chars().fold(0_u64, |n, ch| {
                n.wrapping_mul(u64::from(radix))
                    .wrapping_add(u64::from(ch.to_digit(radix).unwrap()))
            });
            return Some(number as f64);
        }
        self.take(|c| c.is_ascii_digit());
        if let Some(tail) = self.0.strip_prefix('.') {
            self.0 = tail;
            self.take(|c| c.is_ascii_digit());
        }
        if let Some(exponent) = self.0.strip_prefix(['e', 'E']) {
            let before = self.0;
            self.0 = exponent.strip_prefix(['+', '-']).unwrap_or(exponent);
            if self.take(|c| c.is_ascii_digit()).is_empty() {
                self.0 = before;
            }
        }
        start[..start.len() - self.0.len()].parse::<f64>().ok()
    }

    fn identifier(&mut self, depth: usize) -> Option<f64> {
        let name = self
            .take(|ch| ch.is_ascii_alphanumeric() || ch == '_')
            .to_ascii_lowercase();
        if !self.consume("(") {
            return Some(match name.as_str() {
                "pi" => std::f64::consts::PI,
                "e" => std::f64::consts::E,
                "tau" => std::f64::consts::TAU,
                _ => return None,
            });
        }
        let a = self.expression(depth + 1)?;
        if self.consume(",") {
            let b = self.expression(depth + 1)?;
            if !self.consume(")") {
                return None;
            }
            return Some(match name.as_str() {
                "pow" => a.powf(b),
                "max" => {
                    if a < b {
                        b
                    } else {
                        a
                    }
                }
                "min" => {
                    if b < a {
                        b
                    } else {
                        a
                    }
                }
                _ => return None,
            });
        }
        if !self.consume(")") {
            return None;
        }
        Some(match name.as_str() {
            "sqrt" if a >= 0.0 => a.sqrt(),
            "sin" => a.sin(),
            "cos" => a.cos(),
            "tan" => a.tan(),
            "asin" => a.asin(),
            "acos" => a.acos(),
            "atan" => a.atan(),
            "log" | "log10" if a > 0.0 => a.log10(),
            "log2" if a > 0.0 => a.log2(),
            "ln" if a > 0.0 => a.ln(),
            "exp" => a.exp(),
            "abs" | "fabs" => a.abs(),
            "floor" => a.floor(),
            "ceil" => a.ceil(),
            "round" => a.round(),
            _ => return None,
        })
    }
}
