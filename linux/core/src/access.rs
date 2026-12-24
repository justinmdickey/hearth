//! What a profile is and may use: its settings, its models and logins, and the model providers of
//! the server. The words are the phone's. Nothing here decides access: the server does.

use std::collections::HashMap;

use serde_json::{json, Value};

use crate::api::{seg, Api, ApiError, ModelRef};
use crate::chat_list::clock_label;
use crate::json::{strings, JsonExt};

pub const FOOT: &str = "A provider that is off can’t be used by any chat in this profile. Only you can change these switches; nothing in a chat can.";
pub const CLAUDE_FOOT: &str = "One Claude account for the whole server. Its limits and its sign-in are the same in every profile; only the switch at the top is this profile’s own.";
pub const NO_SIGN_IN: &str = "Sign in once on the server. It can’t be done from this app.";
pub const ADD_LEAD: &str = "Any service that speaks the OpenAI format: OpenAI, OpenRouter, or your own.";
pub const KEY_HELP: &str = "The key is kept on the server and never shown again.";
pub const DELETE_PROFILE: &str = "Its conversations and memory stay on the server; the profile is archived.";
/// The tools of a profile, in order, with their names.
pub const TOOLS: [(&str, &str); 5] = [("devices", "Home devices"), ("web", "Web"), ("files", "Files"), ("shell", "Shell"), ("weather", "Weather")];
pub const LEVELS: [(&str, &str); 3] = [("allow", "Allow"), ("ask", "Ask"), ("off", "Off")];
pub const REACH: [(&str, &str); 2] = [("full", "Full"), ("workspace", "Its own folder")];
/// What a new profile can start from.
pub const TEMPLATES: [(&str, &str); 3] = [("", "Blank"), ("homelab", "Homelab"), ("work", "Work")];

const DAY: i64 = 86_400_000;

/// A profile with everything its page shows.
#[derive(Clone, Debug, PartialEq, Default)]
pub struct Details {
    pub id: String,
    pub name: String,
    pub template: String,
    pub active: bool,
    pub model: Option<ModelRef>,
    pub thinking: Option<String>,
    /// Each tool's level: `off`, `ask` or `allow`.
    pub levels: HashMap<String, String>,
    /// `full`, `workspace` or `off`.
    pub shell: String,
    pub folders: Vec<String>,
    pub notes: crate::notify::ProfileNotes,
}

impl Details {
    pub fn from_json(v: &Value) -> Option<Details> {
        let id = v.str_at("id")?.to_owned();
        let levels = v.get("permissionLevels").and_then(Value::as_object).into_iter().flatten();
        Some(Details {
            name: v.str_at("name").unwrap_or(&id).to_owned(),
            template: v.str_at("template").unwrap_or("custom").to_owned(),
            active: v.bool_at("active") == Some(true),
            model: v.get("model").and_then(ModelRef::from_json),
            thinking: v.str_at("thinking").map(str::to_owned),
            levels: levels.filter_map(|(k, v)| Some((k.clone(), v.as_str()?.to_owned()))).collect(),
            shell: v.get("permissions").and_then(|p| p.str_at("shell")).unwrap_or("off").to_owned(),
            folders: strings(v.arr_at("knowledgeDirs")),
            notes: crate::notify::ProfileNotes::from_json(v),
            id,
        })
    }

    /// The first one stays: a server needs a profile.
    pub fn can_go(&self) -> bool {
        self.id != "personal" && self.template != "personal"
    }

    pub fn quiet_line(&self) -> String {
        self.notes.quiet.as_ref().map_or_else(|| "Off".to_owned(), |q| format!("{} to {}", hour(&q.from), hour(&q.to)))
    }
}

/// "22:00" as "10 PM".
fn hour(s: &str) -> String {
    let Some((h, m)) = s.split_once(':').and_then(|(h, m)| Some((h.parse::<i64>().ok()?, m.parse::<i64>().ok()?))) else { return s.to_owned() };
    clock_label((h * 60 + m) * 60_000 + DAY * 20_000, 0).replace(":00", "")
}

