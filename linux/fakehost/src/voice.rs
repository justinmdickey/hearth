//! The pretend server's speech to text (hearth-server `docs/voice.md`): a list of invented models,
//! the socket that writes while one speaks, and the call that writes down a recording. It hears
//! nothing: its words come with the amount of sound.

use axum::body::Bytes;
use axum::extract::ws::{Message, WebSocket, WebSocketUpgrade};
use axum::extract::State;
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde_json::{json, Value};
use std::time::Duration;

use super::inbox::no;
use super::{refuse, AppState, FakeHost, Shared};

pub const FIRST: &str = "Move the lesson to Thursday";
pub const SECOND: &str = "and book the small room.";
pub const RECORDED: &str = "Remind Kim about the blue folder.";

/// One dictation over the socket, as it came.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Told {
    pub model: Option<String>,
    pub bytes: usize,
    /// The bytes that had come when it said `stop`.
    pub stopped_at: Option<usize>,
}

#[derive(Default)]
pub(crate) struct Voice {
    told: Vec<Told>,
    /// Model, bytes of the WAV.
    written: Vec<(String, usize)>,
    /// Refuse that many recordings, with this sentence.
    fail: (u32, String),
    /// Quill Large is busy the first time.
    was_busy: bool,
}

impl FakeHost {
    pub fn dictated(&self) -> Vec<Told> {
        self.inner.lock().unwrap().voice.told.clone()
    }

    pub fn written_down(&self) -> Vec<(String, usize)> {
        self.inner.lock().unwrap().voice.written.clone()
    }

    pub fn fail_recordings(&self, n: u32, message: &str) {
        self.inner.lock().unwrap().voice.fail = (n, message.to_owned());
    }
}

fn all() -> Value {
    let m = |id: &str, label: &str, provider: &str, live: bool| json!({"id": id, "label": label, "provider": provider, "live": live, "transcribes": !live});
    json!({
        "models": [
            m("house", "House", "This server", true),
            m("house-accurate", "House accurate", "This server", true),
            m("example:quill", "Quill", "Example", false),
            m("example:quill-large", "Quill Large", "Example", false),
            m("example:swift", "Swift", "Example", true),
            m("other:one", "Whisperer", "Other box", false),
        ],
        "unknown": [m("mystery:a", "a-1", "Mystery", false)],
        "unreachable": [],
    })
}

pub(crate) async fn list(State((st, _)): State<AppState>, headers: HeaderMap) -> Response {
    refuse(&st, &headers).unwrap_or_else(|| Json(all()).into_response())
}

/// The value of a field of the form, and the size of its file.
fn field(body: &[u8], name: &str) -> Option<Vec<u8>> {
    let find = |from: usize, what: &[u8]| body[from..].windows(what.len()).position(|w| w == what).map(|i| i + from);
    let head = find(0, format!("name=\"{name}\"").as_bytes())?;
    let start = find(head, b"\r\n\r\n")? + 4;
    let mark = &body[..find(0, b"\r\n")?];
    Some(body[start..find(start, mark)? - 2].to_vec())
}

pub(crate) async fn write_down(State((st, _)): State<AppState>, headers: HeaderMap, body: Bytes) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let (Some(model), Some(file)) = (field(&body, "model"), field(&body, "file")) else { return no(StatusCode::BAD_REQUEST, "bad_request", "A field is missing") };
    let model = String::from_utf8_lossy(&model).into_owned();
    if !file.starts_with(b"RIFF") {
        return no(StatusCode::BAD_REQUEST, "bad_request", "That is no recording");
    }
    tokio::time::sleep(Duration::from_millis(150)).await;
    let mut g = st.lock().unwrap();
    if all()["models"].as_array().unwrap().iter().all(|m| m["id"] != json!(model)) {
        return (StatusCode::BAD_REQUEST, Json(json!({"error": "bad_request", "reason": "unknown_model", "message": "That model does not exist."}))).into_response();
    }
    if model == "example:quill-large" && !std::mem::replace(&mut g.voice.was_busy, true) {
        return no(StatusCode::BAD_GATEWAY, "unavailable", "Example is busy. Try again in a minute.");
    }
    if g.voice.fail.0 > 0 {
        g.voice.fail.0 -= 1;
        let line = g.voice.fail.1.clone();
        return no(StatusCode::BAD_GATEWAY, "unavailable", &line);
    }
    g.voice.written.push((model, file.len() - 44));
    Json(json!({"text": RECORDED})).into_response()
}

