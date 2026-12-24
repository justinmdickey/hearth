//! The pretend server's switches (`/api/brain/access`), its connection to a pretend Home
//! Assistant (`/api/brain/ha`), and the answers to approvals (`/api/approvals/log`).

use axum::extract::State;
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde_json::{json, Map, Value};

use super::inbox::no;
use super::{refuse, AppState, FakeHost};

/// The only token the pretend Home Assistant takes.
pub const HOME_TOKEN: &str = "fake-home-token";

pub(crate) struct Controls {
    access: Map<String, Value>,
    home_url: String,
    connected: bool,
}

impl Default for Controls {
    fn default() -> Controls {
        let access = json!({ "web": true, "shell": true, "home_assistant": false, "homelab_read": false, "homelab_admin": false });
        Controls { access: access.as_object().cloned().unwrap_or_default(), home_url: String::new(), connected: false }
    }
}

impl Controls {
    fn home(&self) -> Value {
        json!({ "connected": self.connected, "url": self.home_url, "user": self.connected.then_some("Hearth"), "error": null })
    }
}

impl FakeHost {
    /// Whether the server has this switch on.
    pub fn allows(&self, key: &str) -> bool {
        self.inner.lock().unwrap().controls.access.get(key) == Some(&json!(true))
    }
}

pub(crate) async fn access(State((st, _)): State<AppState>, headers: HeaderMap) -> Response {
    refuse(&st, &headers).unwrap_or_else(|| Json(st.lock().unwrap().controls.access.clone()).into_response())
}

pub(crate) async fn set_access(State((st, _)): State<AppState>, headers: HeaderMap, Json(input): Json<Map<String, Value>>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    if let Some((key, _)) = input.iter().find(|(k, v)| !g.controls.access.contains_key(*k) || !v.is_boolean()) {
        return no(StatusCode::BAD_REQUEST, "bad_request", &format!("unknown level \"{key}\""));
    }
    g.controls.access.extend(input);
    Json(g.controls.access.clone()).into_response()
}

pub(crate) async fn home(State((st, _)): State<AppState>, headers: HeaderMap) -> Response {
    refuse(&st, &headers).unwrap_or_else(|| Json(st.lock().unwrap().controls.home()).into_response())
}

pub(crate) async fn connect_home(State((st, _)): State<AppState>, headers: HeaderMap, Json(input): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    if input["token"] != HOME_TOKEN {
        return no(StatusCode::BAD_REQUEST, "bad_request", "Home Assistant does not accept this token.");
    }
    if let Some(url) = input["url"].as_str() {
        url.clone_into(&mut g.controls.home_url);
    }
    g.controls.connected = true;
    Json(g.controls.home()).into_response()
}

pub(crate) async fn disconnect_home(State((st, _)): State<AppState>, headers: HeaderMap) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    g.controls.connected = false;
    Json(g.controls.home()).into_response()
}

pub(crate) async fn answered(State((st, _)): State<AppState>, headers: HeaderMap) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    const HOUR: i64 = 3_600_000;
    let now = st.lock().unwrap().clock;
    let entry = |id: &str, chat: &str, title: &str, what: &str, result: &str, hours: i64| json!({ "id": id, "chatId": chat, "chatTitle": title, "messageId": null, "tool": "bash", "what": what, "where": "", "risk": "write", "result": result, "by": "app", "askedAt": now - hours * HOUR, "decidedAt": null });
    let entries = [
        entry("a4", "chat-beds", "Garden beds", "sort beds.csv > beds-sorted.csv", "pending", 0),
        entry("a3", "chat-beds", "Garden beds", "mkdir -p garden/labels", "allow", 2),
        entry("a2", "chat-lens", "Camera lens research", "rm notes/old-prices.md", "deny", 26),
        entry("a1", "chat-week", "Week plan", "curl -s https://example.com/weather.json", "timeout", 24 * 6),
    ];
    Json(json!({ "entries": entries, "nextBefore": null })).into_response()
}
