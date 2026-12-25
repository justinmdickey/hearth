//! Finding words inside one chat: what counts as the same words, which matches there are, and
//! which one we are at. The same as the phone's `FindLogic.kt` (both are tested on
//! `docs/fixtures/find-in-chat.json`); [`words`] is its `FindWords.kt`.

use std::collections::HashMap;
use std::ops::Range;
use std::sync::OnceLock;

use serde_json::Value;

use crate::markdown::MdBlock;
use crate::rich::{unmarked, Block};
use crate::rich_blocks::{self as blocks, BoardStatus, Chart, MapCard, Weather};
use crate::rich_pieces::{self as pieces, Vars};
use crate::rich_tex;
use crate::rich_ui::Node;

pub const SEARCHING: &str = "Searching older messages…";
pub const FAILED: &str = "Older messages couldn’t be loaded";
pub const NONE: &str = "No matches";
pub const NONE_SAVED: &str = "No matches in the saved copy";

/// Letters with an accent, by the letter without it. The standard library cannot take them apart.
const ACCENTS: &[(char, &str)] = &[
    ('a', "àáâãäåāăąǎǟǡǻȁȃȧḁạảấầẩẫậắằẳẵặ"),
    ('b', "ḃḅḇ"),
    ('c', "çćĉċčḉ"),
    ('d', "ďḋḍḏḑḓ"),
    ('e', "èéêëēĕėęěȅȇȩḕḗḙḛḝẹẻẽếềểễệ"),
    ('f', "ḟ"),
    ('g', "ĝğġģǧǵḡ"),
    ('h', "ĥȟḣḥḧḩḫẖ"),
    ('i', "ìíîïĩīĭįǐȉȋḭḯỉị"),
    ('j', "ĵǰ"),
    ('k', "ķǩḱḳḵ"),
    ('l', "ĺļľḷḹḻḽ"),
    ('m', "ḿṁṃ"),
    ('n', "ñńņňǹṅṇṉṋ"),
    ('o', "òóôõöōŏőơǒǫǭȍȏȫȭȯȱṍṏṑṓọỏốồổỗộớờởỡợ"),
    ('p', "ṕṗ"),
    ('r', "ŕŗřȑȓṙṛṝṟ"),
    ('s', "śŝşšșṡṣṥṧṩ"),
    ('t', "ţťțṫṭṯṱẗ"),
    ('u', "ùúûüũūŭůűųưǔǖǘǚǜȕȗṳṵṷṹṻụủứừửữự"),
    ('v', "ṽṿ"),
    ('w', "ŵẁẃẅẇẉẘ"),
    ('x', "ẋẍ"),
    ('y', "ýÿŷȳẏẙỳỵỷỹ"),
    ('z', "źżžẑẓẕ"),
    ('æ', "ǣǽ"),
    ('ø', "ǿ"),
    ('ʒ', "ǯ"),
    ('α', "άἀἁἂἃἄἅἆἇὰάᾀᾁᾂᾃᾄᾅᾆᾇᾰᾱᾲᾳᾴᾶᾷ"),
    ('ε', "έἐἑἒἓἔἕὲέ"),
    ('η', "ήἠἡἢἣἤἥἦἧὴήᾐᾑᾒᾓᾔᾕᾖᾗῂῃῄῆῇ"),
    ('ι', "ίΐϊἰἱἲἳἴἵἶἷὶίῐῑῒΐῖῗ"),
    ('ο', "όὀὁὂὃὄὅὸό"),
    ('ρ', "ῤῥ"),
    ('υ', "ύϋΰὐὑὒὓὔὕὖὗὺύῠῡῢΰῦῧ"),
    ('ω', "ώὠὡὢὣὤὥὦὧὼώᾠᾡᾢᾣᾤᾥᾦᾧῲῳῴῶῷ"),
    ('а', "ӑӓ"),
    ('г', "ѓ"),
    ('е', "ѐёӗ"),
    ('ж', "ӂӝ"),
    ('з', "ӟ"),
    ('и', "ѝйӣӥ"),
    ('к', "ќ"),
    ('о', "ӧ"),
    ('у', "ўӯӱӳ"),
    ('ч', "ӵ"),
    ('ы', "ӹ"),
    ('э', "ӭ"),
    ('і', "ї"),
    ('ѵ', "ѷ"),
    ('ә', "ӛ"),
    ('ө', "ӫ"),
    // These have no plain form of their own.
    ('o', "ø"),
    ('l', "ł"),
    ('d', "đ"),
    ('i', "ı"),
    ('σ', "ς"),
];

