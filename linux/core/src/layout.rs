//! The layout the assistant gives a profile's Home and side menu (the server's docs/apps.md,
//! section 9). Nothing in it can stop the app: what is unknown or wrong is left out, a layout
//! that took the app down is not drawn again, and the standard one is always a press away.

use std::collections::HashSet;
use std::path::{Path, PathBuf};

use serde_json::{json, Map, Value};
use sha2::{Digest, Sha256};

use crate::json::JsonExt;
use crate::live::Live;
use crate::rich_ui::{self, Ui};

pub const CHANGED: &str = "Layout changed";
pub const BROKEN: &str = "Your custom home couldn\u{2019}t be shown. This is the standard one.";
pub const BROKEN_NEW: &str = "The newest home couldn\u{2019}t be shown. This is the one before.";
pub const PAGE_CHANGED: &str = "Project page changed";
pub const PAGE_AS_BEFORE: &str = "The page is as it was before";
pub const PAGE_GONE: &str = "That page is no longer kept";
/// On a project's page without cards.
pub const ASK_FOR_CARD: &str = "Ask in a chat here for a card on this page.";
pub const AS_BEFORE: &str = "The layout is as it was before";
pub const BY_HEARTH: &str = "Written by Hearth";
pub const RESET: &str = "Back to the standard layout";
pub const WAS_RESET: &str = "The standard layout is back";
pub const HIDDEN: &str = "Hidden in the menu";
pub const OFFLINE: &str = "Couldn\u{2019}t reach the server";
pub const GONE: &str = "That layout is no longer kept";
pub const FAILED: &str = "Couldn\u{2019}t change it back";

const ACCENTS: [&str; 8] = ["Gold", "Orange", "Red", "Pink", "Purple", "Blue", "Teal", "Green"];
const NODES: [&str; 11] = ["text", "stat", "meter", "pairs", "list", "tags", "table", "chart", "timeline", "stack", "grid"];
const MAX_DEPTH: usize = 6;
const MAX_CHARS: usize = 12_000;

/// A part of the side menu that can be moved. Search, the profile, the Inbox and Settings are
/// not among them: they stand where they always do.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub enum Part {
    Projects,
    Chats,
    Files,
    Brain,
    Controls,
}

impl Part {
    pub const ALL: [Part; 5] = [Part::Projects, Part::Chats, Part::Files, Part::Brain, Part::Controls];

    pub fn label(self) -> &'static str {
        match self {
            Part::Projects => "Projects",
            Part::Chats => "Chats",
            Part::Files => "Files",
            Part::Brain => "Brain",
            Part::Controls => "Controls",
        }
    }

    fn is_list(self) -> bool {
        matches!(self, Part::Projects | Part::Chats)
    }
}

/// `order` names what comes first; `hidden` never holds Controls.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Menu {
    pub order: Vec<Part>,
    pub hidden: Vec<Part>,
}

impl Menu {
    /// The parts from top to bottom. The named ones come first, then the others as always; a page
    /// (Files, Brain, Controls) that would come after a list and was not placed there stands
    /// before the lists, where this app's menu has it: under many chats nobody finds it.
    pub fn parts(&self) -> Vec<Part> {
        let shown = |p: &Part| !self.hidden.contains(p);
        let mut parts: Vec<Part> = self.order.iter().copied().filter(shown).collect();
        let rest: Vec<Part> = Part::ALL.into_iter().filter(|p| !self.order.contains(p) && shown(p)).collect();
        let lead = parts.iter().take_while(|p| !p.is_list()).count();
        parts.splice(lead..lead, rest.iter().copied().filter(|p| !p.is_list()));
        parts.extend(rest.into_iter().filter(|p| p.is_list()));
        parts
    }
}

#[derive(Clone, Debug, PartialEq)]
pub struct Action {
    pub label: String,
    /// Goes in the message box, and is never sent by itself.
    pub prompt: String,
}

#[derive(Clone, Debug, PartialEq)]
pub enum Section {
    Actions(Vec<Action>),
    /// What the assistant wrote: words and figures only, nothing in it can be pressed.
    Card {
        id: String,
        title: String,
        ui: Box<Ui>,
        /// It keeps itself up to date: `ui` is without the server's line about that.
        live: Option<Live>,
    },
    Inbox(usize),
    Projects(usize),
    Chats(usize),
}

