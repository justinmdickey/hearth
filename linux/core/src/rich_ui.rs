//! The `ui` block: a whole layout, written as JSON or as tags, checked as one tree. The same
//! rules as the phone's `Ui18.kt`: read as written, or with the usual slips mended; cut back
//! what is too long, too many or too deep ([`trim`]); then draw every part that is sound, with
//! its words in place of one that is not.

use serde_json::{Map, Value};

use crate::rich_blocks::{self as blocks, Audio, Board, BoardRow, BoardStatus, Chart, ChartKind, Choices, Device, Field, Form, MapCard, Series, Source, Timeline, Weather};
use crate::rich_json;
use crate::rich_pieces::{self as pieces, Obj, Vars};

/// The trimming pass and the limits, the same on the server and the phone.
#[path = "rich_trim.rs"]
pub mod trim;

const MAX_CHARS: usize = trim::CHARS;
const MAX_NODES: usize = trim::NODES;
const MAX_DEPTH: usize = trim::DEPTH;
const MAX_KIDS: usize = trim::CHILDREN;
/// A week of days and one to spare. More are folded into the last one before this is checked.
const MAX_TABS: usize = trim::TABS;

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
    /// Some of it could not be drawn as written: it is shown as its words, or left out.
    pub partial: bool,
    /// What could not be drawn and why, in words for the person.
    pub missing: Vec<String>,
}

/// What became of a `ui` block: the drawing, what was cut and which parts fell back to words,
/// each as `type:reason`.
#[derive(Clone, Debug, PartialEq)]
pub struct Reading {
    pub ui: Result<Ui, String>,
    pub trims: Vec<String>,
    pub broken: Vec<String>,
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
    pub fn arr(&self, k: &str) -> Option<&Vec<Value>> {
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
        self.chart_live(&Vars::new())
    }

