//! Dictation: what the microphone hears goes to the server and comes back as words (hearth-server
//! `docs/voice.md`; the phone's `LiveStt.kt`). A model that listens live answers while one speaks;
//! any other gets the finished recording, which is kept until its text has come.
//! It never sends a message.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Duration;

use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use tokio::sync::{mpsc, watch};
use tokio::time::{sleep_until, timeout, Instant};
use tokio_tungstenite::tungstenite::client::IntoClientRequest;
use tokio_tungstenite::tungstenite::http::HeaderValue;
use tokio_tungstenite::tungstenite::{Error as WsError, Message};

use crate::api::{seg, Api, ApiError};
use crate::json::JsonExt;
use crate::recordings::{wav, Clip, Recordings};
use crate::speech::{Choice, Models};

const NO_REACH: &str = "Can’t reach the speech service";
const REFUSED: &str = "The server refused the token";
const NOT_WRITTEN: &str = "Couldn’t transcribe";
pub const NOT_HEARD: &str = "Couldn’t hear you";
const DROPPED: &str = "The connection dropped. What was heard so far is kept.";
const DROPPED_EMPTY: &str = "The connection dropped. Try again.";
const NO_LAST: &str = "The last words didn’t arrive. What was heard so far is kept.";
const NO_ANSWER: &str = "The speech service didn’t answer. Try again.";
const LIMIT: &str = "A recording can be 10 minutes long. It ended there.";
const FULL: &str = "This computer is out of space. The recording ended there.";
const NO_ROOM: &str = "This computer is out of space.";

/// Ten minutes, less a little: the server counts too.
const MOST: u64 = 16_000 * 2 * 598;
/// The server gives the provider 90 seconds.
const WAIT: Duration = Duration::from_secs(100);

/// Where the sound comes from.
pub trait Mic: Send + Sync + 'static {
    /// Hands out what it hears, 16 kHz, one channel, 16 bit, in pieces of about a tenth of a
    /// second, until `heard` says false. It has a thread of its own.
    fn listen(&self, heard: &mut dyn FnMut(&[u8]) -> bool) -> Result<(), String>;
}

/// How long things may take (shorter in tests).
#[derive(Clone, Copy, Debug)]
pub struct Waits {
    /// The words after the person stopped.
    pub last: Duration,
    /// The server's `done` after it said that the model failed.
    pub end: Duration,
}

impl Default for Waits {
    fn default() -> Waits {
        Waits { last: Duration::from_secs(60), end: Duration::from_secs(3) }
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Phase {
    #[default]
    Live,
    /// The chosen model is getting ready; what is said meanwhile is kept.
    Connecting,
    /// The words come when the person stops.
    AfterStop,
    /// The recording ended by itself, and is being written down.
    Working,
}

/// The words so far: those that stay, and the last ones, which may still change.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Heard {
    pub settled: String,
    pub partial: String,
    pub phase: Phase,
    /// The live model went down: the server writes it all down when the person stops.
    pub fallback: bool,
    pub level: f32,
    /// Something to say beside the words.
    pub note: Option<String>,
    pub error: Option<String>,
    pub done: bool,
    /// The chosen model does not exist any more; the server's own took over.
    pub gone: bool,
    /// The server does not know the model as the list said: read the list again.
    pub stale: bool,
}

/// Two pieces of text with one space between them.
pub fn join(a: &str, b: &str) -> String {
    match (a.trim(), b.trim()) {
        ("", b) => b.to_owned(),
        (a, "") => a.to_owned(),
        (a, b) => format!("{a} {b}"),
    }
}

fn error_line(code: &str, message: Option<&str>) -> String {
    if let Some(m) = message.map(str::trim).filter(|m| !m.is_empty()) {
        return m.to_owned();
    }
    match code {
        "model_unavailable" => "That speech model isn’t answering. Try again or choose another.",
        "model_dropped" => "The speech model stopped answering. What it heard so far is kept.",
        "unknown_model" => "That speech model is gone. Choose another.",
        "model_not_live" => "That speech model can’t write while you talk. Choose another.",
        "bad_request" => "The server couldn’t start dictation. Try again.",
        _ => NOT_WRITTEN,
    }
    .to_owned()
}

impl Heard {
    pub fn spoken(&self) -> String {
        join(&self.settled, &self.partial)
    }