/// One layout as this app can draw it. Without `sections` Home is the standard one.
#[derive(Clone, Debug, PartialEq)]
pub struct Layout {
    /// `system`, `light` or `dark`.
    pub theme: Option<String>,
    /// The accent's name as Settings has it.
    pub accent: Option<String>,
    pub sections: Vec<Section>,
    pub menu: Option<Menu>,
}

/// What the assistant's tool says it did, for the card in the chat.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Change {
    pub profile: String,
    pub rev: i64,
    pub previous: i64,
    pub note: String,
    /// The project whose page it is. `None`: the profile's Home and menu.
    pub project: Option<String>,
}

/// `details` of the layout tool's result. New figures on a card are not a new layout.
pub fn change(details: &Value) -> Option<Change> {
    let project = match details.str_at("kind")? {
        "layout" => None,
        "page" => Some(details.str_at("projectId")?.to_owned()),
        _ => return None,
    };
    if details.str_at("action") != Some("set") {
        return None;
    }
    Some(Change { project, profile: details.str_at("profile")?.to_owned(), rev: details.i64_at("rev")?, previous: details.i64_at("previous")?, note: line(details, "note", 200).unwrap_or_default() })
}

/// The cards on one project's page. `rev` 0: nobody made one.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Page {
    pub rev: i64,
    pub cards: Vec<Section>,
}

impl Page {
    /// An answer about the page, or a `page.changed` event.
    pub fn from_json(v: &Value) -> Page {
        Page { rev: v.i64_at("rev").unwrap_or(0), cards: v.get("page").map(cards).unwrap_or_default() }
    }
}

/// The cards of a page's document: as many as come, for the server says how many there may be.
fn cards(doc: &Value) -> Vec<Section> {
    if doc.i64_at("v") != Some(1) {
        return Vec::new();
    }
    let mut seen = HashSet::new();
    let all = doc.arr_at("cards").iter().filter(|c| c.str_at("type") == Some("card"));
    all.filter(|c| seen.insert(c.str_at("id").unwrap_or("").to_owned())).filter_map(card).collect()
}

/// `None`: nothing at all can be made of it.
pub fn read(doc: &Value) -> Option<Layout> {
    if doc.i64_at("v") != Some(1) {
        return None;
    }
    let theme = doc.str_at("theme").filter(|t| ["system", "light", "dark"].contains(t)).map(str::to_owned);
    let accent = doc.str_at("accent").and_then(|a| ACCENTS.iter().find(|n| n.to_lowercase() == a)).map(|n| (*n).to_owned());
    let menu = doc.get("menu").and_then(menu);
    // Without a home the layout is about the rest: the menu and the colors.
    let mut understood = menu.is_some() || doc.get("home").is_none() && (theme.is_some() || accent.is_some());
    let (mut seen, mut cards, mut sections) = (HashSet::new(), 0, Vec::new());
    for s in doc.arr_at("home").iter().take(8) {
        let kind = s.str_at("type").unwrap_or("");
        let id = if kind == "card" { format!("card/{}", s.str_at("id").unwrap_or("")) } else { kind.to_owned() };
        if !seen.insert(id) {
            continue;
        }
        let limit = s.i64_at("limit").unwrap_or(5).clamp(1, 10) as usize;
        let section = match kind {
            // Known, with nothing to draw in this version.
            "apps" => {
                understood = true;
                None
            }
            "actions" => {
                understood = true;
                Some(actions(s)).filter(|a| !a.is_empty()).map(Section::Actions)
            }
            "card" => {
                cards += 1;
                (cards <= 4).then(|| card(s)).flatten()
            }
            "inbox" => Some(Section::Inbox(limit)),
            "projects" => Some(Section::Projects(limit)),
            "chats" => Some(Section::Chats(limit)),
            _ => None,
        };
        sections.extend(section);
    }
    (understood || !sections.is_empty()).then_some(Layout { theme, accent, sections, menu })
}

fn menu(o: &Value) -> Option<Menu> {
    let parts = |key: &str| {
        let mut all: Vec<Part> = Vec::new();
        for p in o.arr_at(key).iter().filter_map(|n| Part::ALL.into_iter().find(|p| n.as_str() == Some(&p.label().to_lowercase()))) {
            if !all.contains(&p) {
                all.push(p);
            }
        }
        all
    };
    let mut m = Menu { order: parts("order"), hidden: parts("hidden") };
    m.hidden.retain(|p| *p != Part::Controls);
    m.hidden.sort();
    (!m.order.is_empty() || !m.hidden.is_empty()).then_some(m)
}

