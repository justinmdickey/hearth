//! The Inbox of the pretend server (hearth-server `docs/inbox.md`): the state of each chat, the
//! list of a profile, settle, snooze, and answering an approval without its chat.

use std::collections::HashMap;

use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde_json::{json, Value};

use super::{ask_request, refuse, AppState, FakeHost, Inner};

const MINUTE: i64 = 60_000;

/// What a chat keeps for the Inbox.
#[derive(Default)]
pub(crate) struct Kept {
    failed_at: Option<i64>,
    /// When it was snoozed, and until when.
    snoozed: Option<(i64, i64)>,
    /// A run that only the Inbox knows of, since.
    runs_since: Option<i64>,
    /// The newest reminder that was not seen.
    reminder: Option<Value>,
}

pub(crate) fn iso(ms: i64) -> String {
    let (day, rest) = (ms.div_euclid(86_400_000), ms.rem_euclid(86_400_000));
    let z = day + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097);
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = yoe + era * 400 + i64::from(m <= 2);
    format!("{y:04}-{m:02}-{:02}T{:02}:{:02}:{:02}.{:03}Z", doy - (153 * mp + 2) / 5 + 1, rest / 3_600_000, rest / MINUTE % 60, rest / 1000 % 60, rest % 1000)
}

impl Inner {
    /// The `inbox` object of a chat: the first rule that matches.
    pub(crate) fn mark(&self, chat: &str) -> Value {
        let s = &self.sessions[chat];
        let mark = |state: &str, reason: Option<&str>, since: i64, until: Option<i64>| json!({"state": state, "reason": reason, "since": since, "snoozedUntil": until});
        if let Some(first) = s.pending_ui.first() {
            mark("needs_you", Some("approval"), first["askedAt"].as_i64().unwrap_or(s.updated), None)
        } else if let Some(q) = self.waits(chat).filter(|_| s.kept.snoozed.is_none()) {
            mark("needs_you", Some("question"), q["createdAt"].as_i64().unwrap_or(s.updated), None)
        } else if let Some(r) = s.kept.reminder.as_ref().filter(|_| s.kept.snoozed.is_none()) {
            mark("needs_you", Some("reminder"), r["at"].as_i64().unwrap_or(s.updated), None)
        } else if let Some(at) = s.kept.failed_at {
            mark("needs_you", Some("failed"), at, None)
        } else if let Some((at, until)) = s.kept.snoozed {
            mark("snoozed", None, at, Some(until))
        } else if s.run.is_some() || s.kept.runs_since.is_some() {
            mark("working", None, s.kept.runs_since.unwrap_or(s.updated), None)
        } else if s.unread {
            mark("unseen", None, s.updated, None)
        } else {
            json!({"state": null, "reason": null, "since": null, "snoozedUntil": null})
        }
    }

    fn inbox(&self, profile: &str) -> Value {
        let mut rows: Vec<(i64, i64, Vec<Value>)> = Vec::new();
        let mut counts = HashMap::from([("needs_you", 0), ("working", 0), ("unseen", 0), ("snoozed", 0)]);
        for id in self.order.iter().filter(|id| self.sessions[*id].profile == profile) {
            let (s, mark) = (&self.sessions[id], self.mark(id));
            let (Some(state), since) = (mark["state"].as_str(), mark["since"].as_i64().unwrap_or(0)) else { continue };
            let (rank, at) = match state {
                "needs_you" => (0, since),
                "working" => (1, -since),
                "unseen" => (2, -since),
                _ => (3, mark["snoozedUntil"].as_i64().unwrap_or(0)),
            };
            let project = s.project.as_ref().and_then(|p| Some(json!({"id": p, "name": self.projects.get(p)?.name})));
            let item = |key: String, approval: Value, n: usize| json!({"id": key, "chat": self.chat_view(id), "project": project, "approval": approval, "question": if s.pending_ui.is_empty() { self.waits(id).cloned() } else { None }, "approvalIndex": n, "approvalCount": s.pending_ui.len()});
            let items: Vec<Value> = if s.pending_ui.is_empty() {
                vec![item(id.clone(), Value::Null, 0)]
            } else {
                let approval = |r: &Value| {
                    let at = r["askedAt"].as_i64().unwrap_or(s.updated);
                    let detail = r["message"].as_str().unwrap_or("");
                    json!({"id": r["id"], "sessionId": self.wire_id(id), "tool": r["tool"], "risk": r["risk"], "summary": r["summary"], "detail": detail, "truncated": r["truncated"], "connector": r["connector"],
                        "detailLength": r["detailLength"], "createdAt": iso(at), "expiresAt": iso(at + r["timeout"].as_i64().unwrap_or(300_000)), "expiresInMs": 300_000})
                };
                s.pending_ui.iter().enumerate().map(|(i, r)| item(format!("{id}:{}", r["id"].as_str().unwrap_or("")), approval(r), i + 1)).collect()
            };
            *counts.get_mut(state).unwrap() += items.len();
            rows.push((rank, at, items));
        }
        rows.sort_by_key(|r| (r.0, r.1));
        json!({"at": self.clock, "items": rows.into_iter().flat_map(|r| r.2).collect::<Vec<_>>(), "counts": counts, "more": false})
    }

