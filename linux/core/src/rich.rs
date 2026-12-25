//! What an assistant's reply is made of: the ordinary text of [`crate::markdown`] and, between it,
//! the blocks that are drawn: charts, cards, forms, maps, whole layouts. The same blocks and the
//! same forgiving rules as the phone's `Markdown.kt`. A block that cannot be read is shown as
//! code: a reply is never hidden and never an error.

use crate::markdown::{self, MdBlock};
use crate::rich_blocks::{self as blocks, Audio, Board, Calc, Chart, ChartKind, Choices, Compare, Device, Diff, Form, Gauge, MapCard, Series, Source, Steps, Timeline, Weather};
use crate::rich_table;
use crate::rich_tex::{self, Tex};
use crate::rich_ui::{self, Ui};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Callout {
    Note,
    Tip,
    Important,
    Warning,
    Caution,
}

impl Callout {
    const ALL: [Callout; 5] = [Callout::Note, Callout::Tip, Callout::Important, Callout::Warning, Callout::Caution];
    pub fn label(self) -> &'static str {
        match self {
            Callout::Note => "Note",
            Callout::Tip => "Tip",
            Callout::Important => "Important",
            Callout::Warning => "Warning",
            Callout::Caution => "Caution",
        }
    }
}

/// A cell in the window's markup and as plain text.
#[derive(Clone, Debug, PartialEq)]
pub struct Cell {
    pub markup: String,
    pub text: String,
}

impl Cell {
    fn new(src: &str) -> Cell {
        let markup = inline(src);
        Cell { text: unmarked(&markup), markup }
    }
    pub fn plain(text: &str) -> Cell {
        Cell { markup: markdown::escape(text), text: text.to_owned() }
    }
}

#[derive(Clone, Debug, PartialEq)]
pub struct Table {
    pub head: Vec<Cell>,
    pub rows: Vec<Vec<Cell>>,
    /// Which columns stand against the right edge.
    pub right: Vec<bool>,
}

/// One block of a reply. An `index` counts blocks of its kind in one part of a message, from 0:
/// with the message's id it names the block, here and on the server.
#[derive(Clone, Debug, PartialEq)]
pub enum Block {
    /// Ordinary text, a list, a quote, code.
    Md(MdBlock),
    Table(Table),
    /// Markup and tick of each line.
    Checklist {
        index: usize,
        items: Vec<(String, bool)>,
    },
    Callout(Callout, String),
    Math(Vec<Tex>),
    /// A diagram's source.
    Mermaid(String),
    /// Paths are under the server's files folder.
    Picture {
        alt: String,
        path: String,
    },
    File {
        name: String,
        path: String,
    },
    Chart(Chart),
    Card(Vec<(String, String)>),
    Calc(Calc),
    Artifact {
        title: String,
        html: String,
        index: usize,
    },
    Choices {
        index: usize,
        block: Choices,
    },
    Form {
        index: usize,
        block: Form,
    },
    Map(MapCard),
    Weather(Weather),
    Audio(Audio),
    Device(Device),
    Details {
        summary: String,
        body: Vec<Block>,
    },
    Diff(Diff),
    Timeline(Timeline),
    Compare(Compare),
    Sources(Vec<Source>),
    Steps {
        index: usize,
        block: Steps,
    },
    Gauge(Gauge),
    Board(Board),
    Ui {
        index: usize,
        block: Ui,
    },
    /// A layout nothing of which could be read, with its source.
    UiFailed(String),
}

/// The names our fences have. Everything else is code.
const TAGS: &[&str] = &["mermaid", "chart", "card", "calc", "artifact", "choices", "form", "map", "weather", "audio", "device", "details", "diff", "timeline", "compare", "steps", "gauge", "board", "sources", "ui"];

fn inline(s: &str) -> String {
    markdown::inline(&rich_tex::in_text(s))
}

/// Markup without its marks.
pub fn unmarked(markup: &str) -> String {
    let (mut out, mut tag) = (String::new(), false);
    for c in markup.chars() {
        match c {
            '<' => tag = true,
            '>' => tag = false,
            c if !tag => out.push(c),
            _ => {}
        }
    }
    out.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'").replace("&amp;", "&")
}

/// An opening fence: three or more of the same mark, then the block's name and title.
pub(crate) struct Fence<'a> {
    pub(crate) mark: char,
    pub(crate) len: usize,
    pub(crate) info: &'a str,
}

