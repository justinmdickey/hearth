//! The connectors of the server's Claude account in one profile (hearth-server
//! `docs/connectors.md`): which there are, how they are, and what their tools may do. The server
//! owns every switch and every "Always allow"; this shows them and asks. The same rules and
//! words as the phone's.

use std::collections::{BTreeMap, BTreeSet, HashMap};
use std::time::Duration;

use serde_json::{json, Value};

use crate::api::{seg, Api, ApiError};
use crate::connector::{one_line, words};
use crate::json::JsonExt;

pub const NOT_OPENED: &str = "That sign-in link isn’t on claude.ai, so it wasn’t opened.";
pub const NO_BROWSER: &str = "No browser on this computer could open the sign-in page.";
pub const OFFLINE: &str = "Offline. This is the last list.";
pub const NONE: &str = "No connectors. Add them on claude.ai.";
pub const NEXT_MESSAGE: &str = "On from the next message";
pub const ASK: &str = "Ask";
pub const ALWAYS: &str = "Always allow";
pub const ALWAYS_ASKS: &str = "Can delete or overwrite. Always asks.";
pub const NEW_SAYS: &str = "The default for those not set here";
pub const SET_HERE: &str = "Set here";
pub const FOLLOWS: &str = "Follows the default";
pub const FOLLOW: &str = "Follow the default";
pub const ADMIN: &str = "Only its admin can change that, on claude.ai.";
pub const FOOT: &str = "Add and remove connectors on claude.ai.";
/// What the server calls the models of Claude Code: only their chats have connectors.
pub const CLAUDE: &str = "claude-code";
/// Claude is asked again by itself when what the server knows is older than this.
const OLD_MS: i64 = 10 * 60_000;
/// Asking Claude takes up to 25 s on the server.
const CLAUDE_SECONDS: u64 = 40;

/// How a connector is. A word this app does not know is never drawn as ready.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum State {
    Ready,
    NeedsSignIn,
    Connecting,
    NotAnswering,
    Blocked,
    Off,
    Unknown,
}

const STATES: [(State, &str); 7] =
    [(State::Ready, "ready"), (State::NeedsSignIn, "needs_sign_in"), (State::Connecting, "connecting"), (State::NotAnswering, "not_answering"), (State::Blocked, "blocked"), (State::Off, "off"), (State::Unknown, "")];

impl State {
    fn of(word: &str) -> State {
        STATES.iter().find(|(_, w)| *w == word).map_or(State::Unknown, |(s, _)| *s)
    }

    fn word(self) -> &'static str {
        STATES.iter().find(|(s, _)| *s == self).map_or("", |(_, w)| w)
    }
}

/// One tool of a connector. A mark the server leaves out counts as the careful one.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Tool {
    pub name: String,
    pub read_only: bool,
    pub destructive: bool,
    /// A question comes before each use.
    pub asks: bool,
    pub always: bool,
    pub can_always: bool,
}

impl Tool {
    fn from_json(v: &Value) -> Option<Tool> {
        let on = |k: &str| v.bool_at(k) == Some(true);
        let destructive = on("destructive");
        Some(Tool {
            name: v.str_at("name").filter(|n| !n.trim().is_empty())?.to_owned(),
            read_only: on("readOnly"),
            destructive,
            asks: v.bool_at("asks").unwrap_or(true),
            always: on("alwaysAllowed"),
            can_always: on("canAlwaysAllow") && !destructive,
        })
    }

    fn to_json(&self) -> Value {
        json!({"name": self.name, "readOnly": self.read_only, "destructive": self.destructive, "asks": self.asks, "alwaysAllowed": self.always, "canAlwaysAllow": self.can_always})
    }

    /// The permission can be chosen, or taken back.
    pub fn chooses(&self) -> bool {
        !self.destructive && (self.can_always || self.always)
    }

    /// Only what the server says runs without a question runs by itself.
    fn runs(&self) -> bool {
        !self.always && self.read_only && !self.destructive && !self.asks
    }
}

/// A connector in one profile. `tools` is `None` in the list, and filled on its own page.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Connector {
    pub id: String,
    name: String,
    pub state: State,
    pub on: bool,
    message: Option<String>,
    pub can_sign_in: bool,
    /// False: the person switched it in this profile. `None`: the server did not say.
    pub follows_default: Option<bool>,
    /// The organization doesn't allow it, also said while it is off here.
    blocked: bool,
    pub tools: Option<Vec<Tool>>,
}

fn sentence(v: &Value, key: &str) -> Option<String> {
    v.str_at(key).filter(|s| !s.trim().is_empty()).map(str::to_owned)
}

impl Connector {
    pub fn from_json(v: &Value) -> Option<Connector> {
        let id = sentence(v, "id")?;
        Some(Connector {
            name: sentence(v, "name").unwrap_or_else(|| id.clone()),
            id,
            state: State::of(v.str_at("state").unwrap_or("")),
            on: v.bool_at("on") == Some(true),
            message: sentence(v, "message"),
            can_sign_in: v.bool_at("canSignIn") == Some(true),
            follows_default: v.bool_at("followsDefault"),
            blocked: v.bool_at("blocked") == Some(true),
            tools: v.val_at("tools").and_then(Value::as_array).map(|t| t.iter().filter_map(Tool::from_json).collect()),
        })
    }

