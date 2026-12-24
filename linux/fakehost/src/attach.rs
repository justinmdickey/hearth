//! The pretend server's files on a message, as in hearth-server's `hearth-attachments-api.ts`: a file is
//! announced, comes in parts, and a message names its id. What came before a break is kept.

use axum::body::Bytes;
use axum::extract::{Path, Query, State};
use axum::http::{header, HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde_json::{json, Value};

use super::{refuse, AppState, FakeHost, Inner};

/// The most one file may be, and how many go on one message, in this pretend server.
pub const MAX_BYTES: usize = 3_000_000;
pub const PER_MESSAGE: usize = 3;

struct Doc {
    id: String,
    upload: String,
    profile: String,
    name: String,
    size: usize,
    bytes: Vec<u8>,
    /// The chat whose message has it.
    chat: Option<String>,
}

#[derive(Default)]
pub(crate) struct Attachments {
    docs: Vec<Doc>,
    made: usize,
    /// The next parts of which only half is kept before the connection breaks.
    breaks: u32,
    /// Parts are taken and not counted, as a server that is stuck.
    stuck: bool,
    stuck_once: std::collections::HashSet<String>,
    /// A server from before files on a message.
    pub(crate) off: bool,
    /// Why files do not work in any chat.
    no_files: Option<String>,
    parts: usize,
    deleted: Vec<String>,
}

fn kind(name: &str) -> &'static str {
    match name.rsplit('.').next().unwrap_or("") {
        "png" => "image/png",
        "pdf" => "application/pdf",
        "csv" => "text/csv",
        "txt" => "text/plain",
        _ => "application/octet-stream",
    }
}

impl Doc {
    fn sent(&self) -> Value {
        json!({"id": self.id, "name": self.name, "size": self.size, "type": kind(&self.name)})
    }
    fn wire(&self) -> Value {
        let mut v = self.sent();
        v["received"] = json!(self.bytes.len());
        v["status"] = json!(if self.chat.is_some() {
            "sent"
        } else if self.bytes.len() == self.size {
            "ready"
        } else {
            "uploading"
        });
        v["chatId"] = json!(self.chat);
        v
    }
}

fn no(status: u16, mut body: Value, message: &str) -> Response {
    body["message"] = json!(message);
    (StatusCode::from_u16(status).unwrap_or(StatusCode::BAD_REQUEST), Json(body)).into_response()
}

type Ask = Query<std::collections::HashMap<String, String>>;

pub(crate) async fn start(State((st, _)): State<AppState>, headers: HeaderMap, Query(q): Ask, Json(b): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    let a = &mut g.attachments;
    let (Some(profile), Some(upload), Some(name), Some(size)) = (q.get("profile"), b["uploadId"].as_str(), b["name"].as_str(), b["size"].as_u64()) else { return no(400, json!({"error": "bad_request"}), "Not a file") };
    if upload.len() < 8 || upload.len() > 100 {
        return no(400, json!({"error": "bad_request"}), "Bad upload id");
    }
    if let Some(d) = a.docs.iter().find(|d| d.upload == upload && d.profile == *profile) {
        if d.name != name || d.size != size as usize {
            return no(409, json!({"error": "conflict", "reason": "upload_id_used"}), "That upload id was used for another file");
        }
        return Json(json!({"attachment": d.wire()})).into_response();
    }
    if size as usize > MAX_BYTES {
        return no(413, json!({"error": "too_large"}), "That file is too large");
    }
    // Never one that a deleted file had.
    a.made += 1;
    let doc = Doc { id: format!("att_{}", a.made), upload: upload.to_owned(), profile: profile.clone(), name: name.to_owned(), size: size as usize, bytes: Vec::new(), chat: None };
    let wire = doc.wire();
    a.docs.push(doc);
    Json(json!({"attachment": wire})).into_response()
}

pub(crate) async fn part(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>, Query(q): Ask, body: Bytes) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    // For walks that drive the real window: a name says how its upload goes.
    let named = |word: &str| st.lock().unwrap().attachments.docs.iter().any(|d| d.id == id && d.name.contains(word));
    if named("slow") {
        tokio::time::sleep(std::time::Duration::from_millis(1500)).await;
    }
    let sticks = named("stuck");
    let mut g = st.lock().unwrap();
    let a = &mut g.attachments;
    a.parts += 1;
    // Tried again, it goes.
    let stuck = a.stuck || (sticks && a.stuck_once.insert(id.clone()));
    let breaks = a.breaks > 0;
    let Some(d) = a.docs.iter_mut().find(|d| d.id == id && q.get("profile") == Some(&d.profile)) else { return no(404, json!({"error": "not_found"}), "No such file") };
    if q.get("offset").and_then(|o| o.parse().ok()) != Some(d.bytes.len()) {
        return no(409, json!({"error": "conflict", "reason": "offset", "received": d.bytes.len()}), "Go on from what arrived");
    }
    if stuck {
        return Json(json!({"attachment": d.wire()})).into_response();
    }
    if breaks {
        d.bytes.extend_from_slice(&body[..body.len() / 2]);
        a.breaks -= 1;
        return no(503, json!({"error": "unavailable"}), "The server is busy. Try again.");
    }
    d.bytes.extend_from_slice(&body);
    if d.bytes.len() > d.size {
        d.bytes.truncate(d.size);
    }
    Json(json!({"attachment": d.wire()})).into_response()
}