/// Reads "22:00-07:00", "10 PM to 7 AM". `Some(None)` is empty: no quiet hours.
pub fn read_quiet(s: &str) -> Option<Option<(String, String)>> {
    let s = s.trim().to_lowercase().replace(['–', '—'], "-");
    if s.is_empty() || s == "off" {
        return Some(None);
    }
    let (a, b) = s.split_once(" to ").or_else(|| s.split_once('-'))?;
    Some(Some((read_hour(a)?, read_hour(b)?)))
}

fn read_hour(s: &str) -> Option<String> {
    let s = s.trim();
    let (digits, half) = match (s.strip_suffix("am"), s.strip_suffix("pm")) {
        (Some(d), _) => (d.trim(), Some(0)),
        (_, Some(d)) => (d.trim(), Some(12)),
        _ => (s, None),
    };
    let (h, m) = digits.split_once(':').or(half.map(|_| (digits, "0")))?;
    let (h, m) = (h.parse::<u32>().ok()?, m.parse::<u32>().ok()?);
    let h = match half {
        Some(_) if !(1..=12).contains(&h) => return None,
        Some(half) => h % 12 + half,
        None => h,
    };
    (h < 24 && m < 60).then(|| format!("{h:02}:{m:02}"))
}

/// The change that makes this a profile's default model, or the server's own. Its engine follows.
pub fn default_model(m: Option<&ModelRef>) -> Value {
    match m {
        Some(m) => json!({"model": {"provider": m.provider, "modelId": m.id}, "engine": if m.provider == "claude-code" { "claude-code" } else { "durable" }}),
        None => json!({ "model": null }),
    }
}

#[derive(Clone, Debug, PartialEq, Default)]
pub struct Limit {
    pub used: Option<i64>,
    pub resets: Option<i64>,
    pub exhausted: bool,
}

impl Limit {
    fn read(v: Option<&Value>) -> Option<Limit> {
        let v = v.filter(|v| v.is_object())?;
        Some(Limit { used: v.i64_at("usedPercent").map(|n| n.clamp(0, 100)), resets: v.i64_at("resetsAt"), exhausted: v.bool_at("exhausted") == Some(true) })
    }

    pub fn used_line(&self) -> String {
        match self.used {
            Some(n) => format!("{n}% used"),
            None if self.exhausted => "Used up".to_owned(),
            None => "Not known yet".to_owned(),
        }
    }

    pub fn resets_line(&self, offset: i64) -> Option<String> {
        self.resets.map(|at| format!("Starts again {} at {}", weekday(at, offset), clock_label(at, offset)))
    }
}

/// The Claude account, the same one in every profile.
#[derive(Clone, Debug, PartialEq, Default)]
pub struct Account {
    pub shared: bool,
    pub signed_in: bool,
    pub expires: Option<i64>,
    pub plan: Option<String>,
    pub week: Option<Limit>,
    pub hours: Option<Limit>,
    /// `weekly` or `fiveHour` when one is used up.
    pub exhausted: String,
}

/// A provider as one profile sees it.
#[derive(Clone, Debug, PartialEq, Default)]
pub struct Provider {
    pub id: String,
    pub name: String,
    pub claude: bool,
    pub on: bool,
    pub status: String,
    pub message: String,
    pub models: i64,
    pub key: Option<String>,
    pub account: Account,
    pub sign_in: String,
}

#[derive(Clone, Debug, PartialEq, Default)]
pub struct Login {
    pub name: String,
    pub status: String,
    pub account: String,
    pub used_for: String,
    pub message: String,
}

#[derive(Clone, Debug, PartialEq, Default)]
pub struct Access {
    pub providers: Vec<Provider>,
    pub logins: Vec<Login>,
    /// The default model's provider is off.
    pub blocked: bool,
    /// After a switch-off: how many chats were using each provider.
    pub chats: HashMap<String, i64>,
}

fn text(v: &Value, key: &str) -> String {
    v.str_at(key).unwrap_or("").trim().to_owned()
}