    fn to_json(&self) -> Value {
        let mut v = json!({"id": self.id, "name": self.name, "state": self.state.word(), "on": self.on, "message": self.message, "canSignIn": self.can_sign_in, "followsDefault": self.follows_default, "blocked": self.blocked});
        if let Some(tools) = &self.tools {
            v["tools"] = tools.iter().map(Tool::to_json).collect();
        }
        v
    }

    /// Its name for a screen.
    pub fn title(&self) -> String {
        one_line(&self.name)
    }

    /// Two connectors can share an id (names that differ only in signs), never an id and a name.
    pub fn key(&self) -> String {
        format!("{}\n{}", self.id, self.name)
    }

    /// Its state in a word or two, and whether it needs the person. `on`: where its switch is.
    pub fn line(&self, on: bool) -> (&'static str, bool) {
        match self.state {
            _ if self.is_blocked() => ("Blocked by your organization", false),
            _ if !on => ("Off", false),
            State::Ready => ("Ready", false),
            State::NeedsSignIn => ("Needs a sign-in", true),
            State::Connecting => ("Connecting", false),
            State::NotAnswering => ("Not answering", true),
            // Just switched on: how it is comes with the server's answer.
            State::Off | State::Blocked => ("Checking", false),
            State::Unknown => ("Not known", false),
        }
    }

    /// The line of its row: its state, and whether its switch was set here.
    pub fn row(&self, on: bool) -> (String, bool) {
        let (word, needs) = self.line(on);
        (if self.follows_default == Some(false) { format!("{word} · {SET_HERE}") } else { word.to_owned() }, needs)
    }

    /// The organization doesn't allow it; the server says so while it is off too.
    pub fn is_blocked(&self) -> bool {
        self.blocked || self.state == State::Blocked
    }

    /// One that is blocked can be switched off, never on: that would not help.
    pub fn may_switch(&self, on: bool) -> bool {
        on || !self.is_blocked()
    }

    /// What stands under the state on its page. A button that says the same makes it unneeded.
    pub fn why(&self) -> Option<&str> {
        if self.is_blocked() {
            return Some(ADMIN);
        }
        self.message.as_deref().filter(|_| self.state != State::NeedsSignIn || !self.can_sign_in)
    }

    /// Where its switch comes from.
    pub fn whose(&self) -> Option<&'static str> {
        self.follows_default.map(|f| if f { FOLLOWS } else { SET_HERE })
    }

    /// Waits for a sign-in, also while it is off: the server hides the state then, but still
    /// says that one can be started.
    pub fn waits(&self) -> bool {
        !self.is_blocked() && (self.state == State::NeedsSignIn || !self.on && self.can_sign_in)
    }

    pub fn can_check(&self) -> bool {
        !self.is_blocked() && self.state != State::Ready
    }

    /// The tools that ask or can be allowed, and those that run by themselves, each in the
    /// server's order. One that is allowed stays where it was.
    pub fn groups(&self) -> (Vec<&Tool>, Vec<&Tool>) {
        self.tools.iter().flatten().partition(|t| !t.runs())
    }

    /// The line of a tool: in words, or as it is when two would read the same.
    pub fn tool_line(&self, t: &Tool) -> String {
        let w = words(&t.name);
        if self.tools.iter().flatten().filter(|o| words(&o.name) == w).count() > 1 {
            return one_line(&t.name);
        }
        let mut c = w.chars();
        c.next().map_or(String::new(), |first| first.to_uppercase().chain(c).collect())
    }
}

pub fn default_is(on: bool) -> String {
    format!("The default is {}", if on { "on" } else { "off" })
}

pub fn waiting(n: usize) -> String {
    if n == 1 {
        "1 needs a sign-in".to_owned()
    } else {
        format!("{n} need a sign-in")
    }
}

/// In the server's order, but a row keeps the place it had in `order`, so none moves under the
/// pointer; new ones go last.
pub fn placed(mut l: Vec<Connector>, order: &[String]) -> Vec<Connector> {
    l.sort_by_key(|c| order.iter().position(|k| *k == c.key()).unwrap_or(usize::MAX));
    l
}

/// What an empty page offers.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Fix {
    TurnOn,
    Retry,
}

impl Fix {
    pub fn label(self) -> &'static str {
        match self {
            Fix::TurnOn => "Turn on",
            Fix::Retry => "Try again",
        }
    }
}

/// The connectors of one profile.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct List {
    /// False: there are none to show, and `message` says why.
    pub available: bool,
    reason: String,
    pub message: Option<String>,
    checked_at: Option<i64>,
    checking: bool,
    pub connectors: Vec<Connector>,
    /// What a connector is that nobody switched by hand here. `None`: the server did not say.
    new_on: Option<bool>,
}

impl List {
    pub fn from_json(v: &Value) -> List {
        List {
            available: v.bool_at("available") == Some(true),
            reason: v.str_at("reason").unwrap_or("").to_owned(),
            message: sentence(v, "message"),
            checked_at: v.i64_at("checkedAt"),
            checking: v.bool_at("checking") == Some(true),
            connectors: v.arr_at("connectors").iter().filter_map(Connector::from_json).collect(),
            new_on: match v.str_at("newConnectors") {
                Some("on") => Some(true),
                Some("off") => Some(false),
                _ => None,
            },
        }
    }

