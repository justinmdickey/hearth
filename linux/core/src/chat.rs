//! One open chat: attach, catch up, send, Stop, approvals.
//!
//! [`Chat::open`] spawns a task that owns the chat's [`Transcript`]. The screen reads
//! [`ChatView`]s from a watch channel and sends plain commands; it never touches the wire.
//!
//! Rules it keeps (from `docs/backend/PROTOCOL.md`):
//!
//! - until the server answers the attach, what is shown is the saved copy and says so
//! - every reconnect and every lost frame is answered with an attach from the last stored
//!   entry, so only what is new is fetched
//! - a message keeps ONE command id for all its retries; one the server took and then dropped
//!   gets a new one
//! - a message the server refused or never answered is handed back for the message box
//!   ([`ChatView::returned`]); if it turns out to have arrived after all it is taken back out
//!   ([`ChatView::retracted`])
//! - the first answer to a question wins; ours may not be it, so the question only goes when
//!   the server says so

use std::collections::{HashMap, HashSet};
use std::sync::Arc;
use std::time::Duration;

use serde_json::{json, Value};
use tokio::sync::{broadcast, mpsc, watch};

use crate::cache::{Cache, SavedChat};
use crate::ids;
use crate::json::JsonExt;
use crate::link::{Link, LinkState};
use crate::api::ModelRef;
use crate::pictures::Picture;
use crate::transcript::{Approval, Item, Status, Transcript};
use crate::wire::{Push, WireError};

/// Where what is on screen came from.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Source {
    /// Nothing yet: no saved copy and no answer from the server.
    Loading,
    /// The copy saved on this computer at the given time (ms since 1970). The server has not answered yet.
    SavedCopy { saved_at: i64 },
    /// The server's state.
    Server,
}

/// Where one of the person's own messages stands.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum OutState {
    /// On its way; no answer yet.
    Sending,
    /// The server took it; it will show up in the conversation.
    Sent,
    /// The server took it and it waits behind the current run.
    Waiting,
    /// A Stop dropped it. It can be sent again.
    NotSent,
    /// Typed without a connection: it waits here and goes out by itself, under the same id,
    /// when the connection is back. It can be canceled until then.
    Offline,
}

/// One of the person's messages that is not a stored entry yet.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Outgoing {
    /// The command id it is sent with.
    pub id: String,
    /// Its words.
    pub text: String,
    /// The pictures on it.
    pub images: Vec<Picture>,
    /// Where it stands.
    pub state: OutState,
}

/// Everything the screen needs to draw one chat.
#[derive(Clone, Debug, PartialEq)]
pub struct ChatView {
    /// The conversation, oldest first.
    pub items: Vec<Item>,
    /// What the chat is doing.
    pub status: Status,
    /// True while a run is going (Stop makes sense).
    pub running: bool,
    /// Questions the server waits on.
    pub approvals: Vec<Approval>,
    /// The person's messages that are not stored yet, in the order sent.
    pub outbox: Vec<Outgoing>,
    /// Messages waiting behind the run that were sent from elsewhere (another device).
    pub queued_elsewhere: Vec<String>,
    /// Where what is shown came from.
    pub source: Source,
    /// One plain line about the last thing that went wrong, if any.
    pub notice: Option<String>,
    /// A message that came back for the box: a serial number (so the same text twice is two events) and its words.
    pub returned: Option<(u64, String)>,
    /// The pictures of the message that came back, to go beside the box again.
    pub returned_pictures: Vec<Picture>,
    /// A returned message that arrived after all and should leave the box again.
    pub retracted: Option<(u64, String)>,
    /// More than 0 when the run paused for subagents and goes on by itself.
    pub waiting_subagents: i64,
    /// The model the chat runs on, once the server said.
    pub model: Option<ModelRef>,
    /// The effort level, once the server said. Empty when unknown.
    pub effort: String,
}

impl ChatView {
    fn empty() -> ChatView {
        ChatView {
            items: Vec::new(),
            status: Status::Idle,
            running: false,
            approvals: Vec::new(),
            outbox: Vec::new(),
            queued_elsewhere: Vec::new(),
            source: Source::Loading,
            notice: None,
            returned: None,
            returned_pictures: Vec::new(),
            retracted: None,
            waiting_subagents: 0,
            model: None,
            effort: String::new(),
        }
    }
}

