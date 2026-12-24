//! The commands behind "/", and a chat that is shrunk.

use std::collections::HashMap;
use std::time::Duration;

use axum::extract::{Query, State};
use axum::http::HeaderMap;
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde_json::{json, Value};
use tokio::sync::mpsc;

use super::{engine_of, fail, iso, ok, refuse, AppState, FakeHost, Inner, Out, Shared};

impl FakeHost {
    /// What `/compact` was asked to keep, each time it ran (`None`: nothing special).
    pub fn compacted(&self) -> Vec<Option<String>> {
        self.inner.lock().unwrap().compacted.clone()
    }

    /// As a server from before the list of commands.
    pub fn set_no_commands(&self, on: bool) {
        self.inner.lock().unwrap().no_commands = on;
    }
}

pub(crate) async fn list(State((st, _)): State<AppState>, headers: HeaderMap, Query(q): Query<HashMap<String, String>>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    if st.lock().unwrap().no_commands {
        return axum::http::StatusCode::NOT_FOUND.into_response();
    }
    let mut all: Value = serde_json::from_str(include_str!("../../../docs/fixtures/commands-claude.json")).unwrap();
    let durable = {
        let g = st.lock().unwrap();
        engine_of(q.get("chat").and_then(|c| g.sessions.get(c)).map_or("", |s| s.model.as_str())) == "durable"
    };
    if durable {
        all["engine"] = json!("durable");
        all["commands"].as_array_mut().unwrap().retain(|c| c["source"] == "hearth" && c["name"] != "effort");
        // Late, so that an answer from before a change of the engine comes after the new one's.
        tokio::time::sleep(std::time::Duration::from_millis(900)).await;
    }
    Json(all).into_response()
}

/// `compact`: refused for a chat with nothing in it, and when what to keep says "fail".
pub(crate) fn compact(g: &mut Inner, st: &Shared, tx: &mpsc::UnboundedSender<Out>, id: &Value, sid: &str, c: &Value) {
    let keep = c["customInstructions"].as_str().map(str::to_owned);
    let answer = |ok: bool, more: Value| {
        let mut r = json!({"id": c["id"], "type": "response", "command": "compact", "success": ok});
        r.as_object_mut().unwrap().extend(more.as_object().cloned().unwrap_or_default());
        json!({ "response": r })
    };
    if c["customInstructions"] == json!("") {
        return fail(tx, id, "bad_request", "Empty instructions");
    }
    if g.sessions[sid].entries.is_empty() {
        return ok(tx, id, answer(false, json!({"error": "Nothing to compact yet"})));
    }
    g.compacted.push(keep.clone());
    g.event(sid, json!({"type": "compaction_start", "reason": "manual"}));
    let done = if keep.as_deref().is_some_and(|k| k.contains("fail")) {
        answer(false, json!({"error": "The model did not answer"}))
    } else {
        let summary = "The person bakes on weekends. The dough rises overnight in a cool kitchen.";
        answer(true, json!({"data": {"summary": summary, "firstKeptEntryId": "", "tokensBefore": 48_210}}))
    };
    let (st, tx, id, sid) = (st.clone(), tx.clone(), id.clone(), sid.to_owned());
    tokio::spawn(async move {
        tokio::time::sleep(Duration::from_millis(600)).await;
        let mut g = st.lock().unwrap();
        if let Some(data) = done.pointer("/response/data") {
            let ts = g.tick();
            let s = g.sessions.get_mut(&sid).unwrap();
            let entry = json!({"type": "compaction", "id": format!("{sid}-e{}", s.entries.len() + 1), "timestamp": iso(ts), "summary": data["summary"], "tokensBefore": data["tokensBefore"]});
            s.entries.push(entry.clone());
            g.event(&sid, json!({"type": "entry_appended", "entry": entry}));
        }
        g.event(&sid, json!({"type": "compaction_end", "reason": "manual", "result": null, "aborted": false}));
        ok(&tx, &id, done);
    });
}
