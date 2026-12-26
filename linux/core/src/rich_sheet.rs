//! A list, label and value lines or a table that the person may put in order or change, and what
//! goes to the assistant when something in a layout is answered. Pure; the phone's are `UiSheet.kt`
//! and `UiAnswers`, and both apps are tested against `ui-answers.json`.

use std::collections::BTreeMap;

use serde_json::{Map, Value};

use crate::rich_blocks::{self as blocks, plain, quoted, split_form_answer};
use crate::rich_pieces::{self as pieces, Vars};
use crate::rich_table::amount;
use crate::rich_ui::Node;

/// One line of a [`Sheet`] as it is now: which proposed line it was (`None`: the person added it)
/// and its cells.
#[derive(Clone, Debug, PartialEq)]
pub struct Row {
    pub from: Option<usize>,
    pub cells: Vec<String>,
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Kind {
    List,
    Pairs,
    Table,
}

/// What was proposed; what it is now is a list of [`Row`]s.
#[derive(Clone, Debug, PartialEq)]
pub struct Sheet {
    pub kind: Kind,
    pub title: String,
    pub heads: Vec<String>,
    pub rows: Vec<Vec<String>>,
    /// The line under the others that sums them up; it is never typed over.
    pub total: Option<Vec<String>>,
    /// It can be put in another order.
    pub arrange: bool,
    /// The columns whose cells can be changed.
    pub edit: Vec<usize>,
}

/// The most lines a list may grow to, and the most a cell may hold.
pub const MOST: usize = 40;
pub const LONG: usize = 200;

/// What was typed, as one line.
pub fn clean(typed: &str) -> String {
    let line = typed.split(['\r', '\n']).map(str::trim).filter(|l| !l.is_empty()).collect::<Vec<_>>().join(" ");
    line.chars().take(LONG).collect::<String>().trim().to_owned()
}

/// How many bytes of `s` are a number with its commas: "-1,310.50".
fn number_len(s: &str) -> usize {
    let b = s.as_bytes();
    let digit = |i: usize| b.get(i).is_some_and(u8::is_ascii_digit);
    let mut i = usize::from(b.first() == Some(&b'-'));
    if !digit(i) {
        return 0;
    }
    while digit(i) || b.get(i) == Some(&b',') {
        i += 1;
    }
    if b.get(i) == Some(&b'.') && digit(i + 1) {
        i += 1;
        while digit(i) {
            i += 1;
        }
    }
    i
}

/// `typed`, with the sign and the unit of `was` when only a number was typed: 950 over
/// "$900 a month" is "$950 a month".
pub fn like(was: &str, typed: &str) -> String {
    if typed.is_empty() || number_len(typed) != typed.len() {
        return typed.to_owned();
    }
    let was = was.trim();
    // The minus stands before the money: "-$30".
    if let Some(typed) = typed.strip_prefix('-') {
        let money = was.strip_prefix(['+', '-', '−']).unwrap_or(was);
        if let Some(sign) = money.chars().next().filter(|c| "$€£".contains(*c)) {
            let amount = &money[sign.len_utf8()..];
            let (n, rest) = (number_len(amount), &amount[number_len(amount)..]);
            if n > 0 && !rest.contains(|c: char| c.is_ascii_digit()) {
                return format!("-{sign}{typed}{rest}");
            }
        }
    }
    let Some(at) = was.find(|c: char| c == '-' || c.is_ascii_digit()) else { return typed.to_owned() };
    let n = number_len(&was[at..]);
    let rest = &was[at + n..];
    if n == 0 || rest.contains(|c: char| c.is_ascii_digit()) {
        return typed.to_owned();
    }
    format!("{}{typed}{rest}", &was[..at])
}

fn sums_up(label: &str) -> bool {
    let word: String = label.to_lowercase().chars().take_while(char::is_ascii_lowercase).collect();
    ["total", "sum", "subtotal", "overall"].contains(&word.as_str())
}

fn said(v: Option<&Value>) -> String {
    match v {
        Some(Value::String(s)) => s.clone(),
        Some(v @ (Value::Number(_) | Value::Bool(_))) => v.to_string(),
        _ => String::new(),
    }
}

impl Sheet {
    /// What of `n` can be changed, as its words are now. `None`: it is only read, as every list
    /// and table was before.
    pub fn of(n: &Node, vars: &Vars, title: Option<&str>) -> Option<Sheet> {
        let on = n.b("edit");
        let title = pieces::fill(&n.s("title").or_else(|| title.map(str::to_owned)).unwrap_or_default(), vars);
        match n.kind.as_str() {
            "list" if on || n.b("arrange") => {
                let word = |v: &Value| pieces::fill(&v.as_object().map_or_else(|| said(Some(v)), |o| said(o.get("text"))), vars);
                let rows = n.arr("items")?.iter().map(|v| vec![word(v)]).collect();
                Some(Sheet { kind: Kind::List, title, heads: vec![String::new()], rows, total: None, arrange: n.b("arrange"), edit: if on { vec![0] } else { Vec::new() } })
            }
            "pairs" if on => {
                let items: Vec<&Map<String, Value>> = n.arr("items")?.iter().filter_map(Value::as_object).collect();
                // A value that is worked out follows the others: it is not typed over.
                if items.iter().any(|o| said(o.get("value")).contains('{')) {
                    return None;
                }
                let line = |o: &Map<String, Value>| vec![said(o.get("label")), pieces::figure(&said(o.get("value")), vars)];
                let total = n.props.get("total").and_then(Value::as_object).map(line);
                Some(Sheet { kind: Kind::Pairs, title, heads: vec![String::new(); 2], rows: items.into_iter().map(line).collect(), total, arrange: false, edit: vec![1] })
            }
            "table" => {
                let g = n.table_live(vars)?;
                // `true`, the headings of the columns, or the heading of the only one.
                let list = n.arr("edit").map(|a| a.iter().filter_map(Value::as_str).map(str::to_owned).collect::<Vec<_>>());
                let named: Option<Vec<String>> = list.or_else(|| n.s("edit").filter(|s| !["true", "false"].contains(&s.as_str())).map(|s| vec![s])).map(|a| a.iter().map(|s| s.trim().to_lowercase()).collect());
                // Worked out, or a mark that would no longer say the same as its number.
                let fixed = |c: usize| {
                    n.arr("rows").into_iter().flatten().filter_map(|r| r.get(c)).any(|x| match x {
                        Value::Object(o) => ["bar", "ring", "dots", "spark"].iter().any(|k| o.contains_key(*k)) || said(o.get("text")).contains('{'),
                        v => said(Some(v)).contains('{'),
                    })
                };
                let wanted = |c: usize| named.as_ref().map_or(on && c > 0, |names| names.contains(&g.columns[c].trim().to_lowercase()));
                let edit: Vec<usize> = (0..g.columns.len()).filter(|c| wanted(*c) && !fixed(*c)).collect();
                if edit.is_empty() || g.rows.is_empty() {
                    return None;
                }
                let mut rows = g.rows;
                let total = if rows.len() > 1 && rows.last().is_some_and(|r| sums_up(&r[0])) { rows.pop() } else { None };
                Some(Sheet { kind: Kind::Table, title, heads: g.columns, rows, total, arrange: false, edit })
            }
            _ => None,
        }
    }