/// An answer to a question.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Answer {
    /// Yes or no to a `confirm`.
    Confirm(bool),
    /// The choice of a `select`, or the text of an `input`.
    Value(String),
    /// Dismiss the question.
    Cancel,
}

/// Timings of a chat. The defaults are for real use; tests shorten them.
#[derive(Clone, Debug)]
pub struct ChatOptions {
    /// How long a sent message may wait for the server's answer before it is handed back.
    pub send_timeout: Duration,
}

impl Default for ChatOptions {
    fn default() -> Self {
        ChatOptions { send_timeout: Duration::from_secs(20) }
    }
}

enum Cmd {
    Send(String, Vec<Picture>),
    Stop,
    Answer(String, Answer),
    Retry(String),
    DismissNotice,
    Cancel(String),
    SetEffort(String),
    KnowModel(ModelRef),
    Close,
}

/// What a request was for.
enum Await {
    Attached(u64),
    Prompt { id: String, text: String, busy: bool },
    Abort { waiting: Vec<String> },
    Answer,
    Effort { before: String },
}

enum Done {
    Attached(u64, Result<Value, WireError>),
    Prompt { id: String, text: String, busy: bool, result: Result<Value, WireError> },
    Abort { waiting: Vec<String>, result: Result<Value, WireError> },
    Answer(Result<Value, WireError>),
    Effort { before: String, result: Result<Value, WireError> },
}

/// A handle on an open chat. Dropping every handle closes it.
#[derive(Clone)]
pub struct Chat {
    cmd: mpsc::UnboundedSender<Cmd>,
    view: watch::Receiver<Arc<ChatView>>,
    id: String,
}

impl Chat {
    /// Opens `chat_id` over `link`. `server` is the address text the saved copy is filed under.
    pub fn open(rt: &tokio::runtime::Handle, link: Link, server: &str, chat_id: &str, cache: Option<Cache>, options: ChatOptions) -> Chat {
        let (cmd_tx, cmd_rx) = mpsc::unbounded_channel();
        let (view_tx, view_rx) = watch::channel(Arc::new(ChatView::empty()));
        let task = Task {
            pushes: link.subscribe(),
            link_state: link.state(),
            link,
            server: server.to_owned(),
            chat: chat_id.to_owned(),
            cache,
            options,
            cmd_rx,
            awaiting: HashMap::new(),
            view: view_tx,
            transcript: Transcript::new(),
            source: Source::Loading,
            attached: false,
            attach_serial: 0,
            outbox: Vec::new(),
            unanswered: HashMap::new(),
            notice: None,
            returned: None,
            returned_pictures: Vec::new(),
            retracted: None,
            serial: 0,
            model: None,
            effort: String::new(),
            tried: HashSet::new(),
            kept: Vec::new(),
            rt: rt.clone(),
        };
        rt.spawn(task.run());
        Chat { cmd: cmd_tx, view: view_rx, id: chat_id.to_owned() }
    }

    /// The chat's id.
    pub fn id(&self) -> &str {
        &self.id
    }

    /// The view, to read now or to wait on.
    pub fn view(&self) -> watch::Receiver<Arc<ChatView>> {
        self.view.clone()
    }

    /// Sends a message. During a run it waits behind it.
    pub fn send(&self, text: &str) {
        let _ = self.cmd.send(Cmd::Send(text.to_owned(), Vec::new()));
    }

    /// Stops the current run. Messages that wait are sent on as the next turn.
    pub fn stop(&self) {
        let _ = self.cmd.send(Cmd::Stop);
    }

    /// Answers a question by its request id.
    pub fn answer(&self, request_id: &str, answer: Answer) {
        let _ = self.cmd.send(Cmd::Answer(request_id.to_owned(), answer));
    }

    /// Sends a "Not sent" message again, by its command id.
    pub fn retry(&self, id: &str) {
        let _ = self.cmd.send(Cmd::Retry(id.to_owned()));
    }

    /// Clears the notice line.
    /// Sets the effort level. The view shows it at once and goes back if the server refuses.
    pub fn set_effort(&self, level: &str) {
        let _ = self.cmd.send(Cmd::SetEffort(level.to_owned()));
    }

    /// Tells the chat which model it runs on (after a switch, or from the chat list).
    pub fn know_model(&self, model: ModelRef) {
        let _ = self.cmd.send(Cmd::KnowModel(model));
    }

