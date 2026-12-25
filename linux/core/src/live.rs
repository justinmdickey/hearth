//! Cards that keep themselves up to date (docs/backend/PROTOCOL.md, "Live cards"): how fresh one
//! is, in words, and the list of what is being read. Nothing here knows where a card is shown.

use serde_json::Value;

use crate::api::ApiError;
use crate::json::JsonExt;

pub const TITLE: &str = "Live cards";
pub const REFRESH: &str = "Refresh now";
pub const REFRESHING: &str = "Updating…";
pub const NONE: &str = "No live cards yet";
pub const ASK_FOR_ONE: &str = "Ask Hearth in a chat for a card that stays up to date.";
/// Over the ones no card uses: the server keeps them a while, for Undo.
pub const NOT_SHOWN: &str = "Not shown";
pub const SCRIPT: &str = "Script";
pub const DELETE: &str = "Delete this live card?";
pub const DELETE_NOTE: &str = "Its values and history are deleted too. You can’t undo this.";

/// The app says this often that somebody looks. The server holds it for twice as long.
pub const LOOK_EVERY: std::time::Duration = std::time::Duration::from_secs(60);
/// Nobody looked for this long: what is here may be old, and no event has said so.
pub const LOOK_HOLDS: std::time::Duration = std::time::Duration::from_secs(120);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum State {
    Ok,
    /// The newest try failed: the values are the last good ones.
    Stale,
    Off,
}

impl State {
    fn of(word: Option<&str>) -> Option<State> {
        match word? {
            "ok" => Some(State::Ok),
            "stale" => Some(State::Stale),
            "off" => Some(State::Off),
            _ => None,
        }
    }
}

/// Why a card is in its state.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Reason {
    /// Nothing failed, it is read again any moment.
    Waiting,
    /// Nothing failed, it is read again when somebody opens its chat.
    Look,
    Archived,
    Deleted,
    OffPerson,
    OffServer,
    /// The assistant made it again in the same turn.
    Replaced,
    /// Something that is said in the server's own sentence.
    Other,
}

impl Reason {
    /// The server's `code` for it. An older server sends none, and a later one may have new words:
    /// then its sentence tells, which never changes.
    fn of(code: Option<&str>, state: State, error: Option<&str>) -> Option<Reason> {
        Some(match (state, code) {
            (State::Ok, _) => return None,
            (State::Off, Some("off_person")) => Reason::OffPerson,
            (State::Off, Some("off_server")) => Reason::OffServer,
            (State::Off, Some("replaced")) => Reason::Replaced,
            (State::Off, _) if error.is_none() => Reason::OffPerson,
            (State::Off, _) => Reason::OffServer,
            (State::Stale, Some("waiting")) => Reason::Waiting,
            (State::Stale, Some("look")) => Reason::Look,
            (State::Stale, Some("archived")) => Reason::Archived,
            (State::Stale, Some("deleted")) => Reason::Deleted,
            (State::Stale, Some("failed" | "late" | "unavailable")) => Reason::Other,
            (State::Stale, _) => match error {
                Some("This project is archived.") => Reason::Archived,
                Some("This chat is deleted.") => Reason::Deleted,
                Some(e) if e.starts_with("It is being read again") => Reason::Waiting,
                Some(e) if e.starts_with("It is read again") => Reason::Look,
                _ => Reason::Other,
            },
        })
    }
}

/// How fresh the values of a live card are.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Live {
    pub id: String,
    pub state: State,
    /// When the values were true, in ms.
    pub at: Option<i64>,
    pub error: Option<String>,
    /// `None` while it is fine.
    pub reason: Option<Reason>,
}

/// The line under a live card. `warns`: the values may not be true any more.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Line {
    pub words: String,
    pub warns: bool,
}

/// The first sentence, without its period.
fn first(words: &str) -> &str {
    words.split_once(". ").map_or(words, |w| w.0).trim_end_matches('.')
}

impl Live {
    /// `None` for a state this app does not know: the card then shows what the server wrote.
    pub fn from_json(v: &Value) -> Option<Live> {
        let id = v.str_at("id").filter(|i| !i.is_empty())?;
        let error = v.str_at("error").map(crate::approval::visible).map(|e| e.trim().to_owned()).filter(|e| !e.is_empty());
        let state = State::of(v.str_at("state"))?;
        let reason = Reason::of(v.str_at("reason"), state, error.as_deref());
        Some(Live { id: id.to_owned(), state, at: v.i64_at("at"), error, reason })
    }

    fn age(&self, now: i64) -> String {
        match self.at.map(|at| crate::projects::span((now - at).max(0))) {
            None => "Not read yet".to_owned(),
            Some(s) if s == "just now" => "Updated just now".to_owned(),
            Some(s) => format!("Updated {s} ago"),
        }
    }

    /// The line of one nothing reads, for its project is archived. That is no fault.
    pub fn at_rest(&self, now: i64) -> Line {
        // Why it was switched off is no news where nothing is read anyway.
        if self.state == State::Off {
            return Line { words: "Switched off".to_owned(), warns: false };
        }
        Line { words: format!("Archived · {}", self.age(now)), warns: false }
    }

