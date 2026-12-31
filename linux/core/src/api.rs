//! The REST calls. Same token as the socket, in the `Authorization` header.
//!
//! Every reply is read forgivingly: a field an older or newer server leaves out reads as empty.

use std::time::Duration;

use serde_json::{json, Value};

use crate::auto_ship::{self, ReleaseFiles};
use crate::brain;
use crate::controls::{self, Access, Answered, Home};
use crate::delete_chat::Gone;
use crate::doc::{Doc, Saved};
use crate::files::{Item, Kind, MAX_BYTES};
use crate::json::JsonExt;
use crate::new_project::{Made, MakeWish, ProjectDraft, RepoList};
use crate::projects::{self, Project};
use crate::server_url::ServerUrl;

/// Why a REST call failed, as one plain line can say it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ApiError {
    /// The server could not be reached.
    Unreachable,
    /// The token is not accepted.
    Unauthorized,
    /// The server answered with an error: HTTP status, its one-line message and its word
    /// for the kind of error (`conflict`, `tree_changed`, ...; empty when it gave none).
    Server { status: u16, message: String, code: String },
    /// The reply was not what a Hearth server sends.
    NotHearth,
}

impl ApiError {
    /// One plain line for the person.
    pub fn plain(&self) -> String {
        match self {
            ApiError::Unreachable => "Can’t reach the server".to_owned(),
            ApiError::Unauthorized => "The server did not accept the token".to_owned(),
            ApiError::Server { message, .. } if !message.is_empty() => message.clone(),
            ApiError::Server { status, .. } => format!("The server answered with an error ({status})"),
            ApiError::NotHearth => "That address is not a Hearth server".to_owned(),
        }
    }

    /// The same for something that was asked for: without a connection it says what did not
    /// happen ("Couldn’t rename: no connection.").
    pub fn while_at(&self, what: &str) -> String {
        match self {
            ApiError::Unreachable => format!("{what}: no connection."),
            _ => self.plain(),
        }
    }
}

/// One chat in the list.
#[derive(Clone, Debug, PartialEq, Default)]
pub struct ChatSummary {
    /// The chat id; also the session id to attach to.
    pub id: String,
    /// Its title; empty for a chat with no title yet.
    pub title: String,
    /// The profile it belongs to.
    pub profile: String,
    /// `chat` or `auto` (an automation's chat).
    pub kind: String,
    /// Pinned to the top.
    pub pinned: bool,
    /// Has something unread.
    pub unread: bool,
    /// Last change, in ms since 1970.
    pub updated_at: i64,
    /// The start of its last message.
    pub preview: String,
    /// The project it belongs to, when it has one.
    pub project_id: Option<String>,
    /// The session it runs in now. A chat moves to a new session when its engine changes.
    pub session_id: String,
    /// The model it runs on, when the server said.
    pub model: Option<ModelRef>,
    /// It was at work (or waited for a person) when this was read.
    pub running: bool,
    /// Where it stands in the Inbox; `None` when it is not in it.
    pub inbox: Option<crate::inbox::Mark>,
    /// The newest reminder that came into it and was not seen yet.
    pub reminder: Option<crate::reminders::Reminder>,
    /// How often it went on with a model of another engine.
    pub switches: i64,
    /// What runs it: `claude-code` or `durable`. Empty when the server did not say.
    pub engine: String,
}

/// A chat after its model was changed.
#[derive(Clone, Debug)]
pub struct Switch {
    pub chat: ChatSummary,
    /// It goes on in a session of another engine.
    pub moved: bool,
    pub handoff: Option<crate::parts::Handoff>,
}

impl ChatSummary {
    /// Reads one chat from the server's JSON. `None` without an id.
    pub fn from_json(v: &Value) -> Option<ChatSummary> {
        Some(ChatSummary {
            id: v.str_at("id").filter(|s| !s.is_empty())?.to_owned(),
            title: v.str_at("title").unwrap_or("").to_owned(),
            profile: v.str_at("profile").unwrap_or("").to_owned(),
            kind: v.str_at("kind").unwrap_or("chat").to_owned(),
            pinned: v.bool_at("pinned").unwrap_or(false),
            unread: v.bool_at("unread").unwrap_or(false),
            updated_at: v.i64_at("updatedAt").unwrap_or(0),
            preview: v.str_at("preview").unwrap_or("").to_owned(),
            session_id: v.str_at("sessionId").or_else(|| v.str_at("id")).unwrap_or("").to_owned(),
            model: v.get("model").and_then(ModelRef::from_json),
            project_id: v.str_at("projectId").map(str::to_owned),
            running: v.bool_at("running") == Some(true),
            inbox: crate::inbox::Mark::from_json(v.get("inbox")),
            switches: v.i64_at("engineSwitches").unwrap_or(0),
            engine: v.str_at("engine").unwrap_or("").to_owned(),
            reminder: v.get("reminder").and_then(crate::reminders::Reminder::from_json),
        })
    }

    /// A chat only moves forward through its sessions. News can leave out which one it runs in
    /// now (older servers do), or be older than the last change of engine: then what is known
    /// stays, and the open chat does not go back to a session it left.
    fn settle(&mut self, old: &ChatSummary, json: &Value) {
        if json.get("projectId").is_none() {
            self.project_id = old.project_id.clone();
        }
        if json.get("engine").is_none() {
            self.engine = old.engine.clone();
        }
        if json.get("sessionId").is_none() {
            self.session_id = old.session_id.clone();
            self.switches = old.switches;
        } else if self.switches < old.switches {
            self.session_id = old.session_id.clone();
            self.switches = old.switches;
            self.model = old.model.clone();
            self.engine = old.engine.clone();
        }
    }

    /// The title to show: the title, else the start of the preview, else "New chat".
    pub fn display_title(&self) -> String {
        if !self.title.trim().is_empty() {
            self.title.trim().to_owned()
        } else if !self.preview.trim().is_empty() {
            // The first line only: a preview can be a whole answer.
            self.preview.trim().lines().next().unwrap_or("").trim().chars().take(60).collect()
        } else {
            "New chat".to_owned()
        }
    }
}

/// Which model: the provider and the id that is sent.
#[derive(Clone, Debug, PartialEq, Eq, Default)]
pub struct ModelRef {
    pub provider: String,
    pub id: String,
    /// A display name, when the server gave one.
    pub name: String,
}

impl ModelRef {
    /// Reads `{provider, modelId | id, name?}`.
    pub fn from_json(v: &Value) -> Option<ModelRef> {
        let id = v.str_at("modelId").or_else(|| v.str_at("id"))?;
        Some(ModelRef { provider: v.str_at("provider").unwrap_or("").to_owned(), id: id.to_owned(), name: v.str_at("name").unwrap_or("").to_owned() })
    }

    /// True when both name the same model.
    pub fn same(&self, other: &ModelRef) -> bool {
        self.provider == other.provider && self.id == other.id
    }
}

/// A model a chat may run on.
#[derive(Clone, Debug, PartialEq, Default)]
pub struct ModelInfo {
    pub provider: String,
    pub id: String,
    pub name: String,
    /// The version an alias stands for right now ("Opus 5.6"), when the server knows.
    pub version_name: String,
    /// A few words about it.
    pub description: String,
    pub images: bool,
    /// The effort levels it takes, in order. Empty when it does not think or the server did not say.
    pub thinking_levels: Vec<String>,
    /// False when this profile cannot use it now; `reason` says why in one sentence.
    pub usable: bool,
    pub reason: String,
    /// The same in one word: `off_for_profile`, `no_key`, `not_signed_in`, `unreachable`, ...
    pub reason_code: String,
    /// A model of the person's own provider that can answer in a Claude Code chat: picking it
    /// there changes the model and nothing else.
    pub in_claude_chat: bool,
}

/// Why the chat's own model cannot answer, for the line over the message box. `None` when it can,
/// or when the server still lets a message through.
pub fn chat_blocked(m: &ModelInfo, provider: Option<&str>, profile: &str) -> Option<String> {
    if m.usable {
        return None;
    }
    let provider = if m.provider == "claude-code" { Some("Claude") } else { provider };
    let named = provider.unwrap_or("This model");
    let why = match m.reason_code.as_str() {
        "off_for_profile" => format!("{named} is switched off for {profile}."),
        "no_key" => format!("{} has no key saved.", provider.unwrap_or("This model’s provider")),
        "not_signed_in" => "Claude isn’t signed in on the server.".to_owned(),
        "unreachable" => return None,
        _ if !m.reason.trim().is_empty() => m.reason.trim().to_owned(),
        _ => format!("{named} can’t be used right now."),
    };
    let stop = if why.ends_with(['.', '!', '?']) { "" } else { "." };
    Some(format!("{why}{stop} Pick another model to carry on."))
}