    fn to_json(&self) -> Value {
        let new = self.new_on.map(|on| if on { "on" } else { "off" });
        json!({"available": self.available, "reason": self.reason, "message": self.message, "checkedAt": self.checked_at, "newConnectors": new,
            "connectors": self.connectors.iter().map(Connector::to_json).collect::<Vec<_>>()})
    }

    /// The line and the button of a page with no connectors.
    pub fn empty(&self) -> (String, Fix) {
        let or = |quiet: &str| self.message.clone().unwrap_or_else(|| quiet.to_owned());
        match self.reason.as_str() {
            _ if self.available => (NONE.to_owned(), Fix::Retry),
            "account_connectors_off" => ("Claude connectors are off in this profile.".to_owned(), Fix::TurnOn),
            "claude_off" => (or("Claude is off in this profile."), Fix::Retry),
            "not_signed_in" => (or("Claude isn’t signed in on the server."), Fix::Retry),
            _ => (or("Connectors can’t be used here right now."), Fix::Retry),
        }
    }

    /// Worth asking Claude again.
    pub fn old(&self, now: i64) -> bool {
        self.available && !self.checking && self.checked_at.is_none_or(|at| now - at > OLD_MS)
    }

    /// Something is still on its way on the server.
    pub fn moves(&self) -> bool {
        self.checking || self.connectors.iter().any(|c| c.on && c.state == State::Connecting)
    }
}

/// The address to open for `url`, or `None` when it is anything but a plain https link on
/// claude.ai or claude.com.
pub fn sign_in_url(url: &str) -> Option<String> {
    if url.is_empty() || url.bytes().any(|b| b <= 0x20 || b > 0x7e || b == b'\\') {
        return None;
    }
    let u = url::Url::parse(url).ok()?;
    let plain = u.scheme() == "https" && u.port().is_none() && u.username().is_empty() && u.password().is_none();
    (plain && matches!(u.host_str(), Some("claude.ai" | "claude.com"))).then(|| u.to_string())
}

/// Something the page asked the server for, with when: an answer that was on its way before a
/// change never puts the old state back.
#[derive(Clone, Copy, Debug)]
pub struct Asked(u64);

/// What the page of a profile's connectors shows.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Page {
    pub list: Option<List>,
    /// The list came from the server and the last call reached it: only then can anything change.
    pub live: bool,
    loading: u32,
    pub offline: bool,
    /// Why the last thing did not work.
    pub problem: Option<String>,
    /// Switches on their way, with where they are going.
    moving: BTreeMap<String, bool>,
    /// Connectors opened on their own page, with their tools.
    details: BTreeMap<String, Connector>,
    /// Those with a sign-in, a check or an "Always allow" on its way.
    busy: BTreeSet<String>,
    new_moving: Option<bool>,
    use_moving: Option<bool>,
    clock: u64,
    /// When each was last changed here.
    changed: HashMap<String, u64>,
    /// When the list that shows was asked for.
    shown: u64,
}

impl Page {
    pub fn loading(&self) -> bool {
        self.loading > 0
    }

    /// The profile uses connectors at all.
    pub fn used(&self) -> bool {
        self.use_moving.unwrap_or_else(|| self.list.as_ref().is_some_and(|l| l.available))
    }

    pub fn new_on(&self) -> Option<bool> {
        self.new_moving.or_else(|| self.list.as_ref()?.new_on)
    }

    pub fn is_on(&self, c: &Connector) -> bool {
        self.moving.get(&c.id).copied().unwrap_or(c.on)
    }

    pub fn is_moving(&self, id: &str) -> bool {
        self.moving.contains_key(id)
    }

    pub fn is_busy(&self, id: &str) -> bool {
        self.busy.contains(id)
    }

    /// The connector for its own page, with the tools when they are known.
    pub fn one(&self, id: &str) -> Option<&Connector> {
        self.details.get(id).or_else(|| self.list.as_ref()?.connectors.iter().find(|c| c.id == id))
    }

    /// The copy on this computer, to show without a connection.
    pub fn to_json(&self) -> Option<Value> {
        let list = self.list.as_ref()?;
        Some(json!({"list": list.to_json(), "details": self.details.values().map(Connector::to_json).collect::<Vec<_>>()}))
    }

    /// Shows the copy until the server answers.
    pub fn saved(&mut self, v: &Value) {
        if let (None, Some(l)) = (&self.list, v.val_at("list")) {
            self.list = Some(List::from_json(l));
            self.details = v.arr_at("details").iter().filter_map(Connector::from_json).map(|c| (c.id.clone(), c)).collect();
        }
    }

    fn tick(&mut self) -> Asked {
        self.clock += 1;
        Asked(self.clock)
    }

    fn touch(&mut self, id: &str) {
        let at = self.tick().0;
        self.changed.insert(id.to_owned(), at);
    }

    fn failed(&mut self, what: &str, e: &ApiError) {
        self.offline = matches!(e, ApiError::Unreachable);
        self.live &= !self.offline;
        self.problem = Some(match e {
            ApiError::Unreachable => format!("{what}: no connection."),
            ApiError::Server { message, .. } if !message.trim().is_empty() => message.clone(),
            _ => format!("{what}. Try again."),
        });
    }

    // ---- the list

    pub fn load(&mut self) -> Asked {
        self.loading += 1;
        self.tick()
    }

