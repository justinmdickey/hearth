//! What Hearth keeps in a profile: what it remembers, its notes and its skills (Brain), and
//! what it does on its own (automations). One shape for all of them, the rules for showing and
//! changing them, and what is sent. The words are those of the phone app.

use serde_json::{json, Value};

use crate::api::ApiError;
use crate::json::JsonExt;

/// The parts of the Brain page, in its order.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, Default)]
pub enum Kind {
    #[default]
    Memory,
    Knowledge,
    Skills,
}

impl Kind {
    pub const ALL: [Kind; 3] = [Kind::Memory, Kind::Knowledge, Kind::Skills];

    pub fn label(self) -> &'static str {
        ["Memory", "Knowledge", "Skills"][self as usize]
    }

    /// Its name in the server's addresses.
    pub fn wire(self) -> &'static str {
        ["memory", "knowledge", "skills"][self as usize]
    }

    pub fn none_yet(self) -> &'static str {
        ["Nothing remembered yet", "No notes yet", "No skills yet"][self as usize]
    }

    /// Its list did not come.
    pub fn failed(self) -> &'static str {
        ["Couldn’t load the memory", "Couldn’t load the notes", "Couldn’t load the skills"][self as usize]
    }

    /// What one of them is called where a new one is made.
    pub fn new_one(self) -> &'static str {
        ["Remember", "New note", "New skill"][self as usize]
    }

    /// What the line about it is called; a memory has none to edit.
    pub fn about(self) -> Option<&'static str> {
        [None, Some("About"), Some("Does")][self as usize]
    }
}

/// One memory, note or skill.
#[derive(Clone, Debug, PartialEq, Default)]
pub struct Item {
    pub id: String,
    pub name: String,
    pub about: String,
    pub text: String,
    /// The type of a memory: preference, person, project, fact, reference or another.
    pub group: String,
    /// A skill that is switched off stays, and is not used.
    pub on: bool,
}

impl Item {
    pub fn from_json(kind: Kind, v: &Value) -> Option<Item> {
        let s = |key: &str| v.str_at(key).unwrap_or("").to_owned();
        let mut item = Item { id: v.str_at("id").filter(|id| !id.is_empty())?.to_owned(), name: s("name"), about: s("description"), text: s("body"), group: String::new(), on: v.bool_at("enabled") != Some(false) };
        if kind == Kind::Memory {
            item.group = Some(s("type")).filter(|t| !t.trim().is_empty()).unwrap_or_else(|| "fact".to_owned());
            if item.text.trim().is_empty() {
                item.text = if item.about.trim().is_empty() { item.name.clone() } else { item.about.clone() };
            }
        }
        Some(item)
    }

    /// The words of its row: what it is, and a line about it.
    pub fn row(&self, kind: Kind) -> (String, String) {
        match kind {
            Kind::Memory => (self.text.split_whitespace().collect::<Vec<_>>().join(" "), String::new()),
            _ => (self.name.clone(), self.about.clone()),
        }
    }

    /// What the server is sent. `was` is the one it has now.
    pub fn to_json(&self, kind: Kind, was: Option<&Item>) -> Value {
        match kind {
            Kind::Memory => {
                let same = was.is_some_and(|w| w.text == self.text);
                let name = if self.name.trim().is_empty() { name_from(&self.text) } else { self.name.clone() };
                let group = if self.group.is_empty() { "fact" } else { &self.group };
                // Left empty the server takes the line about it from the text, which is right
                // when the text is another one now.
                json!({ "name": name, "body": self.text, "type": group, "description": if same { self.about.as_str() } else { "" } })
            }
            Kind::Knowledge => json!({ "name": self.name.trim(), "description": self.about, "body": self.text }),
            Kind::Skills => json!({ "name": self.name.trim(), "description": self.about, "body": self.text, "enabled": self.on }),
        }
    }

    /// Why it cannot be saved as it is.
    pub fn problem(&self, kind: Kind) -> Option<&'static str> {
        match kind {
            Kind::Memory if self.text.trim().is_empty() => Some("Write what to remember"),
            Kind::Knowledge | Kind::Skills if self.name.trim().is_empty() => Some("Give it a name"),
            _ => None,
        }
    }

    fn holds(&self, words: &str) -> bool {
        [&self.name, &self.about, &self.text].iter().any(|t| t.to_lowercase().contains(words))
    }
}

