//! Arithmetic for the `calc` block: numbers, the names of its own inputs, `+ - * / % ^ ( )` and
//! a fixed list of functions. A small parser over the text, so there is nothing that could run
//! anything else. The same results as the phone's `Calc.kt`.

/// One parsed expression.
#[derive(Clone, Debug, PartialEq)]
pub enum Expr {
    Num(f64),
    /// An input, by its place in the list of names.
    Name(usize),
    Neg(Box<Expr>),
    Bin(char, Box<Expr>, Box<Expr>),
    Fn(&'static str, Vec<Expr>),
    /// A line that cannot be read: its result shows a dash.
    Invalid,
}

const FNS: &[(&str, usize, usize)] = &[
    ("sqrt", 1, 1),
    ("cbrt", 1, 1),
    ("abs", 1, 1),
    ("floor", 1, 1),
    ("ceil", 1, 1),
    ("trunc", 1, 1),
    ("exp", 1, 1),
    ("ln", 1, 1),
    ("log2", 1, 1),
    ("log10", 1, 1),
    ("sin", 1, 1),
    ("cos", 1, 1),
    ("tan", 1, 1),
    ("asin", 1, 1),
    ("acos", 1, 1),
    ("atan", 1, 1),
    ("round", 1, 2),
    ("log", 1, 2),
    ("pow", 2, 2),
    ("min", 1, 8),
    ("max", 1, 8),
];

/// The parsed expression, or `None` when it is not plain arithmetic or uses a name that is not
/// in `names`. Names may be several words and are matched without regard to case.
pub fn parse(src: &str, names: &[String]) -> Option<Expr> {
    if src.chars().count() > 400 {
        return None;
    }
    let mut text: Vec<char> = src
        .chars()
        .map(|c| match c {
            '×' => '*',
            '÷' => '/',
            '−' | '–' => '-',
            c => c,
        })
        .collect();
    let mut order: Vec<usize> = (0..names.len()).collect();
    order.sort_by_key(|&i| std::cmp::Reverse(names[i].chars().count()));
    for i in order {
        text = stand_in(&text, &names[i], i);
    }
    let mut p = P { s: text, i: 0, depth: 0, names: names.len() };
    let e = p.sum()?;
    p.ws();
    (p.i == p.s.len()).then_some(e)
}

fn word(c: char) -> bool {
    c.is_alphanumeric() || c == '_'
}

/// Swaps every whole-word use of `name` for `_v<n>`.
fn stand_in(text: &[char], name: &str, n: usize) -> Vec<char> {
    let words: Vec<Vec<char>> = name.split_whitespace().map(|w| w.to_lowercase().chars().collect()).collect();
    if words.is_empty() {
        return text.to_vec();
    }
    let at = |mut i: usize| -> Option<usize> {
        for (k, w) in words.iter().enumerate() {
            if k > 0 {
                let from = i;
                while i < text.len() && text[i].is_whitespace() {
                    i += 1;
                }
                if i == from {
                    return None;
                }
            }
            for &c in w {
                if text.get(i)?.to_lowercase().next() != Some(c) {
                    return None;
                }
                i += 1;
            }
        }
        (!text.get(i).is_some_and(|&c| word(c))).then_some(i)
    };
    let mut out = Vec::with_capacity(text.len());
    let mut i = 0;
    while i < text.len() {
        let starts = i == 0 || !word(text[i - 1]);
        match if starts { at(i) } else { None } {
            Some(end) => {
                out.extend(format!("_v{n}").chars());
                i = end;
            }
            None => {
                out.push(text[i]);
                i += 1;
            }
        }
    }
    out
}

struct P {
    s: Vec<char>,
    i: usize,
    depth: usize,
    names: usize,
}

impl P {
    fn peek(&self) -> Option<char> {
        self.s.get(self.i).copied()
    }
    fn ws(&mut self) {
        while self.peek().is_some_and(char::is_whitespace) {
            self.i += 1;
        }
    }
    fn deeper(&mut self) -> Option<()> {
        self.depth += 1;
        (self.depth <= 20).then_some(())
    }
    fn sum(&mut self) -> Option<Expr> {
        let mut l = self.prod()?;
        loop {
            self.ws();
            match self.peek() {
                Some(c @ ('+' | '-')) => {
                    self.i += 1;
                    l = Expr::Bin(c, Box::new(l), Box::new(self.prod()?));
                }
                _ => return Some(l),
            }
        }
    }
    fn prod(&mut self) -> Option<Expr> {
        let mut l = self.unary()?;
        loop {
            self.ws();
            match self.peek() {
                Some(c @ ('*' | '/' | '%')) => {
                    self.i += 1;
                    l = Expr::Bin(c, Box::new(l), Box::new(self.unary()?));
                }
                _ => return Some(l),
            }
        }
    }
    fn unary(&mut self) -> Option<Expr> {
        self.ws();
        self.deeper()?;
        let e = match self.peek() {
            Some('-') => {
                self.i += 1;
                Expr::Neg(Box::new(self.unary()?))
            }
            Some('+') => {
                self.i += 1;
                self.unary()?
            }
            _ => self.power()?,
        };
        self.depth -= 1;
        Some(e)
    }
    fn power(&mut self) -> Option<Expr> {
        let b = self.atom()?;
        self.ws();
        if self.peek() != Some('^') {
            return Some(b);
        }
        self.i += 1;
        Some(Expr::Bin('^', Box::new(b), Box::new(self.unary()?)))
    }
    fn digits(&mut self, dot: bool) {
        while self.peek().is_some_and(|c| c.is_ascii_digit() || (dot && c == '.')) {
            self.i += 1;
        }
    }
    fn atom(&mut self) -> Option<Expr> {
        self.ws();
        let c = self.peek()?;
        if c == '(' {
            self.i += 1;
            self.deeper()?;
            let e = self.sum()?;
            self.depth -= 1;
            self.ws();
            if self.peek() != Some(')') {
                return None;
            }
            self.i += 1;
            return Some(e);
        }
        if c.is_ascii_digit() || c == '.' {
            let from = self.i;
            self.digits(true);
            if matches!(self.peek(), Some('e' | 'E')) {
                let mark = self.i;
                self.i += 1;
                if matches!(self.peek(), Some('+' | '-')) {
                    self.i += 1;
                }
                let first = self.i;
                self.digits(false);
                if self.i == first {
                    self.i = mark;
                }
            }
            let text: String = self.s[from..self.i].iter().collect();
            return text.parse().ok().map(Expr::Num);
        }
        if !c.is_alphabetic() && c != '_' {
            return None;
        }
        let from = self.i;
        while self.peek().is_some_and(word) {
            self.i += 1;
        }
        let name: String = self.s[from..self.i].iter().collect();
        self.ws();
        if self.peek() == Some('(') {
            let &(name, least, most) = FNS.iter().find(|f| f.0 == name)?;
            self.i += 1;
            let mut args = Vec::new();
            self.ws();
            if self.peek() != Some(')') {
                loop {
                    args.push(self.sum()?);
                    self.ws();
                    if self.peek() != Some(',') {
                        break;
                    }
                    self.i += 1;
                }
            }
            if self.peek() != Some(')') || args.len() < least || args.len() > most {
                return None;
            }
            self.i += 1;
            return Some(Expr::Fn(name, args));
        }
        if let Some(n) = name.strip_prefix("_v").and_then(|n| n.parse::<usize>().ok()) {
            return (n < self.names).then_some(Expr::Name(n));
        }
        match name.as_str() {
            "pi" => Some(Expr::Num(std::f64::consts::PI)),
            "e" => Some(Expr::Num(std::f64::consts::E)),
            _ => None,
        }
    }
}

/// The value, or `None` when it is not a number (divided by zero, too large).
pub fn eval(e: &Expr, inputs: &[f64]) -> Option<f64> {
    ev(e, inputs).filter(|v| v.is_finite())
}

fn ev(e: &Expr, v: &[f64]) -> Option<f64> {
    Some(match e {
        Expr::Invalid => return None,
        Expr::Num(n) => *n,
        Expr::Name(i) => *v.get(*i)?,
        Expr::Neg(e) => -ev(e, v)?,
        Expr::Bin(op, l, r) => {
            let (a, b) = (ev(l, v)?, ev(r, v)?);
            match op {
                '+' => a + b,
                '-' => a - b,
                '*' => a * b,
                '/' if b != 0.0 => a / b,
                '%' if b != 0.0 => a % b,
                '^' => a.powf(b),
                _ => return None,
            }
        }
        Expr::Fn(name, args) => {
            let a = args.iter().map(|e| ev(e, v)).collect::<Option<Vec<_>>>()?;
            match *name {
                "round" => round_to(a[0], a.get(1).copied().unwrap_or(0.0))?,
                "ceil" => a[0].ceil(),
                "floor" => a[0].floor(),
                "abs" => a[0].abs(),
                "trunc" => a[0].trunc(),
                "sqrt" => a[0].sqrt(),
                "cbrt" => a[0].cbrt(),
                "exp" => a[0].exp(),
                "ln" => a[0].ln(),
                "log" if a.len() == 2 => a[0].ln() / a[1].ln(),
                "log" | "log10" => a[0].log10(),
                "log2" => a[0].log2(),
                "pow" => a[0].powf(a[1]),
                "sin" => a[0].sin(),
                "cos" => a[0].cos(),
                "tan" => a[0].tan(),
                "asin" => a[0].asin(),
                "acos" => a[0].acos(),
                "atan" => a[0].atan(),
                "min" | "max" if a.iter().any(|x| x.is_nan()) => return None,
                "min" => a.iter().copied().fold(f64::INFINITY, f64::min),
                "max" => a.iter().copied().fold(f64::NEG_INFINITY, f64::max),
                _ => return None,
            }
        }
    })
}

/// Rounds half away from zero on the number as it is written, so 2.675 to two places is 2.68.
fn round_to(v: f64, places: f64) -> Option<f64> {
    let d = places.trunc();
    if !v.is_finite() || !(0.0..=10.0).contains(&d) {
        return None;
    }
    let d = d as usize;
    let text = format!("{}", v.abs());
    let (whole, frac) = text.split_once('.').unwrap_or((&text, ""));
    if frac.len() <= d {
        return Some(v);
    }
    let mut digits: Vec<u8> = whole.bytes().chain(frac.bytes().take(d)).map(|b| b - b'0').collect();
    if frac.as_bytes()[d] >= b'5' {
        let mut i = digits.len();
        loop {
            if i == 0 {
                digits.insert(0, 1);
                break;
            }
            i -= 1;
            if digits[i] < 9 {
                digits[i] += 1;
                break;
            }
            digits[i] = 0;
        }
    }
    let point = digits.len() - d;
    let mut out: String = digits.iter().map(|d| (b'0' + d) as char).collect();
    out.insert(point, '.');
    out.push('0');
    out.parse::<f64>().ok().map(|n| if v < 0.0 { -n } else { n })
}

/// 1234.5 is "1,234.5", 3.0 is "3": at most two decimals.
pub fn format(v: f64) -> String {
    let r = (v * 100.0 + 0.5).floor() / 100.0;
    let text = format!("{:.2}", r.abs());
    let (whole, frac) = text.split_once('.').unwrap_or((&text, ""));
    let frac = frac.trim_end_matches('0');
    let mut out = String::new();
    if r < 0.0 {
        out.push('-');
    }
    for (i, c) in whole.chars().enumerate() {
        if i > 0 && (whole.len() - i) % 3 == 0 {
            out.push(',');
        }
        out.push(c);
    }
    if !frac.is_empty() {
        out.push('.');
        out.push_str(frac);
    }
    out
}
