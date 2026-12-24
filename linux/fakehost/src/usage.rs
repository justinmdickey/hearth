//! A chat's numbers, what the plan says about its limits, and the `/usage` panel.

use std::collections::HashMap;

use axum::extract::{Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde_json::{json, Value};

use super::{engine_of, refuse, AppState, FakeHost, Inner, MODELS};

impl FakeHost {
    /// The plan warns in a chat (`rateLimit` of the protocol), said as an event too.
    pub fn set_limit(&self, chat: &str, info: Value) {
        limit(&mut self.inner.lock().unwrap(), chat, info);
    }

    /// As a server from before the usage panel.
    pub fn set_no_panels(&self, on: bool) {
        self.inner.lock().unwrap().no_panels = on;
    }

    /// How often a chat's numbers were asked for.
    pub fn stats_asked(&self) -> usize {
        self.inner.lock().unwrap().stats_asked
    }
}

fn limit(g: &mut Inner, chat: &str, info: Value) {
    g.limits.insert(chat.to_owned(), info.clone());
    g.event(chat, json!({"type": "claude_rate_limit", "info": info, "at": now()}));
}

fn now() -> i64 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |d| d.as_millis() as i64)
}

/// The words "Near the limit" bring the warning, for walks that cannot call into the server.
/// "While I am out" has an automation run in this chat.
pub(crate) fn said(g: &mut Inner, chat: &str, text: &str) {
    if text == "Near the limit" {
        limit(g, chat, json!({"status": "allowed_warning", "rateLimitType": "seven_day", "utilization": 0.92, "resetsAt": now() / 1000 + 26 * 3600}));
    }
    if text == "While I am out" {
        let mut asked = g.add_entry(chat, "user", "Look at the garden forecast and say what to do.", None);
        asked["message"]["automation"] = json!("Morning check");
        if let Some(last) = g.sessions.get_mut(chat).and_then(|s| s.entries.last_mut()) {
            *last = asked.clone();
        }
        g.event(chat, json!({"type": "entry_appended", "entry": asked}));
        for words in ["Rain from 2 PM, up to 8 mm.", "**Cover the seedlings** before lunch, and leave the watering for today."] {
            let said = g.add_entry(chat, "assistant", words, Some("stop"));
            g.event(chat, json!({"type": "entry_appended", "entry": said}));
        }
    }
}

/// The answer to `get_session_stats`: about four tokens for each letter written, on top of what the
/// instructions and tools take. Right after a chat was shrunk nobody knows how full it is.
pub(crate) fn stats(g: &mut Inner, chat: &str) -> Value {
    g.stats_asked += 1;
    let s = &g.sessions[chat];
    let letters = |role: &str| -> usize {
        let of = |e: &&Value| e["message"]["role"] == json!(role);
        s.entries.iter().filter(of).map(|e| e["message"]["content"].to_string().len()).sum()
    };
    let (person, model) = (letters("user") * 4, letters("assistant") * 4);
    let m = MODELS.iter().find(|m| m.0 == s.model).unwrap_or(&MODELS[0]);
    let window = if engine_of(m.0) != "durable" { 1_000_000 } else { 262_144 };
    let used = 9_400 + 6_300 + person + model;
    let shrunk = s.entries.last().is_some_and(|e| e["type"] == json!("compaction"));
    let context = if shrunk {
        json!({"tokens": null, "contextWindow": window, "maxTokens": window, "percent": null, "breakdown": []})
    } else {
        let parts = json!([{"kind": "system", "tokens": 9_400}, {"kind": "tools", "tokens": 6_300}, {"kind": "summary", "tokens": 0}, {"kind": "messages", "tokens": person + model}]);
        json!({"tokens": used, "contextWindow": window, "maxTokens": window, "percent": used as f64 * 100.0 / window as f64, "breakdown": parts})
    };
    let mut out = json!({"tokens": {"input": used, "output": model, "total": used + model}, "contextUsage": context});
    if let Some(info) = g.limits.get(chat) {
        out["rateLimit"] = info.clone();
        out["rateLimit"]["at"] = json!(now());
    }
    out
}

pub(crate) async fn panel(State((st, _)): State<AppState>, headers: HeaderMap, Query(q): Query<HashMap<String, String>>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    if g.no_panels {
        return StatusCode::NOT_FOUND.into_response();
    }
    let known = q.get("chat").is_some_and(|c| g.sessions.contains_key(c)) && q.get("tz").is_some_and(|z| !z.is_empty());
    if !known {
        return (StatusCode::NOT_FOUND, Json(json!({"error": "not_found", "message": "No such panel"}))).into_response();
    }
    let all: Value = serde_json::from_str(include_str!("../../../docs/fixtures/panel-usage.json")).unwrap();
    Json(all).into_response()
}