/// One line of the chat and the pieces of text in it (a paragraph, a cell, a caption), in
/// reading order.
#[derive(Clone, Debug, PartialEq)]
pub struct Line {
    pub key: String,
    pub pieces: Vec<String>,
}

/// One match: the `nth` in piece `piece` of the line `key`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Match {
    pub key: String,
    pub piece: usize,
    pub nth: usize,
}

/// Whether the whole chat was looked at.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Older {
    Done,
    Searching,
    Failed,
    /// All of the copy on this device, while the server cannot be asked for more.
    Saved,
}

/// The matches from the oldest to the newest, and the one we are at.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Found {
    pub matches: Vec<Match>,
    pub at: Option<usize>,
}

impl Found {
    pub fn current(&self) -> Option<&Match> {
        self.matches.get(self.at?)
    }
    /// Counted from the newest, so it stays the same when older messages come in.
    pub fn number(&self) -> usize {
        self.at.map_or(0, |at| self.matches.len() - at)
    }
    /// To the one before; from the oldest around to the newest.
    pub fn up(&mut self) {
        let last = self.matches.len().checked_sub(1);
        self.at = self.at.and_then(|at| at.checked_sub(1).or(last));
    }
    pub fn down(&mut self) {
        let len = self.matches.len();
        self.at = self.at.map(|at| if at + 1 >= len { 0 } else { at + 1 });
    }
}

/// A letter as it is compared, and the part of the text it came from.
struct Letter {
    c: char,
    from: usize,
    to: usize,
}

fn is_mark(c: char) -> bool {
    ('\u{300}'..='\u{36f}').contains(&c)
}

/// The letter without case and without its accents.
fn letter(c: char) -> char {
    static PLAIN: OnceLock<HashMap<char, char>> = OnceLock::new();
    let c = c.to_lowercase().next().unwrap_or(c);
    match c {
        c if c.is_whitespace() => ' ',
        c if c < 'À' => c,
        '‘' | '’' | '‚' | 'ʼ' => '\'',
        '“' | '”' | '„' => '"',
        '‐'..='―' | '−' => '-',
        c => *PLAIN.get_or_init(|| ACCENTS.iter().flat_map(|(plain, all)| all.chars().map(|c| (c, *plain))).collect()).get(&c).unwrap_or(&c),
    }
}

fn fold(s: &str) -> Vec<Letter> {
    let mut out: Vec<Letter> = Vec::with_capacity(s.len());
    for (from, c) in s.char_indices() {
        let to = from + c.len_utf8();
        let two = match c {
            'ß' | 'ẞ' => ['s', 's'],
            'æ' | 'Æ' => ['a', 'e'],
            'œ' | 'Œ' => ['o', 'e'],
            // An accent written by itself belongs to the letter before it.
            c if is_mark(c) => {
                if let Some(before) = out.last_mut() {
                    before.to = to;
                }
                continue;
            }
            c => {
                out.push(Letter { c: letter(c), from, to });
                continue;
            }
        };
        out.extend(two.map(|c| Letter { c, from, to }));
    }
    out
}

fn trimmed(all: &[Letter]) -> Vec<char> {
    let word = |l: &Letter| l.c != ' ';
    match (all.iter().position(word), all.iter().rposition(word)) {
        (Some(a), Some(b)) => all[a..=b].iter().map(|l| l.c).collect(),
        _ => Vec::new(),
    }
}

fn stands(all: &[Letter], what: &[char]) -> bool {
    all.len() >= what.len() && all.iter().zip(what).all(|(l, c)| l.c == *c)
}

/// Words made ready to be looked for.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Query(Vec<char>);

impl Query {
    pub fn new(text: &str) -> Query {
        Query(trimmed(&fold(text)))
    }
    pub fn is_blank(&self) -> bool {
        self.0.is_empty()
    }
    /// Where they are in a text, each place once, from left to right.
    pub fn ranges(&self, text: &str) -> Vec<Range<usize>> {
        let mut out: Vec<Range<usize>> = Vec::new();
        if self.is_blank() {
            return out;
        }
        let (all, mut i) = (fold(text), 0);
        while i + self.0.len() <= all.len() {
            if !stands(&all[i..], &self.0) {
                i += 1;
                continue;
            }
            let end = all[i + self.0.len() - 1].to;
            out.push(all[i].from..end);
            i += self.0.len();
            while all.get(i).is_some_and(|l| l.from < end) {
                i += 1;
            }
        }
        out
    }
}