    /// The chart, where a value of a series may be a formula over the block's values.
    pub fn chart_live(&self, vars: &Vars) -> Option<Chart> {
        let kind = match self.s("kind")?.as_str() {
            "bar" => ChartKind::Bar,
            "line" => ChartKind::Line,
            _ => return None,
        };
        let labels = self.arr("labels")?.iter().map(|l| content(l).map(|t| pieces::money_front(&t))).collect::<Option<Vec<_>>>()?;
        let one = |v: &Value| {
            // Written as words it is a formula, and one that cannot be worked out spoils the chart.
            let values = v.get("values")?.as_array()?.iter().map(|x| if x.is_string() { pieces::value(Some(x), vars).map(Some) } else { Some(double(x)) }).collect::<Option<Vec<Option<f64>>>>()?;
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
        self.table_live(&Vars::new())
    }

    /// The table. A cell may be an object (its words under `text`, with a mark beside them:
    /// [`Node::cells`]); words that follow a value are filled from `vars`.
    pub fn table_live(&self, vars: &Vars) -> Option<Grid> {
        let words = |v: &[Value]| v.iter().map(content).collect::<Option<Vec<_>>>();
        let cell = |c: &Value| match c.as_object() {
            Some(o) => Some(pieces::at(o, "text").filter(|t| !t.is_null()).and_then(content).unwrap_or_default()),
            None => content(c),
        };
        let columns = words(self.arr("columns")?)?;
        let rows = self.arr("rows")?.iter().map(|r| r.as_array()?.iter().map(|c| cell(c).map(|t| pieces::money_front(&pieces::fill(&t, vars)))).collect::<Option<Vec<_>>>()).collect::<Option<Vec<_>>>()?;
        if !(1..=8).contains(&columns.len()) || rows.len() > 60 || rows.iter().any(|r| r.len() != columns.len()) {
            return None;
        }
        let said: Vec<Vec<&str>> = rows.iter().map(|r| r.iter().map(String::as_str).collect()).collect();
        let right = crate::rich_table::rights(&said, columns.len(), &[]);
        Some(Grid { columns, rows, right })
    }

    /// The marks of a table's cells, row by row (`None`: a cell of words only). `None` when no cell carries one.
    pub fn cells(&self) -> Option<Vec<Vec<Option<Obj>>>> {
        let mark = |c: &Value| c.as_object().filter(|o| pieces::MARKS.iter().chain(&["tone"]).any(|k| o.contains_key(*k))).cloned();
        let rows: Vec<Vec<Option<Obj>>> = self.arr("rows")?.iter().map(|r| Some(r.as_array()?.iter().map(mark).collect())).collect::<Option<_>>()?;
        rows.iter().any(|r| r.iter().any(Option::is_some)).then_some(rows)
    }

    /// The items of a list or of pairs that are objects, in order (`None` where one is plain words).
    pub fn marks(&self) -> Vec<Option<Obj>> {
        self.arr("items").into_iter().flatten().map(|v| v.as_object().cloned()).collect()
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
    read(info, src).ok()
}

/// Why nothing of a layout can be drawn, as a sentence for the person.
pub fn problem(src: &str) -> String {
    let why = read("", src).err().unwrap_or_default();
    let mut c = why.chars();
    c.next().map(|f| f.to_uppercase().collect::<String>() + c.as_str()).unwrap_or_default()
}

fn read(info: &str, src: &str) -> Result<Ui, String> {
    reading(info, src).ui
}

/// [`parse`], with what was cut and what fell back to words (for the cases the three apps share).
pub fn reading(info: &str, src: &str) -> Reading {
    let no = |why: &str| Reading { ui: Err(why.to_owned()), trims: Vec::new(), broken: Vec::new() };
    let body = src.trim();
    if body.is_empty() {
        return no("there is nothing in it");
    }
    if blocks::len(body) > MAX_CHARS {
        return no("it is longer than 12,000 characters");
    }
    let tree = if body.starts_with('<') {
        match (Tags { s: body, i: 0, depth: 0 }).root() {
            Some(t) => t,
            None => return no("its tags do not close as they open"),
        }
    } else {
        match serde_json::from_str::<Value>(body).ok().or_else(|| rich_json::parse(body)) {
            Some(t) => t,
            None => return no("it is neither JSON nor tags"),
        }
    };
    if !tree.is_object() {
        return no("it is neither text nor an object");
    }
    // A formula's forgotten closing brace is put back first.
    let (trimmed, mut trims) = trim::trim(&pieces::braces(&tree));
    let written = info.trim();
    let title = trim::cut(written, trim::TITLE);
    if title != written {
        trims.insert(0, "layout:length".to_owned());
    }
    let Some(trimmed) = trimmed else {
        return Reading { ui: Err("nothing in it can be drawn".into()), trims, broken: Vec::new() };
    };
    // The block's values as first shown, for every formula in it.
    let mut b = Builder { count: 0, missing: Vec::new(), broken: Vec::new(), ctx: pieces::Ctx::of(&trimmed) };
    let ui = build(&title, &trimmed, &mut b);
    Reading { ui, trims, broken: b.broken }
}

fn build(title: &str, tree: &Value, b: &mut Builder) -> Result<Ui, String> {
    let root = b.node(tree, 1, false)?;
    let mut forms = 0;
    root.walk(&mut |n| forms += usize::from(n.kind == "form"));
    if forms > trim::FORMS {
        return Err("it has more than 3 forms".into());
    }
    Ok(Ui { title: (!title.is_empty()).then(|| title.to_owned()), root, partial: !b.broken.is_empty(), missing: std::mem::take(&mut b.missing) })
}

const CONTAINERS: &[&str] = &["stack", "grid", "card", "section", "tabs"];
const LEAVES: &[&str] = &[
    "text", "stat", "meter", "notice", "tags", "pairs", "list", "sources", "image", "chart", "table", "timeline", "map", "weather", "audio", "device", "choices", "button", "form", "field", "board", "slider", "pick", "toggle", "timer",
    "draw", "lanes",
];

struct Builder {
    count: usize,
    /// What could not be drawn and why, in words for the person.
    missing: Vec<String>,
    /// The same parts by type only, as `type:broken`.
    broken: Vec<String>,
    ctx: pieces::Ctx,
}

/// "3 cells", "1 cell".
fn some(n: usize, what: &str) -> String {
    format!("{n} {what}{}", if n == 1 { "" } else { "s" })
}

/// What a piece of this kind has to have.
fn needs(n: &Node) -> String {
    let arr = |k: &str| n.arr(k).map(Vec::as_slice).unwrap_or_default();
    match n.kind.as_str() {
        "text" => "it has no text",
        "stat" => "it needs a label and a value",
        "meter" => "its value is not a number",
        "notice" => "it needs a text, and a level: info, success, warning or error",
        "tags" | "list" => "it needs 1 to 40 items",
        "pairs" => "each of its items needs a label and a value",
        "sources" => "each source needs a title and one https address or file",
        "image" => "it needs a description and a picture among the chat's files",
        "chart" => {
            let labels = arr("labels").len();
            let kind = n.s("kind").unwrap_or_default();
            if !["bar", "line"].contains(&kind.as_str()) {
                return format!("only bar and line charts can be drawn, not “{kind}”");
            }
            for s in arr("series") {
                let values = s.get("values").and_then(Value::as_array).map_or(0, Vec::len);
                if values != labels {
                    return format!("“{}” has {}, and there are {}", s.get("name").and_then(content).unwrap_or_default(), some(values, "value"), some(labels, "label"));
                }
            }
            "it needs labels (up to 40) and series (up to 6)"
        }
        "table" => {
            let columns = arr("columns").len();
            for (i, r) in arr("rows").iter().enumerate() {
                let cells = r.as_array().map_or(0, Vec::len);
                if columns > 0 && cells != columns {
                    return format!("row {} has {}, and there are {}", i + 1, some(cells, "cell"), some(columns, "column"));
                }
            }
            "it needs 1 to 8 columns and up to 60 rows of plain cells"
        }
        "timeline" => "it needs 2 to 20 events, each with a time and a title",
        "board" => "it needs 1 to 12 rows, each with a title and a status: deployed, ready or next",
        "map" => "it needs a place, or from and to",
        "weather" => "its text could not be read as weather",
        "audio" => "it needs a title and a sound among the chat's files",
        "device" => "it needs the name of a device",
        "choices" => "it needs 2 to 4 different options (8 when several may be picked), and cannot be in a form",
        "button" => "it has no label",
        "form" => "it needs fields, and only fields, texts and buttons",
        "field" => "it needs a name, a label and a kind, and has to be in a form",
        "slider" => "it needs a name that a formula uses, and a lowest value below its highest",
        "pick" => "it needs a name that a formula uses, and 2 to 8 options",
        "toggle" => "it needs a label, and a name that a formula uses",
        "timer" => "it needs a length between 1 second and 24 hours",
        "draw" => "none of its shapes could be read",
        "lanes" => "it needs 2 to 31 labels, and rows whose items lie on them",
        _ => "something in it could not be read",
    }
    .to_owned()
}

type Read<T> = Result<T, String>;

impl Builder {
    /// The children in `v`, at most `most`. One that breaks a rule does not take the rest with
    /// it: it becomes its words, or is left out when it has none.
    fn kids(&mut self, v: Option<&Value>, depth: usize, in_form: bool, most: usize) -> Read<Vec<Node>> {
        let list = match v {
            None => return Ok(Vec::new()),
            Some(v) => v.as_array().ok_or("its children are not a list")?,
        };
        if list.len() > most {
            return Err(format!("it holds {} pieces, and {most} is the most", list.len()));
        }
        let mut out = Vec::new();
        for v in list {
            match self.node(v, depth + 1, in_form) {
                Ok(n) => out.push(n),
                Err(why) => {
                    let kind = trim::kind(v);
                    self.broken.push(format!("{kind}:broken"));
                    // The sentence is for the person and may name the piece as it was written; `broken` never does.
                    let written = v.get("type").and_then(Value::as_str).filter(|k| !k.is_empty() && k.len() <= 30).unwrap_or("a piece");
                    let mut c = written.chars();
                    let name = c.next().map(|f| f.to_uppercase().collect::<String>() + c.as_str()).unwrap_or_default();
                    match trim::fallback_node(v) {
                        Some(Value::Object(words)) => {
                            self.missing.push(format!("{name} shown as words: {why}"));
                            out.push(Node::leaf("text", words));
                        }
                        _ => self.missing.push(format!("{name} left out: {why}")),
                    }
                }
            }
        }
        if !list.is_empty() && out.is_empty() {
            return Err(self.missing.last().cloned().unwrap_or_else(|| "nothing in it can be drawn".into()));
        }
        Ok(out)
    }

    fn tabs(&mut self, o: &Map<String, Value>, depth: usize, in_form: bool) -> Read<Vec<(String, Vec<Node>)>> {
        let list = o.get("tabs").and_then(Value::as_array).filter(|t| !t.is_empty()).ok_or("there are no tabs in it")?;
        if list.len() > MAX_TABS {
            return Err(format!("there are {} of them, and {MAX_TABS} is the most", list.len()));
        }
        if list.len() < 2 {
            return Err("there is only one tab".into());
        }
        let mut out = Vec::new();
        for (i, tab) in list.iter().enumerate() {
            let t = tab.as_object().ok_or_else(|| format!("tab {} could not be read", i + 1))?;
            plain_colours(t)?;
            let title = ["title", "label", "name"].iter().find_map(|k| t.get(*k).and_then(content).filter(|t| !t.is_empty())).ok_or_else(|| format!("tab {} has no title", i + 1))?;
            let inner = t.get("children").or_else(|| t.get("content")).ok_or_else(|| format!("the tab “{title}” has nothing in it"))?;
            // One thing alone needs no list.
            let one = (inner.is_string() || inner.is_object()).then(|| Value::Array(vec![inner.clone()]));
            out.push((title, self.kids(Some(one.as_ref().unwrap_or(inner)), depth, in_form, MAX_KIDS)?));
        }
        Ok(out)
    }

    /// A cell of a table that is more than words: its words are short, its mark is sound, and it has one of the two.
    fn cell(&self, c: &Value) -> bool {
        let Some(o) = c.as_object() else { return pieces::formulas(Some(c), &self.ctx).is_ok() };
        let words = pieces::at(o, "text").filter(|t| !t.is_null());
        let short = words.is_none_or(|t| t.as_str().is_some_and(|t| (1..=80).contains(&t.trim().encode_utf16().count())));
        short && pieces::mark(o, &self.ctx).is_ok() && (o.contains_key("text") || pieces::MARKS.iter().any(|k| o.contains_key(*k)))
    }

    /// `Err` is a node that breaks a rule.
    fn node(&mut self, v: &Value, depth: usize, in_form: bool) -> Read<Node> {
        self.count += 1;
        if self.count > MAX_NODES {
            return Err(format!("the layout has more than {MAX_NODES} pieces"));
        }
        // Words may lie one level below the last: that is where a part that lay too deep ends up.
        let words = v.is_string() || v.get("type").and_then(Value::as_str) == Some("text");
        if depth > MAX_DEPTH && !(words && depth == MAX_DEPTH + 1) {
            return Err(format!("it lies deeper than {MAX_DEPTH} levels"));
        }
        if v.is_string() {
            return Ok(Node::leaf("text", Map::from_iter([("text".to_owned(), v.clone())])));
        }
        let written = v.as_object().ok_or("it is neither text nor an object")?;
        plain_colours(written)?;
        // Other spellings of the newer parts, under their own names.
        let normal = pieces::norm_part(written);
        let o = &normal;
        let kind = o.get("type").and_then(content).ok_or("it does not say what it is")?;
        let kind = match kind.as_str() {
            "metric" => "stat",
            "gauge" | "progress" => "meter",
            k => k,
        };
        if !CONTAINERS.contains(&kind) && !LEAVES.contains(&kind) {
            return Err("this app does not know it".into());
        }
        let mut n = Node::leaf(kind, o.clone());
        let has = |k: &str| o.get(k).and_then(content).is_some_and(|t| !t.is_empty());
        let formulas = |k: &str| pieces::formulas(o.get(k), &self.ctx).is_ok();
        let items = |k: &str, least: usize, most: usize| o.get(k).and_then(Value::as_array).filter(|a| (least..=most).contains(&a.len()));
        let ok = match kind {
            "stack" | "grid" | "card" | "section" => {
                if kind == "section" && !has("title") {
                    return Err("it has no title".into());
                }
                n.kids = self.kids(o.get("children"), depth, in_form, MAX_KIDS)?;
                true
            }
            "tabs" => {
                n.tabs = self.tabs(o, depth, in_form)?;
                true
            }
            "slider" | "pick" | "toggle" | "timer" | "draw" | "lanes" => match pieces::check(kind, o, &self.ctx, &mut self.broken) {
                Ok(Some(props)) => {
                    n.props = props;
                    true
                }
                _ => false,
            },
            "text" => has("text") && formulas("text"),
            "stat" => has("label") && has("value") && pieces::name(o, false, &self.ctx).is_ok() && formulas("value"),
            "meter" => pieces::name(o, false, &self.ctx).is_ok() && o.contains_key("value") && (n.n("value").is_some() || pieces::value(pieces::at(o, "value"), &self.ctx.vars).is_some()),
            "notice" => has("text") && n.level().is_some() && formulas("text"),
            "tags" => items("items", 1, 40).is_some(),
            "list" => items("items", 1, 40).is_some_and(|a| a.iter().all(|i| i.as_object().is_none_or(|i| pieces::mark(i, &self.ctx).is_ok()))),
            "pairs" => items("items", 1, 40)
                .is_some_and(|a| a.iter().all(|p| p.as_object().is_some_and(|p| p.contains_key("label") && p.contains_key("value") && pieces::mark(p, &self.ctx).is_ok() && pieces::formulas(pieces::at(p, "value"), &self.ctx).is_ok()))),
            "sources" => items("items", 1, 8).is_some() && n.sources().is_some(),
            "image" => has("alt") && n.s("src").is_some_and(|s| s.starts_with("files/") && blocks::safe_path(&s).is_some() && blocks::is_picture(&s)),
            "chart" => n.chart_live(&self.ctx.vars).is_some(),
            "table" => n.table().is_some() && n.arr("rows").into_iter().flatten().flat_map(|r| r.as_array().into_iter().flatten()).all(|c| self.cell(c)),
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
                    return Err("a form cannot be in a form".into());
                }
                n.kids = self.kids(o.get("children"), depth, true, trim::FORM_CHILDREN)?;
                let mut fields = 0;
                n.kids.iter().for_each(|k| k.walk(&mut |x| fields += usize::from(x.kind == "field")));
                fields > 0 && n.kids.iter().all(|k| CONTAINERS.contains(&k.kind.as_str()) || ["field", "button", "text", "notice"].contains(&k.kind.as_str()))
            }
            "field" => in_form && n.field().is_some(),
            _ => false,
        };
        if ok {
            Ok(n)
        } else {
            Err(needs(&n))
        }
    }
}