impl ModelInfo {
    pub fn from_json(v: &Value) -> Option<ModelInfo> {
        let id = v.str_at("id").or_else(|| v.str_at("modelId"))?.to_owned();
        let reasoning = v.bool_at("reasoning").unwrap_or(true);
        let levels = crate::json::strings(v.arr_at("thinkingLevels"));
        Some(ModelInfo {
            provider: v.str_at("provider").unwrap_or("").to_owned(),
            name: v.str_at("name").unwrap_or(&id).to_owned(),
            version_name: v.str_at("versionName").unwrap_or("").to_owned(),
            description: v.str_at("description").unwrap_or("").to_owned(),
            images: crate::json::strings(v.arr_at("input")).iter().any(|i| i == "image"),
            thinking_levels: if reasoning && levels.len() > 1 { levels } else { Vec::new() },
            usable: v.bool_at("usable") != Some(false) && v.bool_at("available") != Some(false),
            reason: v.str_at("reason").unwrap_or("").to_owned(),
            reason_code: v.str_at("reasonCode").unwrap_or("").to_owned(),
            in_claude_chat: v.bool_at("inClaudeChat") == Some(true),
            id,
        })
    }

    /// The name to show: the version when known ("Opus 5.6"), else the name.
    pub fn label(&self) -> &str {
        if self.version_name.is_empty() {
            &self.name
        } else {
            &self.version_name
        }
    }

    pub fn model_ref(&self) -> ModelRef {
        ModelRef { provider: self.provider.clone(), id: self.id.clone(), name: self.label().to_owned() }
    }
}

/// The models whose name, version or id contains every word of `query` (case ignored).
pub fn filter_models<'a>(models: &'a [ModelInfo], query: &str) -> Vec<&'a ModelInfo> {
    let words: Vec<String> = query.split_whitespace().map(str::to_lowercase).collect();
    models
        .iter()
        .filter(|m| {
            let hay = format!("{} {} {}", m.name, m.version_name, m.id).to_lowercase();
            words.iter().all(|w| hay.contains(w))
        })
        .collect()
}

/// Which profile to show: the one used last when it still exists, else the server's active
/// one, else the first.
pub fn pick_profile(profiles: &[Profile], last: &str, active: &str) -> String {
    let has = |id: &str| !id.is_empty() && profiles.iter().any(|p| p.id == id);
    if has(last) {
        last.to_owned()
    } else if has(active) || profiles.is_empty() {
        active.to_owned()
    } else {
        profiles[0].id.clone()
    }
}

/// The profile whose chats may be listed, or `None` when it is not known: the one already
/// shown, else one picked from the server's list. Without a known profile nothing is listed
/// (a list asked for under no profile would mix every profile's chats).
pub fn profile_to_list(shown: &str, server: Option<&(Vec<Profile>, String)>, last: &str) -> Option<String> {
    if !shown.is_empty() {
        return Some(shown.to_owned());
    }
    let (profiles, active) = server?;
    Some(pick_profile(profiles, last, active)).filter(|p| !p.is_empty())
}

fn layout_of(v: Value) -> (i64, Option<Value>) {
    (v.i64_at("rev").unwrap_or(0), v.get("layout").filter(|l| l.is_object()).cloned())
}

#[cfg(test)]
mod profile_tests {
    use super::*;

    fn p(id: &str) -> Profile {
        Profile { id: id.to_owned(), name: id.to_owned(), icon: String::new(), ..Default::default() }
    }

    #[test]
    fn no_list_without_a_known_profile() {
        let server = (vec![p("personal"), p("work")], "personal".to_owned());
        assert_eq!(profile_to_list("", None, "work"), None, "the profiles could not be fetched");
        assert_eq!(profile_to_list("", Some(&(Vec::new(), String::new())), ""), None, "the server named none");
        assert_eq!(profile_to_list("", Some(&server), "work").as_deref(), Some("work"));
        assert_eq!(profile_to_list("", Some(&server), "gone").as_deref(), Some("personal"));
        assert_eq!(profile_to_list("work", None, "").as_deref(), Some("work"), "the one shown stays");
    }

    #[test]
    fn an_effort_level_in_any_alphabet_gets_a_capital() {
        assert_eq!(effort_label("medium"), "Medium");
        assert_eq!(effort_label("élevé"), "Élevé");
        assert_eq!(effort_label(""), "");
    }
}

/// An effort level as the picker shows it: "xhigh" is "Extra high", the rest get a capital.
pub fn effort_label(level: &str) -> String {
    match level {
        "xhigh" => "Extra high".to_owned(),
        l => crate::steps::capital(l),
    }
}

/// One search result: a chat, and the words that matched.
#[derive(Clone, Debug, PartialEq, Default)]
pub struct SearchHit {
    pub chat_id: String,
    pub chat_title: String,
    /// The message, when it is one and not the title.
    pub message: Option<String>,
    /// A line of the message (or the title) around the match.
    pub snippet: String,
    /// The matched parts of `snippet`, as start and end in UTF-16 units (what the server counts in).
    pub ranges: Vec<(usize, usize)>,
    /// When the matched message was written, ms since 1970.
    pub at: i64,
    /// True when the title matched, not a message.
    pub title_match: bool,
}

impl SearchHit {
    pub fn from_json(v: &Value) -> Option<SearchHit> {
        let ranges = v
            .arr_at("ranges")
            .iter()
            .filter_map(|r| {
                let r = r.as_array()?;
                let (start, end) = (r.first()?.as_u64()? as usize, r.get(1)?.as_u64()? as usize);
                (r.len() == 2 && start < end).then_some((start, end))
            })
            .collect();
        Some(SearchHit {
            chat_id: v.str_at("chatId")?.to_owned(),
            chat_title: v.str_at("chatTitle").unwrap_or("").to_owned(),
            message: v.str_at("messageId").filter(|m| !m.is_empty()).map(str::to_owned),
            snippet: v.str_at("snippet").unwrap_or("").to_owned(),
            ranges,
            at: v.i64_at("ts").unwrap_or(0),
            title_match: v.str_at("match") == Some("title"),
        })
    }

    /// The snippet as Pango markup, on one line, the matched parts bold. Ranges that overlap,
    /// run past the end or fall inside a character are cut to fit or left out.
    pub fn snippet_markup(&self) -> String {
        let units: Vec<u16> = self.snippet.encode_utf16().collect();
        let mut ranges: Vec<(usize, usize)> = self.ranges.iter().map(|&(a, b)| (a.min(units.len()), b.min(units.len()))).filter(|(a, b)| a < b).collect();
        ranges.sort();
        let piece = |a: usize, b: usize| crate::markdown::escape(&String::from_utf16_lossy(&units[a..b]).replace(['\n', '\r'], " "));
        let (mut out, mut at) = (String::new(), 0);
        for (a, b) in ranges {
            if a < at {
                continue;
            }
            out.push_str(&piece(at, a));
            out.push_str("<b>");
            out.push_str(&piece(a, b));
            out.push_str("</b>");
            at = b;
        }
        out.push_str(&piece(at, units.len()));
        out
    }
}

/// One profile.
#[derive(Clone, Debug, PartialEq, Default)]
pub struct Profile {
    /// Its id (`personal`, `work`, …).
    pub id: String,
    /// Its name.
    pub name: String,
    /// The name of its icon.
    pub icon: String,
    /// What it was made from (`personal`, `work`, `homelab`, `custom`, ...).
    pub template: String,
    /// How full a chat is, in percent, when it shrinks itself.
    pub autocompact: Option<u8>,
    /// What its new chats start with. `None`: the server's own default.
    pub model: Option<ModelRef>,
    /// What its new chats run on: `claude-code` or `durable`.
    pub engine: String,
    /// Whether "finished" notices are on, and its quiet hours.
    pub notes: crate::notify::ProfileNotes,
}

impl Profile {
    /// The name of the color it wears, as on the phone: Personal has the app's own accent
    /// (`None`), Work is blue, Homelab green, and the others keep one that follows from their id.
    pub fn accent(&self) -> Option<&'static str> {
        let is = |t: &str| self.id == t || self.template == t;
        if is("personal") {
            return None;
        }
        if is("work") {
            return Some("Blue");
        }
        if is("homelab") {
            return Some("Green");
        }
        let n = self.id.encode_utf16().fold(7i32, |h, c| h.wrapping_mul(31).wrapping_add(i32::from(c)));
        Some(["Teal", "Purple", "Pink", "Orange", "Red"][n.rem_euclid(5) as usize])
    }
}