    /// Lines can be added and removed.
    pub fn grows(&self) -> bool {
        self.kind == Kind::List && !self.edit.is_empty()
    }

    pub fn start(&self) -> Vec<Row> {
        self.rows.iter().enumerate().map(|(i, r)| Row { from: Some(i), cells: r.clone() }).collect()
    }

    pub fn set(&self, now: &mut [Row], at: usize, col: usize, typed: &str) {
        let Some(r) = now.get_mut(at) else { return };
        // What was proposed decides the sign and the unit; a line of the person's own has none.
        let was = r.from.and_then(|i| self.rows.get(i)).unwrap_or(&r.cells).get(col).cloned().unwrap_or_default();
        let text = like(&was, &clean(typed));
        if let Some(c) = r.cells.get_mut(col).filter(|_| !text.is_empty()) {
            *c = text;
        }
    }

    pub fn shift(now: &mut Vec<Row>, from: usize, to: usize) {
        if from < now.len() && to < now.len() {
            let r = now.remove(from);
            now.insert(to, r);
        }
    }

    pub fn add(now: &mut Vec<Row>, typed: &str) {
        let text = clean(typed);
        if !text.is_empty() && now.len() < MOST {
            now.push(Row { from: None, cells: vec![text] });
        }
    }

    pub fn drop(now: &mut Vec<Row>, at: usize) {
        if at < now.len() && now.len() > 1 {
            now.remove(at);
        }
    }