impl Access {
    pub fn from_json(v: &Value) -> Access {
        let provider = |p: &Value| {
            let a = p.val_at("account").cloned().unwrap_or_default();
            let limits = a.val_at("limits").cloned().unwrap_or_default();
            Some(Provider {
                id: p.str_at("id")?.to_owned(),
                name: p.str_at("name").or(p.str_at("id"))?.to_owned(),
                claude: p.str_at("kind") == Some("claude"),
                on: p.bool_at("enabled") == Some(true),
                status: p.str_at("status").unwrap_or("unavailable").to_owned(),
                message: text(p, "message"),
                models: p.i64_at("modelCount").unwrap_or(0),
                key: p.str_at("keyHint").map(str::to_owned),
                account: Account {
                    shared: a.bool_at("shared") == Some(true),
                    signed_in: a.bool_at("signedIn") == Some(true),
                    expires: a.i64_at("expiresAt"),
                    plan: a.str_at("plan").filter(|p| !p.trim().is_empty()).map(str::to_owned),
                    week: Limit::read(limits.get("weekly")),
                    hours: Limit::read(limits.get("fiveHour")),
                    exhausted: text(&limits, "exhausted"),
                },
                sign_in: p.val_at("signIn").map(|s| text(s, "message")).unwrap_or_default(),
            })
        };
        let login = |l: &Value| {
            Some(Login { name: l.str_at("name").or(l.str_at("id"))?.to_owned(), status: l.str_at("status").unwrap_or("not_set").to_owned(), account: text(l, "account"), used_for: text(l, "usedFor"), message: text(l, "message") })
        };
        Access {
            providers: v.arr_at("providers").iter().filter_map(provider).collect(),
            logins: v.arr_at("logins").iter().filter_map(login).collect(),
            blocked: v.bool_at("defaultModelBlocked") == Some(true),
            chats: v.get("chatsUsing").and_then(Value::as_object).into_iter().flatten().filter_map(|(k, n)| Some((k.clone(), n.as_i64()?))).collect(),
        }
    }
}

fn plural(n: i64, one: &str) -> String {
    if n == 1 {
        format!("1 {one}")
    } else {
        format!("{n} {one}s")
    }
}

fn day_of(at: i64, offset: i64) -> i64 {
    (at + offset * 1000).div_euclid(DAY)
}

fn weekday(at: i64, offset: i64) -> &'static str {
    ["Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday"][(day_of(at, offset) + 4).rem_euclid(7) as usize]
}

/// "back 3:40 AM" today, "back Thu 9:00 AM" on another day.
fn back(at: i64, now: i64, offset: i64) -> String {
    let day = if day_of(at, offset) == day_of(now, offset) { String::new() } else { format!("{} ", &weekday(at, offset)[..3]) };
    format!("back {day}{}", clock_label(at, offset))
}

/// "today", "tomorrow", "in 25 days".
pub fn ends(at: i64, now: i64, offset: i64) -> String {
    match day_of(at, offset) - day_of(now, offset) {
        _ if at < now => "Ended".to_owned(),
        0 => "Today".to_owned(),
        1 => "Tomorrow".to_owned(),
        n => format!("In {n} days"),
    }
}

impl Provider {
    /// The line under its name in `profile`, and whether something is wrong with it.
    pub fn line(&self, profile: &str, now: i64, offset: i64) -> (String, bool) {
        let (line, wrong) = self.state(now, offset);
        let line = match (self.on, line.is_empty()) {
            (true, _) => line,
            (false, true) => format!("Off in {profile}"),
            (false, false) => format!("Off in {profile} · {line}"),
        };
        (line, wrong)
    }

    fn state(&self, now: i64, offset: i64) -> (String, bool) {
        let a = &self.account;
        let used_up = |what: &str, l: &Option<Limit>| (format!("{what} limit is used up{}", l.as_ref().and_then(|l| l.resets).map(|at| format!(" · {}", back(at, now, offset))).unwrap_or_default()), true);
        let soon = a.expires.filter(|at| *at >= now && day_of(*at, offset) - day_of(now, offset) <= 7);
        match self.status.as_str() {
            "unavailable" if !self.message.is_empty() => (self.message.clone(), false),
            "unavailable" if self.claude => ("Not installed on the server".to_owned(), false),
            "unavailable" => ("Can’t be used on this server".to_owned(), false),
            "not_signed_in" => ("Not signed in".to_owned(), true),
            "unreachable" => ("Not answering right now".to_owned(), true),
            "no_key" => ("No key saved".to_owned(), false),
            _ if self.claude && !a.signed_in => ("Not signed in".to_owned(), true),
            _ if a.exhausted == "weekly" => used_up("This week’s", &a.week),
            _ if a.exhausted == "fiveHour" => used_up("The 5-hour", &a.hours),
            _ if soon.is_some() => (format!("Sign-in ends {}", ends(soon.unwrap_or_default(), now, offset).to_lowercase()), true),
            _ if !self.on => (String::new(), false),
            _ if self.claude && a.shared => ("Signed in · one account for every profile".to_owned(), false),
            _ if self.claude => ("Signed in".to_owned(), false),
            _ if self.id == "llm-collective" => (format!("{} · on your server", plural(self.models, "model")), false),
            _ => {
                let key = self.key.as_ref().map(|k| k.chars().rev().take(4).collect::<Vec<_>>().into_iter().rev().collect::<String>());
                (plural(self.models, "model") + &key.map(|k| format!(" · key ends {k}")).unwrap_or_default(), false)
            }
        }
    }