pub(crate) async fn remove(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    if g.attachments.docs.iter().any(|d| d.id == id && d.chat.is_some()) {
        return no(409, json!({"error": "conflict", "reason": "sent"}), "It was sent already");
    }
    g.attachments.docs.retain(|d| d.id != id);
    g.attachments.deleted.push(id);
    Json(json!({"ok": true})).into_response()
}

pub(crate) async fn file(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>, Query(q): Ask) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    let Some(d) = g.attachments.docs.iter().find(|d| d.id == id && q.get("profile") == Some(&d.profile)) else { return no(404, json!({"error": "not_found"}), "No such file") };
    ([(header::CONTENT_TYPE, "application/octet-stream"), (header::CONTENT_DISPOSITION, "attachment")], d.bytes.clone()).into_response()
}

pub(crate) async fn can(State((st, _)): State<AppState>, headers: HeaderMap, Path(_): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    let files = match &g.attachments.no_files {
        Some(why) => json!({"ok": false, "reason": why}),
        None => json!({"ok": true, "pdf": true}),
    };
    let again = match &g.again.never {
        Some(why) => json!({"ok": false, "reason": why}),
        None => json!({"ok": true, "reason": null}),
    };
    Json(json!({"files": files, "again": again, "sideQuestions": {"ok": true, "reason": null}})).into_response()
}

/// The files a message names, as the message keeps them; or why it cannot go.
pub(crate) fn take(g: &mut Inner, chat: &str, ids: &[Value]) -> Result<Vec<Value>, &'static str> {
    let ids: Vec<&str> = ids.iter().filter_map(Value::as_str).collect();
    if ids.len() > PER_MESSAGE {
        return Err("Too many files on one message");
    }
    let mut out = Vec::new();
    for id in &ids {
        let Some(d) = g.attachments.docs.iter().find(|d| d.id == *id) else { return Err("A file is not on the server any more. Attach it again.") };
        if d.bytes.len() < d.size {
            return Err("A file is still uploading");
        }
        if d.chat.as_deref().is_some_and(|c| c != chat) {
            return Err("A file belongs to another chat. Attach it again.");
        }
        out.push(d.sent());
    }
    for d in g.attachments.docs.iter_mut().filter(|d| ids.contains(&d.id.as_str())) {
        d.chat = Some(chat.to_owned());
    }
    Ok(out)
}

impl FakeHost {
    /// Half of each of the next `n` parts arrives, then the server has a problem.
    pub fn break_next_parts(&self, n: u32) {
        self.inner.lock().unwrap().attachments.breaks = n;
    }

    /// Parts are answered but nothing of them is kept.
    pub fn stick_parts(&self, on: bool) {
        self.inner.lock().unwrap().attachments.stuck = on;
    }

    /// A server that cannot take files, as before 1.35.
    pub fn without_files(&self) {
        self.inner.lock().unwrap().attachments.off = true;
    }

    /// No chat takes files, for this reason.
    pub fn no_files_because(&self, why: &str) {
        self.inner.lock().unwrap().attachments.no_files = Some(why.to_owned());
    }

    /// The server lost everything that was uploaded and not sent (it does so after a day).
    pub fn forget_uploads(&self) {
        self.inner.lock().unwrap().attachments.docs.retain(|d| d.chat.is_some());
    }

    /// Each file it holds: name, what arrived, and the chat it was sent in.
    pub fn uploads(&self) -> Vec<(String, Vec<u8>, Option<String>)> {
        self.inner.lock().unwrap().attachments.docs.iter().map(|d| (d.name.clone(), d.bytes.clone(), d.chat.clone())).collect()
    }

    /// How many parts came, and the ids that were taken back.
    pub fn upload_calls(&self) -> (usize, Vec<String>) {
        let g = self.inner.lock().unwrap();
        (g.attachments.parts, g.attachments.deleted.clone())
    }
}