    pub fn changed(&self, now: &[Row]) -> bool {
        now != self.start()
    }

    /// The line that sums up. Where the proposed one was the sum of its column it is added up
    /// again; where it cannot be, it becomes a dash once something in the column changed: a sum
    /// that is no longer true is never shown.
    pub fn total_now(&self, now: &[Row]) -> Option<Vec<String>> {
        let one = |c: usize, t: &String| {
            if c == 0 || !self.edit.contains(&c) || t.trim().is_empty() || now.iter().map(|r| &r.cells[c]).eq(self.rows.iter().map(|r| &r[c])) {
                return t.clone();
            }
            let sum = || {
                let (total, unit) = amount(t)?;
                let add = |all: &mut dyn Iterator<Item = &String>| all.map(|x| amount(x).filter(|a| a.1 == unit).map(|a| a.0)).sum::<Option<f64>>();
                let was = add(&mut self.rows.iter().map(|r| &r[c]))?;
                let is = add(&mut now.iter().map(|r| &r.cells[c]))?;
                ((was - total).abs() < 0.011).then(|| like(t.trim().trim_start_matches(['+', '-', '−']), &pieces::number(is)))
            };
            sum().unwrap_or_else(|| "–".to_owned())
        };
        self.total.as_ref().map(|t| t.iter().enumerate().map(|(c, t)| one(c, t)).collect())
    }

    // ---- what is sent ----

    fn name(&self, row: &[String], c: usize) -> String {
        if self.kind == Kind::Table && !self.heads[c].trim().is_empty() {
            format!("{}, {}", row[0], self.heads[c])
        } else {
            row[0].clone()
        }
    }

    /// The cells that were changed, as places in `now` and columns.
    fn changes<'a>(&'a self, now: &'a [Row]) -> impl Iterator<Item = (&'a [String], usize, usize, &'a str)> + 'a {
        now.iter().filter_map(|r| Some((r, r.from?))).flat_map(move |(r, i)| self.edit.iter().filter(move |c| self.rows[i][**c] != r.cells[**c]).map(move |c| (self.rows[i].as_slice(), i, *c, r.cells[*c].as_str())))
    }

    /// The changes as lines a person would write.
    fn lines(&self, now: &[Row]) -> Vec<String> {
        let mut out = Vec::new();
        for (was, _, c, is) in self.changes(now) {
            let before = if was[c].trim().is_empty() { "(blank)" } else { &was[c] };
            out.push(if self.kind == Kind::List { format!("- {before} → {is}") } else { format!("- {}: {before} → {is}", self.name(was, c)) });
        }
        out.extend(self.rows.iter().enumerate().filter(|(i, _)| now.iter().all(|r| r.from != Some(*i))).map(|(_, r)| format!("- Removed: {}", r[0])));
        out.extend(now.iter().filter(|r| r.from.is_none()).map(|r| format!("- Added: {}", r.cells[0])));
        if let (Some(was), Some(is)) = (&self.total, self.total_now(now)) {
            out.extend(self.edit.iter().filter(|c| is[**c] != was[**c] && is[**c] != "–").map(|c| format!("- {}: {}", self.name(was, *c), is[*c])));
        }
        out
    }

