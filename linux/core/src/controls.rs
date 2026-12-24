//! Controls: what Hearth can reach, what it was allowed to do, and what it does on its own.
//! The words are those of the phone app.

use std::collections::BTreeMap;

use serde_json::Value;

use crate::brain::{Automation, Schedule};
use crate::json::JsonExt;

/// What stands beside "Approvals": how many chats wait for the person, or nothing.
pub fn needs_you(waiting: usize) -> String {
    match waiting {
        0 => String::new(),
        1 => "1 needs you".to_owned(),
        n => format!("{n} need you"),
    }
}

/// Something the server can be allowed to use. Only what the server really has.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Tool {
    Home,
    Web,
    Shell,
}

impl Tool {
    pub const ALL: [Tool; 3] = [Tool::Home, Tool::Web, Tool::Shell];

    pub fn label(self) -> &'static str {
        ["Smart home", "Web search", "Shell and files"][self as usize]
    }

    /// Its switch on the server.
    pub fn key(self) -> &'static str {
        ["home_assistant", "web", "shell"][self as usize]
    }
}

/// The server's switches, by key.
pub type Access = BTreeMap<String, bool>;

pub fn read_access(v: &Value) -> Access {
    v.as_object().into_iter().flatten().filter_map(|(k, v)| v.as_bool().map(|on| (k.clone(), on))).collect()
}

/// The server's connection to Home Assistant. Its token is never sent here.
#[derive(Clone, Debug, PartialEq, Default)]
pub struct Home {
    pub connected: bool,
    pub url: String,
    pub user: Option<String>,
    pub error: Option<String>,
}

impl Home {
    pub fn from_json(v: &Value) -> Home {
        let some = |key: &str| v.str_at(key).filter(|s| !s.is_empty()).map(str::to_owned);
        Home { connected: v.bool_at("connected") == Some(true), url: v.str_at("url").unwrap_or("").to_owned(), user: some("user"), error: some("error") }
    }

    pub fn line(&self) -> String {
        match (self.connected, &self.user, &self.error) {
            (true, Some(user), _) => format!("Connected as {user}"),
            (true, None, _) => "Connected".to_owned(),
            (false, _, Some(why)) => why.clone(),
            _ => "Not connected".to_owned(),
        }
    }

    /// Whether there is something new to connect with.
    pub fn can_connect(&self, url: &str, token: &str) -> bool {
        !token.trim().is_empty() || (!url.trim().is_empty() && url.trim() != self.url)
    }
}

/// A question that was answered, or ran out.
#[derive(Clone, Debug, PartialEq)]
pub struct Answered {
    pub chat: String,
    pub title: String,
    pub what: String,
    pub result: String,
    pub at: i64,
}

impl Answered {
    /// `None` for one still waiting, and for what cannot be read.
    pub fn from_json(v: &Value) -> Option<Answered> {
        let s = |key: &str| v.str_at(key).unwrap_or("").to_owned();
        let result = v.str_at("result").filter(|r| !r.is_empty() && *r != "pending")?.to_owned();
        let what = [s("what"), s("where"), s("tool")].into_iter().find(|w| !w.trim().is_empty())?;
        Some(Answered { chat: s("chatId"), title: s("chatTitle"), what, result, at: v.get("askedAt").and_then(Value::as_i64).unwrap_or(0) })
    }

    pub fn line(&self, now: i64, offset: i64) -> String {
        let result = match self.result.as_str() {
            "allow" => "Allowed".to_owned(),
            "deny" => "Denied".to_owned(),
            "timeout" => "Timed out".to_owned(),
            "cancelled" => "Canceled".to_owned(),
            other => other.to_owned(),
        };
        let parts = [result, self.title.clone(), crate::chat_list::when_label(self.at, now, offset)];
        parts.into_iter().filter(|p| !p.is_empty()).collect::<Vec<_>>().join(" · ")
    }
}

