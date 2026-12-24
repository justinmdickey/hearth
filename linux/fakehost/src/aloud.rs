//! A pretend address that speaks (`/v1/…`, as OpenAI's does). It wants a key of its own. Its
//! sound is a quiet tone.

use axum::extract::{Query, State};
use axum::http::{header, HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::time::Duration;

use super::{AppState, FakeHost};

pub const VOICE_KEY: &str = "voice-key-for-tests";

/// One piece that was to be spoken.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Said {
    pub model: String,
    pub voice: String,
    pub text: String,
}

#[derive(Default)]
pub(crate) struct Aloud {
    said: Vec<Said>,
    /// Every key that came.
    keys: Vec<String>,
    /// It has no list of models or voices.
    silent: bool,
    /// The piece with this number, and all after it, fail.
    fail_from: Option<usize>,
    /// It sends something that is no WAV.
    mp3: bool,
}

impl FakeHost {
    pub fn spoken(&self) -> Vec<Said> {
        self.inner.lock().unwrap().aloud.said.clone()
    }

    pub fn voice_keys(&self) -> Vec<String> {
        self.inner.lock().unwrap().aloud.keys.clone()
    }

    pub fn voice_has_no_lists(&self) {
        self.inner.lock().unwrap().aloud.silent = true;
    }

    pub fn voice_fails_from(&self, piece: usize) {
        self.inner.lock().unwrap().aloud.fail_from = Some(piece);
    }

    pub fn voice_sends_mp3(&self) {
        self.inner.lock().unwrap().aloud.mp3 = true;
    }
}

fn refuse(st: &AppState, headers: &HeaderMap, list: bool) -> Option<Response> {
    let key = headers.get(header::AUTHORIZATION).and_then(|v| v.to_str().ok()).and_then(|v| v.strip_prefix("Bearer ")).unwrap_or("").to_owned();
    let good = key == VOICE_KEY;
    let mut g = st.0.lock().unwrap();
    g.aloud.keys.push(key);
    match (good, list && g.aloud.silent) {
        (false, _) => Some(StatusCode::UNAUTHORIZED.into_response()),
        (true, true) => Some(StatusCode::NOT_FOUND.into_response()),
        _ => None,
    }
}

pub(crate) async fn models(State(st): State<AppState>, headers: HeaderMap) -> Response {
    refuse(&st, &headers, true).unwrap_or_else(|| Json(json!({"data": [{"id": "kokoro"}, {"id": "chatterbox"}, {"id": "whisper-1"}]})).into_response())
}

pub(crate) async fn voices(State(st): State<AppState>, headers: HeaderMap, Query(q): Query<HashMap<String, String>>) -> Response {
    let list = if q.get("model").map(String::as_str) == Some("chatterbox") { json!(["Clay"]) } else { json!(["Ada", "Bea"]) };
    refuse(&st, &headers, true).unwrap_or_else(|| Json(json!({"voices": list})).into_response())
}

pub(crate) async fn speech(State(st): State<AppState>, headers: HeaderMap, Json(body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers, false) {
        return r;
    }
    let text = |k: &str| body[k].as_str().unwrap_or("").to_owned();
    let (n, mp3) = {
        let mut g = st.0.lock().unwrap();
        g.aloud.said.push(Said { model: text("model"), voice: text("voice"), text: text("input") });
        (g.aloud.said.len(), g.aloud.mp3)
    };
    tokio::time::sleep(Duration::from_millis(30)).await;
    if st.0.lock().unwrap().aloud.fail_from.is_some_and(|f| n >= f) {
        return StatusCode::INTERNAL_SERVER_ERROR.into_response();
    }
    if mp3 || body["response_format"] != "wav" {
        return ([(header::CONTENT_TYPE, "audio/mpeg")], b"ID3\x04 no sound".to_vec()).into_response();
    }
    // As long as the words take: 20 ms for each character.
    let samples = 480 * text("input").chars().count();
    let mut wav = b"RIFF\xff\xff\xff\xffWAVEfmt \x10\0\0\0\x01\0\x01\0".to_vec();
    wav.extend(24_000u32.to_le_bytes());
    wav.extend(48_000u32.to_le_bytes());
    wav.extend(b"\x02\0\x10\0data\xff\xff\xff\xff");
    wav.extend((0..samples).map(|i| (((i as f64) * 0.1).sin() * 1_000.0) as i16).flat_map(i16::to_le_bytes));
    ([(header::CONTENT_TYPE, "audio/wav")], wav).into_response()
}
