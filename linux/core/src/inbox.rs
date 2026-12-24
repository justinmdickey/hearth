//! The Inbox: one list per profile of the chats that want something from the person. The same
//! rules and words as the phone (its `InboxLogic` and `InboxRepository`), without a screen and
//! without a connection: the caller makes the calls and says how they ended.

use std::collections::HashSet;

use serde_json::Value;

use crate::api::ChatSummary;
use crate::approval::{cut, length, visible};
use crate::chat_list::{civil, local_day, when_label};
use crate::json::JsonExt;
use crate::questions::{Question, Questions};

/// The most lines a row shows of a command; a longer one says how many more there are.
pub const LINES: i32 = 6;
pub const PART_HINT: &str = "Open to read all of it";
pub const OFFLINE: &str = "Couldn’t reach the server";
/// How long Undo is there, and so how long a settle or snooze is held back.
pub const HOLD: std::time::Duration = std::time::Duration::from_secs(4);
const MINUTE: i64 = 60_000;
const DAY: i64 = 86_400_000;

/// Where a chat stands in the Inbox (`inbox` of a chat object). `None` on a chat: not in it.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Mark {
    pub state: String,
    pub reason: String,
    pub since: i64,
    pub snoozed_until: Option<i64>,
}

impl Mark {
    pub fn from_json(v: Option<&Value>) -> Option<Mark> {
        let v = v?;
        let state = v.str_at("state").filter(|s| !s.is_empty())?.to_owned();
        Some(Mark { state, reason: v.str_at("reason").unwrap_or("").to_owned(), since: v.i64_at("since").unwrap_or(0), snoozed_until: v.i64_at("snoozedUntil") })
    }

    /// The last run ended in an error nobody has put away.
    pub fn failed(&self) -> bool {
        self.state == "needs_you" && self.reason == "failed"
    }
}

/// A pending approval as the list carries it.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Asked {
    pub id: String,
    pub tool: String,
    pub summary: String,
    /// The exact text that runs, unless `truncated`.
    pub detail: String,
    pub truncated: bool,
    pub created_at: i64,
    pub expires_at: i64,
    /// Set when a tool of a connector asks.
    pub connector: Option<crate::connector::Ask>,
}

impl Asked {
    fn from_json(v: &Value) -> Option<Asked> {
        let detail = v.str_at("detail").unwrap_or("").to_owned();
        let whole = v.i64_at("detailLength").unwrap_or(0).max(0) as usize;
        Some(Asked {
            id: v.str_at("id").filter(|s| !s.is_empty())?.to_owned(),
            tool: v.str_at("tool").unwrap_or("").to_owned(),
            summary: v.str_at("summary").unwrap_or("").to_owned(),
            truncated: cut(v.bool_at("truncated"), &detail) || whole > length(&detail),
            created_at: stamp(v, "createdAt"),
            expires_at: stamp(v, "expiresAt"),
            connector: crate::connector::Ask::from_json(v),
            detail,
        })
    }

    /// The text as it is drawn: hidden and direction-changing characters are written out.
    pub fn shown(&self) -> String {
        visible(&self.detail)
    }

    /// The start of it, for a row that has no room for the rest: its first lines, and how many
    /// lines each of them may take.
    pub fn part(&self) -> (String, i32) {
        let text = self.shown();
        let first: Vec<&str> = text.lines().take(LINES as usize).collect();
        let more = text.lines().count() > first.len();
        (first.join("\n") + if more { " …" } else { "" }, LINES / first.len().max(1) as i32)
    }

    /// "Shell · delete 3 files".
    fn line(&self) -> String {
        if let Some(title) = self.connector.as_ref().and_then(|c| c.title()) {
            return title;
        }
        let tool = match self.tool.trim() {
            "" => String::new(),
            "bash" | "shell" => "Shell".to_owned(),
            t => upper_first(&visible(t).replace('_', " ")),
        };
        [tool, visible(&self.summary).replace('\n', " ").trim().to_owned()].into_iter().filter(|s| !s.is_empty()).collect::<Vec<_>>().join(" · ")
    }
}

/// What you approve is what runs: no Allow for a text that is not whole, or not there.
pub fn may_allow(a: &Asked) -> bool {
    !a.truncated && !a.detail.trim().is_empty()
}

fn upper_first(s: &str) -> String {
    let mut c = s.chars();
    c.next().map(|f| f.to_uppercase().collect::<String>() + c.as_str()).unwrap_or_default()
}

/// A time in ms, written as a number or as "2026-01-10T09:30:00.000Z".
fn stamp(v: &Value, key: &str) -> i64 {
    v.i64_at(key).or_else(|| v.str_at(key).and_then(iso_ms)).unwrap_or(0)
}