pub(crate) async fn socket(State((st, _)): State<AppState>, headers: HeaderMap, up: WebSocketUpgrade) -> Response {
    refuse(&st, &headers).unwrap_or_else(|| up.on_upgrade(move |ws| talk(ws, st)))
}

async fn say(ws: &mut WebSocket, v: Value) {
    let _ = ws.send(Message::text(v.to_string())).await;
}

async fn talk(mut ws: WebSocket, st: Shared) {
    let Some(Ok(Message::Text(t))) = ws.recv().await else { return };
    let start: Value = serde_json::from_str(&t).unwrap_or_default();
    let model = start["model"].as_str().map(str::to_owned);
    let at = {
        let mut g = st.lock().unwrap();
        g.voice.told.push(Told { model: model.clone(), ..Told::default() });
        g.voice.told.len() - 1
    };
    let kind = model.as_deref().unwrap_or("house").to_owned();
    match kind.as_str() {
        "gone" => {
            // It answers after some sound has come, which must not be lost.
            let _ = ws.recv().await;
            return say(&mut ws, json!({"type": "error", "code": "unknown_model", "message": "This server has no live speech model with that name. Choose another one.", "fallback": false})).await;
        }
        "refuses" => return say(&mut ws, json!({"type": "error", "code": "bad_request", "message": "Not today.", "fallback": false})).await,
        "cuts" => return,
        "down" => {
            say(&mut ws, json!({"type": "error", "code": "model_unavailable", "message": "House live isn't answering right now. Try again, or choose another model.", "fallback": false})).await;
            say(&mut ws, json!({"type": "done", "text": ""})).await;
            while let Some(Ok(_)) = ws.recv().await {}
            return;
        }
        "house-accurate" | "example:swift" => tokio::time::sleep(Duration::from_millis(400)).await,
        _ => {}
    }
    if model.is_some() {
        say(&mut ws, json!({"type": "ready"})).await;
    }
    let (first, second): (Vec<&str>, Vec<&str>) = (FIRST.split(' ').collect(), SECOND.split(' ').collect());
    let mut pieces = 0;
    while let Some(Ok(m)) = ws.recv().await {
        match m {
            Message::Binary(b) => {
                {
                    let mut g = st.lock().unwrap();
                    g.voice.told[at].bytes += b.len();
                }
                pieces += 1;
                if pieces <= first.len() {
                    say(&mut ws, json!({"type": "partial", "text": first[..pieces].join(" ").to_lowercase()})).await;
                } else if pieces == first.len() + 1 {
                    say(&mut ws, json!({"type": "final", "text": FIRST})).await;
                } else if pieces - first.len() - 1 <= second.len() {
                    say(&mut ws, json!({"type": "partial", "text": second[..pieces - first.len() - 1].join(" ")})).await;
                }
                match (kind.as_str(), pieces) {
                    ("breaks", 2) => return,
                    ("drops", 2) => {
                        say(&mut ws, json!({"type": "error", "code": "model_dropped", "message": "House live stopped answering. What it heard so far is kept.", "fallback": false})).await;
                        say(&mut ws, json!({"type": "done", "text": "Move the."})).await;
                    }
                    ("drops-silent", 2) => say(&mut ws, json!({"type": "error", "code": "model_dropped", "message": "House live stopped answering. What it heard so far is kept.", "fallback": false})).await,
                    ("falls-back", 2) => say(&mut ws, json!({"type": "error", "message": "Live words stopped. The rest comes at the end.", "fallback": true})).await,
                    _ => {}
                }
            }
            Message::Text(_) => {
                {
                    let mut g = st.lock().unwrap();
                    let bytes = g.voice.told[at].bytes;
                    g.voice.told[at].stopped_at = Some(bytes);
                }
                if kind == "silent" {
                    continue;
                }
                let text = match pieces {
                    0 => String::new(),
                    n if n <= first.len() => format!("{}.", first[..n].join(" ")),
                    _ => format!("{FIRST} {SECOND}"),
                };
                return say(&mut ws, json!({"type": "done", "text": text})).await;
            }
            _ => {}
        }
    }
}