    pub fn loaded(&mut self, asked: Asked, got: Result<List, ApiError>) {
        self.loading = self.loading.saturating_sub(1);
        match got {
            Ok(_) if asked.0 < self.shown => {}
            Ok(l) => {
                self.shown = asked.0;
                self.show(l, asked);
            }
            Err(e) => self.failed("Couldn’t load the connectors", &e),
        }
    }

    /// A row that was switched since `asked` keeps what the switch said.
    fn show(&mut self, mut l: List, asked: Asked) {
        let held: Vec<Connector> = self.list.take().map(|l| l.connectors).unwrap_or_default();
        for c in &mut l.connectors {
            if self.changed.get(&c.id).is_some_and(|at| *at > asked.0) || self.moving.contains_key(&c.id) {
                if let Some(h) = held.iter().find(|h| h.key() == c.key()) {
                    *c = h.clone();
                }
            }
        }
        // The page of one connector follows the list; its tools are read when it is opened.
        self.details = std::mem::take(&mut self.details).into_iter().filter_map(|(id, d)| l.connectors.iter().find(|c| c.key() == d.key()).map(|c| (id, Connector { tools: d.tools, ..c.clone() }))).collect();
        self.list = Some(l);
        self.reached();
    }

    fn reached(&mut self) {
        (self.live, self.offline, self.problem) = (true, false, None);
    }

    /// The default of the profile. The answer is the whole list.
    pub fn set_new(&mut self, on: bool) -> Option<Asked> {
        if !self.live || self.new_moving.is_some() {
            return None;
        }
        (self.new_moving, self.problem) = (Some(on), None);
        Some(self.tick())
    }

    /// True when it is on from the next message.
    pub fn new_set(&mut self, asked: Asked, got: Result<List, ApiError>) -> bool {
        let on = self.new_moving.take() == Some(true);
        match got {
            Ok(l) => {
                // A list asked for before this answer may still have the old default.
                self.shown = self.tick().0;
                self.show(l, asked);
                on
            }
            Err(e) => {
                self.failed("Couldn’t change the switch", &e);
                false
            }
        }
    }

    /// The main switch: whether this profile uses the account's connectors at all.
    pub fn set_used(&mut self, on: bool) -> bool {
        if !self.live || self.use_moving.is_some() {
            return false;
        }
        (self.use_moving, self.problem) = (Some(on), None);
        true
    }

    /// True: read the list again, then call [`Page::use_settled`].
    pub fn used_set(&mut self, got: Result<(), ApiError>) -> bool {
        let on = self.use_moving == Some(true);
        if let Err(e) = got {
            self.use_moving = None;
            self.failed(if on { "Couldn’t turn them on" } else { "Couldn’t change the switch" }, &e);
            return false;
        }
        self.shown = self.tick().0;
        if !on {
            self.list = Some(List { reason: "account_connectors_off".to_owned(), new_on: self.list.as_ref().and_then(|l| l.new_on), ..List::default() });
        }
        true
    }

    pub fn use_settled(&mut self) {
        self.use_moving = None;
    }

    // ---- one connector

    pub fn opened(&mut self, id: &str, asked: Asked, got: Result<Connector, ApiError>) {
        self.loading = self.loading.saturating_sub(1);
        match got {
            Ok(c) => {
                self.reached();
                if self.changed.get(id).is_none_or(|at| *at < asked.0) && !self.moving.contains_key(id) {
                    self.apply(c);
                }
            }
            Err(e) => self.failed("Couldn’t load this connector", &e),
        }
    }

    /// Moves one switch. False: it can't be now, and nothing is sent.
    pub fn switch(&mut self, id: &str, on: bool) -> bool {
        if !self.live || self.moving.contains_key(id) {
            return false;
        }
        self.moving.insert(id.to_owned(), on);
        self.problem = None;
        true
    }

    /// Gives one back to the profile's default; the answer goes to [`Page::switched`].
    pub fn follow(&mut self, id: &str) -> bool {
        let to = self.new_on().unwrap_or_else(|| self.one(id).is_some_and(|c| c.on));
        self.switch(id, to)
    }

    /// True when it is on from the next message.
    pub fn switched(&mut self, id: &str, got: Result<(Connector, bool), ApiError>) -> bool {
        self.moving.remove(id);
        match got {
            Ok((c, next)) => {
                // A blocked one does not work from the next message either.
                let next = c.on && next && !c.is_blocked();
                self.touch(id);
                self.apply(c);
                next
            }
            Err(e) => {
                self.failed("Couldn’t change the switch", &e);
                false
            }
        }
    }

    /// Begins a sign-in, a check or an "Always allow". False: one is on its way, or offline.
    pub fn begin(&mut self, id: &str) -> bool {
        if !self.live || self.busy.contains(id) {
            return false;
        }
        self.busy.insert(id.to_owned());
        self.problem = None;
        true
    }

    /// The address to sign in at, already looked at, or `None`: then `problem` says why.
    pub fn sign_in(&mut self, id: &str, got: Result<String, ApiError>) -> Option<String> {
        self.busy.remove(id);
        match got {
            Ok(url) => {
                let good = sign_in_url(&url);
                if good.is_none() {
                    self.problem = Some(NOT_OPENED.to_owned());
                }
                good
            }
            Err(e) => {
                self.failed("Couldn’t start the sign-in", &e);
                None
            }
        }
    }