/// All matches, at the place `was` was at; the newest when there was none.
pub fn search(lines: &[Line], query: &Query, was: &Found) -> Found {
    let mut matches = Vec::new();
    for l in lines {
        for (piece, text) in l.pieces.iter().enumerate() {
            matches.extend((0..query.ranges(text).len()).map(|nth| Match { key: l.key.clone(), piece, nth }));
        }
    }
    let Some(last) = matches.len().checked_sub(1) else { return Found::default() };
    let at = match was.current() {
        Some(old) => matches.iter().position(|m| m == old).unwrap_or_else(|| matches.len().saturating_sub(was.number()).min(last)),
        None => last,
    };
    Found { matches, at: Some(at) }
}

/// The one line of the bar. "No matches" only when everything was looked at.
pub fn line(query: &Query, found: &Found, older: Older) -> String {
    if query.is_blank() {
        return String::new();
    }
    let count = found.at.map(|_| format!("{} of {}", found.number(), found.matches.len()));
    let more = match older {
        Older::Done | Older::Saved => None,
        Older::Searching => Some(SEARCHING.to_owned()),
        Older::Failed => Some(FAILED.to_owned()),
    };
    match [count, more].into_iter().flatten().collect::<Vec<_>>().join(" · ") {
        said if said.is_empty() => if older == Older::Saved { NONE_SAVED } else { NONE }.to_owned(),
        said => said,
    }
}

/// The match among the texts that are drawn: which one, and the letters in it. None when its
/// piece is drawn as something else (a picture, a chart's own letters) or is not to be seen now.
pub fn locate(pieces: &[String], m: &Match, query: &Query, drawn: &[String]) -> Option<(usize, Range<usize>)> {
    let said: Vec<Vec<char>> = pieces.iter().map(|p| trimmed(&fold(p))).collect();
    let want = said.get(m.piece).filter(|w| !w.is_empty())?;
    let letters: Vec<Vec<Letter>> = drawn.iter().map(|d| fold(d)).collect();
    let texts: Vec<Vec<char>> = letters.iter().map(|l| trimmed(l)).collect();
    let same: Vec<usize> = (0..texts.len()).filter(|i| texts[*i] == *want).collect();
    let nth = said[..m.piece].iter().filter(|p| *p == want).count();
    let all = said.iter().filter(|p| *p == want).count();
    // Fewer or more than were said: what stands around it tells which one it is.
    let at = if same.len() == all {
        same.get(nth).copied()
    } else if same.is_empty() {
        None
    } else {
        beside(&said, &texts, m.piece)
    };
    if let Some(i) = at {
        return query.ranges(&drawn[i]).into_iter().nth(m.nth).map(|r| (i, r));
    }
    // With a sign or a mark beside it. A text that is another piece is not it.
    letters.iter().enumerate().filter(|(i, _)| !said.contains(&texts[*i])).find_map(|(i, t)| {
        let at = (0..t.len()).find(|at| stands(&t[*at..], want))?;
        query.ranges(&drawn[i]).into_iter().filter(|r| r.start >= t[at].from).nth(m.nth).map(|r| (i, r))
    })
}

/// The text that belongs to the piece `at` when as many of both as can be are paired in their order.
fn beside(said: &[Vec<char>], texts: &[Vec<char>], at: usize) -> Option<usize> {
    let wide = texts.len() + 1;
    // How many pairs there are from here on.
    let mut left = vec![0u32; (said.len() + 1) * wide];
    for i in (0..said.len()).rev() {
        for j in (0..texts.len()).rev() {
            left[i * wide + j] = if said[i] == texts[j] { left[(i + 1) * wide + j + 1] + 1 } else { left[(i + 1) * wide + j].max(left[i * wide + j + 1]) };
        }
    }
    let (mut i, mut j) = (0, 0);
    while i <= at && j < texts.len() {
        if said[i] == texts[j] {
            if i == at {
                return Some(j);
            }
            (i, j) = (i + 1, j + 1);
        } else if left[(i + 1) * wide + j] >= left[i * wide + j + 1] {
            i += 1;
        } else {
            j += 1;
        }
    }
    None
}

/// Whether `text` is one of the pieces, and not a word of the app beside them ("Copy").
pub fn says(pieces: &[String], text: &str) -> bool {
    let all = fold(text);
    pieces.iter().any(|p| {
        let want = trimmed(&fold(p));
        !want.is_empty() && (0..all.len()).any(|at| stands(&all[at..], &want))
    })
}