/// Applies a `chats.changed` push to a list held in memory: the changed chat is replaced, added
/// or (when deleted) removed, and the list stays newest first with pinned chats on top. A chat
/// that was deleted for good comes with its id alone.
pub fn apply_chat_change(list: &mut Vec<ChatSummary>, push: &Value, profile: &str) {
    if push.str_at("change") == Some("purged") {
        list.retain(|c| push.str_at("chatId") != Some(c.id.as_str()));
        return;
    }
    let Some(chat) = push.get("chat") else { return };
    let Some(mut summary) = ChatSummary::from_json(chat) else { return };
    if let Some(old) = list.iter().find(|c| c.id == summary.id) {
        summary.settle(old, chat);
    }
    list.retain(|c| c.id != summary.id);
    let gone = push.str_at("change") == Some("deleted") || chat.val_at("deletedAt").is_some();
    if !gone && (profile.is_empty() || summary.profile == profile) {
        list.push(summary);
    }
    order_chats(list);
}

/// Pinned chats first, then the newest.
pub fn order_chats(list: &mut [ChatSummary]) {
    list.sort_by(|a, b| b.pinned.cmp(&a.pinned).then(b.updated_at.cmp(&a.updated_at)).then(a.id.cmp(&b.id)));
}

/// An id as one piece of a path.
pub(crate) fn seg(id: &str) -> String {
    url::form_urlencoded::byte_serialize(id.as_bytes()).collect()
}

/// A file's path in the server's folder, each part on its own: a space stays a space.
fn file_path(path: &str) -> String {
    path.split('/').map(|s| seg(s).replace('+', "%20")).collect::<Vec<_>>().join("/")
}

fn item_path(item: &Item) -> String {
    match item.kind {
        Kind::Page => format!("/api/artifacts/{}", seg(&item.key)),
        Kind::File => format!("/api/files/{}", file_path(&item.key)),
    }
}

fn read_project(v: &Value) -> Result<Project, ApiError> {
    v.get("project").and_then(Project::from_json).ok_or(ApiError::NotHearth)
}

/// The answer, or what the server said was wrong.
fn read_reply(status: u16, json: Option<Value>) -> Result<Value, ApiError> {
    match status {
        200..=299 => json.ok_or(ApiError::NotHearth),
        401 => Err(ApiError::Unauthorized),
        _ => Err(ApiError::Server {
            status,
            message: json.as_ref().and_then(|j| j.str_at("message").map(str::to_owned)).unwrap_or_default(),
            code: json.as_ref().and_then(|j| j.str_at("error").or(j.str_at("code")).map(str::to_owned)).unwrap_or_default(),
        }),
    }
}

/// The REST client for one server.
#[derive(Clone)]
pub struct Api {
    pub(crate) server: ServerUrl,
    pub(crate) token: String,
    pub(crate) http: reqwest::Client,
}

impl Api {
    /// A client for `server` with `token`.
    pub fn new(server: ServerUrl, token: String) -> Api {
        let http = reqwest::Client::builder().connect_timeout(Duration::from_secs(10)).timeout(Duration::from_secs(30)).user_agent(concat!("hearth-desktop/", env!("CARGO_PKG_VERSION"))).build().unwrap_or_default();
        Api { server, token, http }
    }

    pub(crate) async fn exchange(&self, request: reqwest::RequestBuilder) -> Result<(u16, Option<Value>), ApiError> {
        let response = request.bearer_auth(&self.token).send().await.map_err(|_| ApiError::Unreachable)?;
        let status = response.status().as_u16();
        let body = response.text().await.map_err(|_| ApiError::Unreachable)?;
        Ok((status, crate::json::parse_object(&body)))
    }

    pub(crate) async fn send(&self, request: reqwest::RequestBuilder) -> Result<Value, ApiError> {
        let (status, json) = self.exchange(request).await?;
        read_reply(status, json)
    }

    pub(crate) async fn get(&self, path: &str, query: &[(&str, &str)]) -> Result<Value, ApiError> {
        let url = url::Url::parse_with_params(&self.server.rest(path), query).map_err(|_| ApiError::Unreachable)?;
        self.send(self.http.get(url)).await
    }

    pub(crate) async fn post(&self, path: &str, body: Value) -> Result<Value, ApiError> {
        self.send(self.http.post(self.server.rest(path)).json(&body)).await
    }

    /// The same with the whole answer of a refusal: what it says beside its message counts.
    pub(crate) async fn post_whole(&self, path: &str, body: &Value) -> Result<(u16, Option<Value>), ApiError> {
        self.exchange(self.http.post(self.server.rest(path)).json(body)).await
    }

    pub(crate) async fn put(&self, path: &str, body: Value) -> Result<Value, ApiError> {
        self.send(self.http.put(self.server.rest(path)).json(&body)).await
    }

    pub(crate) async fn patch(&self, path: &str, body: Value) -> Result<Value, ApiError> {
        self.send(self.http.patch(self.server.rest(path)).json(&body)).await
    }

    /// Any success will do: the answer can be empty.
    pub(crate) async fn delete(&self, path: &str) -> Result<(), ApiError> {
        match self.exchange(self.http.delete(self.server.rest(path))).await? {
            (200..=299, _) => Ok(()),
            (status, json) => read_reply(status, json).map(|_| ()),
        }
    }

    pub(crate) async fn put_slow(&self, path: &str, body: Value, seconds: u64) -> Result<Value, ApiError> {
        self.send(self.http.put(self.server.rest(path)).timeout(Duration::from_secs(seconds)).json(&body)).await
    }

    /// A call the server may take longer over: it reads a chat, or copies files.
    pub(crate) async fn post_slow(&self, path: &str, body: Value, seconds: u64) -> Result<Value, ApiError> {
        self.send(self.http.post(self.server.rest(path)).timeout(Duration::from_secs(seconds)).json(&body)).await
    }

    /// Checks address and token in one call. `Ok` carries the server's `features` object.
    pub async fn check(&self) -> Result<Value, ApiError> {
        let info = self.get("/api/server-info", &[]).await?;
        if info.get("version").is_none() && info.get("features").is_none() {
            return Err(ApiError::NotHearth);
        }
        let mut features = info.get("features").filter(|f| f.is_object()).cloned().unwrap_or_else(|| json!({}));
        if let Some(limits) = info.get("attachments") {
            features["attachmentLimits"] = limits.clone();
        }
        Ok(features)
    }

    /// The chats of `profile` (all profiles when empty), newest first.
    pub async fn chats(&self, profile: &str) -> Result<Vec<ChatSummary>, ApiError> {
        let mut query = vec![("limit", "200")];
        if !profile.is_empty() {
            query.push(("profile", profile));
        }
        let v = self.get("/api/chats", &query).await?;
        Ok(v.arr_at("chats").iter().filter_map(ChatSummary::from_json).collect())
    }

    /// One chat. `None`: it is not there, or it was deleted.
    pub async fn chat(&self, id: &str) -> Result<Option<ChatSummary>, ApiError> {
        match self.get(&format!("/api/chats/{}", seg(id)), &[]).await {
            Ok(v) => Ok(v.get("chat").filter(|c| c.i64_at("deletedAt").is_none()).and_then(ChatSummary::from_json)),
            Err(ApiError::Server { status: 404, .. }) => Ok(None),
            Err(e) => Err(e),
        }
    }

    /// The layout of a profile's Home: its `rev`, and the document unless it is the standard one.
    pub async fn layout(&self, profile: &str) -> Result<(i64, Option<Value>), ApiError> {
        Ok(layout_of(self.get(&format!("/api/profiles/{}/layout", seg(profile)), &[]).await?))
    }

    /// An earlier layout again; 0 is the standard one.
    pub async fn restore_layout(&self, profile: &str, rev: i64) -> Result<(i64, Option<Value>), ApiError> {
        Ok(layout_of(self.post(&format!("/api/profiles/{}/layout/restore", seg(profile)), json!({"rev": rev})).await?))
    }

    /// Back to the standard layout.
    pub async fn reset_layout(&self, profile: &str) -> Result<(i64, Option<Value>), ApiError> {
        Ok(layout_of(self.post(&format!("/api/profiles/{}/layout/reset", seg(profile)), json!({})).await?))
    }

    /// The cards on a project's page. Asking says that somebody looks, too.
    pub async fn page(&self, project: &str) -> Result<crate::layout::Page, ApiError> {
        Ok(crate::layout::Page::from_json(&self.get(&format!("/api/projects/{}/page", seg(project)), &[]).await?))
    }

    /// Somebody looks at that page now.
    pub async fn look_at_page(&self, project: &str) -> Result<(), ApiError> {
        self.post(&format!("/api/projects/{}/page/look", seg(project)), json!({})).await.map(|_| ())
    }

    /// An earlier page again; 0 is the one without cards.
    pub async fn restore_page(&self, project: &str, rev: i64) -> Result<crate::layout::Page, ApiError> {
        Ok(crate::layout::Page::from_json(&self.post(&format!("/api/projects/{}/page/restore", seg(project)), json!({"rev": rev})).await?))
    }