    /// The state in a few words. `stopping`: the person pressed stop.
    pub fn status(&self, stopping: bool) -> &'static str {
        match self.phase {
            _ if stopping => WORKING,
            Phase::Working => WORKING,
            Phase::Connecting => "Connecting, keep talking",
            Phase::AfterStop => "Listening, words come after you stop",
            Phase::Live => LISTENING,
        }
    }

    fn keep(&mut self) {
        self.settled = self.spoken();
        self.partial.clear();
    }

    fn fail(&mut self, line: &str) {
        self.keep();
        self.error.get_or_insert_with(|| line.to_owned());
        self.done = true;
    }

    /// One message of the server.
    fn take(&mut self, v: &Value) {
        let text = v.str_at("text").unwrap_or("").trim();
        match v.str_at("type").unwrap_or("") {
            "ready" => self.phase = Phase::Live,
            "partial" if !self.fallback => {
                self.partial = text.to_owned();
                self.phase = Phase::Live;
            }
            "final" => {
                self.settled = join(&self.settled, text);
                self.partial.clear();
                if !self.fallback {
                    self.phase = Phase::Live;
                }
            }
            "done" => {
                self.settled = if text.is_empty() { self.spoken() } else { text.to_owned() };
                self.partial.clear();
                self.done = true;
            }
            // The words that are shown stay until the server's own version of them comes.
            "error" if v.bool_at("fallback") == Some(true) => {
                self.fallback = true;
                self.phase = Phase::AfterStop;
            }
            "error" => {
                let code = v.str_at("code").unwrap_or("");
                self.keep();
                self.error = Some(error_line(code, v.str_at("message")));
                // After these the server still says `done`.
                self.done = !matches!(code, "model_unavailable" | "model_dropped");
            }
            _ => {}
        }
    }

    fn closed(&mut self) {
        if !self.done && self.error.is_none() {
            self.error = Some(if self.spoken().is_empty() { DROPPED_EMPTY } else { DROPPED }.to_owned());
        }
        self.keep();
        self.done = true;
    }
}

pub const LISTENING: &str = "Listening";
pub const WORKING: &str = "Transcribing";

/// How loud a piece is, 0 to 1.
fn level(pcm: &[u8]) -> f32 {
    let n = pcm.len() / 2;
    let sum: f64 = pcm.as_chunks::<2>().0.iter().map(|b| (f64::from(i16::from_le_bytes(*b)) / 32768.0).powi(2)).sum();
    (sum / n.max(1) as f64).sqrt() as f32
}

enum Sound {
    Piece(Vec<u8>),
    Broke,
}

enum Next {
    Piece(Vec<u8>),
    End,
}

/// The sound that comes in, until the person stops or the microphone does.
struct Ears {
    rx: mpsc::UnboundedReceiver<Sound>,
    /// Turns true when the person stops.
    asked: watch::Receiver<bool>,
    off: Arc<AtomicBool>,
    until: Option<Instant>,
    broke: bool,
}

impl Ears {
    fn open(mic: Arc<dyn Mic>, asked: watch::Receiver<bool>) -> Ears {
        let (tx, rx) = mpsc::unbounded_channel();
        let off = Arc::new(AtomicBool::new(false));
        let done = off.clone();
        std::thread::spawn(move || {
            // The piece that was on its way when the person stopped still goes out.
            let heard = mic.listen(&mut |pcm| (pcm.is_empty() || tx.send(Sound::Piece(pcm.to_vec())).is_ok()) && !done.load(Ordering::Relaxed));
            if heard.is_err() || !done.load(Ordering::Relaxed) {
                let _ = tx.send(Sound::Broke);
            }
        });
        Ears { rx, asked, off, until: None, broke: false }
    }

    fn close(&mut self) {
        self.off.store(true, Ordering::Relaxed);
        if self.until.is_none() {
            self.until = Some(Instant::now() + Duration::from_secs(1));
        }
    }

    async fn next(&mut self) -> Next {
        loop {
            if self.until.is_none() && *self.asked.borrow() {
                self.close();
            }
            let until = self.until;
            tokio::select! {
                got = self.rx.recv() => return match got {
                    Some(Sound::Piece(p)) => Next::Piece(p),
                    Some(Sound::Broke) => { self.broke = true; Next::End }
                    None => Next::End,
                },
                asked = self.asked.changed(), if until.is_none() => if asked.is_err() { self.close() },
                () = sleep_until(until.unwrap_or_else(Instant::now)), if until.is_some() => return Next::End,
            }
        }
    }
}