    /// Sends words with pictures. Either may be empty, not both.
    pub fn send_with(&self, text: &str, images: Vec<Picture>) {
        let _ = self.cmd.send(Cmd::Send(text.to_owned(), images));
    }

    /// Takes back a message that still waits for the connection. Its words return to the box.
    pub fn cancel(&self, id: &str) {
        let _ = self.cmd.send(Cmd::Cancel(id.to_owned()));
    }

    pub fn dismiss_notice(&self) {
        let _ = self.cmd.send(Cmd::DismissNotice);
    }

    /// Closes the chat: detaches and saves the copy.
    pub fn close(&self) {
        let _ = self.cmd.send(Cmd::Close);
    }
}

struct Task {
    link: Link,
    link_state: watch::Receiver<LinkState>,
    pushes: broadcast::Receiver<Push>,
    server: String,
    chat: String,
    cache: Option<Cache>,
    options: ChatOptions,
    cmd_rx: mpsc::UnboundedReceiver<Cmd>,
    /// Requests whose answer has not come, by the token it will carry. Answers arrive among
    /// the pushes, in the order the server sent them.
    awaiting: HashMap<u64, Await>,
    view: watch::Sender<Arc<ChatView>>,
    transcript: Transcript,
    source: Source,
    attached: bool,
    attach_serial: u64,
    outbox: Vec<Outgoing>,
    /// Messages handed back to the box, by their words, with the id a resend must reuse.
    unanswered: HashMap<String, String>,
    notice: Option<String>,
    returned: Option<(u64, String)>,
    returned_pictures: Vec<Picture>,
    retracted: Option<(u64, String)>,
    serial: u64,
    model: Option<ModelRef>,
    effort: String,
    /// Ids that went out at least once: the server may have taken them even with no answer.
    tried: HashSet<String>,
    /// The waiting messages as last written to disk.
    kept: Vec<(String, String, Vec<Picture>)>,
    rt: tokio::runtime::Handle,
}

fn now_ms() -> i64 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_millis() as i64).unwrap_or(0)
}

impl Task {
    async fn run(mut self) {
        if let Some(saved) = self.cache.as_ref().and_then(|c| c.load(&self.server, &self.chat)) {
            self.source = Source::SavedCopy { saved_at: saved.saved_at };
            self.transcript = Transcript::from_entries(saved.entries);
        }
        // Messages typed without a connection in an earlier run wait again, each under its own id.
        if let Some(cache) = &self.cache {
            self.kept = cache.load_queue(&self.server, &self.chat);
            self.outbox = self.kept.iter().map(|(id, text, images)| Outgoing { id: id.clone(), text: text.clone(), images: images.clone(), state: OutState::Offline }).collect();
        }
        let online = self.link_state.borrow_and_update().is_online();
        if online {
            self.attach();
        }
        self.publish();
        loop {
            tokio::select! {
                cmd = self.cmd_rx.recv() => match cmd {
                    Some(Cmd::Close) | None => break,
                    Some(cmd) => self.on_cmd(cmd),
                },
                changed = self.link_state.changed() => {
                    if changed.is_err() {
                        break;
                    }
                    let online = self.link_state.borrow_and_update().is_online();
                    if online {
                        self.attach();
                    } else {
                        self.attached = false;
                    }
                }
                push = self.pushes.recv() => match push {
                    Ok(push) => self.on_push(push),
                    // We fell behind and frames were skipped, answers perhaps among them: what was
                    // asked counts as unanswered, and the chat catches up from the last stored entry.
                    Err(broadcast::error::RecvError::Lagged(_)) => {
                        let tokens: Vec<u64> = self.awaiting.keys().copied().collect();
                        for token in tokens {
                            self.on_answer(token, Err(WireError::Offline));
                        }
                        self.attach();
                    }
                    Err(broadcast::error::RecvError::Closed) => break,
                },
            }
            self.publish();
        }
        self.save();
        let link = self.link.clone();
        let chat = self.chat.clone();
        self.rt.spawn(async move {
            let _ = link.request("sessions.detach", Some(&chat), json!({})).await;
        });
    }