    /// Nothing can read it again: its chat is deleted, or its project archived.
    pub fn rests(&self) -> bool {
        matches!(self.reason, Some(Reason::Archived | Reason::Deleted))
    }

    /// The whole sentence about what is wrong, where there is room for it.
    pub fn why(&self) -> Option<&str> {
        self.error.as_deref().filter(|_| !matches!(self.reason, None | Some(Reason::Waiting | Reason::Look)))
    }

    /// `now` is this device's clock: the age is right for a kept copy too.
    pub fn line(&self, now: i64, connected: bool) -> Line {
        if self.state == State::Off {
            // The person did it, or the server says why it did.
            let why = self.error.as_deref().filter(|_| self.reason != Some(Reason::OffPerson)).map(|e| format!(" · {}", first(e)));
            return Line { words: format!("Switched off{}", why.unwrap_or_default()), warns: false };
        }
        let age = self.age(now);
        if !connected {
            return Line { words: format!("Not connected · {age}"), warns: true };
        }
        if self.state == State::Ok {
            return Line { words: age, warns: false };
        }
        match self.reason {
            Some(Reason::Waiting) if self.at.is_none() || age == "Updated just now" => return Line { words: REFRESHING.to_owned(), warns: false },
            Some(Reason::Waiting) => return Line { words: format!("{age} · {REFRESHING}"), warns: false },
            Some(Reason::Look) => return Line { words: age, warns: false },
            _ => {}
        }
        let why = self.error.as_deref().map_or("Not up to date", |e| e.trim_end_matches('.'));
        Line { words: format!("{age} · {why}"), warns: true }
    }
}

impl Line {
    /// With who wrote the card, as the one quiet line under it. Where it has to wrap, it does so
    /// between the two.
    pub fn signed(self) -> Line {
        let by = crate::layout::BY_HEARTH.replace(' ', "\u{a0}");
        Line { words: format!("{}\u{a0}· {by}", self.words), ..self }
    }
}

/// One thing the server reads again and again.
#[derive(Clone, Debug, PartialEq)]
pub struct Widget {
    pub live: Live,
    /// The card's title. Empty when no card uses it.
    pub title: String,
    /// A card on Home, on a project’s page or in a chat shows it.
    pub placed: bool,
    /// The name of the project whose page that is, or of the chat it is in.
    pub project: Option<String>,
    /// Nothing reads it although it is on: its project is archived.
    pub rests: bool,
    pub on: bool,
    /// Its source in plain words.
    pub source: String,
    pub every: i64,
    /// The whole text of its script, when it has one.
    pub script: Option<String>,
}

fn source(v: &Value) -> String {
    let word = |k: &str| v.str_at(k).map(crate::approval::visible).unwrap_or_default();
    match v.str_at("type").unwrap_or("") {
        "command" => "A script".to_owned(),
        "device" if word("entity").is_empty() => "A device".to_owned(),
        "device" => format!("A device, {}", word("entity")),
        "hearth" => match v.str_at("fact").unwrap_or("") {
            "inbox" => "Your Inbox",
            "reminder" => "Your next reminder",
            "project_checks" => "Project checks",
            "project_changes" => "Project changes",
            "project_release" => "Project releases",
            _ => "Hearth",
        }
        .to_owned(),
        _ => "Another source".to_owned(),
    }
}

pub fn every(seconds: i64) -> String {
    match seconds {
        60 => "Every minute".to_owned(),
        3600 => "Every hour".to_owned(),
        86_400 => "Every day".to_owned(),
        s if s % 3600 == 0 => format!("Every {} hr", s / 3600),
        s if s % 60 == 0 => format!("Every {} min", s / 60),
        s => format!("Every {s} sec"),
    }
}

impl Widget {
    pub fn from_json(v: &Value) -> Option<Widget> {
        let place = v.get("place").filter(|p| p.is_object());
        let from = v.get("source").cloned().unwrap_or_default();
        let on = v.bool_at("on") != Some(false);
        let ours = place.filter(|p| p.str_at("type") == Some("project"));
        // The project's name, or the title of the chat it is in.
        let whose = place.filter(|p| matches!(p.str_at("type"), Some("project" | "chat")));
        let mut live = v.as_object()?.clone();
        // A state of a later server: what the switch says still holds.
        if State::of(v.str_at("state")).is_none() {
            live.insert("state".to_owned(), (if on { "stale" } else { "off" }).into());
        }
        Some(Widget {
            live: Live::from_json(&live.into())?,
            title: place.and_then(|p| p.str_at("title")).map(crate::approval::visible).unwrap_or_default(),
            placed: place.is_some(),
            project: whose.and_then(|p| p.str_at("name")).map(crate::approval::visible).filter(|n| !n.trim().is_empty()),
            rests: ours.is_some() && on && v.i64_at("nextAt").is_none(),
            on,
            source: source(&from),
            every: v.i64_at("every").unwrap_or(0),
            script: from.str_at("script").filter(|_| from.str_at("type") == Some("command")).map(crate::approval::visible),
        })
    }

