//! The pretend server's `src/again/` and `src/side/`: going back to a message, and questions on
//! the side of a chat.

use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::time::Duration;

use super::{begin_turn, refuse, AppState, FakeHost, Inner, Sess};

#[derive(Default)]
pub(crate) struct Again {
    /// No chat can go back, for this reason.
    pub(crate) never: Option<String>,
    /// Request ids that went: the same one again is sent once.
    seen: Vec<String>,
    /// What came: message id, request id, words.
    calls: Vec<(String, String, Option<String>)>,
    /// The next calls are done, and their answer is lost.
    lose: u32,
    sides: Vec<Value>,
    /// The side question each request made.
    pub(crate) made: std::collections::HashMap<String, String>,
    /// What was asked on the side, with its request id.
    asked: Vec<(String, String)>,
}

type Ask = Query<HashMap<String, String>>;

fn no(status: u16, reason: &str, message: &str) -> Response {
    (StatusCode::from_u16(status).unwrap_or(StatusCode::BAD_REQUEST), Json(json!({"error": "conflict", "reason": reason, "message": message}))).into_response()
}

fn words(entry: &Value) -> String {
    entry["message"]["content"].as_array().into_iter().flatten().filter_map(|p| p["text"].as_str()).collect()
}

/// The entries that count now, as an app reads them.
fn standing(s: &Sess) -> Vec<Value> {
    let mut out: Vec<Value> = Vec::new();
    for e in &s.entries {
        if e["customType"] == "hearth-rewind" {
            if let Some(at) = out.iter().position(|x| x["id"] == e["data"]["from"]) {
                out.truncate(at);
            }
        } else {
            out.push(e.clone());
        }
    }
    out
}

/// Status, code and words.
type Refusal = (u16, &'static str, &'static str);

/// The message, what came after it, and which version it is; or why not.
fn look(g: &Inner, chat: &str, message: Option<&str>) -> Result<(Value, Vec<Value>, i64), Refusal> {
    let Some(s) = g.sessions.get(chat) else { return Err((404, "not_found", "No such chat")) };
    let all = standing(s);
    let is_user = |e: &Value| e["message"]["role"] == "user";
    let at = match message {
        Some(id) => all.iter().position(|e| e["id"] == id && is_user(e)),
        None => all.iter().rposition(is_user),
    };
    let Some(at) = at else {
        let old = message.is_some_and(|id| s.entries.iter().any(|e| e["id"] == id));
        return Err(if old { (409, "old_version", "A newer version of this message is in the chat") } else { (404, "not_found", "No such message") });
    };
    if s.run.is_some() {
        return Err((409, "busy", "Stop the chat first"));
    }
    if all[at]["message"]["automation"].is_string() {
        return Err((409, "automation", "An automation wrote this"));
    }
    let i = s.entries.iter().position(|e| e["id"] == all[at]["id"]).unwrap_or(0);
    let before = i.checked_sub(1).map(|n| &s.entries[n]).filter(|e| e["customType"] == "hearth-rewind");
    let version = before.and_then(|e| e["data"]["version"].as_i64()).unwrap_or(1);
    Ok((all[at].clone(), all[at + 1..].to_vec(), version))
}

fn changed(after: &[Value]) -> bool {
    after.iter().flat_map(|e| e["message"]["content"].as_array().cloned().unwrap_or_default()).any(|p| p["type"] == "toolCall" && !matches!(p["name"].as_str(), Some("read" | "grep" | "find" | "ls" | "web_search")))
}

pub(crate) async fn ask(State((st, _)): State<AppState>, headers: HeaderMap, Path(chat): Path<String>, Query(q): Ask) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    if let Some(why) = &g.again.never {
        return Json(json!({"ok": false, "reason": "not_available", "message": why})).into_response();
    }
    match look(&g, &chat, q.get("message").map(String::as_str)) {
        Err((404, reason, message)) => no(404, reason, message),
        Err((_, reason, message)) => Json(json!({"ok": false, "reason": reason, "message": message})).into_response(),
        Ok((m, after, version)) => Json(json!({"ok": true, "reason": null, "message": null, "messageId": m["id"], "version": version + 1, "text": words(&m),
            "replaces": {"messages": 1, "answers": 1}, "mayHaveChanged": changed(&after), "tools": []}))
        .into_response(),
    }
}