/// The app has its own colours: a layout may not bring any.
fn plain_colours(o: &Map<String, Value>) -> Result<(), String> {
    let colour = |v: &Value| v.as_str().and_then(|s| s.strip_prefix('#')).is_some_and(|h| (3..=8).contains(&h.len()) && h.bytes().all(|b| b.is_ascii_hexdigit()));
    if o.iter().any(|(k, v)| k == "color" || k == "colour" || colour(v)) {
        return Err("it asks for a color of its own".into());
    }
    Ok(())
}

// ---- tags: the same tree, written `<card title="…">…</card>` ----

struct Tags<'a> {
    s: &'a str,
    i: usize,
    depth: usize,
}

fn entities(t: &str) -> String {
    t.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
}

fn split(t: &str) -> Vec<Value> {
    t.split('|').map(|t| t.trim().into()).collect()
}

/// What an element holds, in order.
enum Held {
    Words(String),
    Element(Map<String, Value>),
}

impl Tags<'_> {
    /// One element, or several side by side as a stack.
    fn root(mut self) -> Option<Value> {
        let mut all = Vec::new();
        loop {
            self.space();
            if self.rest().is_empty() {
                break;
            }
            all.push(Value::Object(self.element()?));
        }
        match all.len() {
            0 => None,
            1 => all.pop(),
            _ => Some(Value::Object(Map::from_iter([("type".to_owned(), "stack".into()), ("children".to_owned(), all.into())]))),
        }
    }
    fn rest(&self) -> &str {
        &self.s[self.i..]
    }
    fn ws(&mut self) {
        self.i += self.rest().len() - self.rest().trim_start().len();
    }
    /// Blanks and comments.
    fn space(&mut self) {
        self.ws();
        while self.rest().starts_with("<!--") {
            self.i += self.rest().find("-->").map_or(self.rest().len(), |e| e + 3);
            self.ws();
        }
    }
    fn eat(&mut self, t: &str) -> bool {
        let yes = self.rest().starts_with(t);
        self.i += if yes { t.len() } else { 0 };
        yes
    }
    fn name(&mut self) -> Option<String> {
        let n = self.rest().bytes().take_while(|b| b.is_ascii_alphanumeric() || *b == b'_' || *b == b'-').count();
        let name = self.rest()[..n].to_owned();
        self.i += n;
        (n > 0).then_some(name)
    }
    fn element(&mut self) -> Option<Map<String, Value>> {
        self.depth += 1;
        if self.depth > 40 || !self.eat("<") {
            return None;
        }
        let name = self.name()?;
        let mut o = Map::from_iter([("type".to_owned(), Value::from(name.as_str()))]);
        loop {
            self.ws();
            if self.eat("/>") {
                self.depth -= 1;
                return Some(shape(&name, o, Vec::new()));
            }
            if self.eat(">") {
                break;
            }
            let k = self.name()?;
            self.ws();
            if !self.eat("=") {
                o.insert(k, true.into());
                continue;
            }
            self.ws();
            let quote = self.rest().chars().next().filter(|c| ['"', '\''].contains(c))?;
            self.i += 1;
            let end = self.rest().find(quote)?;
            let raw = entities(&self.rest()[..end]);
            self.i += end + 1;
            let v = match k.as_str() {
                "items" | "options" | "labels" | "columns" | "cols" => split(&raw).into(),
                "row" | "multi" | "collapsed" | "collapsible" | "ordered" | "stacked" | "required" | "sortable" | "submit" if ["", "true", "false"].contains(&raw.as_str()) => (raw != "false").into(),
                _ => raw.into(),
            };
            o.insert(if k == "cols" { "columns".to_owned() } else { k }, v);
        }
        let mut held = Vec::new();
        let mut words = String::new();
        loop {
            if self.rest().starts_with("<!--") {
                self.space();
                continue;
            }
            if self.rest().starts_with('<') && !words.trim().is_empty() {
                held.push(Held::Words(entities(&words).trim().to_owned()));
            }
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
                words.clear();
                held.push(Held::Element(self.element()?));
            } else {
                words.push(c);
                self.i += c.len_utf8();
            }
        }
        self.depth -= 1;
        Some(shape(&name, o, held))
    }
}