    /// The message with everything the person changed: readable lines first, then one line of JSON
    /// in a fence.
    pub fn answer(&self, id: &str, now: &[Row]) -> String {
        let (lines, title) = (self.lines(now), &self.title);
        let named = !title.trim().is_empty();
        let mut out = Vec::new();
        if !lines.is_empty() {
            out.push(if named { format!("Changes to {title}:") } else { "Changes:".to_owned() });
        }
        let left: Vec<usize> = now.iter().filter_map(|r| r.from).collect();
        if lines.is_empty() || !left.is_sorted() {
            let order = if named && lines.is_empty() { format!("Order of {title}:") } else { "Order:".to_owned() };
            let gap = !lines.is_empty();
            out.extend(lines);
            if gap {
                out.push(String::new());
            }
            out.push(order);
            out.extend(now.iter().enumerate().map(|(i, r)| format!("{}. {}", i + 1, r.cells[0])));
        } else {
            out.extend(lines);
        }
        let list = |all: Vec<String>| format!("[{}]", all.join(","));
        let values = if self.kind == Kind::List {
            format!("{{\"items\":{},\"was\":{}}}", list(now.iter().map(|r| quoted(&r.cells[0])).collect()), list(now.iter().map(|r| r.from.map_or(0, |i| i + 1).to_string()).collect()))
        } else {
            let one = |(was, i, c, is): (&[String], usize, usize, &str)| format!("{{\"row\":{},\"n\":{},\"column\":{},\"c\":{},\"from\":{},\"to\":{}}}", quoted(&was[0]), i + 1, quoted(&self.heads[c]), c + 1, quoted(&was[c]), quoted(is));
            format!("{{\"changes\":{}}}", list(self.changes(now).map(one).collect()))
        };
        message(&out.join("\n"), id, title, &values)
    }

    /// The lines as an answer left them; `None` when it is not one that fits this sheet.
    pub fn read(&self, values: &Map<String, Value>) -> Option<Vec<Row>> {
        let place = |v: &Value| v.as_u64().map(|n| n as usize);
        if self.kind == Kind::List {
            let items = values.get("items")?.as_array()?;
            let was = values.get("was")?.as_array()?;
            if items.is_empty() || items.len() != was.len() {
                return None;
            }
            let one = |(t, w): (&Value, &Value)| {
                let from = place(w)?.checked_sub(1);
                from.is_none_or(|i| i < self.rows.len()).then_some(())?;
                Some(Row { from, cells: vec![t.as_str()?.to_owned()] })
            };
            return items.iter().zip(was).map(one).collect();
        }
        let mut now = self.start();
        for e in values.get("changes")?.as_array()? {
            let at = |k: &str| e.get(k).and_then(place)?.checked_sub(1);
            *now.get_mut(at("n")?)?.cells.get_mut(at("c")?)? = e.get("to")?.as_str()?.to_owned();
        }
        Some(now)
    }

    // ---- what is kept while it is not sent ----

    pub fn write(now: &[Row]) -> Value {
        now.iter().map(|r| std::iter::once(Value::from(r.from.map_or(0, |i| i + 1))).chain(r.cells.iter().map(|c| Value::from(c.as_str()))).collect::<Value>()).collect()
    }

    /// What [`Sheet::write`] kept. `None` when it is not of this sheet: the reply was changed since.
    pub fn restore(&self, kept: &Value) -> Option<Vec<Row>> {
        let one = |v: &Value| {
            let (from, cells) = v.as_array()?.split_first()?;
            let from = (from.as_u64()? as usize).checked_sub(1);
            let mut cells = cells.iter().map(|c| c.as_str().map(str::to_owned)).collect::<Option<Vec<_>>>()?;
            if cells.len() != self.heads.len() {
                return None;
            }
            // Only what can be changed is taken from it.
            if let Some(i) = from {
                let was = self.rows.get(i)?;
                (0..cells.len()).filter(|c| !self.edit.contains(c)).for_each(|c| cells[c] = was[c].clone());
            }
            Some(Row { from, cells })
        };
        kept.as_array()?.iter().map(one).collect::<Option<Vec<_>>>().filter(|r| !r.is_empty())
    }
}

// ---- answers ----

/// Every answer is told apart as a form's: apps from before this one hide the JSON of those too.
pub fn message(text: &str, id: &str, title: &str, values: &str) -> String {
    format!("{text}\n\n```json\n{{\"hearth\":\"form\",\"id\":{},\"title\":{},\"values\":{values}}}\n```", quoted(id), quoted(title))
}

/// The values of the answer to `id` among the person's later messages, the newest one.
pub fn find(later: &[String], id: &str) -> Option<Map<String, Value>> {
    later.iter().rev().filter(|t| split_form_answer(t).is_some_and(|a| a.1 == id)).find_map(|t| blocks::form_values(t))
}

/// The name of a part within its layout: its own, or its kind and place.
pub fn part_name(n: &Node, nth: usize) -> String {
    n.s("id").unwrap_or_else(|| format!("{}{nth}", n.kind))
}

fn all<'a>(root: &'a Node, kinds: &[&str]) -> Vec<&'a Node> {
    let mut out = Vec::new();
    root.walk(&mut |n| {
        if kinds.contains(&n.kind.as_str()) {
            out.push(n);
        }
    });
    out
}