impl Drop for Ears {
    fn drop(&mut self) {
        self.off.store(true, Ordering::Relaxed);
    }
}

/// What a dictation needs to know.
pub struct Setup {
    pub api: Api,
    pub profile: String,
    pub choice: Choice,
    /// Its box gets the words, and its recording is filed under it.
    pub chat: String,
    pub recordings: Recordings,
    pub mic: Arc<dyn Mic>,
    pub waits: Waits,
}

/// One dictation. Let go of, it ends like one that was stopped.
pub struct Dictation {
    stop: watch::Sender<bool>,
    pub heard: watch::Receiver<Heard>,
}

impl Dictation {
    pub fn start(runtime: &tokio::runtime::Handle, s: Setup) -> Dictation {
        let (stop, asked) = watch::channel(false);
        let first = Heard {
            phase: match &s.choice {
                Choice::Default => Phase::Live,
                c if c.is_live() => Phase::Connecting,
                _ => Phase::AfterStop,
            },
            ..Heard::default()
        };
        let (out, heard) = watch::channel(first.clone());
        runtime.spawn(async move {
            let ears = Ears::open(s.mic.clone(), asked);
            let mut h = first;
            match &s.choice {
                Choice::Model { id, live: false, .. } => record(&s, id, ears, &mut h, &out).await,
                c => live(&s.api, c.id(), s.waits, ears, &mut h, &out).await,
            }
            h.level = 0.0;
            h.done = true;
            out.send_replace(h);
        });
        Dictation { stop, heard }
    }

    /// No more is heard; the last words are on their way.
    pub fn stop(&self) {
        self.stop.send_replace(true);
    }
}

/// While one speaks: the sound goes out as it is heard, the words come back.
async fn live(api: &Api, model: Option<&str>, waits: Waits, mut ears: Ears, h: &mut Heard, out: &watch::Sender<Heard>) {
    let mut model = model.map(str::to_owned);
    // Until the chosen model has answered, everything said so far: were it gone, the server's own
    // model gets it all.
    let mut held: Option<Vec<Vec<u8>>> = model.is_some().then(Vec::new);
    let mut ended = false;
    loop {
        let socket = match timeout(Duration::from_secs(10), connect(api)).await {
            Ok(Ok(s)) => s,
            Ok(Err(line)) => return h.fail(line),
            Err(_) => return h.fail(NO_REACH),
        };
        let (mut sink, mut stream) = socket.split();
        let mut start = json!({"type": "start", "sample_rate": 16000});
        if let Some(m) = &model {
            start["model"] = json!(m);
        }
        let _ = sink.send(Message::text(start.to_string())).await;
        if model.is_none() {
            for p in held.take().into_iter().flatten() {
                let _ = sink.send(Message::binary(p)).await;
            }
        }
        let stop = || Message::text(json!({"type": "stop"}).to_string());
        // When to give up on the server, and whether it had said why.
        let mut until: Option<Instant> = None;
        if ended {
            let _ = sink.send(stop()).await;
            until = Some(Instant::now() + waits.last);
        }
        let gone = loop {
            tokio::select! {
                next = ears.next(), if !ended => match next {
                    Next::Piece(p) => {
                        h.level = level(&p);
                        out.send_replace(h.clone());
                        if let Some(held) = &mut held {
                            held.push(p.clone());
                        }
                        let _ = sink.send(Message::binary(p)).await;
                    }
                    Next::End if ears.broke => return h.fail(NOT_HEARD),
                    Next::End => {
                        ended = true;
                        h.level = 0.0;
                        out.send_replace(h.clone());
                        let _ = sink.send(stop()).await;
                        until = Some(Instant::now() + waits.last);
                    }
                },
                got = stream.next() => match got {
                    Some(Ok(Message::Text(t))) => {
                        let Some(v) = crate::json::parse_object(&t) else { continue };
                        if held.is_some() && v.str_at("type") == Some("error") && matches!(v.str_at("code"), Some("unknown_model" | "model_not_live")) {
                            break true;
                        }
                        if matches!(v.str_at("type"), Some("ready" | "partial" | "final")) {
                            held = None;
                        }
                        h.take(&v);
                        if h.done {
                            break false;
                        }
                        if h.error.is_some() {
                            // Its last words and `done` are on the way. Nothing more is recorded.
                            ended = true;
                            ears.close();
                            h.level = 0.0;
                            until = Some(Instant::now() + waits.end);
                        }
                        out.send_replace(h.clone());
                    }
                    Some(Ok(Message::Close(_)) | Err(_)) | None => {
                        h.closed();
                        break false;
                    }
                    Some(Ok(_)) => {}
                },
                () = sleep_until(until.unwrap_or_else(Instant::now)), if until.is_some() => {
                    let line = if h.spoken().is_empty() { NO_ANSWER } else { NO_LAST };
                    h.fail(line);
                    break false;
                }
            }
        };
        let _ = sink.close().await;
        if !gone {
            return;
        }
        h.gone = true;
        h.phase = Phase::Live;
        out.send_replace(h.clone());
        model = None;
    }
}

