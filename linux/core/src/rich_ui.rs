//! The `ui` block: a whole layout, written as JSON or as tags, checked as one tree. The same
//! rules as the phone's `Ui18.kt`: read strictly first, then with the usual slips mended, then
//! whatever part of the tree is sound.

use serde_json::{Map, Value};

use crate::rich_blocks::{self as blocks, Audio, Board, BoardRow, BoardStatus, Chart, ChartKind, Choices, Device, Field, Form, MapCard, Series, Source, Timeline, Weather};
use crate::rich_json;

const MAX_CHARS: usize = 12_000;
const MAX_NODES: usize = 80;
const MAX_DEPTH: usize = 6;
const MAX_KIDS: usize = 12;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Level {
    Info,
    Success,
    Warning,
    Error,
}

/// A table of plain cells.
#[derive(Clone, Debug, PartialEq)]
pub struct Grid {
    pub columns: Vec<String>,
    pub rows: Vec<Vec<String>>,
    pub right: Vec<bool>,
}

/// One node of the tree, with its type and what the model wrote for it.
#[derive(Clone, Debug, PartialEq)]
pub struct Node {
    pub kind: String,
    pub props: Map<String, Value>,
    pub kids: Vec<Node>,
    /// A `tabs` node keeps one list per tab.
    pub tabs: Vec<(String, Vec<Node>)>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Ui {
    pub title: Option<String>,
    pub root: Node,
    /// Some of it could not be read and was left out.
    pub partial: bool,
}

/// The words of a plain value, `null` included, as the phone reads them.
fn content(v: &Value) -> Option<String> {
    match v {
        Value::String(s) => Some(s.clone()),
        Value::Number(_) | Value::Bool(_) => Some(v.to_string()),
        Value::Null => Some("null".to_owned()),
        _ => None,
    }
}

fn double(v: &Value) -> Option<f64> {
    match v {
        Value::Number(n) => n.as_f64(),
        Value::String(s) => s.trim().parse::<f64>().ok().filter(|n| n.is_finite()),
        _ => None,
    }
}

impl Node {
    fn leaf(kind: &str, props: Map<String, Value>) -> Node {
        Node { kind: kind.to_owned(), props, kids: Vec::new(), tabs: Vec::new() }
    }
    pub fn s(&self, k: &str) -> Option<String> {
        self.props.get(k).filter(|v| !v.is_null()).and_then(content)
    }
    pub fn b(&self, k: &str) -> bool {
        self.props.get(k).and_then(content).is_some_and(|t| t == "true")
    }
    pub fn n(&self, k: &str) -> Option<f64> {
        self.props.get(k).and_then(double)
    }
    fn arr(&self, k: &str) -> Option<&Vec<Value>> {
        self.props.get(k)?.as_array()
    }
    /// The words of an array, skipping what is not a word.
    pub fn words(&self, k: &str) -> Vec<String> {
        self.arr(k).map(|a| a.iter().filter_map(content).collect()).unwrap_or_default()
    }

    /// Every node of the tree, this one first, in reading order.
    pub fn walk<'a>(&'a self, f: &mut dyn FnMut(&'a Node)) {
        f(self);
        self.kids.iter().chain(self.tabs.iter().flat_map(|t| &t.1)).for_each(|n| n.walk(f));
    }

    pub fn level(&self) -> Option<Level> {
        match self.s("level")?.as_str() {
            "info" => Some(Level::Info),
            "success" => Some(Level::Success),
            "warning" => Some(Level::Warning),
            "error" => Some(Level::Error),
            _ => None,
        }
    }

    /// Label, value and whether it is the total, for `pairs`.
    pub fn pairs(&self) -> Vec<(String, String, bool)> {
        let word = |v: &Value, k: &str| v.get(k).filter(|v| !v.is_null()).and_then(content).unwrap_or_default();
        let items = self.arr("items").into_iter().flatten().map(|v| (v, false));
        items.chain(self.props.get("total").map(|v| (v, true))).filter(|(v, _)| v.is_object()).map(|(v, total)| (word(v, "label"), word(v, "value"), total)).collect()
    }