/// An element as the node that JSON would have: its elements become the lists that kind has.
fn shape(name: &str, mut o: Map<String, Value>, held: Vec<Held>) -> Map<String, Value> {
    let words = held.iter().filter_map(|h| if let Held::Words(w) = h { Some(w.as_str()) } else { None }).collect::<Vec<_>>().join(" ");
    let named = |n: &str| -> Vec<&Map<String, Value>> { held.iter().filter_map(|h| if let Held::Element(e) = h { (e["type"] == n).then_some(e) } else { None }).collect() };
    // An attribute, or the words between the tags.
    let either = |e: &Map<String, Value>, k: &str| e.get(k).or_else(|| e.get("text")).cloned().unwrap_or_default();
    let of = |e: &Map<String, Value>, with: &[(&str, Value)]| {
        let mut e = e.clone();
        ["type", "text"].iter().for_each(|k| drop(e.remove(*k)));
        with.iter().filter(|w| !w.1.is_null()).for_each(|(k, v)| drop(e.insert((*k).to_owned(), v.clone())));
        Value::Object(e)
    };
    let list = |n: &str, one: &dyn Fn(&Map<String, Value>) -> Value| Value::Array(named(n).into_iter().map(one).collect());
    let inside = match name {
        "list" if !o.contains_key("items") => Some(("items", list("item", &|e| if e.contains_key("detail") { of(e, &[("text", either(e, "text"))]) } else { either(e, "text") }))),
        "sources" => Some(("items", list("source", &|e| of(e, &[("title", either(e, "title"))])))),
        "pairs" => {
            if let Some(t) = named("total").first() {
                o.insert("total".to_owned(), of(t, &[("value", either(t, "value"))]));
            }
            Some(("items", list("pair", &|e| of(e, &[("value", either(e, "value"))]))))
        }
        "timeline" => Some(("events", list("event", &|e| of(e, &[("title", either(e, "title"))])))),
        "table" => Some(("rows", list("row", &|e| split(e.get("text").and_then(Value::as_str).unwrap_or_default()).into()))),
        "chart" => {
            let number = |t: &str| t.replace(',', "").parse::<f64>().map_or(Value::Null, Value::from);
            Some(("series", list("series", &|e| of(e, &[("values", e.get("values").and_then(Value::as_str).unwrap_or_default().split('|').map(|t| number(t.trim())).collect::<Vec<_>>().into())]))))
        }
        "board" => Some(("rows", list("row", &|e| of(e, &[("title", either(e, "title"))])))),
        "tabs" => Some(("tabs", list("tab", &|e| of(e, &[])))),
        "tags" if !o.contains_key("items") && !words.is_empty() => Some(("items", split(&words).into())),
        "weather" if !o.contains_key("body") => Some(("body", words.lines().map(str::trim).filter(|l| !l.is_empty()).collect::<Vec<_>>().join("\n").into())),
        "stack" | "grid" | "card" | "section" | "form" | "tab" => {
            let all: Vec<Value> = held
                .iter()
                .map(|h| match h {
                    Held::Words(w) => w.as_str().into(),
                    Held::Element(e) => Value::Object(e.clone()),
                })
                .collect();
            (!all.is_empty()).then(|| ("children", all.into()))
        }
        _ => None,
    };
    match inside {
        // Written as an attribute it stays, unless there are elements for it.
        Some((k, v)) if !(o.contains_key(k) && v.as_array().is_some_and(Vec::is_empty)) => drop(o.insert(k.to_owned(), v)),
        Some(_) => {}
        None if !words.is_empty() && !o.contains_key("text") => drop(o.insert("text".to_owned(), words.into())),
        None => {}
    }
    o
}
