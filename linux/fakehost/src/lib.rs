//! A pretend Hearth server for tests and UI work.
//!
//! It speaks enough of the wire protocol (`docs/backend/PROTOCOL.md`) for the desktop app to
//! connect, list chats, open one, stream an answer, stop it and answer an approval. Every name
//! and sentence in here is invented. It never talks to anything but the client that connects to it.

use std::collections::{HashMap, HashSet};
use std::net::SocketAddr;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use axum::extract::ws::{CloseFrame, Message, WebSocket, WebSocketUpgrade};
use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{delete, get, post, put};
use axum::{Json, Router};
use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use tokio::sync::{mpsc, Notify};

mod access;
mod again;
pub mod aloud;
mod attach;
mod brain;
mod chat_cards;
mod commands;
mod connectors;
pub mod contract;
mod controls;
mod files;
mod inbox;
mod layouts;
mod line;
mod make;
mod project_cards;
mod projects;
mod questions;
mod releases;
mod tracker;
pub mod rich;
mod usage;
pub mod voice;
mod widgets;
pub use controls::HOME_TOKEN;
pub use releases::{release_key, Sha as ReleaseSha};

/// The token the pretend server accepts. Not a secret: it only opens this fake.
pub const TOKEN: &str = "fake-token-for-tests";

enum Out {
    Frame(Value),
    Close(u16),
}

struct Conn {
    id: u64,
    tx: mpsc::UnboundedSender<Out>,
    attached: HashSet<String>,
}

#[derive(Default)]
struct Run {
    text: String,
    ts: i64,
    abort: bool,
}

#[derive(Default)]
struct Sess {
    title: String,
    profile: String,
    entries: Vec<Value>,
    status: String,
    run: Option<Run>,
    pending_ui: Vec<Value>,
    /// When each of them was asked.
    asked_at: HashMap<String, i64>,
    /// And in a few words what for: only the Inbox says that.
    asked_for: HashMap<String, Value>,
    queue: Vec<(String, String)>,
    /// The files of messages that wait, by the message's id.
    queued_files: HashMap<String, Vec<Value>>,
    queued_images: HashMap<String, Vec<Value>>,
    updated: i64,
    unread: bool,
    /// The model id it runs on (empty = the first one) and its effort level (empty = medium).
    model: String,
    effort: String,
    pinned: bool,
    /// When it was deleted.
    gone: Option<i64>,
    /// The session the chat lives in now, as named on the socket. Never the chat's own id;
    /// empty = its first session.
    session: String,
    /// The project it belongs to.
    project: Option<String>,
    kept: inbox::Kept,
}

impl Sess {
    fn asked(&self, request: &Value) -> i64 {
        self.asked_at.get(request["id"].as_str().unwrap_or("")).copied().unwrap_or(self.updated)
    }
}

#[derive(Default)]
struct Inner {
    /// How long every request waits before it is answered, in ms.
    delay: u64,
    layouts: layouts::Layouts,
    widgets: widgets::Widgets,
    /// The pages of the projects, by project.
    pages: layouts::Layouts,
    /// The live cards made in chats, and who asked for them.
    chat_cards: Vec<chat_cards::Placed>,
    chat_looks: Vec<String>,
    compacted: Vec<Option<String>>,
    no_commands: bool,
    no_panels: bool,
    limits: HashMap<String, Value>,
    stats_asked: usize,
    /// How many chats were made: an id is never used twice.
    chats_made: usize,
    /// The next new chat in a project is refused.
    refuse_chat: bool,
    /// The next chat list, or restored chat, is answered this many ms after it was made.
    late_list: u64,
    late_restore: u64,
    /// The next chat is not deleted.
    refuse_delete: bool,
    conns: Vec<Conn>,
    sessions: HashMap<String, Sess>,
    order: Vec<String>,
    seen_prompt_ids: HashSet<String>,
    prompts_run: Vec<(String, String, String)>,
    answers: Vec<(String, Value)>,
    refuse_prompts: u32,
    /// How many answers to questions fail before one is taken.
    fail_answers: u32,
    refuse_marker: Option<String>,
    /// A prompt with these words makes the server go away for so many ms, once per message.
    drop_marker: Option<(String, u64)>,
    dropped: std::collections::HashSet<String>,
    silent_prompts: bool,
    /// How many prompts got no answer because of it.
    swallowed: u32,
    /// So many of the next prompts get no answer at all.
    lose_prompts: u32,
    /// Prompts are taken and run, but their answer never arrives.
    mute_answers: bool,
    old_queue: bool,
    paused: bool,
    /// What starts with one of these is answered with an error.
    broken: Vec<String>,
    chunk_ms: u64,
    clock: i64,
    hello_count: u32,
    /// The next attaches of an idle chat answer as if taken a moment before a run ended:
    /// the snapshot says streaming, and the end of the run follows at once.
    stale_snapshots: u32,
    /// Sessions that chats have left (a model on another engine was picked), and their chat.
    left: HashMap<String, String>,
    /// As on a real server a new session begins empty: chats that changed engine keep what was
    /// said in the sessions they left. Off, the entries go along (tests from before).
    splits: bool,
    /// Claude Code chats may answer with the other models, and which chats are such chats.
    own_models: bool,
    on_claude: HashSet<String>,
    left_entries: HashMap<String, Vec<Value>>,
    /// Profiles, their switches and the model providers.
    access: access::Access,
    /// How often the models were read again.
    refreshed: usize,
    /// Models that are switched off for every profile.
    pub(crate) models_off: Vec<String>,
    /// Each chat's sessions in order, and its handoffs.
    stretches: HashMap<String, Vec<String>>,
    handoffs: HashMap<String, Vec<Value>>,
    attach_log: Vec<(String, Option<String>)>,
    /// How many of the next frames skip a number, as if the frame before each was lost.
    gaps: Arc<std::sync::atomic::AtomicU32>,
    /// How many connections were accepted.
    connects: u32,
    projects: HashMap<String, projects::Proj>,
    /// Projects made so far, repo searches asked, and whether the one failing draft has failed.
    made: u64,
    repo_searches: Vec<String>,
    draft_failed: bool,
    project_order: Vec<String>,
    /// The projects whose checks were started, in order.
    checks_runs: Vec<String>,
    /// A server from before projects: says so and has none of their calls.
    no_projects: bool,
    /// A server from before shipping in words and auto ship.
    old_ship: bool,
    /// A server from before the Inbox.
    no_inbox: bool,
    /// The chats settled and snoozed, and how many of those calls fail before one is taken.
    put_away: Vec<(String, Option<i64>)>,
    fail_put_away: u32,
    /// The tools always allowed, and whether the next change to them fails.
    always: Vec<(String, String, String)>,
    fail_always: bool,
    releases: releases::Releases,
    asked: questions::Asked,
    library: files::Library,
    brain: brain::Brain,
    controls: controls::Controls,
    rich: rich::Rich,
    attachments: attach::Attachments,
    again: again::Again,
    connectors: connectors::Connectors,
    voice: voice::Voice,
    aloud: aloud::Aloud,
}

impl Inner {
    fn tick(&mut self) -> i64 {
        self.clock += 1000;
        self.clock
    }
    /// The socket's name for the session a chat lives in.
    fn wire_id(&self, chat: &str) -> String {
        match self.sessions.get(chat) {
            Some(s) if !s.session.is_empty() => s.session.clone(),
            _ => format!("s-{chat}"),
        }
    }
    /// The chat that lives in a session.
    fn chat_of(&self, session: &str) -> Option<String> {
        self.order.iter().find(|chat| self.wire_id(chat) == session).cloned()
    }
    /// A frame as it goes out: inside, sessions are named by their chat.
    fn wired(&self, mut frame: Value) -> Value {
        if let Some(chat) = frame["sessionId"].as_str().filter(|c| self.sessions.contains_key(*c)).map(str::to_owned) {
            frame["sessionId"] = json!(self.wire_id(&chat));
        }
        frame
    }
    /// Moves a chat to a new session, as picking a model on another engine does. Whoever was
    /// attached to the old one hears nothing more from it.
    fn move_chat(&mut self, chat: &str) {
        let old = self.wire_id(chat);
        if self.splits {
            let said = self.sessions.get_mut(chat).map(|s| std::mem::take(&mut s.entries)).unwrap_or_default();
            self.left_entries.insert(old.clone(), said);
            let all = self.stretches.entry(chat.to_owned()).or_default();
            if all.is_empty() {
                all.push(old.clone());
            }
        }
        self.left.insert(old, chat.to_owned());
        let n = self.left.values().filter(|c| c.as_str() == chat).count() + 1;
        if let Some(s) = self.sessions.get_mut(chat) {
            s.session = format!("s-{chat}-{n}");
        }
        for c in &mut self.conns {
            c.attached.remove(chat);
        }
    }
    /// What the next engine is given: made up, in the shape of the real one.
    fn hand_off(&mut self, chat: &str, from: &str, was: &str, wanted: &str) -> Value {
        let name = |id: &str| MODELS.iter().find(|m| m.0 == id).unwrap_or(&MODELS[0]).1;
        let (old, new, to) = (name(was), name(wanted), self.wire_id(chat));
        self.stretches.entry(chat.to_owned()).or_default().push(to.clone());
        let at = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_millis() as i64).unwrap_or(0);
        let all = self.handoffs.entry(chat.to_owned()).or_default();
        let h = json!({"id": format!("ho-{chat}-{}", all.len() + 1), "at": at, "pending": true, "resumed": false,
            "from": {"name": old, "modelId": was, "sessionId": from}, "to": {"name": new, "modelId": wanted, "sessionId": to},
            "carried": [{"kind":"messages","label":"Your last 2 messages, word for word"},{"kind":"last_answer","label":format!("{old}'s last answer, shortened")}],
            "notCarried": [{"kind":"working_steps","label":format!("Not {old}'s 12 working steps")}]});
        all.push(h.clone());
        h
    }

    fn push(&self, sid: &str, frame: Value) {
        let frame = self.wired(frame);
        for c in &self.conns {
            if c.attached.contains(sid) {
                let _ = c.tx.send(Out::Frame(frame.clone()));
            }
        }
    }
    fn push_all(&self, frame: Value) {
        let frame = self.wired(frame);
        for c in &self.conns {
            let _ = c.tx.send(Out::Frame(frame.clone()));
        }
    }
    fn event(&self, sid: &str, event: Value) {
        self.push(sid, json!({"v":1,"type":"pi.event","sessionId":sid,"event":event}));
    }
    fn status(&mut self, sid: &str, status: &str) {
        if let Some(s) = self.sessions.get_mut(sid) {
            s.status = status.to_owned();
        }
        self.push_all(json!({"v":1,"type":"sessions.status","sessionId":sid,"status":status,"running":true}));
        if let Some(profile) = self.sessions.get(sid).map(|s| s.profile.clone()) {
            self.inbox_changed(&profile);
        }
    }
    fn add_entry(&mut self, sid: &str, role: &str, text: &str, stop: Option<&str>) -> Value {
        let ts = self.tick();
        let s = self.sessions.entry(sid.to_owned()).or_default();
        let parent = s.entries.last().and_then(|e| e.get("id").cloned()).unwrap_or(Value::Null);
        let id = format!("{sid}-e{}", s.entries.len() + 1);
        let mut message = json!({"role": role, "timestamp": ts, "content": [{"type":"text","text":text}]});
        if let Some(stop) = stop {
            message["stopReason"] = json!(stop);
        }
        if self.own_models && role == "assistant" {
            (message["provider"], message["model"]) = (json!(provider_of(&s.model)), json!(s.model));
        }
        let entry = json!({"type":"message","id":id,"parentId":parent,"timestamp":iso(ts),"message":message});
        s.entries.push(entry.clone());
        s.updated = ts;
        entry
    }
    /// Stores `message` as the next entry of a chat.
    fn store(&mut self, sid: &str, ts: i64, mut message: Value) -> Value {
        let s = self.sessions.entry(sid.to_owned()).or_default();
        if self.own_models && message["role"] == "assistant" {
            (message["provider"], message["model"]) = (json!(provider_of(&s.model)), json!(s.model));
        }
        let parent = s.entries.last().and_then(|e| e.get("id").cloned()).unwrap_or(Value::Null);
        let id = format!("{sid}-e{}", s.entries.len() + 1);
        let entry = json!({"type":"message","id":id,"parentId":parent,"timestamp":iso(ts),"message":message});
        s.entries.push(entry.clone());
        s.updated = ts;
        entry
    }
    /// Everybody hears of a chat that was deleted or restored.
    /// `chats.changed` of one chat; the chat as it was told.
    fn chat_told(&self, id: &str, change: &str) -> Value {
        let view = self.chat_view(id);
        self.push_all(json!({"v": 1, "type": "chats.changed", "change": change, "chatId": id, "chat": view}));
        view
    }
    fn told_of(&mut self, id: &str, change: &str) -> Value {
        self.moved(id, change);
        if let Some(p) = self.sessions[id].project.clone() {
            self.project_changed(&p);
        }
        self.chat_view(id)
    }
    fn draft(&self, id: &str) -> bool {
        let s = &self.sessions[id];
        s.title.is_empty() && s.entries.is_empty()
    }
    fn engine(&self, id: &str) -> &'static str {
        let model = self.sessions.get(id).map_or("", |s| s.model.as_str());
        if self.own_models && self.on_claude.contains(id) {
            "claude-code"
        } else {
            engine_of(model)
        }
    }
    /// The engine a chat gets with `model`: an own model stays in a Claude Code chat.
    fn engine_with(&self, id: &str, model: &str) -> &'static str {
        if self.own_models && self.engine(id) == "claude-code" {
            "claude-code"
        } else {
            engine_of(model)
        }
    }
    fn chat_view(&self, id: &str) -> Value {
        let s = &self.sessions[id];
        let last = s.entries.last();
        let preview = last.and_then(|e| e.pointer("/message/content/0/text")).and_then(Value::as_str).unwrap_or("");
        json!({
            "id": id, "title": s.title, "titleSource": "user", "profile": s.profile, "kind": if id == "chat-week" { "auto" } else { "chat" },
            "pinned": s.pinned, "unread": s.unread, "lastReadAt": null,
            "createdAt": s.updated, "updatedAt": s.updated,
            "preview": preview.chars().take(140).collect::<String>(),
            "previewRole": last.and_then(|e| e.pointer("/message/role")).cloned().unwrap_or(Value::Null),
            "model": model_json(&s.model), "sessionId": self.wire_id(id),
            "automationId": null, "messageCount": s.entries.len(), "deletedAt": (!self.order.iter().any(|c| c == id)).then_some(s.updated),
            "running": s.status != "idle", "projectId": s.project, "inbox": self.mark(id), "reminder": self.reminder(id),
            "engine": self.engine(id),
            "engineSwitches": self.handoffs.get(id).map_or(0, Vec::len),
        })
    }
}

