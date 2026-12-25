//! What a person gets when they copy from an answer: the rules for a selection that runs over
//! many pieces of text, and a whole answer as text. The window only says which pieces there are,
//! in reading order, and draws the highlight.

use std::ops::Range;

use serde_json::Value;

use crate::rich::{self, unmarked, Block, Table};
use crate::rich_blocks::{self as blocks, BoardStatus, Chart, FieldKind, MapCard, Weather};
use crate::rich_ui::Node;
use crate::{markdown::MdBlock, rich_calc, rich_tex};

// ---- a selection over many pieces ----

/// A place in the text: a piece, and how many bytes into it.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub struct Spot {
    pub piece: usize,
    pub at: usize,
}

/// What parts a piece from the one before it.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub enum Gap {
    Word,
    Comma,
    /// A label and its value.
    Pair,
    Cell,
    #[default]
    Line,
    Block,
}

impl Gap {
    fn text(self) -> &'static str {
        match self {
            Gap::Word => " ",
            Gap::Comma => ", ",
            Gap::Pair => ": ",
            Gap::Cell => "\t",
            Gap::Line => "\n",
            Gap::Block => "\n\n",
        }
    }
}

/// The part of each piece between two places, whichever comes first. A piece only touched at its
/// edge is left out; an empty one in between is kept (an empty cell of a table).
pub fn cover(lens: &[usize], a: Spot, b: Spot) -> Vec<(usize, Range<usize>)> {
    let (a, b) = (a.min(b), a.max(b));
    let Some(last) = lens.len().checked_sub(1) else { return Vec::new() };
    let mut out: Vec<(usize, Range<usize>)> = (a.piece..=b.piece.min(last))
        .map(|p| {
            let to = if p == b.piece { b.at.min(lens[p]) } else { lens[p] };
            (p, if p == a.piece { a.at.min(to) } else { 0 }..to)
        })
        .collect();
    while out.first().is_some_and(|(_, r)| r.is_empty()) {
        out.remove(0);
    }
    while out.last().is_some_and(|(_, r)| r.is_empty()) {
        out.pop();
    }
    out
}

/// A piece as it is copied.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Piece {
    pub text: String,
    /// "•" or "2.", when it is a line of a list, and how deep the list lies in others.
    pub mark: Option<(String, usize)>,
    /// True when the piece is taken from its first letter.
    pub from_start: bool,
    pub gap: Gap,
}

/// The pieces as one text.
pub fn join(pieces: &[Piece]) -> String {
    let mut out = String::new();
    for (i, p) in pieces.iter().enumerate() {
        if i > 0 {
            out.push_str(p.gap.text());
        }
        // A few words out of one line are just words.
        if let Some((mark, depth)) = p.mark.as_ref().filter(|_| p.from_start && pieces.len() > 1) {
            out.push_str(&"  ".repeat(*depth));
            out.push_str(if mark == "•" { "-" } else { mark });
            out.push(' ');
        }
        out.push_str(&p.text);
    }
    out
}

/// The links in a label's markup: where their words are in its text, and the address.
pub fn links(markup: &str) -> Vec<(Range<usize>, String)> {
    let (mut out, mut from, mut rest, mut url) = (Vec::new(), 0, markup, None::<(usize, String)>);
    while let Some(open) = rest.find('<') {
        from += unmarked(&rest[..open]).len();
        let Some(end) = rest[open..].find('>') else { break };
        let tag = &rest[open + 1..open + end];
        if let Some(a) = tag.strip_prefix("a href=\"") {
            url = Some((from, unmarked(a.split('"').next().unwrap_or(""))));
        } else if tag == "/a" {
            out.extend(url.take().map(|(at, u)| (at..from, u)));
        }
        rest = &rest[open + end + 1..];
    }
    out
}