pub(crate) fn fence(t: &str) -> Option<Fence<'_>> {
    let mark = t.chars().next().filter(|c| matches!(c, '`' | '~'))?;
    let len = t.chars().take_while(|c| *c == mark).count();
    let info = t[len..].trim();
    (len >= 3 && !(mark == '`' && info.contains('`'))).then_some(Fence { mark, len, info })
}

impl Fence<'_> {
    pub(crate) fn closes(&self, line: &str) -> bool {
        let t = line.trim();
        t.len() >= self.len && t.chars().all(|c| c == self.mark)
    }
    /// One of our blocks, not code.
    pub(crate) fn is_ours(&self) -> bool {
        TAGS.contains(&self.tag().as_str())
    }
    fn tag(&self) -> String {
        self.info.split(' ').next().unwrap_or("").to_lowercase()
    }
}

pub fn parse(src: &str) -> Vec<Block> {
    let mut p = Parser { out: Vec::new(), text: Vec::new(), lists: 0, nested: false };
    p.run(src);
    p.out
}

struct Parser<'a> {
    out: Vec<Block>,
    /// Lines of ordinary text not turned into blocks yet.
    text: Vec<&'a str>,
    lists: usize,
    nested: bool,
}

impl<'a> Parser<'a> {
    fn flush(&mut self) {
        if self.text.iter().any(|l| !l.trim().is_empty()) {
            let text = rich_tex::in_text(&self.text.join("\n"));
            self.out.extend(markdown::parse(&text).into_iter().map(Block::Md));
        }
        self.text.clear();
    }
    fn push(&mut self, b: Block) {
        self.flush();
        self.out.push(b);
    }
    fn count(&self, kind: impl Fn(&Block) -> bool) -> usize {
        self.out.iter().filter(|b| kind(b)).count()
    }
    /// Whether the last line is part of a paragraph that the next one would join.
    fn in_paragraph(&self) -> bool {
        self.text.last().is_some_and(|l| {
            let t = l.trim();
            let mark = t.starts_with(['#', '>']) || ["- ", "* ", "+ "].iter().any(|m| t.starts_with(m)) || (t.len() >= 3 && ["-", "*", "_"].iter().any(|m| t.replace(m, "").is_empty()));
            let number = t.trim_start_matches(|c: char| c.is_ascii_digit());
            let number = number.len() < t.len() && (number.starts_with(". ") || number.starts_with(") "));
            !t.is_empty() && !mark && !number
        })
    }

    fn run(&mut self, src: &'a str) {
        let lines: Vec<&str> = src.split('\n').map(|l| l.strip_suffix('\r').unwrap_or(l)).collect();
        let mut i = 0;
        while i < lines.len() {
            let t = lines[i].trim();
            if let Some(f) = fence(t) {
                let end = (i + 1..lines.len()).find(|&j| f.closes(lines[j]));
                let body = lines[i + 1..end.unwrap_or(lines.len())].join("\n");
                self.flush();
                let b = self.fenced(&f, &body, end.is_some());
                self.out.push(b);
                i = end.unwrap_or(lines.len()) + 1;
                continue;
            }
            if let Some((tex, end)) = formula(&lines, i) {
                self.push(rich_tex::parse(&tex).map(Block::Math).unwrap_or_else(|| Block::Md(MdBlock::Code { lang: "latex".to_owned(), text: tex })));
                i = end + 1;
                continue;
            }
            if t.starts_with('>') {
                let end = (i..lines.len()).find(|&j| !lines[j].trim().starts_with('>')).unwrap_or(lines.len());
                let quote: Vec<&str> = lines[i..end].iter().map(|l| l.trim()[1..].trim()).collect();
                match callout(&quote) {
                    Some(b) => self.push(b),
                    None => self.text.extend(&lines[i..end]),
                }
                i = end;
                continue;
            }
            if is_table(&lines, i) {
                let (table, end) = table(&lines, i);
                self.push(Block::Table(table));
                i = end;
                continue;
            }
            if check(t).is_some() {
                let items: Vec<(String, bool)> = lines[i..].iter().map_while(|l| check(l.trim())).map(|(l, on)| (inline(l), on)).collect();
                i += items.len();
                self.push(Block::Checklist { index: self.lists, items });
                self.lists += 1;
                continue;
            }
            if let Some(b) = standalone(t).filter(|_| !self.in_paragraph()) {
                self.push(b);
                i += 1;
                continue;
            }
            self.text.push(lines[i]);
            i += 1;
        }
        self.flush();
    }