// ---- what a message shows ----

/// The block of an answer that the piece number `piece` of [`words`] is in.
pub fn block_of(answer: &str, piece: usize) -> Option<usize> {
    let mut n = 0;
    crate::rich::parse(answer).iter().position(|b| {
        n += said_only(block(b)).len();
        n > piece
    })
}

/// The words of an answer: one piece for each paragraph, cell or caption, in reading order.
pub fn words(answer: &str) -> Vec<String> {
    of_blocks(&crate::rich::parse(answer))
}

/// What the person wrote, as the bubble shows it.
pub fn said(text: &str) -> Vec<String> {
    said_only([blocks::shown_text(text)])
}

fn said_only(all: impl IntoIterator<Item = String>) -> Vec<String> {
    all.into_iter().map(|p| p.trim().to_owned()).filter(|p| !p.is_empty()).collect()
}

fn of_blocks(all: &[Block]) -> Vec<String> {
    said_only(all.iter().flat_map(block))
}

fn some<const N: usize>(all: [&Option<String>; N]) -> impl Iterator<Item = String> + '_ {
    all.into_iter().flatten().cloned().collect::<Vec<_>>().into_iter()
}

fn md(b: &MdBlock) -> Vec<String> {
    match b {
        MdBlock::Para(m) | MdBlock::Heading(_, m) | MdBlock::Quote(m) => vec![unmarked(m)],
        MdBlock::Code { text, .. } => vec![text.clone()],
        MdBlock::List { items, .. } => items.iter().map(|m| unmarked(m)).collect(),
        MdBlock::Table { head, rows } => std::iter::once(head).chain(rows).flatten().map(|m| unmarked(m)).collect(),
        MdBlock::Rule => Vec::new(),
    }
}

/// One block. Every kind has its line here: a new one does not build without it.
fn block(b: &Block) -> Vec<String> {
    match b {
        Block::Md(b) => md(b),
        Block::Table(t) => std::iter::once(&t.head).chain(&t.rows).flatten().map(|c| c.text.clone()).collect(),
        Block::Checklist { items, .. } => items.iter().map(|(m, _)| unmarked(m)).collect(),
        Block::Callout(kind, m) => vec![kind.label().to_owned(), unmarked(m)],
        Block::Math(tex) => vec![rich_tex::line(tex)],
        // Its words are drawn into a picture; the marks around them in the source are not what
        // the person reads.
        Block::Mermaid(_) | Block::UiFailed(_) => Vec::new(),
        Block::Picture { alt, .. } => vec![alt.clone()],
        Block::File { name, .. } => vec![name.clone()],
        Block::Chart(c) => chart(c),
        Block::Card(rows) => rows.iter().flat_map(|(k, v)| [k.clone(), v.clone()]).collect(),
        Block::Calc(c) => {
            let part = |p: &blocks::CalcPart| match p {
                blocks::CalcPart::Text(t) => Some(t.clone()),
                blocks::CalcPart::Value(_) => None,
            };
            c.inputs.iter().map(|i| i.name.clone()).chain(c.lines.iter().flatten().filter_map(part)).collect()
        }
        Block::Artifact { title, .. } => vec![title.clone()],
        Block::Choices { block, .. } => some([&block.question]).chain(block.options.iter().cloned()).collect(),
        Block::Form { block, .. } => form(block),
        Block::Map(m) => map(m),
        Block::Weather(w) => weather(w),
        Block::Audio(a) => vec![a.title.clone()],
        Block::Device(d) => vec![d.name.clone().unwrap_or_else(|| d.entity.clone())],
        Block::Details { summary, body } => std::iter::once(summary.clone()).chain(of_blocks(body)).collect(),
        Block::Diff(d) => some([&d.title]).chain(d.lines.iter().map(|l| l.1.clone())).collect(),
        Block::Timeline(t) => timeline(t),
        Block::Compare(c) => some([&c.title]).chain(c.sides.iter().cloned()).chain(c.rows.iter().flatten().cloned()).collect(),
        Block::Sources(all) => all.iter().flat_map(|s| std::iter::once(s.title.clone()).chain(s.note.clone())).collect(),
        Block::Steps { block, .. } => some([&block.title]).chain(block.steps.iter().flat_map(|(t, d)| std::iter::once(t.clone()).chain(d.clone()))).collect(),
        Block::Gauge(g) => some([&g.title, &Some(g.label.clone()), &g.note]).collect(),
        Block::Board(b) => board(b),
        // The formulas of a layout stand on its values as first shown.
        Block::Ui { block, .. } => node(&block.root, &pieces::vars(&Value::Object(block.root.props.clone()), &Vars::new())),
    }
}