/// Part of a text. A link whose words are all in it brings its address, unless they say it.
pub fn taken(text: &str, links: &[(Range<usize>, String)], part: Range<usize>) -> String {
    let (from, to) = (floor(text, part.start), floor(text, part.end));
    let (mut out, mut at) = (String::new(), from);
    for (words, url) in links.iter().filter(|(w, _)| w.start >= from && w.end <= to && !w.is_empty()) {
        out.push_str(&text[at..words.end]);
        at = words.end;
        let plain = |s: &str| ["https://", "http://", "mailto:"].iter().fold(s, |s, p| s.strip_prefix(p).unwrap_or(s)).trim_end_matches('/').to_owned();
        if plain(&text[words.clone()]) != plain(url) {
            out.push_str(&format!(" ({})", url.strip_prefix("mailto:").unwrap_or(url)));
        }
    }
    out + &text[at..to]
}

/// The nearest place at or before `at` where a letter starts.
pub fn floor(text: &str, at: usize) -> usize {
    let at = at.min(text.len());
    (0..=at).rev().find(|i| text.is_char_boundary(*i)).unwrap_or(0)
}

/// What a double press takes: the word at a place, or the gap or the sign between words.
pub fn word_at(text: &str, at: usize) -> Range<usize> {
    let kind = |c: char| match c {
        c if c.is_alphanumeric() || c == '_' || c == '\'' || c == '’' => 0,
        c if c.is_whitespace() => 1,
        _ => 2,
    };
    let at = floor(text, at);
    // After the last letter counts as on it.
    let Some((at, here)) = text[at..].chars().next().map(|c| (at, c)).or_else(|| text.char_indices().next_back()) else { return 0..0 };
    let k = kind(here);
    if k == 2 {
        return at..at + here.len_utf8();
    }
    let from = text[..at].char_indices().rev().take_while(|(_, c)| kind(*c) == k).last().map_or(at, |(i, _)| i);
    let to = text[at..].char_indices().find(|(_, c)| kind(*c) != k).map_or(text.len(), |(i, _)| at + i);
    from..to
}

/// The line of code at a place.
pub fn line_at(text: &str, at: usize) -> Range<usize> {
    let at = floor(text, at);
    text[..at].rfind('\n').map_or(0, |i| i + 1)..text[at..].find('\n').map_or(text.len(), |i| at + i)
}

// ---- a chart ----

/// A chart as the rows of a table: a heading, then a row per label.
pub fn chart_rows(c: &Chart) -> Vec<Vec<String>> {
    let unit = |n: &str| if c.unit.is_empty() { n.to_owned() } else { format!("{n} ({})", c.unit).trim_start().to_owned() };
    let head = std::iter::once(String::new()).chain(c.series.iter().map(|s| unit(&s.name))).collect();
    let row = |(i, l): (usize, &String)| std::iter::once(l.clone()).chain(c.series.iter().map(|s| s.values.get(i).copied().flatten().map(rich_calc::format).unwrap_or_default())).collect();
    std::iter::once(head).chain(c.labels.iter().enumerate().map(row)).collect()
}

/// Rows with tabs, as a sheet takes them.
pub fn tabbed(rows: &[Vec<String>]) -> String {
    rows.iter().map(|r| r.join("\t")).collect::<Vec<_>>().join("\n")
}

// ---- a whole answer ----

/// An answer as a person would paste it: its text as it was written, and each of the blocks
/// that are drawn as words. What is folded on the screen is in it.
pub fn answer(src: &str) -> String {
    let lines: Vec<&str> = src.lines().collect();
    let (mut out, mut i): (Vec<String>, usize) = (Vec::new(), 0);
    while i < lines.len() {
        let t = lines[i].trim();
        if let Some(f) = rich::fence(t) {
            let end = (i + 1..lines.len()).find(|&j| f.closes(lines[j]));
            let whole = &lines[i..end.map_or(lines.len(), |e| e + 1)];
            i += whole.len();
            if end.is_none() || !f.is_ours() {
                out.extend(whole.iter().map(|l| (*l).to_owned()));
                continue;
            }
            // The text inside a section is an answer of its own.
            let name = t.trim_start_matches(f.mark).trim();
            let section = name.split_once(' ').map_or((name, ""), |(a, b)| (a, b.trim()));
            let details = section.0.eq_ignore_ascii_case("details").then(|| blocks::details(section.1, &whole[1..whole.len() - 1].join("\n"))).flatten();
            match (details, rich::parse(&whole.join("\n")).first()) {
                (Some((title, body)), _) => out.push(under(&title, &answer(&body))),
                (None, Some(b)) => out.push(block(b)),
                (None, None) => {}
            }
            continue;
        }
        if t.starts_with("> [!") {
            let n = lines[i..].iter().take_while(|l| l.trim().starts_with('>')).count();
            let quote = &lines[i..i + n];
            if let Some(Block::Callout(kind, _)) = rich::parse(&quote.join("\n")).first() {
                let words = |l: &&str| l.trim()[1..].trim().to_owned();
                let first = words(&quote[0]).split_once(']').map(|r| r.1.trim().to_owned()).unwrap_or_default();
                let all: Vec<String> = std::iter::once(first).chain(quote[1..].iter().map(words)).filter(|l| !l.is_empty()).collect();
                out.push(under(kind.label(), &all.join("\n")));
                i += n;
                continue;
            }
        }
        out.push(lines[i].to_owned());
        i += 1;
    }
    out.join("\n").trim().to_owned()
}