    /// The live cards of a chat as they are now, which says that somebody looks too.
    pub async fn chat_cards(&self, chat: &str) -> Result<crate::chat_cards::Cards, ApiError> {
        Ok(crate::chat_cards::Cards::from_json(&self.get(&format!("/api/chats/{}/cards", seg(chat)), &[]).await?))
    }

    /// Somebody looks at that chat now.
    pub async fn look_at_chat(&self, chat: &str) -> Result<(), ApiError> {
        self.post(&format!("/api/chats/{}/cards/look", seg(chat)), json!({})).await.map(|_| ())
    }

    /// A copy of a live card on Home, or on the page of the chat's project.
    pub async fn keep_card(&self, chat: &str, id: &str, page: bool) -> Result<crate::chat_cards::Kept, ApiError> {
        let place = if page { "page" } else { "home" };
        Ok(crate::chat_cards::Kept::from_json(&self.post(&format!("/api/chats/{}/cards/{}/keep", seg(chat), seg(id)), json!({"place": place})).await?))
    }

    /// What the server reads again and again for the cards of a profile.
    pub async fn widgets(&self, profile: &str) -> Result<Vec<crate::live::Widget>, ApiError> {
        Ok(crate::live::list(&self.get(&format!("/api/profiles/{}/widgets", seg(profile)), &[]).await?))
    }

    /// Somebody looks at Home now.
    pub async fn look(&self, profile: &str) -> Result<(), ApiError> {
        self.post(&format!("/api/profiles/{}/widgets/look", seg(profile)), json!({})).await.map(|_| ())
    }

    /// Reads one now. A reading that failed is an answer too.
    pub async fn refresh_widget(&self, profile: &str, id: &str) -> Result<(), ApiError> {
        self.post(&format!("/api/profiles/{}/widgets/{}/refresh", seg(profile), seg(id)), json!({})).await.map(|_| ())
    }

    pub async fn switch_widget(&self, profile: &str, id: &str, on: bool) -> Result<(), ApiError> {
        self.post(&format!("/api/profiles/{}/widgets/{}/on", seg(profile), seg(id)), json!({"on": on})).await.map(|_| ())
    }

    /// For good, with its values and history.
    pub async fn delete_widget(&self, profile: &str, id: &str) -> Result<(), ApiError> {
        self.send(self.http.delete(self.server.rest(&format!("/api/profiles/{}/widgets/{}", seg(profile), seg(id))))).await.map(|_| ())
    }

    /// The deleted chats of `profile` that can still be restored, the last deleted first.
    pub async fn deleted_chats(&self, profile: &str) -> Result<Vec<Gone>, ApiError> {
        let (mut all, mut before) = (Vec::new(), String::new());
        // In parts of 200. Nobody looks through more than a thousand.
        for _ in 0..5 {
            let mut query = vec![("deleted", "1"), ("limit", "200"), ("profile", profile)];
            if !before.is_empty() {
                query.push(("before", &before));
            }
            let v = self.get("/api/chats", &query).await?;
            all.extend(v.arr_at("chats").iter().filter_map(Gone::from_json));
            match v.str_at("nextBefore").filter(|n| *n != before) {
                Some(next) => before = next.to_owned(),
                None => break,
            }
        }
        Ok(all)
    }

    /// Changes the title or the pin of a chat. What it answers has no project in it: the push has.
    pub async fn change_chat(&self, chat: &str, body: Value) -> Result<(), ApiError> {
        self.send(self.http.patch(self.server.rest(&format!("/api/chats/{}", seg(chat)))).json(&body)).await.map(|_| ())
    }

    /// Deletes a chat. The server keeps it for a while; [`restore_chat`](Self::restore_chat) brings it back.
    pub async fn delete_chat(&self, chat: &str) -> Result<(), ApiError> {
        self.send(self.http.delete(self.server.rest(&format!("/api/chats/{}", seg(chat))))).await.map(|_| ())
    }

    pub async fn restore_chat(&self, chat: &str) -> Result<(), ApiError> {
        self.post(&format!("/api/chats/{}/restore", seg(chat)), json!({})).await.map(|_| ())
    }

    /// The chat was seen: it is not unread any more.
    pub async fn mark_read(&self, chat: &str) -> Result<(), ApiError> {
        self.send(self.http.patch(self.server.rest(&format!("/api/chats/{}", seg(chat)))).json(&json!({ "lastRead": true }))).await.map(|_| ())
    }

    /// The Inbox of `profile`.
    pub async fn inbox(&self, profile: &str) -> Result<crate::inbox::List, ApiError> {
        let v = self.get("/api/inbox", &[("profile", profile)]).await?;
        Ok(crate::inbox::List::from_json(&v, profile))
    }

    /// Settles a chat of `profile` (`None`), snoozes it until a time, or wakes it (`Some(None)`).
    pub async fn put_away(&self, profile: &str, chat: &str, snooze: Option<Option<i64>>) -> Result<(), ApiError> {
        let (what, body) = match snooze {
            None => ("settle", json!({})),
            Some(until) => ("snooze", json!({ "until": until })),
        };
        self.post(&format!("/api/chats/{}/{what}?profile={}", seg(chat), seg(profile)), body).await.map(|_| ())
    }

    /// Answers a pending approval by its id. `false`: it is not there any more (answered
    /// elsewhere, or it ran out).
    pub async fn answer_approval(&self, id: &str, allow: bool) -> Result<bool, ApiError> {
        let body = json!({ "decision": if allow { "allow" } else { "deny" } });
        match self.post(&format!("/api/brain/approvals/{}", seg(id)), body).await {
            Ok(_) => Ok(true),
            Err(ApiError::Server { status: 404, .. }) => Ok(false),
            Err(e) => Err(e),
        }
    }

    /// Lets one tool of a connector run without a question in `profile` from now on, or asks again.
    pub async fn set_always(&self, profile: &str, ask: &crate::connector::Ask, allow: bool) -> Result<(), ApiError> {
        let path = format!("/api/profiles/{}/connectors/{}/always", seg(profile), seg(&ask.id));
        self.send(self.http.put(self.server.rest(&path)).json(&json!({ "tool": ask.tool, "allow": allow }))).await.map(|_| ())
    }

    /// Makes an empty chat in `profile`, in a project when one is given (it then runs in the
    /// project's folder), with the model and the effort that were picked by hand.
    pub async fn create_chat(&self, profile: &str, project: Option<&str>, model: Option<&ModelRef>, effort: Option<&str>) -> Result<ChatSummary, ApiError> {
        let mut body = json!({ "profile": profile });
        if let Some(p) = project {
            body["project"] = json!(p);
        }
        if let Some(m) = model {
            // Its engine comes with the model.
            body["model"] = json!({ "provider": m.provider, "modelId": m.id });
            body["perChatModel"] = json!(true);
        }
        if let Some(e) = effort {
            body["thinking"] = json!(e);
        }
        let v = self.post("/api/chats", body).await?;
        v.get("chat").and_then(ChatSummary::from_json).ok_or(ApiError::NotHearth)
    }

    /// Deletes a chat that never had a message. One that has is left alone.
    pub async fn drop_empty_chat(&self, id: &str) -> Result<bool, ApiError> {
        let path = format!("/api/chats/{}", seg(id));
        if self.get(&path, &[]).await?.get("draft") != Some(&json!(true)) {
            return Ok(false);
        }
        self.send(self.http.delete(self.server.rest(&path))).await.map(|_| true)
    }

    /// The projects of `profile`, as the server lists them (archived ones left out).
    pub async fn projects(&self, profile: &str) -> Result<Vec<Project>, ApiError> {
        let query: Vec<(&str, &str)> = if profile.is_empty() { vec![] } else { vec![("profile", profile)] };
        let v = self.get("/api/projects", &query).await?;
        Ok(v.arr_at("projects").iter().filter_map(Project::from_json).collect())
    }

    /// One project and its chats.
    pub async fn project(&self, id: &str) -> Result<projects::Detail, ApiError> {
        let v = self.get(&format!("/api/projects/{}", seg(id)), &[]).await?;
        let project = v.get("project").and_then(Project::from_json).ok_or(ApiError::NotHearth)?;
        Ok(projects::Detail { project, chats: v.arr_at("chats").iter().filter_map(ChatSummary::from_json).collect() })
    }

    /// Makes an empty project called `name`.
    pub async fn create_project(&self, profile: &str, name: &str) -> Result<Project, ApiError> {
        let v = self.post("/api/projects", json!({ "profile": profile, "name": name.trim() })).await?;
        read_project(&v)
    }

