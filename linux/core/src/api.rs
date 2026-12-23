//! The REST calls. Same token as the socket, in the `Authorization` header.
//!
//! Every reply is read forgivingly: a field an older or newer server leaves out reads as empty.

use std::time::Duration;

use serde_json::{json, Value};

use crate::json::JsonExt;
use crate::server_url::ServerUrl;

/// Why a REST call failed, as one plain line can say it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ApiError {
    /// The server could not be reached.
    Unreachable,
    /// The token is not accepted.
    Unauthorized,
    /// The server answered with an error: HTTP status and its one-line message.
    Server { status: u16, message: String },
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
    /// What it was doing when the list was read: `idle`, `streaming`, `needs_input`, `error`, or empty.
    pub status: String,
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
            status: v.str_at("status").unwrap_or("").to_owned(),
            project_id: v.str_at("projectId").map(str::to_owned),
        })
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

/// One profile.
#[derive(Clone, Debug, PartialEq, Default)]
pub struct Profile {
    /// Its id (`personal`, `work`, …).
    pub id: String,
    /// Its name.
    pub name: String,
    /// The name of its icon.
    pub icon: String,
}

/// Applies a `chats.changed` push to a list held in memory: the changed chat is replaced, added
/// or (when deleted) removed, and the list stays newest first with pinned chats on top.
pub fn apply_chat_change(list: &mut Vec<ChatSummary>, push: &Value, profile: &str) {
    let Some(chat) = push.get("chat") else { return };
    let Some(summary) = ChatSummary::from_json(chat) else { return };
    list.retain(|c| c.id != summary.id);
    let gone = push.str_at("reason") == Some("deleted") || chat.val_at("deletedAt").is_some();
    if !gone && (profile.is_empty() || summary.profile == profile) {
        list.push(summary);
    }
    list.sort_by(|a, b| b.pinned.cmp(&a.pinned).then(b.updated_at.cmp(&a.updated_at)).then(a.id.cmp(&b.id)));
}

/// The REST client for one server.
#[derive(Clone)]
pub struct Api {
    server: ServerUrl,
    token: String,
    http: reqwest::Client,
}

impl Api {
    /// A client for `server` with `token`.
    pub fn new(server: ServerUrl, token: String) -> Api {
        let http = reqwest::Client::builder()
            .connect_timeout(Duration::from_secs(10))
            .timeout(Duration::from_secs(30))
            .user_agent(concat!("hearth-desktop/", env!("CARGO_PKG_VERSION")))
            .build()
            .unwrap_or_default();
        Api { server, token, http }
    }

    async fn send(&self, request: reqwest::RequestBuilder) -> Result<Value, ApiError> {
        let response = request.bearer_auth(&self.token).send().await.map_err(|_| ApiError::Unreachable)?;
        let status = response.status().as_u16();
        let body = response.text().await.map_err(|_| ApiError::Unreachable)?;
        let json = crate::json::parse_object(&body);
        match status {
            200..=299 => json.ok_or(ApiError::NotHearth),
            401 => Err(ApiError::Unauthorized),
            _ => Err(ApiError::Server { status, message: json.and_then(|j| j.str_at("message").map(str::to_owned)).unwrap_or_default() }),
        }
    }

    async fn get(&self, path: &str, query: &[(&str, &str)]) -> Result<Value, ApiError> {
        let url = url::Url::parse_with_params(&self.server.rest(path), query).map_err(|_| ApiError::Unreachable)?;
        self.send(self.http.get(url)).await
    }

    /// Checks address and token in one call. `Ok` carries the server's `features` object.
    pub async fn check(&self) -> Result<Value, ApiError> {
        let info = self.get("/api/server-info", &[]).await?;
        if info.get("version").is_none() && info.get("features").is_none() {
            return Err(ApiError::NotHearth);
        }
        Ok(info.get("features").cloned().unwrap_or_else(|| json!({})))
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

    /// Makes an empty chat in `profile`.
    pub async fn create_chat(&self, profile: &str) -> Result<ChatSummary, ApiError> {
        let v = self.send(self.http.post(self.server.rest("/api/chats")).json(&json!({ "profile": profile }))).await?;
        v.get("chat").and_then(ChatSummary::from_json).ok_or(ApiError::NotHearth)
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
                })
            })
            .collect();
        Ok((list, v.str_at("active").unwrap_or("").to_owned()))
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
        apply_chat_change(&mut list, &json!({"type":"chats.changed","reason":"updated","chat":{"id":"b","title":"b","profile":"personal","updatedAt":40}}), "personal");
        assert_eq!(list.iter().map(|c| c.id.as_str()).collect::<Vec<_>>(), vec!["pinned", "b", "a"]);
    }

    #[test]
    fn a_deleted_chat_leaves_and_another_profiles_chat_is_not_added() {
        let mut list = vec![chat("a", 30, false), chat("b", 20, false)];
        apply_chat_change(&mut list, &json!({"reason":"deleted","chat":{"id":"a","profile":"personal"}}), "personal");
        assert_eq!(list.len(), 1);
        apply_chat_change(&mut list, &json!({"reason":"created","chat":{"id":"w","profile":"work","updatedAt":99}}), "personal");
        assert_eq!(list.iter().map(|c| c.id.as_str()).collect::<Vec<_>>(), vec!["b"]);
        apply_chat_change(&mut list, &json!({"reason":"nothing"}), "personal");
        assert_eq!(list.len(), 1);
    }
}
