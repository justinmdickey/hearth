//! The newer parts of a `ui` block, as the server reads them (`hearth-blocks.ts`) and the phone
//! too (`UiPieces.kt`, `UiDraw.kt`): values a person sets (`slider`, `pick`, `toggle`) with
//! `{formulas}` that follow them, lists to tick or reveal, a `timer`, a described drawing
//! (`draw`), items on a scale (`lanes`), small marks beside words and a big figure.
//!
//! Everything here is plain reading and arithmetic: other spellings are read as the part they
//! mean, a formula is a small recursive-descent calculation (nothing is ever run), and whatever
//! cannot be read falls back to words in `rich_ui`. The cases all three share are in
//! `ui-parity.json`; where labels go in a drawing is in `docs/fixtures/ui-draw.json`.

use std::collections::{BTreeMap, BTreeSet};

use serde_json::{Map, Value};

pub type Obj = Map<String, Value>;
/// The values of a block by name.
pub type Vars = BTreeMap<String, f64>;

pub const TONES: &[&str] = &["plain", "muted", "accent", "good", "warn", "bad", "info"];
pub const SHAPES: &[&str] = &["rect", "circle", "line", "path", "label"];

type Names = &'static [(&'static str, &'static str)];

const COLOR_TONES: Names = &[
    ("green", "good"),
    ("red", "bad"),
    ("yellow", "warn"),
    ("orange", "warn"),
    ("amber", "warn"),
    ("blue", "info"),
    ("cyan", "info"),
    ("teal", "info"),
    ("purple", "accent"),
    ("violet", "accent"),
    ("pink", "accent"),
    ("gray", "muted"),
    ("grey", "muted"),
    ("brown", "muted"),
    ("black", "plain"),
    ("white", "plain"),
    ("success", "good"),
    ("warning", "warn"),
    ("error", "bad"),
    ("danger", "bad"),
    ("neutral", "plain"),
    ("primary", "accent"),
    ("secondary", "muted"),
];
const PART_ALIASES: Names = &[
    ("week", "lanes"),
    ("schedule", "lanes"),
    ("gantt", "lanes"),
    ("calendar", "lanes"),
    ("lane", "lanes"),
    ("tracks", "lanes"),
    ("swimlane", "lanes"),
    ("swimlanes", "lanes"),
    ("agenda", "lanes"),
    ("gauge", "meter"),
    ("progress", "meter"),
    ("metric", "stat"),
    ("range", "slider"),
    ("select", "pick"),
    ("dropdown", "pick"),
    ("picker", "pick"),
    ("segmented", "pick"),
    ("switch", "toggle"),
    ("checkbox", "toggle"),
    ("countdown", "timer"),
    ("canvas", "draw"),
    ("drawing", "draw"),
    ("diagram", "draw"),
    ("svg", "draw"),
];
const ICON_ALIASES: Names = &[
    ("tick", "check"),
    ("done", "check"),
    ("yes", "check"),
    ("ok", "check"),
    ("x", "cross"),
    ("no", "cross"),
    ("close", "cross"),
    ("warning", "warn"),
    ("alert", "warn"),
    ("caution", "warn"),
    ("arrow_up", "up"),
    ("arrow_down", "down"),
    ("arrow_right", "right"),
    ("arrow_left", "left"),
    ("sunny", "sun"),
    ("night", "moon"),
    ("cloudy", "cloud"),
    ("rainy", "rain"),
    ("umbrella", "rain"),
    ("lightning", "bolt"),
    ("energy", "bolt"),
    ("zap", "bolt"),
    ("plant", "leaf"),
    ("time", "clock"),
    ("timer", "clock"),
    ("pin", "flag"),
    ("location", "flag"),
    ("house", "home"),
    ("flight", "plane"),
    ("travel", "plane"),
    ("call", "phone"),
    ("note", "music"),
    ("wrench", "tool"),
    ("tools", "tool"),
    ("coffee", "cup"),
    ("drink", "cup"),
    ("email", "mail"),
    ("settings", "gear"),
    ("sport", "ball"),
    ("favorite", "heart"),
    ("love", "heart"),
];
const SHAPE_ALIASES: Names = &[
    ("curve", "path"),
    ("spline", "path"),
    ("rectangle", "rect"),
    ("box", "rect"),
    ("square", "rect"),
    ("ellipse", "circle"),
    ("dot", "circle"),
    ("arc", "circle"),
    ("arrow", "line"),
    ("polyline", "path"),
    ("polygon", "path"),
    ("text", "label"),
];
const SIDES: Names = &[("east", "right"), ("west", "left"), ("north", "top"), ("south", "bottom"), ("up", "top"), ("down", "bottom"), ("above", "top"), ("below", "bottom")];
const MARK_KEYS: &[&str] = &["bar", "ring", "dots", "icon", "tone", "progress", "percent", "rating", "stars", "color", "colour", "level"];
const SPARK_KEYS: &[&str] = &["spark", "sparkline"];
/// What makes a cell or an item more than words.
pub const MARKS: &[&str] = &["bar", "ring", "dots", "spark", "icon"];

/// The icons by name, as strokes on a 24 by 24 grid (`docs/fixtures/ui-icons.json` is the same table).
pub const ICON_PATHS: Names = &[
    ("check", "M5,12 L10,17 L19,7"),
    ("cross", "M6,6 L18,18 M18,6 L6,18"),
    ("star", "M12,3 L14.6,9.2 L21.3,9.8 L16.2,14.2 L17.8,20.7 L12,17.2 L6.2,20.7 L7.8,14.2 L2.7,9.8 L9.4,9.2 Z"),
    ("heart", "M12,20 L4.5,12.5 Q2,10 3.5,7 Q6,3.5 9.5,5.5 L12,8 L14.5,5.5 Q18,3.5 20.5,7 Q22,10 19.5,12.5 Z"),
    ("warn", "M12,3 L22,20 L2,20 Z M12,10 L12,14 M12,17 L12,17.2"),
    ("info", "O12,12,9 M12,11 L12,17 M12,7.5 L12,7.7"),
    ("up", "M12,20 L12,4 M6,10 L12,4 L18,10"),
    ("down", "M12,4 L12,20 M6,14 L12,20 L18,14"),
    ("right", "M4,12 L20,12 M14,6 L20,12 L14,18"),
    ("left", "M20,12 L4,12 M10,6 L4,12 L10,18"),
    ("sun", "O12,12,4 M12,2 L12,5 M12,19 L12,22 M2,12 L5,12 M19,12 L22,12 M5,5 L7,7 M17,17 L19,19 M5,19 L7,17 M17,7 L19,5"),
    ("moon", "M20,14.5 Q16,16.5 12,14 Q7.5,10.5 9.5,4 Q3,6 3.5,13 Q4.5,20 12,20.5 Q18,20.5 20,14.5 Z"),
    ("cloud", "M7,18 Q3,18 3,14.5 Q3,11 6.5,11 Q7,6 12,6 Q16.5,6 17.5,10.5 Q21,10.5 21,14 Q21,18 17,18 Z"),
    ("rain", "M7,14 Q3,14 3,11 Q3,8 6.5,8 Q7,4 12,4 Q16.5,4 17.5,7.5 Q21,7.5 21,11 Q21,14 17,14 Z M8,17 L7,20 M12,17 L11,20 M16,17 L15,20"),
    ("snow", "M12,3 L12,21 M4.2,7.5 L19.8,16.5 M4.2,16.5 L19.8,7.5 M12,3 L10,5 M12,3 L14,5 M12,21 L10,19 M12,21 L14,19"),
    ("bolt", "M13,2 L5,13 L11,13 L10,22 L19,10 L13,10 Z"),
    ("leaf", "M5,19 Q4,8 19,5 Q20,18 8,18 Z M5,19 L13,11"),
    ("clock", "O12,12,9 M12,7 L12,12 L15.5,14"),
    ("flag", "M6,21 L6,3 L18,7 L6,11"),
    ("home", "M3,11 L12,3 L21,11 M5.5,9.5 L5.5,20 L18.5,20 L18.5,9.5 M10,20 L10,14 L14,14 L14,20"),
    ("plane", "M2,13 L22,4 L15,21 L11.5,14 Z M11.5,14 L22,4"),
    ("phone", "M8,2.5 L16,2.5 L16,21.5 L8,21.5 Z M11,18.5 L13,18.5"),
    ("music", "M9,18 L9,5 L19,3 L19,16 O6.5,18,2.5 O16.5,16,2.5"),
    ("tool", "M14.5,6 Q15,3 18,2.5 L16,5.5 L18.5,8 L21.5,6 Q21,9.5 17.5,9.5 L7,20 Q5,21.5 3.5,20 Q2.5,18.5 4,17 Z"),
    ("cup", "M5,8 L17,8 L16,19 L6,19 Z M17,10 Q21,10 21,13 Q21,16 16.5,16 M8,2.5 L8,5 M12,2.5 L12,5"),
    ("mail", "M3,6 L21,6 L21,18 L3,18 Z M3,6 L12,13 L21,6"),
    ("gear", "O12,12,3.5 O12,12,8 M12,1.5 L12,4 M12,20 L12,22.5 M1.5,12 L4,12 M20,12 L22.5,12 M4.6,4.6 L6.3,6.3 M17.7,17.7 L19.4,19.4 M4.6,19.4 L6.3,17.7 M17.7,6.3 L19.4,4.6"),
    ("ball", "O12,12,9 M12,7.5 L16.3,10.6 L14.6,15.6 L9.4,15.6 L7.7,10.6 Z M12,3 L12,7.5 M20.5,9.5 L16.3,10.6 M17.3,19.3 L14.6,15.6 M6.7,19.3 L9.4,15.6 M3.5,9.5 L7.7,10.6"),
];

fn lookup(table: Names, k: &str) -> Option<&'static str> {
    table.iter().find(|(a, _)| *a == k).map(|(_, b)| *b)
}

// ---- JSON as the server's language sees it

/// One key of an object. (Written once here: the contract test takes a name in a `get` for a read off the wire.)
pub fn at<'a>(o: &'a Obj, k: &str) -> Option<&'a Value> {
    o.get(k)
}
pub fn text_of(v: Option<&Value>) -> Option<&str> {
    v.and_then(Value::as_str)
}
/// A written number: never a string, a yes/no or nothing.
pub fn num(v: Option<&Value>) -> Option<f64> {
    match v {
        Some(Value::Number(n)) => n.as_f64().filter(|d| d.is_finite()),
        _ => None,
    }
}
fn boolean(v: Option<&Value>) -> Option<bool> {
    v.and_then(Value::as_bool)
}
/// Two written values that are the same value: `5` and `5.0`, or the same words.
fn same(a: Option<&Value>, b: Option<&Value>) -> bool {
    let (Some(a), Some(b)) = (a, b) else { return false };
    match (num(Some(a)), num(Some(b))) {
        (None, None) => a == b,
        (x, y) => x.is_some() && x == y,
    }
}
fn plain(d: f64) -> String {
    if d.fract() == 0.0 && d.abs() < 1e15 {
        format!("{}", d as i64)
    } else {
        format!("{d}")
    }
}
/// A value as words: a whole number without a point.
fn words(v: Option<&Value>) -> String {
    match v {
        None => "undefined".to_owned(),
        Some(Value::String(s)) => s.clone(),
        Some(Value::Bool(b)) => b.to_string(),
        Some(Value::Null) => "null".to_owned(),
        Some(n @ Value::Number(_)) => num(Some(n)).map(plain).unwrap_or_default(),
        _ => String::new(),
    }
}
fn units(s: &str) -> usize {
    s.encode_utf16().count()
}

// ---- formulas

/// The digits of `x` without its sign, rounded half up at `digits` places.
fn fixed(x: f64, digits: usize) -> String {
    let s = format!("{}", x.abs());
    let (whole, frac) = s.split_once('.').unwrap_or((&s, ""));
    let mut d: Vec<u8> = whole.bytes().chain(frac.bytes()).map(|b| b.wrapping_sub(b'0')).collect();
    let mut point = whole.len();
    let keep = point + digits;
    if d.len() > keep {
        let mut up = d[keep] >= 5;
        d.truncate(keep);
        let mut i = keep;
        while up {
            // Carried on until a digit takes it.
            if i == 0 {
                d.insert(0, 1);
                point += 1;
                break;
            }
            i -= 1;
            if d[i] == 9 {
                d[i] = 0;
            } else {
                d[i] += 1;
                up = false;
            }
        }
    } else {
        d.resize(keep, 0);
    }
    let all: String = d.iter().map(|n| char::from(b'0' + n)).collect();
    if digits == 0 {
        all
    } else {
        format!("{}.{}", &all[..point], &all[point..])
    }
}

fn round_half_away(x: f64, digits: f64) -> f64 {
    if digits.fract() != 0.0 || !(0.0..=10.0).contains(&digits) {
        return f64::NAN;
    }
    if !x.is_finite() {
        return x;
    }
    let r: f64 = fixed(x, digits as usize).parse().unwrap_or(f64::NAN);
    if x < 0.0 {
        -r
    } else {
        r
    }
}

/// How many values a function takes.
fn takes(name: &str) -> Option<(usize, usize)> {
    Some(match name {
        "sqrt" | "cbrt" | "abs" | "floor" | "ceil" | "trunc" | "exp" | "ln" | "log2" | "log10" | "sin" | "cos" | "tan" | "asin" | "acos" | "atan" => (1, 1),
        "log" | "round" => (1, 2),
        "pow" | "mod" => (2, 2),
        "min" | "max" | "sum" | "avg" => (1, 31),
        _ => return None,
    })
}

fn call(name: &str, a: &[f64]) -> f64 {
    let fold = |start: f64, pick: fn(f64, f64) -> f64| a.iter().fold(start, |x, y| if x.is_nan() || y.is_nan() { f64::NAN } else { pick(x, *y) });
    match name {
        "sqrt" => a[0].sqrt(),
        "cbrt" => a[0].cbrt(),
        "abs" => a[0].abs(),
        "floor" => a[0].floor(),
        "ceil" => a[0].ceil(),
        "trunc" => a[0].trunc(),
        "exp" => a[0].exp(),
        "ln" => a[0].ln(),
        "log2" => a[0].log2(),
        "log10" => a[0].log10(),
        "sin" => a[0].sin(),
        "cos" => a[0].cos(),
        "tan" => a[0].tan(),
        "asin" => a[0].asin(),
        "acos" => a[0].acos(),
        "atan" => a[0].atan(),
        "log" if a.len() == 1 => a[0].log10(),
        "log" => a[0].ln() / a[1].ln(),
        "pow" => a[0].powf(a[1]),
        "min" => fold(f64::INFINITY, f64::min),
        "max" => fold(f64::NEG_INFINITY, f64::max),
        "sum" => a.iter().sum(),
        "avg" => a.iter().sum::<f64>() / a.len() as f64,
        "round" => round_half_away(a[0], a.get(1).copied().unwrap_or(0.0)),
        "mod" if a[1] == 0.0 => f64::NAN,
        "mod" => a[0] - a[1] * (a[0] / a[1]).floor(),
        _ => f64::NAN,
    }
}

#[derive(Clone, Debug, PartialEq)]
enum Tok {
    N(f64),
    Id(String),
    Op(char),
}

