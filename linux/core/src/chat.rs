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
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

use serde_json::{json, Value};
use tokio::sync::{broadcast, mpsc, watch};

use crate::again::Versions;
use crate::api::ModelRef;
use crate::attach::SentFile;
use crate::cache::{Cache, Kept, SavedChat};
use crate::cleared::{Cleared, Message};
use crate::ids;
use crate::json::JsonExt;
use crate::link::{Link, LinkState};
use crate::pictures::Picture;
use crate::speed::{live_line, LastRun, SpeedMeter};
use crate::transcript::{Approval, ItemRef, Status, Transcript};
use crate::usage::{ContextUse, RateLimit, Stats};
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

/// A message typed longer ago than this never goes out by itself (the phone's rule): what
/// was true when it was typed may not be any more. It shows as not sent, for the person.
pub const MAX_AGE_MS: i64 = 30 * 60_000;

/// Typed too long ago to go out by itself. A clock that went backwards, or a time that is
/// not known, makes the age unknown, and unknown counts as too old.
pub fn too_old(typed_at: i64, now: i64) -> bool {
    typed_at <= 0 || now - typed_at < 0 || now - typed_at > MAX_AGE_MS
}

/// Where a message stood when it first went out.
#[derive(Clone, Debug)]
struct Tried {
    /// The last stored entry of the chat then.
    after: Option<String>,
    /// The same words already on their way from here then, not stored yet.
    ahead: usize,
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
    pub files: Vec<SentFile>,
    /// Where it stands.
    pub state: OutState,
}

impl Outgoing {
    /// How the server's queue names it.
    pub fn as_waiting(&self) -> String {
        crate::attach::as_waiting(&self.text, &self.files)
    }
}

/// Said when the server did not answer "Clear", or said no.
const NOT_CLEARED: &str = "Couldn\u{2019}t clear the queue";

/// A message handed back for the message box.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Returned {
    /// Tells two hand-backs of the same words apart.
    pub serial: u64,
    /// The command id it had.
    pub id: String,
    /// True when the same words sent again are this same message, under this same id (see
    /// [`Chat::came_back`]).
    pub same: bool,
    pub text: String,
    /// Its pictures, to go beside the box again.
    pub images: Vec<Picture>,
    pub files: Vec<SentFile>,
    /// Taken back with [`Chat::clear_queue`]: message by message, for Undo. Empty when there is
    /// nothing to undo, or when sending them again could get them answered twice.
    pub each: Vec<Message>,
}

/// Everything the screen needs to draw one chat.
#[derive(Clone, Debug, PartialEq)]
pub struct ChatView {
    /// The conversation, oldest first.
    pub items: Vec<ItemRef>,
    /// Which messages stand in a newer version, and what stood there before.
    pub versions: Arc<Versions>,
    /// What the chat is doing.
    pub status: Status,
    /// True while a run is going (Stop makes sense).
    pub running: bool,
    /// The chat is being shrunk.
    pub compacting: bool,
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
    /// Messages that came back for the box, oldest first. Each stays here until the screen
    /// says it has it ([`Chat::took_back`]), so none is lost between two draws.
    pub returned: Vec<Returned>,
    /// How many answers to questions failed to reach the server so far. When it grows, the
    /// questions still shown can be answered again.
    pub answers_failed: u64,
    /// A returned message that arrived after all and should leave the box again.
    pub retracted: Option<(u64, String)>,
    /// More than 0 when the run paused for subagents and goes on by itself.
    pub waiting_subagents: i64,
    /// The model the chat runs on, once the server said.
    pub model: Option<ModelRef>,
    /// A model of the person's own provider is chosen in a Claude Code chat: it has no effort,
    /// no connectors and no plan limits.
    pub own: bool,
    /// Who wrote each answer, by its key, where Claude and own models take turns.
    pub authors: Arc<HashMap<String, ModelRef>>,
    /// The effort level, once the server said. Empty when unknown.
    pub effort: String,
    /// How full the model's window is, once the server said.
    pub context: Option<ContextUse>,
    /// What the plan says about its limits, if anything.
    pub limit: Option<RateLimit>,
    /// What the run that ended last did, until the next begins.
    pub last_run: Option<LastRun>,
    /// Since when the run goes on (or the shrinking), and what the server says about it.
    pub now: RunNow,
}

/// A run that is going on, for the line above the box.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct RunNow {
    /// Milliseconds since 1970. `None` when nothing runs.
    pub since: Option<i64>,
    /// "Running a command · 1 subagent", from a server that says so. May be empty.
    pub doing: String,
}

impl RunNow {
    /// Reads a `run_status` event that arrived at `now`. Any of its fields may be missing.
    fn heard(&mut self, event: &Value, now: i64) {
        if let Some(ms) = event.i64_at("elapsedMs").filter(|ms| *ms >= 0) {
            self.since = Some(now - ms);
        }
        let tool = event.get("tool").and_then(|t| t.str_at("name")).filter(|n| !n.trim().is_empty()).map(crate::steps::going);
        let count = |key: &str, one: &str| event.i64_at(key).filter(|n| *n > 0).map(|n| format!("{n} {one}{}", if n == 1 { "" } else { "s" }));
        self.doing = [tool, count("subagents", "subagent"), count("backgroundTasks", "background task")].into_iter().flatten().collect::<Vec<_>>().join(" \u{b7} ");
    }

    /// "Working · 13 s · Running a command" at the time `now`. While the model writes, how fast it
    /// does stands in the place of what else goes on.
    pub fn line(&self, what: &str, now: i64, speed: Option<i64>) -> String {
        let mut parts = vec![what.to_owned()];
        if let Some(since) = self.since {
            let s = ((now - since) / 1000).max(0);
            parts.push(if s < 60 { format!("{s} s") } else { format!("{} min", s / 60) });
        }
        match speed {
            Some(n) => parts.push(live_line(n)),
            None if !self.doing.is_empty() => parts.push(self.doing.clone()),
            None => {}
        }
        parts.join(" \u{b7} ")
    }
}