    /// Every project of `profile` that is archived.
    pub async fn archived_projects(&self, profile: &str) -> Result<Vec<Project>, ApiError> {
        let mut query: Vec<(&str, &str)> = vec![("archived", "1")];
        if !profile.is_empty() {
            query.push(("profile", profile));
        }
        let v = self.get("/api/projects", &query).await?;
        Ok(v.arr_at("projects").iter().filter_map(Project::from_json).filter(|p| p.archived).collect())
    }

    /// Renames a project. The answer is the project as the server has it now.
    pub async fn rename_project(&self, id: &str, name: &str) -> Result<Project, ApiError> {
        self.patch_project(id, json!({ "name": name.trim() })).await
    }

    /// Archives a project, or restores it.
    pub async fn set_project_archived(&self, id: &str, archived: bool) -> Result<Project, ApiError> {
        self.patch_project(id, json!({ "archived": archived })).await
    }

    /// Turns a project back into plain chats: its chats, and the project, which is archived now.
    pub async fn project_to_chats(&self, id: &str) -> Result<(Option<Project>, usize), ApiError> {
        let v = self.post(&format!("/api/projects/{}/to-chats", seg(id)), json!({})).await?;
        Ok((v.get("project").and_then(Project::from_json), v.arr_at("chats").len()))
    }

    /// The model new chats of the project start with; `None` = the profile's own.
    pub async fn set_project_model(&self, id: &str, model: Option<&ModelRef>) -> Result<Project, ApiError> {
        self.patch_project(id, json!({ "model": model.map(|m| json!({"provider": m.provider, "modelId": m.id})) })).await
    }

    /// Switches auto ship. On (and going on after a pause) is a yes to the release files as they
    /// were seen, so it carries their version; the server refuses when they changed since.
    pub async fn set_auto_ship(&self, id: &str, wish: &auto_ship::Wish) -> Result<auto_ship::Answer, ApiError> {
        let request = self.http.patch(self.server.rest(&format!("/api/projects/{}", seg(id)))).json(&wish.body());
        let (status, json) = self.exchange(request).await?;
        if status == 409 {
            if let Some(files) = ReleaseFiles::from_json(json.as_ref().and_then(|j| j.get("releaseFiles"))) {
                return Ok(auto_ship::Answer::Changed(files));
            }
        }
        let v = read_reply(status, json)?;
        v.get("project").and_then(Project::from_json).map(|p| auto_ship::Answer::Done(Box::new(p))).ok_or(ApiError::NotHearth)
    }

    /// The repos this profile's sign-ins can see, by name.
    pub async fn repos(&self, profile: &str, query: &str) -> Result<RepoList, ApiError> {
        Ok(RepoList::from_json(&self.get(&format!("/api/profiles/{}/repos", seg(profile)), &[("q", query), ("limit", "100")]).await?))
    }

    /// Makes a project from a repo. The answer comes at once; the download goes on.
    pub async fn add_repo(&self, profile: &str, source: &str, full_name: &str, name: &str) -> Result<Project, ApiError> {
        let body = json!({ "profile": profile, "repo": {"source": source, "fullName": full_name}, "name": name.trim() });
        read_project(&self.post_slow("/api/projects", body, 90).await?)
    }

    /// Tries a failed download again.
    pub async fn retry_download(&self, id: &str) -> Result<Project, ApiError> {
        read_project(&self.post(&format!("/api/projects/{}/clone/retry", seg(id)), json!({})).await?)
    }

    /// Removes a project whose download never finished. The server refuses it for any other.
    pub async fn remove_failed_download(&self, id: &str) -> Result<(), ApiError> {
        self.send(self.http.delete(self.server.rest(&format!("/api/projects/{}", seg(id))))).await.map(|_| ())
    }

    /// A name and a first AGENTS.md for a chat. Nothing is made yet.
    pub async fn project_draft(&self, chat: &str) -> Result<ProjectDraft, ApiError> {
        Ok(ProjectDraft::from_json(&self.post_slow(&format!("/api/chats/{}/project-draft", seg(chat)), json!({}), 45).await?))
    }

    /// Makes a project of a chat.
    pub async fn project_from_chat(&self, profile: &str, wish: &MakeWish) -> Result<Made, ApiError> {
        let mut body = json!({ "profile": profile, "name": wish.name.trim(), "agentsMd": wish.agents_md, "fromChat": wish.chat, "createRepo": wish.create_repo });
        if wish.copy_files {
            body["copyFiles"] = json!(true);
        }
        Made::from_json(&self.post_slow("/api/projects", body, 90).await?).ok_or(ApiError::NotHearth)
    }

    /// Makes the private GitHub repo a project has not got yet.
    pub async fn create_repo(&self, id: &str) -> Result<Project, ApiError> {
        read_project(&self.post_slow(&format!("/api/projects/{}/repo", seg(id)), json!({}), 60).await?)
    }

    fn brain_path(kind: &str, id: &str) -> String {
        format!("/api/brain/{kind}/{}", seg(id))
    }

    fn in_profile(&self, path: &str, profile: &str) -> Result<url::Url, ApiError> {
        url::Url::parse_with_params(&self.server.rest(path), [("profile", profile)]).map_err(|_| ApiError::Unreachable)
    }

    /// Everything of one kind that a profile keeps.
    pub async fn brain(&self, profile: &str, kind: brain::Kind) -> Result<Vec<brain::Item>, ApiError> {
        let v = self.get(&format!("/api/brain/{}", kind.wire()), &[("profile", profile)]).await?;
        Ok(v.arr_at("items").iter().filter_map(|i| brain::Item::from_json(kind, i)).collect())
    }

    /// One of them as it is now, with the version of its text.
    pub async fn brain_item(&self, profile: &str, kind: brain::Kind, id: &str) -> Result<(brain::Item, String), ApiError> {
        let v = self.get(&Api::brain_path(kind.wire(), id), &[("profile", profile)]).await?;
        Ok((brain::Item::from_json(kind, &v).ok_or(ApiError::NotHearth)?, v.str_at("version").unwrap_or("").to_owned()))
    }

    /// Saves one: a new one when `was` is `None`. With `base`, the version its text was read
    /// at, a text somebody else changed since is not overwritten: it comes back instead.
    pub async fn save_brain_item(&self, profile: &str, kind: brain::Kind, item: &brain::Item, was: Option<&brain::Item>, base: Option<&str>) -> Result<brain::Saved, ApiError> {
        let mut body = item.to_json(kind, was);
        let request = if item.id.is_empty() {
            self.http.post(self.in_profile(&format!("/api/brain/{}", kind.wire()), profile)?)
        } else {
            if let Some(base) = base {
                body["baseVersion"] = json!(base);
            }
            self.http.put(self.in_profile(&Api::brain_path(kind.wire(), &item.id), profile)?)
        };
        let (status, json) = self.exchange(request.json(&body)).await?;
        if let Some(now) = json.as_ref().filter(|_| status == 409).and_then(|j| j.get("current")).filter(|c| c.is_object()) {
            return Ok(brain::Saved::Changed { text: now.str_at("text").unwrap_or("").to_owned(), version: now.str_at("version").unwrap_or("").to_owned() });
        }
        brain::Item::from_json(kind, &read_reply(status, json)?).map(brain::Saved::Done).ok_or(ApiError::NotHearth)
    }

    /// Deletes a memory, note, skill or automation (`kind` as in the address). One that is
    /// gone already counts as deleted.
    pub async fn delete_from_brain(&self, profile: &str, kind: &str, id: &str) -> Result<(), ApiError> {
        match self.send(self.http.delete(self.in_profile(&Api::brain_path(kind, id), profile)?)).await {
            Err(ApiError::Server { status: 404, .. }) => Ok(()),
            done => done.map(|_| ()),
        }
    }

    /// What a profile does on its own.
    pub async fn automations(&self, profile: &str) -> Result<Vec<brain::Automation>, ApiError> {
        let v = self.get("/api/brain/automations", &[("profile", profile)]).await?;
        Ok(v.arr_at("items").iter().filter_map(brain::Automation::from_json).collect())
    }

    /// Makes one. It is off until it is switched on.
    pub async fn create_automation(&self, profile: &str, a: &brain::Automation) -> Result<brain::Automation, ApiError> {
        let tell = if a.only_problems { "problems" } else { "always" };
        let body = json!({ "name": a.name.trim(), "prompt": a.prompt, "schedule": a.schedule, "tell": tell, "enabled": a.on });
        brain::Automation::from_json(&self.send(self.http.post(self.in_profile("/api/brain/automations", profile)?).json(&body)).await?).ok_or(ApiError::NotHearth)
    }