fn tokens(src: &str) -> Option<Vec<Tok>> {
    let s: Vec<char> = src.chars().collect();
    let digit = |k: usize| s.get(k).is_some_and(char::is_ascii_digit);
    let (mut out, mut i) = (Vec::new(), 0);
    while i < s.len() {
        let ch = s[i];
        if ch.is_whitespace() {
            i += 1;
            continue;
        }
        if digit(i) || (ch == '.' && digit(i + 1)) {
            let start = i;
            if digit(i) {
                while digit(i) {
                    i += 1;
                }
                if s.get(i) == Some(&'.') {
                    i += 1;
                    while digit(i) {
                        i += 1;
                    }
                }
            } else {
                i += 1;
                while digit(i) {
                    i += 1;
                }
            }
            if matches!(s.get(i), Some('e' | 'E')) {
                let mut j = i + 1;
                if matches!(s.get(j), Some('+' | '-')) {
                    j += 1;
                }
                if digit(j) {
                    while digit(j) {
                        j += 1;
                    }
                    i = j;
                }
            }
            let written: String = s[start..i].iter().collect();
            out.push(Tok::N(written.parse().ok()?));
            continue;
        }
        if ch.is_ascii_alphabetic() {
            let start = i;
            while s.get(i).is_some_and(|c| is_word(*c)) {
                i += 1;
            }
            out.push(Tok::Id(s[start..i].iter().collect()));
            continue;
        }
        if "+-*/%^(),".contains(ch) {
            out.push(Tok::Op(ch));
            i += 1;
            continue;
        }
        return None;
    }
    Some(out)
}

struct Calc<'a> {
    toks: Vec<Tok>,
    p: usize,
    depth: usize,
    vars: &'a Vars,
}

/// `Err`: not a calculation this language knows.
type Sum = Result<f64, ()>;

impl Calc<'_> {
    fn is(&self, c: char) -> bool {
        self.toks.get(self.p) == Some(&Tok::Op(c))
    }
    fn enter(&mut self) -> Result<(), ()> {
        self.depth += 1;
        if self.depth > 20 {
            Err(())
        } else {
            Ok(())
        }
    }
    fn primary(&mut self) -> Sum {
        let t = self.toks.get(self.p).cloned().ok_or(())?;
        self.p += 1;
        let name = match t {
            Tok::N(v) => return Ok(v),
            Tok::Op('(') => {
                self.enter()?;
                let v = self.additive()?;
                self.depth -= 1;
                if !self.is(')') {
                    return Err(());
                }
                self.p += 1;
                return Ok(v);
            }
            Tok::Op(_) => return Err(()),
            Tok::Id(name) => name,
        };
        // A name followed by a bracket is the function, also when a control has that name.
        if let (true, Some((least, most))) = (self.is('('), takes(&name)) {
            self.p += 1;
            let mut args = Vec::new();
            self.enter()?;
            if !self.is(')') {
                loop {
                    args.push(self.additive()?);
                    if self.is(',') {
                        self.p += 1;
                        continue;
                    }
                    break;
                }
            }
            self.depth -= 1;
            if !self.is(')') {
                return Err(());
            }
            self.p += 1;
            if args.len() < least || args.len() > most {
                return Err(());
            }
            return Ok(call(&name, &args));
        }
        if let Some(v) = self.vars.get(&name) {
            return Ok(*v);
        }
        match name.as_str() {
            "pi" => Ok(std::f64::consts::PI),
            "e" => Ok(std::f64::consts::E),
            _ => Err(()),
        }
    }
    fn unary(&mut self) -> Sum {
        self.enter()?;
        let v = if self.is('-') {
            self.p += 1;
            -self.unary()?
        } else if self.is('+') {
            self.p += 1;
            self.unary()?
        } else {
            let b = self.primary()?;
            if self.is('^') {
                self.p += 1;
                b.powf(self.unary()?)
            } else {
                b
            }
        };
        self.depth -= 1;
        Ok(v)
    }
    fn multiplicative(&mut self) -> Sum {
        let mut v = self.unary()?;
        loop {
            if self.is('*') {
                self.p += 1;
                v *= self.unary()?;
            } else if self.is('/') {
                self.p += 1;
                v /= self.unary()?;
            } else if self.is('%') {
                self.p += 1;
                v %= self.unary()?;
            } else {
                return Ok(v);
            }
        }
    }
    fn additive(&mut self) -> Sum {
        let mut v = self.multiplicative()?;
        loop {
            if self.is('+') {
                self.p += 1;
                v += self.multiplicative()?;
            } else if self.is('-') {
                self.p += 1;
                v -= self.multiplicative()?;
            } else {
                return Ok(v);
            }
        }
    }
}

fn eval(expr: &str, vars: &Vars) -> Option<f64> {
    if units(expr) > 400 {
        return None;
    }
    let mut c = Calc { toks: tokens(expr)?, p: 0, depth: 0, vars };
    let v = c.additive().ok()?;
    (c.p == c.toks.len() && v.is_finite()).then_some(v)
}

fn is_word(c: char) -> bool {
    c.is_ascii_alphanumeric() || c == '_'
}
fn blanks(e: &[char], mut i: usize) -> usize {
    while e.get(i).is_some_and(|c| c.is_whitespace()) {
        i += 1;
    }
    i
}
fn starts(e: &[char], i: usize, w: &str) -> bool {
    w.chars().enumerate().all(|(k, c)| e.get(i + k) == Some(&c))
}

/// `.toFixed(n)` in `e`: where it starts, where it ends, and the digit written in it.
fn to_fixed(e: &[char]) -> Option<(usize, usize, Option<char>)> {
    for i in 0..e.len() {
        if e[i] != '.' {
            continue;
        }
        let mut j = blanks(e, i + 1);
        if !starts(e, j, "toFixed") {
            continue;
        }
        j = blanks(e, j + 7);
        if e.get(j) != Some(&'(') {
            continue;
        }
        j = blanks(e, j + 1);
        let digit = e.get(j).copied().filter(char::is_ascii_digit);
        if digit.is_some() {
            j += 1;
        }
        j = blanks(e, j);
        if e.get(j) == Some(&')') {
            return Some((i, j + 1, digit));
        }
    }
    None
}

/// A formula as the calc language reads it: `Math.pow(a, b)`, `a ** b`, `(x).toFixed(1)`, `Math.PI`, `x.toLocaleString()` each have one plain meaning.
pub fn expr(src: &str) -> String {
    let e: Vec<char> = src.chars().collect();
    let edge = |e: &[char], i: usize| i == 0 || !is_word(e[i - 1]);
    // `Math.` goes.
    let (mut out, mut i) = (Vec::new(), 0);
    while i < e.len() {
        if edge(&e, i) && starts(&e, i, "Math") {
            let j = blanks(&e, i + 4);
            if e.get(j) == Some(&'.') {
                i = blanks(&e, j + 1);
                continue;
            }
        }
        out.push(e[i]);
        i += 1;
    }
    let e: Vec<char> = out.iter().collect::<String>().replace("**", "^").chars().collect();
    // `PI` is pi, `.toLocaleString()` goes.
    let (mut out, mut i) = (Vec::new(), 0);
    while i < e.len() {
        if edge(&e, i) && starts(&e, i, "PI") && !e.get(i + 2).is_some_and(|c| is_word(*c)) {
            out.extend(['p', 'i']);
            i += 2;
            continue;
        }
        out.push(e[i]);
        i += 1;
    }
    let e = out;
    let (mut out, mut i) = (Vec::new(), 0);
    while i < e.len() {
        if e[i] == '.' {
            let mut j = blanks(&e, i + 1);
            if starts(&e, j, "toLocaleString") {
                j = blanks(&e, j + 14);
                if e.get(j) == Some(&'(') {
                    j = blanks(&e, j + 1);
                    if e.get(j) == Some(&')') {
                        i = j + 1;
                        continue;
                    }
                }
            }
        }
        out.push(e[i]);
        i += 1;
    }
    let mut e = out;
    for _ in 0..8 {
        let Some((at, end, digit)) = to_fixed(&e) else { break };
        let mut start = at;
        if start > 0 && e[start - 1] == ')' {
            let (mut depth, mut k, mut open) = (0, at, None);
            while k > 0 {
                k -= 1;
                if e[k] == ')' {
                    depth += 1;
                } else if e[k] == '(' {
                    depth -= 1;
                    if depth == 0 {
                        open = Some(k);
                        break;
                    }
                }
            }
            let Some(open) = open else { break };
            start = open;
            while start > 0 && is_word(e[start - 1]) {
                start -= 1;
            }
        } else {
            while start > 0 && (is_word(e[start - 1]) || e[start - 1] == '.') {
                start -= 1;
            }
        }
        if start == at {
            break;
        }
        let mut next: Vec<char> = e[..start].to_vec();
        next.extend("round(".chars());
        next.extend(&e[start..at]);
        next.extend(", ".chars());
        next.push(digit.unwrap_or('0'));
        next.push(')');
        next.extend(&e[end..]);
        e = next;
    }
    e.into_iter().collect()
}

/// What a formula comes to with these values; `None` when it cannot be worked out.
pub fn calc(src: &str, vars: &Vars) -> Option<f64> {
    eval(&expr(src), vars)
}

/// A formula whose closing brace was forgotten ("{round(a * b, 2)") gets it back, when it is the last thing in its text and its brackets are even.
pub fn braces(v: &Value) -> Value {
    fn text(s: &str) -> Option<String> {
        let i = s.rfind('{')?;
        if s[i..].contains('}') {
            return None;
        }
        let tail = s[i + 1..].trim_end();
        if tail.is_empty() || units(tail) > 400 {
            return None;
        }
        let mut d = 0;
        for ch in tail.chars() {
            if ch == '(' {
                d += 1;
            } else if ch == ')' {
                d -= 1;
                if d < 0 {
                    return None;
                }
            }
        }
        let (first, last) = (tail.chars().next()?, tail.chars().last()?);
        let ok = d == 0 && (is_word(first) || first == '(' || first == '.' || first.is_whitespace() || first == '-') && (is_word(last) || last == ')') && tail.chars().any(|c| "-+*/^(".contains(c));
        ok.then(|| format!("{}}}", s.trim_end()))
    }
    fn walk(v: &Value, depth: usize) -> Value {
        if depth > 14 {
            return v.clone();
        }
        match v {
            Value::String(s) => text(s).map_or_else(|| v.clone(), Value::String),
            Value::Array(a) => Value::Array(a.iter().map(|x| walk(x, depth + 1)).collect()),
            Value::Object(o) => Value::Object(o.iter().map(|(k, x)| (k.clone(), walk(x, depth + 1))).collect()),
            _ => v.clone(),
        }
    }
    walk(v, 0)
}

/// 1234.5 -> "1,234.5", 3 -> "3": at most two decimals.
pub fn number(v: f64) -> String {
    if !v.is_finite() {
        return "\u{2014}".to_owned();
    }
    let r = round_half_away(v, 2.0);
    let f = fixed(r, 2);
    let (whole, frac) = f.split_once('.').unwrap_or((&f, ""));
    let frac = frac.trim_end_matches('0');
    let mut grouped = String::new();
    for (i, c) in whole.chars().enumerate() {
        if i > 0 && (whole.len() - i) % 3 == 0 {
            grouped.push(',');
        }
        grouped.push(c);
    }
    format!("{}{grouped}{}{frac}", if r < 0.0 { "-" } else { "" }, if frac.is_empty() { "" } else { "." })
}

/// The first number written in `s` ("15 years", "18%", "1,200 a month").
fn first_number(s: &str) -> Option<f64> {
    let c: Vec<char> = s.chars().collect();
    let digit = |k: usize| c.get(k).is_some_and(char::is_ascii_digit);
    // A comma between thousands is not the end of the number.
    let c: Vec<char> = (0..c.len()).filter(|&i| !(c[i] == ',' && i > 0 && digit(i - 1) && digit(i + 1) && digit(i + 2) && digit(i + 3))).map(|i| c[i]).collect();
    let digit = |k: usize| c.get(k).is_some_and(char::is_ascii_digit);
    let mut i = 0;
    while i < c.len() {
        let start = i;
        let mut j = if c[i] == '-' { i + 1 } else { i };
        if digit(j) {
            while digit(j) {
                j += 1;
            }
            if c.get(j) == Some(&'.') && digit(j + 1) {
                j += 1;
                while digit(j) {
                    j += 1;
                }
            }
            return c[start..j].iter().collect::<String>().parse().ok();
        }
        i += 1;
    }
    None
}

/// The number an option of a pick stands for: itself, or the first number written in it, else its place in the list from 1.
pub fn option(v: Option<&Value>, i: usize) -> f64 {
    num(v).or_else(|| text_of(v).and_then(first_number)).unwrap_or((i + 1) as f64)
}

/// A number, or text that is one formula (`{rate / 12}`, braces optional). `None`: cannot be worked out.
pub fn value(v: Option<&Value>, vars: &Vars) -> Option<f64> {
    let s = match v? {
        Value::String(s) => s,
        other => return num(Some(other)),
    };
    let mended = braces(&Value::String(s.clone()));
    let t = mended.as_str().unwrap_or(s).trim();
    let inner = t.strip_prefix('{').and_then(|r| r.strip_suffix('}')).filter(|r| !r.contains(['{', '}']));
    calc(inner.unwrap_or(t), vars)
}

/// Every `{formula}` of a text: where it starts and ends (in characters) and what is in it.
fn formulas_in(c: &[char]) -> Vec<(usize, usize, String)> {
    let (mut out, mut i) = (Vec::new(), 0);
    while i < c.len() {
        if c[i] == '{' {
            if let Some(j) = (i + 1..c.len()).find(|&j| c[j] == '{' || c[j] == '}') {
                if c[j] == '}' && (1..=400).contains(&(j - i - 1)) {
                    out.push((i, j + 1, c[i + 1..j].iter().collect()));
                    i = j + 1;
                    continue;
                }
            }
        }
        i += 1;
    }
    out
}

/// Whether a text carries a formula (such words are never cut inside it).
pub fn has_formula(s: &str) -> bool {
    let c: Vec<char> = s.chars().collect();
    (0..c.len()).any(|i| c[i] == '{' && (i + 1..c.len()).find(|&j| c[j] == '{' || c[j] == '}').is_some_and(|j| c[j] == '}' && j > i + 1))
}

/// Text with every `{formula}` replaced by its number. One that cannot be worked out becomes a dash, never a 0 or a blank.
/// Without set values braces are plain words, except a formula of numbers ("{2890 - 35}"), which is worked out all the same.
pub fn fill(text: &str, vars: &Vars) -> String {
    if !text.contains('{') {
        return text.to_owned();
    }
    let c: Vec<char> = text.chars().collect();
    let (mut out, mut from) = (String::new(), 0);
    for (start, end, inner) in formulas_in(&c) {
        let worked = if vars.is_empty() { Some(&inner).filter(|f| f.chars().any(|x| x.is_ascii_digit())).and_then(|f| calc(f, vars)).map(number) } else { Some(calc(&inner, vars).map_or_else(|| "\u{2014}".to_owned(), number)) };
        out.extend(&c[from..start]);
        match worked {
            Some(w) => out.push_str(&w),
            None => out.extend(&c[start..end]),
        }
        from = end;
    }
    out.extend(&c[from..]);
    out
}

/// A figure (the value of a stat or of a pair): a formula in it is always worked out, or a dash; it is never shown as it was written.
/// A money sign written behind the number goes in front ([`money_front`]).
pub fn figure(text: &str, vars: &Vars) -> String {
    if !text.contains('{') {
        return money_front(text);
    }
    let c: Vec<char> = text.chars().collect();
    let (mut out, mut from) = (String::new(), 0);
    for (start, end, inner) in formulas_in(&c) {
        out.extend(&c[from..start]);
        out.push_str(&calc(&inner, vars).map_or_else(|| "\u{2014}".to_owned(), number));
        from = end;
    }
    out.extend(&c[from..]);
    money_front(&out)
}