impl ChatView {
    fn empty() -> ChatView {
        ChatView {
            items: Vec::new(),
            versions: Arc::default(),
            status: Status::Idle,
            running: false,
            compacting: false,
            approvals: Vec::new(),
            outbox: Vec::new(),
            queued_elsewhere: Vec::new(),
            source: Source::Loading,
            notice: None,
            answers_failed: 0,
            returned: Vec::new(),
            retracted: None,
            waiting_subagents: 0,
            model: None,
            own: false,
            authors: Arc::default(),
            effort: String::new(),
            context: None,
            limit: None,
            last_run: None,
            now: RunNow::default(),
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
    /// The chat this session belongs to, when its id differs from the session's. Kept with the
    /// messages on disk, so they can follow the chat to another session.
    pub chat: String,
    /// Open with nobody looking: send what waits, then close (see [`Chat::close`]).
    pub unwatched: bool,
}

impl Default for ChatOptions {
    fn default() -> Self {
        ChatOptions { send_timeout: Duration::from_secs(20), chat: String::new(), unwatched: false }
    }
}

enum Cmd {
    Send(String, Vec<Picture>, Vec<SentFile>),
    Stop,
    ClearQueue,
    Answer(String, Answer),
    Retry(String),
    DismissNotice,
    Cancel(String),
    SetEffort(String),
    Compact(String),
    KnowModel(ModelRef),
    KnowEngine(String),
    TookBack(u64),
    CameBack(String, String),
    Reload,
    Watch,
    Close,
    Abandon,
}

/// What a request was for.
enum Await {
    Attached(u64),
    Prompt { id: String, text: String, busy: bool },
    Abort { waiting: Vec<String> },
    Clear,
    Answer,
    Effort { before: String },
    Compact,
    Stats(u64),
}

enum Done {
    Attached(u64, Result<Value, WireError>),
    Prompt { id: String, text: String, busy: bool, result: Result<Value, WireError> },
    Abort { waiting: Vec<String>, result: Result<Value, WireError> },
    Clear(Result<Value, WireError>),
    Answer(Result<Value, WireError>),
    Effort { before: String, result: Result<Value, WireError> },
    Compact(Result<Value, WireError>),
    Stats(u64, Result<Value, WireError>),
}

/// A handle on an open chat. Dropping every handle closes it.
#[derive(Clone)]
pub struct Chat {
    cmd: mpsc::UnboundedSender<Cmd>,
    view: watch::Receiver<Arc<ChatView>>,
    id: String,
    meter: Arc<Mutex<SpeedMeter>>,
    born: Instant,
}

impl Chat {
    /// Opens `chat_id` over `link`. `server` is the address text the saved copy is filed under.
    pub fn open(rt: &tokio::runtime::Handle, link: Link, server: &str, chat_id: &str, cache: Option<Cache>, options: ChatOptions) -> Chat {
        let (cmd_tx, cmd_rx) = mpsc::unbounded_channel();
        let (view_tx, view_rx) = watch::channel(Arc::new(ChatView::empty()));
        let unwatched = options.unwatched;
        let (meter, born) = (Arc::<Mutex<SpeedMeter>>::default(), Instant::now());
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
            saved_mark: None,
            answers_failed: 0,
            returned: Vec::new(),
            now: RunNow::default(),
            shrinking: false,
            clearing: Vec::new(),
            retracted: None,
            serial: 0,
            model: None,
            engine: String::new(),
            effort: String::new(),
            context: None,
            limit: None,
            meter: meter.clone(),
            born,
            chosen: 0,
            tried: HashMap::new(),
            typed: HashMap::new(),
            asked_again: HashSet::new(),
            accepted: HashSet::new(),
            timeouts: HashMap::new(),
            watched: !unwatched,
            kept: Vec::new(),
        };
        rt.spawn(task.run());
        Chat { cmd: cmd_tx, view: view_rx, id: chat_id.to_owned(), meter, born }
    }

    /// The chat's id.
    pub fn id(&self) -> &str {
        &self.id
    }

    /// About how many tokens per second are being written now, if that can be told. Not a part of
    /// the view: it changes all the time, and only the line that shows it asks.
    pub fn speed(&self) -> Option<i64> {
        locked(&self.meter).live(since(self.born))
    }

    /// The view, to read now or to wait on.
    pub fn view(&self) -> watch::Receiver<Arc<ChatView>> {
        self.view.clone()
    }

    /// Sends a message. During a run it waits behind it. False when the chat takes nothing any
    /// more (it is leaving this session): the words are still the caller's.
    pub fn send(&self, text: &str) -> bool {
        self.send_with(text, Vec::new())
    }

    /// Stops the current run. Messages that wait are sent on as the next turn.
    pub fn stop(&self) {
        let _ = self.cmd.send(Cmd::Stop);
    }

    /// Takes every waiting message back; they return to the box as one (see [`Returned::each`]).
    pub fn clear_queue(&self) {
        let _ = self.cmd.send(Cmd::ClearQueue);
    }

    /// Answers a question by its request id.
    pub fn answer(&self, request_id: &str, answer: Answer) {
        let _ = self.cmd.send(Cmd::Answer(request_id.to_owned(), answer));
    }

    /// Sends a "Not sent" message again, by its command id.
    pub fn retry(&self, id: &str) {
        let _ = self.cmd.send(Cmd::Retry(id.to_owned()));
    }

    /// Sets the effort level. The view shows it at once and goes back if the server refuses.
    pub fn set_effort(&self, level: &str) {
        let _ = self.cmd.send(Cmd::SetEffort(level.to_owned()));
    }

    /// Shrinks the chat: the earlier part becomes a summary. `keep` says what it must keep, if
    /// anything. What goes wrong is said as a notice.
    pub fn compact(&self, keep: &str) {
        let _ = self.cmd.send(Cmd::Compact(keep.trim().to_owned()));
    }

    /// Tells the chat which model it runs on (after a switch, or from the chat list).
    pub fn know_model(&self, model: ModelRef) {
        let _ = self.cmd.send(Cmd::KnowModel(model));
    }

    /// Tells the chat which engine runs it, on a server where a Claude Code chat can answer with
    /// other models. Empty on any other: there the model says it.
    pub fn know_engine(&self, engine: &str) {
        let _ = self.cmd.send(Cmd::KnowEngine(engine.to_owned()));
    }

    /// Sends words with pictures. Either may be empty, not both. False as for [`send`](Self::send).
    pub fn send_with(&self, text: &str, images: Vec<Picture>) -> bool {
        self.send_all(text, images, Vec::new())
    }

    /// As [`send_with`](Self::send_with), with files that are on the server already.
    pub fn send_all(&self, text: &str, images: Vec<Picture>, files: Vec<SentFile>) -> bool {
        self.cmd.send(Cmd::Send(text.to_owned(), images, files)).is_ok()
    }

    /// Takes back a message that still waits for the connection. Its words return to the box.
    pub fn cancel(&self, id: &str) {
        let _ = self.cmd.send(Cmd::Cancel(id.to_owned()));
    }

    /// Clears the notice line.
    pub fn dismiss_notice(&self) {
        let _ = self.cmd.send(Cmd::DismissNotice);
    }

    /// The screen has put a returned message into the box (or its draft): it leaves the view.
    pub fn took_back(&self, serial: u64) {
        let _ = self.cmd.send(Cmd::TookBack(serial));
    }

    /// The box holds words that came back before the app was started this time: sent again as
    /// they are, they go out under the id they had, so the server can tell it is one message.
    pub fn came_back(&self, text: &str, id: &str) {
        let _ = self.cmd.send(Cmd::CameBack(text.to_owned(), id.to_owned()));
    }

    /// Nobody looks at the chat any more. It saves its copy and detaches, but not before every
    /// message that is on its way or waits for a connection has been answered for: until then
    /// it keeps running unseen. Such a message is never handed back to a box nobody sees; one
    /// the server refuses stays in the chat as not sent.
    pub fn close(&self) {
        let _ = self.cmd.send(Cmd::Close);
    }

    /// Somebody looks at the chat again (after [`close`](Self::close), while it still runs).
    pub fn watch(&self) {
        let _ = self.cmd.send(Cmd::Watch);
    }

    /// Stops at once, sending nothing more: the chat left this session. What is unanswered
    /// stays on disk for whoever takes over.
    pub fn abandon(&self) {
        let _ = self.cmd.send(Cmd::Abandon);
    }

    /// Resolves when the chat's task has ended and everything it keeps is on disk.
    pub async fn stopped(&self) {
        // The view goes with the task, after its last write. (The command channel closes before.)
        let mut view = self.view.clone();
        while view.changed().await.is_ok() {}
    }

    /// Reads the kept messages from disk again: some were filed for this session from outside
    /// (they followed their chat here).
    pub fn reload(&self) {
        let _ = self.cmd.send(Cmd::Reload);
    }

    /// False once the chat's task has ended.
    pub fn is_alive(&self) -> bool {
        !self.cmd.is_closed()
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
    /// How many entries and which last one the copy on disk has.
    saved_mark: Option<(usize, Option<String>)>,
    answers_failed: u64,
    returned: Vec<Returned>,
    now: RunNow,
    /// The time in `now` counts the shrinking, not a run.
    shrinking: bool,
    /// What waited when the person asked for it back and no answer came yet. The server says only
    /// once what it took out, so the next attach tells: see [`Task::lost_in_clear`].
    clearing: Vec<String>,
    retracted: Option<(u64, String)>,
    serial: u64,
    model: Option<ModelRef>,
    engine: String,
    effort: String,
    context: Option<ContextUse>,
    limit: Option<RateLimit>,
    meter: Arc<Mutex<SpeedMeter>>,
    born: Instant,
    /// Counts the picks of a model or level: numbers asked for before the last one are behind it.
    chosen: u64,
    /// Ids that went out at least once (the server may have taken them even with no answer),
    /// each with the last stored entry at that moment.
    tried: HashMap<String, Tried>,
    /// When each waiting message was typed (ms since 1970).
    typed: HashMap<String, i64>,
    /// "Not sent" messages the person pressed Send again on, that the chat is asked about first.
    asked_again: HashSet<String>,
    /// Ids the server said it took.
    accepted: HashSet<String>,
    /// How often a message got no answer while nobody was looking.
    timeouts: HashMap<String, u32>,
    /// False after `close`: nobody sees the view or the box.
    watched: bool,
    /// The unanswered messages as last written to disk.
    kept: Vec<Kept>,
}

fn since(born: Instant) -> i64 {
    born.elapsed().as_millis() as i64
}

fn locked(meter: &Mutex<SpeedMeter>) -> MutexGuard<'_, SpeedMeter> {
    meter.lock().unwrap_or_else(|e| e.into_inner())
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
            for k in &self.kept {
                if k.tried {
                    self.tried.insert(k.id.clone(), Tried { after: k.after.clone(), ahead: k.ahead });
                }
                self.typed.insert(k.id.clone(), k.at);
                let state = if k.unsent { OutState::NotSent } else { OutState::Offline };
                self.outbox.push(Outgoing { id: k.id.clone(), text: k.text.clone(), images: k.images.clone(), files: k.files.clone(), state });
            }
        }
        let online = self.link_state.borrow_and_update().is_online();
        if online {
            self.attach();
        }
        self.publish();
        let mut handles = true;
        let mut abandoned = false;
        loop {
            // Unseen, it only stays for messages that are not answered for yet.
            if !self.watched && !self.unsettled() && self.cmd_rx.is_empty() {
                break;
            }
            tokio::select! {
                cmd = self.cmd_rx.recv(), if handles => match cmd {
                    Some(Cmd::Abandon) => {
                        abandoned = true;
                        break;
                    }
                    Some(Cmd::Close) => self.watched = false,
                    // Every handle is gone: the same as a close.
                    None => {
                        self.watched = false;
                        handles = false;
                    }
                    Some(Cmd::Watch) => self.watched = true,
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
        // The goodbye goes into the line before this chat counts as gone (when the channel closes):
        // whoever opens it again says hello after it. The other way round the server would cut
        // the newly opened chat off.
        if !abandoned {
            self.link.request_ordered("sessions.detach", Some(&self.chat), json!({}), self.link.request_timeout());
        }
        // From here on Send says no. What was sent just before is kept, and goes out from wherever
        // the chat is next.
        self.cmd_rx.close();
        while let Ok(cmd) = self.cmd_rx.try_recv() {
            match cmd {
                Cmd::Send(text, images, files) => self.keep(text, images, files),
                Cmd::TookBack(serial) => self.returned.retain(|r| r.serial != serial),
                _ => {}
            }
        }
        self.publish();
        if abandoned {
            return;
        }
        self.save();
    }

    /// Keeps the time of the run that goes on. It stays through a reconnect.
    fn keep_time(&mut self) {
        let shrinking = self.transcript.compacting();
        if !self.transcript.running() || shrinking != self.shrinking {
            self.now = RunNow::default();
        }
        self.shrinking = shrinking;
        if self.transcript.running() && self.now.since.is_none() {
            self.now.since = Some(now_ms());
        }
    }

    /// Writes down the messages the server has not answered for, when they changed.
    fn keep_waiting(&mut self) {
        // On disk from Send until the server has answered for it: waiting, on its way, or not sent.
        // One that came back is kept as not sent until the box says it has it.
        let keep = |id: &str, text: &str, images: &[Picture], files: &[SentFile], unsent: bool| Kept {
            id: id.to_owned(),
            text: text.to_owned(),
            images: images.to_vec(),
            files: files.to_vec(),
            tried: self.tried.contains_key(id),
            after: self.tried.get(id).and_then(|t| t.after.clone()),
            ahead: self.tried.get(id).map_or(0, |t| t.ahead),
            unsent,
            at: self.typed.get(id).copied().unwrap_or(0),
        };
        let back = self.returned.iter().map(|r| keep(&r.id, &r.text, &r.images, &r.files, true));
        let out = self.outbox.iter().filter(|o| matches!(o.state, OutState::Offline | OutState::Sending | OutState::NotSent));
        let waiting: Vec<Kept> = back.chain(out.map(|o| keep(&o.id, &o.text, &o.images, &o.files, o.state == OutState::NotSent))).collect();
        if waiting != self.kept {
            if let Some(cache) = &self.cache {
                let owner = if self.options.chat.is_empty() { &self.chat } else { &self.options.chat };
                cache.save_queue(&self.server, &self.chat, owner, &waiting);
            }
            self.kept = waiting;
        }
    }

    fn publish(&mut self) {
        self.keep_time();
        self.keep_waiting();
        let mine: Vec<String> = self.outbox.iter().map(Outgoing::as_waiting).collect();
        let mut queued_elsewhere = Vec::new();
        let mut used = vec![false; mine.len()];
        for q in self.transcript.queue() {
            match mine.iter().enumerate().find(|(i, t)| !used[*i] && *t == q) {
                Some((i, _)) => used[i] = true,
                None => queued_elsewhere.push(q.clone()),
            }
        }
        let own = crate::own_models::answers(&self.engine, self.model.as_ref());
        let view = ChatView {
            items: self.transcript.shared_items(),
            versions: self.transcript.versions(),
            status: self.transcript.status(),
            running: self.transcript.running(),
            compacting: self.transcript.compacting(),
            approvals: self.transcript.approvals().to_vec(),
            outbox: self.outbox.clone(),
            queued_elsewhere,
            source: self.source,
            notice: self.notice.clone(),
            answers_failed: self.answers_failed,
            returned: self.returned.clone(),
            retracted: self.retracted.clone(),
            waiting_subagents: self.transcript.waiting_subagents(),
            model: self.model.clone(),
            own,
            authors: if self.engine == crate::own_models::CLAUDE { self.transcript.authors() } else { Arc::default() },
            effort: self.effort.clone(),
            context: self.context.clone(),
            // The plan is Claude's: nothing to warn about while another model answers.
            limit: self.limit.clone().filter(|_| !own),
            last_run: self.meter().last().filter(|_| !self.transcript.ends_with_the_server()),
            now: self.now.clone(),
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

    /// True while a message is on its way or waits to go out.
    fn unsettled(&self) -> bool {
        self.outbox.iter().any(|o| matches!(o.state, OutState::Offline | OutState::Sending)) || !self.clearing.is_empty() || self.awaiting.values().any(|a| matches!(a, Await::Clear))
    }

    fn save(&mut self) {
        if self.source != Source::Server {
            return;
        }
        // Nothing new is stored since the last save: the copy on disk is the same.
        let mark = (self.transcript.entries().len(), self.transcript.last_entry_id().map(str::to_owned));
        if self.saved_mark.as_ref() == Some(&mark) {
            return;
        }
        self.saved_mark = Some(mark);
        if let Some(cache) = &self.cache {
            let saved = SavedChat { entries: self.transcript.entries().to_vec(), last_entry_id: self.transcript.last_entry_id().map(str::to_owned), saved_at: now_ms() };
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

    /// Asks for the chat's numbers. Nobody sees them for a chat that only finishes its messages.
    fn ask_stats(&mut self) {
        if self.watched {
            self.command(json!({"id": ids::command_id("stats"), "type": "get_session_stats"}), Duration::from_secs(20), Await::Stats(self.chosen));
        }
    }

    fn on_answer(&mut self, token: u64, result: Result<Value, WireError>) {
        let Some(what) = self.awaiting.remove(&token) else { return };
        let command = |r: Result<Value, WireError>| r.and_then(|data| crate::wire::command_outcome(&data));
        self.on_done(match what {
            Await::Attached(serial) => Done::Attached(serial, result),
            Await::Prompt { id, text, busy } => Done::Prompt { id, text, busy, result: command(result) },
            Await::Abort { waiting } => Done::Abort { waiting, result: command(result) },
            Await::Clear => Done::Clear(command(result)),
            Await::Answer => Done::Answer(result),
            Await::Effort { before } => Done::Effort { before, result: command(result) },
            Await::Compact => Done::Compact(command(result)),
            Await::Stats(chosen) => Done::Stats(chosen, command(result)),
        });
    }

    /// The person's messages that were just stored leave the outbox; one that had been handed
    /// back leaves the box again.
    ///
    /// `asked`: they came with an attach. What went out without an answer then waits for
    /// [`check_tried`](Self::check_tried), which knows how many with the same words were on their
    /// way before it; taking it for the first one that is stored would lose it.
    fn arrived(&mut self, texts: Vec<String>, asked: bool) {
        for text in texts {
            let on_its_way = |o: &Outgoing| matches!(o.state, OutState::Sending | OutState::Sent | OutState::Waiting);
            let unsure = |o: &Outgoing| o.state == OutState::Offline && self.tried.contains_key(&o.id);
            let mut same = self.outbox.iter().filter(|o| o.text == text);
            if asked && !same.clone().any(on_its_way) && same.any(unsure) {
                continue;
            }
            // One that never left this machine cannot be the one that was stored.
            let tried = &self.tried;
            if let Some(i) = self.outbox.iter().position(|o| o.text == text && o.state != OutState::NotSent && (o.state != OutState::Offline || tried.contains_key(&o.id))) {
                self.outbox.remove(i);
            } else if self.unanswered.remove(&text).is_some() {
                self.serial += 1;
                self.retracted = Some((self.serial, text));
            }
        }
    }

    fn hand_back(&mut self, id: String, text: String, why: String) {
        self.notice = Some(why);
        // Nobody sees the box: it stays in the chat as not sent, on disk, to be sent again.
        if !self.watched {
            if let Some(o) = self.outbox.iter_mut().find(|o| o.id == id) {
                o.state = OutState::NotSent;
            }
            return;
        }
        let (images, files) = self.outbox.iter().find(|o| o.id == id).map(|o| (o.images.clone(), o.files.clone())).unwrap_or_default();
        self.outbox.retain(|o| o.id != id);
        let same = images.is_empty() && files.is_empty();
        if same {
            self.unanswered.insert(text.clone(), id.clone());
        }
        self.serial += 1;
        self.returned.push(Returned { serial: self.serial, id, same, text, images, files, each: Vec::new() });
    }

    /// What waited is out of the server's queue: to the box as one message. Its ids are used up.
    fn cleared(&mut self, data: &Value) {
        let asked = std::mem::take(&mut self.clearing);
        let ours: Vec<Message> = self.outbox.iter().filter(|o| asked.contains(&o.id)).map(|o| Message { text: o.text.clone(), images: o.images.clone(), files: o.files.clone() }).collect();
        // An older server that says nothing about it: what was shown as waiting is what it took out.
        let c = Cleared::from_json(data, &ours).unwrap_or(Cleared { each: ours, may_be_read: false });
        for m in &c.each {
            let name = crate::attach::as_waiting(&m.text, &m.files);
            if let Some(i) = self.outbox.iter().position(|o| asked.contains(&o.id) && o.as_waiting() == name) {
                let o = self.outbox.remove(i);
                self.tried.remove(&o.id);
                self.typed.remove(&o.id);
            }
        }
        if c.each.is_empty() {
            return;
        }
        // Nobody sees the box: each stays in the chat as not sent.
        if !self.watched {
            for m in c.each {
                let id = ids::message_id();
                self.typed.insert(id.clone(), now_ms());
                self.outbox.push(Outgoing { id, text: m.text, images: m.images, files: m.files, state: OutState::NotSent });
            }
            return;
        }
        let all = c.as_one();
        self.serial += 1;
        self.returned.push(Returned { serial: self.serial, id: ids::message_id(), same: false, text: all.text, images: all.images, files: all.files, each: if c.may_be_read { Vec::new() } else { c.each } });
    }

    /// The answer to "Clear" got lost. What is neither in the queue nor in the chat now was taken
    /// out by it, and shows as not sent: nobody else has it any more.
    fn lost_in_clear(&mut self) {
        if self.clearing.is_empty() || self.awaiting.values().any(|a| matches!(a, Await::Clear)) {
            return;
        }
        let asked = std::mem::take(&mut self.clearing);
        let mut queue: Vec<String> = self.transcript.queue().to_vec();
        for o in self.outbox.iter_mut().filter(|o| o.state == OutState::Waiting) {
            let name = o.as_waiting();
            if let Some(i) = queue.iter().position(|q| *q == name) {
                queue.remove(i);
            } else if asked.contains(&o.id) {
                self.tried.remove(&o.id);
                o.id = ids::message_id();
                self.typed.insert(o.id.clone(), now_ms());
                o.state = OutState::NotSent;
            }
        }
    }

    /// A message to go out later: here when there is a connection, or from the file.
    fn keep(&mut self, text: String, images: Vec<Picture>, files: Vec<SentFile>) {
        let text = text.trim().to_owned();
        if text.is_empty() && images.is_empty() && files.is_empty() {
            return;
        }
        let id = self.id_for(&text, images.is_empty() && files.is_empty());
        self.typed.insert(id.clone(), now_ms());
        self.outbox.push(Outgoing { id, text, images, files, state: OutState::Offline });
    }

    /// One id for the whole life of a message: a resend of words that came back reuses theirs.
    /// With pictures or files it is a new message (as on the phone): the words alone do not say it is the
    /// same one.
    fn id_for(&mut self, text: &str, only_words: bool) -> String {
        if only_words { self.unanswered.remove(text) } else { None }.unwrap_or_else(ids::message_id)
    }

    /// After an attach: was a message that went out without an answer taken after all? The
    /// conversation says. Stored or waiting behind the run: taken. Neither: it goes again under
    /// its id. When the place it was sent from is no longer in the conversation nothing can be
    /// said, and it waits as not sent for the person to decide; it is never sent twice by guess.
    fn check_tried(&mut self) {
        let queue: Vec<String> = self.transcript.queue().to_vec();
        let mut used: HashMap<Option<String>, Vec<String>> = HashMap::new();
        for i in (0..self.outbox.len()).rev() {
            let o = &self.outbox[i];
            let Some(Tried { after, ahead }) = self.tried.get(&o.id).cloned() else { continue };
            if o.state != OutState::Offline {
                continue;
            }
            let stored = self.transcript.user_texts_after(after.as_deref()).map(|s| s.iter().filter(|t| **t == o.text).count());
            let named = o.as_waiting();
            let waiting = queue.iter().filter(|q| **q == named).count();
            let seen = waiting + stored.unwrap_or(0);
            // Each one seen answers for one of ours at most, and the first `ahead` of them
            // belong to the same words sent before this message.
            let taken = used.entry(after).or_default();
            let spoken_for = ahead + taken.iter().filter(|t| **t == o.text).count();
            if waiting > 0 && seen > spoken_for {
                taken.push(o.text.clone());
                self.outbox[i].state = OutState::Waiting;
            } else if stored.is_none() {
                self.unknown(i);
            } else if seen > spoken_for {
                taken.push(o.text.clone());
                self.outbox.remove(i);
            } else if seen > spoken_for - ahead {
                // Some are there, but not more than were on their way before it: it cannot be
                // told whether this one is among them. A visible doubt, not a lost message.
                self.unknown(i);
            }
        }
        // Everything asked about has its answer now.
        self.asked_again.clear();
    }

    /// Nobody can know whether the server took `outbox[i]`. It shows as not sent, for the
    /// person to decide. When the person already said "send again" and the chat was asked,
    /// it goes as a new message under a new id.
    fn unknown(&mut self, i: usize) {
        let old = self.outbox[i].id.clone();
        if !self.asked_again.remove(&old) {
            self.outbox[i].state = OutState::NotSent;
            return;
        }
        let id = ids::message_id();
        self.tried.remove(&old);
        self.typed.remove(&old);
        self.typed.insert(id.clone(), now_ms());
        self.outbox[i].id = id;
    }

    fn meter(&self) -> MutexGuard<'_, SpeedMeter> {
        locked(&self.meter)
    }

    fn on_push(&mut self, push: Push) {
        match push {
            Push::Event { session, event } if session == self.chat => {
                self.meter().event(&event, since(self.born));
                // Only a count of what is being written: the chat itself did not change.
                if event.str_at("type") == Some("message_progress") {
                    return;
                }
                let effect = self.transcript.apply_event(&event);
                self.arrived(effect.user_texts, false);
                match event.str_at("type") {
                    Some("run_status") if self.transcript.running() => {
                        self.keep_time();
                        self.now.heard(&event, now_ms());
                    }
                    Some("compaction_end") => self.ask_stats(),
                    Some("claude_rate_limit") => {
                        if let Some(info) = event.get("info").filter(|i| i.is_object()) {
                            let mut info = info.clone();
                            info["at"] = event.get("at").cloned().unwrap_or(Value::Null);
                            self.limit = RateLimit::from_json(&info);
                        }
                    }
                    _ => {}
                }
                if effect.settled {
                    self.ask_stats();
                    // Whatever was sent and taken is in the conversation now or will be stored next.
                    self.save();
                }
            }
            Push::UiRequest { session, request } if session == self.chat => self.transcript.add_request(&request),
            Push::PendingUi { session, pending } if session == self.chat => self.transcript.set_pending(&pending),
            Push::Status { session, status } if session == self.chat => self.transcript.set_status(&status),
            Push::Answer { token, result } => self.on_answer(token, result),
            // Frames were lost. An attach that is still out answers with a snapshot made after
            // them, so it covers the loss; otherwise catch up now.
            Push::Lost => {
                let serial = self.attach_serial;
                if !self.awaiting.values().any(|a| matches!(a, Await::Attached(s) if *s == serial)) {
                    self.attach();
                }
            }
            _ => {}
        }
    }

    fn on_cmd(&mut self, cmd: Cmd) {
        match cmd {
            Cmd::Send(text, images, files) => {
                let text = text.trim().to_owned();
                if text.is_empty() && images.is_empty() && files.is_empty() {
                    return;
                }
                let id = self.id_for(&text, images.is_empty() && files.is_empty());
                self.typed.insert(id.clone(), now_ms());
                self.notice = None;
                // No connection: it waits in the conversation and goes out when there is one.
                // The same while an earlier message is still on its way: whether this one starts a
                // run or joins one is only known once that one is answered.
                if !self.attached || !self.link_state.borrow().is_online() || self.outbox.iter().any(|o| matches!(o.state, OutState::Offline | OutState::Sending)) {
                    self.outbox.push(Outgoing { id, text, images, files, state: OutState::Offline });
                    self.flush();
                    return;
                }
                self.prompt(id, text, images, files);
            }
            Cmd::Retry(id) => {
                if let Some(i) = self.outbox.iter().position(|o| o.id == id && o.state == OutState::NotSent) {
                    let o = self.outbox.remove(i);
                    self.notice = None;
                    self.timeouts.remove(&o.id);
                    let at = self.typed.remove(&o.id);
                    if self.tried.contains_key(&o.id) && !self.accepted.contains(&o.id) {
                        // It went out once and nobody knows whether the server took it: the
                        // chat is asked first (a fresh attach), so that nothing goes twice.
                        // `check_tried` then drops it if it is there, or sends it.
                        self.typed.insert(o.id.clone(), at.unwrap_or(0));
                        self.asked_again.insert(o.id.clone());
                        self.outbox.push(Outgoing { id: o.id, text: o.text, images: o.images, files: o.files, state: OutState::Offline });
                        if self.link_state.borrow().is_online() {
                            self.attach();
                        }
                        return;
                    }
                    // One the server took and a Stop dropped is a new message to it; so is one
                    // that never went out. The person sends it now: its age starts again.
                    let id = if self.accepted.contains(&o.id) { ids::message_id() } else { o.id };
                    self.tried.remove(&id);
                    self.typed.insert(id.clone(), now_ms());
                    self.outbox.push(Outgoing { id, text: o.text, images: o.images, files: o.files, state: OutState::Offline });
                    self.flush();
                }
            }
            Cmd::Stop => {
                let waiting: Vec<String> = self.outbox.iter().filter(|o| o.state == OutState::Waiting).map(|o| o.id.clone()).collect();
                self.command(json!({"id": ids::command_id("abort"), "type": "abort"}), Duration::from_secs(20), Await::Abort { waiting });
            }
            Cmd::ClearQueue => {
                if !self.awaiting.values().any(|a| matches!(a, Await::Clear)) {
                    self.clearing = self.outbox.iter().filter(|o| o.state == OutState::Waiting).map(|o| o.id.clone()).collect();
                    self.command(json!({"id": ids::command_id("clear"), "type": "clear_queue"}), Duration::from_secs(20), Await::Clear);
                }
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
                if let Some(i) = self.outbox.iter().position(|o| o.id == id && matches!(o.state, OutState::Offline | OutState::NotSent)) {
                    let o = self.outbox.remove(i);
                    let same = o.images.is_empty() && o.files.is_empty() && !self.accepted.contains(&o.id);
                    if same {
                        self.unanswered.insert(o.text.clone(), o.id.clone());
                    }
                    self.serial += 1;
                    self.returned.push(Returned { serial: self.serial, id: o.id, same, text: o.text, images: o.images, files: o.files, each: Vec::new() });
                }
            }
            Cmd::KnowModel(model) => {
                // Another model has another window.
                let other = self.model.as_ref().is_some_and(|m| !m.same(&model));
                self.model = Some(model);
                if other {
                    self.chosen += 1;
                    self.ask_stats();
                }
            }
            Cmd::KnowEngine(engine) => self.engine = engine,
            Cmd::SetEffort(level) => {
                self.chosen += 1;
                // Shown at once; put back if the server says no.
                let before = std::mem::replace(&mut self.effort, level.clone());
                let command = json!({"id": ids::command_id("effort"), "type": "set_thinking_level", "level": level});
                self.command(command, Duration::from_secs(20), Await::Effort { before });
            }
            Cmd::Compact(keep) => {
                let mut command = json!({"id": ids::command_id("compact"), "type": "compact"});
                if !keep.is_empty() {
                    command["customInstructions"] = json!(keep);
                }
                // Claude Code reads the whole chat again to write its summary.
                let wait = if self.on_claude() { 300 } else { 120 };
                self.command(command, Duration::from_secs(wait), Await::Compact);
            }
            Cmd::TookBack(serial) => self.returned.retain(|r| r.serial != serial),
            Cmd::CameBack(text, id) => {
                self.unanswered.entry(text).or_insert(id);
            }
            Cmd::Reload => {
                if let Some(cache) = &self.cache {
                    for k in cache.load_queue(&self.server, &self.chat) {
                        if self.outbox.iter().all(|o| o.id != k.id) && self.returned.iter().all(|r| r.id != k.id) {
                            self.typed.insert(k.id.clone(), k.at);
                            let state = if k.unsent { OutState::NotSent } else { OutState::Offline };
                            self.outbox.push(Outgoing { id: k.id, text: k.text, images: k.images, files: k.files, state });
                        }
                    }
                    self.flush();
                }
            }
            Cmd::Close | Cmd::Watch | Cmd::Abandon => {}
        }
    }

    fn on_claude(&self) -> bool {
        crate::own_models::on_claude(&self.engine, self.model.as_ref())
    }

    /// Sends the oldest waiting message, when there is a connection and nothing else is on its
    /// way. One at a time, so they arrive in the order they were typed.
    fn flush(&mut self) {
        if !self.attached || !self.link_state.borrow().is_online() || self.outbox.iter().any(|o| o.state == OutState::Sending) {
            return;
        }
        // One still asked about waits for the chat's answer (the attach that is out).
        if self.outbox.iter().any(|o| o.state == OutState::Offline && self.asked_again.contains(&o.id)) {
            return;
        }
        let now = now_ms();
        loop {
            let (tried, typed) = (&self.tried, &self.typed);
            let Some(o) = self.outbox.iter_mut().find(|o| o.state == OutState::Offline) else { return };
            // Typed too long ago and never sent: it does not go by itself any more. One that
            // went out already is not judged by its age; the chat was asked about it.
            if !tried.contains_key(&o.id) && too_old(typed.get(&o.id).copied().unwrap_or(0), now) {
                o.state = OutState::NotSent;
                continue;
            }
            o.state = OutState::Sending;
            let (id, text) = (o.id.clone(), o.text.clone());
            self.dispatch(id, text);
            return;
        }
    }

    fn prompt(&mut self, id: String, text: String, images: Vec<Picture>, files: Vec<SentFile>) {
        self.outbox.push(Outgoing { id: id.clone(), text: text.clone(), images, files, state: OutState::Sending });
        self.dispatch(id, text);
    }

    fn dispatch(&mut self, id: String, text: String) {
        let busy = self.transcript.running();
        if !self.tried.contains_key(&id) {
            // The same words already on their way from here will be stored after this point
            // too: that many stored ones must not be taken for this message later.
            let tried = &self.tried;
            let ahead = self.outbox.iter().filter(|o| o.id != id && o.text == text && o.state != OutState::NotSent && (o.state != OutState::Offline || tried.contains_key(&o.id))).count();
            self.tried.insert(id.clone(), Tried { after: self.transcript.last_entry_id().map(str::to_owned), ahead });
        }
        let mut command = json!({"id": id, "type": "prompt", "message": text});
        if let Some(o) = self.outbox.iter().find(|o| o.id == id).filter(|o| !o.images.is_empty()) {
            command["images"] = Value::Array(o.images.iter().map(Picture::to_json).collect());
        }
        if let Some(o) = self.outbox.iter().find(|o| o.id == id).filter(|o| !o.files.is_empty()) {
            command["attachments"] = o.files.iter().map(|f| json!(f.id)).collect();
        }
        if busy {
            command["streamingBehavior"] = json!("steer");
        }
        // Before it goes out, not after: an app killed in between must know that it was sent.
        self.keep_waiting();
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
                self.meter().joined(since(self.born), self.transcript.running(), snapshot.arr_at("entries"), self.transcript.entries());
                self.ask_stats();
                self.arrived(effect.user_texts, true);
                // Opened in the middle of a run: it began with the person's last message.
                if self.transcript.running() && !self.transcript.compacting() && self.now.since.is_none() {
                    self.now.since = self.transcript.last_user_at().map(|at| at.min(now_ms()));
                }
                self.lost_in_clear();
                self.check_tried();
                if self.notice.as_deref() == Some(WireError::Offline.plain().as_str()) {
                    self.notice = None;
                }
                // Seen whole from the server just now: the copy on disk gets this time.
                self.saved_mark = None;
                self.save();
                self.flush();
            }
            Done::Attached(_, Err(WireError::Offline)) => self.attached = false,
            Done::Attached(_, Err(e)) => {
                self.attached = false;
                self.clearing.clear();
                self.notice = Some(e.plain());
                // The chat could not be asked: what waited on its answer is not sent blind.
                for o in self.outbox.iter_mut().filter(|o| o.state == OutState::Offline) {
                    if self.asked_again.remove(&o.id) {
                        o.state = OutState::NotSent;
                    }
                }
            }
            Done::Prompt { id, busy, result: Ok(_), .. } => {
                self.accepted.insert(id.clone());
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
            // No answer, and nobody at the box to hand it to: whether the server took it is not
            // known. It waits, and the next attach looks for it in the conversation before it goes
            // again. A server that stays silent gets it twice, then it is kept as not sent.
            Done::Prompt { id, result: Err(WireError::Timeout), .. } if !self.watched => {
                let n = self.timeouts.entry(id.clone()).or_insert(0);
                *n += 1;
                let give_up = *n >= 2;
                if let Some(o) = self.outbox.iter_mut().find(|o| o.id == id) {
                    o.state = if give_up { OutState::NotSent } else { OutState::Offline };
                }
                if !give_up {
                    self.attach();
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
                            // The server took it under its id and dropped it: sent again, it is a
                            // new message, also after a restart of the app.
                            self.tried.remove(&o.id);
                            o.id = ids::message_id();
                            o.state = OutState::NotSent;
                        }
                    }
                }
                Err(e) => self.notice = Some(format!("Could not stop: {}", e.plain())),
            },
            Done::Clear(Ok(data)) => self.cleared(&data),
            Done::Clear(Err(e)) => {
                self.notice = Some(NOT_CLEARED.to_owned());
                match e {
                    WireError::Offline => {}
                    WireError::Timeout => self.attach(),
                    // Refused: nothing was taken out.
                    _ => self.clearing.clear(),
                }
            }
            Done::Effort { result: Ok(_), .. } => {}
            Done::Effort { before, result: Err(e) } => {
                self.effort = before;
                self.notice = Some(e.plain());
            }
            // Claude Code says itself when there was nothing to do; its yes needs no summary.
            Done::Compact(Ok(data)) => {
                if data.str_at("summary").unwrap_or("").is_empty() && !self.on_claude() {
                    self.notice = Some("Nothing to compact yet".to_owned());
                }
            }
            Done::Compact(Err(e)) => self.notice = Some(e.plain()),
            Done::Stats(chosen, Ok(data)) => {
                let stats = Stats::from_json(&data);
                self.limit = stats.limit;
                self.context = stats.context;
                // Read before the person picked another: what they picked stands.
                if chosen == self.chosen {
                    self.model = self.model.take().or(stats.model);
                    if let Some(level) = stats.effort {
                        self.effort = level;
                    }
                }
            }
            // Nobody asked for them; the next run brings new ones.
            Done::Stats(_, Err(_)) => {}
            Done::Answer(Ok(_)) => {}
            // Someone else answered first: the question goes with the next pending_ui.
            Done::Answer(Err(WireError::Refused { code, .. })) if code == "not_found" => {}
            Done::Answer(Err(e)) => {
                self.answers_failed += 1;
                self.notice = Some(format!("Your answer did not go through: {}", e.plain()));
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_line_of_a_run_says_how_long_and_what() {
        let mut now = RunNow { since: Some(100_000), doing: String::new() };
        assert_eq!(now.line("Working", 113_400, None), "Working · 13 s");
        assert_eq!(now.line("Working", 99_000, None), "Working · 0 s", "a clock that went back");
        now.heard(&json!({"type": "run_status", "elapsedMs": 360_000, "tool": {"name": "Bash"}, "subagents": 1, "backgroundTasks": 2}), 1_000_000);
        assert_eq!(now.line("Working", 1_000_000, None), "Working · 6 min · Running a command · 1 subagent · 2 background tasks");
        now.heard(&json!({"type": "run_status"}), 1_000_000);
        assert_eq!(now.line("Compacting", 1_005_000, None), "Compacting · 6 min", "it ends with the next one");
        assert_eq!(RunNow::default().line("Working", 5, None), "Working");
        assert_eq!(now.line("Working", 1_000_000, Some(42)), "Working · 6 min · ~42 tok/s");
    }
}