    fn publish(&mut self) {
        let waiting: Vec<(String, String, Vec<Picture>)> = self.outbox.iter().filter(|o| o.state == OutState::Offline).map(|o| (o.id.clone(), o.text.clone(), o.images.clone())).collect();
        if waiting != self.kept {
            if let Some(cache) = &self.cache {
                cache.save_queue(&self.server, &self.chat, &waiting);
            }
            self.kept = waiting;
        }
        let mine: Vec<&str> = self.outbox.iter().map(|o| o.text.as_str()).collect();
        let mut queued_elsewhere = Vec::new();
        let mut used = vec![false; mine.len()];
        for q in self.transcript.queue() {
            match mine.iter().enumerate().find(|(i, t)| !used[*i] && **t == q.as_str()) {
                Some((i, _)) => used[i] = true,
                None => queued_elsewhere.push(q.clone()),
            }
        }
        let view = ChatView {
            items: self.transcript.items(),
            status: self.transcript.status(),
            running: self.transcript.running(),
            approvals: self.transcript.approvals().to_vec(),
            outbox: self.outbox.clone(),
            queued_elsewhere,
            source: self.source,
            notice: self.notice.clone(),
            returned: self.returned.clone(),
            returned_pictures: self.returned_pictures.clone(),
            retracted: self.retracted.clone(),
            waiting_subagents: self.transcript.waiting_subagents(),
            model: self.model.clone(),
            effort: self.effort.clone(),
        };
        self.view.send_if_modified(|current| {
            if **current == view {
                false
            } else {
                *current = Arc::new(view);
                true
            }
        });
    }

    fn save(&self) {
        if self.source != Source::Server {
            return;
        }
        if let Some(cache) = &self.cache {
            let saved = SavedChat {
                entries: self.transcript.entries().to_vec(),
                last_entry_id: self.transcript.last_entry_id().map(str::to_owned),
                saved_at: now_ms(),
            };
            cache.save(&self.server, &self.chat, &saved);
        }
    }

    fn attach(&mut self) {
        self.attach_serial += 1;
        let serial = self.attach_serial;
        let extra = match self.transcript.last_entry_id() {
            Some(since) => json!({ "since": since }),
            None => json!({}),
        };
        self.ask("sessions.attach", extra, self.link.request_timeout(), Await::Attached(serial));
    }

    /// Sends a request; its answer comes back through [`on_answer`](Self::on_answer).
    fn ask(&mut self, kind: &str, extra: Value, timeout: Duration, what: Await) {
        let token = self.link.request_ordered(kind, Some(&self.chat), extra, timeout);
        self.awaiting.insert(token, what);
    }

    /// Sends a pi command.
    fn command(&mut self, command: Value, timeout: Duration, what: Await) {
        self.ask("pi.command", json!({ "command": command }), timeout, what);
    }

    fn on_answer(&mut self, token: u64, result: Result<Value, WireError>) {
        let Some(what) = self.awaiting.remove(&token) else { return };
        let command = |r: Result<Value, WireError>| r.and_then(|data| crate::wire::command_outcome(&data));
        self.on_done(match what {
            Await::Attached(serial) => Done::Attached(serial, result),
            Await::Prompt { id, text, busy } => Done::Prompt { id, text, busy, result: command(result) },
            Await::Abort { waiting } => Done::Abort { waiting, result: command(result) },
            Await::Answer => Done::Answer(result),
            Await::Effort { before } => Done::Effort { before, result: command(result) },
        });
    }

    /// The person's messages that were just stored leave the outbox; one that had been handed
    /// back leaves the box again.
    fn arrived(&mut self, texts: Vec<String>) {
        for text in texts {
            // One that never left this machine cannot be the one that was stored.
            let tried = &self.tried;
            if let Some(i) = self.outbox.iter().position(|o| o.text == text && o.state != OutState::NotSent && (o.state != OutState::Offline || tried.contains(&o.id))) {
                self.outbox.remove(i);
            } else if self.unanswered.remove(&text).is_some() {
                self.serial += 1;
                self.retracted = Some((self.serial, text));
            }
        }
    }

    fn hand_back(&mut self, id: String, text: String, why: String) {
        let images = self.outbox.iter().find(|o| o.id == id).map(|o| o.images.clone()).unwrap_or_default();
        self.outbox.retain(|o| o.id != id);
        if images.is_empty() {
            self.unanswered.insert(text.clone(), id);
        }
        self.returned_pictures = images;
        self.serial += 1;
        self.returned = Some((self.serial, text));
        self.notice = Some(why);
    }