/// Every name used inside a `{formula}` anywhere in the block.
pub fn names_used(root: &Value) -> BTreeSet<String> {
    fn walk(v: &Value, depth: usize, out: &mut BTreeSet<String>) {
        if depth > 12 {
            return;
        }
        match v {
            Value::String(s) => {
                for (_, _, inner) in formulas_in(&s.chars().collect::<Vec<_>>()) {
                    let c: Vec<char> = inner.chars().collect();
                    let mut i = 0;
                    while i < c.len() {
                        if c[i].is_ascii_alphabetic() {
                            let start = i;
                            while c.get(i).is_some_and(|x| is_word(*x)) {
                                i += 1;
                            }
                            out.insert(c[start..i].iter().collect());
                        } else {
                            i += 1;
                        }
                    }
                }
            }
            Value::Array(a) => a.iter().for_each(|x| walk(x, depth + 1, out)),
            Value::Object(o) => o.values().for_each(|x| walk(x, depth + 1, out)),
            _ => {}
        }
    }
    let mut out = BTreeSet::new();
    walk(root, 0, &mut out);
    out
}

fn var_name(n: &str) -> bool {
    let mut c = n.chars();
    c.next().is_some_and(|f| f.is_ascii_alphabetic()) && n.chars().all(is_word) && n.len() <= 32
}

/// What a named figure hands on to the formulas that use it: its value before it was rounded for showing. A value that
/// is one `round(x, n)` with n of 1 or more is x; anything else (also a rounding to whole things) is itself.
pub fn exact(v: &Value) -> Value {
    fn inner(s: &str) -> Option<String> {
        let mended = braces(&Value::String(s.to_owned()));
        let mut t = mended.as_str().unwrap_or(s).trim();
        if let Some(r) = t.strip_prefix('{').and_then(|r| r.strip_suffix('}')).filter(|r| !r.contains(['{', '}'])) {
            t = r.trim();
        }
        let rest = t.strip_prefix("round")?;
        let open = t.len() - rest.trim_start().len();
        if !rest.trim_start().starts_with('(') || !t.ends_with(')') {
            return None;
        }
        let (mut depth, mut comma) = (0, None);
        for (i, ch) in t.char_indices().skip_while(|(i, _)| *i < open) {
            match ch {
                '(' => depth += 1,
                ')' => {
                    depth -= 1;
                    if depth == 0 && i != t.len() - 1 {
                        return None;
                    }
                }
                ',' if depth == 1 => comma = Some(i),
                _ => {}
            }
        }
        let comma = comma.filter(|_| depth == 0)?;
        let n = t[comma + 1..t.len() - 1].trim();
        (n.len() == 1 && matches!(n.as_bytes()[0], b'1'..=b'9')).then(|| format!("{{{}}}", &t[open + 1..comma]))
    }
    match v {
        Value::String(s) => inner(s).map_or_else(|| v.clone(), Value::String),
        _ => v.clone(),
    }
}

/// The values of a block by name, in reading order: controls, then any stat or meter that carries a name.
/// `set` holds what the person has set since; a name not in it has its first value.
pub fn vars(root: &Value, set: &Vars) -> Vars {
    fn walk(v: &Value, d: usize, set: &Vars, vars: &mut Vars) {
        let Some(raw) = v.as_object().filter(|_| d <= 12) else { return };
        let o = norm_part(raw);
        if let Some(name) = text_of(at(&o, "name")).filter(|n| var_name(n)) {
            let now = set.get(name).copied();
            let found = match text_of(at(&o, "type")) {
                Some("slider") => now.or_else(|| num(at(&o, "value"))).or_else(|| num(at(&o, "min"))),
                Some("toggle") => now.or(Some(if boolean(at(&o, "value")) == Some(true) { 1.0 } else { 0.0 })),
                Some("pick") => at(&o, "options").and_then(Value::as_array).filter(|a| !a.is_empty()).map(|opts| {
                    let i = opts.iter().position(|x| same(Some(x), at(&o, "value"))).unwrap_or(0);
                    now.unwrap_or_else(|| option(opts.get(i), i))
                }),
                // Money is handed on as shown (the rounded amount is what is paid); any other figure before its rounding.
                Some("stat" | "meter") if text_of(at(&o, "unit")).is_some_and(money) => value(at(&o, "value"), vars),
                Some("stat" | "meter") => value(at(&o, "value").map(exact).as_ref(), vars),
                _ => None,
            };
            if let Some(x) = found {
                vars.insert(name.to_owned(), x);
            }
        }
        for k in ["children", "tabs"] {
            at(raw, k).and_then(Value::as_array).into_iter().flatten().for_each(|x| walk(x, d + 1, set, vars));
        }
    }
    let mut out = Vars::new();
    walk(root, 0, set, &mut out);
    out
}

// ---- other spellings

fn tone_word(v: Option<&Value>) -> Option<&'static str> {
    let mut w = text_of(v)?.to_lowercase();
    for pre in ["light", "dark"] {
        if let Some(rest) = w.strip_prefix(pre) {
            w = rest.strip_prefix([' ', '-']).unwrap_or(rest).to_owned();
            break;
        }
    }
    Some(TONES.iter().find(|t| **t == w).copied().or_else(|| lookup(COLOR_TONES, &w)).unwrap_or("plain"))
}

fn pick_key(o: &mut Obj, to: &str, from: &[&str]) {
    if o.contains_key(to) {
        return;
    }
    for k in from {
        if let Some(v) = o.remove(*k) {
            o.insert(to.to_owned(), v);
            return;
        }
    }
}

fn set_tone(o: &mut Obj) {
    if o.contains_key("tone") {
        let tone = tone_word(at(o, "tone")).unwrap_or("plain");
        o.insert("tone".to_owned(), tone.into());
    }
}

fn snake(s: &str) -> String {
    let mut out = String::new();
    let mut gap = false;
    for c in s.chars() {
        if c == ' ' || c == '-' {
            gap = true;
        } else {
            if gap {
                out.push('_');
            }
            gap = false;
            out.push(c);
        }
    }
    if gap {
        out.push('_');
    }
    out
}

/// A mark beside words: `bar` or `ring` (0 to 100), `dots` filled `of` so many, an `icon` by name, in a `tone`. `None`: it carries none.
pub fn norm_mark(raw: &Obj) -> Option<Obj> {
    if !MARK_KEYS.iter().any(|k| raw.contains_key(*k)) {
        return None;
    }
    let mut o = raw.clone();
    pick_key(&mut o, "bar", &["progress", "percent"]);
    pick_key(&mut o, "dots", &["rating", "stars"]);
    pick_key(&mut o, "of", &["outOf", "out_of", "max"]);
    pick_key(&mut o, "tone", &["color", "colour", "level"]);
    set_tone(&mut o);
    if let Some(s) = text_of(at(&o, "icon")) {
        let w = snake(&s.to_lowercase());
        match icon_name(&w) {
            Some(k) => o.insert("icon".to_owned(), k.into()),
            None => o.remove("icon"),
        };
    }
    Some(o)
}

/// An icon under its own name, from that or from another word for it.
fn icon_name(w: &str) -> Option<&'static str> {
    ICON_PATHS.iter().find(|(k, _)| *k == w).map(|(k, _)| *k).or_else(|| lookup(ICON_ALIASES, w))
}

fn cell_of(c: &Obj) -> Obj {
    let mut out = norm_mark(c).unwrap_or_else(|| c.clone());
    pick_key(&mut out, "text", &["value", "label"]);
    if let Some(n) = num(at(&out, "text")) {
        out.insert("text".to_owned(), plain(n).into());
    }
    with_spark(out, Some("text"))
}

const SPARK: usize = 60;

/// The course of a value as a small line: 2 to 60 numbers, oldest first, null where one is missing. `None`: that is no line.
fn spark_of(v: &Value) -> Option<Vec<Value>> {
    let written = |s: &str| {
        let s = s.trim();
        let plain = s.strip_prefix('-').unwrap_or(s).split('.').all(|p| !p.is_empty() && p.bytes().all(|b| b.is_ascii_digit())) && s.matches('.').count() < 2;
        s.parse::<f64>().ok().filter(|_| plain).map_or(Value::Null, |v| if v.fract() == 0.0 && v.abs() < 1e15 { Value::from(v as i64) } else { Value::from(v) })
    };
    let all: Vec<Value> = match v {
        Value::Array(a) => a.iter().map(|x| if num(Some(x)).is_some() { x.clone() } else { x.as_str().map_or(Value::Null, written) }).collect(),
        Value::String(s) => s.split(|c: char| c.is_whitespace() || "|,;".contains(c)).filter(|w| !w.is_empty()).map(written).collect(),
        _ => return None,
    };
    if all.iter().filter(|x| !x.is_null()).count() < 2 {
        return None;
    }
    if all.len() <= SPARK {
        return Some(all);
    }
    // More than a small line can show are thinned out evenly; the first and the newest stay.
    Some((0..SPARK).map(|i| all[i * (all.len() - 1) / (SPARK - 1)].clone()).collect())
}

/// A number of a small line in words.
fn spark_number(v: f64) -> String {
    if v.abs() < 1.0 {
        crate::rich_ui::trim::number_words(v)
    } else {
        number(v)
    }
}

/// A stat, pair, item or cell with its `spark` read: one that is no line is left out, and its newest number stands in `to` when no words do.
fn with_spark(mut o: Obj, to: Option<&str>) -> Obj {
    let short = o.remove("sparkline");
    let Some(written) = o.remove("spark").filter(|v| !v.is_null()).or(short) else { return o };
    let Some(line) = spark_of(&written) else { return o };
    if let (Some(to), Some(last)) = (to.filter(|k| at(&o, k).is_none_or(Value::is_null)), line.iter().rev().find_map(|v| num(Some(v)))) {
        o.insert(to.to_owned(), spark_number(last).into());
    }
    o.insert("spark".to_owned(), line.into());
    o
}

/// The numbers of a small line, `None` where one is missing.
pub fn spark(o: &Obj) -> Option<Vec<Option<f64>>> {
    Some(at(o, "spark")?.as_array()?.iter().map(|v| num(Some(v))).collect())
}

/// The points of a small line in a box of 1 by 1, in runs without a gap: a level course lies in the middle.
pub fn spark_runs(values: &[Option<f64>]) -> Vec<Vec<(f64, f64)>> {
    let (lo, hi) = values.iter().flatten().fold((f64::MAX, f64::MIN), |(lo, hi), v| (lo.min(*v), hi.max(*v)));
    let last = values.len().saturating_sub(1).max(1) as f64;
    let points: Vec<Option<(f64, f64)>> = values.iter().enumerate().map(|(i, v)| v.map(|v| (i as f64 / last, if hi > lo { 1.0 - (v - lo) / (hi - lo) } else { 0.5 }))).collect();
    points.split(Option::is_none).filter(|run| !run.is_empty()).map(|run| run.iter().copied().flatten().collect()).collect()
}

/// A small line in words: where it began and ended, and its ends in between. "50 to 60, lowest 48, highest 63".
pub fn spark_words(values: &[Option<f64>]) -> Option<String> {
    let seen: Vec<f64> = values.iter().copied().flatten().collect();
    let (first, last) = (seen.first()?, seen.last()?);
    let (lo, hi) = seen.iter().fold((*first, *first), |(lo, hi), v| (lo.min(*v), hi.max(*v)));
    Some(format!("{} to {}, lowest {}, highest {}", spark_number(*first), spark_number(*last), spark_number(lo), spark_number(hi)))
}

/// A stat that counts down: `until` is the moment, and `value` the same moment in words, for wherever nothing can count.
fn with_until(mut o: Obj) -> Obj {
    let Some(until) = o.remove("until") else { return o };
    let Some((until, words)) = until.as_str().and_then(|u| Some((u.trim().to_owned(), crate::rich_time::words(u)?))) else { return o };
    o.remove("unit");
    o.insert("until".to_owned(), until.into());
    o.insert("value".to_owned(), words.into());
    o
}

/// A timer that names a moment instead of a length is a stat that counts down to it.
fn counts_down(raw: &Obj) -> Option<Obj> {
    if ["seconds", "minutes", "duration", "time", "length"].iter().any(|k| raw.contains_key(*k)) {
        return None;
    }
    let mut o = raw.clone();
    o.insert("type".to_owned(), "stat".into());
    pick_key(&mut o, "until", &["to", "target", "date", "at", "deadline", "ends", "end"]);
    pick_key(&mut o, "label", &["title", "name", "text"]);
    crate::rich_time::read(text_of(at(&o, "until"))?)?;
    if !o.contains_key("label") {
        o.insert("label".to_owned(), "Time left".into());
    }
    Some(with_until(o))
}

fn map_list(o: &mut Obj, k: &str, f: impl Fn(&Value) -> Value) {
    if let Some(Value::Array(a)) = o.get_mut(k) {
        *a = a.iter().map(f).collect();
    }
}

/// What may stand behind the last column of a table row and still be a mark: a tone by its own name ...
fn tail_tone(w: &str) -> bool {
    TONES.contains(&w) || ["success", "warning", "error", "danger", "neutral", "primary", "secondary"].contains(&w)
}

/// ... or an icon that is plainly a mark.
fn tail_icon(w: &str) -> Option<&'static str> {
    match w {
        "check" | "tick" => Some("check"),
        "cross" => Some("cross"),
        _ => None,
    }
}

fn blank(c: &Value) -> bool {
    c.is_null() || c.as_str().is_some_and(|s| s.trim().is_empty())
}

/// A written value in words, as the server writes it: text, a number or yes/no.
fn said(c: &Value) -> String {
    match c {
        Value::String(s) => s.trim().to_owned(),
        Value::Bool(b) => b.to_string(),
        other => num(Some(other)).map(plain).unwrap_or_default(),
    }
}

/// "icon=check tone=good" as its words; `None`: the text is something else.
fn tail_pairs(s: &str) -> Option<Vec<Value>> {
    let words: Vec<&str> = s.split(|c: char| c.is_whitespace() || ",;=:".contains(c)).filter(|w| !w.is_empty()).collect();
    let keys = words.len() >= 2 && words.len().is_multiple_of(2) && words.chunks(2).all(|p| (p[0] == "tone" || p[0] == "icon") && p[1].chars().all(|c| c.is_ascii_alphabetic() || c == '_' || c == '-'));
    (keys && s.matches(['=', ':']).count() == words.len() / 2).then(|| words.into_iter().map(Value::from).collect())
}

/// Cells that are no values but a mark for the row: "good", "cross", "tone","good", "bar",35, "icon=check tone=good" or
/// { tone }. The mark (empty when there is nothing to it: blanks, or the word "text", the name of the key).
/// `None`: one of them is a value.
fn tail_mark(cells: &[Value]) -> Option<Obj> {
    let mut out = Obj::new();
    let mut set = |k: &str, v: Value| {
        if !out.contains_key(k) {
            out.insert(k.to_owned(), v);
        }
    };
    let words: Vec<Value> = cells.iter().flat_map(|c| c.as_str().and_then(tail_pairs).unwrap_or_else(|| vec![c.clone()])).collect();
    let mut i = 0;
    while i < words.len() {
        let c = &words[i];
        let next = words.get(i + 1);
        i += 1;
        if blank(c) {
            continue;
        }
        if let Some(o) = c.as_object() {
            if o.is_empty() || o.keys().any(|k| k != "tone" && k != "icon") {
                return None;
            }
            o.iter().for_each(|(k, v)| set(k, v.clone()));
            continue;
        }
        let w = c.as_str()?.trim().to_lowercase();
        let told = next.and_then(Value::as_str).map(|n| n.trim().to_lowercase()).unwrap_or_default();
        let tone = |w: &str| Value::from(tone_word(Some(&w.into())).unwrap_or("plain"));
        if w == "tone" && (tail_tone(&told) || lookup(COLOR_TONES, &told).is_some()) {
            set("tone", tone(&told));
            i += 1;
        } else if let Some(icon) = icon_name(&told).filter(|_| w == "icon") {
            set("icon", icon.into());
            i += 1;
        } else if let Some(part) = next.filter(|n| (w == "bar" || w == "ring") && num(Some(n)).is_some_and(|v| (0.0..=100.0).contains(&v))) {
            set(&w, part.clone());
            i += 1;
        } else if tail_tone(&w) {
            set("tone", tone(&w));
        } else if let Some(icon) = tail_icon(&w) {
            set("icon", icon.into());
        } else if w != "text" {
            return None;
        }
    }
    Some(out)
}