    /// A leaf's `body`, or its props written the way the standalone block is.
    fn lines(&self, keys: &[&str]) -> String {
        self.s("body").unwrap_or_else(|| keys.iter().filter_map(|k| self.s(k).map(|v| format!("{k}: {v}"))).collect::<Vec<_>>().join("\n"))
    }
    pub fn map(&self) -> Option<MapCard> {
        blocks::map(&self.lines(&["place", "address", "lat", "lng", "note", "from", "to", "distance", "duration", "mode", "fromLat", "fromLng", "toLat", "toLng"]))
    }
    pub fn weather(&self) -> Option<Weather> {
        blocks::weather(&self.s("body")?)
    }
    pub fn audio(&self) -> Option<Audio> {
        blocks::audio(&self.lines(&["title", "src", "duration"]))
    }
    pub fn device(&self) -> Option<Device> {
        blocks::device(&self.lines(&["entity", "name"]))
    }
    pub fn timeline(&self) -> Option<Timeline> {
        let line = |e: &Value| {
            let e = e.as_object()?;
            Some(["when", "title", "detail"].iter().filter_map(|k| e.get(*k).and_then(content)).collect::<Vec<_>>().join(" | "))
        };
        let text = self.arr("events")?.iter().map(line).collect::<Option<Vec<_>>>()?.join("\n");
        blocks::timeline(&self.s("title").unwrap_or_default(), &text)
    }
    pub fn sources(&self) -> Option<Vec<Source>> {
        let line = |v: &Value| {
            let word = |k: &str| v.get(k).and_then(content);
            let target = match (word("url"), word("file")) {
                (Some(t), None) | (None, Some(t)) => t,
                _ => return None,
            };
            let note = match v.get("note") {
                None => String::new(),
                Some(n) => format!(" | {}", content(n)?.replace('|', "/")),
            };
            Some(format!("{} | {target}{note}", word("title")?.replace('|', "/")))
        };
        blocks::sources(&self.arr("items")?.iter().map(line).collect::<Option<Vec<_>>>()?.join("\n"))
    }

    /// `send` counts only on a row that is ready, `version` only on one that is deployed.
    pub fn board(&self) -> Option<Board> {
        let row = |v: &Value| {
            let o = v.as_object()?;
            let text = |k: &str, most: usize| o.get(k).and_then(content).filter(|t| (1..=most).contains(&blocks::len(t)));
            let status = blocks::board_status(&o.get("status").and_then(content)?)?;
            Some(BoardRow { title: text("title", 80)?, detail: text("detail", 200), status, version: text("version", 40).filter(|_| status == BoardStatus::Deployed), send: text("send", 120).filter(|_| status == BoardStatus::Ready) })
        };
        let rows = self.arr("rows")?.iter().map(row).collect::<Option<Vec<_>>>()?;
        let short = |k: &str, most: usize| self.s(k).filter(|t| blocks::len(t) <= most);
        (1..=12).contains(&rows.len()).then(|| Board { title: short("title", 80), rows, footer: short("footer", 160) })
    }

    pub fn chart(&self) -> Option<Chart> {
        let kind = match self.s("kind")?.as_str() {
            "bar" => ChartKind::Bar,
            "line" => ChartKind::Line,
            _ => return None,
        };
        let labels = self.arr("labels")?.iter().map(content).collect::<Option<Vec<_>>>()?;
        let one = |v: &Value| {
            let values: Vec<Option<f64>> = v.get("values")?.as_array()?.iter().map(double).collect();
            (values.len() == labels.len()).then(|| Series { name: v.get("name").and_then(content).unwrap_or_default(), values })
        };
        let series = self.arr("series")?.iter().map(one).collect::<Option<Vec<_>>>()?;
        if !(1..=6).contains(&series.len()) || !(1..=40).contains(&labels.len()) {
            return None;
        }
        let reference = match self.props.get("ref") {
            None | Some(Value::Null) => None,
            Some(Value::Object(o)) => Some((double(o.get("value")?)?, blocks::take(o.get("label").and_then(content).unwrap_or_default().trim(), 24))),
            Some(v) => Some((double(v)?, String::new())),
        };
        Some(Chart { kind, labels, series, unit: self.s("unit").unwrap_or_default(), stacked: self.b("stacked") && kind == ChartKind::Bar, reference })
    }