fn under(title: &str, body: &str) -> String {
    lines([Some(title.to_owned()), Some(body.to_owned())])
}

/// Those that say something, one below the other.
fn lines(all: impl IntoIterator<Item = Option<String>>) -> String {
    all.into_iter().flatten().filter(|l| !l.trim().is_empty()).collect::<Vec<_>>().join("\n")
}

fn fenced(name: &str, text: &str) -> String {
    let mut marks = "```".to_owned();
    while text.contains(&marks) {
        marks.push('`');
    }
    format!("{marks}{name}\n{text}\n{marks}")
}

fn table(rows: &[Vec<String>]) -> String {
    let line = |r: &Vec<String>| format!("| {} |", r.iter().map(|c| c.replace('|', "\\|")).collect::<Vec<_>>().join(" | "));
    let mut out: Vec<String> = rows.iter().map(line).collect();
    if let Some(head) = rows.first() {
        out.insert(1, format!("|{}", "---|".repeat(head.len())));
    }
    out.join("\n")
}

fn table_of(t: &Table) -> String {
    let row = |r: &Vec<rich::Cell>| r.iter().map(|c| c.text.clone()).collect();
    table(&std::iter::once(&t.head).chain(&t.rows).map(row).collect::<Vec<_>>())
}

fn md(b: &MdBlock) -> String {
    let words = |m: &str| taken(&unmarked(m), &links(m), 0..usize::MAX);
    match b {
        MdBlock::Para(m) => words(m),
        MdBlock::Heading(n, m) => format!("{} {}", "#".repeat(usize::from(*n)), words(m)),
        MdBlock::Code { lang, text } => fenced(lang, text),
        MdBlock::List { start, items } => {
            let line = |(i, m): (usize, &String)| {
                let deep = m.len() - m.trim_start_matches('\t').len();
                format!("{}{} {}", "  ".repeat(deep), start.map_or("-".to_owned(), |n| format!("{}.", n + i as u64)), words(&m[deep..]))
            };
            items.iter().enumerate().map(line).collect::<Vec<_>>().join("\n")
        }
        MdBlock::Table { head, rows } => table(&std::iter::once(head).chain(rows).map(|r| r.iter().map(|c| words(c)).collect()).collect::<Vec<_>>()),
        MdBlock::Quote(m) => words(m).lines().map(|l| format!("> {l}")).collect::<Vec<_>>().join("\n"),
        MdBlock::Rule => "---".to_owned(),
    }
}