    pub(crate) fn inbox_changed(&self, profile: &str) {
        if !self.no_inbox {
            self.push_all(json!({"v": 1, "type": "inbox.changed", "profile": profile, "counts": self.inbox(profile)["counts"]}));
        }
    }

    /// Something new in a snoozed chat ends its snooze.
    pub(crate) fn wake_up(&mut self, chat: &str) {
        if let Some(s) = self.sessions.get_mut(chat) {
            s.kept.snoozed = None;
        }
    }

    pub(crate) fn reminder(&self, chat: &str) -> Value {
        self.sessions[chat].kept.reminder.clone().unwrap_or(Value::Null)
    }

    /// A reminder comes into the chat "Reminders", which is made for the first one.
    pub(crate) fn remind(&mut self, text: &str, late_by: i64) {
        const CHAT: &str = "chat-reminders";
        if !self.sessions.contains_key(CHAT) {
            self.sessions.insert(CHAT.to_owned(), super::Sess { title: "Reminders".to_owned(), profile: "personal".to_owned(), status: "idle".to_owned(), ..Default::default() });
            self.order.push(CHAT.to_owned());
        }
        self.add_entry(CHAT, "assistant", text, Some("stop"));
        let at = self.tick();
        let s = self.sessions.get_mut(CHAT).unwrap();
        s.unread = true;
        s.kept = Kept { reminder: Some(json!({"text": text, "at": at, "due": at - late_by, "late": late_by > 0})), ..Kept::default() };
        self.moved(CHAT, "updated");
    }

    pub(crate) fn moved(&mut self, chat: &str, change: &str) {
        let view = self.chat_view(chat);
        self.push_all(json!({"v": 1, "type": "chats.changed", "change": change, "chat": view}));
        let profile = self.sessions[chat].profile.clone();
        self.inbox_changed(&profile);
    }

    /// One of everything, for the pictures and the tests.
    pub(crate) fn fill_inbox(&mut self) {
        let long = "set -e\ncd garden-planner\nfor bed in beds/*.json; do\n  jq '.width = 120' \"$bed\" > tmp.json\n  mv tmp.json \"$bed\"\ndone\ngit add beds\ngit commit -m \"Beds are 120 wide\"\ngit push";
        for (chat, id, summary, text) in [
            ("chat-beds", "inb-1", "change every bed and push", long),
            ("chat-beds", "inb-2", "delete the old layout", "rm -r layout/old"),
            ("chat-units", "inb-3", "install a package", "cargo add rust_decimal"),
            ("chat-work", "inb-4", "send the plan", "scp plan.pdf printer:"),
        ] {
            self.clock += MINUTE;
            let req = json!({"type": "extension_ui_request", "id": id, "method": "confirm", "title": "Hearth wants to: run a command", "message": text, "summary": summary,
                "timeout": 300_000, "truncated": false, "detailLength": text.encode_utf16().count(), "tool": "shell", "risk": "high"});
            ask_request(self, chat, req);
        }
        let now = self.clock;
        let kept = |g: &mut Inner, chat: &str, kept: Kept| g.sessions.get_mut(chat).unwrap().kept = kept;
        kept(self, "chat-week", Kept { failed_at: Some(now - 9 * MINUTE), ..Kept::default() });
        kept(self, "chat-shopping", Kept { runs_since: Some(now - 12 * MINUTE), ..Kept::default() });
        kept(self, "chat-bike", Kept { snoozed: Some((now, now + 20 * 60 * MINUTE)), ..Kept::default() });
        self.sessions.get_mut("chat-sourdough").unwrap().unread = true;
        for chat in ["chat-week", "chat-shopping", "chat-bike", "chat-sourdough"] {
            self.moved(chat, "updated");
        }
    }