    /// What came of a check, in the server's sentence.
    pub fn checked(&mut self, id: &str, got: Result<(Connector, Option<String>), ApiError>) -> Option<String> {
        self.busy.remove(id);
        match got {
            Ok((c, said)) => {
                let said = said.unwrap_or_else(|| format!("{}: {}", c.title(), c.line(c.on).0));
                self.touch(id);
                self.apply(c);
                Some(said)
            }
            Err(e) => {
                self.failed("Couldn’t check it", &e);
                None
            }
        }
    }

    pub fn always_set(&mut self, id: &str, got: Result<Connector, ApiError>) {
        self.busy.remove(id);
        match got {
            Ok(c) => {
                self.touch(id);
                self.apply(c);
            }
            Err(e) => self.failed("Couldn’t change that", &e),
        }
    }

    fn apply(&mut self, c: Connector) {
        for r in self.list.iter_mut().flat_map(|l| &mut l.connectors).filter(|r| r.id == c.id) {
            if r.name == c.name {
                *r = Connector { tools: None, ..c.clone() };
            } else {
                // Two that share an id share the switch.
                (r.on, r.follows_default) = (c.on, c.follows_default);
                if !c.on {
                    r.state = State::Off;
                } else if r.state == State::Off {
                    r.state = c.state;
                }
            }
        }
        let tools = c.tools.clone().or_else(|| self.details.get(&c.id).and_then(|d| d.tools.clone()));
        self.details.insert(c.id.clone(), Connector { tools, ..c });
    }
}

fn whole(v: &Value) -> Result<Connector, ApiError> {
    v.get("connector").and_then(Connector::from_json).ok_or(ApiError::NotHearth)
}

impl Api {
    fn connectors_path(&self, profile: &str, rest: &str) -> String {
        self.server.rest(&format!("/api/profiles/{}/connectors{rest}", seg(profile)))
    }

    /// What the server knows, or with `refresh` what Claude says now.
    pub async fn connectors(&self, profile: &str, refresh: bool) -> Result<List, ApiError> {
        let path = self.connectors_path(profile, if refresh { "?refresh=1" } else { "" });
        self.send(self.http.get(path).timeout(Duration::from_secs(CLAUDE_SECONDS))).await.map(|v| List::from_json(&v))
    }

    pub async fn connector(&self, profile: &str, id: &str) -> Result<Connector, ApiError> {
        let path = self.connectors_path(profile, &format!("/{}", seg(id)));
        whole(&self.send(self.http.get(path).timeout(Duration::from_secs(CLAUDE_SECONDS))).await?)
    }

    /// With whether it counts from the next message, not in a run that is going on.
    pub async fn set_connector(&self, profile: &str, id: &str, on: bool) -> Result<(Connector, bool), ApiError> {
        self.change_connector(profile, id, json!({ "on": on })).await
    }

    /// Takes the person's choice away: the profile's default counts again, now and later.
    pub async fn follow_default(&self, profile: &str, id: &str) -> Result<(Connector, bool), ApiError> {
        self.change_connector(profile, id, json!({ "followsDefault": true })).await
    }

    async fn change_connector(&self, profile: &str, id: &str, body: Value) -> Result<(Connector, bool), ApiError> {
        let path = self.connectors_path(profile, &format!("/{}", seg(id)));
        let v = self.send(self.http.patch(path).json(&body)).await?;
        Ok((whole(&v)?, v.str_at("applies") == Some("next_message")))
    }

    pub async fn set_new_connectors(&self, profile: &str, on: bool) -> Result<List, ApiError> {
        let body = json!({ "newConnectors": if on { "on" } else { "off" } });
        self.send(self.http.patch(self.connectors_path(profile, "")).json(&body)).await.map(|v| List::from_json(&v))
    }

    /// The address as the server gave it: see [`sign_in_url`].
    pub async fn sign_in_connector(&self, profile: &str, id: &str) -> Result<String, ApiError> {
        let path = self.connectors_path(profile, &format!("/{}/sign-in", seg(id)));
        let v = self.send(self.http.post(path).timeout(Duration::from_secs(CLAUDE_SECONDS)).json(&json!({}))).await?;
        Ok(v.str_at("url").unwrap_or("").to_owned())
    }

    pub async fn check_connector(&self, profile: &str, id: &str) -> Result<(Connector, Option<String>), ApiError> {
        let path = self.connectors_path(profile, &format!("/{}/check", seg(id)));
        let v = self.send(self.http.post(path).timeout(Duration::from_secs(CLAUDE_SECONDS)).json(&json!({}))).await?;
        Ok((whole(&v)?, sentence(&v, "message")))
    }

    /// Lets one tool run without a question, or asks again.
    pub async fn set_tool_always(&self, profile: &str, id: &str, tool: &str, allow: bool) -> Result<Connector, ApiError> {
        let path = self.connectors_path(profile, &format!("/{}/always", seg(id)));
        whole(&self.send(self.http.put(path).json(&json!({ "tool": tool, "allow": allow }))).await?)
    }