    fn on_push(&mut self, push: Push) {
        match push {
            Push::Event { session, event } if session == self.chat => {
                let effect = self.transcript.apply_event(&event);
                self.arrived(effect.user_texts);
                if effect.settled {
                    // Whatever was sent and taken is in the conversation now or will be stored next.
                    self.save();
                }
            }
            Push::UiRequest { session, request } if session == self.chat => self.transcript.add_request(&request),
            Push::PendingUi { session, pending } if session == self.chat => self.transcript.set_pending(&pending),
            Push::Status { session, status } if session == self.chat => self.transcript.set_status(&status),
            Push::Answer { token, result } => self.on_answer(token, result),
            Push::Lost => self.attach(),
            _ => {}
        }
    }

    fn on_cmd(&mut self, cmd: Cmd) {
        match cmd {
            Cmd::Send(text, images) => {
                let text = text.trim().to_owned();
                if text.is_empty() && images.is_empty() {
                    return;
                }
                // One id for the whole life of a message: a resend of words that came back reuses
                // theirs. With pictures it is a new message (as on the phone): the words alone do
                // not say it is the same one.
                let id = if images.is_empty() { self.unanswered.remove(&text) } else { None }.unwrap_or_else(ids::message_id);
                self.notice = None;
                // No connection: it waits in the conversation and goes out when there is one.
                // The same while an earlier message is still on its way: whether this one starts a
                // run or joins one is only known once that one is answered.
                if !self.attached || !self.link_state.borrow().is_online() || self.outbox.iter().any(|o| matches!(o.state, OutState::Offline | OutState::Sending)) {
                    self.outbox.push(Outgoing { id, text, images, state: OutState::Offline });
                    self.flush();
                    return;
                }
                self.prompt(id, text, images);
            }
            Cmd::Retry(id) => {
                // The server took the first one and a Stop dropped it: this is a new message to it.
                if let Some(i) = self.outbox.iter().position(|o| o.id == id && o.state == OutState::NotSent) {
                    let o = self.outbox.remove(i);
                    if !self.attached {
                        self.outbox.push(Outgoing { id: ids::message_id(), text: o.text, images: o.images, state: OutState::Offline });
                    } else {
                        self.prompt(ids::message_id(), o.text, o.images);
                    }
                }
            }
            Cmd::Stop => {
                let waiting: Vec<String> = self.outbox.iter().filter(|o| o.state == OutState::Waiting).map(|o| o.id.clone()).collect();
                self.command(json!({"id": ids::command_id("abort"), "type": "abort"}), Duration::from_secs(20), Await::Abort { waiting });
            }
            Cmd::Answer(request_id, answer) => {
                let mut response = json!({"type": "extension_ui_response", "id": request_id});
                match answer {
                    Answer::Confirm(yes) => response["confirmed"] = json!(yes),
                    Answer::Value(v) => response["value"] = json!(v),
                    Answer::Cancel => response["cancelled"] = json!(true),
                }
                self.ask("pi.ui_response", json!({ "response": response }), self.link.request_timeout(), Await::Answer);
            }
            Cmd::DismissNotice => self.notice = None,
            Cmd::Cancel(id) => {
                // Only one that still waits here; its words go back to the box, with its id.
                if let Some(i) = self.outbox.iter().position(|o| o.id == id && o.state == OutState::Offline) {
                    let o = self.outbox.remove(i);
                    if o.images.is_empty() {
                        self.unanswered.insert(o.text.clone(), o.id);
                    }
                    self.serial += 1;
                    self.returned = Some((self.serial, o.text));
                    self.returned_pictures = o.images;
                }
            }
            Cmd::KnowModel(model) => self.model = Some(model),
            Cmd::SetEffort(level) => {
                // Shown at once; put back if the server says no.
                let before = std::mem::replace(&mut self.effort, level.clone());
                let command = json!({"id": ids::command_id("effort"), "type": "set_thinking_level", "level": level});
                self.command(command, Duration::from_secs(20), Await::Effort { before });
            }
            Cmd::Close => {}
        }
    }

    /// Sends the oldest waiting message, when there is a connection and nothing else is on its
    /// way. One at a time, so they arrive in the order they were typed.
    fn flush(&mut self) {
        if !self.attached || !self.link_state.borrow().is_online() || self.outbox.iter().any(|o| o.state == OutState::Sending) {
            return;
        }
        if let Some(o) = self.outbox.iter_mut().find(|o| o.state == OutState::Offline) {
            o.state = OutState::Sending;
            let (id, text) = (o.id.clone(), o.text.clone());
            self.dispatch(id, text);
        }
    }