pub(crate) fn iso_ms(s: &str) -> Option<i64> {
    let n = |a: usize, b: usize| s.get(a..b)?.parse::<i64>().ok();
    let (y, m, d) = (n(0, 4)?, n(5, 7)?, n(8, 10)?);
    if !s.ends_with('Z') || !(1..=12).contains(&m) || !(1..=31).contains(&d) {
        return None;
    }
    let y = if m <= 2 { y - 1 } else { y };
    let era = y.div_euclid(400);
    let yoe = y.rem_euclid(400);
    let doy = (153 * (m + if m > 2 { -3 } else { 9 }) + 2) / 5 + d - 1;
    let day = era * 146_097 + yoe * 365 + yoe / 4 - yoe / 100 + doy - 719_468;
    let ms = if s.as_bytes().get(19) == Some(&b'.') { n(20, 23).unwrap_or(0) } else { 0 };
    Some(day * DAY + n(11, 13)? * 3_600_000 + n(14, 16)? * MINUTE + n(17, 19)? * 1000 + ms)
}

/// One row the server lists: a chat, or one pending approval of a chat.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Item {
    pub id: String,
    pub chat: ChatSummary,
    pub project: Option<String>,
    pub asked: Option<Asked>,
    /// What the chat's agent asked and waits for.
    pub question: Option<Question>,
    /// This approval is number `index` of `count` in its chat.
    pub index: i64,
    pub count: i64,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Counts {
    pub needs_you: i64,
    pub unseen: i64,
}

impl Counts {
    pub fn from_json(v: Option<&Value>) -> Counts {
        let n = |k: &str| v.and_then(|v| v.i64_at(k)).unwrap_or(0).max(0);
        Counts { needs_you: n("needs_you"), unseen: n("unseen") }
    }
}

/// `GET /api/inbox` for one profile.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct List {
    /// The server's clock when it answered.
    pub at: i64,
    pub items: Vec<Item>,
    pub counts: Counts,
    /// There are finished chats beyond the ones listed.
    pub more: bool,
}