/// One line without anything that cannot be seen, at most `max` long.
fn line(o: &Value, key: &str, max: usize) -> Option<String> {
    let seen = crate::approval::visible(o.str_at(key)?);
    let words: String = seen.split_whitespace().collect::<Vec<_>>().join(" ").chars().take(max).collect();
    (!words.is_empty()).then_some(words)
}

fn actions(s: &Value) -> Vec<Action> {
    // An app's shortcut opens an app, and there are none here.
    let all = s.arr_at("items").iter().take(6).filter(|a| a.get("app").is_none());
    all.filter_map(|a| Some(Action { label: line(a, "label", 24)?, prompt: line(a, "prompt", 500)? })).collect()
}

/// A card of a layout, of a project's page or of a chat.
pub(crate) fn card(s: &Value) -> Option<Section> {
    let id = s.str_at("id").filter(|i| !i.is_empty())?;
    let whole = s.get("ui")?;
    let drawn = |o: &Value, depth: usize| {
        let src = node(o, depth)?.to_string();
        rich_ui::parse("", &src).filter(|_| src.len() <= MAX_CHARS * 4)
    };
    // A live card is its block and a line for apps that do not know `live`. Anything else is
    // drawn as it came, that line too.
    let block = whole.get("children").and_then(Value::as_array).filter(|k| whole.str_at("type") == Some("stack") && k.len() == 2).map(|k| &k[0]);
    let live = s.get("live").and_then(Live::from_json).zip(block.and_then(|b| drawn(b, 2)));
    let (ui, live) = match live {
        Some((live, ui)) => (ui, Some(live)),
        None => (drawn(whole, 1)?, None),
    };
    Some(Section::Card { id: id.to_owned(), title: line(s, "title", 40).unwrap_or_default(), ui: Box::new(ui), live })
}

/// `o` without the pieces a card may not have: one that could be pressed, load a picture or open
/// something never gets in.
fn node(o: &Value, depth: usize) -> Option<Value> {
    let kind = o.str_at("type")?;
    if !NODES.contains(&kind) || depth > MAX_DEPTH {
        return None;
    }
    let mut out: Map<String, Value> = o.as_object()?.clone();
    match kind {
        "stack" | "grid" => {
            let kids: Vec<Value> = o.arr_at("children").iter().filter_map(|k| node(k, depth + 1)).collect();
            if kids.is_empty() {
                return None;
            }
            out.insert("children".into(), kids.into());
        }
        "table" => {
            let cell = |c: &Value| match c {
                Value::Null => json!(""),
                Value::Bool(b) => json!(if *b { "Yes" } else { "No" }),
                _ => c.clone(),
            };
            let rows: Vec<Value> = o.arr_at("rows").iter().map(|r| r.as_array().map(|r| r.iter().map(cell).collect()).unwrap_or_else(|| r.clone())).collect();
            out.insert("rows".into(), rows.into());
            // Its heads would be buttons.
            out.remove("sortable");
        }
        _ => {}
    }
    Some(Value::Object(out))
}

/// What this computer keeps of one profile's layout, so Home is right without a connection.
#[derive(Clone, Debug, Default, PartialEq)]
struct Kept {
    on: bool,
    rev: i64,
    doc: Option<Value>,
    /// The server's newest cannot be drawn; `doc` is the last that could.
    broken: bool,
    /// The person went back to the standard one, whether the server knows it yet or not.
    reset: bool,
    own_theme: bool,
    own_accent: bool,
    /// The layouts that took the app down.
    blocked: Vec<i64>,
}

impl Kept {
    fn json(&self) -> Value {
        json!({"on": self.on, "rev": self.rev, "doc": self.doc, "broken": self.broken, "reset": self.reset, "ownTheme": self.own_theme, "ownAccent": self.own_accent, "blocked": self.blocked})
    }

    fn of(v: &Value) -> Kept {
        let on = |k: &str| v.bool_at(k) == Some(true);
        Kept {
            on: on("on"),
            rev: v.i64_at("rev").unwrap_or(0),
            doc: v.get("doc").filter(|d| d.is_object()).cloned(),
            broken: on("broken"),
            reset: on("reset"),
            own_theme: on("ownTheme"),
            own_accent: on("ownAccent"),
            blocked: v.arr_at("blocked").iter().filter_map(Value::as_i64).collect(),
        }
    }
}

fn get(dir: &Path, name: &str) -> Option<String> {
    std::fs::read_to_string(dir.join(name)).ok()
}

fn put(dir: &Path, name: &str, text: &str) {
    let _ = std::fs::create_dir_all(dir);
    let new = dir.join(format!("{name}.new"));
    if std::fs::write(&new, text).is_ok() {
        let _ = std::fs::rename(&new, dir.join(name));
    }
}