    pub fn name(&self) -> &str {
        if self.title.is_empty() {
            &self.source
        } else {
            &self.title
        }
    }

    pub fn line(&self, now: i64, connected: bool) -> Line {
        if self.rests {
            self.live.at_rest(now)
        } else {
            self.live.line(now, connected)
        }
    }

    pub fn about(&self) -> String {
        let mut parts: Vec<String> = self.project.iter().cloned().collect();
        // Without a title the source is its name already.
        if !self.title.is_empty() {
            parts.push(self.source.clone());
        }
        if self.every > 0 {
            parts.push(every(self.every));
        }
        parts.join(" · ")
    }
}

/// The answer with all of them: first those a card shows.
pub fn list(v: &Value) -> Vec<Widget> {
    let mut all: Vec<Widget> = v.arr_at("widgets").iter().filter_map(Widget::from_json).collect();
    all.sort_by_key(|w| !w.placed);
    all
}

/// Why it was not read just now.
pub fn refused(e: &ApiError) -> String {
    match e {
        ApiError::Unreachable => "Couldn’t reach the server".to_owned(),
        ApiError::Server { status: 429, .. } => "It was read a moment ago".to_owned(),
        ApiError::Server { status: 409, message, .. } if message.ends_with("is archived.") || message.ends_with("is deleted.") => message.trim_end_matches('.').to_owned(),
        ApiError::Server { status: 409, .. } => "This live card is switched off".to_owned(),
        ApiError::Server { status: 404, .. } => "This live card is no longer kept".to_owned(),
        _ => e.plain(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use pretty_assertions::assert_eq;

    fn fixture() -> Value {
        serde_json::from_str(include_str!("../../../docs/fixtures/live-widgets.json")).unwrap()
    }

    #[test]
    fn the_line_says_how_old_the_values_are_and_what_is_wrong() {
        let f = fixture();
        let now = f["now"].as_i64().unwrap();
        for l in f["lines"].as_array().unwrap() {
            let mut live = l.clone();
            live["id"] = "wgt_1".into();
            let line = Live::from_json(&live).unwrap().line(now, l["connected"] == true);
            assert_eq!((line.words.as_str(), line.warns), (l["words"].as_str().unwrap(), l["warns"] == true), "{l}");
        }
    }

    #[test]
    fn the_list_is_in_plain_words() {
        let f = fixture();
        let all = list(&f);
        for (w, r) in all.iter().zip(f["rows"].as_array().unwrap()) {
            assert_eq!((w.name(), w.about().as_str(), w.script.is_some()), (r["title"].as_str().unwrap(), r["about"].as_str().unwrap(), r["script"] == true));
        }
        assert_eq!(all.iter().map(|w| (w.placed, w.on)).collect::<Vec<_>>(), [(true, true), (true, true), (true, false), (false, true), (false, true)]);
        assert!(all[0].script.as_ref().unwrap().contains("df --output=pcent"), "the whole script");
        for e in f["every"].as_array().unwrap() {
            assert_eq!(every(e[0].as_i64().unwrap()), e[1].as_str().unwrap());
        }
    }

    #[test]
    fn a_card_of_a_project_names_it_and_rests_with_it() {
        let f: Value = serde_json::from_str(include_str!("../../../docs/fixtures/project-pages.json")).unwrap();
        let now = f["now"].as_i64().unwrap();
        for (w, r) in list(&f).iter().zip(f["rows"].as_array().unwrap()) {
            assert_eq!(serde_json::json!({"title": w.name(), "about": w.about(), "line": w.line(now, true).words, "rests": w.rests}), *r);
        }
        assert_eq!(list(&f).len(), f["rows"].as_array().unwrap().len());
        let archived = ApiError::Server { status: 409, message: f["conflict"]["message"].as_str().unwrap().into(), code: "conflict".into() };
        assert_eq!(refused(&archived), "This project is archived");
    }

    #[test]
    fn nothing_of_a_later_server_stops_the_list() {
        let all = list(&serde_json::json!({"widgets": [{"id": "a", "state": "paused", "on": false}, {"id": ""}, 7, {"id": "b", "state": "new", "source": null}]}));
        assert_eq!(all.iter().map(|w| (w.live.state, w.name(), w.every)).collect::<Vec<_>>(), [(State::Off, "Another source", 0), (State::Stale, "Another source", 0)]);
        assert!(list(&Value::Null).is_empty());
    }

    #[test]
    fn a_refused_refresh_says_why() {
        let of = |status| refused(&ApiError::Server { status, message: "it was read".into(), code: "slow_down".into() });
        assert_eq!((of(429).as_str(), of(409).as_str(), of(500).as_str()), ("It was read a moment ago", "This live card is switched off", "it was read"));
        assert_eq!(refused(&ApiError::Unreachable), "Couldn’t reach the server");
    }

    #[test]
    fn the_server_says_that_it_has_them() {
        let on = |v: Value| crate::projects::Features::from_json(&v).widgets;
        assert_eq!((on(fixture()["features"].clone()), on(serde_json::json!({"layout": 2}))), (true, false));
    }
}