    /// Sends what is different from `was`, and nothing else.
    pub async fn change_automation(&self, profile: &str, a: &brain::Automation, was: &brain::Automation) -> Result<brain::Automation, ApiError> {
        let url = self.in_profile(&Api::brain_path("automations", &a.id), profile)?;
        brain::Automation::from_json(&self.send(self.http.put(url).json(&a.changes(was))).await?).ok_or(ApiError::NotHearth)
    }

    /// Runs it now. Returns its chat.
    pub async fn run_automation(&self, profile: &str, id: &str) -> Result<Option<String>, ApiError> {
        let url = self.in_profile(&format!("{}/run", Api::brain_path("automations", id)), profile)?;
        let v = self.send(self.http.post(url).timeout(Duration::from_secs(60)).json(&json!({}))).await?;
        Ok(v.str_at("chatId").or(v.str_at("sessionId")).map(str::to_owned))
    }

    /// What the assistant may use: the server's switches.
    pub async fn access(&self) -> Result<Access, ApiError> {
        Ok(controls::read_access(&self.get("/api/brain/access", &[]).await?))
    }

    /// Changes one switch. Returns all of them.
    pub async fn set_access(&self, key: &str, on: bool) -> Result<Access, ApiError> {
        Ok(controls::read_access(&self.send(self.http.put(self.server.rest("/api/brain/access")).json(&json!({ key: on }))).await?))
    }

    /// Whether the server is connected to Home Assistant.
    pub async fn home(&self) -> Result<Home, ApiError> {
        Ok(Home::from_json(&self.get("/api/brain/ha", &[]).await?))
    }

    /// Connects it. What is empty is left as it is. The token goes up once and never comes back.
    pub async fn connect_home(&self, url: &str, token: &str) -> Result<Home, ApiError> {
        let body: serde_json::Map<String, Value> = [("url", url.trim()), ("token", token.trim())].into_iter().filter(|(_, v)| !v.is_empty()).map(|(k, v)| (k.to_owned(), json!(v))).collect();
        let request = self.http.put(self.server.rest("/api/brain/ha")).timeout(Duration::from_secs(30)).json(&body);
        Ok(Home::from_json(&self.send(request).await?))
    }

    pub async fn disconnect_home(&self) -> Result<Home, ApiError> {
        Ok(Home::from_json(&self.send(self.http.delete(self.server.rest("/api/brain/ha"))).await?))
    }

    /// The newest answers to approvals in a profile.
    pub async fn answered(&self, profile: &str) -> Result<Vec<Answered>, ApiError> {
        let v = match self.get("/api/approvals/log", &[("profile", profile), ("limit", "50")]).await {
            // A server from before the log keeps none.
            Err(ApiError::Server { status: 404, .. }) => return Ok(Vec::new()),
            got => got?,
        };
        Ok(v.arr_at("entries").iter().filter_map(Answered::from_json).collect())
    }

    fn agents_path(id: &str) -> String {
        format!("/api/projects/{}/agents", seg(id))
    }

    /// The project's AGENTS.md.
    pub async fn agents(&self, id: &str) -> Result<Doc, ApiError> {
        Ok(Doc::from_json(&self.get(&Api::agents_path(id), &[]).await?))
    }

    /// Saves AGENTS.md over the version it was read at. Somebody else's newer text is never
    /// overwritten: it comes back instead.
    pub async fn save_agents(&self, id: &str, text: &str, base: &str) -> Result<Saved, ApiError> {
        let request = self.http.put(self.server.rest(&Api::agents_path(id))).json(&json!({ "text": text, "baseVersion": base }));
        self.save_doc(request).await
    }

    async fn save_doc(&self, request: reqwest::RequestBuilder) -> Result<Saved, ApiError> {
        let (status, json) = self.exchange(request).await?;
        if let Some(current) = json.as_ref().filter(|_| status == 409).and_then(|j| j.get("current")).filter(|c| c.is_object()) {
            return Ok(Saved::Changed(Doc::from_json(current)));
        }
        Ok(Saved::Done(Doc::from_json(&read_reply(status, json)?)))
    }

    fn instructions_path(profile: &str) -> String {
        format!("/api/profiles/{}/instructions", seg(profile))
    }

    /// What is read at the start of every chat of a profile.
    pub async fn instructions(&self, profile: &str) -> Result<Doc, ApiError> {
        Ok(Doc::from_json(&self.get(&Api::instructions_path(profile), &[]).await?))
    }

    /// Saves them by the same rule as AGENTS.md. The answer has the new version and not the text.
    pub async fn save_instructions(&self, profile: &str, text: &str, base: &str) -> Result<Saved, ApiError> {
        let request = self.http.put(self.server.rest(&Api::instructions_path(profile))).json(&json!({ "text": text, "baseVersion": base }));
        Ok(match self.save_doc(request).await? {
            Saved::Done(doc) => Saved::Done(Doc { text: text.to_owned(), ..doc }),
            theirs => theirs,
        })
    }

    /// A first AGENTS.md from what is in the project: the text, and whether a model wrote it.
    /// Nothing is saved.
    pub async fn agents_draft(&self, id: &str) -> Result<(String, bool), ApiError> {
        let v = self.post_slow(&format!("/api/projects/{}/agents-draft", seg(id)), json!({}), 45).await?;
        Ok((v.str_at("agentsMd").unwrap_or("").to_owned(), v.str_at("drafted") == Some("model")))
    }

    /// The models a profile may use.
    pub async fn models_for_profile(&self, profile: &str) -> Result<Vec<ModelInfo>, ApiError> {
        let v = self.get("/api/models", &[("profile", profile), ("allowed", "1")]).await?;
        Ok(v.arr_at("models").iter().filter_map(ModelInfo::from_json).collect())
    }

    async fn patch_project(&self, id: &str, body: Value) -> Result<Project, ApiError> {
        let v = self.send(self.http.patch(self.server.rest(&format!("/api/projects/{}", seg(id)))).json(&body)).await?;
        v.get("project").and_then(Project::from_json).ok_or(ApiError::NotHearth)
    }

    /// What changed in a project's folder.
    pub async fn project_changes(&self, id: &str) -> Result<projects::Changes, ApiError> {
        Ok(projects::Changes::from_json(&self.get(&format!("/api/projects/{}/changes", seg(id)), &[]).await?))
    }

    /// One changed file's diff.
    pub async fn project_diff(&self, id: &str, path: &str) -> Result<projects::FileDiff, ApiError> {
        Ok(projects::FileDiff::from_json(&self.get(&format!("/api/projects/{}/diff", seg(id)), &[("path", path)]).await?))
    }

    /// A project's Tracker board: its tasks in five columns, and its agents.
    pub async fn project_tracker(&self, id: &str) -> Result<crate::tracker::Tracker, ApiError> {
        let v = self.get(&format!("/api/projects/{}/tracker", seg(id)), &[]).await?;
        v.get("tracker").and_then(crate::tracker::Tracker::from_json).ok_or(ApiError::NotHearth)
    }

    /// A project's checks in full.
    pub async fn project_checks(&self, id: &str) -> Result<projects::Checks, ApiError> {
        Ok(projects::Checks::from_json(&self.get(&format!("/api/projects/{}/checks", seg(id)), &[]).await?))
    }

    /// Starts the checks. Their state arrives with `projects.changed`.
    pub async fn run_checks(&self, id: &str) -> Result<(), ApiError> {
        self.post(&format!("/api/projects/{}/checks/run", seg(id)), json!({})).await.map(|_| ())
    }

    /// Accepts exactly this check command, as it was shown.
    pub async fn accept_checks(&self, id: &str, kind: &str, command: &str) -> Result<projects::Checks, ApiError> {
        Ok(projects::Checks::from_json(&self.post(&format!("/api/projects/{}/checks/accept", seg(id)), json!({ "kind": kind, "command": command })).await?))
    }

    /// What Ship would do. Nothing happens yet.
    pub async fn ship_plan(&self, id: &str, version: Option<&str>) -> Result<projects::ShipPlan, ApiError> {
        let body = version.map(|v| json!({ "version": v.trim() })).unwrap_or_else(|| json!({}));
        projects::ShipPlan::from_json(&self.post(&format!("/api/projects/{}/ship/plan", seg(id)), body).await?).ok_or(ApiError::NotHearth)
    }

    /// Runs exactly the plan that was shown. A plan is used once.
    pub async fn ship_run(&self, id: &str, plan: &str) -> Result<projects::ShipRun, ApiError> {
        let v = self.post(&format!("/api/projects/{}/ship/run", seg(id)), json!({ "planId": plan })).await?;
        projects::ShipRun::from_json(v.get("ship")).ok_or(ApiError::NotHearth)
    }

    /// The project's last ship with its steps: a project itself only says how it stands.
    pub async fn ship(&self, id: &str) -> Result<Option<projects::ShipRun>, ApiError> {
        Ok(projects::ShipRun::from_json(self.get(&format!("/api/projects/{}/ship", seg(id)), &[]).await?.get("ship")))
    }