    /// One that cannot run here can only be switched off.
    pub fn can_switch(&self) -> bool {
        self.on || self.status != "unavailable"
    }
}

impl Login {
    pub fn line(&self) -> &str {
        match self.status.as_str() {
            "signed_in" if !self.account.is_empty() => &self.account,
            "signed_in" => "Signed in",
            "error" => "Not working",
            _ => "Not set up",
        }
    }

    pub fn note(&self) -> String {
        if !self.message.is_empty() {
            return self.message.clone();
        }
        match self.status.as_str() {
            "signed_in" if self.used_for.is_empty() => "Used for adding and shipping repos".to_owned(),
            "signed_in" => self.used_for.clone(),
            "error" => format!("{} didn’t accept the saved login. It is fixed on the server.", self.name),
            _ => "It is added on the server.".to_owned(),
        }
    }
}

/// Said after a provider was switched off.
pub fn switched_off(provider: &str, profile: &str, chats: i64) -> String {
    let using = match chats {
        0 => String::new(),
        1 => " 1 chat was using it.".to_owned(),
        n => format!(" {n} chats were using it."),
    };
    format!("{provider} is off in {profile}.{using}")
}

pub fn blocked_default(model: &str) -> String {
    format!("{} is switched off. Pick another.", if model.is_empty() { "The model new chats start with" } else { model })
}

/// A provider as the server keeps it, for every profile. Its key never comes back.
#[derive(Clone, Debug, PartialEq, Default)]
pub struct Source {
    pub id: String,
    pub name: String,
    pub on: bool,
    pub models: i64,
    pub status: String,
    pub error: String,
    pub key: Option<String>,
    pub url: String,
    pub builtin: bool,
}

impl Source {
    pub fn from_json(v: &Value) -> Option<Source> {
        Some(Source {
            id: v.str_at("id")?.to_owned(),
            name: v.str_at("name").or(v.str_at("id"))?.to_owned(),
            on: v.bool_at("enabled") != Some(false),
            models: v.i64_at("modelCount").unwrap_or(0),
            status: v.str_at("status").unwrap_or("ok").to_owned(),
            error: text(v, "error"),
            key: v.str_at("keyHint").map(str::to_owned),
            url: text(v, "baseUrl"),
            builtin: v.bool_at("builtin") != Some(false),
        })
    }

    pub fn status_line(&self) -> String {
        match self.status.as_str() {
            _ if !self.on => "Off".to_owned(),
            "no_key" => "No key".to_owned(),
            "error" if self.error.is_empty() => "Error".to_owned(),
            "error" => self.error.chars().take(60).collect(),
            _ => "On".to_owned(),
        }
    }

    pub fn models_line(&self) -> String {
        plural(self.models, "model")
    }
}

/// What deleting a provider does. `users` are the profiles whose default model is from it.
pub fn delete_provider_line(users: &[String]) -> String {
    match users {
        [] => "Its models leave the list. A conversation using one stops working at its next turn.".to_owned(),
        [one] => format!("{one} defaults to one of its models and will need a new one. A conversation using one stops working at its next turn."),
        [most @ .., last] => format!("{} and {last} default to its models and will need new ones. A conversation using one stops working at its next turn.", most.join(", ")),
    }
}