    fn fenced(&self, f: &Fence, body: &str, closed: bool) -> Block {
        let code = || Block::Md(MdBlock::Code { lang: f.info.split(' ').next().unwrap_or("").to_owned(), text: body.to_owned() });
        if !closed {
            return code();
        }
        let tag = f.tag();
        let info = f.info.split_once(' ').map(|(_, r)| r.trim()).unwrap_or("");
        let full = !body.trim().is_empty();
        let drawn = match tag.as_str() {
            "mermaid" => full.then(|| Block::Mermaid(body.trim().to_owned())),
            "chart" => chart(&info.to_lowercase(), body).map(Block::Chart).or_else(|| table_of(body).map(Block::Table)),
            "card" => blocks::card(body).map(Block::Card),
            "calc" => blocks::calc(body).map(Block::Calc),
            "artifact" => full.then(|| Block::Artifact { title: if info.is_empty() { "Page" } else { info }.to_owned(), html: body.to_owned(), index: self.count(|b| matches!(b, Block::Artifact { .. })) }),
            "choices" => blocks::choices(body).map(|block| Block::Choices { index: self.count(|b| matches!(b, Block::Choices { .. })), block }),
            "form" => blocks::form(info, body).map(|block| Block::Form { index: self.count(|b| matches!(b, Block::Form { .. })), block }),
            "map" => blocks::map(body).map(Block::Map),
            "weather" => blocks::weather(body).map(Block::Weather),
            "audio" => blocks::audio(body).map(Block::Audio),
            "device" => blocks::device(body).map(Block::Device),
            "details" if self.nested => None,
            "details" => blocks::details(info, body).map(|(summary, body)| {
                let mut p = Parser { out: Vec::new(), text: Vec::new(), lists: 0, nested: true };
                p.run(&body);
                Block::Details { summary, body: p.out }
            }),
            "diff" => Some(Block::Diff(blocks::diff(info, body))),
            "timeline" => blocks::timeline(info, body).map(Block::Timeline),
            "compare" => blocks::compare(info, body).map(Block::Compare),
            "steps" => blocks::steps(info, body).map(|block| Block::Steps { index: self.count(|b| matches!(b, Block::Steps { .. })), block }),
            "gauge" => blocks::gauge(info, body).map(Block::Gauge),
            "board" => blocks::board(info, body).map(Block::Board),
            "sources" => blocks::sources(body).map(Block::Sources),
            "ui" => Some(match rich_ui::parse(info, body) {
                Some(block) => Block::Ui { index: self.count(|b| matches!(b, Block::Ui { .. })), block },
                None => Block::UiFailed(body.trim().to_owned()),
            }),
            _ => None,
        };
        drawn.unwrap_or_else(code)
    }
}

/// A `$$` formula that starts on line `i`, and the line it ends on.
fn formula(lines: &[&str], i: usize) -> Option<(String, usize)> {
    let first = lines[i].trim().strip_prefix("$$")?;
    if let Some(tex) = first.strip_suffix("$$") {
        return Some((tex.trim().to_owned(), i));
    }
    let mut tex = first.to_owned();
    for (j, line) in lines.iter().enumerate().take(i + 40).skip(i + 1) {
        let l = line.trim();
        tex.push('\n');
        if let Some(l) = l.strip_suffix("$$") {
            tex.push_str(l);
            return Some((tex.trim().to_owned(), j));
        }
        tex.push_str(l);
    }
    None
}

fn callout(quote: &[&str]) -> Option<Block> {
    let (word, rest) = quote.first()?.strip_prefix("[!")?.split_once(']')?;
    let kind = Callout::ALL.into_iter().find(|k| k.label().eq_ignore_ascii_case(word))?;
    let text: Vec<&str> = std::iter::once(rest.trim()).chain(quote[1..].iter().copied()).filter(|l| !l.is_empty()).collect();
    Some(Block::Callout(kind, inline(&text.join(" "))))
}

/// `- [x] words`: the words, and whether it is ticked.
fn check(t: &str) -> Option<(&str, bool)> {
    let rest = t.strip_prefix(['-', '*', '+'])?.strip_prefix(" [")?;
    let on = rest.starts_with(['x', 'X']);
    (on || rest.starts_with(' ')).then(|| rest[1..].strip_prefix("] ")).flatten().map(|l| (l.trim(), on))
}