type Socket = tokio_tungstenite::WebSocketStream<tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>>;

async fn connect(api: &Api) -> Result<Socket, &'static str> {
    let url = format!("{}/api/voice/stt", api.server.ws_url().trim_end_matches("/ws"));
    let mut request = url.into_client_request().map_err(|_| NO_REACH)?;
    let bearer = HeaderValue::from_str(&format!("Bearer {}", api.token)).map_err(|_| REFUSED)?;
    request.headers_mut().insert("Authorization", bearer);
    match tokio_tungstenite::connect_async(request).await {
        Ok((s, _)) => Ok(s),
        Err(WsError::Http(r)) if matches!(r.status().as_u16(), 401 | 403) => Err(REFUSED),
        Err(_) => Err(NO_REACH),
    }
}

/// Everything is recorded, and written down when the person stops.
async fn record(s: &Setup, model: &str, mut ears: Ears, h: &mut Heard, out: &watch::Sender<Heard>) {
    let mut clip = s.recordings.start(&s.chat);
    loop {
        match ears.next().await {
            Next::Piece(p) => {
                h.level = level(&p);
                if clip.write(&p).is_err() {
                    if clip.size == 0 {
                        clip.sent();
                        return h.fail(NO_ROOM);
                    }
                    h.note = Some(FULL.into());
                    break;
                }
                if clip.size >= MOST {
                    h.note = Some(LIMIT.into());
                    break;
                }
                out.send_replace(h.clone());
            }
            Next::End if ears.broke => {
                // What was recorded so far is still worth its text.
                clip.failed(NOT_WRITTEN);
                return h.fail(NOT_HEARD);
            }
            Next::End => break,
        }
    }
    drop(ears);
    h.level = 0.0;
    h.phase = Phase::Working;
    out.send_replace(h.clone());
    if clip.size == 0 {
        clip.sent();
        return h.fail(NOT_HEARD);
    }
    match s.api.transcribe(&s.profile, model, &clip).await {
        Ok(text) => {
            clip.sent();
            h.settled = text;
        }
        Err(e) => {
            h.stale = e.stale;
            clip.failed(&e.line);
            h.fail(&e.line);
        }
    }
}

/// Why a recording has no text. `stale`: the list of models is old.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct NotWritten {
    pub line: String,
    pub stale: bool,
}

/// Writes down a recording that was kept, with what the profile dictates with now. A model that
/// only listens live is told it, eight times as fast as it was said.
pub async fn again(api: &Api, profile: &str, choice: &Choice, clip: &Clip) -> Result<String, NotWritten> {
    if let Choice::Model { id, live: false, .. } = choice {
        return api.transcribe(profile, id, clip).await;
    }
    let pcm = clip.read().map_err(|_| NotWritten { line: NOT_WRITTEN.into(), stale: false })?;
    let (tx, rx) = mpsc::unbounded_channel();
    let (_asked, asked) = watch::channel(false);
    let tell = async move {
        for p in pcm.chunks(3_200) {
            let _ = tx.send(Sound::Piece(p.to_vec()));
            tokio::time::sleep(Duration::from_micros(p.len() as u64 * 1_000_000 / 32_000 / 8)).await;
        }
    };
    let ears = Ears { rx, asked, off: Arc::default(), until: None, broke: false };
    let (mut h, out) = (Heard::default(), watch::channel(Heard::default()).0);
    tokio::join!(tell, live(api, choice.id(), Waits::default(), ears, &mut h, &out));
    // Half of what was said is not its text: the recording stays.
    match h.error {
        Some(line) => Err(NotWritten { line, stale: h.gone }),
        None => Ok(h.settled),
    }
}