    /// Two tools of a connector ask: one that may be always allowed, and one that deletes.
    pub(crate) fn connector_asks(&mut self) {
        for (id, tool, risk, can) in [("inb-5", "send_message", "connector", true), ("inb-6", "delete_message", "connector_destructive", false)] {
            self.clock += MINUTE;
            let text = format!("Connector: Example Mail\nTool: {tool}\n\n{{\n  \"to\": \"the garden club\"\n}}");
            let req = json!({"type": "extension_ui_request", "id": id, "method": "confirm", "title": format!("Hearth wants to: use Example Mail: {tool}"), "message": text, "summary": format!("use Example Mail: {tool}"),
                "timeout": 300_000, "truncated": false, "detailLength": text.len(), "tool": tool, "risk": risk, "connector": {"id": "Example_Mail", "name": "Example Mail", "tool": tool, "canAlwaysAllow": can}});
            ask_request(self, "chat-units", req);
        }
        self.fail_always = true;
    }

    /// Every question is past its time, and the server has not dropped it yet.
    pub(crate) fn run_out(&mut self) {
        for s in self.sessions.values_mut() {
            s.pending_ui.iter_mut().for_each(|r| r["timeout"] = json!(1));
        }
        self.inbox_changed("personal");
    }

    /// Nothing waits any more.
    pub(crate) fn empty_inbox(&mut self) {
        for chat in self.order.clone() {
            let s = self.sessions.get_mut(&chat).unwrap();
            let asked = !s.pending_ui.is_empty();
            (s.kept, s.unread) = (Kept::default(), false);
            s.pending_ui.clear();
            if asked {
                self.push(&chat, json!({"v": 1, "type": "pending_ui", "sessionId": chat, "pending": [], "reason": "answered"}));
                self.status(&chat, "idle");
            }
            self.moved(&chat, "updated");
        }
    }
}

impl FakeHost {
    /// A server from before the Inbox.
    pub fn remind(&self, text: &str, late_by: i64) {
        self.inner.lock().unwrap().remind(text, late_by);
    }

    pub fn set_no_inbox(&self) {
        self.inner.lock().unwrap().no_inbox = true;
    }

    pub fn fill_inbox(&self) {
        self.inner.lock().unwrap().fill_inbox();
    }

    /// The last settles and snoozes: the chat and until when (`None`: settled; `Some(0)`: woken).
    pub fn put_away(&self) -> Vec<(String, Option<i64>)> {
        self.inner.lock().unwrap().put_away.clone()
    }

    pub fn connector_asks(&self) {
        self.inner.lock().unwrap().connector_asks();
    }

    /// The tools that run without a question: profile, connector, tool.
    pub fn always(&self) -> Vec<(String, String, String)> {
        self.inner.lock().unwrap().always.clone()
    }

    /// The next `n` settles and snoozes fail.
    pub fn fail_put_away(&self, n: u32) {
        self.inner.lock().unwrap().fail_put_away = n;
    }
}

pub(crate) fn no(status: StatusCode, code: &str, message: &str) -> Response {
    (status, Json(json!({"error": code, "message": message}))).into_response()
}

pub(crate) async fn list(State((st, _)): State<AppState>, headers: HeaderMap, Query(q): Query<HashMap<String, String>>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    match q.get("profile").filter(|p| !p.is_empty()) {
        _ if g.no_inbox => no(StatusCode::NOT_FOUND, "not_found", "No such call"),
        Some(p) => Json(g.inbox(p)).into_response(),
        None => no(StatusCode::BAD_REQUEST, "bad_request", "profile is needed"),
    }
}

pub(crate) async fn settle(state: State<AppState>, headers: HeaderMap, chat: Path<String>, q: Query<HashMap<String, String>>, Json(body): Json<Value>) -> Response {
    if body != json!({}) {
        return no(StatusCode::BAD_REQUEST, "bad_request", "settle takes no fields");
    }
    put_away(state, headers, chat, q, None)
}

pub(crate) async fn snooze(state: State<AppState>, headers: HeaderMap, chat: Path<String>, q: Query<HashMap<String, String>>, Json(body): Json<Value>) -> Response {
    let until = body.get("until").cloned().unwrap_or(json!("missing"));
    if !until.is_null() && !until.is_i64() {
        return no(StatusCode::BAD_REQUEST, "bad_request", "until is a time in ms or null");
    }
    put_away(state, headers, chat, q, Some(until.as_i64().unwrap_or(0)))
}