/// The name of a memory made here: its first line.
fn name_from(text: &str) -> String {
    let line: String = text.trim().lines().next().unwrap_or("").chars().take(60).collect();
    if line.trim().is_empty() {
        "memory".to_owned()
    } else {
        line
    }
}

/// How a save ended when the server answered.
#[derive(Clone, Debug, PartialEq)]
pub enum Saved {
    Done(Item),
    /// Its text was changed somewhere else since it was opened. Nothing was written; this is
    /// the text there now, with its version.
    Changed {
        text: String,
        version: String,
    },
}

/// A version of a text that somebody else saved.
type Theirs = (String, String);

/// One memory, note or skill being read and edited. What is typed is kept until it is saved
/// or thrown away, and a text that changed on the server meanwhile is never overwritten unseen.
#[derive(Clone, Debug, PartialEq)]
pub struct Edit {
    pub kind: Kind,
    /// As the server has it; `None` for a new one.
    pub was: Option<Item>,
    pub now: Item,
    /// The version of the server's text that `was` holds; unknown until it was read.
    base: Option<String>,
    /// The other text, and its version, when it changed somewhere else.
    pub theirs: Option<Theirs>,
    pub saving: bool,
    pub problem: Option<String>,
}

impl Edit {
    pub fn open(kind: Kind, item: &Item) -> Edit {
        Edit { kind, was: Some(item.clone()), now: item.clone(), base: None, theirs: None, saving: false, problem: None }
    }

    pub fn new(kind: Kind) -> Edit {
        Edit { kind, was: None, now: Item { on: true, ..Item::default() }, base: None, theirs: None, saving: false, problem: None }
    }

    /// Whether something is typed that is not saved.
    pub fn dirty(&self) -> bool {
        match &self.was {
            Some(was) => *was != self.now,
            None => [&self.now.name, &self.now.about, &self.now.text].iter().any(|t| !t.trim().is_empty()),
        }
    }

    /// The server's newest arrived. What is typed here stays.
    pub fn read(&mut self, item: Item, version: String) {
        if self.saving {
            return;
        }
        if !self.dirty() {
            self.now = item.clone();
        } else if self.was.as_ref().is_some_and(|w| w.text != item.text) && self.now.text != item.text {
            self.theirs = Some((item.text, version));
            return;
        }
        self.was = Some(item);
        self.base = Some(version);
    }

    pub fn can_save(&self) -> bool {
        self.dirty() && !self.saving && self.theirs.is_none()
    }

    /// Starts saving: what to send, what the server had, and the version it is based on.
    pub fn save(&mut self) -> Option<(Item, Option<Item>, Option<String>)> {
        if !self.can_save() {
            return None;
        }
        self.problem = self.now.problem(self.kind).map(str::to_owned);
        if self.problem.is_some() {
            return None;
        }
        self.saving = true;
        Some((self.now.clone(), self.was.clone(), self.base.clone()))
    }

    /// The answer to `sent`. True when it is saved.
    pub fn saved(&mut self, sent: &Item, got: Result<Saved, ApiError>) -> bool {
        self.saving = false;
        match got {
            Ok(Saved::Done(item)) => {
                // Typed on while it was saved: that is the next edit.
                if self.now == *sent {
                    self.now = item.clone();
                } else {
                    self.now.id.clone_from(&item.id);
                }
                self.was = Some(item);
                // The new text has another version; it is read again.
                self.base = None;
                return true;
            }
            Ok(Saved::Changed { text, version }) => self.theirs = Some((text, version)),
            Err(e) => self.problem = Some(problem(&e)),
        }
        false
    }

    /// The person saw the other text. Theirs takes the place of the one typed here, or stays
    /// the one to save over.
    pub fn choose(&mut self, mine: bool) {
        let Some((text, version)) = self.theirs.take() else { return };
        if !mine {
            self.now.text.clone_from(&text);
        }
        if let Some(was) = &mut self.was {
            was.text = text;
        }
        self.base = Some(version);
    }