// ---- several questions in one layout ----

/// With more than one question a tap only picks: one button sends all the answers together.
pub fn together(root: &Node) -> bool {
    all(root, &["choices"]).len() > 1
}

pub fn question_name(i: usize, n: &Node) -> String {
    n.s("id").unwrap_or_else(|| format!("c{i}"))
}

pub type Picks = BTreeMap<String, Vec<usize>>;

/// The answers that were given, in the order of the questions; one that was left out is not in it.
pub fn picks(root: &Node, id: &str, title: &str, picked: &Picks) -> String {
    let mut text = if title.trim().is_empty() { "Answers:".to_owned() } else { format!("{title}:") };
    let mut js = Vec::new();
    for (i, n) in all(root, &["choices"]).into_iter().enumerate() {
        let (name, options) = (question_name(i, n), n.words("options"));
        let mut at = picked.get(&name).cloned().unwrap_or_default();
        at.sort_unstable();
        let on: Vec<&str> = at.iter().filter_map(|i| options.get(*i)).map(String::as_str).collect();
        let Some(first) = on.first() else { continue };
        let prompt = n.s("prompt").unwrap_or_default();
        let asked = prompt.trim();
        let asked = asked.strip_suffix(':').unwrap_or(asked);
        let head = if asked.is_empty() { String::new() } else { format!("{asked}{} ", if asked.ends_with(['?', '.', '!']) { "" } else { ":" }) };
        text.push_str(&format!("\n- {head}{}", on.join(", ")));
        let said = if n.b("multi") { format!("[{}]", on.iter().map(|o| quoted(o)).collect::<Vec<_>>().join(",")) } else { quoted(first) };
        js.push(format!("{}:{said}", quoted(&name)));
    }
    message(&text, id, title, &format!("{{{}}}", js.join(",")))
}

pub fn read_picks(root: &Node, values: &Map<String, Value>) -> Picks {
    let one = |(i, n): (usize, &Node)| {
        let (name, options) = (question_name(i, n), n.words("options"));
        let said: Vec<&str> = match values.get(&name) {
            Some(Value::Array(a)) => a.iter().filter_map(Value::as_str).collect(),
            v => v.and_then(Value::as_str).into_iter().collect(),
        };
        let at = said.iter().filter_map(|s| options.iter().position(|o| o == s)).collect();
        (name, at)
    };
    all(root, &["choices"]).into_iter().enumerate().map(one).collect()
}

// ---- a button that sends the values that were set ----

/// A value a person sets in a layout: a slider, a pick or a switch.
pub struct Setter {
    pub kind: String,
    pub name: String,
    pub label: String,
    unit: String,
    pub options: Vec<String>,
    /// Where it stood in the reply: the value of a slider or a switch, the place of a pick's option.
    pub first: f64,
}