fn spaced(cond: &str) -> String {
    cond.replace('-', " ")
}

fn chart(c: &Chart) -> Vec<String> {
    c.labels.iter().cloned().chain(c.series.iter().map(|s| s.name.clone())).chain(c.reference.iter().map(|r| r.1.clone())).collect()
}

fn form(f: &blocks::Form) -> Vec<String> {
    std::iter::once(f.title.clone()).chain(f.fields.iter().flat_map(|f| std::iter::once(f.label.clone()).chain(f.options.iter().cloned()))).collect()
}

fn map(m: &MapCard) -> Vec<String> {
    match m {
        MapCard::Place { place, address, note, .. } => some([&Some(place.clone()), address, note]).collect(),
        MapCard::Route { from, to, distance, duration, note, .. } => some([&Some(from.clone()), &Some(to.clone()), distance, duration, note]).collect(),
    }
}

fn weather(w: &Weather) -> Vec<String> {
    std::iter::once(w.place.clone()).chain(w.now.iter().map(|n| spaced(&n.cond))).chain(w.days.iter().map(|d| spaced(&d.cond))).collect()
}

fn timeline(t: &blocks::Timeline) -> Vec<String> {
    some([&t.title]).chain(t.events.iter().flat_map(|e| [e.when.clone(), e.title.clone()].into_iter().chain(e.detail.clone()))).collect()
}

fn board(b: &blocks::Board) -> Vec<String> {
    let lanes = [BoardStatus::Deployed, BoardStatus::Ready, BoardStatus::Next];
    let rows = lanes.iter().flat_map(|s| b.rows.iter().filter(move |r| r.status == *s));
    some([&b.title]).chain(rows.flat_map(|r| std::iter::once(r.title.clone()).chain(r.detail.clone()))).chain(b.footer.clone()).collect()
}