    pub fn discard(&mut self) {
        *self = self.was.as_ref().map_or_else(|| Edit::new(self.kind), |was| Edit { base: self.base.clone(), ..Edit::open(self.kind, was) });
    }
}

/// What is known of one profile's brain, and what is asked for.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Brain {
    pub profile: String,
    pub tab: Kind,
    pub query: String,
    lists: [Vec<Item>; 3],
    pub loaded: bool,
    pub offline: bool,
    /// The memory, note or skill deleted last, for Undo.
    pub gone: Option<(Kind, Item)>,
    /// One line about what went wrong, for a moment.
    pub note: Option<String>,
}

/// A part of the list: its heading, empty for none, and its rows.
pub type Part = (String, Vec<Item>);

impl Brain {
    pub fn of(profile: &str) -> Brain {
        Brain { profile: profile.to_owned(), ..Brain::default() }
    }

    pub fn read(&mut self, lists: [Vec<Item>; 3]) {
        self.lists = lists;
        self.loaded = true;
        self.offline = false;
    }

    pub fn count(&self, kind: Kind) -> usize {
        self.lists[kind as usize].len()
    }

    pub fn find(&self, kind: Kind, id: &str) -> Option<&Item> {
        self.lists[kind as usize].iter().find(|i| i.id == id)
    }

    /// The rows of the open part. Memories stand by their type, in the phone's order.
    pub fn parts(&self) -> Vec<Part> {
        let words = self.query.trim().to_lowercase();
        let found: Vec<Item> = self.lists[self.tab as usize].iter().filter(|i| words.is_empty() || i.holds(&words)).cloned().collect();
        if found.is_empty() {
            return Vec::new();
        }
        if self.tab != Kind::Memory {
            return vec![(String::new(), found)];
        }
        const ORDER: [(&str, &str); 5] = [("preference", "Preferences"), ("person", "People"), ("project", "Projects"), ("fact", "Facts"), ("reference", "References")];
        let place = |g: &str| ORDER.iter().position(|o| o.0 == g).unwrap_or(ORDER.len());
        let mut parts: Vec<(String, Vec<Item>)> = Vec::new();
        for item in found {
            match parts.iter_mut().find(|p| p.0 == item.group) {
                Some(part) => part.1.push(item),
                None => parts.push((item.group.clone(), vec![item])),
            }
        }
        parts.sort_by_key(|p| place(&p.0));
        for part in &mut parts {
            part.0 = ORDER.iter().find(|o| o.0 == part.0).map_or_else(|| capital(&part.0), |o| o.1.to_owned());
        }
        parts
    }

    /// What stands in place of the list when there are no rows.
    pub fn quiet(&self) -> Option<&'static str> {
        if !self.loaded {
            return self.offline.then_some(self.tab.failed());
        }
        self.parts().is_empty().then(|| if self.count(self.tab) == 0 { self.tab.none_yet() } else { "No results" })
    }

    /// One was saved: it takes its place, or the end when it is new.
    pub fn saved(&mut self, kind: Kind, item: Item) {
        let list = &mut self.lists[kind as usize];
        match list.iter_mut().find(|i| i.id == item.id) {
            Some(old) => *old = item,
            None => list.push(item),
        }
    }

    /// Takes it off the list and keeps it for Undo.
    pub fn deleted(&mut self, kind: Kind, id: &str) {
        let list = &mut self.lists[kind as usize];
        if let Some(at) = list.iter().position(|i| i.id == id) {
            self.gone = Some((kind, list.remove(at)));
        }
    }
}

fn capital(s: &str) -> String {
    let mut c = s.chars();
    c.next().map_or_else(String::new, |f| f.to_uppercase().chain(c).collect())
}

/// One line about a call that failed.
pub fn problem(e: &ApiError) -> String {
    match e {
        ApiError::Server { status: 404, .. } => "It is not there any more".to_owned(),
        ApiError::Server { status: 413, .. } => "That’s too long".to_owned(),
        _ => e.plain(),
    }
}