fn put_away(State((st, _)): State<AppState>, headers: HeaderMap, Path(chat): Path<String>, Query(q): Query<HashMap<String, String>>, until: Option<i64>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    if g.fail_put_away > 0 {
        g.fail_put_away -= 1;
        return no(StatusCode::SERVICE_UNAVAILABLE, "unavailable", "The server is busy");
    }
    if g.sessions.get(&chat).is_none_or(|s| Some(&s.profile) != q.get("profile")) {
        return no(StatusCode::NOT_FOUND, "not_found", "No such chat");
    }
    let mark = g.mark(&chat);
    if mark["reason"] == "approval" || (until.is_none() && mark["reason"] == "question") || (until.is_none() && mark["state"] == "working") {
        return no(StatusCode::CONFLICT, "busy", "The chat is busy");
    }
    let now = g.clock;
    let s = g.sessions.get_mut(&chat).unwrap();
    match until {
        None => {
            s.kept = Kept::default();
            s.unread = false;
        }
        Some(0) => s.kept.snoozed = None,
        Some(until) => s.kept = Kept { snoozed: Some((now, until)), reminder: s.kept.reminder.take(), ..Kept::default() },
    }
    g.put_away.push((chat.clone(), until));
    g.moved(&chat, if until.is_none() { "read" } else { "updated" });
    Json(json!({"chat": g.chat_view(&chat)})).into_response()
}

/// Answers an approval by its id alone.
pub(crate) async fn answer(State((st, wake)): State<AppState>, headers: HeaderMap, Path(id): Path<String>, Json(body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let Some(yes) = body["decision"].as_str().filter(|d| ["allow", "deny"].contains(d)).map(|d| d == "allow") else {
        return no(StatusCode::BAD_REQUEST, "bad_request", "decision is allow or deny");
    };
    let mut g = st.lock().unwrap();
    let Some(chat) = g.order.iter().find(|c| g.sessions[*c].pending_ui.iter().any(|r| r["id"] == json!(id))).cloned() else {
        return no(StatusCode::NOT_FOUND, "not_found", "That is answered already");
    };
    let s = g.sessions.get_mut(&chat).unwrap();
    s.pending_ui.retain(|r| r["id"] != json!(id));
    let (pending, running) = (s.pending_ui.clone(), s.run.is_some());
    g.answers.push((id.clone(), json!({"id": id, "confirmed": yes})));
    g.push(&chat, json!({"v": 1, "type": "pending_ui", "sessionId": chat, "pending": pending, "changedId": id, "reason": "answered"}));
    g.status(
        &chat,
        if !pending.is_empty() {
            "needs_input"
        } else if running {
            "streaming"
        } else {
            "idle"
        },
    );
    g.moved(&chat, "updated");
    wake.notify_waiters();
    Json(json!({"ok": true})).into_response()
}

/// `PUT /api/profiles/:id/connectors/:connector/always`. The first call after a question fails.
pub(crate) async fn always(State((st, _)): State<AppState>, headers: HeaderMap, Path((profile, connector)): Path<(String, String)>, Json(body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    if std::mem::take(&mut g.fail_always) {
        return no(StatusCode::SERVICE_UNAVAILABLE, "unavailable", "The server is busy");
    }
    let (Some(tool), Some(allow)) = (body["tool"].as_str(), body["allow"].as_bool()) else { return no(StatusCode::BAD_REQUEST, "bad_request", "tool and allow are needed") };
    let entry = (profile, connector, tool.to_owned());
    g.always.retain(|e| *e != entry);
    if allow {
        g.always.push(entry);
    }
    Json(json!({"connector": {}})).into_response()
}

/// `PATCH /api/chats/:id`: only "read now".
pub(crate) async fn patch_chat(State((st, _)): State<AppState>, headers: HeaderMap, Path(chat): Path<String>, Json(body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    let Some(s) = g.sessions.get_mut(&chat) else { return no(StatusCode::NOT_FOUND, "not_found", "No such chat") };
    if body["lastRead"] == json!(true) {
        s.unread = false;
        s.kept.reminder = None;
    }
    if let Some(on) = body["pinned"].as_bool() {
        s.pinned = on;
    }
    if let Some(title) = body["title"].as_str() {
        s.title = title.to_owned();
    }
    g.moved(&chat, "read");
    Json(json!({"chat": g.chat_view(&chat)})).into_response()
}