/// Whether a provider can be asked for at `url`.
pub fn ready(name: &str, url: &str) -> bool {
    !name.trim().is_empty() && url::Url::parse(url.trim()).is_ok_and(|u| matches!(u.scheme(), "http" | "https") && u.host_str().is_some())
}

/// Why adding a provider did not work, in words. `None`: it did.
pub fn not_added(p: &Source, no_key: bool, removed: bool) -> Option<String> {
    if p.status != "error" {
        return None;
    }
    let refused = p.error.contains("HTTP 401") || p.error.contains("HTTP 403");
    let why = match (refused, no_key) {
        (true, true) => format!("{} needs a key. Paste one and try again.", p.name),
        (true, false) => format!("{} didn’t accept this key. Check it and paste it again.", p.name),
        _ => "Nothing answered at that address. Check it, or try again when the service is up.".to_owned(),
    };
    Some(match (removed, refused) {
        (true, _) => format!("{why} Nothing was added."),
        (false, true) => format!("{why} It is in the list without a working key: open it there to change the key."),
        (false, false) => format!("{why} It is in the list, and will work once the address answers."),
    })
}

/// "Server details".
#[derive(Clone, Debug, PartialEq, Default)]
pub struct ServerInfo {
    pub version: String,
    pub engine: String,
    pub up: Option<i64>,
    pub errors: Vec<String>,
}

pub fn uptime(s: i64) -> String {
    match s {
        s if s < 3600 => format!("{} min", s / 60),
        s if s < 86_400 => format!("{} h {} min", s / 3600, s % 3600 / 60),
        s => format!("{} d {} h", s / 86_400, s % 86_400 / 3600),
    }
}

impl Api {
    /// Every profile that is not archived.
    pub async fn profile_details(&self) -> Result<Vec<Details>, ApiError> {
        let v = self.get("/api/profiles", &[]).await?;
        Ok(v.arr_at("profiles").iter().filter(|p| p.bool_at("archived") != Some(true)).filter_map(Details::from_json).collect())
    }

    pub async fn change_profile(&self, profile: &str, change: Value) -> Result<Value, ApiError> {
        self.patch(&format!("/api/profiles/{}", seg(profile)), change).await
    }

    pub async fn create_profile(&self, name: &str, template: &str) -> Result<Value, ApiError> {
        let mut body = json!({ "name": name });
        if !template.is_empty() {
            body["template"] = json!(template);
        }
        self.post("/api/profiles", body).await
    }

    /// Archives it: nothing of it is lost on the server.
    pub async fn delete_profile(&self, profile: &str) -> Result<(), ApiError> {
        self.delete(&format!("/api/profiles/{}", seg(profile))).await
    }

    pub async fn profile_access(&self, profile: &str, again: bool) -> Result<Access, ApiError> {
        let query: &[(&str, &str)] = if again { &[("refresh", "1")] } else { &[] };
        Ok(Access::from_json(&self.get(&format!("/api/profiles/{}/access", seg(profile)), query).await?))
    }

    pub async fn switch_provider(&self, profile: &str, provider: &str, on: bool) -> Result<Access, ApiError> {
        Ok(Access::from_json(&self.patch(&format!("/api/profiles/{}/access", seg(profile)), json!({"providers": { provider: on }})).await?))
    }

    pub async fn sources(&self) -> Result<Vec<Source>, ApiError> {
        Ok(self.get("/api/providers", &[]).await?.arr_at("providers").iter().filter_map(Source::from_json).collect())
    }

    /// The server asks the provider for its models before it answers.
    pub async fn change_source(&self, id: &str, change: Value) -> Result<(), ApiError> {
        self.put_slow(&format!("/api/providers/{}", seg(id)), change, 30).await.map(|_| ())
    }

    pub async fn delete_source(&self, id: &str) -> Result<(), ApiError> {
        self.delete(&format!("/api/providers/{}", seg(id))).await
    }

    /// Adds a provider. One that does not answer is taken away again, and the words say why.
    pub async fn add_source(&self, name: &str, url: &str, key: &str) -> Result<Option<String>, ApiError> {
        let mut body = json!({"name": name.trim(), "baseUrl": url.trim()});
        if !key.trim().is_empty() {
            body["apiKey"] = json!(key.trim());
        }
        let made = Source::from_json(&self.post_slow("/api/providers", body, 30).await?).ok_or(ApiError::NotHearth)?;
        if made.status != "error" {
            return Ok(None);
        }
        let removed = self.delete_source(&made.id).await.is_ok();
        Ok(not_added(&made, key.trim().is_empty(), removed))
    }