    /// Stops a ship between steps.
    pub async fn ship_stop(&self, id: &str) -> Result<(), ApiError> {
        self.post(&format!("/api/projects/{}/ship/stop", seg(id)), json!({})).await.map(|_| ())
    }

    /// Every page or every file of a profile. The server gives them in parts.
    pub async fn library(&self, profile: &str, kind: Kind) -> Result<Vec<Item>, ApiError> {
        let path = if kind == Kind::Page { "/api/artifacts" } else { "/api/files" };
        let (mut items, mut cursor) = (Vec::new(), None::<String>);
        // The phone stops after as many parts.
        for _ in 0..30 {
            let mut query = vec![("profile", profile), ("sort", "newest"), ("limit", "200")];
            query.extend(cursor.as_deref().map(|c| ("cursor", c)));
            let part = self.get(path, &query).await?;
            items.extend(part.arr_at("items").iter().filter_map(|v| Item::from_json(kind, v)));
            cursor = part.str_at("next").filter(|n| !n.is_empty()).map(str::to_owned);
            if cursor.is_none() {
                break;
            }
        }
        Ok(items)
    }

    /// A new name, or pinned or not. Returns the item as it is now: a file with a new name has a new path.
    pub async fn change_item(&self, item: &Item, name: Option<&str>, pinned: Option<bool>) -> Result<Item, ApiError> {
        let mut body = serde_json::Map::new();
        if let Some(name) = name {
            body.insert(if item.kind == Kind::Page { "title" } else { "name" }.to_owned(), json!(name));
        }
        if let Some(pinned) = pinned {
            body.insert("pinned".to_owned(), json!(pinned));
        }
        let now = self.send(self.http.patch(self.server.rest(&item_path(item))).json(&body)).await?;
        Item::from_json(item.kind, &now).ok_or(ApiError::NotHearth)
    }

    /// Deletes it. One that is gone already counts as deleted.
    pub async fn delete_item(&self, item: &Item) -> Result<(), ApiError> {
        match self.send(self.http.delete(self.server.rest(&item_path(item)))).await {
            Err(ApiError::Server { status: 404 | 410, .. }) => Ok(()),
            done => done.map(|_| ()),
        }
    }

    /// What is in a page or a file, whole. More than [`MAX_BYTES`] is refused while it arrives.
    pub async fn item_bytes(&self, item: &Item) -> Result<Vec<u8>, ApiError> {
        self.bytes(&item_path(item), 300).await
    }

    /// A small picture of a picture; `None` when the server makes none of it.
    pub async fn item_thumb(&self, item: &Item, side: u32) -> Result<Option<Vec<u8>>, ApiError> {
        match self.bytes(&format!("{}?thumb={side}", item_path(item)), 30).await {
            Err(ApiError::Server { status: 415, .. }) => Ok(None),
            got => got.map(Some),
        }
    }

    async fn bytes(&self, path: &str, seconds: u64) -> Result<Vec<u8>, ApiError> {
        let too_big = || ApiError::Server { status: 413, message: String::new(), code: "too_large".to_owned() };
        let request = self.http.get(self.server.rest(path)).timeout(Duration::from_secs(seconds)).bearer_auth(&self.token);
        let mut response = request.send().await.map_err(|_| ApiError::Unreachable)?;
        let status = response.status().as_u16();
        if !(200..=299).contains(&status) {
            let body = response.text().await.unwrap_or_default();
            return Err(read_reply(status, crate::json::parse_object(&body)).err().unwrap_or(ApiError::NotHearth));
        }
        if response.content_length().is_some_and(|n| n > MAX_BYTES) {
            return Err(too_big());
        }
        let mut got = Vec::new();
        while let Some(part) = response.chunk().await.map_err(|_| ApiError::Unreachable)? {
            if (got.len() + part.len()) as u64 > MAX_BYTES {
                return Err(too_big());
            }
            got.extend_from_slice(&part);
        }
        Ok(got)
    }

    /// Searches the titles and messages of `profile`'s chats.
    pub async fn search(&self, profile: &str, query: &str) -> Result<Vec<SearchHit>, ApiError> {
        let mut params = vec![("q", query), ("limit", "30")];
        if !profile.is_empty() {
            params.push(("profile", profile));
        }
        let v = self.get("/api/chats/search", &params).await?;
        Ok(v.arr_at("results").iter().filter_map(SearchHit::from_json).collect())
    }

    /// The commands behind "/" in a chat. An older server has no list: then the two that always work.
    pub async fn commands_for_chat(&self, profile: &str, chat: &str) -> Result<Vec<crate::commands::Entry>, ApiError> {
        match self.get("/api/commands", &[("profile", profile), ("chat", chat)]).await {
            Ok(v) => Ok(crate::commands::from_json(&v)),
            Err(ApiError::Server { status: 404, .. }) => Ok(crate::commands::builtin()),
            Err(e) => Err(e),
        }
    }

    /// What the server draws for `/usage` in a chat. [`crate::usage::why`] says why there is nothing.
    pub async fn usage_panel(&self, profile: &str, chat: &str, zone: &str) -> Result<crate::usage::Panel, ApiError> {
        self.get("/api/panels/usage", &[("profile", profile), ("chat", chat), ("tz", zone)]).await.map(|v| crate::usage::Panel::from_json(&v))
    }

    /// The models the chat's profile may use.
    pub async fn models_for_chat(&self, chat: &str) -> Result<Vec<ModelInfo>, ApiError> {
        let v = self.get("/api/models", &[("chat", chat), ("allowed", "1")]).await?;
        Ok(v.arr_at("models").iter().filter_map(ModelInfo::from_json).collect())
    }

    /// Asks every provider for its models again.
    pub async fn refresh_models(&self) -> Result<(), ApiError> {
        self.post_slow("/api/models/refresh", json!({}), 60).await.map(|_| ())
    }

    /// The providers' names, by id.
    pub async fn provider_names(&self) -> Result<std::collections::HashMap<String, String>, ApiError> {
        let v = self.get("/api/providers", &[]).await?;
        Ok(v.arr_at("providers").iter().filter_map(|p| Some((p.str_at("id")?.to_owned(), p.str_at("name").filter(|n| !n.trim().is_empty())?.to_owned()))).collect())
    }

    /// The model a profile's new chats start with.
    pub async fn set_profile_model(&self, profile: &str, model: &ModelRef) -> Result<(), ApiError> {
        self.change_profile(profile, crate::access::default_model(Some(model))).await.map(|_| ())
    }

    /// Puts a chat on another model. The answer is the chat as it is now, and whether it moved
    /// to a new session (then the conversation goes on in `chat.session_id`).
    pub async fn set_chat_model(&self, chat: &str, model: &ModelRef) -> Result<Switch, ApiError> {
        let path = format!("/api/chats/{chat}/model");
        let v = self.send(self.http.post(self.server.rest(&path)).json(&json!({ "provider": model.provider, "modelId": model.id }))).await?;
        let summary = v.get("chat").and_then(ChatSummary::from_json).ok_or(ApiError::NotHearth)?;
        Ok(Switch { chat: summary, moved: v.bool_at("switched") == Some(true), handoff: v.get("handoff").and_then(crate::parts::Handoff::from_json) })
    }

    /// The sessions a chat ran in and what each change of engine carried over.
    pub async fn chat_parts(&self, chat: &str) -> Result<crate::parts::Parts, ApiError> {
        Ok(crate::parts::Parts::from_json(&self.get(&format!("/api/chats/{}/sessions", seg(chat)), &[]).await?))
    }

    /// The profiles and the id of the active one.
    pub async fn profiles(&self) -> Result<(Vec<Profile>, String), ApiError> {
        let v = self.get("/api/profiles", &[]).await?;
        let list = v
            .arr_at("profiles")
            .iter()
            .filter(|p| p.bool_at("archived") != Some(true))
            .filter_map(|p| {
                Some(Profile {
                    id: p.str_at("id")?.to_owned(),
                    name: p.str_at("name").unwrap_or("").to_owned(),
                    icon: p.str_at("icon").unwrap_or("").to_owned(),
                    template: p.str_at("template").unwrap_or("custom").to_owned(),
                    autocompact: p.i64_at("autocompactPercent").filter(|n| (1..100).contains(n)).map(|n| n as u8),
                    engine: p.str_at("engine").unwrap_or("").to_owned(),
                    model: p.get("model").and_then(ModelRef::from_json),
                    notes: crate::notify::ProfileNotes::from_json(p),
                })
            })
            .collect();
        Ok((list, v.str_at("active").unwrap_or("").to_owned()))
    }
}

#[cfg(test)]
mod model_tests {
    use super::*;