fn iso(ms: i64) -> String {
    // Good enough for a fake: seconds since the invented start, as a fixed day.
    let s = (ms / 1000) % 86_400;
    format!("2026-01-10T{:02}:{:02}:{:02}.000Z", s / 3600, (s / 60) % 60, s % 60)
}

type Shared = Arc<Mutex<Inner>>;

/// A running pretend server. Dropping it stops it.
pub struct FakeHost {
    addr: SocketAddr,
    inner: Shared,
    wake: Arc<Notify>,
    task: tokio::task::JoinHandle<()>,
    ends: tokio::sync::watch::Sender<bool>,
    lines: tokio::sync::mpsc::Receiver<()>,
}

impl Drop for FakeHost {
    fn drop(&mut self) {
        self.ends.send_replace(true);
        self.task.abort();
    }
}

static CONN_IDS: AtomicU64 = AtomicU64::new(1);

impl FakeHost {
    /// Starts on a free local port with the invented chats.
    pub async fn start() -> FakeHost {
        FakeHost::start_on(0).await
    }

    /// Starts on `port` (0 = any free one), listening on this machine only.
    pub async fn start_on(port: u16) -> FakeHost {
        let mut inner = Inner { chunk_ms: 5, clock: 1_768_000_000_000, ..Inner::default() };
        seed(&mut inner);
        inner.fill_library();
        inner.fill_brain();
        let inner: Shared = Arc::new(Mutex::new(inner));
        let wake = Arc::new(Notify::new());
        let app = Router::new()
            .route("/health", get(|| async { Json(json!({"ok": true})) }))
            .route("/ws", get(ws_upgrade))
            .route("/api/server-info", get(server_info))
            .route("/api/profiles", get(access::profiles).post(access::create))
            .route("/api/profiles/{id}", axum::routing::patch(access::change).delete(access::archive))
            .route("/api/providers", get(access::sources).post(access::add_source))
            .route("/api/providers/{id}", put(access::change_source).delete(access::delete_source))
            .route("/api/models/refresh", post(refresh_models))
            .route("/api/chats", get(chats).post(create_chat))
            .route("/api/chats/search", get(search))
            .route("/api/models", get(models))
            .route("/api/commands", get(commands::list))
            .route("/api/panels/usage", get(usage::panel))
            .route("/api/chats/{id}/sessions", get(chat_sessions))
            .route("/api/chats/{id}/model", post(set_chat_model))
            .route("/api/chats/{id}", get(chat).patch(inbox::patch_chat).delete(delete_chat))
            .route("/api/chats/{id}/restore", post(restore_chat))
            .route("/v1/models", get(aloud::models))
            .route("/v1/audio/voices", get(aloud::voices))
            .route("/v1/audio/speech", post(aloud::speech))
            .route("/api/voice/models", get(voice::list))
            .route("/api/voice/stt", get(voice::socket))
            .route("/api/voice/transcriptions", post(voice::write_down).layer(axum::extract::DefaultBodyLimit::max(20_000_000)))
            .route("/api/chats/{id}/settle", post(inbox::settle))
            .route("/api/chats/{id}/snooze", post(inbox::snooze))
            .route("/api/inbox", get(inbox::list))
            .route("/api/questions", get(questions::list))
            .route("/api/questions/{id}/answer", post(questions::answer))
            .route("/api/questions/{id}/dismiss", post(questions::dismiss))
            .route("/api/profiles/{id}/connectors/{connector}/always", put(connectors::always))
            .route("/api/profiles/{id}/connectors", get(connectors::list).patch(connectors::set_new))
            .route("/api/profiles/{id}/connectors/{connector}", get(connectors::one).patch(connectors::set))
            .route("/api/profiles/{id}/connectors/{connector}/sign-in", post(connectors::sign_in))
            .route("/api/profiles/{id}/connectors/{connector}/check", post(connectors::check))
            .route("/api/profiles/{id}/instructions", get(access::instructions).put(access::save_instructions))
            .route("/api/profiles/{id}/access", get(access::read).patch(connectors::access))
            .route("/api/profiles/{id}/layout", get(layouts::read))
            .route("/api/profiles/{id}/layout/restore", post(layouts::restore))
            .route("/api/profiles/{id}/layout/reset", post(layouts::reset))
            .route("/api/chats/{id}/cards", get(chat_cards::read))
            .route("/api/chats/{id}/cards/look", post(chat_cards::look))
            .route("/api/chats/{id}/cards/{card}/keep", post(chat_cards::keep))
            .route("/api/profiles/{id}/widgets", get(widgets::list))
            .route("/api/profiles/{id}/widgets/look", post(widgets::look))
            .route("/api/profiles/{id}/widgets/{widget}", delete(widgets::remove))
            .route("/api/profiles/{id}/widgets/{widget}/on", post(widgets::switch))
            .route("/api/profiles/{id}/widgets/{widget}/refresh", post(widgets::refresh))
            .route("/api/brain/approvals/{id}", post(inbox::answer))
            .route("/api/projects", get(projects::list).post(projects::create))
            .route("/api/projects/{id}", get(projects::page).patch(projects::patch).delete(make::remove))
            .route("/api/projects/{id}/tracker", get(tracker::read))
            .route("/api/projects/{id}/page", get(project_cards::read))
            .route("/api/projects/{id}/page/look", post(project_cards::look))
            .route("/api/projects/{id}/page/restore", post(project_cards::restore))
            .route("/api/projects/{id}/page/reset", post(project_cards::reset))
            .route("/api/projects/{id}/clone/retry", post(make::retry))
            .route("/api/projects/{id}/agents", get(make::agents).put(make::save_agents))
            .route("/api/projects/{id}/agents-draft", post(make::agents_draft))
            .route("/api/projects/{id}/repo", post(make::make_repo))
            .route("/api/profiles/{id}/repos", get(make::repos))
            .route("/api/chats/{id}/project-draft", post(make::project_draft))
            .route("/api/projects/{id}/changes", get(projects::changes))
            .route("/api/projects/{id}/diff", get(projects::diff))
            .route("/api/projects/{id}/checks", get(projects::checks))
            .route("/api/projects/{id}/to-chats", post(projects::to_chats))
            .route("/api/projects/{id}/checks/run", post(projects::checks_run))
            .route("/api/projects/{id}/checks/accept", post(projects::checks_accept))
            .route("/api/projects/{id}/ship", get(projects::ship_get))
            .route("/api/projects/{id}/ship/plan", post(projects::ship_plan))
            .route("/api/projects/{id}/ship/run", post(projects::ship_run))
            .route("/api/projects/{id}/ship/stop", post(projects::ship_stop))
            .route("/api/brain/access", get(controls::access).put(controls::set_access))
            .route("/api/brain/ha", get(controls::home).put(controls::connect_home).delete(controls::disconnect_home))
            .route("/api/approvals/log", get(controls::answered))
            .route("/api/brain/{kind}", get(brain::list).post(brain::create))
            .route("/api/brain/{kind}/{id}", get(brain::one).put(brain::put).delete(brain::delete))
            .route("/api/brain/automations/{id}/run", post(brain::run))
            .route("/api/artifacts", get(files::pages))
            .route("/api/artifacts/{id}", get(files::page).patch(files::change_page).delete(files::delete_page))
            .route("/api/files", get(files::files))
            .route("/api/files/{*path}", get(files::file).patch(files::change_file).delete(files::delete_file))
            .route("/api/attachments", post(attach::start))
            .route("/api/attachments/{id}", put(attach::part).delete(attach::remove).layer(axum::extract::DefaultBodyLimit::max(8_000_000)))
            .route("/api/attachments/{id}/file", get(attach::file))
            .route("/api/chats/{id}/can", get(attach::can))
            .route("/api/chats/{id}/again", get(again::ask).post(again::again))
            .route("/api/chats/{id}/side-questions", get(again::side_list).post(again::side_ask))
            .route("/api/side-questions/{id}", get(again::side_one).delete(again::side_drop))
            .route("/api/side-questions/{id}/chat", post(again::side_chat))
            .route("/api/devices/{entity}", get(rich::device))
            .route("/api/devices/{entity}/action", post(rich::device_act))
            .route("/api/brain/checks", get(rich::checks).put(rich::set_check))
            .route("/repos/{owner}/{repo}/releases", get(releases::list))
            .route("/releases/download/{name}", get(releases::download))
            .layer(axum::middleware::from_fn_with_state((inner.clone(), wake.clone()), broken))
            .layer(axum::middleware::from_fn(contract::watch))
            // Not one of the server's addresses, so it is not held against them.
            .route("/pretend/broken", post(break_paths))
            .with_state((inner.clone(), wake.clone()));
        let listener = tokio::net::TcpListener::bind(("127.0.0.1", port)).await.expect("bind a local port");
        let addr = listener.local_addr().expect("local address");
        inner.lock().unwrap().releases.base = format!("http://{addr}");
        let (ends, ended) = tokio::sync::watch::channel(false);
        let (open, lines) = tokio::sync::mpsc::channel(1);
        let listener = line::Lines { listener, ends: ended, open };
        let task = tokio::spawn(async move {
            let _ = axum::serve(listener, app).await;
        });
        FakeHost { addr, inner, wake, task, ends, lines }
    }