    /// Whether the profile's Claude chats use connectors at all. Every switch is kept meanwhile.
    pub async fn use_connectors(&self, profile: &str, on: bool) -> Result<(), ApiError> {
        let path = self.server.rest(&format!("/api/profiles/{}/access", seg(profile)));
        self.send(self.http.patch(path).json(&json!({ "accountConnectors": on }))).await.map(|_| ())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn c(name: &str, state: State, on: bool) -> Connector {
        Connector { id: name.replace(' ', "_"), name: name.to_owned(), state, on, message: None, can_sign_in: false, tools: None, follows_default: None, blocked: false }
    }

    fn tool(name: &str, read_only: bool, destructive: bool, asks: bool, always: bool) -> Tool {
        Tool { name: name.to_owned(), read_only, destructive, asks, always, can_always: !destructive }
    }

    fn list(l: &[Connector]) -> List {
        List { available: true, connectors: l.to_vec(), ..List::default() }
    }

    fn live(l: &[Connector]) -> Page {
        let mut p = Page::default();
        let asked = p.load();
        p.loaded(asked, Ok(list(l)));
        p
    }

    fn row<'a>(p: &'a Page, id: &str) -> &'a Connector {
        p.list.as_ref().unwrap().connectors.iter().find(|c| c.id == id).unwrap()
    }

    fn refused() -> ApiError {
        ApiError::Server { status: 503, message: "Claude is busy.".into(), code: "unavailable".into() }
    }

    #[test]
    fn a_list_is_read_and_what_is_missing_or_new_is_never_ready_or_harmless() {
        let l = List::from_json(&json!({"available": true, "reason": null, "message": null, "checkedAt": 5, "connectors": [
            {"id": "A", "name": "Example Mail", "state": "ready", "on": true}, {"name": "no id"}, {"id": "B", "state": "resting"}]}));
        assert_eq!(l.connectors.iter().map(Connector::title).collect::<Vec<_>>(), ["Example Mail", "B"]);
        assert_eq!((l.connectors[1].state, l.connectors[1].on), (State::Unknown, false));
        assert_eq!(List::from_json(&l.to_json()), l);
        let t = Connector::from_json(&json!({"id": "A", "tools": [{"name": "x"}, {"name": "wipe", "destructive": true, "canAlwaysAllow": true}]})).unwrap().tools.unwrap();
        assert!(t[0].asks && !t[0].can_always && !t[1].can_always && !t[1].chooses());
    }

    #[test]
    fn every_state_in_a_word_or_two() {
        let say = |s, on| c("X", s, on).line(on);
        assert_eq!([State::Ready, State::NeedsSignIn, State::Connecting].map(|s| say(s, true)), [("Ready", false), ("Needs a sign-in", true), ("Connecting", false)]);
        assert_eq!([State::NotAnswering, State::Blocked, State::Unknown].map(|s| say(s, true)), [("Not answering", true), ("Blocked by your organization", false), ("Not known", false)]);
        assert_eq!((say(State::NeedsSignIn, false), say(State::Blocked, false).0), (("Off", false), "Blocked by your organization"));
        assert_eq!(c("X", State::Off, false).line(true), ("Checking", false));
    }

    #[test]
    fn a_row_stays_where_it_is_and_a_new_one_goes_last() {
        let first = vec![c("Beta", State::Ready, true), c("Alpha", State::Ready, true)];
        assert_eq!(placed(first.clone(), &[]), first);
        let order: Vec<String> = first.iter().map(Connector::key).collect();
        let now = placed(vec![c("Aaa", State::Ready, true), c("Alpha", State::Ready, true), c("Beta", State::Off, false)], &order);
        assert_eq!(now.iter().map(Connector::title).collect::<Vec<_>>(), ["Beta", "Alpha", "Aaa"]);
    }

    #[test]
    fn waiting_for_a_sign_in_counts_also_while_it_is_off() {
        assert!(c("Calendar", State::NeedsSignIn, true).waits());
        assert!(Connector { can_sign_in: true, ..c("Calendar", State::Off, false) }.waits());
        assert!(!c("Notes", State::Off, false).waits());
        assert!(!Connector { can_sign_in: true, ..c("Chat", State::NotAnswering, true) }.waits());
        assert_eq!([1, 16].map(waiting), ["1 needs a sign-in", "16 need a sign-in"]);
    }

    /// The server's own answers, the same file as the phone's.
    fn shared() -> Value {
        serde_json::from_str(include_str!("../../../docs/fixtures/connector-default.json")).unwrap()
    }

    #[test]
    fn the_servers_answers_say_which_follow_the_default_and_one_goes_back() {
        let v = shared();
        let can = |v: &Value| crate::projects::Features::from_json(v).connector_default;
        assert_eq!((can(&v["features"]), can(&json!({"connectors": 1}))), (true, false));
        let l = List::from_json(&v["list"]);
        let rows: Vec<String> = l.connectors.iter().map(|c| format!("{}: {}", c.title(), c.row(c.on).0)).collect();
        let as_said = ["Example Mail: Ready · Set here", "Example Calendar: Needs a sign-in", "Example Board: Blocked by your organization", "Example Notes: Off · Set here", "Example Files: Blocked by your organization · Set here"];
        assert_eq!(rows, as_said);
        assert_eq!([0, 1].map(|i| l.connectors[i].whose()), [Some(SET_HERE), Some(FOLLOWS)]);
        assert_eq!(c("X", State::Ready, true).whose(), None, "not said, not claimed");
        assert_eq!(l.to_json()["connectors"].as_array().unwrap().iter().filter_map(Connector::from_json).collect::<Vec<_>>(), l.connectors);

        let answer = |i: usize| {
            let a = &v["steps"][i]["answer"];
            (whole(a).unwrap(), a["applies"] == "next_message")
        };
        let id = "Example_Notes";
        let mut p = live(&l.connectors);
        p.list.as_mut().unwrap().new_on = Some(true);
        assert!(p.follow(id) && !p.follow(id) && p.is_on(row(&p, id)), "it goes to where the default is, one at a time");
        assert!(p.switched(id, Ok(answer(0))), "on from the next message");
        assert_eq!((row(&p, id).on, row(&p, id).follows_default), (true, Some(true)));
        let asked = p.set_new(false).unwrap();
        p.new_set(asked, Ok(List::from_json(&v["steps"][1]["answer"])));
        assert_eq!((row(&p, id).on, row(&p, "Example_Mail").on), (false, true), "it changes with the default again, one set here does not");
        assert!(p.follow("Example_Mail") && !p.switched("Example_Mail", Err(refused())));
        assert_eq!((row(&p, "Example_Mail").follows_default, p.problem.as_deref()), (Some(false), Some("Claude is busy.")));
        assert!(p.follow("Example_Mail") && !p.switched("Example_Mail", Ok(answer(2))), "off counts at once");
        assert!(!row(&p, "Example_Mail").on);
        let blocked = Connector { on: true, ..row(&p, "Example_Files").clone() };
        assert!(p.follow("Example_Files") && !p.switched("Example_Files", Ok((blocked, true))), "a blocked one does not work then either");
    }

    #[test]
    fn one_that_is_blocked_is_never_switched_on_and_says_who_can_change_it() {
        let l = List::from_json(&shared()["list"]);
        let one = |n: &str| l.connectors.iter().find(|c| c.id == n).unwrap().clone();
        let (board, files) = (one("Example_Board"), one("Example_Files"));
        assert!(board.on && board.may_switch(true) && !board.may_switch(false) && !files.may_switch(files.on));
        for b in [board, files] {
            assert_eq!(b.why(), Some(ADMIN));
            assert!(!b.can_check() && !Connector { can_sign_in: true, ..b }.waits());
        }
        let cal = one("Example_Calendar");
        assert_eq!(cal.why(), None, "the button says it");
        assert_eq!(Connector { can_sign_in: false, ..cal }.why(), Some("Sign in to Example Calendar on claude.ai."));
    }

    #[test]
    fn only_what_the_server_says_runs_alone_is_under_runs_by_itself() {
        let tools = vec![
            tool("search", true, false, false, false),
            tool("odd", true, false, true, false),
            tool("both", true, true, false, false),
            tool("send", false, false, true, false),
            tool("draft", false, false, false, true),
            tool("claims", false, false, false, false),
        ];
        let mail = Connector { tools: Some(tools), ..c("Mail", State::Ready, true) };
        let (asks, runs) = mail.groups();
        assert_eq!(runs.iter().map(|t| t.name.as_str()).collect::<Vec<_>>(), ["search"]);
        assert_eq!(asks.iter().map(|t| t.name.as_str()).collect::<Vec<_>>(), ["odd", "both", "send", "draft", "claims"]);
    }

    #[test]
    fn tool_names_in_words_and_as_they_are_when_two_would_read_the_same() {
        let two = Connector { tools: Some(["send_it", "send-it", "read_it"].map(|n| tool(n, false, false, true, false)).to_vec()), ..c("Mail", State::Ready, true) };
        let lines: Vec<String> = two.tools.iter().flatten().map(|t| two.tool_line(t)).collect();
        assert_eq!(lines, ["send_it", "send-it", "Read it"]);
    }

    #[test]
    fn an_empty_page_says_the_servers_reason_and_offers_what_helps() {
        let no = |reason: &str, message: &str| List { reason: reason.into(), message: Some(message.into()), ..List::default() }.empty();
        assert_eq!(no("not_signed_in", "Sign in to Claude on the server."), ("Sign in to Claude on the server.".into(), Fix::Retry));
        assert_eq!(no("account_connectors_off", "They are off here."), ("Claude connectors are off in this profile.".into(), Fix::TurnOn));
        assert_eq!(no("a_new_reason", "Something new."), ("Something new.".into(), Fix::Retry));
        assert_eq!(list(&[]).empty(), (NONE.into(), Fix::Retry));
    }

    #[test]
    fn claude_is_asked_again_only_when_the_list_is_old() {
        let at = |checked_at| List { checked_at, ..list(&[]) };
        assert!(at(None).old(1_000_000) && at(Some(1)).old(1_000_000));
        assert!(!at(Some(999_000)).old(1_000_000) && !List::default().old(1_000_000));
        assert!(!List { checking: true, ..list(&[]) }.old(1_000_000));
    }

    #[test]
    fn only_plain_https_links_on_claude_are_opened() {
        for ok in ["https://claude.ai/settings/connectors?x=1#a", "https://claude.com/a", "https://CLAUDE.ai/a"] {
            assert!(sign_in_url(ok).is_some_and(|u| u.starts_with("https://claude.")), "{ok}");
        }
        for no in [
            "",
            "http://claude.ai/a",
            "https://claude.ai.example.com/",
            "https://example.com/claude.ai",
            "https://claude.ai@example.com/",
            "https://sam@claude.ai/",
            "https://claude.ai:8443/a",
            "https://www.claude.ai/",
            "https://notclaude.ai/",
            "javascript:alert(1)",
            "https:\\\\claude.ai\\a",
            "https://claude.ai\\@example.com/",
            " https://claude.ai/",
            "https://cl\u{430}ude.ai/",
        ] {
            assert_eq!(sign_in_url(no), None, "{no}");
        }
    }

    #[test]
    fn a_switch_moves_at_once_is_sent_once_and_goes_back_when_refused() {
        let mut p = live(&[c("Notes", State::Off, false)]);
        assert!(p.switch("Notes", true) && !p.switch("Notes", false), "one at a time");
        assert!(p.is_on(row(&p, "Notes")));
        assert!(p.switched("Notes", Ok((c("Notes", State::Ready, true), true))), "on from the next message");
        assert_eq!((row(&p, "Notes").on, row(&p, "Notes").state), (true, State::Ready));
        assert!(p.switch("Notes", false) && !p.switched("Notes", Err(refused())));
        assert!(p.is_on(row(&p, "Notes")) && p.live);
        assert_eq!(p.problem.as_deref(), Some("Claude is busy."));
    }

    #[test]
    fn a_list_that_was_on_its_way_before_a_change_does_not_put_it_back() {
        let old = [c("Notes", State::Ready, true), c("Mail", State::Connecting, true)];
        let mut p = live(&old);
        let before = p.load();
        assert!(p.switch("Notes", false));
        p.switched("Notes", Ok((c("Notes", State::Off, false), false)));
        let new = [c("Notes", State::Ready, true), c("Mail", State::Ready, true)];
        p.loaded(before, Ok(list(&new)));
        assert!(!row(&p, "Notes").on);
        assert_eq!(row(&p, "Mail").state, State::Ready, "the others are news");
        // Two lists: the later one counts, whichever comes last.
        let (a, b) = (p.load(), p.load());
        p.loaded(b, Ok(list(&[c("Mail", State::Ready, true)])));
        p.loaded(a, Ok(list(&old)));
        assert_eq!(p.list.as_ref().unwrap().connectors.len(), 1);
        assert!(!p.loading());
    }

    #[test]
    fn offline_shows_the_last_list_and_changes_nothing() {
        let mut p = Page::default();
        p.saved(&live(&[c("Mail", State::Ready, true)]).to_json().unwrap());
        assert!(!p.switch("Mail", false) && !p.begin("Mail") && p.set_new(true).is_none() && !p.set_used(false), "a copy can't be changed");
        let asked = p.load();
        p.loaded(asked, Err(ApiError::Unreachable));
        assert!(p.offline && !p.live && row(&p, "Mail").on);
        let mut p = live(&[c("Mail", State::Ready, true)]);
        p.switch("Mail", false);
        p.switched("Mail", Err(ApiError::Unreachable));
        assert!(!p.live && p.is_on(row(&p, "Mail")));
    }

    #[test]
    fn the_main_switch_empties_the_page_and_the_default_changes_its_rows() {
        let mut p = live(&[c("Mail", State::Ready, true), c("Notes", State::Off, false)]);
        let asked = p.set_new(true).unwrap();
        assert_eq!((p.new_on(), p.set_new(false).is_none()), (Some(true), true));
        let late = p.load();
        assert!(p.new_set(asked, Ok(List { new_on: Some(true), ..list(&[c("Mail", State::Ready, true), c("Notes", State::Ready, true)]) })));
        assert!(row(&p, "Notes").on);
        p.loaded(late, Ok(list(&[c("Notes", State::Off, false)])));
        assert!(row(&p, "Notes").on, "asked for before the answer: it may have the old default");
        assert!(p.set_used(false) && !p.used());
        assert!(p.used_set(Ok(())));
        assert_eq!(p.list.as_ref().unwrap().empty().1, Fix::TurnOn);
        p.use_settled();
        assert!(!p.used() && p.set_used(true) && p.used());
        assert!(!p.used_set(Err(refused())) && !p.used());
    }

    #[test]
    fn a_sign_in_opens_only_claude_and_a_check_says_what_came_of_it() {
        let mut p = live(&[c("Calendar", State::NeedsSignIn, true)]);
        assert!(p.begin("Calendar") && !p.begin("Calendar"));
        assert_eq!(p.sign_in("Calendar", Ok("https://example.com/".into())), None);
        assert_eq!(p.problem.as_deref(), Some(NOT_OPENED));
        assert!(p.begin("Calendar") && p.problem.is_none());
        assert_eq!(p.sign_in("Calendar", Ok("https://claude.ai/x".into())).as_deref(), Some("https://claude.ai/x"));
        assert!(p.begin("Calendar"));
        assert_eq!(p.checked("Calendar", Ok((c("Calendar", State::Ready, true), None))).as_deref(), Some("Calendar: Ready"));
        assert_eq!(row(&p, "Calendar").state, State::Ready);
    }

    #[test]
    fn two_connectors_with_one_id_share_the_switch_and_both_stay() {
        let mut two = [c("Fake Mail", State::Off, false), c("Fake_Mail", State::Off, false)];
        two[1].id = two[0].id.clone();
        let mut p = live(&two);
        p.switch("Fake_Mail", true);
        p.switched("Fake_Mail", Ok((c("Fake Mail", State::Ready, true), true)));
        let l = &p.list.as_ref().unwrap().connectors;
        assert_eq!(l.iter().map(|c| (c.title(), c.on)).collect::<Vec<_>>(), [("Fake Mail".to_owned(), true), ("Fake_Mail".to_owned(), true)]);
    }
}