/// What the page knows. The switches and Home Assistant are the server's, for all profiles;
/// the automations and the answers are the profile's.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Controls {
    pub profile: String,
    pub access: Option<Access>,
    pub home: Option<Home>,
    pub automations: Option<Vec<Automation>>,
    pub answered: Option<Vec<Answered>>,
    /// The answers could not be read; the rest of the page can still be there.
    pub answered_lost: bool,
    pub offline: bool,
    /// One line about what went wrong or was done, for a moment.
    pub note: Option<String>,
}

impl Controls {
    pub fn of(profile: &str) -> Controls {
        Controls { profile: profile.to_owned(), ..Controls::default() }
    }

    pub fn allows(&self, tool: Tool) -> bool {
        self.access.as_ref().is_some_and(|a| a.get(tool.key()) == Some(&true))
    }

    /// What stands at the end of a tool's row. Smart home needs its connection too.
    pub fn tool_line(&self, tool: Tool) -> &'static str {
        match (tool, &self.home, &self.access) {
            (_, _, None) => "",
            (Tool::Home, None, _) => "",
            (Tool::Home, Some(h), _) if !h.connected => "Not connected",
            (Tool::Home, ..) if self.allows(tool) => "Connected",
            _ if self.allows(tool) => "Allowed",
            _ => "Off",
        }
    }

    pub fn find(&self, id: &str) -> Option<&Automation> {
        self.automations.iter().flatten().find(|a| a.id == id)
    }

    pub fn saved(&mut self, a: Automation) {
        let list = self.automations.get_or_insert_default();
        match list.iter_mut().find(|x| x.id == a.id) {
            Some(old) => *old = a,
            None => list.push(a),
        }
    }
}

/// An automation being made or changed. What is typed stays until it is saved.
#[derive(Clone, Debug, PartialEq)]
pub struct Plan {
    pub was: Option<Automation>,
    pub now: Automation,
    /// The time as it is typed.
    pub time: String,
    pub saving: bool,
    pub problem: Option<String>,
}

impl Plan {
    /// A new one runs every day at 8, once it is switched on.
    pub fn new() -> Plan {
        let first = Schedule::default();
        Plan { was: None, now: Automation { schedule: first.cron(), ..Automation::default() }, time: first.time(), saving: false, problem: None }
    }

    pub fn open(a: &Automation) -> Plan {
        let time = Schedule::parse(&a.schedule).map_or_else(String::new, |s| s.time());
        Plan { was: Some(a.clone()), now: a.clone(), time, saving: false, problem: None }
    }

    /// Its days; none for one that runs at times this app doesn't show as days.
    pub fn days(&self) -> [bool; 7] {
        Schedule::parse(&self.now.schedule).map_or([false; 7], |s| s.days)
    }

    /// The last day stays: one that never runs is one that is off.
    pub fn set_days(&mut self, days: [bool; 7]) {
        if days.contains(&true) {
            let was = Schedule::parse(&self.now.schedule).unwrap_or_default();
            if self.time.is_empty() {
                self.time = was.time();
            }
            self.now.schedule = Schedule { days, ..was }.cron();
        }
    }

    pub fn set_time(&mut self, typed: &str) {
        typed.clone_into(&mut self.time);
        if let Some((hour, minute)) = Schedule::read_time(typed) {
            let was = Schedule::parse(&self.now.schedule).unwrap_or_default();
            self.now.schedule = Schedule { hour, minute, ..was }.cron();
        }
    }

    pub fn dirty(&self) -> bool {
        match &self.was {
            Some(was) => *was != self.now || self.time != Plan::open(was).time,
            None => !self.now.name.trim().is_empty() || !self.now.prompt.trim().is_empty(),
        }
    }

    /// Starts saving: what to send.
    pub fn save(&mut self) -> Option<Automation> {
        if !self.dirty() || self.saving {
            return None;
        }
        // Nothing typed is fine for one that runs at other times.
        let time_is_wrong = Schedule::read_time(&self.time).is_none() && (!self.time.trim().is_empty() || Schedule::parse(&self.now.schedule).is_some());
        self.problem = self.now.problem().or_else(|| time_is_wrong.then_some("Write the time like 8:00 AM")).map(str::to_owned);
        if self.problem.is_some() {
            return None;
        }
        self.saving = true;
        Some(self.now.clone())
    }
}