    /// Ends the host and waits until it no longer listens and every connection is closed: what is
    /// asked after this gets no answer. A plain drop ends it as well, but a little later.
    pub async fn stop(mut self) {
        self.ends.send_replace(true);
        self.task.abort();
        let closed = async { while self.lines.recv().await.is_some() {} };
        tokio::time::timeout(Duration::from_secs(10), closed).await.expect("the pretend server's connections close");
    }

    /// The address to type into the app: `http://127.0.0.1:<port>`.
    pub fn url(&self) -> String {
        format!("http://{}", self.addr)
    }

    /// The port it listens on.
    pub fn port(&self) -> u16 {
        self.addr.port()
    }

    /// Milliseconds between the pieces of a streamed answer (5 by default; raise it to watch).
    pub fn set_chunk_ms(&self, ms: u64) {
        self.inner.lock().unwrap().chunk_ms = ms;
    }

    /// Closes every open socket with `code`, as a restarting (1012) or refusing (4401) server would.
    pub fn close_all(&self, code: u16) {
        let mut g = self.inner.lock().unwrap();
        for c in &g.conns {
            let _ = c.tx.send(Out::Close(code));
        }
        g.conns.clear();
    }

    /// A message containing `marker` makes the server drop every connection, unanswered, and
    /// stay away for `ms`. The same message sent again afterwards is taken.
    pub fn drop_on_prompts_containing(&self, marker: &str, ms: u64) {
        self.inner.lock().unwrap().drop_marker = Some((marker.to_owned(), ms));
    }

    /// While paused the server refuses new sockets and REST calls (it is "down").
    pub fn set_paused(&self, paused: bool) {
        self.inner.lock().unwrap().paused = paused;
    }

    /// Spreads the seeded chats over the last days before `now_ms` and marks one unread, so a
    /// list drawn from them shows every section. The clock goes on from `now_ms`.
    pub fn spread_over_days(&self, now_ms: i64) {
        let mut g = self.inner.lock().unwrap();
        let moved = now_ms - g.clock;
        g.clock = now_ms;
        g.fill_library();
        g.fill_brain();
        for p in g.projects.values_mut() {
            (p.created, p.updated, p.since) = (p.created + moved, p.updated + moved, p.since + moved);
            p.worked = p.worked.map(|w| w + moved);
            p.shipped = p.shipped.take().map(|(v, at)| (v, at + moved));
        }
        let ages_min: [(&str, i64); 8] = [("chat-lens", 4), ("chat-sourdough", 95), ("chat-bike", 26 * 60), ("chat-week", 4 * 24 * 60), ("chat-work", 60), ("chat-shopping", 62), ("chat-units", 3 * 24 * 60), ("chat-beds", 125)];
        for (id, minutes) in ages_min {
            if let Some(s) = g.sessions.get_mut(id) {
                s.updated = now_ms - minutes * 60_000;
                s.unread = id == "chat-sourdough";
            }
        }
    }

    /// The next `n` frames each skip a number, which a client reads as a lost frame.
    pub fn skip_numbers(&self, n: u32) {
        self.inner.lock().unwrap().gaps.store(n, Ordering::Relaxed);
    }

    /// How many connections were accepted so far.
    pub fn connects(&self) -> u32 {
        self.inner.lock().unwrap().connects
    }

    /// The next `n` answers to questions fail (`unavailable`); the question stays open.
    pub fn fail_next_answers(&self, n: u32) {
        self.inner.lock().unwrap().fail_answers = n;
    }

    /// The next `n` prompts are refused (`unavailable`), as a busy server does.
    pub fn refuse_next_prompts(&self, n: u32) {
        self.inner.lock().unwrap().refuse_prompts = n;
    }

    /// Every prompt whose text contains `marker` is refused (`unavailable`). For walks that drive
    /// the real window and cannot call into the server.
    pub fn refuse_prompts_containing(&self, marker: &str) {
        self.inner.lock().unwrap().refuse_marker = Some(marker.to_owned());
    }

    /// When on, prompts get no answer at all.
    pub fn set_silent_prompts(&self, on: bool) {
        self.inner.lock().unwrap().silent_prompts = on;
    }

    /// How many prompts arrived while [`set_silent_prompts`](Self::set_silent_prompts) was on.
    pub fn swallowed_prompts(&self) -> u32 {
        self.inner.lock().unwrap().swallowed
    }

    /// The next `n` prompts get no answer at all, and those after them do.
    pub fn lose_next_prompts(&self, n: u32) {
        self.inner.lock().unwrap().lose_prompts = n;
    }

    /// Whether some connection is attached to this session now.
    pub fn is_attached(&self, session: &str) -> bool {
        let g = self.inner.lock().unwrap();
        g.chat_of(session).is_some_and(|chat| g.conns.iter().any(|c| c.attached.contains(&chat)))
    }

    /// Switches a model off, as a profile does with a provider.
    pub fn switch_off(&self, model: &str) {
        self.inner.lock().unwrap().models_off.push(model.to_owned());
    }

    /// A chat that changes engine begins empty there, with a handoff, as on a real server.
    pub fn split_chats(&self) {
        self.inner.lock().unwrap().splits = true;
    }

    /// A chat on Kindle Code may answer with the Ember models and go back, in one session.
    pub fn own_models(&self) {
        self.inner.lock().unwrap().own_models = true;
    }

    /// Every prompt the server really ran: (chat, command id, text).
    pub fn prompts_run(&self) -> Vec<(String, String, String)> {
        self.inner.lock().unwrap().prompts_run.clone()
    }

    /// Every approval answer taken: (request id, the response object).
    pub fn answers(&self) -> Vec<(String, Value)> {
        self.inner.lock().unwrap().answers.clone()
    }

    /// How many sockets have said hello so far.
    pub fn hello_count(&self) -> u32 {
        self.inner.lock().unwrap().hello_count
    }

    /// Every attach so far: (chat, the `since` cursor it carried).
    pub fn attach_log(&self) -> Vec<(String, Option<String>)> {
        self.inner.lock().unwrap().attach_log.clone()
    }

    /// The socket's name for the session a chat lives in now (never the chat's id).
    pub fn session_of(&self, chat: &str) -> String {
        self.inner.lock().unwrap().wire_id(chat)
    }

    /// Moves a chat to a new session and tells every client, as another device picking a model
    /// on another engine does.
    pub fn move_chat(&self, chat: &str) {
        let mut g = self.inner.lock().unwrap();
        g.move_chat(chat);
        g.chat_told(chat, "updated");
    }

    /// The next `n` attaches of an idle chat get a snapshot that still says streaming, with the
    /// end of that run right behind it.
    pub fn stale_snapshots(&self, n: u32) {
        self.inner.lock().unwrap().stale_snapshots = n;
    }

    /// Prompts are taken and run, but the line drops before their answer is sent, and the
    /// server stays away until `set_paused(false)`.
    pub fn mute_prompt_answers(&self, on: bool) {
        self.inner.lock().unwrap().mute_answers = on;
    }

    /// `clear_queue` gives texts only, as a server before `queueMessages` does.
    pub fn old_queue(&self) {
        self.inner.lock().unwrap().old_queue = true;
    }

    /// Forgets which command ids were taken, as a restart of the server does.
    pub fn forget_command_ids(&self) {
        self.inner.lock().unwrap().seen_prompt_ids.clear();
    }

    /// How many sockets are open now.
    pub fn open_sockets(&self) -> usize {
        self.inner.lock().unwrap().conns.len()
    }

    /// Adds a finished message to a chat without telling anyone, as if it happened while the app was away.
    pub fn add_quiet_entry(&self, chat: &str, role: &str, text: &str) {
        self.inner.lock().unwrap().add_entry(chat, role, text, if role == "assistant" { Some("stop") } else { None });
    }

    /// Adds the chat `chat-long` with `entries` stored messages of mixed shape, for measuring.
    pub fn add_long_chat(&self, entries: usize) {
        let mut g = self.inner.lock().unwrap();
        g.sessions.insert("chat-long".to_owned(), Sess { title: "A very long chat".to_owned(), profile: "personal".to_owned(), status: "idle".to_owned(), ..Sess::default() });
        g.order.push("chat-long".to_owned());
        for n in 0..entries {
            if n % 2 == 0 {
                g.add_entry("chat-long", "user", &format!("Question {n}: what about the next thing on the list, and how long does it take?"), None);
            } else {
                let text = match n % 6 {
                    1 => format!(
                        "Answer {n}. It takes about **two hours**, give or take, and the `timer` tells you when. Some more words follow so that the paragraph wraps over a few lines on a normal window and is not just one short line."
                    ),
                    3 => format!("Answer {n}, as a list:\n\n1. First do this\n2. Then that\n3. Then wait\n\nThat is all of it."),
                    _ => format!("Answer {n}.\n\n```sh\necho \"step {n}\"\n```\n\nRun it once."),
                };
                g.add_entry("chat-long", "assistant", &text, Some("stop"));
            }
        }
    }

    /// A chat about a garden: "garlic" is in its first message, and near its end in words, a
    /// table, a fold, a chart and steps.
    pub fn add_garden_chat(&self, entries: usize) {
        let mut g = self.inner.lock().unwrap();
        g.sessions.insert("chat-garden".to_owned(), Sess { title: "The garden".to_owned(), profile: "personal".to_owned(), status: "idle".to_owned(), ..Sess::default() });
        g.order.push("chat-garden".to_owned());
        g.add_entry("chat-garden", "user", "Is GÄRLIC easy to grow?", None);
        g.add_entry("chat-garden", "assistant", "Yes. Plant it in the fall and leave it alone until summer.", Some("stop"));
        for n in 1..entries / 2 {
            g.add_entry("chat-garden", "user", &format!("Question {n}: what comes next?"), None);
            g.add_entry("chat-garden", "assistant", &format!("Answer {n}. Water the beds in the morning, look for weeds, and write down what you planted where."), Some("stop"));
        }
        let plan = "Here is the plan for the beds.\n\n| Bed | Crop | Water |\n|---|---|---|\n| North | Garlic | Weekly |\n| South | Beans | Daily |\n\n\
            Put the *garlic* in before the first frost.\n\n```details The tools\nA garlic planter and a rake.\n```\n\n\
            ```chart bar\nunit: kg\n| Crop | Harvest |\n|---|---|\n| Garlic | 4 |\n| Beans | 7 |\n```\n\n\
            ```steps Planting\n1. Loosen the soil | A hand deep\n2. Press the garlic in | The tip up\n3. Cover it | With straw\n```\n\nThat is all.";
        g.add_entry("chat-garden", "user", "Make a plan", None);
        g.add_entry("chat-garden", "assistant", plan, Some("stop"));
        for n in 1..4 {
            g.add_entry("chat-garden", "user", &format!("And then, number {n}?"), None);
            g.add_entry("chat-garden", "assistant", "Water the beds in the morning.\n\nLook for weeds.\n\nWrite down what you planted where.", Some("stop"));
        }
    }

