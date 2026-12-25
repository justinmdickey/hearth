//! The fenced blocks of a reply: what each one holds and how it is read. The same rules, limits
//! and defaults as the phone's `Blocks18.kt` and `Markdown.kt`. A block that breaks a rule reads
//! as `None` and is shown as code, so nothing a model writes is ever hidden.

use serde_json::Value;

use crate::json::JsonExt;
use crate::rich_calc::{self, Expr};

#[derive(Clone, Debug, PartialEq)]
pub struct Choices {
    pub question: Option<String>,
    pub options: Vec<String>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FieldKind {
    Text,
    Number,
    Date,
    Time,
    Choice,
    Multi,
    Toggle,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Field {
    pub name: String,
    pub kind: FieldKind,
    pub label: String,
    pub required: bool,
    pub default: Option<String>,
    pub placeholder: Option<String>,
    pub min: Option<f64>,
    pub max: Option<f64>,
    pub step: Option<f64>,
    pub options: Vec<String>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Form {
    pub title: String,
    pub fields: Vec<Field>,
    pub submit: String,
}

pub type Coords = Option<(f64, f64)>;

#[derive(Clone, Debug, PartialEq)]
pub enum MapCard {
    Place { place: String, address: Option<String>, at: Coords, note: Option<String> },
    Route { from: String, to: String, from_at: Coords, to_at: Coords, distance: Option<String>, duration: Option<String>, mode: String, note: Option<String> },
}

#[derive(Clone, Debug, PartialEq)]
pub struct WeatherNow {
    pub temp: f64,
    pub cond: String,
    pub feels: Option<f64>,
    pub wind: Option<f64>,
    pub humidity: Option<f64>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct WeatherHour {
    pub time: String,
    pub temp: f64,
    pub cond: String,
    pub rain: Option<f64>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct WeatherDay {
    pub date: String,
    pub min: f64,
    pub max: f64,
    pub cond: String,
    pub amount: Option<f64>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Weather {
    pub place: String,
    pub metric: bool,
    pub updated: Option<String>,
    pub now: Option<WeatherNow>,
    pub hours: Vec<WeatherHour>,
    pub days: Vec<WeatherDay>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Audio {
    pub title: String,
    /// Under the server's files folder, without the `files/`.
    pub path: String,
    pub duration: Option<String>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Device {
    pub entity: String,
    pub name: Option<String>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum DiffKind {
    Add,
    Del,
    Hunk,
    Header,
    Context,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Diff {
    pub title: Option<String>,
    pub lines: Vec<(DiffKind, String)>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Event {
    pub when: String,
    pub title: String,
    pub detail: Option<String>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Timeline {
    pub title: Option<String>,
    pub events: Vec<Event>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Compare {
    pub title: Option<String>,
    pub sides: [String; 2],
    pub rows: Vec<[String; 3]>,
    pub pick: Option<usize>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Source {
    pub title: String,
    /// An `https://` address or a `files/` path.
    pub target: String,
    pub note: Option<String>,
}

impl Source {
    pub fn is_file(&self) -> bool {
        !self.target.starts_with("http")
    }
}

#[derive(Clone, Debug, PartialEq)]
pub struct Steps {
    pub title: Option<String>,
    pub steps: Vec<(String, Option<String>)>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum BoardStatus {
    Deployed,
    Ready,
    Next,
}

#[derive(Clone, Debug, PartialEq)]
pub struct BoardRow {
    pub title: String,
    pub detail: Option<String>,
    pub status: BoardStatus,
    pub version: Option<String>,
    /// What "Ship it" says.
    pub send: Option<String>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Board {
    pub title: Option<String>,
    pub rows: Vec<BoardRow>,
    pub footer: Option<String>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Gauge {
    pub title: Option<String>,
    pub label: String,
    pub value: f64,
    pub unit: String,
    pub min: f64,
    pub max: f64,
    pub threshold: Option<f64>,
    pub note: Option<String>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ChartKind {
    Bar,
    Line,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Series {
    pub name: String,
    /// `None` is a gap: a line breaks there, a bar is missing.
    pub values: Vec<Option<f64>>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Chart {
    pub kind: ChartKind,
    pub labels: Vec<String>,
    pub series: Vec<Series>,
    pub unit: String,
    pub stacked: bool,
    /// A value the chart is measured against, and its words.
    pub reference: Option<(f64, String)>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct CalcInput {
    pub name: String,
    pub stepper: bool,
    pub min: f64,
    pub max: f64,
    pub start: f64,
    pub step: f64,
}

#[derive(Clone, Debug, PartialEq)]
pub enum CalcPart {
    Text(String),
    Value(Expr),
}

#[derive(Clone, Debug, PartialEq)]
pub struct Calc {
    pub inputs: Vec<CalcInput>,
    /// Each line: text and values in turn.
    pub lines: Vec<Vec<CalcPart>>,
}

impl Calc {
    /// The lines as text for these input values: a dash where there is no number.
    pub fn results(&self, values: &[f64]) -> Vec<String> {
        let part = |p: &CalcPart| match p {
            CalcPart::Text(t) => t.clone(),
            CalcPart::Value(e) => rich_calc::eval(e, values).map(rich_calc::format).unwrap_or_else(|| "—".to_owned()),
        };
        self.lines.iter().map(|l| l.iter().map(part).collect()).collect()
    }
}

// ---- small readers ----

/// Length the way the phone counts it.
pub(crate) fn len(s: &str) -> usize {
    s.encode_utf16().count()
}

pub(crate) fn take(s: &str, n: usize) -> String {
    s.chars().take(n).collect()
}

fn body(s: &str) -> impl Iterator<Item = &str> {
    s.lines().map(str::trim).filter(|l| !l.is_empty())
}

fn cells(l: &str) -> Vec<&str> {
    l.split('|').map(str::trim).collect()
}

fn some(s: &str) -> Option<String> {
    (!s.is_empty()).then(|| s.to_owned())
}

fn within(s: &str, least: usize, most: usize) -> Option<&str> {
    (least..=most).contains(&len(s)).then_some(s)
}

/// An optional title of at most 80 characters. The outer `None` is one that is too long.
fn title(info: &str) -> Option<Option<String>> {
    within(info.trim(), 0, 80).map(some)
}

/// `-12` or `3.5`, nothing else.
pub(crate) fn num(s: &str) -> Option<f64> {
    let s = s.trim();
    let digits = s.strip_prefix('-').unwrap_or(s);
    let (whole, frac) = digits.split_once('.').map_or((digits, None), |(w, f)| (w, Some(f)));
    let ok = |t: &str| !t.is_empty() && t.bytes().all(|b| b.is_ascii_digit());
    (ok(whole) && frac.is_none_or(ok)).then(|| s.parse().ok()).flatten()
}

/// "1,145", "$12.50", "34%" as a number. Anything else is not plain.
pub fn number(s: &str) -> Option<f64> {
    let mut t = s.trim();
    for sign in ["$", "€", "£"] {
        t = t.strip_prefix(sign).unwrap_or(t);
    }
    let t = t.strip_suffix('%').unwrap_or(t).replace(',', "");
    let t = t.trim();
    let point = t.strip_prefix('-').unwrap_or(t);
    match point.strip_prefix('.') {
        Some(d) if !d.is_empty() && d.bytes().all(|b| b.is_ascii_digit()) => t.parse().ok(),
        _ => num(t),
    }
}

/// A chart value with its unit: "16 GB", "34%", and a money sign in front: "$1,450".
pub fn with_unit(v: f64, unit: &str) -> String {
    text_with_unit(&rich_calc::format(v), unit)
}

/// The same for a number that is written already.
pub fn text_with_unit(v: &str, unit: &str) -> String {
    if crate::rich_pieces::money(unit) || crate::rich_pieces::money_parts(unit).is_some() {
        return crate::rich_pieces::with_unit(v, unit);
    }
    let close = unit.is_empty() || (unit.chars().count() == 1 && !unit.starts_with(char::is_alphabetic));
    format!("{v}{}{unit}", if close { "" } else { " " })
}

/// A number without needless zeros.
pub fn plain(d: f64) -> String {
    if d == 0.0 {
        return "0".to_owned();
    }
    format!("{d}")
}

/// `key: value` lines, keys in lower case. `None` on a line without a key, a key that is not in
/// `known`, or one written twice.
fn keyed(src: &str, known: &[&str]) -> Option<Vec<(String, String)>> {
    let mut out: Vec<(String, String)> = Vec::new();
    for l in body(src) {
        let (k, v) = l.split_once(':')?;
        let k = k.trim().to_lowercase();
        if !known.contains(&k.as_str()) || out.iter().any(|(o, _)| *o == k) {
            return None;
        }
        out.push((k, v.trim().to_owned()));
    }
    Some(out)
}

fn at<'a>(kv: &'a [(String, String)], k: &str) -> Option<&'a str> {
    kv.iter().find(|(o, _)| o == k).map(|(_, v)| v.as_str())
}

/// Reads an optional value: `Some(None)` when it is not there, `None` when it is wrong.
fn maybe<T>(v: Option<&str>, read: impl Fn(&str) -> Option<T>) -> Option<Option<T>> {
    match v {
        None => Some(None),
        Some(v) => read(v).map(Some),
    }
}

fn digits(s: &str, n: usize) -> Option<u32> {
    (s.len() == n && s.bytes().all(|b| b.is_ascii_digit())).then(|| s.parse().ok()).flatten()
}

/// Year, month, day.
pub type Day = (i32, u32, u32);

/// Year, month and day of a real date written `2026-08-14`.
pub fn date(s: &str) -> Option<Day> {
    let mut p = s.split('-');
    let (y, m, d) = (digits(p.next()?, 4)?, digits(p.next()?, 2)?, digits(p.next()?, 2)?);
    let leap = (y % 4 == 0 && y % 100 != 0) || y % 400 == 0;
    let days = match m {
        1 | 3 | 5 | 7 | 8 | 10 | 12 => 31,
        4 | 6 | 9 | 11 => 30,
        2 if leap => 29,
        2 => 28,
        _ => return None,
    };
    (p.next().is_none() && (1..=days).contains(&d)).then_some((y as i32, m, d))
}

/// Hour and minute of a time written `09:30`.
pub fn time(s: &str) -> Option<(u32, u32)> {
    let (h, m) = s.split_once(':')?;
    let (h, m) = (digits(h, 2)?, digits(m, 2)?);
    (h < 24 && m < 60).then_some((h, m))
}

/// The parts of `2026-08-14T09:00`, with or without seconds.
pub fn date_time(s: &str) -> Option<(Day, (u32, u32))> {
    let (d, t) = s.split_once('T')?;
    let (hm, sec) = (t.get(..5)?, t.get(5..)?);
    if let Some(sec) = sec.strip_prefix(':') {
        let (whole, frac) = sec.split_once('.').map_or((sec, None), |(w, f)| (w, Some(f)));
        if digits(whole, 2)? > 59 || frac.is_some_and(|f| f.is_empty() || f.len() > 9 || !f.bytes().all(|b| b.is_ascii_digit())) {
            return None;
        }
    } else if !sec.is_empty() {
        return None;
    }
    Some((date(d)?, time(hm)?))
}

/// The path under `files/`, if it stays inside that folder.
pub fn safe_path(p: &str) -> Option<&str> {
    let r = p.strip_prefix("files/").unwrap_or(p);
    let bad = r.is_empty() || r.split('/').any(|s| s == ".." || s.is_empty()) || r.contains(['\\', ':']);
    (!bad).then_some(r)
}

fn ending(p: &str) -> String {
    p.rsplit_once('.').map(|(_, e)| e.to_lowercase()).unwrap_or_default()
}

pub fn is_picture(p: &str) -> bool {
    ["png", "jpg", "jpeg", "gif", "webp"].contains(&ending(p).as_str())
}

fn same(a: &str, b: &str) -> bool {
    a.to_lowercase() == b.to_lowercase()
}

pub(crate) fn unique<S: AsRef<str>>(l: &[S]) -> bool {
    l.iter().enumerate().all(|(i, a)| !l[..i].iter().any(|b| same(a.as_ref(), b.as_ref())))
}

// ---- choices ----

pub fn choices(src: &str) -> Option<Choices> {
    let (mut question, mut options) = (None, Vec::<String>::new());
    for l in body(src) {
        if l == "-" || l.starts_with("- ") {
            options.push(within(l[1..].trim(), 1, 60)?.to_owned());
        } else {
            if question.is_some() || !options.is_empty() {
                return None;
            }
            question = Some(within(l, 1, 200)?.to_owned());
        }
    }
    ((2..=4).contains(&options.len()) && unique(&options)).then_some(Choices { question, options })
}

/// Where a question stands: the first message the person wrote after it decides.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ChoiceState {
    Live,
    Picked(usize),
    Locked,
}

pub fn choice_state(options: &[String], next_user: Option<&str>) -> ChoiceState {
    let Some(next) = next_user else { return ChoiceState::Live };
    options.iter().position(|o| same(o, next.trim())).map_or(ChoiceState::Locked, ChoiceState::Picked)
}

// ---- form ----

fn truthy(s: &str) -> Option<bool> {
    match s.trim().to_lowercase().as_str() {
        "on" | "yes" | "true" => Some(true),
        "off" | "no" | "false" => Some(false),
        _ => None,
    }
}

/// What follows `word:` at the start of a line, whatever its case.
fn after<'a>(l: &'a str, word: &str) -> Option<&'a str> {
    let head = l.get(..word.len())?;
    (head.eq_ignore_ascii_case(word)).then(|| l[word.len()..].strip_prefix(':')).flatten().map(str::trim)
}

pub fn form(info: &str, src: &str) -> Option<Form> {
    let title = title(info)?.unwrap_or_else(|| "Form".to_owned());
    let (mut fields, mut submit) = (Vec::<Field>::new(), None);
    for l in body(src) {
        if submit.is_some() {
            return None; // it comes last
        }
        match after(l, "submit") {
            Some(s) => submit = Some(within(s, 1, 30)?.to_owned()),
            None => fields.push(field(l)?),
        }
    }
    let names: Vec<&str> = fields.iter().map(|f| f.name.as_str()).collect();
    if !(1..=12).contains(&fields.len()) || !unique(&names) {
        return None;
    }
    Some(Form { title, fields, submit: submit.unwrap_or_else(|| "Submit".to_owned()) })
}

fn field(line: &str) -> Option<Field> {
    let c = cells(line);
    if c.len() < 3 {
        return None;
    }
    let name = within(c[0], 1, 32)?;
    if !name.starts_with(|c: char| c.is_ascii_lowercase()) || !name.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_') {
        return None;
    }
    let (kind, allowed): (FieldKind, &[&str]) = match c[1].to_lowercase().as_str() {
        "text" => (FieldKind::Text, &["default", "placeholder"]),
        "number" => (FieldKind::Number, &["default", "min", "max", "step"]),
        "date" => (FieldKind::Date, &["default"]),
        "time" => (FieldKind::Time, &["default"]),
        "choice" => (FieldKind::Choice, &["default", "options"]),
        "multi" => (FieldKind::Multi, &["default", "options"]),
        "toggle" => (FieldKind::Toggle, &["default"]),
        _ => return None,
    };
    let label = within(c[2], 1, 60)?.to_owned();
    let mut required = false;
    let mut kv: Vec<(String, String)> = Vec::new();
    for s in &c[3..] {
        if s.eq_ignore_ascii_case("required") {
            if required || kind == FieldKind::Toggle {
                return None;
            }
            required = true;
            continue;
        }
        let (k, v) = s.split_once('=')?;
        let k = k.trim().to_lowercase();
        if !allowed.contains(&k.as_str()) || at(&kv, &k).is_some() {
            return None;
        }
        kv.push((k, v.trim().to_owned()));
    }
    let options: Vec<String> = at(&kv, "options").map(|o| o.split(',').map(|o| o.trim().to_owned()).collect()).unwrap_or_default();
    if matches!(kind, FieldKind::Choice | FieldKind::Multi) && (!(2..=12).contains(&options.len()) || options.iter().any(|o| within(o, 1, 40).is_none()) || !unique(&options)) {
        return None;
    }
    let min = maybe(at(&kv, "min"), num)?;
    let max = maybe(at(&kv, "max"), num)?;
    let step = maybe(at(&kv, "step"), |s| num(s).filter(|s| *s > 0.0))?;
    if matches!((min, max), (Some(a), Some(b)) if a > b) {
        return None;
    }
    let placeholder = maybe(at(&kv, "placeholder"), |p| within(p, 0, 60).map(str::to_owned))?;
    let option = |d: &str| options.iter().find(|o| same(o, d)).cloned();
    let default = maybe(at(&kv, "default"), |d| match kind {
        FieldKind::Text => within(d, 0, 200).map(str::to_owned),
        FieldKind::Number => num(d).filter(|n| min.is_none_or(|m| *n >= m) && max.is_none_or(|m| *n <= m)).map(|_| d.to_owned()),
        FieldKind::Date => date(d).map(|_| d.to_owned()),
        FieldKind::Time => time(d).map(|_| d.to_owned()),
        FieldKind::Choice => option(d),
        FieldKind::Multi => d.split(',').map(str::trim).filter(|d| !d.is_empty()).map(option).collect::<Option<Vec<_>>>().map(|l| l.join(",")),
        FieldKind::Toggle => truthy(d).map(|t| t.to_string()),
    })?;
    Some(Field { name: name.to_owned(), kind, label, required, default, placeholder, min, max, step, options })
}

/// What the fields hold, in their order: text and numbers as typed, a date, time or choice as its
/// text, several choices joined with commas, a switch as "true" or "false".
pub type Values = Vec<String>;

pub fn initial_values(f: &Form) -> Values {
    f.fields.iter().map(|f| f.default.clone().unwrap_or_else(|| if f.kind == FieldKind::Toggle { "false".to_owned() } else { String::new() })).collect()
}

/// The chosen options of a field that takes several, in the order they are listed.
pub fn multi_of<'a>(f: &'a Field, v: &str) -> Vec<&'a str> {
    let set: Vec<&str> = v.split(',').map(str::trim).collect();
    f.options.iter().map(String::as_str).filter(|o| set.contains(o)).collect()
}

/// A number as typed, if it is one and inside the limits.
pub fn number_value(f: &Field, s: &str) -> Option<f64> {
    num(&s.trim().replace(',', ".")).filter(|n| f.min.is_none_or(|m| *n >= m) && f.max.is_none_or(|m| *n <= m))
}

/// Whether everything that must be filled in is.
pub fn can_submit(b: &Form, v: &[String]) -> bool {
    b.fields.iter().zip(v).all(|(f, v)| {
        !f.required
            || match f.kind {
                FieldKind::Multi => !multi_of(f, v).is_empty(),
                FieldKind::Number => number_value(f, v).is_some(),
                _ => !v.trim().is_empty(),
            }
    })
}

pub(crate) fn quoted(s: &str) -> String {
    let mut out = String::from("\"");
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            '\u{8}' => out.push_str("\\b"),
            '\u{c}' => out.push_str("\\f"),
            c if c < ' ' => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out.push('"');
    out
}

/// Several lines typed into a field, as one line.
fn one_line(t: &str) -> String {
    t.split(['\r', '\n']).map(str::trim).filter(|l| !l.is_empty()).collect::<Vec<_>>().join(" ")
}

/// The exact message a filled-in form sends: readable lines, then one line of JSON in a fence.
pub fn form_answer(b: &Form, id: &str, v: &[String]) -> String {
    let mut text = format!("{} submitted:\n", b.title);
    let mut json = format!("{{\"hearth\":\"form\",\"id\":{},\"title\":{},\"values\":{{", quoted(id), quoted(&b.title));
    let blank = || "(blank)".to_owned();
    for (i, f) in b.fields.iter().enumerate() {
        let raw = v.get(i).map(String::as_str).unwrap_or("");
        let or_null = |t: &str| if t.is_empty() { (blank(), "null".to_owned()) } else { (t.to_owned(), quoted(t)) };
        let (shown, j) = match f.kind {
            FieldKind::Text => {
                let t = raw.trim();
                (some(&one_line(t)).unwrap_or_else(blank), quoted(t))
            }
            FieldKind::Number => match number_value(f, raw) {
                Some(n) => (plain(n), plain(n)),
                None => or_null(""),
            },
            FieldKind::Date | FieldKind::Time => or_null(raw.trim()),
            FieldKind::Choice => or_null(f.options.iter().find(|o| *o == raw).map(String::as_str).unwrap_or("")),
            FieldKind::Multi => {
                let l = multi_of(f, raw);
                (if l.is_empty() { "none".to_owned() } else { l.join(", ") }, format!("[{}]", l.iter().map(|o| quoted(o)).collect::<Vec<_>>().join(",")))
            }
            FieldKind::Toggle => (if raw == "true" { "yes" } else { "no" }.to_owned(), (raw == "true").to_string()),
        };
        text.push_str(&format!("- {}: {shown}\n", f.label));
        json.push_str(&format!("{}{}:{j}", if i > 0 { "," } else { "" }, quoted(&f.name)));
    }
    format!("{text}\n```json\n{json}}}}}\n```")
}

/// A message of the person's that ends in an answer of this kind: its readable part and the JSON.
fn split_answer(text: &str, kind: &str) -> Option<(String, Value)> {
    let rest = text.trim_end().strip_suffix("\n```")?;
    let at = rest.find(&format!("```json\n{{\"hearth\":\"{kind}\""))?;
    let json = rest[at..].strip_prefix("```json\n")?;
    let v: Value = serde_json::from_str(json).ok()?;
    Some((rest[..at].trim_end().to_owned(), v))
}

/// The readable part of a message that carries a form's answer, and the id of that form.
pub fn split_form_answer(text: &str) -> Option<(String, String)> {
    let (shown, v) = split_answer(text, "form")?;
    let id = v.str_at("id")?.to_owned();
    Some((shown, id))
}

/// The values of a message that carries an answer, as they were sent.
pub(crate) fn form_values(text: &str) -> Option<serde_json::Map<String, Value>> {
    split_answer(text, "form")?.1.obj_at("values").cloned()
}

/// The values such a message carried, in the form's own way of writing them.
pub fn answer_values(b: &Form, text: &str) -> Option<Values> {
    let (_, v) = split_answer(text, "form")?;
    let vals = v.obj_at("values")?;
    let word = |v: &Value| match v {
        Value::String(s) => s.clone(),
        Value::Number(_) | Value::Bool(_) => v.to_string(),
        _ => String::new(),
    };
    Some(
        b.fields
            .iter()
            .map(|f| match vals.get(&f.name) {
                None | Some(Value::Null) => if f.kind == FieldKind::Toggle { "false" } else { "" }.to_owned(),
                Some(Value::Array(a)) => a.iter().map(word).collect::<Vec<_>>().join(","),
                Some(v) => word(v),
            })
            .collect(),
    )
}

/// The answer to the choices of a layout: the labels, then one line of JSON (counted from 1).
pub fn choice_answer(id: &str, options: &[String], picked: &[usize]) -> String {
    let mut idx: Vec<usize> = picked.iter().copied().filter(|i| *i < options.len()).collect();
    idx.sort_unstable();
    idx.dedup();
    let js = |s: &str| format!("\"{}\"", s.replace('\\', "\\\\").replace('"', "\\\""));
    let labels: Vec<&str> = idx.iter().map(|i| options[*i].as_str()).collect();
    let numbers: Vec<String> = idx.iter().map(|i| (i + 1).to_string()).collect();
    let names: Vec<String> = labels.iter().map(|l| js(l)).collect();
    format!("{}\n\n```json\n{{\"hearth\":\"choice\",\"id\":{},\"choice\":[{}],\"labels\":[{}]}}\n```", labels.join(", "), js(id), numbers.join(","), names.join(","))
}

/// The readable part, the id and the picks (from 0) of a message that answers a layout's choices.
pub fn split_choice_answer(text: &str) -> Option<(String, String, Vec<usize>)> {
    let (shown, v) = split_answer(text, "choice")?;
    let id = v.str_at("id")?.to_owned();
    let picks = v.get("choice")?.as_array()?.iter().filter_map(|n| n.as_u64().and_then(|n| (n as usize).checked_sub(1))).collect();
    Some((shown, id, picks))
}

/// What the chat shows of a message of the person's: without the JSON of an answer.
pub fn shown_text(text: &str) -> String {
    split_form_answer(text).map(|a| a.0).or_else(|| split_choice_answer(text).map(|a| a.0)).unwrap_or_else(|| text.to_owned())
}

// ---- map ----

pub fn map(src: &str) -> Option<MapCard> {
    const PLACE: &[&str] = &["place", "address", "lat", "lng", "note"];
    const ROUTE: &[&str] = &["from", "to", "fromlat", "fromlng", "tolat", "tolng", "distance", "duration", "mode", "note"];
    let kv = keyed(src, PLACE).filter(|kv| at(kv, "place").is_some()).or_else(|| keyed(src, ROUTE).filter(|kv| at(kv, "from").is_some() && at(kv, "to").is_some()))?;
    for (k, v) in &kv {
        let most = match k.as_str() {
            "note" => 200,
            "place" | "address" | "from" | "to" => 120,
            _ => 40,
        };
        within(v, 1, most)?;
    }
    let coord = |k: &str, limit: f64| maybe(at(&kv, k), |s| num(s).filter(|n| n.abs() <= limit));
    let pair = |a: &str, b: &str| -> Option<Coords> {
        match (coord(a, 90.0)?, coord(b, 180.0)?) {
            (Some(a), Some(b)) => Some(Some((a, b))),
            (None, None) => Some(None),
            _ => None,
        }
    };
    let text = |k: &str| at(&kv, k).map(str::to_owned);
    if let Some(place) = text("place") {
        return Some(MapCard::Place { place, address: text("address"), at: pair("lat", "lng")?, note: text("note") });
    }
    let mode = text("mode").map(|m| m.to_lowercase()).unwrap_or_else(|| "drive".to_owned());
    if !["drive", "walk", "bike", "transit"].contains(&mode.as_str()) {
        return None;
    }
    Some(MapCard::Route { from: text("from")?, to: text("to")?, from_at: pair("fromlat", "fromlng")?, to_at: pair("tolat", "tolng")?, distance: text("distance"), duration: text("duration"), mode, note: text("note") })
}

fn encoded(s: &str) -> String {
    s.bytes()
        .map(|b| match b {
            b'a'..=b'z' | b'A'..=b'Z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'*' => (b as char).to_string(),
            b => format!("%{b:02X}"),
        })
        .collect()
}

/// The page a map card opens. A route is the phone's own address. For a place the phone asks the
/// system for a maps app; a desktop seldom has one, so it opens the same service in the browser.
pub fn map_url(m: &MapCard) -> String {
    let spot = |at: &Coords, words: String| encoded(&at.map_or(words, |(a, b)| format!("{},{}", plain(a), plain(b))));
    match m {
        MapCard::Place { place, address, at, .. } => {
            let words = std::iter::once(place).chain(address).cloned().collect::<Vec<_>>().join(", ");
            format!("https://www.google.com/maps/search/?api=1&query={}", spot(at, words))
        }
        MapCard::Route { from, to, from_at, to_at, mode, .. } => {
            let mode = match mode.as_str() {
                "walk" => "walking",
                "bike" => "bicycling",
                "transit" => "transit",
                _ => "driving",
            };
            format!("https://www.google.com/maps/dir/?api=1&origin={}&destination={}&travelmode={mode}", spot(from_at, from.clone()), spot(to_at, to.clone()))
        }
    }
}

// ---- weather ----

pub fn weather(src: &str) -> Option<Weather> {
    let (mut place, mut metric, mut updated, mut now) = (None, None, None, None);
    let (mut hours, mut days) = (Vec::new(), Vec::new());
    for l in body(src) {
        let Some((k, v)) = l.split_once(':') else { continue };
        let v = v.trim();
        match k.trim().to_lowercase().as_str() {
            "place" => place = Some(within(v, 1, 120)?.to_owned()),
            "units" => {
                metric = Some(match v.split_whitespace().collect::<Vec<_>>().join(" ").to_lowercase().as_str() {
                    "f, mph, in" => false,
                    "c, km/h, mm" => true,
                    _ => return None,
                })
            }
            "updated" => {
                date_time(v)?;
                updated = Some(v.to_owned());
            }
            "now" if now.is_none() => {
                let c = cells(v);
                if c.len() < 2 {
                    return None;
                }
                let mut n = WeatherNow { temp: num(c[0])?, cond: c[1].to_lowercase(), feels: None, wind: None, humidity: None };
                for x in &c[2..] {
                    let mut w = x.split_whitespace();
                    let (name, value) = (w.next()?, num(w.next()?)?);
                    match name.to_lowercase().as_str() {
                        "feels" => n.feels = Some(value),
                        "wind" => n.wind = Some(value),
                        "humidity" => n.humidity = Some(value),
                        _ => return None,
                    }
                }
                now = Some(n);
            }
            "hour" => {
                let c = cells(v);
                if !(3..=4).contains(&c.len()) {
                    return None;
                }
                date_time(c[0])?;
                let rain = maybe(c.get(3).copied(), |r| num(r).filter(|r| (0.0..=100.0).contains(r)))?;
                hours.push(WeatherHour { time: c[0].to_owned(), temp: num(c[1])?, cond: c[2].to_lowercase(), rain });
            }
            "day" => {
                let c = cells(v);
                if !(4..=5).contains(&c.len()) {
                    return None;
                }
                date(c[0])?;
                days.push(WeatherDay { date: c[0].to_owned(), min: num(c[1])?, max: num(c[2])?, cond: c[3].to_lowercase(), amount: maybe(c.get(4).copied(), num)? });
            }
            _ => {}
        }
    }
    let enough = now.is_some() || hours.len() >= 2 || !days.is_empty();
    if hours.len() > 48 || days.len() > 10 || !enough {
        return None;
    }
    Some(Weather { place: place?, metric: metric?, updated, now, hours, days })
}

// ---- audio, device ----

pub fn audio(src: &str) -> Option<Audio> {
    let kv = keyed(src, &["title", "src", "duration"])?;
    let s = at(&kv, "src")?;
    let path = s.strip_prefix("files/").filter(|p| !p.is_empty())?;
    if s.contains(['?', '#', '\\']) || s.contains("://") || s.split('/').any(|p| p == "..") || !["mp3", "wav", "ogg", "opus", "m4a", "aac", "flac"].contains(&ending(s).as_str()) {
        return None;
    }
    let title = maybe(at(&kv, "title"), |t| within(t, 1, 100).map(str::to_owned))?;
    let clock = |d: &str| {
        let p: Vec<&str> = d.split(':').collect();
        let part = |s: &str, two: bool| (s.len() == 2 || (!two && s.len() == 1)) && s.parse::<u32>().is_ok_and(|n| n < 60) && s.bytes().all(|b| b.is_ascii_digit());
        let ok = match p.as_slice() {
            [m, s] => part(m, false) && part(s, true),
            [h, m, s] => !h.is_empty() && h.bytes().all(|b| b.is_ascii_digit()) && part(m, false) && part(s, true),
            _ => false,
        };
        ok.then(|| d.to_owned())
    };
    let duration = maybe(at(&kv, "duration"), clock)?;
    Some(Audio { title: title.unwrap_or_else(|| s.rsplit('/').next().unwrap_or(s).to_owned()), path: path.to_owned(), duration })
}

pub fn device(src: &str) -> Option<Device> {
    let kv = keyed(src, &["entity", "name"])?;
    let e = at(&kv, "entity")?;
    let (domain, id) = e.split_once('.')?;
    let ok = |s: &str, digits: bool| !s.is_empty() && s.bytes().all(|b| b.is_ascii_lowercase() || b == b'_' || (digits && b.is_ascii_digit()));
    if !ok(domain, false) || !ok(id, true) {
        return None;
    }
    Some(Device { entity: e.to_owned(), name: maybe(at(&kv, "name"), |n| within(n, 1, 60).map(str::to_owned))? })
}

// ---- details, diff, timeline, compare, sources, steps ----

/// The words on the header and the Markdown under it.
pub fn details(info: &str, src: &str) -> Option<(String, String)> {
    let head = take(info.trim(), 100);
    (!src.trim().is_empty()).then(|| (if head.is_empty() { "Details".to_owned() } else { head }, src.to_owned()))
}

pub fn diff(info: &str, src: &str) -> Diff {
    let kind = |l: &str| match l {
        l if ["+++", "---", "diff ", "index "].iter().any(|h| l.starts_with(h)) => DiffKind::Header,
        l if l.starts_with("@@") => DiffKind::Hunk,
        l if l.starts_with('+') => DiffKind::Add,
        l if l.starts_with('-') => DiffKind::Del,
        _ => DiffKind::Context,
    };
    Diff { title: some(&take(info.trim(), 100)), lines: src.split('\n').map(|l| (kind(l), l.to_owned())).collect() }
}

pub fn timeline(info: &str, src: &str) -> Option<Timeline> {
    let title = title(info)?;
    let events = body(src)
        .map(|l| {
            let c = cells(l);
            if !(2..=3).contains(&c.len()) {
                return None;
            }
            let detail = within(c.get(2).copied().unwrap_or(""), 0, 200)?;
            Some(Event { when: within(c[0], 1, 30)?.to_owned(), title: within(c[1], 1, 80)?.to_owned(), detail: some(detail) })
        })
        .collect::<Option<Vec<_>>>()?;
    (2..=20).contains(&events.len()).then_some(Timeline { title, events })
}

pub fn compare(info: &str, src: &str) -> Option<Compare> {
    let title = title(info)?;
    let mut lines: Vec<&str> = body(src).collect();
    if lines.is_empty() {
        return None;
    }
    let head = cells(lines.remove(0));
    let [l, r] = head.as_slice() else { return None };
    let sides = [within(l, 1, 40)?.to_owned(), within(r, 1, 40)?.to_owned()];
    let pick = match lines.last().and_then(|l| after(l, "pick")) {
        None => None,
        Some(p) => {
            lines.pop();
            Some(match p {
                p if same(p, &sides[0]) || same(p, "left") => 0,
                p if same(p, &sides[1]) || same(p, "right") => 1,
                _ => return None,
            })
        }
    };
    let rows = lines
        .into_iter()
        .map(|l| match cells(l).as_slice() {
            [a, b, c] if after(l, "pick").is_none() => Some([within(a, 1, 40)?.to_owned(), within(b, 0, 80)?.to_owned(), within(c, 0, 80)?.to_owned()]),
            _ => None,
        })
        .collect::<Option<Vec<_>>>()?;
    (2..=15).contains(&rows.len()).then_some(Compare { title, sides, rows, pick })
}

pub fn sources(src: &str) -> Option<Vec<Source>> {
    let items = body(src)
        .map(|l| {
            let c = cells(l);
            if !(2..=3).contains(&c.len()) {
                return None;
            }
            let t = c[1];
            let ok = (t.starts_with("https://") && t.len() > 8 && !t.contains(' ')) || (t.starts_with("files/") && safe_path(t).is_some());
            let note = within(c.get(2).copied().unwrap_or(""), 0, 200)?;
            Some(Source { title: within(c[0], 1, 100).filter(|_| ok)?.to_owned(), target: t.to_owned(), note: some(note) })
        })
        .collect::<Option<Vec<_>>>()?;
    (1..=12).contains(&items.len()).then_some(items)
}

pub fn steps(info: &str, src: &str) -> Option<Steps> {
    let title = title(info)?;
    // Written as a JSON object with items (the shape of a list part) instead of numbered lines: the same steps.
    if src.trim_start().starts_with('{') {
        let o: serde_json::Value = serde_json::from_str(src).ok()?;
        let word = |v: Option<&serde_json::Value>| v.and_then(serde_json::Value::as_str).map(str::trim).map(str::to_owned);
        let head = title.or_else(|| word(o.get("title")).filter(|t| !t.is_empty()));
        if head.as_ref().is_some_and(|t| t.chars().count() > 80) {
            return None;
        }
        let steps = o
            .get("items")?
            .as_array()?
            .iter()
            .map(|i| {
                let t = word(Some(i)).or_else(|| word(i.get("text")))?;
                let d = word(i.get("detail")).filter(|d| !d.is_empty());
                Some((
                    within(&t, 1, 80)?.to_owned(),
                    match d {
                        Some(d) => Some(within(&d, 0, 300)?.to_owned()),
                        None => None,
                    },
                ))
            })
            .collect::<Option<Vec<_>>>()?;
        return (2..=20).contains(&steps.len()).then_some(Steps { title: head, steps });
    }
    let steps = body(src)
        .enumerate()
        .map(|(i, l)| {
            let end = l.find(|c: char| !c.is_ascii_digit())?;
            let rest = l[end..].strip_prefix(['.', ')'])?;
            if l[..end].parse::<usize>().ok()? != i + 1 || !rest.starts_with(char::is_whitespace) {
                return None;
            }
            let c = cells(rest);
            if c.len() > 2 {
                return None;
            }
            Some((within(c[0], 1, 80)?.to_owned(), some(within(c.get(1).copied().unwrap_or(""), 0, 300)?)))
        })
        .collect::<Option<Vec<_>>>()?;
    (2..=20).contains(&steps.len()).then_some(Steps { title, steps })
}

// ---- board, gauge ----

pub(crate) fn board_status(s: &str) -> Option<BoardStatus> {
    match s.to_lowercase().as_str() {
        "deployed" => Some(BoardStatus::Deployed),
        "ready" => Some(BoardStatus::Ready),
        "next" => Some(BoardStatus::Next),
        _ => None,
    }
}

pub fn board(info: &str, src: &str) -> Option<Board> {
    let title = title(info)?;
    let (mut rows, mut footer) = (Vec::new(), None);
    for l in body(src) {
        if let Some(f) = after(l, "footer") {
            if footer.replace(within(f, 1, 160)?.to_owned()).is_some() {
                return None;
            }
            continue;
        }
        let c = cells(l);
        if !(3..=4).contains(&c.len()) {
            return None;
        }
        let status = board_status(c[2])?;
        let extra = some(within(c.get(3).copied().unwrap_or(""), 0, 120)?);
        if status == BoardStatus::Next && c.len() > 3 {
            return None;
        }
        let (version, send) = if status == BoardStatus::Deployed { (extra, None) } else { (None, extra) };
        rows.push(BoardRow { title: within(c[0], 1, 80)?.to_owned(), detail: some(within(c[1], 0, 200)?), status, version, send });
    }
    (1..=12).contains(&rows.len()).then_some(Board { title, rows, footer })
}

pub fn gauge(info: &str, src: &str) -> Option<Gauge> {
    let title = title(info)?;
    let kv = keyed(src, &["label", "value", "unit", "min", "max", "threshold", "note"])?;
    let min = maybe(at(&kv, "min"), num)?.unwrap_or(0.0);
    let max = maybe(at(&kv, "max"), num)?.unwrap_or(100.0);
    if max <= min {
        return None;
    }
    let label = maybe(at(&kv, "label"), |l| within(l, 1, 60).map(str::to_owned))?;
    Some(Gauge {
        label: label.or_else(|| title.clone()).unwrap_or_else(|| "Value".to_owned()),
        title,
        value: num(at(&kv, "value")?)?,
        unit: within(at(&kv, "unit").unwrap_or(""), 0, 12)?.to_owned(),
        min,
        max,
        threshold: maybe(at(&kv, "threshold"), num)?,
        note: maybe(at(&kv, "note"), |n| within(n, 1, 200).map(str::to_owned))?,
    })
}

impl Gauge {
    fn place(&self, v: f64) -> f64 {
        ((v - self.min) / (self.max - self.min)).clamp(0.0, 1.0)
    }
    /// How full the bar is, 0 to 1.
    pub fn fill(&self) -> f64 {
        self.place(self.value)
    }
    /// Where the limit sits on the bar, 0 to 1.
    pub fn mark(&self) -> Option<f64> {
        self.threshold.map(|t| self.place(t))
    }
    pub fn over(&self) -> bool {
        self.threshold.is_some_and(|t| self.value > t)
    }
}

// ---- card, calc ----

pub fn card(src: &str) -> Option<Vec<(String, String)>> {
    let rows = body(src).map(|l| l.split_once(':').map(|(k, v)| (k.trim().to_owned(), v.trim().to_owned())).filter(|(k, _)| !k.is_empty())).collect::<Option<Vec<_>>>()?;
    (!rows.is_empty()).then_some(rows)
}

/// `name = slider 1 to 10, start 2, step 0.5`. The outer `None` is a line that is not an input at
/// all, the inner one an input that breaks a rule.
fn calc_input(l: &str) -> Option<Option<CalcInput>> {
    let (name, rest) = l.split_once('=')?;
    let name = name.trim();
    if !name.starts_with(|c: char| c.is_alphabetic() || c == '_') || !name.chars().all(|c| c.is_alphanumeric() || c == '_' || c == ' ') {
        return None;
    }
    let mut parts = rest.split(',').map(str::trim);
    let words: Vec<&str> = parts.next()?.split_whitespace().collect();
    let [kind @ ("slider" | "stepper"), a, "to", b] = words.as_slice() else { return None };
    let shape = |s: &str, sign: bool| {
        let t = if sign { s.strip_prefix('-').unwrap_or(s) } else { s };
        !t.is_empty() && t.bytes().all(|b| b.is_ascii_digit() || b == b'.')
    };
    if !shape(a, true) || !shape(b, true) {
        return None;
    }
    let (mut start, mut step) = (None, None);
    for p in parts {
        match p.split_whitespace().collect::<Vec<_>>().as_slice() {
            ["start", v] if start.is_none() && step.is_none() && shape(v, true) => start = Some((*v).to_owned()),
            ["step", v] if step.is_none() && shape(v, false) => step = Some((*v).to_owned()),
            _ => return None,
        }
    }
    let read = || {
        let (min, max): (f64, f64) = (a.parse().ok()?, b.parse().ok()?);
        let start: f64 = start.as_deref().unwrap_or(a).parse().ok()?;
        let step = step.as_deref().and_then(|s| s.parse().ok()).filter(|s| *s > 0.0).unwrap_or(1.0);
        (max >= min && start >= min && start <= max).then(|| CalcInput { name: name.split_whitespace().collect::<Vec<_>>().join(" "), stepper: *kind == "stepper", min, max, start, step })
    };
    Some(read())
}

pub fn calc(src: &str) -> Option<Calc> {
    let (mut inputs, mut outs) = (Vec::<CalcInput>::new(), Vec::new());
    for l in body(src) {
        match calc_input(l) {
            Some(input) => inputs.push(input?),
            None if l.contains('{') && l.contains('}') => outs.push(l),
            None => {}
        }
    }
    let names: Vec<String> = inputs.iter().map(|i| i.name.clone()).collect();
    if !(1..=8).contains(&inputs.len()) || outs.is_empty() || !unique(&names) {
        return None;
    }
    let lines = outs
        .into_iter()
        .map(|l| {
            let (mut parts, mut rest) = (Vec::new(), l);
            while let Some((before, after)) = rest.split_once('{') {
                let Some((expr, tail)) = after.split_once('}') else { break };
                if !before.is_empty() {
                    parts.push(CalcPart::Text(before.to_owned()));
                }
                parts.push(CalcPart::Value(rich_calc::parse(expr, &names).unwrap_or(Expr::Invalid)));
                rest = tail;
            }
            if parts.is_empty() {
                return None;
            }
            if !rest.is_empty() {
                parts.push(CalcPart::Text(rest.to_owned()));
            }
            Some(parts)
        })
        .collect::<Option<Vec<_>>>()?;
    Some(Calc { inputs, lines })
}