const DRAWING: &str = "drawing";

/// The layout of the profile on screen. The assistant writes it; the person can go back.
#[derive(Default)]
pub struct Layouts {
    /// Where it is kept. `None` keeps nothing (a pretend server).
    dir: Option<PathBuf>,
    server: String,
    profile: String,
    kept: Kept,
    layout: Option<Layout>,
    /// Counts what changed by itself (an event, the person): an answer asked for before is old.
    turns: u64,
    /// Drawn in this run of the app without stopping it.
    sound: Vec<(String, i64, Option<Value>)>,
}

impl Layouts {
    /// A layout that was being drawn when the app went down last is not drawn again.
    pub fn open(dir: Option<PathBuf>, server: &str) -> Layouts {
        if let Some((dir, left)) = dir.as_ref().and_then(|d| Some((d, get(d, DRAWING)?))) {
            if let Some((name, rev)) = left.trim().split_once(' ').and_then(|(n, r)| Some((n, r.parse::<i64>().ok()?))) {
                if name.len() == 64 && name.chars().all(|c| c.is_ascii_hexdigit()) {
                    let file = format!("{name}.json");
                    let mut kept = Kept::of(&get(dir, &file).and_then(|t| serde_json::from_str(&t).ok()).unwrap_or_default());
                    kept.blocked.retain(|r| *r != rev);
                    kept.blocked.push(rev);
                    let over = kept.blocked.len().saturating_sub(20);
                    kept.blocked.drain(..over);
                    put(dir, &file, &kept.json().to_string());
                }
            }
            let _ = std::fs::remove_file(dir.join(DRAWING));
        }
        Layouts { dir, server: server.to_owned(), ..Layouts::default() }
    }

    fn name(&self) -> String {
        Sha256::digest(format!("{}\n{}", self.server, self.profile)).iter().map(|b| format!("{b:02x}")).collect()
    }

    /// Another profile: only what belongs to it shows from now on. True when it is another.
    pub fn turn(&mut self, profile: &str) -> bool {
        if self.profile == profile {
            return false;
        }
        self.profile = profile.to_owned();
        self.turns += 1;
        self.kept = Kept::of(&self.dir.as_ref().and_then(|d| get(d, &format!("{}.json", self.name()))).and_then(|t| serde_json::from_str(&t).ok()).unwrap_or_default());
        self.layout = self.kept.doc.as_ref().and_then(read);
        true
    }

    pub fn profile(&self) -> &str {
        &self.profile
    }

    pub fn turns(&self) -> u64 {
        self.turns
    }

    fn change(&mut self, new: Kept) {
        if new == self.kept {
            return;
        }
        if new.doc != self.kept.doc {
            self.layout = new.doc.as_ref().and_then(read);
        }
        self.kept = new;
        if let Some(dir) = &self.dir {
            put(dir, &format!("{}.json", self.name()), &self.kept.json().to_string());
        }
    }

    /// What the server has now. One that cannot be drawn leaves the last good one in place.
    pub fn accept(&mut self, rev: i64, doc: Option<&Value>) {
        let doc = doc.filter(|d| d.is_object());
        let good = doc.is_some_and(|d| read(d).is_some());
        let k = &self.kept;
        let same = rev == k.rev && doc.is_some();
        let new = Kept {
            on: true,
            rev: if doc.is_some() { rev } else { 0 },
            doc: if doc.is_none() || good { doc.cloned() } else { k.doc.clone() },
            broken: doc.is_some() && !good,
            reset: k.reset && same,
            own_theme: k.own_theme && same,
            own_accent: k.own_accent && same,
            blocked: k.blocked.clone(),
        };
        self.change(new);
    }

    /// `layout.changed` of the server. False when it is another profile's.
    pub fn pushed(&mut self, frame: &Value) -> bool {
        let Some(rev) = frame.i64_at("rev").filter(|_| frame.str_at("profile") == Some(self.profile.as_str())) else { return false };
        self.turns += 1;
        self.accept(rev, frame.get("layout"));
        true
    }

    /// The server has no layouts (any more): as if there had never been one.
    pub fn off(&mut self) {
        self.change(Kept { on: false, ..self.kept.clone() });
    }

    pub fn available(&self) -> bool {
        self.kept.on
    }

    fn is_blocked(&self) -> bool {
        self.kept.blocked.contains(&self.kept.rev)
    }