impl List {
    /// An item that is not of `profile` is dropped: it never enters the list.
    pub fn from_json(v: &Value, profile: &str) -> List {
        let item = |i: &Value| {
            let chat = i.get("chat").and_then(ChatSummary::from_json).filter(|c| c.profile == profile)?;
            let asked = i.get("approval").filter(|a| a.is_object());
            let read = asked.and_then(Asked::from_json);
            // An approval that cannot be read is no chat to settle either.
            if asked.is_some() && read.is_none() {
                return None;
            }
            Some(Item {
                id: i.str_at("id").filter(|s| !s.is_empty())?.to_owned(),
                project: i.get("project").and_then(|p| p.str_at("name")).filter(|n| !n.trim().is_empty()).map(str::to_owned),
                asked: read,
                question: i.val_at("question").and_then(Question::from_json).filter(Question::waits),
                index: i.i64_at("approvalIndex").unwrap_or(0),
                count: i.i64_at("approvalCount").unwrap_or(0),
                chat,
            })
        };
        List { at: v.i64_at("at").unwrap_or(0), items: v.arr_at("items").iter().filter_map(item).collect(), counts: Counts::from_json(v.get("counts")), more: v.bool_at("more") == Some(true) }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Section {
    Needs,
    Working,
    Done,
    Snoozed,
}

impl Section {
    const ALL: [Section; 4] = [Section::Needs, Section::Working, Section::Done, Section::Snoozed];

    fn label(self) -> &'static str {
        match self {
            Section::Needs => "Needs you",
            Section::Working => "Working",
            Section::Done => "Done",
            Section::Snoozed => "Snoozed",
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kind {
    Approval,
    /// A message of the person's waits in the chat, on this computer only.
    NotSent,
    /// The agent asked something, with short answers.
    Question,
    /// A reminder came, with its own words.
    Reminder,
    Failed,
    /// The server says the chat needs the person, for a reason this app does not know: the
    /// title and Open, nothing else.
    Unknown,
    Working,
    Done,
    Snoozed,
}

impl Kind {
    pub fn can_settle(self) -> bool {
        matches!(self, Kind::Reminder | Kind::Failed | Kind::Done | Kind::Snoozed)
    }

    pub fn can_snooze(self) -> bool {
        matches!(self, Kind::Question | Kind::Reminder | Kind::Failed | Kind::Done | Kind::Working)
    }

    pub fn can_wake(self) -> bool {
        self == Kind::Snoozed
    }

    fn section(self) -> Section {
        match self {
            Kind::Approval | Kind::NotSent | Kind::Question | Kind::Reminder | Kind::Failed | Kind::Unknown => Section::Needs,
            Kind::Working => Section::Working,
            Kind::Done => Section::Done,
            Kind::Snoozed => Section::Snoozed,
        }
    }
}

fn kind(item: &Item) -> Option<Kind> {
    if item.asked.is_some() {
        return Some(Kind::Approval);
    }
    let mark = item.chat.inbox.as_ref()?;
    match mark.state.as_str() {
        "needs_you" if item.question.is_some() => Some(Kind::Question),
        "needs_you" if mark.reason == "reminder" && item.chat.reminder.is_some() => Some(Kind::Reminder),
        "needs_you" if mark.failed() => Some(Kind::Failed),
        "needs_you" => Some(Kind::Unknown),
        "working" => Some(Kind::Working),
        "unseen" => Some(Kind::Done),
        "snoozed" => Some(Kind::Snoozed),
        _ => None,
    }
}

/// One row as it is drawn, and nothing that is not drawn but what its buttons act on.
#[derive(Clone, Debug, PartialEq)]
pub struct Row {
    pub key: String,
    pub kind: Kind,
    pub chat: String,
    pub session: String,
    pub title: String,
    pub second: String,
    pub time: String,
    pub asked: Option<Asked>,
    pub question: Option<Question>,
    /// It ran out or was answered elsewhere: no buttons, until the next list.
    pub expired: bool,
    /// An answer is on its way.
    pub answering: bool,
}

#[derive(Clone, Debug, PartialEq)]
pub enum Entry {
    Head(String),
    Line(Box<Row>),
    /// There are finished chats beyond the ones listed: they are in the chat list.
    More,
}

/// A settle or snooze that has left the list but not yet gone to the server: Undo is there.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Held {
    pub chat: String,
    pub profile: String,
    /// `None`: settle.
    pub until: Option<i64>,
    pub label: String,
    since: i64,
}

/// What is known about the Inbox of the profile on screen.
#[derive(Clone, Debug, Default)]
pub struct Inbox {
    pub profile: String,
    pub list: Option<List>,
    /// The last call did not reach the server.
    pub offline: bool,
    /// A first answer, good or bad, is in.
    pub asked: bool,
    pub held: Option<Held>,
    /// One short line about something that did not work.
    pub note: Option<String>,
    /// The tool just always allowed, for as long as its Undo is there.
    pub allowed: Option<crate::connector::Ask>,
    /// Other profiles that need the person: only that they do.
    pub others: HashSet<String>,
    expired: HashSet<String>,
    answering: HashSet<String>,
    /// Approvals the server has just taken an answer for: gone before the next list says so.
    answered: HashSet<String>,
    /// Questions with an answer on its way, and those that wait no more.
    asking: HashSet<String>,
    over: HashSet<String>,
    /// Chats the person just put away. Never an approval of theirs.
    hidden: HashSet<String>,
    /// How far the server's clock is ahead of this one.
    skew: i64,
}

impl Inbox {
    pub fn of(profile: &str) -> Inbox {
        Inbox { profile: profile.to_owned(), ..Inbox::default() }
    }

    fn items(&self) -> impl Iterator<Item = &Item> {
        self.list.iter().flat_map(|l| &l.items).filter(|i| (i.asked.is_some() || !self.hidden.contains(&i.chat.id)) && !self.answered.contains(&i.id) && !i.question.as_ref().is_some_and(|q| self.over.contains(&q.id)))
    }

    /// What is known of the questions on the list. A settled one leaves before the next list says so.
    pub fn questions(&mut self, known: &Questions) {
        let ids = || self.list.iter().flat_map(|l| &l.items).filter_map(|i| i.question.as_ref()).map(|q| q.id.clone());
        let (asking, over) = (ids().filter(|id| known.busy(id)).collect(), ids().filter(|id| known.over(id)).collect());
        (self.asking, self.over) = (asking, over);
    }

    /// The number in the side list: the rows that need the person, two approvals being two.
    pub fn needs_you(&self, not_sent: &[(String, String)]) -> usize {
        self.items().filter(|i| kind(i).is_some_and(|k| k.section() == Section::Needs)).count() + not_sent.len()
    }

    /// The server's list. A row that left it needs no hiding any more.
    pub fn read(&mut self, list: List, now: i64) {
        if list.at > 0 {
            self.skew = list.at - now;
        }
        for item in &list.items {
            self.news(&item.chat);
        }
        let held = self.held.as_ref().map(|h| h.chat.clone());
        self.hidden.retain(|h| Some(h) == held.as_ref() || list.items.iter().any(|i| i.chat.id == *h));
        self.expired.clear();
        self.answered.retain(|a| list.items.iter().any(|i| i.id == *a));
        self.list = Some(list);
        self.offline = false;
        self.asked = true;
    }

    pub fn read_failed(&mut self) {
        self.offline = true;
        self.asked = true;
    }

    /// `inbox.changed` of a profile. True when this profile's list has to be read again. Of
    /// another profile only whether it needs the person is kept.
    pub fn changed(&mut self, frame: &Value) -> bool {
        let Some(profile) = frame.str_at("profile") else { return false };
        if profile == self.profile {
            return true;
        }
        self.other_needs(profile, Counts::from_json(frame.get("counts")));
        false
    }

    pub fn other_needs(&mut self, profile: &str, counts: Counts) {
        if counts.needs_you > 0 && profile != self.profile {
            self.others.insert(profile.to_owned());
        } else {
            self.others.remove(profile);
        }
    }

    /// Something new in a chat that is about to be settled: the settle would mark it read
    /// unseen, so it is dropped and the row stays.
    pub fn news(&mut self, chat: &ChatSummary) {
        let newer = |h: &Held| h.until.is_none() && h.chat == chat.id && chat.inbox.as_ref().is_some_and(|m| m.since > h.since);
        if self.held.as_ref().is_some_and(newer) {
            self.undo();
        }
    }

    /// Whether the approval in row `key` may be answered now, being still the one that was `seen`;
    /// from here on its answer is out. Returns the approval's id.
    pub fn answer(&mut self, key: &str, seen: &Asked, now: i64) -> Option<String> {
        if self.offline || self.expired.contains(key) || self.answering.contains(key) {
            return None;
        }
        let asked = self.items().find(|i| i.id == key)?.asked.clone()?;
        if self.ran_out(&asked, now) || asked.id != seen.id || asked.detail != seen.detail || asked.connector != seen.connector {
            return None;
        }
        self.answering.insert(key.to_owned());
        Some(asked.id)
    }

    /// How that ended: `Ok(true)` taken, `Ok(false)` the approval is gone, else why not.
    pub fn answered(&mut self, key: &str, how: Result<bool, String>) {
        self.answering.remove(key);
        match how {
            // The row goes now, so a second press has nothing to land on.
            Ok(true) => {
                self.answered.insert(key.to_owned());
            }
            Ok(false) => {
                self.expired.insert(key.to_owned());
            }
            Err(why) => self.note = Some(why),
        }
    }

    fn ran_out(&self, a: &Asked, now: i64) -> bool {
        a.expires_at > 0 && a.expires_at <= now + self.skew
    }

    /// The row of `chat` leaves now; the call goes when Undo has gone. What was held before is
    /// final with that: it is returned, to be sent. `None` for something that cannot be put away.
    pub fn put(&mut self, chat: &str, until: Option<i64>, label: String) -> Option<Option<Held>> {
        if self.offline {
            return None;
        }
        let item = self.items().find(|i| i.asked.is_none() && i.chat.id == chat)?;
        let may = kind(item).is_some_and(|k| if until.is_none() { k.can_settle() } else { k.can_snooze() });
        if !may {
            return None;
        }
        let since = item.chat.inbox.as_ref().map(|m| m.since).unwrap_or(0);
        let before = self.held.take();
        self.held = Some(Held { chat: chat.to_owned(), profile: self.profile.clone(), until, label, since });
        self.hidden.insert(chat.to_owned());
        (self.note, self.allowed) = (None, None);
        Some(before)
    }

    /// The row is back where it was. Nothing was sent.
    pub fn undo(&mut self) {
        if let Some(h) = self.held.take() {
            self.hidden.remove(&h.chat);
        }
    }

    /// The wait is over: what was held, to be sent now. Its row stays away until [`sent`](Self::sent).
    pub fn take(&mut self) -> Option<Held> {
        self.held.take()
    }

    /// The call for `h` ended, and the list was read after it.
    pub fn sent(&mut self, h: &Held, problem: Option<String>) {
        if h.profile != self.profile {
            return;
        }
        if self.held.as_ref().map(|n| &n.chat) != Some(&h.chat) {
            self.hidden.remove(&h.chat);
        }
        if problem.is_some() {
            self.note = problem;
        }
    }

    /// The rows in the order drawn. `not_sent` are the chats (id, title) with a message that
    /// waits on this computer: they come after the approvals. `offset_at` is how far local time
    /// is ahead of UTC at a moment, in seconds.
    pub fn rows(&self, not_sent: &[(String, String)], now: i64, offset_at: &dyn Fn(i64) -> i64) -> Vec<Row> {
        let mut seen = HashSet::new();
        let mut rows: Vec<Row> = Vec::new();
        for item in self.items().filter(|i| i.chat.profile == self.profile) {
            let Some(kind) = kind(item).filter(|_| seen.insert(item.id.as_str())) else { continue };
            rows.push(self.row(item, kind, now, offset_at));
        }
        let at = rows.iter().position(|r| r.kind != Kind::Approval).unwrap_or(rows.len());
        let waiting = not_sent.iter().map(|(id, title)| Row {
            key: format!("not-sent:{id}"),
            kind: Kind::NotSent,
            chat: id.clone(),
            session: String::new(),
            title: title.clone(),
            second: "Not sent".to_owned(),
            time: String::new(),
            asked: None,
            question: None,
            expired: false,
            answering: false,
        });
        rows.splice(at..at, waiting);
        rows.sort_by_key(|r| r.kind.section() as u8);
        rows
    }

    fn row(&self, item: &Item, kind: Kind, now: i64, offset_at: &dyn Fn(i64) -> i64) -> Row {
        let mark = item.chat.inbox.clone().unwrap_or_default();
        let title = item.chat.display_title();
        let second = match kind {
            Kind::Approval => item.asked.as_ref().map(Asked::line).unwrap_or_default(),
            Kind::NotSent => "Not sent".to_owned(),
            Kind::Question => item.question.as_ref().map(|q| visible(&q.question)).unwrap_or_default(),
            Kind::Reminder => item.chat.reminder.as_ref().map(|r| r.words(now, offset_at)).unwrap_or_default(),
            Kind::Failed => "Failed".to_owned(),
            Kind::Unknown => String::new(),
            Kind::Working => working_for(mark.since, now),
            Kind::Done => {
                let first = item.chat.preview.lines().map(str::trim).find(|l| !l.is_empty()).map(visible).unwrap_or_default();
                match (item.chat.kind == "auto", first.is_empty()) {
                    (true, true) => "Automation".to_owned(),
                    (true, false) => format!("Automation · {first}"),
                    _ => first,
                }
            }
            Kind::Snoozed => mark.snoozed_until.map(|u| format!("Until {}", until_label(u, now, offset_at))).unwrap_or_else(|| "Snoozed".to_owned()),
        };
        let at = match kind {
            Kind::Approval => item.asked.as_ref().map(|a| a.created_at).unwrap_or(0),
            Kind::Question => item.question.as_ref().map(|q| q.created_at).filter(|at| *at > 0).unwrap_or(mark.since),
            Kind::Working | Kind::Snoozed => 0,
            _ => mark.since,
        };
        let of = (kind == Kind::Approval && item.count > 1).then(|| format!("{} of {}", item.index, item.count));
        let time = of.into_iter().chain(Some(when_label(at, now, offset_at(now))).filter(|t| !t.is_empty())).collect::<Vec<_>>().join(" · ");
        Row {
            key: item.id.clone(),
            kind,
            chat: item.chat.id.clone(),
            session: item.chat.session_id.clone(),
            title: item.project.as_ref().map(|p| format!("{p} · {title}")).unwrap_or(title),
            second,
            time,
            expired: self.expired.contains(&item.id) || item.asked.as_ref().is_some_and(|a| self.ran_out(a, now)),
            answering: self.answering.contains(&item.id) || item.question.as_ref().is_some_and(|q| self.asking.contains(&q.id)),
            asked: item.asked.clone(),
            question: item.question.clone().filter(|_| kind == Kind::Question),
        }
    }

    /// The headings with their counts, and the rows. Done says how many there are in all.
    pub fn entries(&self, rows: Vec<Row>) -> Vec<Entry> {
        let more = self.list.as_ref().is_some_and(|l| l.more);
        let all = self.list.as_ref().map(|l| l.counts.unseen).unwrap_or(0);
        let mut out = Vec::new();
        for s in Section::ALL {
            let mine: Vec<Row> = rows.iter().filter(|r| r.kind.section() == s).cloned().collect();
            if mine.is_empty() {
                continue;
            }
            let more = more && s == Section::Done;
            let n = if more { all.max(mine.len() as i64) } else { mine.len() as i64 };
            out.push(Entry::Head(format!("{} · {n}", s.label())));
            out.extend(mine.into_iter().map(|r| Entry::Line(Box::new(r))));
            if more {
                out.push(Entry::More);
            }
        }
        out
    }

    /// The next moment, after `now`, at which an approval on the list runs out.
    pub fn next_end(&self, now: i64) -> Option<i64> {
        self.items().filter_map(|i| i.asked.as_ref()).map(|a| a.expires_at - self.skew).filter(|t| *t > now).min()
    }
}

fn working_for(since: i64, now: i64) -> String {
    match if since <= 0 { 0 } else { (now - since) / MINUTE } {
        m if m < 1 => "Working".to_owned(),
        m if m < 60 => format!("Working · {m} min"),
        m => format!("Working · {} h", m / 60),
    }
}

/// "6 PM", "3:10 PM".
fn clock(at: i64, offset: i64) -> String {
    let minutes = (at + offset * 1000).rem_euclid(DAY) / MINUTE;
    let (h, m) = (minutes / 60, minutes % 60);
    format!("{}{} {}", if h % 12 == 0 { 12 } else { h % 12 }, if m == 0 { String::new() } else { format!(":{m:02}") }, if h < 12 { "AM" } else { "PM" })
}

/// When something was due: "9 AM", "yesterday, 9 AM", "Jan 4, 9 AM".
pub fn due_label(due: i64, now: i64, offset_at: &dyn Fn(i64) -> i64) -> String {
    let (offset, day) = (offset_at(due), local_day(due, offset_at(due)));
    let clock = clock(due, offset);
    match local_day(now, offset_at(now)) - day {
        0 => clock,
        1 => format!("yesterday, {clock}"),
        _ => format!("{}, {clock}", month_day(day)),
    }
}

/// "Jan 4".
fn month_day(day: i64) -> String {
    let (_, m, d) = civil(day);
    format!("{} {d}", ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"][m - 1])
}

/// When a snooze ends, after "until": "6 PM", "tomorrow, 9 AM", "Mon, 9 AM", "Jan 4, 9 AM".
pub fn until_label(until: i64, now: i64, offset_at: &dyn Fn(i64) -> i64) -> String {
    let (offset, day) = (offset_at(until), local_day(until, offset_at(until)));
    let clock = clock(until, offset);
    match day - local_day(now, offset_at(now)) {
        d if d <= 0 => clock,
        1 => format!("tomorrow, {clock}"),
        d if d < 7 => format!("{}, {clock}", ["Thu", "Fri", "Sat", "Sun", "Mon", "Tue", "Wed"][day.rem_euclid(7) as usize]),
        _ => format!("{}, {clock}", month_day(day)),
    }
}

/// What the line at the bottom says after a settle or snooze.
pub fn held_label(until: Option<i64>, now: i64, offset_at: &dyn Fn(i64) -> i64) -> String {
    until.map(|u| format!("Snoozed until {}", until_label(u, now, offset_at))).unwrap_or_else(|| "Settled".to_owned())
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Choice {
    pub label: &'static str,
    pub at: String,
    pub until: i64,
}

/// In 1 hour, Tonight (6 PM), Tomorrow (9 AM), Next week (Monday 9 AM). One already past, or the
/// same moment as Tomorrow, is left out.
pub fn snooze_choices(now: i64, offset_at: &dyn Fn(i64) -> i64) -> Vec<Choice> {
    let today = local_day(now, offset_at(now));
    // That hour on that day by the clock on the wall, also over a change of the clocks.
    let wall = |day: i64, hour: i64| {
        let local = day * DAY + hour * 3_600_000;
        local - offset_at(local - offset_at(now) * 1000) * 1000
    };
    let (hour, tonight, tomorrow) = (now + 60 * MINUTE, wall(today, 18), wall(today + 1, 9));
    // Day 4 after 1970-01-01, a Thursday, is a Monday.
    let monday = wall(today + 7 - (today - 4).rem_euclid(7), 9);
    let mut out = vec![Choice { label: "In 1 hour", at: clock(hour, offset_at(hour)), until: hour }];
    if tonight - now >= 5 * MINUTE {
        out.push(Choice { label: "Tonight", at: clock(tonight, offset_at(tonight)), until: tonight });
    }
    out.push(Choice { label: "Tomorrow", at: clock(tomorrow, offset_at(tomorrow)), until: tomorrow });
    if monday != tomorrow {
        out.push(Choice { label: "Next week", at: format!("Mon {}", clock(monday, offset_at(monday))), until: monday });
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    /// Wed 2026-12-23, 3:10 PM in UTC.
    const NOW: i64 = 1_798_038_600_000;
    const UTC: &dyn Fn(i64) -> i64 = &|_| 0;

    fn item(id: &str, state: &str, reason: &str, since: i64) -> Value {
        json!({"id": id, "chat": {"id": id, "title": id, "profile": "personal", "preview": "First line\nsecond", "sessionId": format!("s-{id}"),
            "inbox": {"state": state, "reason": reason, "since": since, "snoozedUntil": null}}, "project": null, "approval": null, "approvalIndex": 0, "approvalCount": 0})
    }

    fn asks(chat: &str, id: &str, detail: &str) -> Value {
        let mut v = item(chat, "needs_you", "approval", NOW);
        v["id"] = json!(format!("{chat}:{id}"));
        v["approval"] = json!({"id": id, "tool": "shell", "summary": "delete 3 files", "detail": detail, "truncated": false, "detailLength": detail.len(), "createdAt": "2026-12-23T15:05:00.000Z", "expiresAt": "2026-12-23T15:15:00Z"});
        v
    }

    fn inbox(items: Vec<Value>) -> Inbox {
        let mut b = Inbox::of("personal");
        b.read(List::from_json(&json!({"at": NOW, "items": items, "counts": {"needs_you": 1, "unseen": 70}, "more": true}), "personal"), NOW);
        b
    }

    #[test]
    fn times_are_read_from_the_servers_text() {
        assert_eq!(iso_ms("2026-12-23T15:10:00.000Z"), Some(NOW));
        assert_eq!(iso_ms("2024-02-29T00:00:00Z"), Some(1_709_164_800_000));
        assert_eq!(iso_ms("tomorrow"), None);
    }

    #[test]
    fn a_question_is_a_row_of_its_own_that_leaves_once_it_is_over() {
        let mut v = item("c", "needs_you", "question", NOW);
        v["question"] = json!({"id": "qst", "chatId": "c", "question": "Which\u{202e} bed?", "answers": ["A", "B"], "createdAt": NOW - 10 * MINUTE, "status": "pending"});
        let mut b = inbox(vec![v, item("f", "needs_you", "failed", NOW)]);
        let rows = b.rows(&[], NOW, UTC);
        assert_eq!(rows.iter().map(|r| r.kind).collect::<Vec<_>>(), [Kind::Question, Kind::Failed]);
        assert_eq!((rows[0].second.as_str(), rows[0].time.as_str(), rows[0].answering), (visible("Which\u{202e} bed?").as_str(), "3:00 PM", false));
        assert!(rows[0].kind.can_snooze() && !rows[0].kind.can_settle());

        let mut known = Questions::default();
        known.read_chat("c", "personal", vec![rows[0].question.clone().unwrap()]);
        let asked = known.begin("qst", "A").unwrap();
        b.questions(&known);
        assert!(b.rows(&[], NOW, UTC)[0].answering);
        known.ended(&asked, &crate::questions::Outcome::Taken);
        b.questions(&known);
        assert_eq!(b.rows(&[], NOW, UTC).iter().map(|r| r.kind).collect::<Vec<_>>(), [Kind::Failed]);
        assert_eq!(b.needs_you(&[]), 1);
    }

    #[test]
    fn a_reminder_is_a_row_with_its_whole_words_that_can_be_settled_and_snoozed() {
        let mut v = item("r", "needs_you", "reminder", NOW);
        v["chat"]["reminder"] = json!({"text": "Call the bank\nand ask", "at": NOW, "due": NOW - 10 * MINUTE, "late": true});
        let b = inbox(vec![v, item("old", "needs_you", "reminder", NOW)]);
        let rows = b.rows(&[], NOW, UTC);
        assert_eq!(rows.iter().map(|r| r.kind).collect::<Vec<_>>(), [Kind::Reminder, Kind::Unknown]);
        assert_eq!((rows[0].second.as_str(), rows[0].time.as_str()), ("Was due 3 PM\nCall the bank\nand ask", "3:10 PM"));
        assert!(rows[0].kind.can_snooze() && rows[0].kind.can_settle());
    }

    #[test]
    fn rows_come_in_sections_with_what_waits_here_after_the_approvals() {
        let mut stranger = item("other", "unseen", "", NOW);
        stranger["chat"]["profile"] = json!("work");
        let b = inbox(vec![
            asks("a", "1", "rm x"),
            item("f", "needs_you", "failed", NOW),
            item("q", "needs_you", "question", NOW),
            item("w", "working", "", NOW - 5 * MINUTE),
            item("d", "unseen", "", NOW),
            stranger,
            item("n", "later", "", NOW),
        ]);
        let rows = b.rows(&[("k".into(), "Kept".into())], NOW, UTC);
        assert_eq!(
            rows.iter().map(|r| (r.kind, r.second.as_str())).collect::<Vec<_>>(),
            [(Kind::Approval, "Shell · delete 3 files"), (Kind::NotSent, "Not sent"), (Kind::Failed, "Failed"), (Kind::Unknown, ""), (Kind::Working, "Working · 5 min"), (Kind::Done, "First line"),]
        );
        assert_eq!(rows[0].time, "3:05 PM");
        let heads: Vec<String> = b
            .entries(rows)
            .into_iter()
            .filter_map(|e| match e {
                Entry::Head(h) => Some(h),
                _ => None,
            })
            .collect();
        assert_eq!(heads, ["Needs you · 4", "Working · 1", "Done · 70"]);
        assert_eq!(b.needs_you(&[("k".into(), "Kept".into())]), 4);
    }

    #[test]
    fn allow_needs_a_text_that_was_sent_whole() {
        let a = |v: Value| List::from_json(&json!({"items": [v]}), "personal").items[0].asked.clone().unwrap();
        let whole = a(asks("a", "1", "rm x"));
        assert!(may_allow(&whole));
        assert!(may_allow(&a(asks("a", "1", &"rm x\n".repeat(300)))), "however long it is");
        let mut v = asks("a", "1", "rm x");
        v["approval"]["truncated"] = json!(true);
        assert!(!may_allow(&a(v)));
        let mut v = asks("a", "1", "rm x");
        v["approval"]["detailLength"] = json!(5000);
        assert!(!may_allow(&a(v)), "more than was sent");
        let mut v = asks("a", "1", &"x".repeat(2000));
        v["approval"]["truncated"] = Value::Null;
        assert!(!may_allow(&a(v)), "an older server cuts without a word");
        assert!(!may_allow(&a(asks("a", "1", " "))));
        assert_eq!(a(asks("a", "1", "1\n2\n3\n4\n5\n6\n7")).part(), ("1\n2\n3\n4\n5\n6 …".to_owned(), 1));
        assert_eq!(a(asks("a", "1", "one long line")).part(), ("one long line".to_owned(), 6));
        assert_eq!(a(asks("a", "1", "ls \u{202e}x")).shown(), "ls ⟨U+202E⟩x");
    }

    #[test]
    fn an_approval_is_answered_once_and_gone_when_it_ran_out() {
        let seen = |text: &str| List::from_json(&json!({"items": [asks("a", "1", text)]}), "personal").items[0].asked.clone().unwrap();
        let mut b = inbox(vec![asks("a", "1", "rm x")]);
        assert_eq!(b.answer("a:1", &seen("ls"), NOW), None, "a yes counts only for the text that was seen");
        assert_eq!(b.answer("a:1", &seen("rm x"), NOW).as_deref(), Some("1"));
        assert_eq!(b.answer("a:1", &seen("rm x"), NOW), None, "its answer is out");
        b.answered("a:1", Err(OFFLINE.into()));
        assert_eq!(b.answer("a:1", &seen("rm x"), NOW).as_deref(), Some("1"), "it can be given again");
        b.answered("a:1", Ok(false));
        assert!(b.rows(&[], NOW, UTC)[0].expired);
        assert_eq!(b.answer("a:1", &seen("rm x"), NOW), None);
        let mut b = inbox(vec![asks("a", "1", "rm x")]);
        b.answer("a:1", &seen("rm x"), NOW);
        b.answered("a:1", Ok(true));
        assert!(b.rows(&[], NOW, UTC).is_empty());
        // By the server's clock.
        let mut b = inbox(vec![asks("a", "1", "rm x")]);
        assert_eq!(b.next_end(NOW), Some(NOW + 5 * MINUTE));
        assert!(b.rows(&[], NOW + 5 * MINUTE, UTC)[0].expired);
        assert_eq!(b.answer("a:1", &seen("rm x"), NOW + 5 * MINUTE), None);
        let mut b = inbox(vec![asks("a", "1", "rm x")]);
        b.read_failed();
        assert_eq!(b.answer("a:1", &seen("rm x"), NOW), None, "nothing is sent offline");
    }

    #[test]
    fn a_connector_is_named_by_its_own_words() {
        let mut v = asks("a", "1", "Connector: Example Mail");
        v["approval"]["tool"] = json!("send_message");
        v["approval"]["risk"] = json!("connector");
        v["approval"]["connector"] = json!({"id": "Example_Mail", "name": "Example Mail", "tool": "send_message", "canAlwaysAllow": true});
        let seen = List::from_json(&json!({"items": [v.clone()]}), "personal").items[0].asked.clone().unwrap();
        assert!(seen.connector.as_ref().unwrap().may_always());
        let b = inbox(vec![v.clone()]);
        assert!(b.rows(&[], NOW, UTC)[0].second.contains("Example Mail: send message"));
        // The same text, asked for another tool since: a yes to the first is not one to this.
        v["approval"]["connector"]["tool"] = json!("delete_message");
        assert_eq!(inbox(vec![v]).answer("a:1", &seen, NOW), None);
    }

    #[test]
    fn a_settle_waits_for_undo_and_never_hides_something_new() {
        let mut b = inbox(vec![item("d", "unseen", "", 5), item("e", "unseen", "", 5), item("w", "working", "", 5), asks("d", "1", "x")]);
        assert_eq!(b.put("w", None, String::new()), None, "work in progress cannot be settled");
        assert_eq!(b.put("d", None, "Settled".into()), Some(None));
        assert_eq!(b.rows(&[], NOW, UTC).iter().map(|r| r.key.as_str()).collect::<Vec<_>>(), ["d:1", "w", "e"], "its approval stays");
        // The next one makes the one before final.
        let sent = b.put("e", Some(NOW + DAY), "Snoozed".into()).unwrap().unwrap();
        assert_eq!((sent.chat.as_str(), sent.until), ("d", None));
        b.undo();
        assert_eq!(b.rows(&[], NOW, UTC).len(), 3, "the one undone is back, the one sent is not");
        b.sent(&sent, Some("Couldn’t settle that".into()));
        assert_eq!((b.rows(&[], NOW, UTC).len(), b.note.as_deref()), (4, Some("Couldn’t settle that")));
        b.put("d", None, "Settled".into());
        b.news(&ChatSummary { id: "d".into(), inbox: Some(Mark { state: "unseen".into(), since: 6, ..Mark::default() }), ..ChatSummary::default() });
        assert!(b.held.is_none() && b.rows(&[], NOW, UTC).len() == 4);
        b.read_failed();
        assert_eq!(b.put("d", None, String::new()), None, "nothing is kept for later");
    }

    #[test]
    fn another_profile_is_only_a_yes_or_no() {
        let mut b = inbox(vec![]);
        assert!(b.changed(&json!({"profile": "personal", "counts": {"needs_you": 2}})));
        assert!(!b.changed(&json!({"profile": "work", "counts": {"needs_you": 2}})));
        assert!(b.others.contains("work") && b.needs_you(&[]) == 0);
        b.changed(&json!({"profile": "work", "counts": {"needs_you": 0}}));
        assert!(b.others.is_empty());
    }

    #[test]
    fn snooze_times_are_the_phones() {
        let at = |now: i64, o: &dyn Fn(i64) -> i64| snooze_choices(now, o).into_iter().map(|c| (c.label, c.at)).collect::<Vec<_>>();
        assert_eq!(at(NOW, UTC), [("In 1 hour", "4:10 PM".into()), ("Tonight", "6 PM".into()), ("Tomorrow", "9 AM".into()), ("Next week", "Mon 9 AM".to_owned())]);
        // Sunday evening: tonight is over, and next week starts tomorrow.
        assert_eq!(at(NOW + 4 * DAY + 4 * 3_600_000, UTC).iter().map(|c| c.0).collect::<Vec<_>>(), ["In 1 hour", "Tomorrow"]);
        // The clocks go back an hour in the night: 9 AM is still 9 AM.
        let change = NOW + 8 * 3_600_000;
        let zone = |t: i64| if t < change { 0 } else { -3600 };
        let tomorrow = snooze_choices(NOW, &zone).into_iter().find(|c| c.label == "Tomorrow").unwrap();
        assert_eq!((tomorrow.at.as_str(), until_label(tomorrow.until, NOW, &zone).as_str()), ("9 AM", "tomorrow, 9 AM"));
        assert_eq!(until_label(NOW + 3 * DAY, NOW, UTC), "Sat, 3:10 PM");
        assert_eq!(held_label(Some(NOW + 12 * DAY), NOW, UTC), "Snoozed until Jan 4, 3:10 PM");
        assert_eq!(held_label(None, NOW, UTC), "Settled");
    }
}