/// A cell with a mark beside its words; what it carries already stays.
fn mark_cell(c: &Value, mark: &Obj) -> Value {
    if mark.is_empty() || (blank(c) && !["icon", "bar", "ring"].iter().any(|k| mark.contains_key(*k))) {
        return c.clone();
    }
    let mut o = c.as_object().cloned().unwrap_or_default();
    if !c.is_object() && !blank(c) {
        o.insert("text".to_owned(), said(c).into());
    }
    if text_of(at(&o, "text")).is_some_and(|t| crate::approval::length(t) > 80) {
        return c.clone();
    }
    for (k, v) in mark {
        if !o.contains_key(k) {
            o.insert(k.clone(), v.clone());
        }
    }
    Value::Object(o)
}

/// The cells of a table under their own names: one written as a list of one is that one, and one that is the text of
/// such an object ("{\"text\": ...}") is the object. `None`: nothing was read that way.
fn table_cells(rows: &[Value]) -> Option<Vec<Value>> {
    fn inner(c: &Value) -> &Value {
        let mut x = c;
        while let Some([only]) = x.as_array().map(Vec::as_slice) {
            x = only;
        }
        if x.is_array() {
            c
        } else {
            x
        }
    }
    fn one(c: &Value) -> Value {
        let Some(s) = c.as_str() else { return inner(c).clone() };
        if !s.trim_start().starts_with(['{', '[']) {
            return c.clone();
        }
        match serde_json::from_str::<Value>(s) {
            Ok(x) if inner(&x).as_object().is_some_and(|o| at(o, "text").is_some_and(Value::is_string)) => inner(&x).clone(),
            _ => c.clone(),
        }
    }
    if !rows.iter().any(|r| r.as_array().is_some_and(|r| r.iter().any(|c| c.is_object() || one(c) != *c))) {
        return None;
    }
    let read = |r: &Value| match r {
        Value::Array(cells) => Value::Array(cells.iter().map(one).map(|c| c.as_object().map_or_else(|| c.clone(), |c| Value::Object(cell_of(c)))).collect()),
        other => other.clone(),
    };
    Some(rows.iter().map(read).collect())
}

type Cells = Vec<Vec<Value>>;

/// The columns and rows of a table made to fit each other, so that a row with a cell too many or too few does not cost
/// the whole table, and no value is lost or put under a heading it does not belong to. `None`: they fit, or nothing can
/// be done.
///  1. A cell written as a list ("Soft","cross","bad") is its words and their mark, or its words with commas between.
///  2. Blank cells beyond the last column go. When all that is left there is marks, each colors the last filled cell of its row.
///  3. Otherwise they are values: they keep a column of their own without a heading (up to 8 columns).
///  4. Short rows are filled up with blanks. When every row (two or more) is short by the same, the last heading they
///     reach names all the columns left ("Replace / Repair"): which of them a value belongs to is not known.
fn square_table(mut heads: Vec<String>, rows_raw: &[Value]) -> Option<(Vec<String>, Cells)> {
    let n = heads.len();
    if !(1..=8).contains(&n) || rows_raw.is_empty() {
        return None;
    }
    let mut lists = false;
    let mut rows: Cells = Vec::new();
    for r in rows_raw {
        let cells = r.as_array().filter(|r| !r.is_empty())?;
        rows.push(
            cells
                .iter()
                .map(|c| {
                    let Some(l) = c.as_array().filter(|l| l.len() >= 2 && l.iter().all(|x| x.is_string() || num(Some(x)).is_some())) else { return c.clone() };
                    lists = true;
                    match if blank(&l[0]) { None } else { tail_mark(&l[1..]) } {
                        Some(mark) => mark_cell(&l[0], &mark),
                        None => l.iter().filter(|x| !blank(x)).map(said).collect::<Vec<_>>().join(", ").into(),
                    }
                })
                .collect(),
        );
    }
    if rows.iter().all(|r| r.len() == n) {
        return lists.then_some((heads, rows));
    }
    for r in &mut rows {
        while r.len() > n && r.last().is_some_and(blank) {
            r.pop();
        }
    }
    let long = rows.iter().any(|r| r.len() > n);
    if long {
        let marks: Option<Vec<Obj>> = rows.iter().map(|r| tail_mark(r.get(n..).unwrap_or_default())).collect();
        // Tones in the last column too: then these are the words of a table about good and bad, not marks.
        let spoken = n > 1 && rows.iter().filter(|r| r.len() > n).all(|r| r[n - 1].as_str().is_some_and(|c| tail_tone(&c.trim().to_lowercase())));
        if let Some(marks) = marks.filter(|_| !spoken) {
            for (r, mark) in rows.iter_mut().zip(&marks) {
                r.truncate(n);
                let last = r.iter().rposition(|c| !blank(c)).unwrap_or(0);
                r[last] = mark_cell(&r[last], mark);
            }
        } else {
            let wide = rows.iter().map(Vec::len).max().unwrap_or(n);
            if wide > 8 {
                return None;
            }
            heads.resize(wide, String::new());
        }
    }
    let len = rows[0].len();
    if !long && rows.len() > 1 && len > 1 && len < n && rows.iter().all(|r| r.len() == len) {
        let joined = heads[len - 1..].iter().filter(|h| !h.trim().is_empty()).cloned().collect::<Vec<_>>().join(" / ");
        if crate::approval::length(&joined) <= 60 {
            heads.truncate(len - 1);
            heads.push(joined);
            return Some((heads, rows));
        }
    }
    for r in &mut rows {
        r.resize(heads.len(), "".into());
    }
    Some((heads, rows))
}

/// What the keys of a compare row may be called besides the names of the sides.
const COMPARE_LABELS: &[&str] = &["label", "name", "title", "aspect", "feature"];
const COMPARE_NOTES: &[&str] = &["note", "detail", "comment"];
const COMPARE_OTHER: &[&str] = &["text", "type", "id", "values", "value", "icon", "tone", "color"];

/// `compare` written as a part: the table it means. Two or more names (left and right, a and b, or columns) and rows of
/// a label with one value a name become a table with the labels in the first column. A row may be a list, a line with
/// bars between, or an object keyed by side or by name ({ label, left, right }, { label, "Tea": .., "Coffee": .. },
/// { label, values }); names that stand nowhere else are the keys of the rows. A row with one value for all sides
/// ({ text, value }) stands under all the names. Also written as lines of words ("A | B", then "label | a | b", perhaps
/// "Pick: A"). With other children it is those children one under the other. `None`: left as it is.
fn compare(raw: &Obj) -> Option<Obj> {
    const SIDES: [&[&str]; 2] = [&["left", "a", "A"], &["right", "b", "B"]];
    fn word(v: Option<&Value>) -> Option<String> {
        text_of(v).map(str::trim).filter(|s| !s.is_empty()).map(str::to_owned).or_else(|| num(v).map(plain))
    }
    fn first<'a>(o: &'a Obj, keys: &[&str]) -> Option<&'a Value> {
        keys.iter().find_map(|k| o.get(*k))
    }
    fn low(s: &str) -> String {
        s.trim().to_lowercase()
    }
    fn table(title: Option<&String>, head: Vec<String>, rows: Cells) -> Obj {
        let mut o = Obj::new();
        o.insert("type".to_owned(), "table".into());
        if let Some(t) = title {
            o.insert("title".to_owned(), t.clone().into());
        }
        o.insert("columns".to_owned(), head.into());
        o.insert("rows".to_owned(), rows.into_iter().map(Value::Array).collect::<Vec<_>>().into());
        o
    }
    fn stack(children: Vec<Value>) -> Obj {
        let mut o = Obj::new();
        o.insert("type".to_owned(), "stack".into());
        o.insert("children".to_owned(), children.into());
        o
    }
    fn notice(pick: String) -> Value {
        serde_json::json!({ "type": "notice", "level": "success", "title": "Pick", "text": pick })
    }
    fn split(l: &str) -> Vec<Value> {
        l.split('|').map(|c| Value::String(c.trim().to_owned())).collect()
    }
    /// "Tea vs. Coffee" as its names: the word stands alone, with or without a period.
    fn versus(l: &str) -> Option<Vec<String>> {
        let mut names = vec![Vec::new()];
        for w in l.split_whitespace() {
            if w.eq_ignore_ascii_case("vs") || w.eq_ignore_ascii_case("vs.") {
                names.push(Vec::new());
            } else {
                names.last_mut()?.push(w);
            }
        }
        (names.len() > 1 && names.iter().all(|n| !n.is_empty())).then(|| names.iter().map(|n| n.join(" ")).collect())
    }
    /// Names written as a list, or as one line with bars or "vs" between.
    fn listed(v: &Value) -> Option<Vec<String>> {
        match v {
            Value::Array(a) => Some(a.iter().map(|c| word(Some(c)).unwrap_or_default()).collect()),
            Value::String(l) if l.contains('|') => Some(l.split('|').map(|c| c.trim().to_owned()).collect()),
            Value::String(l) => versus(l),
            _ => None,
        }
    }
    let title = word(first(raw, &["title", "name"]));
    // A row that says "Pick: A" is no row.
    fn pick_row(r: &Value) -> Option<&str> {
        let l = r.as_str()?.trim_start();
        l.get(..5).filter(|h| h.eq_ignore_ascii_case("pick:")).map(|_| &l[5..])
    }
    let written = first(raw, &["rows", "items"]).and_then(Value::as_array);
    let rows_raw: Vec<Value> = written.into_iter().flatten().filter(|r| pick_row(r).is_none()).cloned().collect();
    let picked = word(first(raw, &["pick", "Pick"])).or_else(|| written?.iter().find_map(pick_row).map(|p| p.trim().to_owned()).filter(|p| !p.is_empty()));
    let note = word(first(raw, &["note", "Note"]));
    // The table with what is said beside it: the pick, and a note.
    let told = |t: Obj| {
        let mut all = vec![Value::Object(t)];
        all.extend(picked.clone().map(notice));
        all.extend(note.as_ref().map(|n| serde_json::json!({ "type": "text", "text": n })));
        match all.pop() {
            Some(Value::Object(t)) if all.is_empty() => t,
            last => {
                all.extend(last);
                stack(all)
            }
        }
    };
    if !rows_raw.is_empty() {
        let cols = first(raw, &["columns", "names", "options", "headers", "header"]).and_then(listed);
        let listed_names = cols.is_some();
        let mut names = cols.unwrap_or_else(|| SIDES.iter().map(|k| word(first(raw, k)).unwrap_or_default()).collect());
        let mut keyed = false;
        let row_keys = |r: &Obj| -> Vec<String> { r.keys().filter(|k| ![COMPARE_LABELS, COMPARE_NOTES, COMPARE_OTHER].iter().any(|l| l.contains(&low(k).as_str()))).cloned().collect() };
        if names.iter().all(String::is_empty) {
            // Nobody named the sides: they are the keys every row has, or the title says them ("Tea vs Coffee").
            let keys = rows_raw.iter().map(|r| r.as_object().map(row_keys)).collect::<Option<Vec<_>>>().and_then(|all| all.iter().all(|k| *k == all[0]).then(|| all[0].clone()));
            if let Some(keys) = keys.filter(|k| k.len() >= 2 && !k.iter().any(|k| SIDES.iter().any(|s| s.contains(&k.as_str())))) {
                names = keys.iter().map(|k| k.trim().to_owned()).collect();
                keyed = true;
            } else if let Some(t) = title.as_ref().and_then(|t| listed(&Value::String(t.clone()))) {
                names = t;
            }
        }
        if (2..=7).contains(&names.len()) {
            let (mut ones, mut objects) = (0, 0);
            let find = |r: &Obj, name: &str| r.keys().find(|k| !name.trim().is_empty() && low(k) == low(name)).cloned();
            let label_of = |r: &Obj| {
                COMPARE_LABELS
                    .iter()
                    .find(|k| r.contains_key(**k))
                    .map(|k| (*k).to_owned())
                    .or_else(|| COMPARE_LABELS.iter().find_map(|k| find(r, k)))
                    .or_else(|| if names.len() > 2 { find(r, &names[0]) } else { None })
                    .or_else(|| find(r, "text"))
            };
            // The first of three or more names is the heading of the labels when a row has its label under it.
            let headed = names.len() > 2 && rows_raw.iter().filter_map(Value::as_object).any(|r| find(r, &names[0]).is_some_and(|k| Some(k) == label_of(r)));
            let mut read = |r0: &Value| -> Option<Vec<Value>> {
                let mut own = Obj::new();
                let (label, vals): (Option<Value>, Vec<Option<Value>>) = match r0 {
                    Value::Array(a) => (a.first().cloned(), a.iter().skip(1).cloned().map(Some).collect()),
                    Value::String(l) if l.contains('|') => {
                        let cells = split(l);
                        (cells.first().cloned(), cells.into_iter().skip(1).map(Some).collect())
                    }
                    Value::Object(r) => {
                        objects += 1;
                        let label_key = label_of(r);
                        let keys_of: Vec<Option<String>> = names.iter().skip(usize::from(headed)).map(|n| find(r, n)).collect();
                        let said: Vec<&String> = r
                            .keys()
                            .filter(|k| {
                                let k = k.to_ascii_lowercase();
                                k == "vs" || k.strip_prefix("value").map(|d| d.strip_prefix(' ').unwrap_or(d)).is_some_and(|d| d.is_empty() || (d.len() == 1 && d.as_bytes()[0].is_ascii_digit()))
                            })
                            .collect();
                        let mut vals: Vec<Option<Value>> = if let Some(vs) = at(r, "values").and_then(Value::as_array) {
                            vs.iter().cloned().map(Some).collect()
                        } else if SIDES.iter().any(|k| first(r, k).is_some()) {
                            SIDES.iter().map(|k| first(r, k).cloned()).collect()
                        } else if keys_of.iter().any(|k| k.is_some() && *k != label_key) {
                            keys_of.iter().map(|k| k.as_ref().and_then(|k| r.get(k)).cloned()).collect()
                        } else if said.len() == names.len() {
                            said.iter().map(|k| r.get(*k).cloned()).collect()
                        } else if let [only] = said[..] {
                            ones += 1;
                            let v = r.get(only);
                            vec![Some(if v.is_some_and(Value::is_object) {
                                v.cloned()?
                            } else {
                                let mut m: Obj = r.iter().filter(|(k, _)| Some(*k) != label_key.as_ref() && *k != only && !COMPARE_NOTES.contains(&k.as_str())).map(|(k, v)| (k.clone(), v.clone())).collect();
                                m.insert("text".to_owned(), word(v).unwrap_or_default().into());
                                Value::Object(m)
                            })]
                        } else {
                            // Keys that begin like the names ("Lease" for "Leasing") are the names, when each finds one of its own.
                            let start = |s: &str| low(s).chars().take(3).collect::<String>();
                            let keys: Vec<String> = row_keys(r).into_iter().filter(|k| Some(k) != label_key.as_ref()).collect();
                            let like: Vec<Vec<&String>> = names.iter().map(|n| keys.iter().filter(|k| start(k) == start(n)).collect()).collect();
                            let mut each: Vec<&String> = like.iter().filter(|l| l.len() == 1).map(|l| l[0]).collect();
                            let found = each.iter().map(|k| r.get(*k).cloned()).collect();
                            each.sort();
                            each.dedup();
                            if low(&names[0]).chars().count() < 3 || keys.len() != names.len() || each.len() != names.len() {
                                return None;
                            }
                            found
                        };
                        if let Some(aside) = word(first(r, COMPARE_NOTES)) {
                            vals.push(Some(aside.into()));
                        }
                        // A mark on the whole row stands with its label.
                        if said.len() != 1 {
                            own.extend(["icon", "tone", "color"].iter().filter_map(|k| r.get(*k).filter(|v| v.is_string()).map(|v| ((*k).to_owned(), v.clone()))));
                        }
                        (label_key.and_then(|k| r.get(&k).cloned()), vals)
                    }
                    _ => return None,
                };
                let mut lead = Value::String(word(label.as_ref())?);
                if !own.is_empty() {
                    own.insert("text".to_owned(), lead);
                    lead = Value::Object(own);
                }
                let mut row = vec![lead];
                row.extend(vals.into_iter().map(|x| match x {
                    Some(o @ Value::Object(_)) => o,
                    Some(Value::Array(a)) if !a.is_empty() => Value::Array(a),
                    Some(Value::Bool(b)) => if b { "yes" } else { "no" }.into(),
                    other => Value::String(word(other.as_ref()).unwrap_or_default()),
                }));
                Some(row)
            };
            let rows: Cells = rows_raw.iter().map(&mut read).collect::<Option<_>>().unwrap_or_default();
            let named = |head: &[String]| head.iter().skip(1).all(|n| !n.is_empty());
            let square = |head: Vec<String>, rows: &Cells| {
                let rows: Vec<Value> = rows.iter().cloned().map(Value::Array).collect();
                square_table(head, table_cells(&rows).as_deref().unwrap_or(&rows))
            };
            let joined = names.join(" / ");
            if !rows.is_empty() && ones > 0 && names.iter().all(|n| !n.is_empty()) && crate::approval::length(&joined) <= 60 {
                // One value for all sides: it stands under all the names. A mix of both kinds of rows cannot be told apart.
                if ones == rows_raw.len() {
                    let head = vec![String::new(), joined];
                    let (head, rows) = square(head.clone(), &rows).unwrap_or((head, rows));
                    return Some(told(table(title.as_ref(), head, rows)));
                }
            } else if !rows.is_empty() && ones == 0 {
                // Columns written with a name for the labels in front ("", "A", "B") name one cell more than the values.
                let wide = rows[0].len();
                let head: Vec<String> = if !keyed && wide == names.len() && (objects == 0 || listed_names) { names.clone() } else { std::iter::once(String::new()).chain(names.iter().cloned()).collect() };
                // A single row with fewer values than sides does not say whose they are: they stand with its label ("In law: a vegetable").
                let even = rows.len() > 1 && rows.iter().all(|r| r.len() == wide);
                let gather = |r: Vec<Value>| {
                    if r.len() < 2 || r.len() >= head.len() || !r.iter().all(Value::is_string) {
                        return r;
                    }
                    let vals = r[1..].iter().filter_map(Value::as_str).filter(|x| !x.is_empty()).collect::<Vec<_>>().join(", ");
                    let all = [r[0].as_str().unwrap_or_default(), &vals].into_iter().filter(|x| !x.is_empty()).collect::<Vec<_>>().join(": ");
                    if crate::approval::length(&all) > 80 {
                        return r;
                    }
                    let mut row = vec![Value::from(""); head.len()];
                    row[0] = all.into();
                    row
                };
                let full: Cells = if even { rows } else { rows.into_iter().map(gather).collect() };
                let fit = if full.iter().all(|r| r.len() == head.len()) {
                    Some((head.clone(), full))
                } else if even || full.iter().all(|r| r.len() >= head.len()) {
                    square(head.clone(), &full)
                } else {
                    None
                };
                if let Some((heads, rows)) = fit.filter(|_| named(&head)) {
                    return Some(told(table(title.as_ref(), heads, rows)));
                }
            }
        }
    }
    let kids: &[Value] = at(raw, "children").and_then(Value::as_array).map_or(&[], Vec::as_slice);
    fn kid_words(k: &Value) -> Option<&str> {
        k.as_str().or_else(|| k.as_object().filter(|o| text_of(at(o, "type")) == Some("text")).and_then(|o| text_of(at(o, "text"))))
    }
    let line_words: Option<String> = match text_of(at(raw, "text")) {
        Some(t) => Some(t.to_owned()),
        None if !kids.is_empty() => kids.iter().map(kid_words).collect::<Option<Vec<_>>>().map(|l| l.join("\n")),
        None => None,
    };
    if let Some(text) = line_words {
        let is_pick = |l: &str| l.get(..5).is_some_and(|h| h.eq_ignore_ascii_case("pick:"));
        let ls: Vec<&str> = text.split('\n').map(str::trim).filter(|l| !l.is_empty()).collect();
        let pick = ls.iter().find(|l| is_pick(l)).map(|l| l[5..].trim_start().to_owned());
        let cells: Vec<Vec<&str>> = ls.iter().filter(|l| !is_pick(l)).map(|l| l.split('|').map(str::trim).collect()).collect();
        if let Some(head) = cells.first().filter(|h| (2..=7).contains(&h.len()) && cells.len() >= 2 && cells[1..].iter().all(|r| r.len() == h.len() + 1)) {
            let head_row = std::iter::once(String::new()).chain(head.iter().map(|h| (*h).to_owned())).collect();
            let t = table(title.as_ref(), head_row, cells[1..].iter().map(|r| r.iter().map(|c| Value::String((*c).to_owned())).collect()).collect());
            return Some(match pick.filter(|p| !p.is_empty()) {
                None => told(t),
                Some(p) => stack(vec![Value::Object(t), notice(p)]),
            });
        }
    }
    (!kids.is_empty()).then(|| stack(kids.to_vec()))
}