    /// The layout in use. `None`: the standard one.
    pub fn shown(&self) -> Option<&Layout> {
        self.layout.as_ref().filter(|_| self.kept.on && !self.kept.reset && !self.is_blocked())
    }

    /// There is something to go back from.
    pub fn custom(&self) -> bool {
        self.kept.on && !self.kept.reset && self.kept.rev != 0
    }

    pub fn rev(&self) -> i64 {
        self.kept.rev
    }

    /// The line for a layout that could not be shown, with the way back beside it.
    pub fn problem(&self) -> Option<&'static str> {
        let wrong = self.kept.on && !self.kept.reset && (self.kept.broken || self.is_blocked());
        wrong.then(|| if self.shown().is_some() { BROKEN_NEW } else { BROKEN })
    }

    /// The layout's theme and accent, unless the person has chosen since.
    pub fn look(&self) -> (Option<&str>, Option<&str>) {
        let l = self.shown();
        (l.and_then(|l| l.theme.as_deref()).filter(|_| !self.kept.own_theme), l.and_then(|l| l.accent.as_deref()).filter(|_| !self.kept.own_accent))
    }

    /// The person chose a theme or an accent: it stays until there is another layout.
    pub fn chose(&mut self, theme: bool, accent: bool) {
        let Some(l) = self.shown() else { return };
        let new = Kept { own_theme: self.kept.own_theme || theme && l.theme.is_some(), own_accent: self.kept.own_accent || accent && l.accent.is_some(), ..self.kept.clone() };
        self.change(new);
    }

    /// Back to the standard one, at once; the server is told when it can be. The layout that was
    /// left, for Undo.
    pub fn reset(&mut self) -> Option<i64> {
        if !self.custom() {
            return None;
        }
        self.turns += 1;
        self.change(Kept { reset: true, ..self.kept.clone() });
        Some(self.kept.rev)
    }

    /// The reset the server has not heard of: taking it back works without a connection. True
    /// when that was all there is to do here.
    pub fn take_back(&mut self, rev: i64) -> bool {
        let unsent = self.kept.reset && self.kept.rev == rev;
        if unsent {
            self.turns += 1;
            self.change(Kept { reset: false, ..self.kept.clone() });
        }
        unsent
    }

    /// The server still has the layout the person went back from (`rev` is its newest): it has to
    /// be told. A layout made since then stays.
    pub fn owes_reset(&self, rev: i64, has_layout: bool) -> bool {
        self.kept.reset && self.kept.rev == rev && has_layout
    }

    fn key(&self) -> (String, i64, Option<Value>) {
        (self.profile.clone(), self.kept.rev, self.kept.doc.clone())
    }

    /// This layout is about to be drawn: written down before the first time in this run.
    pub fn drawing(&self) {
        if let Some(dir) = self.dir.as_ref().filter(|_| self.shown().is_some() && !self.sound.contains(&self.key())) {
            put(dir, DRAWING, &format!("{} {}", self.name(), self.kept.rev));
        }
    }

    /// It has been on the screen, and the app is still here.
    pub fn drawn(&mut self) {
        let key = self.key();
        if self.sound.contains(&key) {
            return;
        }
        if self.sound.len() > 20 {
            self.sound.clear();
        }
        self.sound.push(key);
        if let Some(dir) = &self.dir {
            let _ = std::fs::remove_file(dir.join(DRAWING));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn doc() -> Value {
        json!({"v": 1, "theme": "dark", "accent": "teal", "home": [
            {"type": "actions", "items": [{"label": "Plan  my\nday", "prompt": "Plan my day"}, {"label": "Board", "app": "app_1"}, {"label": "", "prompt": "x"}]},
            {"type": "apps"},
            {"type": "card", "id": "water", "title": "Water", "ui": {"type": "stat", "label": "Fern", "value": "41", "unit": "%"}},
            {"type": "inbox", "limit": 3}, {"type": "inbox", "limit": 9}, {"type": "chats", "limit": 99}, {"type": "hologram"}]})
    }

    #[test]
    fn a_projects_page_is_its_cards_and_its_change_is_its_own() {
        let f: Value = serde_json::from_str(include_str!("../../../docs/fixtures/project-pages.json")).unwrap();
        let page = |k: &str| Page::from_json(&f[k]);
        let drawn = |p: &Page| -> Vec<Value> { p.cards.iter().map(|s| if let Section::Card { id, title, live, .. } = s { json!([id, title, live.is_some()]) } else { json!(null) }).collect() };
        assert_eq!((page("page").rev, json!(drawn(&page("page")))), (4, f["drawn"].clone()));
        assert_eq!(page("event"), page("page"), "the event brings the same");
        for n in f["none"].as_array().unwrap() {
            assert_eq!(Page::from_json(n).cards, []);
        }
        let ui = json!({"type": "text", "text": "x"});
        let mut many: Vec<Value> = (0..9).map(|i| json!({"type": "card", "id": format!("c{i}"), "ui": ui})).collect();
        many.extend([many[0].clone(), json!({"type": "inbox"}), json!(7), json!({"type": "card", "id": "no"})]);
        assert_eq!(cards(&json!({"v": 1, "cards": many})).len(), 9, "all that come, each once");
        assert_eq!(cards(&json!({"v": 2, "cards": many})), []);

        let Section::Card { live: Some(live), .. } = &page("archived").cards[0] else { panic!("a live card") };
        assert_eq!(live.at_rest(f["now"].as_i64().unwrap()), crate::live::Line { words: f["resting"].as_str().unwrap().into(), warns: false });
        let set = change(&f["set"]).unwrap();
        assert_eq!((set.project.as_deref(), set.rev, set.previous), (Some("prj_7f3a2c"), 4, 3));
        assert_eq!(change(&f["card_set"]), None);
        let mut whose = f["set"].clone();
        whose.as_object_mut().unwrap().remove("projectId");
        assert_eq!(change(&whose), None, "nobody knows which page");
        assert!(crate::projects::Features::from_json(&f["features"]).project_cards);
    }

    #[test]
    fn a_layout_is_read_without_the_parts_this_app_does_not_know() {
        let l = read(&doc()).unwrap();
        assert_eq!((l.theme.as_deref(), l.accent.as_deref()), (Some("dark"), Some("Teal")));
        assert_eq!(l.sections.len(), 4);
        assert_eq!(l.sections[0], Section::Actions(vec![Action { label: "Plan my day".into(), prompt: "Plan my day".into() }]));
        assert!(matches!(&l.sections[1], Section::Card { id, title, .. } if id == "water" && title == "Water"));
        assert_eq!(l.sections[2..], [Section::Inbox(3), Section::Chats(10)]);
    }

    #[test]
    fn nothing_known_is_no_layout_and_colors_or_a_menu_alone_are_one() {
        for no in [json!({"v": 2, "theme": "dark"}), json!({"v": 1}), json!({"v": 1, "theme": "dark", "home": [{"type": "hologram"}]}), json!({"v": 1, "menu": {"order": ["shelf"]}}), json!([]), json!(null)] {
            assert_eq!(read(&no), None, "{no}");
        }
        assert!(read(&json!({"v": 1, "accent": "red"})).unwrap().sections.is_empty());
        assert!(read(&json!({"v": 1, "home": [{"type": "apps"}]})).unwrap().sections.is_empty());
        assert_eq!(read(&json!({"v": 1, "menu": {"hidden": ["brain", "controls"]}})).unwrap().menu.unwrap().hidden, [Part::Brain]);
    }

    #[test]
    fn a_card_holds_nothing_that_can_be_pressed_or_loads() {
        let card = |ui: Value| read(&json!({"v": 1, "home": [{"type": "card", "id": "a", "ui": ui}]}));
        for no in [json!({"type": "button", "label": "Go", "send": "x"}), json!({"type": "image", "src": "https://example.com/a.png"}), json!({"type": "stack", "children": [{"type": "form"}]}), json!("text")] {
            assert_eq!(card(no.clone()), None, "{no}");
        }
        let l = card(json!({"type": "stack", "children": [{"type": "button", "label": "Go", "send": "x"}, {"type": "table", "columns": ["Day", "Done"], "rows": [["Mon", true], ["Tue", null]], "sortable": true}]})).unwrap();
        let Section::Card { ui, .. } = &l.sections[0] else { panic!() };
        assert_eq!(ui.root.kids.len(), 1);
        assert!(!ui.root.kids[0].b("sortable"));
        // Seven levels are one too many.
        let mut deep = json!({"type": "text", "text": "x"});
        for _ in 0..6 {
            deep = json!({"type": "stack", "children": [deep]});
        }
        assert_eq!(card(deep), None);
    }

    #[test]
    fn a_home_with_too_much_in_it_is_cut_to_what_fits() {
        let text = |t: String| json!({"type": "text", "text": t});
        let card = |id: usize, ui: Value| json!({"type": "card", "id": id.to_string(), "title": "T".repeat(60), "ui": ui});
        let mut kids: Vec<Value> = (0..30).map(|n| text(format!("Line {n}"))).collect();
        kids.insert(0, (0..9).fold(text("deep".into()), |kid, _| json!({"type": "stack", "children": [kid]})));
        let mut home: Vec<Value> = (0..6).map(|n| card(n, json!({"type": "stack", "children": kids}))).collect();
        home.extend([json!({"type": "inbox"}), json!({"type": "projects"}), json!({"type": "chats"})]);
        let l = read(&json!({"v": 1, "home": home})).unwrap();
        // Four cards of the first eight sections, and the two others among those.
        assert_eq!(l.sections.len(), 6);
        assert_eq!(l.sections[4..], [Section::Inbox(5), Section::Projects(5)]);
        let Section::Card { title, ui, .. } = &l.sections[0] else { panic!() };
        assert_eq!((title.chars().count(), ui.root.kids.len()), (40, 12));
        // Longer than any card may be: that one is left out, the rest stays.
        let l = read(&json!({"v": 1, "home": [card(1, json!({"type": "stack", "children": (0..9).map(|_| text("x".repeat(2000))).collect::<Vec<_>>()})), {"type": "chats"}]})).unwrap();
        assert_eq!(l.sections, [Section::Chats(5)]);
    }

    #[test]
    fn a_live_card_is_its_block_and_what_the_app_does_not_know_is_drawn_as_it_came() {
        let f: Value = serde_json::from_str(include_str!("../../../docs/fixtures/live-widgets.json")).unwrap();
        let read = |name: &str| match read(&json!({"v": 1, "home": [f["cards"][name]]})).unwrap().sections.remove(0) {
            Section::Card { ui, live, .. } => (ui, live),
            other => panic!("{other:?}"),
        };
        for (name, kind) in [("ok", "meter"), ("stale", "grid"), ("off", "stat"), ("graph", "chart")] {
            let (ui, live) = read(name);
            assert_eq!((ui.root.kind.as_str(), live.is_some()), (kind, true), "{name}");
        }
        for (name, kind) in [("removed", "text"), ("misfit", "text"), ("bareId", "text"), ("unknownState", "stack")] {
            let (ui, live) = read(name);
            assert_eq!((ui.root.kind.as_str(), live), (kind, None), "{name}");
        }
        // A block that this app cannot draw: the server's words are better than nothing.
        let odd = json!({"v": 1, "home": [{"type": "card", "id": "a", "live": f["cards"]["ok"]["live"], "ui": {"type": "stack", "children": [{"type": "globe"}, {"type": "text", "text": "Updated 2:05 PM"}]}}]});
        assert!(matches!(&super::read(&odd).unwrap().sections[0], Section::Card { live: None, .. }));
    }

    #[test]
    fn new_values_keep_the_way_back_as_it_is_and_the_kept_copy_has_its_age() {
        let f: Value = serde_json::from_str(include_str!("../../../docs/fixtures/live-widgets.json")).unwrap();
        let dir = tempfile::tempdir().unwrap();
        let open = || {
            let mut l = Layouts::open(Some(dir.path().to_owned()), "https://hearth.example.com");
            l.turn("personal");
            l
        };
        let mut doc = json!({"v": 1, "theme": "dark", "home": [f["cards"]["ok"]]});
        let mut l = open();
        l.accept(4, Some(&doc));
        l.chose(true, false);
        doc["home"][0]["ui"]["children"][0]["value"] = json!(55);
        doc["home"][0]["live"]["at"] = json!(1_798_053_000_000_i64);
        assert!(l.pushed(&json!({"type": "layout.changed", "profile": "personal", "rev": 4, "layout": doc})));
        assert_eq!((l.rev(), l.look().0), (4, None));
        let kept = open();
        let Section::Card { live: Some(live), .. } = &kept.shown().unwrap().sections[0] else { panic!() };
        assert_eq!(live.line(1_798_053_000_000 + 3 * 3_600_000, false).words, "Not connected · Updated 3 hr ago");
    }

    #[test]
    fn the_menu_has_the_named_parts_first_and_no_page_under_the_chats() {
        use Part::*;
        let m = |order: &[Part], hidden: &[Part]| Menu { order: order.to_vec(), hidden: hidden.to_vec() }.parts();
        assert_eq!(m(&[], &[Brain]), [Files, Controls, Projects, Chats]);
        assert_eq!(m(&[Files, Projects, Chats], &[Brain]), [Files, Controls, Projects, Chats]);
        assert_eq!(m(&[Chats], &[]), [Files, Brain, Controls, Chats, Projects]);
        assert_eq!(m(&[Chats, Files], &[Projects]), [Brain, Controls, Chats, Files]);
        assert_eq!(m(&[Controls, Brain], &[Files, Chats]), [Controls, Brain, Projects]);
    }

    #[test]
    fn what_the_person_chose_stays_until_there_is_another_layout() {
        let mut l = Layouts::default();
        l.turn("personal");
        l.accept(4, Some(&doc()));
        assert_eq!(l.look(), (Some("dark"), Some("Teal")));
        l.chose(false, true);
        assert_eq!(l.look(), (Some("dark"), None));
        // New content for a card keeps the rev: the choice stays.
        let mut card = doc();
        card["home"][2]["title"] = json!("Plants");
        assert!(l.pushed(&json!({"type": "layout.changed", "profile": "personal", "rev": 4, "layout": card})));
        assert_eq!(l.look().1, None);
        assert!(matches!(&l.shown().unwrap().sections[1], Section::Card { title, .. } if title == "Plants"));
        assert!(!l.pushed(&json!({"type": "layout.changed", "profile": "work", "rev": 5, "layout": doc()})));
        assert!(l.pushed(&json!({"type": "layout.changed", "profile": "personal", "rev": 5, "layout": doc()})));
        assert_eq!(l.look().1, Some("Teal"));
    }

    #[test]
    fn one_that_cannot_be_drawn_leaves_the_last_good_one() {
        let mut l = Layouts::default();
        l.turn("personal");
        l.accept(1, Some(&json!({"v": 7})));
        assert_eq!((l.shown(), l.problem(), l.custom()), (None, Some(BROKEN), true));
        l.accept(2, Some(&doc()));
        l.accept(3, Some(&json!({"v": 7})));
        assert!(l.shown().is_some() && l.problem() == Some(BROKEN_NEW));
        l.accept(0, None);
        assert_eq!((l.shown(), l.problem(), l.custom(), l.available()), (None, None, false, true));
        l.off();
        assert!(!l.available());
    }

    #[test]
    fn a_reset_shows_at_once_and_is_owed_until_the_server_has_it() {
        let mut l = Layouts::default();
        l.turn("personal");
        l.accept(4, Some(&doc()));
        assert_eq!(l.reset(), Some(4));
        assert_eq!((l.shown(), l.custom()), (None, false));
        assert_eq!(l.reset(), None);
        assert!(l.owes_reset(4, true) && !l.owes_reset(5, true) && !l.owes_reset(4, false));
        // Read again before the server knows it: still the standard one.
        l.accept(4, Some(&doc()));
        assert_eq!(l.shown(), None);
        assert!(l.take_back(4) && l.shown().is_some() && !l.take_back(4));
        l.reset();
        // Another layout was made meanwhile: that one shows.
        l.accept(5, Some(&doc()));
        assert!(l.shown().is_some());
    }

    #[test]
    fn it_is_kept_and_one_that_took_the_app_down_is_not_drawn_again() {
        let dir = tempfile::tempdir().unwrap();
        let open = || {
            let mut l = Layouts::open(Some(dir.path().to_owned()), "https://hearth.example.com");
            l.turn("personal");
            l
        };
        let mut l = open();
        l.accept(4, Some(&doc()));
        l.drawing();
        l.drawn();
        // Drawn well: it shows at the next start, without a connection.
        let l = open();
        assert!(l.shown().is_some());
        l.drawing();
        drop(l);
        // It went down in the middle of the drawing.
        let mut l = open();
        assert_eq!((l.shown(), l.problem()), (None, Some(BROKEN)));
        assert!(!dir.path().join(DRAWING).exists());
        l.accept(5, Some(&doc()));
        assert!(l.shown().is_some() && l.problem().is_none());
        // Nothing of the other profile or server.
        l.turn("work");
        assert!(l.shown().is_none() && !l.available());
    }

    #[test]
    fn only_a_whole_new_layout_is_a_change_to_undo() {
        let d = json!({"kind": "layout", "action": "set", "profile": "personal", "rev": 7, "previous": 6, "note": "Teal"});
        assert_eq!(change(&d), Some(Change { profile: "personal".into(), rev: 7, previous: 6, note: "Teal".into(), project: None }));
        assert_eq!(change(&json!({"kind": "layout", "action": "card_set", "profile": "personal", "rev": 7, "previous": 7})), None);
        assert_eq!(change(&json!({"kind": "app", "action": "set"})), None);
    }
}