/// Something Hearth does on its own.
#[derive(Clone, Debug, PartialEq, Default)]
pub struct Automation {
    pub id: String,
    pub name: String,
    /// When it runs, in the server's words.
    pub when: String,
    /// Five fields of cron; empty for one that runs once.
    pub schedule: String,
    /// The local time of one that runs once.
    pub once: Option<String>,
    /// It only says its text, to the person; nothing runs.
    pub remind: bool,
    /// One that runs once has had its time.
    pub done: bool,
    pub prompt: String,
    /// Tells only when something is wrong.
    pub only_problems: bool,
    pub on: bool,
    pub failed: bool,
    /// Its chat; none until it has run.
    pub chat: Option<String>,
}

impl Automation {
    pub fn from_json(v: &Value) -> Option<Automation> {
        let s = |key: &str| v.str_at(key).unwrap_or("").to_owned();
        Some(Automation {
            id: v.str_at("id").filter(|id| !id.is_empty())?.to_owned(),
            name: s("name"),
            when: s("whenText"),
            schedule: s("schedule"),
            once: v.str_at("once").map(str::to_owned),
            remind: v.str_at("action") == Some("remind"),
            done: v.val_at("done").is_some_and(|d| !d.is_null() && *d != json!(false)),
            prompt: s("prompt"),
            only_problems: v.str_at("tell") == Some("problems"),
            on: v.bool_at("enabled") == Some(true),
            failed: v.str_at("lastStatus").is_some_and(|s| s.starts_with("error")),
            chat: v.str_at("chatId").map(str::to_owned),
        })
    }

    /// When it runs, in few words.
    pub fn when_line(&self) -> String {
        if self.done {
            return self.when.clone();
        }
        let when = Schedule::parse(&self.schedule).map_or_else(|| self.when.clone(), |s| s.words());
        // "Not sent · Friday" after "Failed" says it twice.
        let when = if self.failed && self.once.is_some() { when.split_once("· ").map_or(when.clone(), |(_, t)| t.to_owned()) } else { when };
        match (self.failed, when.is_empty()) {
            (true, true) => "Failed".to_owned(),
            (true, false) => format!("Failed · {when}"),
            (false, true) => "Not set".to_owned(),
            (false, false) => when,
        }
    }

    /// Only what a person changed here. A time that this app does not show as days and an hour
    /// is not in it, so it stays as it is.
    pub fn changes(&self, was: &Automation) -> Value {
        let mut out = serde_json::Map::new();
        if self.name != was.name {
            out.insert("name".into(), json!(self.name.trim()));
        }
        if self.prompt != was.prompt {
            out.insert("prompt".into(), json!(self.prompt));
        }
        if self.on != was.on {
            out.insert("enabled".into(), json!(self.on));
        }
        if self.only_problems != was.only_problems {
            out.insert("tell".into(), json!(if self.only_problems { "problems" } else { "always" }));
        }
        // One that runs once keeps its time: both together are refused.
        if self.schedule != was.schedule && self.once.is_none() {
            out.insert("schedule".into(), json!(self.schedule));
        }
        Value::Object(out)
    }

    pub fn problem(&self) -> Option<&'static str> {
        if self.name.trim().is_empty() {
            Some("Give it a name")
        } else if self.prompt.trim().is_empty() {
            Some(if self.remind { "Write what it says" } else { "Say what it should do" })
        } else {
            None
        }
    }
}

/// Some days of the week at one time. Other cron lines (every 15 minutes, a day of the month)
/// are not one: they are shown in the server's words. Monday is 0.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Schedule {
    pub days: [bool; 7],
    pub hour: u8,
    pub minute: u8,
}

pub const DAYS: [&str; 7] = ["Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"];
pub const EVERY_DAY: [bool; 7] = [true; 7];
pub const WEEKDAYS: [bool; 7] = [true, true, true, true, true, false, false];
const WEEKENDS: [bool; 7] = [false, false, false, false, false, true, true];

impl Default for Schedule {
    fn default() -> Schedule {
        Schedule { days: EVERY_DAY, hour: 8, minute: 0 }
    }
}