/// One block as words. Every kind has its line here: a new one does not build without it.
fn block(b: &Block) -> String {
    match b {
        Block::Md(b) => md(b),
        Block::Table(t) => table_of(t),
        Block::Checklist { items, .. } => items.iter().map(|(m, on)| format!("- [{}] {}", if *on { "x" } else { " " }, unmarked(m))).collect::<Vec<_>>().join("\n"),
        Block::Callout(kind, m) => under(kind.label(), &unmarked(m)),
        Block::Math(tex) => rich_tex::line(tex),
        Block::Mermaid(source) => fenced("mermaid", source),
        Block::Picture { alt, path } => if alt.is_empty() { path } else { alt }.clone(),
        Block::File { name, .. } => name.clone(),
        Block::Chart(c) => chart(c),
        Block::Card(rows) => pairs(rows.iter().map(|(k, v)| (k.as_str(), v.as_str()))),
        Block::Calc(c) => {
            let start: Vec<f64> = c.inputs.iter().map(|i| i.start).collect();
            let inputs = c.inputs.iter().map(|i| Some(format!("{}: {}", i.name, blocks::plain(i.start))));
            lines(inputs.chain(c.results(&start).into_iter().map(Some)))
        }
        Block::Artifact { title, .. } => title.clone(),
        Block::Choices { block, .. } => choices(block),
        Block::Form { block, .. } => form(block),
        Block::Map(m) => map(m),
        Block::Weather(w) => weather(w),
        Block::Audio(a) => a.title.clone(),
        Block::Device(d) => d.name.clone().unwrap_or_else(|| d.entity.clone()),
        Block::Details { summary, body } => under(summary, &body.iter().map(block).collect::<Vec<_>>().join("\n\n")),
        Block::Diff(d) => lines([d.title.clone(), Some(fenced("diff", &d.lines.iter().map(|l| l.1.as_str()).collect::<Vec<_>>().join("\n")))]),
        Block::Timeline(t) => timeline(t),
        Block::Compare(c) => {
            let head = vec![String::new(), c.sides[0].clone(), c.sides[1].clone()];
            let rows: Vec<Vec<String>> = std::iter::once(head).chain(c.rows.iter().map(|r| r.to_vec())).collect();
            // A table needs a line of its own above and below it.
            [c.title.clone(), Some(table(&rows)), c.pick.map(|p| format!("Pick: {}", c.sides[p]))].into_iter().flatten().collect::<Vec<_>>().join("\n\n")
        }
        Block::Sources(s) => sources(s),
        Block::Steps { block, .. } => {
            let step = |(i, (t, d)): (usize, &(String, Option<String>))| Some(format!("{}. {t}{}", i + 1, d.as_ref().map(|d| format!("\n   {d}")).unwrap_or_default()));
            lines(std::iter::once(block.title.clone()).chain(block.steps.iter().enumerate().map(step)))
        }
        Block::Gauge(g) => {
            let limit = g.threshold.map(|t| format!("Limit: {}{}", blocks::plain(t), g.unit));
            lines([g.title.clone(), Some(format!("{}: {}{} of {}{}", g.label, blocks::plain(g.value), g.unit, blocks::plain(g.max), g.unit)), limit, g.note.clone()])
        }
        Block::Board(b) => board(b),
        Block::Ui { block, .. } => {
            let body = node(&block.root);
            block.title.clone().map_or(body.clone(), |t| under(&t, &body))
        }
        Block::UiFailed(source) => fenced("", source),
    }
}

fn pairs<'a>(all: impl Iterator<Item = (&'a str, &'a str)>) -> String {
    lines(all.map(|(k, v)| Some(format!("{k}: {v}"))))
}

fn chart(c: &Chart) -> String {
    let reference = c.reference.as_ref().map(|(v, l)| format!("{}: {}", if l.is_empty() { "Reference" } else { l }, blocks::with_unit(*v, &c.unit)));
    [Some(table(&chart_rows(c))), reference].into_iter().flatten().collect::<Vec<_>>().join("\n\n")
}

fn choices(c: &blocks::Choices) -> String {
    lines(std::iter::once(c.question.clone()).chain(c.options.iter().map(|o| Some(format!("- {o}")))))
}

fn form(f: &blocks::Form) -> String {
    let field = |f: &blocks::Field| {
        let options = matches!(f.kind, FieldKind::Choice | FieldKind::Multi).then(|| f.options.join(", ")).filter(|_| f.default.is_none());
        Some(format!("- {}{}", f.label, f.default.clone().or(options).map(|v| format!(": {v}")).unwrap_or_default()))
    };
    lines(std::iter::once(Some(f.title.clone())).chain(f.fields.iter().map(field)))
}

fn map(m: &MapCard) -> String {
    let (first, second, note) = match m {
        MapCard::Place { place, address, note, .. } => (place.clone(), address.clone(), note),
        MapCard::Route { from, to, distance, duration, note, .. } => (format!("{from} → {to}"), Some([distance, duration].into_iter().flatten().cloned().collect::<Vec<_>>().join(" · ")), note),
    };
    lines([Some(first), second, note.clone(), Some(blocks::map_url(m))])
}