/// A part with its type and keys under their own names. Only the new parts are touched: what drew before is read as before.
/// `steps` used as a part is a numbered list: its `lines` (or `items`, `steps`) are the items, each a line as in the
/// steps block ("1. Title | detail") or an object with a title and a detail; a title stands above. `None`: left as it is.
fn steps(raw: &Obj) -> Option<Obj> {
    fn words(v: Option<&Value>) -> Option<String> {
        v.and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty()).map(str::to_owned)
    }
    let src = at(raw, "lines").or_else(|| at(raw, "items")).or_else(|| at(raw, "steps")).and_then(Value::as_array).filter(|a| !a.is_empty())?;
    let mut items = Vec::new();
    for x in src {
        let (text, detail) = match x {
            Value::Object(o) => {
                let title = words(at(o, "title"));
                let detail = words(at(o, "detail")).or_else(|| title.as_ref().and_then(|_| words(at(o, "text"))));
                (title.or_else(|| words(at(o, "text"))).or_else(|| words(at(o, "label"))), detail)
            }
            Value::String(l) => {
                let l = l.trim_start();
                let digits = l.chars().take_while(char::is_ascii_digit).count();
                let cut = match l[digits..].chars().next() {
                    Some('.' | ')') if digits > 0 => l[digits + 1..].trim_start(),
                    _ => l,
                };
                match cut.split_once('|') {
                    Some((a, b)) => (words(Some(&Value::String(a.to_owned()))), words(Some(&Value::String(b.to_owned())))),
                    None => (words(Some(&Value::String(cut.to_owned()))), None),
                }
            }
            _ => (None, None),
        };
        let mut item = Obj::new();
        item.insert("text".to_owned(), text?.into());
        if let Some(d) = detail {
            item.insert("detail".to_owned(), d.into());
        }
        items.push(Value::Object(item));
    }
    let mut list = Obj::new();
    list.insert("type".to_owned(), "list".into());
    list.insert("ordered".to_owned(), true.into());
    list.insert("items".to_owned(), items.into());
    let Some(title) = words(at(raw, "title")) else { return Some(list) };
    let mut head = Obj::new();
    head.insert("type".to_owned(), "text".into());
    head.insert("text".to_owned(), title.into());
    let mut stack = Obj::new();
    stack.insert("type".to_owned(), "stack".into());
    stack.insert("children".to_owned(), vec![Value::Object(head), Value::Object(list)].into());
    Some(stack)
}

pub fn norm_part(raw: &Obj) -> Obj {
    let t0 = text_of(at(raw, "type")).unwrap_or_default();
    let t = lookup(PART_ALIASES, &t0.to_lowercase()).unwrap_or(t0).to_owned();
    let typed = || {
        let mut o = raw.clone();
        o.insert("type".to_owned(), t.clone().into());
        o
    };
    if t == "compare" {
        return compare(raw).map_or_else(|| raw.clone(), |c| norm_part(&c));
    }
    if t == "steps" {
        return steps(raw).unwrap_or_else(|| raw.clone());
    }
    if t == "list" || t == "pairs" {
        let Some(items) = at(raw, "items").and_then(Value::as_array) else { return raw.clone() };
        if !items.iter().any(|x| x.as_object().is_some_and(|o| MARK_KEYS.iter().chain(SPARK_KEYS).any(|k| o.contains_key(*k)))) {
            return raw.clone();
        }
        let mut o = raw.clone();
        map_list(&mut o, "items", |x| match x.as_object() {
            Some(i) => with_spark(norm_mark(i).unwrap_or_else(|| i.clone()), (t == "pairs").then_some("value")).into(),
            None => x.clone(),
        });
        return o;
    }
    if t == "stat" {
        return with_until(with_spark(typed(), Some("value")));
    }
    if t == "timer" {
        if let Some(o) = counts_down(raw) {
            return o;
        }
    }
    if t == "table" {
        let Some(rows) = at(raw, "rows").and_then(Value::as_array) else { return raw.clone() };
        let read = table_cells(rows);
        let heads = at(raw, "columns").and_then(Value::as_array).and_then(|c| c.iter().map(|c| c.as_str().map(str::to_owned)).collect::<Option<Vec<_>>>());
        let fit = heads.and_then(|h| square_table(h, read.as_deref().unwrap_or(rows)));
        let mut o = raw.clone();
        match (fit, read) {
            (Some((heads, rows)), _) => {
                o.insert("columns".to_owned(), heads.into());
                o.insert("rows".to_owned(), rows.into_iter().map(Value::Array).collect::<Vec<_>>().into());
            }
            (None, Some(rows)) => drop(o.insert("rows".to_owned(), rows.into())),
            (None, None) => {}
        }
        return o;
    }
    // A chart whose kind says "stacked" is a stacked bar chart.
    if t == "chart" && at(raw, "kind").and_then(Value::as_str).is_some_and(|k| k.to_lowercase().contains("stacked")) {
        let mut o = typed();
        o.insert("kind".to_owned(), "bar".into());
        o.insert("stacked".to_owned(), true.into());
        return o;
    }
    // The children of a form that have a name and no type are its fields; options written as one line are split at the commas.
    if t == "form" {
        let bare = |k: &Value| k.as_object().is_some_and(|k| !k.contains_key("type") && at(k, "name").is_some_and(Value::is_string));
        if at(raw, "children").and_then(Value::as_array).is_some_and(|kids| kids.iter().any(bare)) {
            let mut o = typed();
            map_list(&mut o, "children", |k| match k.as_object().filter(|_| bare(k)) {
                Some(k) => {
                    let mut field = Obj::new();
                    field.insert("type".to_owned(), "field".into());
                    field.extend(k.clone());
                    Value::Object(field)
                }
                None => k.clone(),
            });
            return o;
        }
    }
    if t == "field" {
        if let Some(line) = at(raw, "options").and_then(Value::as_str) {
            let mut o = typed();
            o.insert("options".to_owned(), line.split(',').map(str::trim).filter(|x| !x.is_empty()).map(Value::from).collect::<Vec<_>>().into());
            return o;
        }
    }
    if t == "lanes" {
        return norm_lanes(typed());
    }
    if !["slider", "pick", "toggle", "timer", "draw"].contains(&t.as_str()) {
        return if t == t0 { raw.clone() } else { typed() };
    }
    let mut o = typed();
    if let Some(name) = text_of(at(&o, "name")) {
        let name = snake(name.trim());
        o.insert("name".to_owned(), name.into());
    }
    match t.as_str() {
        "slider" => pick_key(&mut o, "value", &["start", "default", "initial"]),
        "pick" => {
            pick_key(&mut o, "options", &["choices", "items", "values"]);
            pick_key(&mut o, "value", &["start", "default", "selected", "initial"]);
            map_list(&mut o, "options", |x| match x.as_object() {
                Some(x) => ["label", "text", "value"].iter().find_map(|k| at(x, k).filter(|v| !v.is_null())).cloned().unwrap_or(Value::Null),
                None => x.clone(),
            });
        }
        "toggle" => pick_key(&mut o, "value", &["on", "default", "checked", "start"]),
        "timer" => {
            pick_key(&mut o, "seconds", &["duration", "time"]);
            if !o.contains_key("seconds") {
                if let Some(m) = num(at(&o, "minutes")) {
                    o.insert("seconds".to_owned(), (m * 60.0 + 0.5).floor().into());
                    o.remove("minutes");
                }
            }
            pick_key(&mut o, "label", &["title", "name"]);
        }
        _ => {
            pick_key(&mut o, "shapes", &["items", "elements", "children", "content"]);
            pick_key(&mut o, "caption", &["title", "label"]);
            pick_key(&mut o, "alt", &["description", "desc"]);
            for key in ["caption", "alt"] {
                if text_of(at(&o, key)).is_some_and(|s| s.trim().is_empty()) {
                    o.remove(key);
                }
            }
            if let Some(Value::Array(list)) = o.get_mut("shapes") {
                let all: Vec<Value> = list.iter().map(|x| x.as_object().map_or_else(|| x.clone(), |x| Value::Object(norm_shape(x)))).collect();
                *list = all.into_iter().filter(|x| !x.as_object().is_some_and(|x| text_of(at(x, "shape")) == Some("label") && !x.contains_key("text"))).collect();
            }
        }
    }
    o
}

fn numeric(s: &str) -> bool {
    let s = s.strip_prefix('-').unwrap_or(s);
    let (whole, frac) = s.split_once('.').map_or((s, None), |(a, b)| (a, Some(b)));
    let digits = |t: &str| !t.is_empty() && t.bytes().all(|b| b.is_ascii_digit());
    digits(whole) && frac.is_none_or(digits)
}