pub fn setters(root: &Node) -> Vec<Setter> {
    let one = |n: &Node| {
        let (name, unit) = (n.s("name")?, n.s("unit").unwrap_or_default());
        let options = n.arr("options").map(Vec::as_slice).unwrap_or_default();
        let word = |o: &Value| pieces::num(Some(o)).map_or_else(|| said(Some(o)), |v| pieces::with_unit(&pieces::number(v), &unit));
        let first = match n.kind.as_str() {
            "slider" => n.n("value").or_else(|| n.n("min")).unwrap_or(0.0),
            "toggle" => f64::from(u8::from(n.b("value"))),
            _ => n.props.get("value").and_then(|v| options.iter().position(|o| o == v)).unwrap_or(0) as f64,
        };
        Some(Setter { kind: n.kind.clone(), label: n.s("label").unwrap_or_else(|| name.clone()), name, options: options.iter().map(word).collect(), unit, first })
    };
    all(root, &["slider", "pick", "toggle"]).into_iter().filter_map(one).collect()
}

/// Where each setter stands, by its name, as [`Setter::first`] counts.
pub type Stand = BTreeMap<String, f64>;

impl Setter {
    fn at(&self, stand: &Stand) -> f64 {
        stand.get(&self.name).copied().unwrap_or(self.first)
    }

    /// What it stands at, in words.
    pub fn words(&self, at: f64) -> String {
        match self.kind.as_str() {
            "pick" => self.options.get(at as usize).cloned().unwrap_or_default(),
            "toggle" => if at == 0.0 { "no" } else { "yes" }.to_owned(),
            _ => pieces::with_unit(&pieces::number(at), &self.unit),
        }
    }
}

/// The words of a button with the values as they are now: an option by its name, a switch as yes
/// or no, the rest worked out.
pub fn filled(text: &str, setters: &[Setter], stand: &Stand, vars: &Vars) -> String {
    let (mut out, mut rest) = (String::new(), text);
    while let Some(at) = rest.find('{') {
        let end = rest[at..].find('}').map(|e| at + e);
        let word = end.and_then(|end| setters.iter().find(|s| s.kind != "slider" && s.name == rest[at + 1..end].trim()));
        out.push_str(&rest[..at]);
        match (word, end) {
            (Some(s), Some(end)) => {
                out.push_str(&s.words(s.at(stand)));
                rest = &rest[end + 1..];
            }
            _ => {
                out.push('{');
                rest = &rest[at + 1..];
            }
        }
    }
    out.push_str(rest);
    pieces::fill(&out, vars)
}

/// What a button sends. With nothing to set, or nothing set and no value in its words, it is only
/// its words, as ever. Otherwise the values go with it; those its words do not say are written
/// under them, so that nothing is sent unseen.
pub fn pressed(send: &str, id: &str, title: &str, setters: &[Setter], stand: &Stand, vars: &Vars) -> String {
    let mut text = filled(send, setters, stand, vars);
    let used = pieces::names_used(&Value::from(send));
    let quiet = |s: &&Setter| !used.contains(&s.name);
    if setters.iter().all(|s| quiet(&s) && s.at(stand) == s.first) {
        return text;
    }
    setters.iter().filter(quiet).for_each(|s| text.push_str(&format!("\n- {}: {}", s.label, s.words(s.at(stand)))));
    let one = |s: &Setter| {
        let at = s.at(stand);
        let said = match s.kind.as_str() {
            "toggle" => (at != 0.0).to_string(),
            "pick" => quoted(&s.words(at)),
            _ => plain(at),
        };
        format!("{}:{said}", quoted(&s.name))
    };
    message(&text, id, title, &format!("{{{}}}", setters.iter().map(one).collect::<Vec<_>>().join(",")))
}

/// Where the setters stood when it was sent.
pub fn read_set(setters: &[Setter], values: &Map<String, Value>) -> Stand {
    let one = |s: &Setter| {
        let v = values.get(&s.name)?;
        let at = match s.kind.as_str() {
            "toggle" => f64::from(u8::from(v.as_bool()?)),
            "pick" => s.options.iter().position(|o| Some(o.as_str()) == v.as_str())? as f64,
            _ => v.as_f64()?,
        };
        Some((s.name.clone(), at))
    };
    setters.iter().filter_map(one).collect()
}