/// A part of a layout. One this file does not know gives its title and label, so a new one is
/// never quite silent.
fn node(n: &Node, vars: &Vars) -> Vec<String> {
    let fill = |t: String| pieces::fill(&t, vars);
    let word = |v: &Value| match v {
        Value::String(s) => Some(s.clone()),
        Value::Number(_) | Value::Bool(_) => Some(v.to_string()),
        _ => None,
    };
    let at = |o: &Value, k: &str| o.get(k).and_then(word);
    let items = |k: &str| n.arr(k).into_iter().flatten();
    let title = || n.s("title").map(fill);
    let kids = |all: &[Node]| all.iter().flat_map(|k| node(k, vars)).collect::<Vec<_>>();
    let or_title = |all: Option<Vec<String>>| all.unwrap_or_else(|| title().into_iter().collect());
    match n.kind.as_str() {
        "text" => words(&fill(n.s("text").unwrap_or_default())),
        "tabs" => n.tabs.iter().flat_map(|(t, all)| std::iter::once(t.clone()).chain(kids(all))).collect(),
        "stat" => {
            // A countdown shows the time that is left; the moment itself is in `value` and is not on the screen.
            let value = n.s("until").is_none().then(|| pieces::figure(&n.s("value").unwrap_or_default(), vars));
            some([&n.s("label"), &value, &n.s("unit"), &n.s("delta")]).collect()
        }
        "notice" => title().into_iter().chain(n.s("text").map(fill)).collect(),
        "tags" => n.words("items"),
        "pairs" => items("items").chain(n.props.get("total")).flat_map(|o| at(o, "label").into_iter().chain(at(o, "value").map(|v| pieces::figure(&v, vars)))).collect(),
        "list" => {
            // What is kept back until it is tapped is not given away by a search.
            let detail = |o: &Value| at(o, "detail").filter(|_| !n.b("reveal"));
            let said = |t: String| unmarked(&crate::markdown::inline(&fill(t)));
            items("items").flat_map(|i| if i.is_object() { [at(i, "text"), detail(i)] } else { [word(i), None] }).flatten().map(said).collect()
        }
        "sources" => items("items").flat_map(|o| [at(o, "title"), at(o, "note")]).flatten().collect(),
        "image" => n.s("alt").into_iter().collect(),
        "chart" => title().into_iter().chain(n.chart_live(vars).iter().flat_map(chart)).collect(),
        "table" => n.table_live(vars).map(|g| g.columns.into_iter().chain(g.rows.into_iter().flatten()).collect()).unwrap_or_default(),
        "timeline" => or_title(n.timeline().as_ref().map(timeline)),
        "board" => or_title(n.board().as_ref().map(board)),
        "map" => or_title(n.map().as_ref().map(map)),
        "weather" => or_title(n.weather().as_ref().map(weather)),
        "audio" => or_title(n.audio().map(|a| vec![a.title])),
        "device" => or_title(n.device().map(|d| vec![d.name.unwrap_or(d.entity)])),
        "form" => or_title(n.form().as_ref().map(form)),
        "choices" => n.s("prompt").into_iter().chain(n.words("options")).collect(),
        "pick" => n.s("label").into_iter().chain(n.words("options")).collect(),
        "lanes" => {
            let row = |r: &Value| at(r, "label").into_iter().chain(r.get("items").and_then(Value::as_array).into_iter().flatten().filter_map(|i| at(i, "label").map(fill))).collect::<Vec<_>>();
            title().into_iter().chain(n.words("labels")).chain(items("rows").flat_map(row)).collect()
        }
        "draw" => n.s("caption").into_iter().chain(items("shapes").filter_map(|s| at(s, "text").or_else(|| at(s, "label")).map(fill))).collect(),
        // What it says is to be pressed, not to be read.
        "button" | "field" => Vec::new(),
        _ => title().into_iter().chain(n.s("label")).chain(kids(&n.kids)).collect(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixture() -> Value {
        serde_json::from_str(include_str!("../../../docs/fixtures/find-in-chat.json")).unwrap()
    }
    fn list(v: &Value) -> Vec<String> {
        v.as_array().unwrap().iter().map(|s| s.as_str().unwrap().to_owned()).collect()
    }
    fn marked(text: &str, at: &[Range<usize>]) -> String {
        let (mut out, mut from) = (String::new(), 0);
        for r in at {
            out += &format!("{}⟦{}⟧", &text[from..r.start], &text[r.clone()]);
            from = r.end;
        }
        out + &text[from..]
    }

    #[test]
    fn the_same_words_are_found() {
        for c in fixture()["marks"].as_array().unwrap() {
            let text = c["text"].as_str().unwrap();
            assert_eq!(marked(text, &Query::new(c["query"].as_str().unwrap()).ranges(text)), c["marked"].as_str().unwrap(), "{}", c["name"]);
        }
    }

    #[test]
    fn it_walks_from_the_newest_to_the_oldest() {
        for w in fixture()["walks"].as_array().unwrap() {
            let query = Query::new(w["query"].as_str().unwrap());
            let mut found = Found::default();
            for (i, step) in w["steps"].as_array().unwrap().iter().enumerate() {
                match step["do"].as_str().unwrap() {
                    "up" => found.up(),
                    "down" => found.down(),
                    _ => {
                        let lines: Vec<Line> = step["rows"].as_array().unwrap().iter().map(|r| Line { key: r[0].as_str().unwrap().to_owned(), pieces: list(&r[1]) }).collect();
                        found = search(&lines, &query, &found);
                    }
                }
                let older = match step["more"].as_str() {
                    Some("searching") => Older::Searching,
                    Some("saved") => Older::Saved,
                    Some(_) => Older::Failed,
                    None => Older::Done,
                };
                let name = format!("{}, step {i}", w["name"]);
                assert_eq!(line(&query, &found, older), step["line"].as_str().unwrap(), "{name}");
                let at = found.current().map(|m| serde_json::json!([m.key, m.piece, m.nth])).unwrap_or(Value::Null);
                assert_eq!(at, step["at"], "{name}");
            }
        }
    }

    #[test]
    fn a_match_is_found_among_what_is_drawn() {
        for c in fixture()["drawn"].as_array().unwrap() {
            let (query, drawn) = (Query::new(c["query"].as_str().unwrap()), list(&c["drawn"]));
            let m = Match { key: String::new(), piece: c["at"][0].as_u64().unwrap() as usize, nth: c["at"][1].as_u64().unwrap() as usize };
            let got = locate(&list(&c["pieces"]), &m, &query, &drawn).map(|(i, r)| serde_json::json!([i, marked(&drawn[i], &[r])])).unwrap_or(Value::Null);
            assert_eq!(got, c["found"], "{}", c["name"]);
        }
    }

    #[test]
    fn what_an_answer_says() {
        for c in fixture()["words"].as_array().unwrap() {
            assert_eq!(words(c["answer"].as_str().unwrap()), list(&c["words"]), "{}", c["name"]);
        }
    }
}