impl Schedule {
    pub fn parse(cron: &str) -> Option<Schedule> {
        let f: Vec<&str> = cron.split_whitespace().collect();
        let [minute, hour, "*", "*", on] = f[..] else { return None };
        let minute = minute.parse().ok().filter(|m| *m < 60)?;
        let hour = hour.parse().ok().filter(|h| *h < 24)?;
        let mut days = [false; 7];
        if on == "*" {
            days = EVERY_DAY;
        } else {
            for part in on.split(',') {
                let (from, to) = part.split_once('-').unwrap_or((part, part));
                let (from, to): (usize, usize) = (from.parse().ok()?, to.parse().ok()?);
                if from > to || to > 7 {
                    return None;
                }
                // Cron counts from Sunday, as 0 and as 7.
                (from..=to).for_each(|d| days[(d + 6) % 7] = true);
            }
        }
        Some(Schedule { days, hour, minute })
    }

    pub fn cron(&self) -> String {
        let days = match self.days {
            EVERY_DAY => "*".to_owned(),
            WEEKDAYS => "1-5".to_owned(),
            days => (0..7).filter(|d| days[*d]).map(|d| ((d + 1) % 7).to_string()).collect::<Vec<_>>().join(","),
        };
        format!("{} {} * * {days}", self.minute, self.hour)
    }

    pub fn words(&self) -> String {
        let on: Vec<usize> = (0..7).filter(|d| self.days[*d]).collect();
        let days = match (self.days, &on[..]) {
            (EVERY_DAY, _) => "Every day".to_owned(),
            (WEEKDAYS, _) => "Weekdays".to_owned(),
            (WEEKENDS, _) => "Weekends".to_owned(),
            (_, [one]) => DAYS[*one].to_owned(),
            _ => on.iter().map(|d| &DAYS[*d][..3]).collect::<Vec<_>>().join(", "),
        };
        format!("{days} · {}", self.time())
    }

    /// "8:00 AM".
    pub fn time(&self) -> String {
        let hour = if self.hour.is_multiple_of(12) { 12 } else { self.hour % 12 };
        format!("{hour}:{:02} {}", self.minute, if self.hour < 12 { "AM" } else { "PM" })
    }