    pub fn table(&self) -> Option<Grid> {
        let words = |v: &[Value]| v.iter().map(content).collect::<Option<Vec<_>>>();
        let columns = words(self.arr("columns")?)?;
        let rows = self.arr("rows")?.iter().map(|r| words(r.as_array()?)).collect::<Option<Vec<_>>>()?;
        if !(1..=8).contains(&columns.len()) || rows.len() > 60 || rows.iter().any(|r| r.len() != columns.len()) {
            return None;
        }
        let right = (0..columns.len()).map(|c| !rows.is_empty() && rows.iter().all(|r| blocks::number(&r[c]).is_some())).collect();
        Some(Grid { columns, rows, right })
    }

    pub fn choices(&self) -> Option<Choices> {
        let options = self.arr("options")?.iter().map(content).collect::<Option<Vec<_>>>()?;
        let most = if self.b("multi") { 8 } else { 4 };
        let ok = (2..=most).contains(&options.len()) && options.iter().all(|o| (1..=60).contains(&blocks::len(o))) && blocks::unique(&options);
        ok.then(|| Choices { question: self.s("prompt"), options })
    }

    pub fn field(&self) -> Option<Field> {
        let kind = self.s("kind")?;
        let mut line = format!("{} | {} | {}", self.s("name")?, if kind == "slider" { "number" } else { &kind }, self.s("label")?.replace('|', "/"));
        if self.b("required") {
            line.push_str(" | required");
        }
        if let Some(o) = self.arr("options") {
            let words: Vec<String> = o.iter().map(|v| content(v).unwrap_or_default().replace(',', " ")).collect();
            line.push_str(&format!(" | options={}", words.join(", ")));
        }
        for k in ["min", "max", "step"] {
            if let Some(n) = self.n(k) {
                line.push_str(&format!(" | {k}={}", blocks::plain(n)));
            }
        }
        for k in ["default", "placeholder"] {
            if let Some(t) = self.s(k) {
                line.push_str(&format!(" | {k}={}", t.replace('|', "/")));
            }
        }
        let mut form = blocks::form("x", &line)?;
        (form.fields.len() == 1).then(|| form.fields.remove(0))
    }

    /// The fields of a `form` node, in order, as one form.
    pub fn form(&self) -> Option<Form> {
        let mut fields = Vec::new();
        self.walk(&mut |n| {
            if n.kind == "field" {
                fields.extend(n.field());
            }
        });
        (!fields.is_empty()).then(|| Form { title: self.s("title").unwrap_or_else(|| "Form".to_owned()), fields, submit: self.s("submit").unwrap_or_else(|| "Submit".to_owned()) })
    }
}

/// The tree, or `None` when nothing at all of it can be drawn.
pub fn parse(info: &str, src: &str) -> Option<Ui> {
    let body = src.trim();
    if body.is_empty() || blocks::len(body) > MAX_CHARS {
        return None;
    }
    if body.starts_with('<') {
        let tree = Tags { s: body, i: 0, depth: 0 }.root()?;
        return build(info, &tree, false).or_else(|| build(info, &tree, true));
    }
    let strict: Option<Value> = serde_json::from_str(body).ok();
    if let Some(ui) = strict.and_then(|t| build(info, &t, false)) {
        return Some(ui);
    }
    let tree = rich_json::parse(body)?;
    build(info, &tree, false).or_else(|| build(info, &tree, true).filter(|u| !u.root.kids.is_empty() || !u.root.tabs.is_empty()))
}

fn build(info: &str, tree: &Value, partial: bool) -> Option<Ui> {
    let root = Builder { partial, count: 0 }.node(tree, 1, false)??;
    let mut forms = 0;
    root.walk(&mut |n| forms += usize::from(n.kind == "form"));
    let title = info.trim();
    (forms <= 3).then(|| Ui { title: (!title.is_empty()).then(|| title.to_owned()), root, partial })
}

const CONTAINERS: &[&str] = &["stack", "grid", "card", "section", "tabs"];
const LEAVES: &[&str] = &["text", "stat", "meter", "notice", "tags", "pairs", "list", "sources", "image", "chart", "table", "timeline", "map", "weather", "audio", "device", "choices", "button", "form", "field", "board"];

struct Builder {
    /// Leave out a child that is wrong rather than refuse the whole tree.
    partial: bool,
    count: usize,
}

impl Builder {
    fn kids(&mut self, list: Option<&Value>, depth: usize, in_form: bool) -> Option<Vec<Node>> {
        let list = match list {
            None => return Some(Vec::new()),
            Some(v) => v.as_array()?,
        };
        if list.len() > MAX_KIDS {
            return None;
        }
        let mut out = Vec::new();
        for v in list {
            match self.node(v, depth + 1, in_form) {
                Some(n) => out.extend(n),
                None if self.partial => {}
                None => return None,
            }
        }
        Some(out)
    }