pub(crate) async fn again(State((st, wake)): State<AppState>, headers: HeaderMap, Path(chat): Path<String>, Json(b): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    let (Some(message), Some(request)) = (b["messageId"].as_str(), b["requestId"].as_str()) else { return no(400, "bad_request", "What to send again?") };
    let text = b["text"].as_str().map(str::to_owned);
    g.again.calls.push((message.to_owned(), request.to_owned(), text.clone()));
    if g.again.seen.iter().any(|r| r == request) {
        return Json(json!({"sent": true, "again": true})).into_response();
    }
    let (old, after, version) = match look(&g, &chat, Some(message)) {
        Ok(x) => x,
        Err((status, reason, message)) => return no(status, reason, message),
    };
    g.again.seen.push(request.to_owned());
    let s = g.sessions.get_mut(&chat).unwrap();
    let marker = json!({"type": "custom", "customType": "hearth-rewind", "id": format!("{chat}-m{}", s.entries.len() + 1), "data": {"from": message, "version": version + 1, "retry": text.is_none()}});
    s.entries.push(marker.clone());
    g.event(&chat, json!({"type": "entry_appended", "entry": marker}));
    let images: Vec<Value> = old["message"]["content"].as_array().into_iter().flatten().filter(|p| p["type"] == "image").cloned().collect();
    let files = old["message"]["attachments"].as_array().cloned().unwrap_or_default();
    begin_turn(&mut g, &st, &wake, &chat, &text.unwrap_or_else(|| words(&old)), images, files);
    if g.again.lose > 0 {
        g.again.lose -= 1;
        // Done, and nobody hears it: the connection ends with this task.
        drop(g);
        panic!("the answer is lost on purpose");
    }
    Json(json!({"sent": true, "again": false, "version": version + 1, "mayHaveChanged": changed(&after), "tools": []})).into_response()
}

// ---- on the side ----

fn tell(g: &Inner, q: &Value, status: &str) {
    let profile = q["chatId"].as_str().and_then(|c| g.sessions.get(c)).map_or("", |s| &s.profile);
    g.push_all(json!({"v": 1, "type": "side.changed", "profile": profile, "chatId": q["chatId"], "id": q["id"], "status": status}));
}

pub(crate) async fn side_ask(State((st, _)): State<AppState>, headers: HeaderMap, Path(chat): Path<String>, Json(b): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let (Some(text), Some(request)) = (b["text"].as_str().map(str::to_owned), b["requestId"].as_str().map(str::to_owned)) else { return no(400, "bad_request", "What is the question?") };
    let (q, wait) = {
        let mut g = st.lock().unwrap();
        if !g.sessions.contains_key(&chat) {
            return no(404, "not_found", "No such chat");
        }
        g.again.asked.push((text.clone(), request.clone()));
        if let Some(q) = g.again.made.get(&request).and_then(|id| g.again.sides.iter().find(|q| q["id"] == *id)) {
            return Json(json!({"sideQuestion": q, "again": true})).into_response();
        }
        if g.again.sides.iter().any(|q| q["chatId"] == *chat && q["status"] == "running") {
            return no(409, "busy", "One question at a time. Wait for the answer.");
        }
        let at = g.tick();
        let q = json!({"id": format!("side_{}", g.again.sides.len() + 1), "chatId": chat, "question": text, "status": "running", "answer": "", "cut": false, "error": null, "at": at, "doneAt": null, "becameChat": null});
        g.again.made.insert(request, q["id"].as_str().unwrap_or("").to_owned());
        g.again.sides.push(q.clone());
        tell(&g, &q, "running");
        (q, Duration::from_millis(g.chunk_ms * 40))
    };
    let later = q["id"].clone();
    let shared = st.clone();
    tokio::spawn(async move {
        tokio::time::sleep(wait).await;
        let mut g = shared.lock().unwrap();
        let at = g.tick();
        let Some(q) = g.again.sides.iter_mut().find(|q| q["id"] == later && q["status"] == "running") else { return };
        let asked = q["question"].as_str().unwrap_or("").to_owned();
        q["doneAt"] = json!(at);
        if asked.contains("fail") {
            q["status"] = json!("failed");
            q["error"] = json!("The model is not signed in");
        } else {
            q["status"] = json!("done");
            q["answer"] = json!(format!("Asked aside: *{asked}*\n\n- It stays out of the chat.\n- The chat goes on meanwhile.\n\n| Day | Plan |\n|---|---|\n| Mon | Errands |\n| Tue | Free |"));
            q["cut"] = json!(asked.contains("long"));
        }
        let q = q.clone();
        tell(&g, &q, q["status"].as_str().unwrap_or(""));
    });
    (StatusCode::ACCEPTED, Json(json!({"sideQuestion": q, "again": false}))).into_response()
}