fn norm_lanes(mut o: Obj) -> Obj {
    pick_key(&mut o, "labels", &["columns", "scale", "days", "hours", "stops"]);
    pick_key(&mut o, "rows", &["lanes", "tracks", "children"]);
    let labels: Vec<String> = at(&o, "labels").and_then(Value::as_array).map(|a| a.iter().map(|l| words(Some(l)).trim().to_lowercase()).collect()).unwrap_or_default();
    // A place written as a label ("Tue") is that label's place on the scale.
    let place = |v: &Value, end: bool| -> Value {
        let Some(s) = v.as_str() else { return v.clone() };
        let w = s.trim();
        match labels.iter().position(|l| *l == w.to_lowercase()) {
            Some(i) => ((i + usize::from(end)) as f64).into(),
            None if numeric(w) => w.parse::<f64>().map_or_else(|_| v.clone(), Value::from),
            None => v.clone(),
        }
    };
    let item = |x: &Value| -> Value {
        let Some(x) = x.as_object() else { return x.clone() };
        let mut b = x.clone();
        pick_key(&mut b, "from", &["at", "start", "day", "col", "column"]);
        pick_key(&mut b, "to", &["end", "until"]);
        pick_key(&mut b, "label", &["title", "text", "name"]);
        pick_key(&mut b, "tone", &["color", "colour", "level"]);
        for (k, end) in [("from", false), ("to", true)] {
            if let Some(v) = at(&b, k).map(|v| place(v, end)) {
                b.insert(k.to_owned(), v);
            }
        }
        for k in ["span", "length", "duration"] {
            if let (Some(n), Some(from), false) = (num(at(&b, k)), num(at(&b, "from")), b.contains_key("to")) {
                b.insert("to".to_owned(), (from + n).into());
                b.remove(k);
            }
        }
        set_tone(&mut b);
        Value::Object(b)
    };
    map_list(&mut o, "rows", |r| {
        let Some(r) = r.as_object() else { return r.clone() };
        let mut row = r.clone();
        pick_key(&mut row, "label", &["title", "name"]);
        pick_key(&mut row, "items", &["bars", "events", "blocks", "spans", "children"]);
        map_list(&mut row, "items", item);
        Value::Object(row)
    });
    o
}

/// "40", "40%", " 0.4 ": a share written as words.
fn share_text(s: &str) -> Option<f64> {
    let t = s.trim();
    let t = t.strip_suffix('%').unwrap_or(t).trim_end();
    (numeric(t) && !t.starts_with('-')).then(|| t.parse().ok()).flatten()
}

fn norm_shape(x: &Obj) -> Obj {
    let mut sh = x.clone();
    pick_key(&mut sh, "shape", &["type", "kind"]);
    let k0 = text_of(at(&sh, "shape")).unwrap_or_default().to_lowercase();
    let k = lookup(SHAPE_ALIASES, &k0).map_or(k0.clone(), str::to_owned);
    sh.insert("shape".to_owned(), k.clone().into());
    for (written, key) in [("arrow", "arrow"), ("polygon", "closed"), ("curve", "smooth"), ("spline", "smooth")] {
        if k0 == written && !sh.contains_key(key) {
            sh.insert(key.to_owned(), true.into());
        }
    }
    for key in ["label", "text"] {
        if let Some(v) = text_of(at(&sh, key)) {
            let tr = v.trim();
            if tr.is_empty() {
                sh.remove(key);
            } else if units(tr) > 60 {
                let short = format!("{}\u{2026}", String::from_utf16_lossy(&tr.encode_utf16().take(59).collect::<Vec<_>>()));
                sh.insert(key.to_owned(), short.into());
            }
        }
    }
    pick_key(&mut sh, "x", &["cx", "left"]);
    pick_key(&mut sh, "y", &["cy", "top"]);
    pick_key(&mut sh, "share", &["part", "lit", "filled", "percent"]);
    pick_key(&mut sh, "side", &["from_side", "edge"]);
    if let Some(n) = text_of(at(&sh, "share")).and_then(share_text) {
        sh.insert("share".to_owned(), n.into());
    }
    if let Some(v) = num(at(&sh, "share")) {
        sh.insert("share".to_owned(), (if v > 1.0 { v / 100.0 } else { v }).clamp(0.0, 1.0).into());
    }
    if let Some(s) = text_of(at(&sh, "side")) {
        let side = s.trim().to_lowercase();
        let side = lookup(SIDES, &side).map_or(side.clone(), str::to_owned);
        sh.insert("side".to_owned(), side.into());
    }
    if !sh.contains_key("share") {
        sh.remove("side");
    }
    pick_key(&mut sh, "w", &["width"]);
    pick_key(&mut sh, "h", &["height"]);
    pick_key(&mut sh, "r", &["radius", "rx"]);
    pick_key(&mut sh, "x1", &["fromX"]);
    pick_key(&mut sh, "y1", &["fromY"]);
    pick_key(&mut sh, "x2", &["toX"]);
    pick_key(&mut sh, "y2", &["toY"]);
    if let (true, Some(from), Some(to)) = (k == "line", at(&sh, "from").and_then(Value::as_array).cloned(), at(&sh, "to").and_then(Value::as_array).cloned()) {
        for (key, v) in [("x1", from.first()), ("y1", from.get(1)), ("x2", to.first()), ("y2", to.get(1))] {
            match v {
                Some(v) => drop(sh.insert(key.to_owned(), v.clone())),
                // Half a point is no point: the line is left out when it is checked.
                None if from.len() < 2 || to.len() < 2 => drop(sh.remove(key)),
                None => {}
            }
        }
        sh.remove("from");
        sh.remove("to");
    }
    if k == "label" {
        pick_key(&mut sh, "text", &["label", "content", "value"]);
    } else {
        pick_key(&mut sh, "label", &["text", "title", "name"]);
    }
    pick_key(&mut sh, "tone", &["color", "colour", "level", "stroke"]);
    if let Some(f) = text_of(at(&sh, "fill")).map(str::to_owned) {
        if !sh.contains_key("tone") {
            sh.insert("tone".to_owned(), f.clone().into());
        }
        let none = f.eq_ignore_ascii_case("none") || f.eq_ignore_ascii_case("transparent");
        sh.insert("fill".to_owned(), (!none).into());
    }
    if text_of(at(&sh, "tone")).is_some() {
        set_tone(&mut sh);
    }
    sh
}

// ---- the rules of each new part (a part that breaks one is shown as its words by `rich_ui`)

/// A part broke a rule.
#[derive(Debug)]
pub struct Bad;
type Rule<T> = Result<T, Bad>;

fn words_at(o: &Obj, k: &str, min: usize, max: usize, req: bool) -> Rule<Option<String>> {
    match at(o, k) {
        None | Some(Value::Null) if req => Err(Bad),
        None | Some(Value::Null) => Ok(None),
        Some(v) => {
            let t = v.as_str().ok_or(Bad)?.trim();
            if units(t) < min || units(t) > max {
                return Err(Bad);
            }
            Ok(Some(t.to_owned()))
        }
    }
}
fn flag(o: &Obj, k: &str) -> Rule<Option<bool>> {
    at(o, k).map(|v| v.as_bool().ok_or(Bad)).transpose()
}
fn number_at(o: &Obj, k: &str) -> Rule<Option<f64>> {
    at(o, k).map(|v| num(Some(v)).ok_or(Bad)).transpose()
}
fn one_of(o: &Obj, k: &str, allowed: &[&str]) -> Rule<Option<String>> {
    at(o, k).map(|v| v.as_str().filter(|s| allowed.contains(s)).map(str::to_owned).ok_or(Bad)).transpose()
}
fn list<'a>(o: &'a Obj, k: &str, min: usize, max: usize) -> Rule<&'a Vec<Value>> {
    at(o, k).and_then(Value::as_array).filter(|a| (min..=max).contains(&a.len())).ok_or(Bad)
}

/// What a block's formulas are checked against: its values as first shown, and every name a formula uses.
pub struct Ctx {
    pub vars: Vars,
    pub used: BTreeSet<String>,
}

impl Ctx {
    pub fn of(root: &Value) -> Ctx {
        Ctx { vars: vars(root, &Vars::new()), used: names_used(root) }
    }
}

/// Every `{formula}` in shown words must work out with the block's values as first shown.
pub fn formulas(v: Option<&Value>, x: &Ctx) -> Rule<()> {
    let Some(s) = text_of(v).filter(|_| !x.vars.is_empty()) else { return Ok(()) };
    if formulas_in(&s.chars().collect::<Vec<_>>()).iter().all(|(_, _, inner)| calc(inner, &x.vars).is_some()) {
        Ok(())
    } else {
        Err(Bad)
    }
}
fn live(v: Option<&Value>, x: &Ctx) -> Rule<f64> {
    value(v, &x.vars).ok_or(Bad)
}

/// The name of a value: of a control (which at least one formula must use), or of a figure other formulas name.
pub fn name(o: &Obj, req: bool, x: &Ctx) -> Rule<()> {
    let Some(n) = words_at(o, "name", 1, 32, req)? else { return Ok(()) };
    // A control that moves nothing is not drawn.
    if !var_name(&n) || n == "pi" || n == "e" || (req && !x.used.contains(&n)) {
        return Err(Bad);
    }
    Ok(())
}

/// The mark beside the words of a list item, a pair or a table cell.
pub fn mark(m: &Obj, x: &Ctx) -> Rule<()> {
    for k in ["bar", "ring"] {
        if m.contains_key(k) && !(0.0..=100.0).contains(&live(at(m, k), x)?) {
            return Err(Bad);
        }
    }
    if m.contains_key("dots") {
        let of = number_at(m, "of")?.unwrap_or(5.0);
        let d = number_at(m, "dots")?.ok_or(Bad)?;
        if of.fract() != 0.0 || !(1.0..=10.0).contains(&of) || d < 0.0 || d > of {
            return Err(Bad);
        }
    }
    let icons: Vec<&str> = ICON_PATHS.iter().map(|(k, _)| *k).collect();
    one_of(m, "icon", &icons)?;
    one_of(m, "tone", TONES)?;
    Ok(())
}

fn shape(sh: &Value, x: &Ctx) -> Rule<()> {
    let sh = sh.as_object().ok_or(Bad)?;
    let k = one_of(sh, "shape", SHAPES)?.ok_or(Bad)?;
    one_of(sh, "tone", TONES)?;
    flag(sh, "fill")?;
    let need = |keys: &[&str]| keys.iter().try_for_each(|key| live(at(sh, key), x).map(drop));
    if k == "rect" || k == "circle" {
        if let Some(v) = at(sh, "share") {
            match v {
                Value::Number(_) => {
                    if !(0.0..=1.0).contains(&num(Some(v)).ok_or(Bad)?) {
                        return Err(Bad);
                    }
                }
                other => drop(live(Some(other), x)?),
            }
            if sh.contains_key("side") && !text_of(at(sh, "side")).is_some_and(|s| ["left", "right", "top", "bottom"].contains(&s)) {
                return Err(Bad);
            }
        }
    } else if sh.contains_key("share") || sh.contains_key("side") {
        return Err(Bad);
    }
    match k.as_str() {
        "rect" => need(&["x", "y", "w", "h"])?,
        "circle" => {
            need(&["x", "y", "r"])?;
            if sh.contains_key("from") || sh.contains_key("to") {
                need(&["from", "to"])?;
            }
        }
        "line" => {
            need(&["x1", "y1", "x2", "y2"])?;
            flag(sh, "arrow")?;
        }
        "path" => {
            for pt in list(sh, "points", 2, 40)? {
                let pt = pt.as_array().filter(|p| p.len() == 2).ok_or(Bad)?;
                live(pt.first(), x)?;
                live(pt.get(1), x)?;
            }
            flag(sh, "closed")?;
            flag(sh, "smooth")?;
        }
        _ => {}
    }
    if k == "label" {
        need(&["x", "y"])?;
        words_at(sh, "text", 1, 60, true)?;
        formulas(at(sh, "text"), x)
    } else {
        words_at(sh, "label", 1, 60, false)?;
        formulas(at(sh, "label"), x)
    }
}

/// One of the new parts, checked: its props as they are drawn (a drawing without the shapes that
/// could not be read, each counted in `broken`). `Err` when the part breaks a rule. `Ok(None)`:
/// not one of the new parts.
pub fn check(t: &str, o: &Obj, x: &Ctx, broken: &mut Vec<String>) -> Rule<Option<Obj>> {
    let word = |v: &Value, most: usize| num(Some(v)).is_some() || v.as_str().is_some_and(|s| !s.trim().is_empty() && units(s) <= most);
    match t {
        "slider" => {
            name(o, true, x)?;
            words_at(o, "label", 1, 60, false)?;
            words_at(o, "unit", 0, 40, false)?;
            let (min, max, step) = (number_at(o, "min")?.ok_or(Bad)?, number_at(o, "max")?.ok_or(Bad)?, number_at(o, "step")?);
            let v = number_at(o, "value")?.unwrap_or(min);
            if min >= max || v < min || v > max || step.is_some_and(|s| s.is_nan() || s <= 0.0) {
                return Err(Bad);
            }
        }
        "pick" => {
            name(o, true, x)?;
            words_at(o, "label", 1, 60, false)?;
            words_at(o, "unit", 0, 40, false)?;
            let opts = list(o, "options", 2, 8)?;
            if !opts.iter().all(|e| word(e, 30)) || (o.contains_key("value") && !opts.iter().any(|e| same(Some(e), at(o, "value")))) {
                return Err(Bad);
            }
        }
        "toggle" => {
            name(o, true, x)?;
            words_at(o, "label", 1, 60, true)?;
            flag(o, "value")?;
        }
        "timer" => {
            let sec = number_at(o, "seconds")?.ok_or(Bad)?;
            if sec.fract() != 0.0 || !(1.0..=86400.0).contains(&sec) {
                return Err(Bad);
            }
            words_at(o, "label", 1, 60, false)?;
        }
        "draw" => {
            let (w, h) = (number_at(o, "width")?.unwrap_or(100.0), number_at(o, "height")?.unwrap_or(60.0));
            if !(1.0..=1000.0).contains(&w) || !(1.0..=1000.0).contains(&h) {
                return Err(Bad);
            }
            words_at(o, "caption", 1, 120, false)?;
            words_at(o, "alt", 1, 200, false)?;
            // A shape that cannot be read is left out and the rest of the drawing stays; a drawing with nothing left is its words.
            let mut kept = Vec::new();
            for sh in list(o, "shapes", 1, 60)? {
                match shape(sh, x) {
                    Ok(()) => kept.push(sh.clone()),
                    Err(Bad) => broken.push("shape:broken".to_owned()),
                }
            }
            if kept.is_empty() {
                return Err(Bad);
            }
            let mut out = o.clone();
            out.insert("shapes".to_owned(), kept.into());
            return Ok(Some(out));
        }
        "lanes" => {
            words_at(o, "title", 1, 80, false)?;
            let labels = list(o, "labels", 2, 31)?;
            if !labels.iter().all(|l| word(l, 20)) {
                return Err(Bad);
            }
            for r in list(o, "rows", 1, 12)? {
                let r = r.as_object().ok_or(Bad)?;
                words_at(r, "label", 1, 30, false)?;
                for it in list(r, "items", 0, 12)? {
                    let it = it.as_object().ok_or(Bad)?;
                    let from = number_at(it, "from")?.ok_or(Bad)?;
                    let to = number_at(it, "to")?.unwrap_or(from + 1.0);
                    if from < 0.0 || to > labels.len() as f64 || to <= from {
                        return Err(Bad);
                    }
                    words_at(it, "label", 1, 40, false)?;
                    one_of(it, "tone", TONES)?;
                }
            }
        }
        _ => return Ok(None),
    }
    Ok(Some(o.clone()))
}

// ---- how a figure is written (the same in every app)

/// A unit that is really a note ("18% of income", "per person") is written under its figure; a short one ("kg", "%") stays beside it.
pub fn unit_under(unit: &str) -> bool {
    let u = unit.trim();
    u.chars().count() > 6 || u.contains(' ')
}