    #[test]
    fn models_read_with_what_the_server_gives() {
        let m = ModelInfo::from_json(&json!({"provider":"claude-code","id":"opus","name":"Opus","versionName":"Opus 5.6","thinkingLevels":["auto","low","high"],"usable":true})).unwrap();
        assert_eq!((m.label(), m.thinking_levels.len(), m.usable), ("Opus 5.6", 3, true));
        let plain = ModelInfo::from_json(&json!({"provider":"example","id":"small","reasoning":false,"thinkingLevels":["off"]})).unwrap();
        assert_eq!((plain.label(), plain.thinking_levels.is_empty(), plain.usable), ("small", true, true));
        let blocked = ModelInfo::from_json(&json!({"id":"x","usable":false,"reason":"Sign in first"})).unwrap();
        assert!(!blocked.usable && blocked.reason == "Sign in first");
        assert!(ModelInfo::from_json(&json!({"name":"no id"})).is_none());
    }

    #[test]
    fn a_model_reference_reads_both_spellings_of_its_id() {
        let a = ModelRef::from_json(&json!({"provider":"p","modelId":"m","name":"M"})).unwrap();
        let b = ModelRef::from_json(&json!({"provider":"p","id":"m"})).unwrap();
        assert!(a.same(&b) && a.name == "M");
    }

    #[test]
    fn the_picker_search_matches_every_word() {
        let models: Vec<ModelInfo> = [("ember-large", "Ember Large"), ("ember-small", "Ember Small"), ("spark-pro", "Spark Pro")].iter().map(|(id, name)| ModelInfo::from_json(&json!({"id": id, "name": name})).unwrap()).collect();
        let ids = |q: &str| filter_models(&models, q).iter().map(|m| m.id.clone()).collect::<Vec<_>>();
        assert_eq!(ids("").len(), 3);
        assert_eq!(ids("EMBER sm"), ["ember-small"]);
        assert_eq!(ids("pro"), ["spark-pro"]);
        assert!(ids("opal").is_empty());
    }

    #[test]
    fn the_profile_used_last_wins_while_it_exists() {
        let p = |id: &str| Profile { id: id.to_owned(), name: id.to_owned(), icon: String::new(), ..Default::default() };
        let list = [p("personal"), p("work")];
        assert_eq!(pick_profile(&list, "work", "personal"), "work");
        assert_eq!(pick_profile(&list, "gone", "personal"), "personal");
        assert_eq!(pick_profile(&list, "", "archived"), "personal");
        assert_eq!(pick_profile(&[], "", "x"), "x");
    }

    #[test]
    fn a_search_hit_marks_what_matched() {
        let hit = SearchHit::from_json(&json!({"chatId":"c1","chatTitle":"Lenses","snippet":"a 14mm <wide>\nlens 😀 for stars","ranges":[[2,6],[22,25],[4,9],[90,99],[5,5]],"ts":5,"match":"message"})).unwrap();
        assert_eq!(hit.snippet_markup(), "a <b>14mm</b> &lt;wide&gt; lens 😀 <b>for</b> stars");
        assert!(!hit.title_match);
        assert!(SearchHit::from_json(&json!({"snippet":"no chat"})).is_none());
        let plain = SearchHit::from_json(&json!({"chatId":"c1","snippet":"R&D","match":"title"})).unwrap();
        assert_eq!((plain.snippet_markup().as_str(), plain.title_match), ("R&amp;D", true));
    }

    #[test]
    fn effort_reads_as_words() {
        assert_eq!([effort_label("high"), effort_label("xhigh"), effort_label("auto"), effort_label("")], ["High", "Extra high", "Auto", ""]);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use pretty_assertions::assert_eq;

    fn chat(id: &str, updated: i64, pinned: bool) -> ChatSummary {
        ChatSummary { id: id.into(), title: id.into(), profile: "personal".into(), kind: "chat".into(), pinned, updated_at: updated, ..Default::default() }
    }

    #[test]
    fn a_chat_reads_with_missing_fields() {
        let c = ChatSummary::from_json(&json!({"id": "c1"})).unwrap();
        assert_eq!(c.kind, "chat");
        assert_eq!(c.display_title(), "New chat");
        assert!(ChatSummary::from_json(&json!({"title": "no id"})).is_none());
        let p = ChatSummary::from_json(&json!({"id": "c2", "title": " ", "preview": "How long should bread rest?"})).unwrap();
        assert_eq!(p.display_title(), "How long should bread rest?");
    }

    #[test]
    fn a_changed_chat_moves_to_the_top_and_pinned_stay_above() {
        let mut list = vec![chat("pinned", 10, true), chat("a", 30, false), chat("b", 20, false)];
        apply_chat_change(&mut list, &json!({"type":"chats.changed","change":"updated","chat":{"id":"b","title":"b","profile":"personal","updatedAt":40}}), "personal");
        assert_eq!(list.iter().map(|c| c.id.as_str()).collect::<Vec<_>>(), vec!["pinned", "b", "a"]);
    }

    #[test]
    fn a_profile_wears_the_color_it_has_on_the_phone() {
        let of = |id: &str, template: &str| Profile { id: id.to_owned(), template: template.to_owned(), ..Default::default() }.accent();
        assert_eq!((of("personal", "personal"), of("work", "custom"), of("lab", "homelab")), (None, Some("Blue"), Some("Green")));
        // Worked out by the phone's rule: 7, then times 31 plus each letter.
        assert_eq!((of("a", "custom"), of("garden", "custom")), (Some(["Teal", "Purple", "Pink", "Orange", "Red"][(7 * 31 + 97) % 5]), Some("Teal")));
    }

    #[test]
    fn a_deleted_chat_leaves_and_another_profiles_chat_is_not_added() {
        let mut list = vec![chat("a", 30, false), chat("b", 20, false)];
        apply_chat_change(&mut list, &json!({"change":"deleted","chat":{"id":"a","profile":"personal"}}), "personal");
        assert_eq!(list.len(), 1);
        apply_chat_change(&mut list, &json!({"change":"created","chat":{"id":"w","profile":"work","updatedAt":99}}), "personal");
        assert_eq!(list.iter().map(|c| c.id.as_str()).collect::<Vec<_>>(), vec!["b"]);
        apply_chat_change(&mut list, &json!({"change":"nothing"}), "personal");
        assert_eq!(list.len(), 1);
    }

    #[test]
    fn news_never_moves_a_chat_back_to_a_session_it_left() {
        let mut list: Vec<ChatSummary> = vec![ChatSummary::from_json(&json!({"id":"c","sessionId":"c-2","engineSwitches":1,"engine":"claude-code","projectId":"p","profile":"work","updatedAt":1,
            "model":{"provider":"claude-code","modelId":"opus"}}))
        .unwrap()];
        // An older server names neither the session nor the project.
        apply_chat_change(&mut list, &json!({"change":"updated","chat":{"id":"c","title":"New title","profile":"work","updatedAt":2,"model":{"provider":"claude-code","modelId":"opus"}}}), "work");
        assert_eq!((list[0].title.as_str(), list[0].session_id.as_str(), list[0].switches, list[0].project_id.as_deref()), ("New title", "c-2", 1, Some("p")));
        // A push from before the change of engine comes late.
        apply_chat_change(&mut list, &json!({"change":"updated","chat":{"id":"c","sessionId":"c","engineSwitches":0,"engine":"durable","projectId":null,"profile":"work","updatedAt":3,"model":{"provider":"own","modelId":"m"}}}), "work");
        assert_eq!((list[0].session_id.as_str(), list[0].switches, list[0].project_id.as_deref()), ("c-2", 1, None));
        assert_eq!((list[0].model.as_ref().map(|m| m.id.as_str()), list[0].engine.as_str()), (Some("opus"), "claude-code"));
        // The next change goes through, back to the first session too.
        apply_chat_change(&mut list, &json!({"change":"updated","chat":{"id":"c","sessionId":"c","engineSwitches":2,"profile":"work","updatedAt":4}}), "work");
        assert_eq!((list[0].session_id.as_str(), list[0].switches), ("c", 2));
        // A chat that is new here starts in the session of its own id.
        apply_chat_change(&mut list, &json!({"change":"created","chat":{"id":"n","profile":"work","updatedAt":5}}), "work");
        assert_eq!(list[0].session_id, "n");
    }

    #[test]
    fn a_chat_deleted_for_good_leaves_by_its_id_alone() {
        let mut list = vec![chat("a", 30, false), chat("b", 20, false)];
        apply_chat_change(&mut list, &json!({"type":"chats.changed","change":"purged","chatId":"a"}), "personal");
        assert_eq!(list.iter().map(|c| c.id.as_str()).collect::<Vec<_>>(), vec!["b"]);
    }
}