    /// `n` copies of the long chat, as chats of their own (`chat-many-0` and on).
    pub fn copy_long_chat(&self, n: usize) {
        let mut g = self.inner.lock().unwrap();
        let Some(entries) = g.sessions.get("chat-long").map(|s| s.entries.clone()) else { return };
        for i in 0..n {
            let id = format!("chat-many-{i}");
            let made = Sess { title: format!("Long chat {}", i + 1), profile: "personal".to_owned(), status: "idle".to_owned(), entries: entries.clone(), ..Sess::default() };
            g.sessions.insert(id.clone(), made);
            g.order.push(id);
        }
    }

    /// Every request is answered `ms` later.
    pub fn answer_after(&self, ms: u64) {
        self.inner.lock().unwrap().delay = ms;
    }

    /// Replaces a chat's history (new entry ids), as a fork does: old cursors stop being valid.
    pub fn rewrite_history(&self, chat: &str, texts: &[(&str, &str)]) {
        let mut g = self.inner.lock().unwrap();
        if let Some(s) = g.sessions.get_mut(chat) {
            s.entries.clear();
        }
        for (i, (role, text)) in texts.iter().enumerate() {
            let e = g.add_entry(chat, role, text, None);
            let id = format!("{chat}-fork{}", i + 1);
            if let Some(s) = g.sessions.get_mut(chat) {
                let last = s.entries.last_mut().unwrap();
                *last = e;
                last["id"] = json!(id);
            }
        }
    }

    /// Behaves as a server from before projects.
    pub fn set_no_projects(&self, on: bool) {
        self.inner.lock().unwrap().no_projects = on;
    }

    /// Behaves as a server from before shipping in words.
    pub fn set_old_ship(&self, on: bool) {
        self.inner.lock().unwrap().old_ship = on;
    }

    /// Changes a release file of a project, which pauses its auto ship.
    pub fn change_release_file(&self, project: &str, name: &str) {
        self.inner.lock().unwrap().change_release_file(project, name);
    }

    /// Changes a file of a project behind the app's back, as a run of a chat would.
    pub fn touch_project(&self, project: &str) {
        self.inner.lock().unwrap().touch_project(project);
    }

    /// Writes a project's AGENTS.md behind the app's back.
    pub fn write_agents(&self, project: &str, text: &str) {
        self.inner.lock().unwrap().write_agents(project, text.to_owned());
    }

    /// Every search for repos, as asked.
    pub fn repo_searches(&self) -> Vec<String> {
        self.inner.lock().unwrap().repo_searches.clone()
    }

    /// Sends a frame to every connection as given, for a late or odd one.
    pub fn push_frame(&self, frame: Value) {
        self.inner.lock().unwrap().push_all(frame);
    }

    /// The projects whose checks were started, in order.
    pub fn checks_runs(&self) -> Vec<String> {
        self.inner.lock().unwrap().checks_runs.clone()
    }

    /// The server asks for a yes or no in `chat`, outside any run.
    pub fn ask(&self, chat: &str, request_id: &str, title: &str, message: &str) {
        let mut g = self.inner.lock().unwrap();
        ask_locked(&mut g, chat, request_id, title, message);
    }

    /// The same, with the request spelled out (`id` and `method` included): for a server that
    /// cut the text, or an older one that sends no `truncated`.
    pub fn ask_with(&self, chat: &str, request: Value) {
        let mut g = self.inner.lock().unwrap();
        let mut req = json!({"type":"extension_ui_request","timeout":300000});
        for (k, v) in request.as_object().cloned().unwrap_or_default() {
            req[k] = v;
        }
        ask_request(&mut g, chat, req);
    }

    /// Wakes anything waiting on an approval (used after `answers` change from outside).
    pub fn nudge(&self) {
        self.wake.notify_waiters();
    }
}

fn ask_locked(g: &mut Inner, chat: &str, request_id: &str, title: &str, message: &str) {
    // As a server after 0.26.0: the text is whole, and it says so.
    let req = json!({"type":"extension_ui_request","id":request_id,"method":"confirm","title":title,"message":message,"timeout":300000,
        "truncated":false,"detailLength":message.encode_utf16().count(),"tool":"bash","risk":"high"});
    ask_request(g, chat, req);
}

fn ask_request(g: &mut Inner, chat: &str, mut req: Value) {
    let summary = req.as_object_mut().and_then(|r| r.remove("summary")).unwrap_or(Value::Null);
    let now = g.clock;
    let request_id = req["id"].as_str().unwrap_or("").to_owned();
    let request_id = request_id.as_str();
    if let Some(s) = g.sessions.get_mut(chat) {
        s.pending_ui.push(req.clone());
        s.asked_at.insert(request_id.to_owned(), now);
        s.asked_for.insert(request_id.to_owned(), summary);
    }
    g.push(chat, json!({"v":1,"type":"pi.ui_request","sessionId":chat,"request":req}));
    let pending = g.sessions.get(chat).map(|s| s.pending_ui.clone()).unwrap_or_default();
    g.push(chat, json!({"v":1,"type":"pending_ui","sessionId":chat,"pending":pending,"changedId":request_id,"reason":"added"}));
    g.status(chat, "needs_input");
}

fn seed(g: &mut Inner) {
    /// (id, title, profile or project, its messages as (who, words)).
    type Seeded<'a> = (&'a str, &'a str, &'a str, &'a [(&'a str, &'a str)]);
    let chats: [Seeded; 5] = [
        ("chat-lens", "Camera lens research", "personal", &[
            ("user", "Which lens is better for night sky photos, a 14mm or a 24mm?"),
            ("assistant", "For wide star fields the 14mm gathers more sky, and the 24mm gives larger stars with less distortion at the edges.\n\n| Lens | Field of view | Longest exposure before trails |\n|---|---|---|\n| 14mm | 114° | 35 s |\n| 24mm | 84° | 20 s |\n\nIf you only carry one, take the **14mm**."),
        ]),
        ("chat-sourdough", "Sourdough timings", "personal", &[
            ("user", "My kitchen is cold. How long should the first rise take?"),
            ("assistant", "In a cold kitchen plan for 10 to 12 hours. Look for the dough to grow by about half and show bubbles at the edge."),
        ]),
        ("chat-bike", "Bike service checklist", "personal", &[
            ("user", "Make me a short checklist for a spring bike service."),
            ("assistant", "1. Clean and oil the chain\n2. Check brake pads\n3. Pump the tires\n4. Test every gear\n\n```sh\n# tire pressure, road bike\necho \"90 psi\"\n```"),
        ]),
        ("chat-week", "Week plan", "personal", &[("user", "Plan my week."), ("assistant", "Monday is for errands, and the rest is yours.")]),
        ("chat-work", "Quarterly plan", "work", &[("user", "Outline the quarter."), ("assistant", "Three goals, one per month.")]),
    ];
    for (id, title, profile, msgs) in chats {
        g.sessions.insert(id.to_owned(), Sess { title: title.to_owned(), profile: profile.to_owned(), status: "idle".to_owned(), ..Sess::default() });
        g.order.push(id.to_owned());
        for (role, text) in msgs {
            g.add_entry(id, role, text, if *role == "assistant" { Some("stop") } else { None });
        }
    }
    projects::seed(g);
    let in_projects: [Seeded; 3] = [
        (
            "chat-shopping",
            "Add a shopping list",
            "proj-recipes",
            &[("user", "Add a shopping list that merges the same item from two recipes."), ("assistant", "Done. The list now adds amounts for items with the same name, and each item knows its unit and aisle. The checks pass.")],
        ),
        ("chat-units", "Cups to grams", "proj-recipes", &[("user", "Convert cups to grams for flour and sugar."), ("assistant", "Added a small table for both, with a test for each.")]),
        ("chat-beds", "Beds that overlap paths", "proj-garden", &[("user", "Stop beds from overlapping the paths."), ("assistant", "I changed the layout rule, but two checks still fail. Shall I look at the row gap next?")]),
    ];
    for (id, title, project, msgs) in in_projects {
        g.sessions.insert(id.to_owned(), Sess { title: title.to_owned(), profile: "personal".to_owned(), status: "idle".to_owned(), project: Some(project.to_owned()), ..Sess::default() });
        g.order.push(id.to_owned());
        for (role, text) in msgs {
            g.add_entry(id, role, text, if *role == "assistant" { Some("stop") } else { None });
        }
    }
}

/// The invented models: id, name, a few words, effort levels, usable.
const MODELS: [(&str, &str, &str, &[&str], bool); 5] = [
    ("ember-large", "Ember Large", "Most capable", &["low", "medium", "high", "xhigh"], true),
    ("ember-medium", "Ember Medium", "Everyday work", &["low", "medium", "high"], true),
    ("ember-small", "Ember Small", "Fast, does not think", &[], true),
    ("spark-pro", "Spark Pro", "", &["low", "high"], false),
    ("kindle-code", "Kindle Code", "Runs on the other engine", &["low", "medium", "high"], true),
];

/// Kindle Code stands for the models of Claude Code: only their chats have connectors.
fn provider_of(model: &str) -> &'static str {
    if model == "kindle-code" {
        "claude-code"
    } else {
        "example"
    }
}

/// The engine a model runs on. A chat that changes engine moves to a new session.
fn engine_of(model: &str) -> &'static str {
    if model == "kindle-code" {
        "claude-code"
    } else {
        "durable"
    }
}

fn model_json(id: &str) -> Value {
    let (id, name, ..) = MODELS.iter().find(|m| m.0 == id).copied().unwrap_or(MODELS[0]);
    json!({"provider": provider_of(id), "modelId": id, "name": name})
}

type AppState = (Shared, Arc<Notify>);

/// `POST /pretend/broken` with paths, one a line: whatever begins with one of them fails from now on.
async fn break_paths(State((st, _)): State<AppState>, paths: String) -> StatusCode {
    st.lock().unwrap().broken = paths.lines().filter(|l| !l.is_empty()).map(str::to_owned).collect();
    StatusCode::NO_CONTENT
}