    /// The outer `None` is a node that breaks a rule, the inner one a node that draws nothing.
    fn node(&mut self, v: &Value, depth: usize, in_form: bool) -> Option<Option<Node>> {
        self.count += 1;
        if self.count > MAX_NODES || depth > MAX_DEPTH {
            return None;
        }
        let text = |t: &Value| Node::leaf("text", Map::from_iter([("text".to_owned(), t.clone())]));
        if v.is_string() {
            return Some(Some(text(v)));
        }
        let o = v.as_object()?;
        plain_colours(o)?;
        let kind = content(o.get("type")?)?;
        let kind = match kind.as_str() {
            "metric" => "stat",
            "gauge" | "progress" => "meter",
            k => k,
        };
        if !CONTAINERS.contains(&kind) && !LEAVES.contains(&kind) {
            return Some(o.get("text").map(text));
        }
        let mut n = Node::leaf(kind, o.clone());
        let has = |k: &str| o.get(k).and_then(content).is_some_and(|t| !t.is_empty());
        let items = |k: &str, least: usize, most: usize| o.get(k).and_then(Value::as_array).filter(|a| (least..=most).contains(&a.len()));
        let ok = match kind {
            "stack" | "grid" | "card" | "section" => {
                if kind == "section" && !has("title") {
                    return None;
                }
                n.kids = self.kids(o.get("children"), depth, in_form)?;
                true
            }
            "tabs" => {
                for tab in items("tabs", 2, 5)? {
                    let t = tab.as_object()?;
                    plain_colours(t)?;
                    let title = t.get("title").and_then(content).filter(|t| !t.is_empty())?;
                    let kids = self.kids(Some(t.get("children")?), depth, in_form)?;
                    n.tabs.push((title, kids));
                }
                true
            }
            "text" => has("text"),
            "stat" => has("label") && has("value"),
            "meter" => n.n("value").is_some(),
            "notice" => has("text") && n.level().is_some(),
            "tags" | "list" => items("items", 1, 40).is_some(),
            "pairs" => items("items", 1, 40)?.iter().all(|p| p.get("label").is_some() && p.get("value").is_some()),
            "sources" => items("items", 1, 8).is_some() && n.sources().is_some(),
            "image" => has("alt") && n.s("src").is_some_and(|s| s.starts_with("files/") && blocks::safe_path(&s).is_some() && blocks::is_picture(&s)),
            "chart" => n.chart().is_some(),
            "table" => n.table().is_some(),
            "timeline" => items("events", 2, 20).is_some() && n.timeline().is_some(),
            "board" => n.board().is_some(),
            "map" => n.map().is_some(),
            "weather" => n.weather().is_some(),
            "audio" => n.audio().is_some(),
            "device" => n.device().is_some(),
            "choices" => !in_form && n.choices().is_some(),
            "button" => has("label"),
            "form" => {
                if in_form {
                    return None;
                }
                n.kids = self.kids(o.get("children"), depth, true)?;
                !n.kids.is_empty() && n.kids.iter().all(|k| CONTAINERS.contains(&k.kind.as_str()) || ["field", "button", "text", "notice"].contains(&k.kind.as_str()))
            }
            "field" => in_form && n.field().is_some(),
            _ => false,
        };
        ok.then_some(Some(n))
    }
}

/// The app has its own colours: a layout may not bring any.
fn plain_colours(o: &Map<String, Value>) -> Option<()> {
    let colour = |v: &Value| v.as_str().and_then(|s| s.strip_prefix('#')).is_some_and(|h| (3..=8).contains(&h.len()) && h.bytes().all(|b| b.is_ascii_hexdigit()));
    (!o.iter().any(|(k, v)| k == "color" || k == "colour" || colour(v))).then_some(())
}

// ---- tags: the same tree, written `<card title="…">…</card>` ----

struct Tags<'a> {
    s: &'a str,
    i: usize,
    depth: usize,
}