/// A picture or a file alone on a line.
pub(crate) fn standalone(t: &str) -> Option<Block> {
    let picture = t.strip_prefix("![");
    let (name, target) = picture.or_else(|| t.strip_prefix('['))?.split_once("](")?;
    let target = target.strip_suffix(')')?;
    if name.contains(']') || !target.starts_with("files/") || target.contains(')') || target.contains(char::is_whitespace) {
        return None;
    }
    let (name, path) = (name.to_owned(), blocks::safe_path(target)?.to_owned());
    match picture {
        Some(_) => Some(Block::Picture { alt: name, path }),
        None => (!name.is_empty()).then_some(Block::File { name, path }),
    }
}

// ---- tables and charts ----

/// A heading and the line under it. A line with edges of its own may have another count of cells:
/// it is still nothing else.
pub(crate) fn is_table(lines: &[&str], i: usize) -> bool {
    let Some(under) = lines.get(i + 1).filter(|l| l.contains('-') && lines[i].contains('|')) else { return false };
    let rule = |c: &String| {
        let d = c.strip_prefix(':').unwrap_or(c);
        let d = d.strip_suffix(':').unwrap_or(d);
        !d.is_empty() && d.bytes().all(|b| b == b'-')
    };
    let sep = rich_table::split_plain(under);
    sep.iter().all(rule) && (under.contains('|') || rich_table::cells(lines[i], sep.len()).len() == sep.len())
}

/// The table that starts on line `i`, and the line after it. Rows with too many or too few cells:
/// [`rich_table::fit`].
fn table(lines: &[&str], i: usize) -> (Table, usize) {
    let sep = rich_table::split_plain(lines[i + 1]);
    let mut head = rich_table::cells(lines[i], sep.len());
    let marked: Vec<bool> = sep.iter().map(|c| c.ends_with(':') && !c.starts_with(':')).collect();
    let mut rows: Vec<Vec<String>> = lines[i + 2..].iter().take_while(|l| !l.trim().is_empty() && l.contains('|')).map(|l| rich_table::cells(l, head.len())).collect();
    let end = i + 2 + rows.len();
    head.resize(rich_table::fit(&mut rows, head.len()), String::new());
    let row = |r: &Vec<String>| r.iter().map(|c| Cell::new(c)).collect::<Vec<_>>();
    let rows: Vec<Vec<Cell>> = rows.iter().map(row).collect();
    let said: Vec<Vec<&str>> = rows.iter().map(|r| r.iter().map(|c| c.text.as_str()).collect()).collect();
    let right = rich_table::rights(&said, head.len(), &marked);
    (Table { head: row(&head), rows, right }, end)
}

fn table_of(body: &str) -> Option<Table> {
    let lines: Vec<&str> = body.lines().filter(|l| !l.trim().is_empty()).collect();
    is_table(&lines, 0).then(|| table(&lines, 0).0)
}