    /// Reads a time as people type it: "8", "8:30", "8:30 pm", "20:30".
    pub fn read_time(s: &str) -> Option<(u8, u8)> {
        let s = s.trim().to_lowercase().replace('.', "");
        let (digits, half) = match (s.strip_suffix("am").or(s.strip_suffix('a')), s.strip_suffix("pm").or(s.strip_suffix('p'))) {
            (Some(d), _) => (d, Some(0)),
            (_, Some(d)) => (d, Some(12)),
            _ => (s.as_str(), None),
        };
        let (h, m) = digits.trim().split_once(':').unwrap_or((digits.trim(), "00"));
        if h.is_empty() || m.len() != 2 || !h.chars().chain(m.chars()).all(|c| c.is_ascii_digit()) {
            return None;
        }
        let (h, m): (u8, u8) = (h.parse().ok()?, m.parse().ok()?);
        let h = match half {
            Some(half) if (1..=12).contains(&h) => h % 12 + half,
            Some(_) => return None,
            None => h,
        };
        (h < 24 && m < 60).then_some((h, m))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn memory(id: &str, group: &str, text: &str) -> Item {
        Item::from_json(Kind::Memory, &json!({ "id": id, "type": group, "body": text, "name": id })).unwrap()
    }

    #[test]
    fn memories_stand_by_type_and_are_found_by_any_word() {
        let mut b = Brain::of("personal");
        assert_eq!(b.quiet(), None, "nothing is said before the answer");
        b.offline = true;
        assert_eq!(b.quiet(), Some("Couldn’t load the memory"));
        b.read([vec![memory("a", "fact", "The shed key hangs left"), memory("b", "recipe", "Rye, 70%"), memory("c", "preference", "Metric units"), memory("d", "fact", "Two bikes")], Vec::new(), Vec::new()]);
        let shown = |b: &Brain| b.parts().iter().map(|p| (p.0.clone(), p.1.iter().map(|i| i.id.clone()).collect::<String>())).collect::<Vec<_>>();
        assert_eq!(shown(&b), [("Preferences".into(), "c".into()), ("Facts".into(), "ad".into()), ("Recipe".into(), "b".to_owned())]);
        b.query = " SHED ".into();
        assert_eq!(shown(&b), [("Facts".into(), "a".to_owned())]);
        b.query = "boat".into();
        assert_eq!(b.quiet(), Some("No results"));
        b.tab = Kind::Skills;
        assert_eq!(b.quiet(), Some("No skills yet"));
    }

    #[test]
    fn an_edited_memory_gets_a_new_line_about_it_and_keeps_the_rest() {
        let was = Item::from_json(Kind::Memory, &json!({ "id": "units", "name": "Units", "description": "Likes metric", "body": "Metric units", "type": "preference" })).unwrap();
        assert_eq!(was.to_json(Kind::Memory, Some(&was)), json!({ "name": "Units", "body": "Metric units", "type": "preference", "description": "Likes metric" }));
        let now = Item { text: "Metric units, except for tires".into(), ..was.clone() };
        assert_eq!(now.to_json(Kind::Memory, Some(&was))["description"], "");
        let new = Item { text: "Has two bikes\nOne is red".into(), ..Item::default() };
        assert_eq!(new.to_json(Kind::Memory, None), json!({ "name": "Has two bikes", "body": "Has two bikes\nOne is red", "type": "fact", "description": "" }));
        assert_eq!(Item::default().problem(Kind::Memory), Some("Write what to remember"));
        assert_eq!((Item::default().problem(Kind::Skills), new.problem(Kind::Memory)), (Some("Give it a name"), None));
        // One with no text of its own shows what it has.
        assert_eq!(Item::from_json(Kind::Memory, &json!({ "id": "x", "name": "Shed", "body": " " })).unwrap().text, "Shed");
    }

    #[test]
    fn what_is_typed_survives_the_news_and_a_failed_save() {
        let note = |text: &str| Item { id: "tools".into(), name: "Tools".into(), text: text.into(), on: true, ..Item::default() };
        let mut e = Edit::open(Kind::Knowledge, &note("One"));
        assert!(!e.dirty() && e.save().is_none());
        e.read(note("Two"), "2".into());
        assert_eq!((e.now.text.as_str(), e.dirty()), ("Two", false), "nothing typed: the newest is shown");
        e.now.text = "Mine".into();
        assert_eq!(e.save().unwrap().2.as_deref(), Some("2"));
        assert!(e.save().is_none(), "once at a time");
        assert!(!e.saved(&note("Mine"), Err(ApiError::Unreachable)));
        assert!(e.problem.is_some() && e.now.text == "Mine" && e.can_save());
        // Somebody else saves another text: the person has to choose.
        e.read(note("Theirs"), "3".into());
        assert_eq!((e.now.text.as_str(), e.can_save(), e.theirs.clone()), ("Mine", false, Some(("Theirs".to_owned(), "3".to_owned()))));
        let mut other = e.clone();
        other.choose(false);
        assert_eq!((other.now.text.as_str(), other.dirty()), ("Theirs", false));
        e.choose(true);
        assert_eq!(e.save().unwrap(), (note("Mine"), Some(note("Theirs")), Some("3".to_owned())));
        // Typed on while it was on its way.
        e.now.text = "Mine, and more".into();
        assert!(e.saved(&note("Mine"), Ok(Saved::Done(note("Mine")))));
        assert_eq!((e.now.text.as_str(), e.dirty()), ("Mine, and more", true));
        e.discard();
        assert_eq!(e.now, note("Mine"));
        let mut new = Edit::new(Kind::Skills);
        assert!(!new.dirty() && new.save().is_none());
        new.now.text = "Steps".into();
        assert!(new.save().is_none() && new.problem.as_deref() == Some("Give it a name"));
    }

    #[test]
    fn a_deleted_one_can_come_back_with_everything() {
        let mut b = Brain::of("personal");
        b.read([vec![memory("a", "fact", "One")], Vec::new(), Vec::new()]);
        b.deleted(Kind::Memory, "a");
        assert_eq!((b.count(Kind::Memory), b.gone.clone()), (0, Some((Kind::Memory, memory("a", "fact", "One")))));
        let (kind, item) = b.gone.take().unwrap();
        b.saved(kind, item);
        assert_eq!(b.find(Kind::Memory, "a").unwrap().text, "One");
        b.saved(Kind::Memory, memory("a", "fact", "Two"));
        assert_eq!((b.count(Kind::Memory), b.find(Kind::Memory, "a").unwrap().text.as_str()), (1, "Two"));
    }

    #[test]
    fn one_that_runs_once_is_said_in_the_servers_words_and_keeps_its_time() {
        let once = |more: Value| {
            let mut v = json!({ "id": "b", "name": "Bank", "once": "2026-03-06T09:00", "action": "remind", "done": null, "schedule": "", "whenText": "Friday, March 6 at 9:00 AM", "prompt": "Call the bank", "enabled": true });
            more.as_object().unwrap().iter().for_each(|(k, x)| v[k] = x.clone());
            Automation::from_json(&v).unwrap()
        };
        let was = once(json!({}));
        assert_eq!((was.when_line().as_str(), was.remind, was.done), ("Friday, March 6 at 9:00 AM", true, false));
        let done = once(json!({ "done": 1772805600123i64, "whenText": "Done · Friday, March 6 at 9:00 AM" }));
        assert_eq!((done.when_line().as_str(), done.done), ("Done · Friday, March 6 at 9:00 AM", true));
        assert_eq!(once(json!({ "lastStatus": "error: x", "whenText": "Not sent · Friday" })).when_line(), "Failed · Friday");
        let mut now = was.clone();
        now.prompt = "Call them".into();
        now.schedule = "0 8 * * *".into();
        assert_eq!(now.changes(&was), json!({ "prompt": "Call them" }));
        now.prompt = " ".into();
        assert_eq!(now.problem(), Some("Write what it says"));
    }

    #[test]
    fn schedules_are_read_said_and_written() {
        for (cron, words, again) in [
            ("0 8 * * *", "Every day · 8:00 AM", "0 8 * * *"),
            ("30 0 * * 1-5", "Weekdays · 12:30 AM", "30 0 * * 1-5"),
            ("5 12 * * 0,6", "Weekends · 12:05 PM", "5 12 * * 6,0"),
            ("0 18 * * 7", "Sunday · 6:00 PM", "0 18 * * 0"),
            ("0 18 * * 1,3", "Mon, Wed · 6:00 PM", "0 18 * * 1,3"),
            ("0 7 * * 0-6", "Every day · 7:00 AM", "0 7 * * *"),
        ] {
            let s = Schedule::parse(cron).unwrap_or_else(|| panic!("{cron}"));
            assert_eq!((s.words().as_str(), s.cron().as_str()), (words, again), "{cron}");
        }
        for other in ["*/15 * * * *", "0 8 1 * *", "0 24 * * *", "60 8 * * *", "0 8 * * 5-1", "0 8 * * 8", "", "0 8 * *"] {
            assert_eq!(Schedule::parse(other), None, "{other}");
        }
    }

    #[test]
    fn a_time_is_read_as_people_type_it() {
        for (typed, is) in [("8", (8, 0)), ("8:30", (8, 30)), (" 8:30 PM ", (20, 30)), ("12 am", (0, 0)), ("12:15 p.m.", (12, 15)), ("20:05", (20, 5)), ("7a", (7, 0))] {
            assert_eq!(Schedule::read_time(typed), Some(is), "{typed}");
        }
        for wrong in ["", "25", "13 pm", "8:3", "8:60", "noon", "0 am", "+8"] {
            assert_eq!(Schedule::read_time(wrong), None, "{wrong}");
        }
    }

    #[test]
    fn only_what_changed_is_sent_for_an_automation() {
        let was = Automation::from_json(&json!({ "id": "m", "name": "Mornings", "schedule": "*/15 * * * *", "whenText": "Every 15 minutes", "prompt": "Look", "enabled": true, "tell": "problems", "lastStatus": "error: no", "once": null }))
            .unwrap();
        assert_eq!((was.when_line().as_str(), was.only_problems, was.once.clone()), ("Failed · Every 15 minutes", true, None));
        let mut now = was.clone();
        now.on = false;
        assert_eq!(now.changes(&was), json!({ "enabled": false }), "its own time is not touched");
        now.schedule = Schedule::default().cron();
        now.only_problems = false;
        assert_eq!(now.changes(&was), json!({ "enabled": false, "schedule": "0 8 * * *", "tell": "always" }));
        now.prompt = " ".into();
        assert_eq!(now.problem(), Some("Say what it should do"));
    }
}