impl Api {
    /// The speech models of `profile`. `refresh`: the server asks every provider now.
    pub async fn speech_models(&self, profile: &str, refresh: bool) -> Result<Models, ApiError> {
        let mut query = vec![("profile", profile)];
        if refresh {
            query.push(("refresh", "1"));
        }
        self.get("/api/voice/models", &query).await.map(|v| Models::from_json(&v))
    }

    async fn transcribe(&self, profile: &str, model: &str, clip: &Clip) -> Result<String, NotWritten> {
        let not = |line: &str| NotWritten { line: line.to_owned(), stale: false };
        let pcm = clip.read().map_err(|_| not(NOT_WRITTEN))?;
        let mut mark = String::from("hearth-recording");
        // Never a run of bytes that is in the sound.
        while pcm.windows(mark.len()).any(|w| w == mark.as_bytes()) {
            mark.push('x');
        }
        let mut body = Vec::with_capacity(pcm.len() + 1024);
        for (name, value) in [("model", model), ("response_format", "json")] {
            let value = value.replace(['\r', '\n'], " ");
            body.extend_from_slice(format!("--{mark}\r\nContent-Disposition: form-data; name=\"{name}\"\r\n\r\n{value}\r\n").as_bytes());
        }
        body.extend_from_slice(format!("--{mark}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\nContent-Type: audio/wav\r\n\r\n").as_bytes());
        body.extend_from_slice(&wav(&pcm));
        body.extend_from_slice(format!("\r\n--{mark}--\r\n").as_bytes());
        let url = url::Url::parse_with_params(&self.server.rest("/api/voice/transcriptions"), [("profile", profile)]).map_err(|_| not(NO_REACH))?;
        let request = self.http.post(url).timeout(WAIT).header("Content-Type", format!("multipart/form-data; boundary={mark}")).body(body);
        let (status, v) = self.exchange(request).await.map_err(|_| not(NO_REACH))?;
        let v = v.unwrap_or(Value::Null);
        if (200..300).contains(&status) {
            return v.str_at("text").map(|t| t.trim().to_owned()).ok_or_else(|| not(NOT_WRITTEN));
        }
        let said = v.str_at("message").map(str::trim).filter(|m| !m.is_empty());
        let stale = matches!(v.str_at("reason"), Some("unknown_model" | "model_is_live" | "model_not_allowed"));
        Err(NotWritten { line: said.unwrap_or(if status == 401 { REFUSED } else { NOT_WRITTEN }).to_owned(), stale })
    }

    /// Whether a chat is still there. `None`: that can't be said now.
    pub async fn chat_is_there(&self, chat: &str) -> Option<bool> {
        match self.get(&format!("/api/chats/{}", seg(chat)), &[]).await {
            Ok(v) => v.get("chat").map(|c| c.val_at("deletedAt").is_none()),
            Err(ApiError::Server { status: 404, code, .. }) if code == "not_found" => Some(false),
            Err(_) => None,
        }
    }
}

/// The words in the box: what stood before the cursor, what is spoken, what stood after it.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Shown {
    pub text: String,
    /// In characters: where the words that may still change begin, and where the spoken ones end.
    pub settled: usize,
    pub spoken: usize,
}

pub fn shown(before: &str, h: &Heard, after: &str) -> Shown {
    let spoken = h.spoken();
    let gap = |there: bool| if there && !spoken.is_empty() { " " } else { "" };
    let lead = gap(before.chars().last().is_some_and(|c| !c.is_whitespace()));
    let trail = gap(after.chars().next().is_some_and(|c| !c.is_whitespace()));
    let start = before.chars().count() + lead.len();
    Shown { settled: start + h.settled.trim().chars().count(), spoken: start + spoken.chars().count(), text: format!("{before}{lead}{spoken}{trail}{after}") }
}