/// Whether any row has an icon in front of its words: then every row keeps that place, with a dot where it has none.
pub fn list_icons(items: &[Value]) -> bool {
    items.iter().filter_map(Value::as_object).any(|o| o.get("icon").is_some_and(|i| !i.is_null()) && !["bar", "ring", "dots", "spark"].iter().any(|k| o.contains_key(*k)))
}

/// A list whose rows carry a mark or a second line has no bullets: the words start at the left edge. A numbered list keeps its numbers.
pub fn list_bare(ordered: bool, items: &[Value]) -> bool {
    !ordered && items.iter().filter_map(Value::as_object).any(|o| ["bar", "ring", "dots", "spark", "detail"].iter().any(|k| o.get(*k).is_some_and(|v| !v.is_null())))
}

pub fn money(unit: &str) -> bool {
    ["$", "€", "£", "¥", "US$", "CA$", "A$"].contains(&unit.trim())
}

/// A stat's figure and the unit written quieter beside or under it. A money sign goes in front of the figure, also
/// when words follow it in the unit ("$/mo": "$180" and "/mo"); a unit the value already carries is not said twice.
pub fn stat_parts(value: &str, unit: &str) -> (String, Option<String>) {
    if money(unit) {
        return (with_unit(value, unit), None);
    }
    if let Some((sign, rest)) = money_parts(unit) {
        return (with_unit(value, sign), Some(rest.to_owned()));
    }
    (value.to_owned(), Some(unit.to_owned()).filter(|u| !u.trim().is_empty() && !value.contains(u.trim())))
}

/// A unit that is a money sign with words behind it ("$ per month", "$/h"): the sign and the words.
/// `None` for any other unit, a bare sign included.
pub fn money_parts(unit: &str) -> Option<(&str, &str)> {
    let u = unit.trim();
    let sign = ["US$", "CA$", "A$", "$", "€", "£", "¥"].into_iter().filter(|m| u.starts_with(*m)).max_by_key(|m| m.len())?;
    let rest = &u[sign.len()..];
    rest.starts_with([' ', '/']).then(|| (sign, rest.trim()))
}

/// The unit of a chart's scale: what stands at every tick, and what is said once above the plot. A
/// money sign and a short unit stand at the tick; words (see [`unit_under`]) are said once, so that
/// they do not take the plot's room.
pub fn axis_unit(unit: &str) -> (&str, &str) {
    let u = unit.trim();
    match money_parts(u) {
        Some(parts) => parts,
        None if unit_under(u) => ("", u),
        None => (u, ""),
    }
}

/// The values of one label of a chart with several series, with a money unit: "$650 · $487 per month".
pub fn money_values(values: &[String], unit: &str) -> Option<String> {
    let (sign, rest) = money_parts(unit).or_else(|| money(unit).then(|| (unit.trim(), "")))?;
    let all = values.iter().map(|v| with_unit(v, sign)).collect::<Vec<_>>().join(" \u{b7} ");
    Some(if rest.is_empty() || rest.starts_with('/') { format!("{all}{rest}") } else { format!("{all} {rest}") })
}

/// Bars of several series stand upright only when every label fits under its group, uncut; otherwise
/// they lie down, one row a label, and the label is written in full. `labels`: the width of each
/// label, `room`: the plot's width.
pub fn bars_upright(labels: &[f64], room: f64) -> bool {
    !labels.is_empty() && labels.iter().all(|w| w + 6.0 <= room / labels.len() as f64)
}

/// A money sign goes in front of the number ("$33.98"); % and ° follow without a space; any other unit follows after a space. A value that already carries the unit is left alone.
pub fn with_unit(value: &str, unit: &str) -> String {
    let u = unit.trim();
    if u.is_empty() || value.contains(u) {
        return value.to_owned();
    }
    if money(u) {
        // Money has two decimals or none: $74.90.
        let digits = value.trim_start_matches('-');
        let one = digits.rsplit_once('.').is_some_and(|(whole, frac)| frac.len() == 1 && frac.chars().all(|c| c.is_ascii_digit()) && !whole.is_empty() && whole.chars().all(|c| c.is_ascii_digit() || c == ','));
        let value = if one { format!("{value}0") } else { value.to_owned() };
        return match value.strip_prefix('-') {
            Some(rest) => format!("-{u}{rest}"),
            None => format!("{u}{value}"),
        };
    }
    // A money sign with words behind it ("$ per month", "$/month"): the sign in front, the words behind.
    if let Some((sign, rest)) = money_parts(u) {
        return format!("{}{}{rest}", with_unit(value, sign), if rest.starts_with('/') { "" } else { " " });
    }
    if u.starts_with('%') || u.starts_with('°') {
        format!("{value}{u}")
    } else {
        format!("{value} {u}")
    }
}

/// 90 -> "1:30", 3700 -> "1:01:40".
pub fn clock(seconds: i64) -> String {
    let s = seconds.max(0);
    if s >= 3600 {
        format!("{}:{:02}:{:02}", s / 3600, (s / 60) % 60, s % 60)
    } else {
        format!("{}:{:02}", s / 60, s % 60)
    }
}

fn column(lens: &[usize], heads: &[usize], i: usize, one: f64) -> f64 {
    (lens[i].max(heads.get(i).copied().unwrap_or(0)).clamp(4, 28) + 2) as f64 * one
}

/// Whether every column of a table has room for a few words on a line (18 characters and its edges).
pub fn table_roomy(cols: usize, width: f64, one: f64) -> bool {
    cols > 0 && width / cols as f64 >= 20.0 * one
}

/// A table is never cut off and never scrolls sideways. When its columns do not fit `width`, the
/// column with the longest words leaves the grid and is written under each row with its heading
/// in front; then the next, until what is left fits. The first column always stays, and a column
/// of short words (under 12) is never moved. `lens` is the longest cell of each column in
/// characters, `heads` the length of each heading, `one` the width of a character.
pub fn table_under(lens: &[usize], heads: &[usize], width: f64, one: f64) -> Vec<usize> {
    let mut under: Vec<usize> = Vec::new();
    // Several columns of words that all have room to wrap stay side by side: they are there to be compared.
    if lens.iter().skip(1).filter(|l| **l > 18).count() > 1 && table_roomy(lens.len(), width, one) {
        return under;
    }
    loop {
        let need: f64 = (0..lens.len()).filter(|i| !under.contains(i)).map(|i| column(lens, heads, i, one)).sum();
        let rest: Vec<usize> = (1..lens.len()).filter(|i| !under.contains(i)).collect();
        if need <= width || rest.len() < 2 {
            break;
        }
        let mut worst = rest[0];
        for i in rest {
            if lens[i] > lens[worst] {
                worst = i;
            }
        }
        if lens[worst] < 12 {
            break;
        }
        under.push(worst);
    }
    under.sort_unstable();
    under
}

/// Whether the columns left in the grid (all but `under`) fit `width`.
pub fn table_fits(lens: &[usize], heads: &[usize], under: &[usize], width: f64, one: f64) -> bool {
    (0..lens.len()).filter(|i| !under.contains(i)).map(|i| column(lens, heads, i, one)).sum::<f64>() <= width
}

/// After [`table_under`]: the columns beside the first one keep their own width (`wide`), so more
/// of them go under the row until the first column has `least` left of `width`. A column without
/// a mark goes first, the widest of those first.
pub fn table_room(under: &[usize], wide: &[f64], marked: &[bool], width: f64, least: f64) -> Vec<usize> {
    let mut out = under.to_vec();
    loop {
        let rest: Vec<usize> = (1..wide.len()).filter(|i| !out.contains(i)).collect();
        if rest.is_empty() || width - rest.iter().map(|i| wide[*i]).sum::<f64>() >= least {
            break;
        }
        let plain: Vec<usize> = rest.iter().copied().filter(|i| !marked.get(*i).copied().unwrap_or(false)).collect();
        let from = if plain.is_empty() { rest } else { plain };
        let mut worst = from[0];
        for i in from {
            if wide[i] > wide[worst] {
                worst = i;
            }
        }
        out.push(worst);
    }
    out.sort_unstable();
    out
}

/// A heading row needs two names. When columns have left the grid and fewer than two columns with a
/// heading are left in it, the others leave as well: every row is then its first cell with each other
/// cell under it, behind its heading. A column that carries marks stays where it is (a mark needs the
/// grid). `named`: whether a column has a heading.
pub fn table_alone(under: &[usize], named: &[bool], marked: &[bool]) -> Vec<usize> {
    if under.is_empty() {
        return Vec::new();
    }
    let left: Vec<usize> = (0..named.len()).filter(|i| !under.contains(i)).collect();
    if left.iter().filter(|i| named[**i]).count() >= 2 || left.iter().any(|i| *i > 0 && marked.get(*i).copied().unwrap_or(false)) {
        return under.to_vec();
    }
    (1..named.len()).collect()
}

const MONEY_CHARS: [char; 4] = ['$', '€', '£', '¥'];

/// A money sign written behind a number ("2,078 $") is written in front of it ("$2,078"), as a unit of
/// a figure is. Only a sign that stands alone behind a plain number is moved; anything else is left
/// as it was written.
pub fn money_front(text: &str) -> String {
    let mut s: Vec<char> = text.chars().collect();
    let mut from = 0;
    while let Some(k) = (from..s.len()).find(|i| MONEY_CHARS.contains(&s[*i])) {
        from = k + 1;
        if s.get(k + 1).is_some_and(|c| c.is_alphanumeric() || MONEY_CHARS.contains(c)) {
            continue;
        }
        let mut e = k;
        if e > 0 && s[e - 1] == ' ' {
            e -= 1;
        }
        let mut b = e;
        while b > 0 && (s[b - 1].is_ascii_digit() || s[b - 1] == ',' || s[b - 1] == '.') {
            b -= 1;
        }
        if b == e || !s[b].is_ascii_digit() || !s[e - 1].is_ascii_digit() {
            continue;
        }
        if b > 0 && (s[b - 1].is_alphanumeric() || MONEY_CHARS.contains(&s[b - 1]) || s[b - 1] == '_') {
            continue;
        }
        let sign = s[k];
        s.drain(e..=k);
        s.insert(b, sign);
        from = b + 1;
    }
    s.into_iter().collect()
}

/// The room a mark takes beside its words, in pixels.
pub fn mark_room(m: Option<&Obj>) -> f64 {
    match m {
        Some(m) if m.contains_key("bar") => 72.0,
        Some(m) if m.contains_key("dots") => 8.0 + 11.0 * num(at(m, "of")).unwrap_or(5.0).clamp(1.0, 10.0).trunc(),
        Some(m) if m.contains_key("ring") => 28.0,
        Some(m) if m.contains_key("spark") => 72.0,
        Some(m) if m.contains_key("icon") => 28.0,
        _ => 0.0,
    }
}

/// What a mark shows, in words (for a screen reader, and wherever the mark itself cannot be drawn).
pub fn mark_words(m: &Obj, vars: &Vars) -> Option<String> {
    if let Some(k) = ["bar", "ring"].iter().find(|k| m.contains_key(**k)) {
        return value(at(m, k), vars).map(|v| format!("{} of 100", number(v)));
    }
    if m.contains_key("dots") {
        return num(at(m, "dots")).map(|d| format!("{} of {}", number(d), number(num(at(m, "of")).unwrap_or(5.0))));
    }
    if let Some(line) = spark(m) {
        return spark_words(&line);
    }
    text_of(at(m, "icon")).map(str::to_owned)
}

/// The words under a set of lanes for the labels that did not fit their bars: one line a lane. `rows`: a
/// lane's name and, for each such bar, its place on the scale and its label. The same word on every bar
/// of a lane is said once ("Run: jog"); different ones are listed with their place ("Run: warm up (0) · tempo (10)").
pub fn lane_notes(rows: &[(String, Vec<(String, String)>)]) -> Vec<String> {
    rows.iter()
        .filter(|(_, bars)| !bars.is_empty())
        .map(|(lane, bars)| {
            let said = if bars.iter().all(|b| b.1 == bars[0].1) { bars[0].1.clone() } else { bars.iter().map(|(place, label)| if place.is_empty() { label.clone() } else { format!("{label} ({place})") }).collect::<Vec<_>>().join(" · ") };
            if lane.is_empty() {
                said
            } else {
                format!("{lane}: {said}")
            }
        })
        .collect()
}

/// Every how-many-th label of a scale is written, so that labels `widest` wide do not run into each other on a `track` of `count` cells.
pub fn lane_step(count: usize, widest: f64, track: f64) -> usize {
    if count == 0 || track <= 0.0 {
        return 1;
    }
    let mut step = 1;
    while track / count as f64 * (step as f64) < widest && step < count {
        step += 1;
    }
    step
}

/// A part of a whole in percent, to the nearest whole number.
pub fn share(part: f64, sum: f64) -> String {
    if sum > 0.0 {
        format!("{}%", (part / sum * 100.0 + 0.5).floor() as i64)
    } else {
        "0%".to_owned()
    }
}

/// Where a slider stops: on its step, or on whole numbers when it spans 20 or more, else on a hundredth of its span.
pub fn snap(v: f64, min: f64, max: f64, step: Option<f64>) -> f64 {
    let st = step.filter(|s| *s > 0.0).unwrap_or(if max - min >= 20.0 { 1.0 } else { (max - min) / 100.0 });
    let x = min + ((v - min) / st + 0.5).floor() * st;
    ((x * 1e6 + 0.5).floor() / 1e6).clamp(min, max)
}

/// A timer keeps one word of state: nothing (not started), `r:<when it ends, ms>` while it runs,
/// `p:<seconds left>` when paused. The seconds left at `now`.
pub fn timer_left(state: Option<&str>, total: i64, now: i64) -> i64 {
    let Some(state) = state else { return total };
    if let Some(end) = state.strip_prefix("r:").and_then(|t| t.parse::<i64>().ok()) {
        return ((end - now + 999).div_euclid(1000)).clamp(0, total);
    }
    state.strip_prefix("p:").and_then(|t| t.parse::<i64>().ok()).map_or(total, |left| left.clamp(0, total))
}
pub fn timer_runs(state: Option<&str>, total: i64, now: i64) -> bool {
    state.is_some_and(|s| s.starts_with("r:")) && timer_left(state, total, now) > 0
}
/// Start or pause: the next state. A timer that ran out starts again from the top.
pub fn timer_tap(state: Option<&str>, total: i64, now: i64) -> String {
    let left = timer_left(state, total, now);
    if timer_runs(state, total, now) {
        format!("p:{left}")
    } else {
        format!("r:{}", now + (if left == 0 { total } else { left }) * 1000)
    }
}

/// One stroke of an icon: M, L, Q, Z or O (a circle), with its numbers.
#[derive(Clone, Debug, PartialEq)]
pub struct Stroke {
    pub op: char,
    pub n: Vec<f64>,
}

pub fn strokes(icon: &str) -> Vec<Stroke> {
    let parts: Vec<&str> = lookup(ICON_PATHS, icon).unwrap_or_default().split(' ').filter(|p| !p.is_empty()).collect();
    let numbers = |t: &str| t.split(',').filter_map(|n| n.parse::<f64>().ok()).collect::<Vec<_>>();
    let (mut out, mut i) = (Vec::new(), 0);
    while i < parts.len() {
        let op = parts[i].chars().next().unwrap_or('M');
        let mut n = numbers(&parts[i][1..]);
        if op == 'Q' {
            i += 1;
            n.extend(numbers(parts.get(i).copied().unwrap_or_default()));
        }
        out.push(Stroke { op, n });
        i += 1;
    }
    out
}