async fn broken(State((st, _)): State<AppState>, ask: axum::extract::Request, next: axum::middleware::Next) -> Response {
    let delay = st.lock().unwrap().delay;
    if delay > 0 {
        tokio::time::sleep(Duration::from_millis(delay)).await;
    }
    let hit = st.lock().unwrap().broken.iter().any(|b| ask.uri().path().starts_with(b.as_str()));
    if hit {
        return (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error":"internal","message":"Something went wrong"}))).into_response();
    }
    next.run(ask).await
}

fn authed(headers: &HeaderMap) -> bool {
    headers.get("authorization").and_then(|v| v.to_str().ok()).map(|v| v == format!("Bearer {TOKEN}")).unwrap_or(false)
}

fn refuse(st: &Shared, headers: &HeaderMap) -> Option<Response> {
    if st.lock().unwrap().paused {
        return Some((StatusCode::SERVICE_UNAVAILABLE, Json(json!({"error":"unavailable","message":"The server is restarting"}))).into_response());
    }
    if !authed(headers) {
        return Some((StatusCode::UNAUTHORIZED, Json(json!({"error":"unauthorized","message":"That token is not accepted"}))).into_response());
    }
    None
}

async fn server_info(State((st, _)): State<AppState>, headers: HeaderMap) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let own = i32::from(st.lock().unwrap().own_models);
    let (on, ship_chat, inbox, files, layout, widgets) = {
        let g = st.lock().unwrap();
        (i32::from(!g.no_projects), i32::from(!g.old_ship), i32::from(!g.no_inbox), i32::from(!g.attachments.off), g.layouts.feature(), g.widgets.feature())
    };
    Json(json!({"version":"0.0.0-fake","piVersion":"1.5.0","uptimeSeconds":93780,"errors":["The shed models did not answer"],"features":{"projects":on,"ship":on,"shipChat":ship_chat,"projectToChats":1,"inbox":inbox,"questions":1,"reminders":1,"connectors":1,"connectorDefault":1,"voiceModels":1,"voiceTranscribe":1,"perChatModel":false,"claudeOwnModels":own,"attachments":files,"layout":layout,"widgets":widgets,"projectCards":widgets,"chatCards":widgets,"projectTracker":1},"attachments":{"maxBytes":attach::MAX_BYTES,"perMessage":attach::PER_MESSAGE}})).into_response()
}

async fn refresh_models(State((st, _)): State<AppState>, headers: HeaderMap) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    st.lock().unwrap().refreshed += 1;
    Json(json!({"models": []})).into_response()
}

async fn models(State((st, _)): State<AppState>, headers: HeaderMap) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let (off, own) = {
        let g = st.lock().unwrap();
        (g.models_off.clone(), g.own_models)
    };
    let list: Vec<Value> = MODELS
        .iter()
        .map(|(id, name, description, levels, usable)| {
            let mut m = json!({"provider":provider_of(id),"id":id,"name":name,"description":description,"reasoning":!levels.is_empty(),"input":if id.starts_with("ember") { json!(["text", "image"]) } else { json!(["text"]) },"thinkingLevels":levels,"engine":engine_of(id),"usable":usable});
            if !usable {
                m["reason"] = json!("Sign in to Spark on the server first");
            }
            if own && provider_of(id) == "example" {
                m["inClaudeChat"] = json!(true);
            }
            if off.iter().any(|o| o == id) {
                m["usable"] = json!(false);
                m["reasonCode"] = json!("off_for_profile");
                m["reason"] = json!("Switched off for this profile");
            }
            m
        })
        .collect();
    Json(json!({ "models": list })).into_response()
}

async fn chat_sessions(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    if !g.sessions.contains_key(&id) {
        return (StatusCode::NOT_FOUND, Json(json!({"error":"not_found","message":"No such chat"}))).into_response();
    }
    let now = g.wire_id(&id);
    let all = g.stretches.get(&id).cloned().unwrap_or_else(|| vec![now.clone()]);
    let list: Vec<Value> = all.iter().map(|s| json!({"sessionId": s, "active": *s == now})).collect();
    Json(json!({"sessions": list, "handoffs": g.handoffs.get(&id).cloned().unwrap_or_default()})).into_response()
}