fn chart(kind: &str, body: &str) -> Option<Chart> {
    let words: Vec<&str> = kind.split_whitespace().collect();
    let (kind, stacked) = match words.as_slice() {
        ["bar"] => (ChartKind::Bar, false),
        ["bar", "stacked"] => (ChartKind::Bar, true),
        ["line"] | ["line", "stacked"] => (ChartKind::Line, false),
        _ => return None,
    };
    // Before the table, in either order and at most once each: `unit: GB`, `ref: 32 limit`.
    let mut lines = body.lines().skip_while(|l| l.trim().is_empty()).peekable();
    let (mut unit, mut reference) = (None, None);
    while let Some(l) = lines.peek().filter(|_| unit.is_none() || reference.is_none()) {
        let l = l.trim();
        let lower = l.to_lowercase();
        let value = l.split_once(':').map(|(k, v)| (k.trim().to_lowercase(), v.trim()));
        match value {
            Some((k, v)) if k == "unit" && unit.is_none() && (1..=12).contains(&blocks::len(v)) => unit = Some(v.to_owned()),
            Some((k, v)) if k == "ref" && reference.is_none() => {
                let sign = usize::from(v.starts_with('-'));
                let n = |s: &str| s.bytes().take_while(u8::is_ascii_digit).count();
                let mut end = sign + n(&v[sign..]);
                if v[end..].starts_with('.') && n(&v[end + 1..]) > 0 {
                    end += 1 + n(&v[end + 1..]);
                }
                let label = v[end..].trim();
                if blocks::len(label) > 24 {
                    return None;
                }
                reference = Some((blocks::num(&v[..end])?, label.to_owned()));
            }
            _ if lower.starts_with("unit") || lower.starts_with("ref") => return None,
            _ => break,
        }
        lines.next();
    }
    let t = table_of(&lines.collect::<Vec<_>>().join("\n"))?;
    if !(2..=7).contains(&t.head.len()) || !(2..=40).contains(&t.rows.len()) {
        return None;
    }
    // A row with a cell too many: which value is which label's is not known. The table shows them all.
    if t.head.len() > 2 && t.head.last().is_some_and(|h| h.text.is_empty()) {
        return None;
    }
    let series = (1..t.head.len())
        .map(|c| {
            let value = |r: &Vec<Cell>| match r[c].text.trim() {
                "" | "-" => Some(None),
                v => blocks::number(v).map(Some),
            };
            Some(Series { name: t.head[c].text.clone(), values: t.rows.iter().map(value).collect::<Option<Vec<_>>>()? })
        })
        .collect::<Option<Vec<_>>>()?;
    Some(Chart { kind, labels: t.rows.iter().map(|r| r[0].text.clone()).collect(), series, unit: unit.unwrap_or_default(), stacked, reference })
}

// ---- a reply that is still arriving ----

/// What of a half-arrived reply may be drawn. Text and plain code stream; a block that is not
/// whole yet (one of ours, a table, a formula, a picture) is held back and appears once, whole.
pub fn visible(text: &str) -> &str {
    let starts: Vec<usize> = std::iter::once(0).chain(text.match_indices('\n').map(|(i, _)| i + 1)).collect();
    let line = |i: usize| text[starts[i]..starts.get(i + 1).map_or(text.len(), |n| n - 1)].trim();
    let last = starts.len() - 1;
    let cut = |i: usize| text[..starts[i]].trim_end_matches(['\n', '\r']);
    let mut i = 0;
    while i <= last {
        let t = line(i);
        if let Some(f) = fence(t) {
            // Its name may still be growing, or it is one of ours and still open.
            match (i + 1..=last).find(|&j| f.closes(line(j))) {
                Some(end) => i = end + 1,
                None if i == last || TAGS.contains(&f.tag().as_str()) => return cut(i),
                None => return text,
            }
            continue;
        }
        if let Some(first) = t.strip_prefix("$$") {
            if !first.ends_with("$$") {
                match (i + 1..=last).take(39).find(|&j| line(j).ends_with("$$")) {
                    Some(end) => i = end,
                    None if last - i < 39 => return cut(i),
                    None => {}
                }
            }
        }
        i += 1;
    }
    // A table that is still being written: rows at the very end. One line break does not end it.
    let end = if last > 0 && line(last).is_empty() { last } else { last + 1 };
    let mut k = end;
    while k > 0 && line(k - 1).contains('|') {
        k -= 1;
    }
    if k < end {
        return cut(k);
    }
    if unfinished(line(last)) {
        return cut(last);
    }
    text
}

/// A last line that may yet turn into something other than text.
fn unfinished(t: &str) -> bool {
    let ticks = !t.is_empty() && t.len() < 3 && (t.chars().all(|c| c == '`') || t.chars().all(|c| c == '~'));
    let callout = t.strip_prefix('>').map(str::trim).is_some_and(|q| q.is_empty() || q == "[" || (q.starts_with("[!") && !q.contains(']') && q.len() < 14));
    let check = t.len() < 6 && ["", " ", " [", " [ ", " [x", " [X", " [ ]", " [x]", " [X]"].iter().any(|m| t.strip_prefix(['-', '*', '+']) == Some(m));
    let link = t.strip_prefix("![").or_else(|| t.strip_prefix('[')).is_some_and(|l| match l.split_once(']') {
        None => t.starts_with('!') || l.len() < 60,
        Some((_, rest)) => {
            let to = rest.strip_prefix('(').unwrap_or("");
            rest.is_empty() || (rest.starts_with('(') && !to.contains(')') && ("files/".starts_with(to) || to.starts_with("files/")))
        }
    });
    ticks || callout || check || link || t == "!" || t == "$"
}