/// The last words of a dictation whose chat was left before they came: `had` is in its box
/// already, `now` is all of it. Words that were sent or changed meanwhile are followed by what
/// is new; doing it twice changes nothing.
pub fn settle(text: &str, had: &str, now: &str) -> String {
    if now.trim().is_empty() || now == had || text.contains(now) {
        text.to_owned()
    } else if !had.trim().is_empty() && text.contains(had) {
        text.replacen(had, now, 1)
    } else {
        join(text, now.strip_prefix(had).unwrap_or(now))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn after(all: &[Value]) -> Heard {
        let mut h = Heard::default();
        all.iter().for_each(|v| h.take(v));
        h
    }

    #[test]
    fn the_words_of_the_servers_own_example() {
        let all = [
            (json!({"type": "partial", "text": "I"}), "I"),
            (json!({"type": "partial", "text": "I scream"}), "I scream"),
            (json!({"type": "final", "text": "Ice cream, please."}), "Ice cream, please."),
            (json!({"type": "partial", "text": "and tea"}), "Ice cream, please. and tea"),
            (json!({"type": "final", "text": "And tea."}), "Ice cream, please. And tea."),
            (json!({"type": "done", "text": "Ice cream, please. And tea."}), "Ice cream, please. And tea."),
        ];
        let mut h = Heard::default();
        for (v, shown) in all {
            h.take(&v);
            assert_eq!(h.spoken(), shown);
        }
        assert!(h.done && h.error.is_none());
    }

    #[test]
    fn a_failure_keeps_what_was_heard_and_says_why() {
        let half = json!({"type": "partial", "text": "half a sent"});
        let h = after(&[half.clone(), json!({"type": "error", "code": "model_dropped", "fallback": false})]);
        assert_eq!((h.settled.as_str(), h.done, h.error.as_deref()), ("half a sent", false, Some("The speech model stopped answering. What it heard so far is kept.")));
        assert!(after(&[json!({"type": "error", "code": "bad_request", "message": " No. "})]).done);
        // A server that gives no words.
        let h = after(&[json!({"type": "error", "code": "model_unavailable", "fallback": false})]);
        assert_eq!(h.error.as_deref(), Some("That speech model isn’t answering. Try again or choose another."));
        let mut h = after(std::slice::from_ref(&half));
        h.closed();
        assert_eq!((h.settled.as_str(), h.error.as_deref()), ("half a sent", Some(DROPPED)));
        let mut h = after(&[half.clone(), json!({"type": "error", "fallback": true}), json!({"type": "partial", "text": "late"})]);
        assert_eq!((h.spoken().as_str(), h.phase), ("half a sent", Phase::AfterStop));
        h.take(&json!({"type": "done", "text": "Half a sentence."}));
        h.closed();
        assert_eq!((h.settled.as_str(), h.error), ("Half a sentence.", None));
    }

    #[test]
    fn spoken_words_stand_at_the_cursor() {
        let h = Heard { settled: "oat milk".into(), partial: "and té".into(), ..Heard::default() };
        assert_eq!(shown("Buy", &h, "today"), Shown { text: "Buy oat milk and té today".into(), settled: 12, spoken: 19 });
        assert_eq!(shown("Buy ", &h, "\ntoday").text, "Buy oat milk and té\ntoday");
        assert_eq!(shown("a", &Heard::default(), "b").text, "ab");
    }

    #[test]
    fn late_words_replace_what_was_there_once() {
        assert_eq!(settle("Note: buy oat today", "buy oat", "Buy oat milk."), "Note: Buy oat milk. today");
        assert_eq!(settle("Note: Buy oat milk.", "buy oat", "Buy oat milk."), "Note: Buy oat milk.");
        assert_eq!(settle("", "buy oat", "buy oat milk"), "milk", "the first words were sent");
        assert_eq!(settle("x", "", ""), "x");
    }

    #[test]
    fn a_state_in_words_and_a_level() {
        let h = |phase| Heard { phase, ..Heard::default() };
        assert_eq!([Phase::Live, Phase::Connecting, Phase::AfterStop, Phase::Working].map(|p| h(p).status(false)), ["Listening", "Connecting, keep talking", "Listening, words come after you stop", "Transcribing"]);
        assert_eq!(h(Phase::Live).status(true), "Transcribing");
        assert_eq!((level(&[]), level(&[0; 64])), (0.0, 0.0));
        assert!((level(&16384i16.to_le_bytes().repeat(50)) - 0.5).abs() < 0.001);
    }
}