async fn set_chat_model(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>, Json(body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    // Another engine is another session: that takes a while, and the commands asked for meanwhile
    // are the old one's (`commands::list` answers those late).
    let other = {
        let wanted = body.get("modelId").and_then(Value::as_str).unwrap_or("");
        let g = st.lock().unwrap();
        g.engine(&id) != g.engine_with(&id, wanted)
    };
    if other {
        tokio::time::sleep(Duration::from_millis(300)).await;
    }
    let mut g = st.lock().unwrap();
    let wanted = body.get("modelId").and_then(Value::as_str).unwrap_or("");
    let Some(model) = MODELS.iter().find(|m| m.0 == wanted) else {
        return (StatusCode::BAD_REQUEST, Json(json!({"error":"bad_request","message":"No such model"}))).into_response();
    };
    if !model.4 {
        return (StatusCode::CONFLICT, Json(json!({"error":"not_signed_in","message":"Sign in to Spark on the server first"}))).into_response();
    }
    let (engine, before) = (g.engine_with(&id, wanted), g.engine(&id));
    let Some(s) = g.sessions.get_mut(&id) else {
        return (StatusCode::NOT_FOUND, Json(json!({"error":"not_found","message":"No such chat"}))).into_response();
    };
    let switched = engine != before;
    let was = s.model.clone();
    s.model = wanted.to_owned();
    if !model.3.contains(&s.effort.as_str()) {
        s.effort = String::new();
    }
    if engine == "claude-code" {
        g.on_claude.insert(id.clone());
    } else {
        g.on_claude.remove(&id);
    }
    let mut handoff = Value::Null;
    if switched {
        let from = g.wire_id(&id);
        g.move_chat(&id);
        if g.splits {
            handoff = g.hand_off(&id, &from, &was, wanted);
        }
    }
    let view = g.chat_told(&id, "updated");
    Json(json!({"chat": view, "switched": switched, "handoff": handoff})).into_response()
}

async fn chats(State((st, _)): State<AppState>, headers: HeaderMap, Query(q): Query<HashMap<String, String>>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let (list, late) = {
        let mut g = st.lock().unwrap();
        (chat_list(&g, &q), std::mem::take(&mut g.late_list))
    };
    tokio::time::sleep(Duration::from_millis(late)).await;
    Json(list).into_response()
}

fn chat_list(g: &Inner, q: &HashMap<String, String>) -> Value {
    let deleted = q.get("deleted").is_some_and(|d| d == "1");
    let mut ids: Vec<&String> = if deleted { g.sessions.iter().filter(|(_, s)| s.gone.is_some()).map(|(id, _)| id).collect() } else { g.order.iter().collect() };
    ids.retain(|id| q.get("profile").map(|p| &g.sessions[*id].profile == p).unwrap_or(true));
    ids.sort_by_key(|id| std::cmp::Reverse(g.sessions[*id].gone.unwrap_or(g.sessions[*id].updated)));
    // As on a real server: a chat nobody said anything in is in no list.
    let list: Vec<Value> = ids.into_iter().filter(|id| !g.draft(id)).map(|id| g.chat_view(id)).collect();
    json!({"chats": list, "nextBefore": null, "unreadCount": 0})
}

/// Titles first, then messages, newest first; the match is marked in UTF-16 units.
async fn search(State((st, _)): State<AppState>, headers: HeaderMap, Query(q): Query<HashMap<String, String>>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    let needle = q.get("q").map(|s| s.trim().to_lowercase()).unwrap_or_default();
    let mut results: Vec<Value> = Vec::new();
    if needle.is_empty() {
        return Json(json!({"results": results, "nextBefore": null})).into_response();
    }
    let range = |text: &str| -> Option<Value> {
        let at = text.to_lowercase().find(&needle)?;
        let start = text.get(..at)?.encode_utf16().count();
        Some(json!([[start, start + needle.encode_utf16().count()]]))
    };
    let mut ids: Vec<&String> = g.order.iter().filter(|id| q.get("profile").map(|p| &g.sessions[*id].profile == p).unwrap_or(true)).collect();
    ids.sort_by_key(|id| std::cmp::Reverse(g.sessions[*id].updated));
    for id in &ids {
        let s = &g.sessions[*id];
        if let Some(r) = range(&s.title) {
            results.push(json!({"chatId": id, "chatTitle": s.title, "kind": "chat", "snippet": s.title, "ranges": r, "ts": s.updated, "match": "title"}));
        }
    }
    for id in &ids {
        let s = &g.sessions[*id];
        for e in s.entries.iter().rev() {
            let text = e.pointer("/message/content/0/text").and_then(Value::as_str).unwrap_or("");
            if let Some(r) = range(text) {
                results.push(json!({"chatId": id, "chatTitle": s.title, "kind": "chat", "snippet": text, "ranges": r, "ts": e.pointer("/message/timestamp"), "messageId": e["id"], "match": "message"}));
            }
        }
    }
    Json(json!({"results": results, "nextBefore": null})).into_response()
}

async fn create_chat(State((st, _)): State<AppState>, headers: HeaderMap, Json(body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    g.chats_made += 1;
    let id = format!("chat-new-{}", g.chats_made);
    let ts = g.tick();
    let profile = body.get("profile").and_then(Value::as_str).unwrap_or("personal").to_owned();
    let project = body.get("project").and_then(Value::as_str).map(str::to_owned);
    if let Some(p) = &project {
        if std::mem::take(&mut g.refuse_chat) {
            return (StatusCode::CONFLICT, Json(json!({"error":"conflict","message":"This project is archived"}))).into_response();
        }
        match g.projects.get(p) {
            None => return (StatusCode::NOT_FOUND, Json(json!({"error":"not_found","message":"No such project"}))).into_response(),
            Some(p) if p.state == "cloning" => return (StatusCode::CONFLICT, Json(json!({"error":"conflict","message":"The project is still downloading"}))).into_response(),
            _ => {}
        }
    }
    let model = body.pointer("/model/modelId").and_then(Value::as_str).map(str::to_owned);
    if let Some(m) = &model {
        // A real server refuses a model of another engine without this.
        if body["perChatModel"] != json!(true) || !MODELS.iter().any(|known| known.0 == m && known.4) {
            return (StatusCode::BAD_REQUEST, Json(json!({"error":"bad_request","message":"This model cannot be used here"}))).into_response();
        }
    }
    let model = model.or_else(|| g.projects.get(project.as_ref()?)?.model.clone()).unwrap_or_default();
    let effort = body["thinking"].as_str().unwrap_or("").to_owned();
    g.sessions.insert(id.clone(), Sess { title: String::new(), profile, status: "idle".to_owned(), updated: ts, project: project.clone(), model, effort, ..Sess::default() });
    g.order.push(id.clone());
    let view = g.chat_told(&id, "created");
    if let Some(p) = &project {
        g.project_changed(p);
    }
    Json(json!({"chat": view})).into_response()
}

async fn chat(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    if !g.sessions.contains_key(&id) {
        return (StatusCode::NOT_FOUND, Json(json!({"error":"not_found","message":"No such chat"}))).into_response();
    }
    Json(json!({"chat": g.chat_view(&id), "draft": g.draft(&id)})).into_response()
}

async fn delete_chat(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    if !g.sessions.contains_key(&id) {
        return (StatusCode::NOT_FOUND, Json(json!({"error":"not_found","message":"No such chat"}))).into_response();
    }
    if std::mem::take(&mut g.refuse_delete) {
        return (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error":"internal","message":"The disk is full."}))).into_response();
    }
    // It is kept, and only in the list of deleted ones.
    g.order.retain(|c| *c != id);
    if let Some(s) = g.sessions.get_mut(&id) {
        s.gone.get_or_insert_with(connectors::now);
    }
    let view = g.told_of(&id, "deleted");
    Json(json!({"chat": view})).into_response()
}

async fn restore_chat(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let (view, late) = {
        let mut g = st.lock().unwrap();
        if !g.sessions.contains_key(&id) {
            return (StatusCode::NOT_FOUND, Json(json!({"error":"not_found","message":"No such chat"}))).into_response();
        }
        if !g.order.contains(&id) {
            g.order.push(id.clone());
        }
        if let Some(s) = g.sessions.get_mut(&id) {
            s.gone = None;
        }
        (g.told_of(&id, "restored"), std::mem::take(&mut g.late_restore))
    };
    tokio::time::sleep(Duration::from_millis(late)).await;
    Json(json!({"chat": view})).into_response()
}

async fn ws_upgrade(State((st, wake)): State<AppState>, headers: HeaderMap, up: WebSocketUpgrade) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    up.on_upgrade(move |sock| socket(sock, st, wake))
}

async fn socket(sock: WebSocket, st: Shared, wake: Arc<Notify>) {
    let (mut sink, mut stream) = sock.split();
    let (tx, mut rx) = mpsc::unbounded_channel::<Out>();
    let conn_id = CONN_IDS.fetch_add(1, Ordering::Relaxed);
    let gaps = {
        let mut g = st.lock().unwrap();
        g.conns.push(Conn { id: conn_id, tx: tx.clone(), attached: HashSet::new() });
        g.connects += 1;
        g.gaps.clone()
    };
    // What each frame asked, by its id: an answer is held against that.
    let asked: Arc<Mutex<HashMap<String, String>>> = Arc::default();
    let waiting = asked.clone();
    let writer = tokio::spawn(async move {
        let mut seq = 0u64;
        while let Some(out) = rx.recv().await {
            match out {
                Out::Frame(mut v) => {
                    seq += 1;
                    if seq > 1 && take_one(&gaps) {
                        seq += 1;
                    }
                    v["seq"] = json!(seq);
                    contract::must(contract::Contract::get().frame(&v));
                    if v["type"] == "result" && v["ok"] == true {
                        let kind = waiting.lock().unwrap().remove(v["id"].as_str().unwrap_or("")).unwrap_or_default();
                        contract::must(contract::Contract::get().answered(&kind, &v["data"]));
                    }
                    if sink.send(Message::Text(v.to_string().into())).await.is_err() {
                        break;
                    }
                }
                Out::Close(code) => {
                    let _ = sink.send(Message::Close(Some(CloseFrame { code, reason: "".into() }))).await;
                    break;
                }
            }
        }
    });
    let mut greeted = false;
    while let Some(Ok(msg)) = stream.next().await {
        let Message::Text(text) = msg else { continue };
        let Ok(m) = serde_json::from_str::<Value>(text.as_str()) else { continue };
        if !greeted && m["type"] != "hello" {
            let _ = tx.send(Out::Close(4401));
            break;
        }
        greeted = true;
        contract::must(contract::Contract::get().asked(&m));
        let kind = m["command"]["type"].as_str().or(m["type"].as_str()).unwrap_or("").to_owned();
        asked.lock().unwrap().insert(m["id"].as_str().unwrap_or("").to_owned(), kind);
        on_frame(&st, &wake, conn_id, &tx, m);
    }
    st.lock().unwrap().conns.retain(|c| c.id != conn_id);
    drop(tx);
    let _ = writer.await;
}

fn ok(tx: &mpsc::UnboundedSender<Out>, id: &Value, data: Value) {
    let _ = tx.send(Out::Frame(json!({"v":1,"type":"result","id":id,"ok":true,"data":data})));
}

fn fail(tx: &mpsc::UnboundedSender<Out>, id: &Value, code: &str, message: &str) {
    let _ = tx.send(Out::Frame(json!({"v":1,"type":"result","id":id,"ok":false,"error":{"code":code,"message":message}})));
}

fn on_frame(st: &Shared, wake: &Arc<Notify>, conn_id: u64, tx: &mpsc::UnboundedSender<Out>, m: Value) {
    let id = m["id"].clone();
    // On the socket a session has its own name; inside, it is filed under its chat.
    let wire = m["sessionId"].as_str().unwrap_or("").to_owned();
    let mut g = st.lock().unwrap();
    let sid = g.chat_of(&wire).unwrap_or_default();
    if let Some(chat) = g.left.get(&wire).cloned() {
        // A session its chat has left can still be read, but takes nothing new.
        return match m["type"].as_str().unwrap_or("") {
            "sessions.attach" => {
                g.attach_log.push((wire.clone(), m["since"].as_str().map(str::to_owned)));
                let entries = g.left_entries.get(&wire).unwrap_or(&g.sessions[&chat].entries).clone();
                ok(tx, &id, json!({"sessionId":wire,"entries":entries,"leafId":entries.last().map(|e| e["id"].clone()),"state":{},"pendingUi":[],"queue":{"steering":[],"followUp":[]},"status":"idle","replacedHistory":false}))
            }
            _ => fail(tx, &id, "pi_unavailable", "This chat has moved on. Open it again."),
        };
    }
    match m["type"].as_str().unwrap_or("") {
        "hello" => {
            g.hello_count += 1;
            let _ = tx.send(Out::Frame(json!({"v":1,"type":"hello.ok","id":id,"daemonVersion":"0.0.0-fake","piVersion":"1.5.0",
                "user":{"login":"someone"},"workspaces":["/workspace"],
                "features":{"durableSessions":true,"images":true,"chats":true,"deltaCoalesceMs":50}})));
        }
        "sessions.attach" => {
            let since = m["since"].as_str().map(str::to_owned);
            g.attach_log.push((wire.clone(), since.clone()));
            let Some(s) = g.sessions.get(&sid) else {
                return fail(tx, &id, "not_found", "no such session");
            };
            let (entries, replaced) = match &since {
                None => (s.entries.clone(), false),
                Some(cursor) => match s.entries.iter().position(|e| e["id"] == json!(cursor)) {
                    Some(i) => (s.entries[i + 1..].to_vec(), false),
                    None => (s.entries.clone(), true),
                },
            };
            let leaf = s.entries.last().map(|e| e["id"].clone()).unwrap_or(Value::Null);
            let queue = waiting_texts(s);
            let stale = s.run.is_none() && g.stale_snapshots > 0;
            let status = if stale { "streaming" } else { s.status.as_str() };
            let snapshot = json!({"sessionId":wire,"entries":entries,"leafId":leaf,"state":{"model":model_json(&s.model),"thinkingLevel": if s.effort.is_empty() { "medium" } else { s.effort.as_str() }},
                "pendingUi":s.pending_ui,"queue":{"steering":queue,"followUp":[]},
                "status":status,"replacedHistory":replaced});
            let partial = s.run.as_ref().map(|r| (r.ts, r.text.clone()));
            if let Some(c) = g.conns.iter_mut().find(|c| c.id == conn_id) {
                c.attached.insert(sid.clone());
            }
            ok(tx, &id, snapshot);
            if stale {
                g.stale_snapshots -= 1;
                let _ = tx.send(Out::Frame(json!({"v":1,"type":"pi.event","sessionId":wire,"event":{"type":"agent_settled"}})));
                let _ = tx.send(Out::Frame(json!({"v":1,"type":"sessions.status","sessionId":wire,"status":"idle","running":true})));
            }
            // Since server 1.29 an attach during a run is followed by the answer so far, from its
            // message_start (hearth-server "Attach mid-answer sends the answer from its start").
            if let Some((ts, text)) = partial {
                let _ = tx.send(Out::Frame(json!({"v":1,"type":"pi.event","sessionId":wire,
                    "event":{"type":"message_start","message":{"role":"assistant","timestamp":ts,"content":[{"type":"text","text":text}]}}})));
            }
        }
        "sessions.detach" => {
            if let Some(c) = g.conns.iter_mut().find(|c| c.id == conn_id) {
                c.attached.remove(&sid);
            }
            ok(tx, &id, json!({"sessionId": wire}));
        }
        "sessions.list" => ok(tx, &id, json!({"sessions": []})),
        "pi.ui_response" => {
            if g.fail_answers > 0 {
                g.fail_answers -= 1;
                return fail(tx, &id, "pi_unavailable", "The server is busy. Try again.");
            }
            let rid = m["response"]["id"].as_str().unwrap_or("").to_owned();
            let known = g.sessions.get_mut(&sid).map(|s| {
                let before = s.pending_ui.len();
                s.pending_ui.retain(|r| r["id"] != json!(rid));
                s.pending_ui.len() != before
            });
            if known != Some(true) {
                return fail(tx, &id, "not_found", "already answered");
            }
            g.answers.push((rid.clone(), m["response"].clone()));
            ok(tx, &id, json!({"accepted": true}));
            let pending = g.sessions[&sid].pending_ui.clone();
            let running = g.sessions[&sid].run.is_some();
            g.push(&sid, json!({"v":1,"type":"pending_ui","sessionId":sid,"pending":pending,"changedId":rid,"reason":"answered"}));
            g.status(&sid, if running { "streaming" } else { "idle" });
            wake.notify_waiters();
        }
        "pi.command" => {
            let attached = g.conns.iter().any(|c| c.id == conn_id && c.attached.contains(&sid));
            if !attached {
                return fail(tx, &id, "not_attached", "sessions.attach first");
            }
            let c = &m["command"];
            let cid = c["id"].as_str().unwrap_or("").to_owned();
            let ctype = c["type"].as_str().unwrap_or("").to_owned();
            let answer = |data: Option<Value>| {
                let mut r = json!({"id":cid,"type":"response","command":ctype,"success":true});
                if let Some(d) = data {
                    r["data"] = d;
                }
                json!({"response": r})
            };
            match ctype.as_str() {
                "prompt" => {
                    if g.silent_prompts {
                        g.swallowed += 1;
                        return;
                    }
                    if g.lose_prompts > 0 {
                        g.lose_prompts -= 1;
                        return;
                    }
                    if g.refuse_prompts > 0 {
                        g.refuse_prompts -= 1;
                        return fail(tx, &id, "pi_unavailable", "The server is busy. Try again.");
                    }
                    if let Some(marker) = &g.refuse_marker {
                        if c["message"].as_str().unwrap_or("").contains(marker.as_str()) {
                            return fail(tx, &id, "pi_unavailable", "The server is busy. Try again.");
                        }
                    }
                    if let Some((marker, ms)) = g.drop_marker.clone() {
                        if c["message"].as_str().unwrap_or("").contains(marker.as_str()) && g.dropped.insert(cid.clone()) {
                            g.paused = true;
                            for c in &g.conns {
                                let _ = c.tx.send(Out::Close(1012));
                            }
                            g.conns.clear();
                            let st = st.clone();
                            tokio::spawn(async move {
                                tokio::time::sleep(Duration::from_millis(ms)).await;
                                st.lock().unwrap().paused = false;
                            });
                            return;
                        }
                    }
                    // One command id runs once; a repeat is answered as done.
                    if g.seen_prompt_ids.contains(&cid) {
                        return ok(tx, &id, answer(None));
                    }
                    // During a run a prompt must say how it joins (steer or followUp); a bare one
                    // is refused and its id forgotten, as the real server does.
                    if g.sessions[&sid].run.is_some() && c.get("streamingBehavior").and_then(Value::as_str).is_none() {
                        let r = json!({"id":cid,"type":"response","command":ctype,"success":false,"error":"already streaming"});
                        return ok(tx, &id, json!({"response": r}));
                    }
                    let files = match attach::take(&mut g, &sid, c["attachments"].as_array().map_or(&[][..], Vec::as_slice)) {
                        Ok(files) => files,
                        Err(why) => return fail(tx, &id, "conflict", why),
                    };
                    g.seen_prompt_ids.insert(cid.clone());
                    let text = c["message"].as_str().unwrap_or("").to_owned();
                    let images = c["images"].as_array().cloned().unwrap_or_default();
                    g.prompts_run.push((sid.clone(), cid.clone(), text.clone()));
                    // A message is the answer to what waits.
                    g.settle_question(&sid, "replied", None);
                    let lost = g.mute_answers;
                    if !lost {
                        ok(tx, &id, answer(None));
                    }
                    // The line goes down with the answer on it, and stays down until unpaused.
                    if lost {
                        g.paused = true;
                        for c in &g.conns {
                            let _ = c.tx.send(Out::Close(1012));
                        }
                        g.conns.clear();
                    }
                    usage::said(&mut g, &sid, &text);
                    if g.sessions[&sid].run.is_some() {
                        let s = g.sessions.get_mut(&sid).unwrap();
                        s.queue.push((cid.clone(), text));
                        s.queued_files.insert(cid.clone(), files);
                        s.queued_images.insert(cid.clone(), images);
                        queue_update(&g, &sid);
                    } else {
                        begin_turn(&mut g, st, wake, &sid, &text, images, files);
                    }
                }
                "set_thinking_level" => {
                    let level = c["level"].as_str().unwrap_or("").to_owned();
                    let model = g.sessions[&sid].model.clone();
                    let levels = MODELS.iter().find(|m| m.0 == model).unwrap_or(&MODELS[0]).3;
                    if !levels.contains(&level.as_str()) {
                        let r = json!({"id":cid,"type":"response","command":ctype,"success":false,"error":"This model does not take that level"});
                        return ok(tx, &id, json!({"response": r}));
                    }
                    g.sessions.get_mut(&sid).unwrap().effort = level;
                    ok(tx, &id, answer(None));
                }
                "abort" => {
                    let kept = g.sessions[&sid].queue.len();
                    if let Some(r) = g.sessions.get_mut(&sid).and_then(|s| s.run.as_mut()) {
                        r.abort = true;
                    }
                    ok(tx, &id, answer(Some(json!({"queueKept": kept}))));
                    wake.notify_waiters();
                }
                "get_session_stats" => {
                    let all = usage::stats(&mut g, &sid);
                    ok(tx, &id, answer(Some(all)));
                }
                "compact" => commands::compact(&mut g, st, tx, &id, &sid, c),
                "clear_queue" => {
                    let old = g.old_queue;
                    let s = g.sessions.get_mut(&sid).unwrap();
                    let mut data = json!({"steering": waiting_texts(s), "followUp": []});
                    let messages: Vec<Value> = std::mem::take(&mut s.queue)
                        .into_iter()
                        .map(|(cid, text)| {
                            let read = text.contains("may be read");
                            let mut m = json!({"mode": "steer", "text": text, "images": s.queued_images.remove(&cid).unwrap_or_default(), "attachments": s.queued_files.remove(&cid).unwrap_or_default()});
                            if read {
                                m["mayBeRead"] = json!(true);
                            }
                            m
                        })
                        .collect();
                    if !old {
                        data["messages"] = json!(messages);
                    }
                    queue_update(&g, &sid);
                    // The line goes down with the answer on it, and stays down until unpaused.
                    if g.mute_answers {
                        g.paused = true;
                        for c in &g.conns {
                            let _ = c.tx.send(Out::Close(1012));
                        }
                        g.conns.clear();
                    } else {
                        ok(tx, &id, answer(Some(data)));
                    }
                }
                _ => ok(tx, &id, answer(None)),
            }
        }
        _ => fail(tx, &id, "unsupported", "unknown type"),
    }
}

/// What waits, in words: a message without any reads as the names of its files.
fn waiting_texts(s: &Sess) -> Vec<String> {
    let names = |id: &str| s.queued_files.get(id).into_iter().flatten().filter_map(|f| f["name"].as_str()).collect::<Vec<_>>().join(", ");
    s.queue.iter().map(|(id, t)| if t.trim().is_empty() { names(id) } else { t.clone() }).collect()
}

fn queue_update(g: &Inner, sid: &str) {
    let texts = waiting_texts(&g.sessions[sid]);
    g.event(sid, json!({"type":"queue_update","steering":texts,"followUp":[]}));
}

/// What the pretend assistant says. Keywords pick a shape so every kind of reply can be seen.
fn reply_for(text: &str) -> String {
    if let Some(reply) = rich::reply(text) {
        return reply.to_owned();
    }
    let low = text.to_lowercase();
    if low.contains("old chats") {
        "Two of them say it: [the long one](hearth://chat/chat-long/chat-long-e42), and [Bike service checklist](hearth://chat/chat-bike) in its title. [This one](hearth://chat/chat-none/x) was deleted, and [Quarterly plan](hearth://chat/chat-work/chat-work-e2) is about work.".to_owned()
    } else if low.contains("table") {
        "Here it is as a table.\n\n| Ingredient | 2 servings | 6 servings |\n|---|---|---|\n| Flour | 1 ½ cups | 4 ½ cups |\n| Butter | 2 tbsp | 6 tbsp |\n| Salt | a pinch | a pinch |\n\nA pinch stays a pinch.".to_owned()
    } else if low.contains("code") {
        "The rule lives in one place:\n\n```kotlin\nfun Amount.scale(from: Int, to: Int): Amount =\n    if (unit == Unit.PINCH) this\n    else copy(qty = qty * to / from)\n```\n\nNothing else needs to change.".to_owned()
    } else if low.contains("essay") {
        // A long answer for measuring: headings, lists, marks and code, about 4,500 words.
        let mut out = String::new();
        for n in 1..=60 {
            out.push_str(&format!("## Part {n}\n\nThe **first** point of part {n} is that a `small_value` stays small, and the [second](https://example.com/{n}) is *not* far behind it. A line with a lone [ bracket and a lone * star and a lone ` tick reads as it is written.\n\n- one item with some words in it\n- another item with `code` in it\n- a third, a little longer than the others, to wrap around\n\n"));
            if n % 10 == 0 {
                out.push_str("```sh\n# a few lines of code\nfor f in *.txt; do\n  echo \"$f\"\ndone\n```\n\n");
            }
            out.push_str("And a closing sentence that goes on for a while so that the paragraph has a fair number of words to lay out on the page before the next part begins. ");
            out.push_str("\n\n");
        }
        out
    } else if low.contains("long") {
        "This is a long answer so that there is time to stop it. ".repeat(40)
    } else {
        format!("You asked about “{}”. Here is a short answer with **one bold word** and a second sentence.", text.trim())
    }
}

/// Takes one from a count that is above zero; false when it was zero.
fn take_one(count: &std::sync::atomic::AtomicU32) -> bool {
    let mut n = count.load(Ordering::Relaxed);
    while n > 0 {
        match count.compare_exchange(n, n - 1, Ordering::Relaxed, Ordering::Relaxed) {
            Ok(_) => return true,
            Err(now) => n = now,
        }
    }
    false
}

fn begin_turn(g: &mut Inner, st: &Shared, wake: &Arc<Notify>, sid: &str, text: &str, images: Vec<Value>, files: Vec<Value>) {
    let n = images.len();
    let mut user = g.add_entry(sid, "user", text, None);
    if n > 0 {
        // The pictures are stored on the message, after its words.
        let s = g.sessions.get_mut(sid).unwrap();
        if let Some(parts) = s.entries.last_mut().and_then(|e| e.pointer_mut("/message/content")).and_then(Value::as_array_mut) {
            parts.extend(images);
        }
        user = s.entries.last().cloned().unwrap_or(user);
    }
    if !files.is_empty() {
        let s = g.sessions.get_mut(sid).unwrap();
        if let Some(message) = s.entries.last_mut().and_then(|e| e.pointer_mut("/message")) {
            message["attachments"] = json!(files);
        }
        user = s.entries.last().cloned().unwrap_or(user);
    }
    let text = &if n > 0 { format!("{text} [{n} picture{}]", if n == 1 { "" } else { "s" }) } else { text.to_owned() };
    g.event(sid, json!({"type":"entry_appended","entry":user}));
    let ts = g.tick();
    g.sessions.get_mut(sid).unwrap().run = Some(Run { text: String::new(), ts, abort: false });
    let (st, wake, sid, text) = (st.clone(), wake.clone(), sid.to_owned(), text.to_owned());
    tokio::spawn(async move { run_turn(st, wake, sid, text, ts).await });
}

async fn run_turn(st: Shared, wake: Arc<Notify>, sid: String, text: String, mut ts: i64) {
    let chunk_ms = {
        let mut g = st.lock().unwrap();
        g.status(&sid, "streaming");
        g.event(&sid, json!({"type":"agent_start"}));
        if text.to_lowercase().contains("take a while") {
            g.event(&sid, json!({"type":"run_status","text":"Bash","elapsedMs":360_000,"tool":{"callId":"call-1","name":"Bash","ageMs":4000},"subagents":1,"backgroundTasks":0}));
        }
        // Long enough to look at while it is written.
        if text.to_lowercase().contains("slowly") {
            60
        } else {
            g.chunk_ms
        }
    };
    let aborted = |st: &Shared| st.lock().unwrap().sessions[&sid].run.as_ref().map(|r| r.abort).unwrap_or(true);

    // The command runs before anything is written, as it does for real: long enough to look at.
    if text.to_lowercase().contains("take a while") {
        tokio::time::sleep(Duration::from_secs(2)).await;
    }

    // "release 9.9.0 wrong" publishes a pretend desktop release whose checksum file is
    // wrong; "right" one that matches, "unsigned" one nobody signed. For the walk through the Update section.
    if let Some(rest) = text.strip_prefix("release ") {
        if let Some((version, kind)) = rest.split_once(' ') {
            let sha = match kind {
                "right" => releases::Sha::Right,
                "unsigned" => releases::Sha::Unsigned,
                _ => releases::Sha::Wrong,
            };
            releases::add_desktop(&mut st.lock().unwrap().releases, version, format!("not a real package {version}").as_bytes(), sha);
        }
    }
    // "ask in chat-week: ls -la" raises a yes-or-no question in another chat, as a run there
    // would; "ask in chat-work to write notes.txt" one that is not a shell command.
    if let Some(rest) = text.strip_prefix("ask in ") {
        let mut g = st.lock().unwrap();
        let id = format!("ask-{ts}");
        if let Some((chat, command)) = rest.split_once(": ") {
            ask_locked(&mut g, chat, &id, "Hearth wants to: run a command", command);
        } else if let Some((chat, file)) = rest.split_once(" to write ") {
            ask_request(
                &mut g,
                chat,
                json!({"type":"extension_ui_request","id":id,"method":"confirm","title":"Hearth wants to: write a file","message":file,
                "timeout":300000,"truncated":false,"detailLength":file.encode_utf16().count(),"tool":"write","risk":"medium"}),
            );
        }
    }

    // A step that needs a yes first, when the message asks for one.
    let mut verdict: Option<bool> = None;
    if text.to_lowercase().contains("delete") {
        let call = format!("call-{ts}");
        let lower = text.to_lowercase();
        // What is asked about. "everything": a long command, whole. "cut": only part of one.
        // "older": as a server from before it said whether the text is whole. "odd": a command
        // with characters that hide or reorder what is drawn.
        let command: String = if lower.contains("everything") {
            (1..=60).map(|i| format!("rm notes/old-draft-{i:02}.txt")).collect::<Vec<_>>().join("\n")
        } else if lower.contains("cut") || lower.contains("older") {
            (1..=80).map(|i| format!("rm notes/old-draft-{i:02}.txt")).collect::<Vec<_>>().join("\n").chars().take(2000).collect()
        } else if lower.contains("odd") {
            "echo done\u{202e} ;rm -r notes\rls\u{200b} notes".to_owned()
        } else {
            "rm notes/old-draft.txt".to_owned()
        };
        let rid = format!("ask-{ts}");
        {
            let mut g = st.lock().unwrap();
            // As a real server does: the assistant message that names the call is stored first.
            let message = json!({"role":"assistant","timestamp":ts,"stopReason":"toolUse",
                "content":[{"type":"toolCall","id":call,"name":"bash","arguments":{"command":command}}]});
            g.event(&sid, json!({"type":"message_start","message":{"role":"assistant","timestamp":ts,"content":[]}}));
            g.event(&sid, json!({"type":"message_end","message":message}));
            let entry = g.store(&sid, ts, message);
            g.push(&sid, json!({"v":1,"type":"pi.event","sessionId":sid,"synthesized":true,"event":{"type":"entry_appended","entry":entry}}));
            g.event(&sid, json!({"type":"tool_execution_start","toolCallId":call,"toolName":"bash","args":{"command":command}}));
            let title = "Hearth wants to: run a command";
            if lower.contains("cut") {
                ask_request(
                    &mut g,
                    &sid,
                    json!({"type":"extension_ui_request","id":rid,"method":"confirm","title":title,"message":command,"timeout":300000,
                    "truncated":true,"detailLength":12000,"tool":"bash","risk":"high"}),
                );
            } else if lower.contains("older") {
                ask_request(&mut g, &sid, json!({"type":"extension_ui_request","id":rid,"method":"confirm","title":title,"message":command,"timeout":300000}));
            } else {
                ask_locked(&mut g, &sid, &rid, title, &command);
            }
        }
        loop {
            let waiting = wake.notified();
            {
                let g = st.lock().unwrap();
                if let Some((_, a)) = g.answers.iter().find(|(id, _)| *id == rid) {
                    verdict = Some(a["confirmed"] == json!(true));
                    break;
                }
            }
            if aborted(&st) {
                break;
            }
            waiting.await;
        }
        let mut g = st.lock().unwrap();
        let result = json!([{"type":"text","text": if verdict == Some(true) { "removed" } else { "not run" }}]);
        g.event(&sid, json!({"type":"tool_execution_end","toolCallId":call,"toolName":"bash","isError":verdict != Some(true),"result":{"content":result}}));
        let rts = g.tick();
        let entry = g.store(&sid, rts, json!({"role":"toolResult","toolCallId":call,"toolName":"bash","timestamp":rts,"isError":verdict != Some(true),"content":result}));
        g.push(&sid, json!({"v":1,"type":"pi.event","sessionId":sid,"synthesized":true,"event":{"type":"entry_appended","entry":entry}}));
        // The answer after the step is a message of its own.
        ts = g.tick();
        if let Some(r) = g.sessions.get_mut(&sid).and_then(|s| s.run.as_mut()) {
            r.ts = ts;
        }
    }

    // Commands one after the other, one of them failing, with a note between.
    if text == "Look after the garden" {
        let all = [
            ("Let me look.", "cd garden\nfor bed in beds/*; do\n  test \"$bed\" == beds/roses && echo \"$bed -> water\"\ndone"),
            ("", "cat beds/herbs.txt"),
            ("Now the shed.", "ls shed != tools"),
            ("", "date +%A"),
            ("", "water beds/roses --minutes 5"),
        ];
        for (i, (said, command)) in all.into_iter().enumerate() {
            let call = format!("garden-{ts}-{i}");
            {
                let mut g = st.lock().unwrap();
                let mut content = Vec::new();
                if !said.is_empty() {
                    content.push(json!({"type":"text","text":said}));
                }
                content.push(json!({"type":"toolCall","id":call,"name":"bash","arguments":{"command":command}}));
                let message = json!({"role":"assistant","timestamp":ts,"stopReason":"toolUse","content":content});
                g.event(&sid, json!({"type":"message_start","message":{"role":"assistant","timestamp":ts,"content":[]}}));
                g.event(&sid, json!({"type":"message_end","message":message}));
                let entry = g.store(&sid, ts, message);
                g.push(&sid, json!({"v":1,"type":"pi.event","sessionId":sid,"synthesized":true,"event":{"type":"entry_appended","entry":entry}}));
                g.event(&sid, json!({"type":"tool_execution_start","toolCallId":call,"toolName":"bash","args":{"command":command}}));
            }
            tokio::time::sleep(Duration::from_millis(if i == 4 { 2500 } else { 50 })).await;
            let mut g = st.lock().unwrap();
            let result = json!([{"type":"text","text":"ok"}]);
            g.event(&sid, json!({"type":"tool_execution_end","toolCallId":call,"toolName":"bash","isError":i == 2,"result":{"content":result}}));
            let rts = g.tick();
            let entry = g.store(&sid, rts, json!({"role":"toolResult","toolCallId":call,"toolName":"bash","timestamp":rts,"isError":i == 2,"content":result}));
            g.push(&sid, json!({"v":1,"type":"pi.event","sessionId":sid,"synthesized":true,"event":{"type":"entry_appended","entry":entry}}));
            ts = g.tick();
            if let Some(r) = g.sessions.get_mut(&sid).and_then(|s| s.run.as_mut()) {
                r.ts = ts;
            }
        }
    }

    // "lay out ..." gives the profile's Home and side menu another layout, by a tool as the agent does.
    if let Some(what) = text.strip_prefix("lay out ") {
        ts = layouts::by_agent(&mut st.lock().unwrap(), &sid, what, ts);
    }

    // "show a live card" and the like: a tool makes it, the answer has it.
    let shown = chat_cards::by_agent(&mut st.lock().unwrap(), &sid, &text, ts);
    if let Some((after, _)) = &shown {
        ts = *after;
    }

    // Three subagents, as the server tells about them while they work.
    if text == "Ask three helpers" {
        let all = [
            ("Read the garden notes", json!({"state":"done","elapsedMs":392000,"result":"Four beds, two of them empty."})),
            ("Check the links", json!({"state":"failed","elapsedMs":41000,"error":"The site did not answer."})),
            ("Draw a plan of the beds", json!({"state":"running","elapsedMs":134000,"step":"Measuring the second bed"})),
        ];
        let g = st.lock().unwrap();
        for (i, (what, status)) in all.into_iter().enumerate() {
            let call = format!("sub-{ts}-{i}");
            g.event(&sid, json!({"type":"tool_execution_start","toolCallId":call,"toolName":"task","args":{}}));
            let mut event = json!({"type":"subagent_status","callId":call,"description":what});
            event.as_object_mut().unwrap().extend(status.as_object().unwrap().clone());
            g.event(&sid, event);
        }
    }

    let full = match verdict {
        Some(true) => "Done. The old draft is gone.".to_owned(),
        Some(false) => "I left it alone.".to_owned(),
        None => shown.map_or_else(|| reply_for(&text), |s| s.1),
    };
    {
        let g = st.lock().unwrap();
        g.event(&sid, json!({"type":"message_start","message":{"role":"assistant","timestamp":ts,"content":[]}}));
        g.event(&sid, json!({"type":"message_update","assistantMessageEvent":{"type":"text_start","contentIndex":0}}));
    }
    let words: Vec<&str> = full.split_inclusive(' ').collect();
    let mut said = String::new();
    let mut stopped = false;
    for chunk in words.chunks(3) {
        if aborted(&st) {
            stopped = true;
            break;
        }
        let piece = chunk.concat();
        said.push_str(&piece);
        {
            let mut g = st.lock().unwrap();
            if let Some(r) = g.sessions.get_mut(&sid).and_then(|s| s.run.as_mut()) {
                r.text = said.clone();
            }
            g.event(&sid, json!({"type":"message_update","assistantMessageEvent":{"type":"text_delta","contentIndex":0,"delta":piece}}));
        }
        tokio::time::sleep(Duration::from_millis(chunk_ms)).await;
    }
    {
        let mut g = st.lock().unwrap();
        let stop = if stopped { "aborted" } else { "stop" };
        g.event(&sid, json!({"type":"message_end","message":{"role":"assistant","timestamp":ts,"stopReason":stop,"usage":{"output":said.len() / 4},"content":[{"type":"text","text":said}]}}));
        // The stored entry carries the same timestamp as the streamed message: that is how a client pairs them.
        let own = g.own_models;
        let entry = {
            let s = g.sessions.get_mut(&sid).unwrap();
            let parent = s.entries.last().map(|e| e["id"].clone()).unwrap_or(Value::Null);
            let id = format!("{sid}-e{}", s.entries.len() + 1);
            let mut e = json!({"type":"message","id":id,"parentId":parent,"timestamp":iso(ts),
                "message":{"role":"assistant","timestamp":ts,"stopReason":stop,"content":[{"type":"text","text":said}]}});
            if own {
                (e["message"]["provider"], e["message"]["model"]) = (json!(provider_of(&s.model)), json!(s.model));
            }
            s.entries.push(e.clone());
            s.updated = ts;
            s.run = None;
            e
        };
        g.event(&sid, json!({"type":"agent_end"}));
        g.event(&sid, json!({"type":"agent_settled","subagentsRunning":if text == "Ask three helpers" { 1 } else { 0 }}));
        g.push(&sid, json!({"v":1,"type":"pi.event","sessionId":sid,"synthesized":true,"event":{"type":"entry_appended","entry":entry}}));
        g.status(&sid, "idle");
        g.chat_told(&sid, "updated");
        // A run in a project's chat that was asked to change a file leaves one changed.
        if text == "refuse a file change" {
            g.refuse_file_changes(1);
        } else if text == "refuse a brain change" {
            g.refuse_brain_changes(1);
        } else if text == "move the tools" {
            g.move_the_tools();
        } else if text == "fill the inbox" {
            g.fill_inbox();
        } else if text == "a connector asks" {
            g.connector_asks();
            // The next answer in a chat is refused once, whatever was refused before.
            g.fail_answers = 1;
        } else if text == "questions come" {
            g.questions_come();
        } else if text == "remind me" {
            g.remind("Call the bank\nand ask about the card", 0);
        } else if text == "remind me late" {
            g.remind("Water the seedlings", 26 * 3_600_000);
        } else if text == "refuse an answer" {
            g.asked.refuse = true;
        } else if text == "refuse a chat" {
            g.refuse_chat = true;
        } else if text == "the next list is late" {
            g.late_list = 2500;
        } else if text == "the next restore is late" {
            g.late_restore = 2500;
        } else if text == "keep the next chat" {
            g.refuse_delete = true;
        } else if text == "somebody is first" {
            g.first_with("Peas");
        } else if text == "the inbox runs out" {
            g.run_out();
        } else if text == "empty the inbox" {
            g.empty_inbox();
        }
        if let Some(project) = g.sessions[&sid].project.clone().filter(|_| text.to_lowercase().contains("change a file")) {
            g.touch_project(&project);
        }
        if let Some(project) = g.sessions[&sid].project.clone().filter(|_| text.to_lowercase().contains("change the workflow")) {
            g.change_release_file(&project, ".github/workflows/release.yml");
        }
        if let Some(project) = g.sessions[&sid].project.clone().filter(|_| text.to_lowercase().contains("edit the agents file")) {
            g.write_agents(&project, "# Recipe box\n\nA run of the chat wrote this.\n".to_owned());
        }
        let s = g.sessions.get_mut(&sid).unwrap();
        if s.queue.is_empty() {
            return;
        }
        // A waiting message goes on as the next turn, once. In one step with leaving the queue:
        // who asks in between must find it in one of the two places.
        let (id, text) = s.queue.remove(0);
        queue_update(&g, &sid);
        let files = g.sessions.get_mut(&sid).and_then(|s| s.queued_files.remove(&id)).unwrap_or_default();
        let images = g.sessions.get_mut(&sid).and_then(|s| s.queued_images.remove(&id)).unwrap_or_default();
        begin_turn(&mut g, &st, &wake, &sid, &text, images, files);
    }
}