    fn prompt(&mut self, id: String, text: String, images: Vec<Picture>) {
        self.outbox.push(Outgoing { id: id.clone(), text: text.clone(), images, state: OutState::Sending });
        self.dispatch(id, text);
    }

    fn dispatch(&mut self, id: String, text: String) {
        let busy = self.transcript.running();
        self.tried.insert(id.clone());
        let mut command = json!({"id": id, "type": "prompt", "message": text});
        if let Some(o) = self.outbox.iter().find(|o| o.id == id).filter(|o| !o.images.is_empty()) {
            command["images"] = Value::Array(o.images.iter().map(Picture::to_json).collect());
        }
        if busy {
            command["streamingBehavior"] = json!("steer");
        }
        self.command(command, self.options.send_timeout, Await::Prompt { id, text, busy });
    }

    fn on_done(&mut self, done: Done) {
        match done {
            Done::Attached(serial, _) if serial != self.attach_serial => {}
            Done::Attached(_, Ok(snapshot)) => {
                let effect = self.transcript.apply_snapshot(&snapshot);
                // The session's own state names the model and effort it runs with.
                let state = snapshot.get("state").cloned().unwrap_or(Value::Null);
                if let Some(model) = state.get("model").and_then(ModelRef::from_json) {
                    // Keep a nicer name learnt from the list when it is the same model.
                    let keep = self.model.as_ref().filter(|m| m.same(&model) && !m.name.is_empty()).cloned();
                    self.model = Some(keep.unwrap_or(model));
                }
                if let Some(level) = state.str_at("thinkingLevel") {
                    self.effort = level.to_owned();
                }
                self.attached = true;
                self.source = Source::Server;
                self.arrived(effect.user_texts);
                if self.notice.as_deref() == Some(WireError::Offline.plain().as_str()) {
                    self.notice = None;
                }
                self.save();
                self.flush();
            }
            Done::Attached(_, Err(WireError::Offline)) => self.attached = false,
            Done::Attached(_, Err(e)) => {
                self.attached = false;
                self.notice = Some(e.plain());
            }
            Done::Prompt { id, busy, result: Ok(_), .. } => {
                // It may already be stored (and gone from the outbox); then there is nothing to mark.
                if let Some(o) = self.outbox.iter_mut().find(|o| o.id == id) {
                    o.state = if busy { OutState::Waiting } else { OutState::Sent };
                }
                // The server answers before it says that a run began (PROTOCOL 11.1). The answer
                // is in its place among the pushes, so nothing later can have ended that run yet:
                // the chat is running from here, and the next message goes as one that joins it.
                if !busy {
                    self.transcript.begin_run();
                }
                self.flush();
            }
            // The connection went while it was on its way: it waits and goes again under the same
            // id, which the server runs once however often it hears it.
            Done::Prompt { id, result: Err(WireError::Offline), .. } => {
                if let Some(o) = self.outbox.iter_mut().find(|o| o.id == id) {
                    o.state = OutState::Offline;
                }
            }
            Done::Prompt { id, text, result: Err(e), .. } => {
                if self.outbox.iter().any(|o| o.id == id) {
                    self.hand_back(id, text, e.plain());
                }
                self.flush();
            }
            Done::Abort { waiting, result } => match result {
                Ok(data) => {
                    // An older server drops the waiting messages on Stop and says nothing about them.
                    if data.i64_at("queueKept").is_none() {
                        for o in self.outbox.iter_mut().filter(|o| waiting.contains(&o.id)) {
                            o.state = OutState::NotSent;
                        }
                    }
                }
                Err(e) => self.notice = Some(format!("Could not stop: {}", e.plain())),
            },
            Done::Effort { result: Ok(_), .. } => {}
            Done::Effort { before, result: Err(e) } => {
                self.effort = before;
                self.notice = Some(e.plain());
            }
            Done::Answer(Ok(_)) => {}
            // Someone else answered first: the question goes with the next pending_ui.
            Done::Answer(Err(WireError::Refused { code, .. })) if code == "not_found" => {}
            Done::Answer(Err(e)) => self.notice = Some(e.plain()),
        }
    }
}