fn weather(w: &Weather) -> String {
    let words = |s: &str| s.replace('-', " ");
    let deg = |v: f64| format!("{}°", blocks::plain(v));
    let wind = if w.metric { "km/h" } else { "mph" };
    let now = w.now.as_ref().map(|n| {
        let more = [n.feels.map(|v| format!("feels {}", deg(v))), n.wind.map(|v| format!("wind {} {wind}", blocks::plain(v))), n.humidity.map(|v| format!("humidity {}%", blocks::plain(v)))];
        std::iter::once(format!("Now {}, {}", deg(n.temp), words(&n.cond))).chain(more.into_iter().flatten()).collect::<Vec<_>>().join(", ")
    });
    let hour = |h: &blocks::WeatherHour| {
        let time = h.time.rsplit('T').next().unwrap_or(&h.time);
        let time = blocks::time(time.get(..5).unwrap_or(time)).map_or_else(|| time.to_owned(), |(h, m)| format!("{}:{m:02} {}", if h % 12 == 0 { 12 } else { h % 12 }, if h < 12 { "AM" } else { "PM" }));
        Some(format!("{time}: {}, {}{}", deg(h.temp), words(&h.cond), h.rain.map(|r| format!(", {}%", blocks::plain(r))).unwrap_or_default()))
    };
    let day = |d: &blocks::WeatherDay| Some(format!("{}: {} to {}, {}{}", d.date, deg(d.min), deg(d.max), words(&d.cond), d.amount.map(|a| format!(", {} {}", blocks::plain(a), if w.metric { "mm" } else { "in" })).unwrap_or_default()));
    lines([Some(w.place.clone()), now].into_iter().chain(w.hours.iter().map(hour)).chain(w.days.iter().map(day)))
}

fn timeline(t: &blocks::Timeline) -> String {
    let event = |e: &blocks::Event| Some(format!("- {}: {}{}", e.when, e.title, e.detail.as_ref().map(|d| format!(" ({d})")).unwrap_or_default()));
    lines(std::iter::once(t.title.clone()).chain(t.events.iter().map(event)))
}

fn sources(all: &[blocks::Source]) -> String {
    let line = |(i, s): (usize, &blocks::Source)| {
        let at = if s.is_file() { s.target.rsplit('/').next().unwrap_or("") } else { &s.target };
        Some(format!("{}. {} ({at}){}", i + 1, s.title, s.note.as_ref().map(|n| format!(", {n}")).unwrap_or_default()))
    };
    lines(std::iter::once(Some("Sources".to_owned())).chain(all.iter().enumerate().map(line)))
}

fn board(b: &blocks::Board) -> String {
    let mut all = vec![b.title.clone()];
    for (status, name) in [(BoardStatus::Deployed, "Deployed"), (BoardStatus::Ready, "Ready, not deployed"), (BoardStatus::Next, "Next")] {
        let rows: Vec<_> = b.rows.iter().filter(|r| r.status == status).collect();
        if !rows.is_empty() {
            all.push(Some(name.to_owned()));
        }
        all.extend(rows.iter().map(|r| Some(format!("- {}{}{}", r.title, r.version.as_ref().map(|v| format!(" v{v}")).unwrap_or_default(), r.detail.as_ref().map(|d| format!(": {d}")).unwrap_or_default()))));
    }
    all.push(b.footer.clone());
    lines(all)
}

fn nodes(all: &[Node]) -> String {
    // Short things stand line by line, whole pieces are set apart.
    let small = |n: &Node| matches!(n.kind.as_str(), "stat" | "meter" | "pairs" | "tags" | "list" | "button");
    let mut out = String::new();
    let mut before: Option<&Node> = None;
    for n in all {
        let text = node(n);
        if text.is_empty() {
            continue;
        }
        if let Some(b) = before {
            out.push_str(if small(b) && small(n) { "\n" } else { "\n\n" });
        }
        out.push_str(&text);
        before = Some(n);
    }
    out
}