pub(crate) async fn side_list(State((st, _)): State<AppState>, headers: HeaderMap, Path(chat): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    let all: Vec<&Value> = g.again.sides.iter().rev().filter(|q| q["chatId"] == *chat).collect();
    Json(json!({"sideQuestions": all})).into_response()
}

pub(crate) async fn side_one(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    let one = g.again.sides.iter().find(|q| q["id"] == *id);
    one.map_or_else(|| no(404, "not_found", "No such question"), |q| Json(json!({"sideQuestion": q})).into_response())
}

pub(crate) async fn side_drop(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    let Some(i) = g.again.sides.iter().position(|q| q["id"] == *id) else { return no(404, "not_found", "No such question") };
    // Its place stays, so an id is not used twice.
    let q = std::mem::replace(&mut g.again.sides[i], json!({}));
    tell(&g, &q, "discarded");
    Json(json!({"ok": true})).into_response()
}

pub(crate) async fn side_chat(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    let Some(i) = g.again.sides.iter().position(|q| q["id"] == *id) else { return no(404, "not_found", "No such question") };
    let q = g.again.sides[i].clone();
    if let Some(chat) = q["becameChat"].as_str() {
        return Json(json!({"chat": g.chat_view(chat), "again": true})).into_response();
    }
    if q["status"] != "done" {
        return no(409, "not_answered", "There is no answer yet");
    }
    let chat = format!("chat-{id}");
    let asked = q["question"].as_str().unwrap_or("").to_owned();
    let profile = g.sessions[q["chatId"].as_str().unwrap_or("")].profile.clone();
    g.sessions.insert(chat.clone(), Sess { title: asked.clone(), profile, status: "idle".into(), ..Sess::default() });
    g.order.push(chat.clone());
    g.add_entry(&chat, "assistant", &format!("**{asked}**\n\n{}", q["answer"].as_str().unwrap_or("")), Some("stop"));
    g.again.sides[i]["becameChat"] = json!(chat);
    let view = g.chat_told(&chat, "created");
    (StatusCode::CREATED, Json(json!({"chat": view, "session": {"id": chat}, "carried": {"messages": 1, "answer": true}, "again": false}))).into_response()
}

impl FakeHost {
    /// No chat can go back to a message, for this reason.
    pub fn never_again(&self, why: &str) {
        self.inner.lock().unwrap().again.never = Some(why.to_owned());
    }

    /// The next `n` times a message is sent again, it is done but the answer is lost.
    pub fn lose_again(&self, n: u32) {
        self.inner.lock().unwrap().again.lose = n;
    }

    /// Each time a message was sent again: its id, the request's id and the words.
    pub fn again_calls(&self) -> Vec<(String, String, Option<String>)> {
        self.inner.lock().unwrap().again.calls.clone()
    }

    /// Each question on the side as it came: words and request id.
    pub fn side_calls(&self) -> Vec<(String, String)> {
        self.inner.lock().unwrap().again.asked.clone()
    }

    /// The person's messages of a chat, oldest first: the entry's id and the words.
    pub fn said(&self, chat: &str) -> Vec<(String, String)> {
        let g = self.inner.lock().unwrap();
        g.sessions[chat].entries.iter().filter(|e| e["message"]["role"] == "user").map(|e| (e["id"].as_str().unwrap_or("").to_owned(), words(e))).collect()
    }
}
