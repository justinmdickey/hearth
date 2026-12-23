//! A forgiving JSON reader for what a model writes by hand, the same slips as the phone's
//! `LenientJson.kt`: smart and single quotes, bare keys, a missing colon after a key, a colon
//! written inside the key's quotes, stray and missing commas. `None` when it still makes no sense.

use serde_json::{Map, Number, Value};

pub fn parse(src: &str) -> Option<Value> {
    let s = src
        .chars()
        .map(|c| match c {
            '\u{201C}' | '\u{201D}' | '\u{201E}' => '"',
            '\u{2018}' | '\u{2019}' => '\'',
            c => c,
        })
        .collect();
    let mut r = Reader { s, i: 0, depth: 0 };
    let v = r.value()?;
    r.ws();
    // One bare word is not a document.
    let word = v.is_string() && !r.s.iter().any(|c| matches!(c, '"' | '\''));
    (r.i == r.s.len() && !word).then_some(v)
}

struct Reader {
    s: Vec<char>,
    i: usize,
    depth: usize,
}

impl Reader {
    fn peek(&self) -> Option<char> {
        self.s.get(self.i).copied()
    }
    fn ws(&mut self) {
        while self.peek().is_some_and(char::is_whitespace) {
            self.i += 1;
        }
    }
    fn value(&mut self) -> Option<Value> {
        self.depth += 1;
        if self.depth > 40 {
            return None;
        }
        self.ws();
        let v = match self.peek()? {
            '{' => self.object()?,
            '[' => self.array()?,
            q @ ('"' | '\'') => Value::String(self.string(q)?),
            _ => self.bare()?,
        };
        self.depth -= 1;
        Some(v)
    }
    fn comma(&mut self) {
        self.ws();
        if self.peek() == Some(',') {
            self.i += 1;
        }
    }
    fn object(&mut self) -> Option<Value> {
        self.i += 1;
        let mut m = Map::new();
        loop {
            self.ws();
            match self.peek()? {
                '}' => {
                    self.i += 1;
                    return Some(Value::Object(m));
                }
                ',' => {
                    self.i += 1;
                    continue;
                }
                _ => {}
            }
            let (key, colon) = self.key()?;
            if !colon {
                self.ws();
                if self.peek()? == ':' {
                    self.i += 1;
                }
            }
            let v = self.value()?;
            m.insert(key, v);
            self.comma();
        }
    }
    /// The key, and whether its colon was already read (written inside the quotes).
    fn key(&mut self) -> Option<(String, bool)> {
        if let Some(q @ ('"' | '\'')) = self.peek() {
            let k = self.string(q)?;
            if let Some(t) = k.strip_suffix(':').filter(|t| !t.contains('"')).map(str::trim).filter(|t| !t.is_empty()) {
                // `"file:"x"`: the quote that ended the key really opens the value.
                self.i -= 1;
                return Some((t.to_owned(), true));
            }
            return Some((k, false));
        }
        let from = self.i;
        while self.peek().is_some_and(|c| c.is_alphanumeric() || matches!(c, '_' | '-' | '$')) {
            self.i += 1;
        }
        (self.i > from).then(|| (self.s[from..self.i].iter().collect(), false))
    }
    fn array(&mut self) -> Option<Value> {
        self.i += 1;
        let mut l = Vec::new();
        loop {
            self.ws();
            match self.peek()? {
                ']' => {
                    self.i += 1;
                    return Some(Value::Array(l));
                }
                ',' => self.i += 1,
                _ => {
                    l.push(self.value()?);
                    self.comma();
                }
            }
        }
    }
    fn hex4(&mut self) -> Option<u32> {
        let h: String = self.s.get(self.i..self.i + 4)?.iter().collect();
        self.i += 4;
        u32::from_str_radix(&h, 16).ok()
    }
    fn string(&mut self, q: char) -> Option<String> {
        self.i += 1;
        let mut out = String::new();
        loop {
            let c = self.peek()?;
            self.i += 1;
            if c == q {
                return Some(out);
            }
            if c != '\\' {
                out.push(c);
                continue;
            }
            let e = self.peek()?;
            self.i += 1;
            match e {
                'n' => out.push('\n'),
                't' => out.push('\t'),
                'r' => out.push('\r'),
                'b' => out.push('\u{8}'),
                'f' => out.push('\u{c}'),
                'u' => {
                    let mut code = self.hex4()?;
                    if (0xD800..0xDC00).contains(&code) && self.peek() == Some('\\') && self.s.get(self.i + 1) == Some(&'u') {
                        self.i += 2;
                        code = 0x10000 + ((code - 0xD800) << 10) + self.hex4()?.checked_sub(0xDC00)?;
                    }
                    out.push(char::from_u32(code).unwrap_or('\u{FFFD}'));
                }
                e => out.push(e),
            }
        }
    }
    fn bare(&mut self) -> Option<Value> {
        let from = self.i;
        while self.peek().is_some_and(|c| !",]} \t\r\n".contains(c)) {
            self.i += 1;
        }
        let t: String = self.s[from..self.i].iter().collect();
        match t.as_str() {
            "true" => return Some(Value::Bool(true)),
            "false" => return Some(Value::Bool(false)),
            "null" => return Some(Value::Null),
            _ => {}
        }
        if let Ok(n) = t.parse::<i64>() {
            return Some(n.into());
        }
        if t.starts_with(|c: char| c.is_ascii_digit() || matches!(c, '-' | '+' | '.')) {
            return t.parse::<f64>().ok().and_then(Number::from_f64).map(Value::Number);
        }
        // The phone's first reader takes a word without quotes as text.
        let word = t.starts_with(|c: char| c.is_alphabetic()) && t.chars().all(|c| c.is_alphanumeric() || matches!(c, '_' | '-' | '.'));
        word.then_some(Value::String(t))
    }
}