/// Items on a scale, a line for each row: where one begins, and its label.
fn lanes(n: &Node) -> String {
    let labels = n.words("labels");
    let rows = n.arr("rows").into_iter().flatten().filter_map(Value::as_object).filter_map(|r| {
        let said = r.get("items").and_then(Value::as_array).into_iter().flatten().filter_map(|b| {
            let place = labels.get(b.get("from")?.as_f64()? as usize)?;
            Some(b.get("label").and_then(Value::as_str).filter(|l| !l.is_empty()).map_or_else(|| place.clone(), |l| format!("{place} {l}")))
        });
        let said = said.collect::<Vec<_>>().join(", ");
        let name = r.get("label").and_then(Value::as_str)?;
        (!said.is_empty()).then(|| format!("{name}: {said}"))
    });
    under(&n.s("title").unwrap_or_default(), &rows.collect::<Vec<_>>().join("\n"))
}

/// A piece of a layout as words.
fn node(n: &Node) -> String {
    let s = |k: &str| n.s(k).filter(|t| !t.is_empty());
    let word = |v: &Value| v.as_str().map(str::to_owned).unwrap_or_else(|| if v.is_null() { String::new() } else { v.to_string() });
    match n.kind.as_str() {
        "card" | "section" => under(&s("title").unwrap_or_default(), &nodes(&n.kids)),
        "tabs" => n.tabs.iter().map(|(t, kids)| under(t, &nodes(kids))).collect::<Vec<_>>().join("\n\n"),
        "text" => answer(&s("text").unwrap_or_default()),
        "stat" => {
            let unit = s("unit").map(|u| format!(" {u}")).unwrap_or_default();
            format!("{}: {}{unit}{}", s("label").unwrap_or_default(), s("value").unwrap_or_default(), s("delta").map(|d| format!(" ({d})")).unwrap_or_default())
        }
        "meter" => {
            let value = blocks::plain(n.n("value").unwrap_or(0.0)) + &s("unit").unwrap_or_default();
            s("label").map_or(value.clone(), |l| format!("{l}: {value}"))
        }
        "notice" => under(&s("title").unwrap_or_default(), &s("text").unwrap_or_default()),
        "tags" => n.words("items").join(", "),
        "pairs" => lines(n.pairs().into_iter().map(|(k, v, _)| Some(format!("{k}: {v}")))),
        "list" => {
            let item = |(i, v): (usize, &Value)| {
                let (text, detail) = match v {
                    Value::Object(o) => (o.get("text").map(word).unwrap_or_default(), o.get("detail").map(word).filter(|d| !d.is_empty())),
                    v => (word(v), None),
                };
                let mark = if n.b("ordered") { format!("{}.", i + 1) } else { "-".to_owned() };
                Some(format!("{mark} {text}{}", detail.map(|d| format!("\n  {d}")).unwrap_or_default()))
            };
            lines(n.props.get("items").and_then(Value::as_array).into_iter().flatten().enumerate().map(item))
        }
        "sources" => n.sources().map(|x| sources(&x)).unwrap_or_default(),
        "image" => s("alt").unwrap_or_default(),
        "chart" => n.chart().map(|c| chart(&c)).unwrap_or_default(),
        "table" => n.table().map(|g| table(&std::iter::once(g.columns).chain(g.rows).collect::<Vec<_>>())).unwrap_or_default(),
        "lanes" => lanes(n),
        "timeline" => n.timeline().map(|t| timeline(&t)).unwrap_or_default(),
        "board" => n.board().map(|b| board(&b)).unwrap_or_default(),
        "map" => n.map().map(|m| map(&m)).unwrap_or_default(),
        "weather" => n.weather().map(|w| weather(&w)).unwrap_or_default(),
        "audio" => n.audio().map(|a| a.title).unwrap_or_default(),
        "device" => n.device().map(|d| d.name.unwrap_or(d.entity)).unwrap_or_default(),
        "form" => n.form().map(|f| form(&f)).unwrap_or_default(),
        "choices" => n.choices().map(|c| choices(&c)).unwrap_or_default(),
        // What it says is to be pressed, not to be read.
        "button" | "field" => String::new(),
        _ => nodes(&n.kids),
    }
}