fn entities(t: &str) -> String {
    t.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&amp;", "&")
}

impl Tags<'_> {
    fn root(mut self) -> Option<Value> {
        let v = self.element()?;
        self.ws();
        self.rest().is_empty().then_some(v)
    }
    fn rest(&self) -> &str {
        &self.s[self.i..]
    }
    fn ws(&mut self) {
        self.i += self.rest().len() - self.rest().trim_start().len();
    }
    fn eat(&mut self, t: &str) -> bool {
        let yes = self.rest().starts_with(t);
        self.i += if yes { t.len() } else { 0 };
        yes
    }
    fn name(&mut self, ok: impl Fn(u8) -> bool) -> Option<String> {
        let n = self.rest().bytes().take_while(|b| ok(*b)).count();
        let name = self.rest()[..n].to_owned();
        self.i += n;
        (n > 0).then_some(name)
    }
    fn element(&mut self) -> Option<Value> {
        self.depth += 1;
        if self.depth > 40 {
            return None;
        }
        self.ws();
        if !self.eat("<") {
            return None;
        }
        let name = self.name(|b| b.is_ascii_lowercase())?;
        let mut o = Map::from_iter([("type".to_owned(), Value::from(name.as_str()))]);
        loop {
            self.ws();
            if self.eat("/>") {
                self.depth -= 1;
                return Some(Value::Object(o));
            }
            if self.eat(">") {
                break;
            }
            let k = self.name(|b| b.is_ascii_alphabetic() || b == b'_')?;
            self.ws();
            if !self.eat("=") {
                o.insert(k, true.into());
                continue;
            }
            self.ws();
            if !self.eat("\"") {
                return None;
            }
            let end = self.rest().find('"')?;
            let raw = entities(&self.rest()[..end]);
            self.i += end + 1;
            let v = match k.as_str() {
                "items" | "options" | "labels" | "columns" => Value::from(raw.split('|').map(|t| t.trim().to_owned()).collect::<Vec<_>>()),
                "row" | "multi" | "collapsed" | "collapsible" | "ordered" | "stacked" | "required" | "sortable" => (raw == "true").into(),
                _ => raw.into(),
            };
            o.insert(k, v);
        }
        let (mut kids, mut text) = (Vec::new(), String::new());
        loop {
            if self.eat("</") {
                let end = self.rest().find('>')?;
                if self.rest()[..end].trim() != name {
                    return None;
                }
                self.i += end + 1;
                break;
            }
            let c = self.rest().chars().next()?;
            if c == '<' {
                kids.push(self.element()?);
            } else {
                text.push(c);
                self.i += c.len_utf8();
            }
        }
        let text = entities(&text).trim().to_owned();
        if !text.is_empty() && !o.contains_key("text") {
            o.insert("text".to_owned(), text.into());
        }
        if !kids.is_empty() {
            o.insert("children".to_owned(), kids.into());
        }
        self.depth -= 1;
        Some(Value::Object(o))
    }
}