// ---- the geometry of a drawing and where its labels go
//
// Labels are placed after the shapes, by rule, so that none lies on another and none is ever
// smaller than 11 on the screen:
// 1. A label of a circle or a rect goes inside when it fits at 12, or at 11; otherwise under the shape, at 11.
// 2. A label is pushed sideways to stay inside the drawing.
// 3. A label that would lie on an earlier one moves down a line, up a line, down two, up two; the first free place wins.
// 4. A label with no free place, or wider than the drawing, gets a number at its spot and is
//    listed under the drawing with that number, so its words are never lost.

/// One shape with its numbers worked out (drawing units). `kind`: rect, circle, arc, line, path, label.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Shape {
    pub kind: &'static str,
    pub tone: String,
    pub fill: bool,
    pub x: f64,
    pub y: f64,
    pub w: f64,
    pub h: f64,
    pub r: f64,
    pub from: f64,
    pub to: f64,
    pub x2: f64,
    pub y2: f64,
    pub points: Vec<(f64, f64)>,
    pub arrow: bool,
    pub closed: bool,
    pub smooth: bool,
    /// How much of a rect or circle is filled, counted from `side`; `None`: not a share.
    pub share: Option<f64>,
    pub side: String,
    pub label: Option<String>,
}

/// A label before it is placed, in screen units: where it wants to be, the room it has inside its shape and the line under the shape.
#[derive(Clone, Debug, PartialEq)]
pub struct Want {
    pub x: f64,
    pub y: f64,
    pub text: String,
    pub tone: String,
    pub room: Option<f64>,
    pub under: Option<f64>,
}
#[derive(Clone, Debug, PartialEq)]
pub struct Placed {
    pub x: f64,
    pub y: f64,
    pub text: String,
    pub tone: String,
    pub size: u32,
}
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Labels {
    pub placed: Vec<Placed>,
    pub key: Vec<String>,
}

/// The shapes of a checked `draw` part with the block's values as they are now. A shape whose numbers no longer work out is left out.
pub fn shapes(p: &Obj, vars: &Vars) -> Vec<Shape> {
    let one = |o: &Obj| -> Option<Shape> {
        let n = |k: &str| value(at(o, k), vars);
        let on = |k: &str| boolean(at(o, k)) == Some(true);
        let share = if o.contains_key("share") { Some(n("share")?.clamp(0.0, 1.0)) } else { None };
        let base = Shape {
            tone: text_of(at(o, "tone")).unwrap_or("plain").to_owned(),
            fill: on("fill"),
            side: text_of(at(o, "side")).unwrap_or("bottom").to_owned(),
            label: text_of(at(o, "label")).or_else(|| text_of(at(o, "text"))).map(|t| fill(t, vars)),
            ..Shape::default()
        };
        Some(match text_of(at(o, "shape"))? {
            "rect" => Shape { kind: "rect", x: n("x")?, y: n("y")?, w: n("w")?.max(0.0), h: n("h")?.max(0.0), share, ..base },
            "circle" => {
                let (x, y, r) = (n("x")?, n("y")?, n("r")?.max(0.0));
                if share.is_none() && o.contains_key("from") && o.contains_key("to") {
                    Shape { kind: "arc", x, y, r, from: n("from")?, to: n("to")?, ..base }
                } else {
                    Shape { kind: "circle", x, y, r, share, ..base }
                }
            }
            "line" => Shape { kind: "line", x: n("x1")?, y: n("y1")?, x2: n("x2")?, y2: n("y2")?, arrow: on("arrow"), ..base },
            "path" => {
                let points = at(o, "points")?.as_array()?.iter().map(|pt| Some((value(pt.as_array()?.first(), vars)?, value(pt.as_array()?.get(1), vars)?))).collect::<Option<Vec<_>>>()?;
                if points.len() < 2 {
                    return None;
                }
                Shape { kind: "path", points, closed: on("closed") || base.fill, smooth: on("smooth"), ..base }
            }
            "label" => Shape { kind: "label", x: n("x")?, y: n("y")?, fill: false, label: Some(base.label.clone()?), ..base },
            _ => return None,
        })
    };
    at(p, "shapes").and_then(Value::as_array).into_iter().flatten().filter_map(|e| one(e.as_object()?)).collect()
}

/// The box a share is cut from, and the part of it that is filled: x, y, w, h.
pub fn share_box(s: &Shape) -> ([f64; 4], [f64; 4]) {
    let b = if s.kind == "rect" { [s.x, s.y, s.w, s.h] } else { [s.x - s.r, s.y - s.r, 2.0 * s.r, 2.0 * s.r] };
    let f = s.share.unwrap_or(0.0);
    let cut = match s.side.as_str() {
        "left" => [b[0], b[1], b[2] * f, b[3]],
        "right" => [b[0] + b[2] * (1.0 - f), b[1], b[2] * f, b[3]],
        "top" => [b[0], b[1], b[2], b[3] * f],
        _ => [b[0], b[1] + b[3] * (1.0 - f), b[2], b[3] * f],
    };
    (b, cut)
}

/// The control points of a curve through `pts` (Catmull-Rom, tension 1/6): for each piece c1x, c1y, c2x, c2y, x, y.
pub fn curve(pts: &[(f64, f64)], closed: bool) -> Vec<[f64; 6]> {
    let n = pts.len() as i64;
    if n == 0 {
        return Vec::new();
    }
    let at = |i: i64| if closed { pts[i.rem_euclid(n) as usize] } else { pts[i.clamp(0, n - 1) as usize] };
    (0..if closed { n } else { n - 1 })
        .map(|i| {
            let (p0, p1, p2, p3) = (at(i - 1), at(i), at(i + 1), at(i + 2));
            [p1.0 + (p2.0 - p0.0) / 6.0, p1.1 + (p2.1 - p0.1) / 6.0, p2.0 - (p3.0 - p1.0) / 6.0, p2.1 - (p3.1 - p1.1) / 6.0, p2.0, p2.1]
        })
        .collect()
}

fn shape_box(sh: &Shape) -> [f64; 4] {
    if sh.kind == "rect" {
        [sh.x, sh.y, sh.x + sh.w, sh.y + sh.h]
    } else {
        [sh.x - sh.r, sh.y - sh.r, sh.x + sh.r, sh.y + sh.r]
    }
}

/// A free label that names a small shape near it is that shape's label, so it stays by it: for each
/// label (by index) the index of the shape. Small: too narrow to hold the words. Near: straight under,
/// over or beside it (first), then the nearest, within 0.4 of the drawing's shorter side. Each shape
/// once, and only one without a label of its own. No other outline lies between the two.
pub fn owners(shapes: &[Shape], s: f64, w: f64, h: f64) -> std::collections::HashMap<usize, usize> {
    let mut own = std::collections::HashMap::new();
    let mut taken = std::collections::HashSet::new();
    for (li, l) in shapes.iter().enumerate() {
        let Some(text) = l.label.as_ref().filter(|_| l.kind == "label") else { continue };
        let tw = 0.56 * 11.0 * text.chars().count() as f64;
        let mut best: Option<(f64, f64, usize)> = None;
        for (si, sh) in shapes.iter().enumerate() {
            if !["rect", "circle", "arc"].contains(&sh.kind) || sh.label.is_some() || taken.contains(&si) {
                continue;
            }
            let b = shape_box(sh);
            if (b[2] - b[0]) * s >= tw {
                continue;
            }
            let dx = (b[0] - l.x).max(0.0).max(l.x - b[2]);
            let dy = (b[1] - l.y).max(0.0).max(l.y - b[3]);
            if dx * s > tw / 2.0 && dy * s > 7.0 {
                continue;
            }
            let d = dx.hypot(dy);
            if d > 0.4 * w.min(h) {
                continue;
            }
            // Words outside a shape do not name what lies inside it: no other outline between the two.
            let (cx, cy) = ((b[0] + b[2]) / 2.0, (b[1] + b[3]) / 2.0);
            let holds = |o: &Shape, x: f64, y: f64| if o.kind == "rect" { x >= o.x && x <= o.x + o.w && y >= o.y && y <= o.y + o.h } else { (x - o.x).hypot(y - o.y) <= o.r };
            if shapes.iter().enumerate().any(|(oi, o)| oi != si && ["rect", "circle"].contains(&o.kind) && holds(o, l.x, l.y) != holds(o, cx, cy)) {
                continue;
            }
            let off = dx.min(dy);
            if best.is_none_or(|now| off < now.0 || (off == now.0 && d < now.1)) {
                best = Some((off, d, si));
            }
        }
        if let Some((_, _, si)) = best {
            own.insert(li, si);
            taken.insert(si);
        }
    }
    own
}

/// What each shape's words ask for, in screen units (`s` screen units for one drawing unit).
pub fn wants(shapes: &[Shape], s: f64, w: f64, h: f64) -> Vec<Want> {
    let own = owners(shapes, s, w, h);
    shapes
        .iter()
        .enumerate()
        .filter_map(|(i, sh)| {
            let text = sh.label.clone()?;
            if let Some(owner) = own.get(&i).map(|k| &shapes[*k]) {
                let b = shape_box(owner);
                return Some(Want { x: (b[0] + b[2]) / 2.0 * s, y: (b[1] + b[3]) / 2.0 * s, text, tone: sh.tone.clone(), room: Some((b[2] - b[0]) * s - if owner.kind == "rect" { 4.0 } else { 2.0 }), under: Some(b[3] * s) });
            }
            let inside = if sh.share.is_some() || !sh.fill { "plain".to_owned() } else { sh.tone.clone() };
            let want = |x: f64, y: f64, tone: String, room: Option<f64>, under: Option<f64>| Want { x, y, text: text.clone(), tone, room, under };
            let count = sh.points.len().max(1) as f64;
            Some(match sh.kind {
                "rect" => want((sh.x + sh.w / 2.0) * s, (sh.y + sh.h / 2.0) * s, inside, Some(sh.w * s - 4.0), Some((sh.y + sh.h) * s)),
                "circle" | "arc" => want(sh.x * s, sh.y * s, inside, Some(sh.r * 2.0 * s - if sh.share.is_some() { 4.0 } else { 2.0 }), Some((sh.y + sh.r) * s)),
                "line" => want((sh.x + sh.x2) / 2.0 * s, (sh.y + sh.y2) / 2.0 * s - 8.0, sh.tone.clone(), None, None),
                "path" => want(sh.points.iter().map(|p| p.0).sum::<f64>() / count * s, sh.points.iter().map(|p| p.1).sum::<f64>() / count * s, if sh.fill { sh.tone.clone() } else { "plain".to_owned() }, None, None),
                _ => want(sh.x * s, sh.y * s, sh.tone.clone(), None, None),
            })
        })
        .collect()
}

/// Where every label goes on a drawing `w` by `h` screen units. `scale` is the text scale of the
/// screen (1 = normal), `width` how wide words are at a text size (12 or 11, before `scale`).
pub fn place(wants: &[Want], w: f64, h: f64, scale: f64, width: &dyn Fn(&str, u32) -> f64) -> Labels {
    let mut put: Vec<(f64, f64, f64)> = Vec::new();
    let mut out = Labels::default();
    let line = 14.0 * scale;
    for l in wants {
        let (mut size, mut y) = (12, l.y);
        if let Some(room) = l.room.filter(|room| width(&l.text, 12) > *room) {
            size = 11;
            if let Some(under) = l.under.filter(|_| width(&l.text, 11) > room) {
                y = under + 9.0 * scale;
            }
        }
        // A label that left its shape stays right under it, or one line lower: further away nobody knows whose it is.
        let moved = y != l.y;
        const ALL: &[f64] = &[0.0, 1.0, -1.0, 2.0, -2.0];
        let fit = |text: &str, size: u32, y0: f64, steps: &[f64], put: &[(f64, f64, f64)]| -> Option<(f64, f64, f64)> {
            let tw = width(text, size);
            if tw > w {
                return None;
            }
            let x = l.x.clamp(tw / 2.0, w - tw / 2.0);
            let hit = |yy: f64| yy - line / 2.0 < 0.0 || yy + line / 2.0 > h || put.iter().any(|b| (b.0 - x).abs() < (b.2 + tw) / 2.0 + 2.0 && (b.1 - yy).abs() < line * 0.9);
            steps.iter().map(|k| y0 + k * line).find(|yy| !hit(*yy)).map(|yy| (x, yy, tw))
        };
        let mut text = l.text.clone();
        let at = match fit(&text, size, y, if moved { &ALL[..2] } else { ALL }, &put) {
            Some(at) => at,
            None => {
                out.key.push(format!("{} {}", out.key.len() + 1, l.text));
                text = out.key.len().to_string();
                size = 11;
                // Its number goes right over the shape, so a small shape stays to be seen.
                let over = l.under.filter(|_| moved).and_then(|under| fit(&text, size, 2.0 * l.y - under - 9.0 * scale, &ALL[..1], &put));
                over.or_else(|| fit(&text, size, l.y, ALL, &put)).unwrap_or_else(|| (l.x.clamp(4f64.min(w / 2.0), (w - 4.0).max(w / 2.0)), l.y.clamp((line / 2.0).min(h / 2.0), (h - line / 2.0).max(h / 2.0)), width(&text, size)))
            }
        };
        put.push(at);
        let tone = if text == l.text { l.tone.clone() } else { "plain".to_owned() };
        out.placed.push(Placed { x: at.0, y: at.1, text, tone, size });
    }
    out
}

/// Empty bands above and below what is drawn are cut away when they are a tenth of the height or more, down to a margin of 8% of the width: the shapes moved up, and the height left.
pub fn crop(shapes: Vec<Shape>, w: f64, h: f64, avail: f64) -> (Vec<Shape>, f64) {
    let m = 0.08 * w;
    let own = owners(&shapes, fit(w, h, avail)[0], w, h);
    let ys: Vec<f64> = shapes
        .iter()
        .enumerate()
        .flat_map(|(i, s)| match s.kind {
            // It is written at its shape.
            _ if own.contains_key(&i) => vec![],
            "rect" => vec![s.y, s.y + s.h],
            "circle" | "arc" => vec![s.y - s.r, s.y + s.r],
            "line" => vec![s.y, s.y2],
            "path" => s.points.iter().map(|p| p.1).collect(),
            _ => vec![s.y - m / 2.0, s.y + m / 2.0],
        })
        .collect();
    if ys.is_empty() {
        return (shapes, h);
    }
    let (top, bottom) = (ys.iter().copied().fold(f64::INFINITY, f64::min), ys.iter().copied().fold(f64::NEG_INFINITY, f64::max));
    let up = (top - m).max(0.0);
    let left = (h - up).min(bottom - up + m).max(1.0);
    // A sliver is not worth moving anything.
    if h - left < 0.1 * h {
        return (shapes, h);
    }
    // A label that belongs to a shape stays with it, whatever is cut away.
    let at: Vec<(f64, f64)> =
        shapes.iter().enumerate().map(|(i, s)| own.get(&i).map_or((s.x, s.y), |o| if shapes[*o].kind == "rect" { (shapes[*o].x + shapes[*o].w / 2.0, shapes[*o].y + shapes[*o].h / 2.0) } else { (shapes[*o].x, shapes[*o].y) })).collect();
    let moved = shapes.into_iter().zip(at).map(|(s, (x, y))| Shape { x, y: y - up, y2: s.y2 - up, points: s.points.iter().map(|p| (p.0, p.1 - up)).collect(), ..s }).collect();
    (moved, left)
}

/// How large a drawing `w` by `h` is drawn in `avail` screen units of width: never taller than 1.25 times the width it has, so it leaves room on a phone. Scale, then width and height on the screen.
pub fn fit(w: f64, h: f64, avail: f64) -> [f64; 3] {
    let s = (avail / w).min(avail * 1.25 / h);
    [s, w * s, h * s]
}