    pub async fn server_details(&self) -> Result<ServerInfo, ApiError> {
        let v = self.get("/api/server-info", &[]).await?;
        Ok(ServerInfo { version: text(&v, "version"), engine: text(&v, "piVersion"), up: v.i64_at("uptimeSeconds"), errors: strings(v.arr_at("errors")) })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const NOW: i64 = 1_766_570_400_000; // Wed, 10:00 UTC

    fn claude(extra: Value) -> Provider {
        let mut a = json!({"shared": true, "signedIn": true});
        a.as_object_mut().unwrap().extend(extra.as_object().unwrap().clone());
        Access::from_json(&json!({"providers": [{"id": "claude-code", "name": "Claude", "kind": "claude", "enabled": true, "status": "ready", "account": a}]})).providers.remove(0)
    }

    #[test]
    fn a_provider_says_how_it_is() {
        let say = |p: &Provider| p.line("Work", NOW, 0).0;
        assert_eq!(say(&claude(json!({}))), "Signed in · one account for every profile");
        assert_eq!(say(&claude(json!({"signedIn": false}))), "Not signed in");
        assert_eq!(say(&claude(json!({"limits": {"exhausted": "weekly", "weekly": {"resetsAt": NOW + DAY, "exhausted": true}}}))), "This week’s limit is used up · back Thu 10:00 AM");
        assert_eq!(say(&claude(json!({"expiresAt": NOW + DAY}))), "Sign-in ends tomorrow");
        assert_eq!(say(&claude(json!({"expiresAt": NOW + 30 * DAY}))), "Signed in · one account for every profile");
        let mut p = Provider { id: "x".into(), name: "X".into(), on: true, status: "ready".into(), models: 1, key: Some("sk-…a1b2".into()), ..Default::default() };
        assert_eq!(say(&p), "1 model · key ends a1b2");
        p.on = false;
        assert_eq!(say(&p), "Off in Work");
        p.status = "no_key".into();
        assert_eq!(say(&p), "Off in Work · No key saved");
        p.status = "unavailable".into();
        assert!(!p.can_switch());
    }

    #[test]
    fn limits_and_quiet_hours_are_said_plainly() {
        let l = Limit { used: Some(62), resets: Some(NOW), exhausted: false };
        assert_eq!((l.used_line().as_str(), l.resets_line(0).unwrap().as_str()), ("62% used", "Starts again Wednesday at 10:00 AM"));
        let d = Details::from_json(&json!({"id": "a", "notifications": {"quietHours": {"from": "22:00", "to": "07:30"}}})).unwrap();
        assert_eq!(d.quiet_line(), "10 PM to 7:30 AM");
        let q = |s: &str| read_quiet(s).map(|q| q.map(|(a, b)| format!("{a} {b}")));
        assert_eq!(q("10 PM to 7:30 AM"), Some(Some("22:00 07:30".into())));
        assert_eq!(q("22:00-07:00"), Some(Some("22:00 07:00".into())));
        assert_eq!(q("12 am to 12 pm"), Some(Some("00:00 12:00".into())));
        assert_eq!(q(" "), Some(None));
        assert!(q("late").is_none() && q("22-7").is_none() && q("25:00-07:00").is_none() && q("13 pm to 2 am").is_none());
    }

    #[test]
    fn adding_and_deleting_say_what_happened() {
        assert!(ready("A", "https://example.com/v1") && !ready("A", "example.com") && !ready(" ", "https://example.com"));
        let bad = Source { name: "A".into(), status: "error".into(), error: "HTTP 401".into(), ..Default::default() };
        assert_eq!(not_added(&bad, true, true).unwrap(), "A needs a key. Paste one and try again. Nothing was added.");
        assert!(delete_provider_line(&["Work".into(), "Home".into()]).starts_with("Work and Home default to"));
        assert_eq!(switched_off("X", "Work", 1), "X is off in Work. 1 chat was using it.");
    }
}