impl Default for Plan {
    fn default() -> Plan {
        Plan::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn approvals_say_how_many_need_you() {
        assert_eq!([0, 1, 2].map(needs_you), ["", "1 needs you", "2 need you"]);
    }

    #[test]
    fn a_tool_says_whether_it_can_be_used() {
        let mut c = Controls::of("personal");
        assert_eq!(c.tool_line(Tool::Web), "", "nothing is claimed before the answer");
        c.access = Some(read_access(&json!({ "web": true, "shell": false, "home_assistant": true, "odd": "yes" })));
        assert_eq!((c.tool_line(Tool::Web), c.tool_line(Tool::Shell), c.tool_line(Tool::Home)), ("Allowed", "Off", ""));
        c.home = Some(Home::from_json(&json!({ "connected": false, "url": "", "error": null })));
        assert_eq!(c.tool_line(Tool::Home), "Not connected");
        c.home = Some(Home::from_json(&json!({ "connected": true, "url": "http://home.example.com:8123", "user": "Hearth" })));
        assert_eq!((c.tool_line(Tool::Home), c.home.as_ref().unwrap().line().as_str()), ("Connected", "Connected as Hearth"));
        c.access.as_mut().unwrap().insert("home_assistant".into(), false);
        assert_eq!(c.tool_line(Tool::Home), "Off");
        let home = c.home.unwrap();
        assert!(!home.can_connect("http://home.example.com:8123 ", " ") && !home.can_connect("", "") && home.can_connect("", "t") && home.can_connect("http://other.example.com", ""));
    }

    #[test]
    fn answers_are_said_in_words_and_waiting_ones_are_not_answers() {
        let read = |result: &str, what: &str| Answered::from_json(&json!({ "chatId": "c", "chatTitle": "Beds", "tool": "bash", "what": what, "where": "garden", "result": result, "askedAt": 1_000 }));
        assert_eq!(read("pending", "ls"), None);
        assert_eq!(read("allow", "").unwrap().what, "garden");
        for (result, said) in [("allow", "Allowed"), ("deny", "Denied"), ("timeout", "Timed out"), ("cancelled", "Canceled")] {
            assert!(read(result, "ls").unwrap().line(1_000_000, 0).starts_with(&format!("{said} · Beds")), "{result}");
        }
    }

    #[test]
    fn a_plan_is_saved_when_it_can_run() {
        let mut p = Plan::new();
        assert!(!p.dirty() && p.save().is_none());
        p.now.name = "Water".into();
        assert!(p.save().is_none() && p.problem.as_deref() == Some("Say what it should do"));
        p.now.prompt = "Say which beds are dry".into();
        p.set_time("half past");
        assert!(p.save().is_none() && p.problem.as_deref() == Some("Write the time like 8:00 AM"));
        p.set_time("6:30 pm");
        p.set_days(crate::brain::WEEKDAYS);
        p.set_days([false; 7]);
        let a = p.save().unwrap();
        assert_eq!((a.schedule.as_str(), a.on), ("30 18 * * 1-5", false));
        assert!(p.save().is_none(), "once at a time");
    }

    #[test]
    fn other_times_stay_until_a_day_or_a_time_is_picked() {
        let was = Automation { id: "s".into(), name: "Seeds".into(), prompt: "List".into(), schedule: "0 7 1 * *".into(), when: "Day 1 of the month at 7:00 AM".into(), ..Automation::default() };
        let mut p = Plan::open(&was);
        assert_eq!((p.days(), p.time.as_str(), p.dirty()), ([false; 7], "", false));
        p.now.name = "Seed stock".into();
        assert_eq!(p.save().unwrap().schedule, "0 7 1 * *");
        p.saving = false;
        p.set_days([true, false, false, false, false, false, false]);
        assert_eq!((p.now.schedule.as_str(), p.time.as_str()), ("0 8 * * 1", "8:00 AM"));
    }
}
