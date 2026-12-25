//! A chat as the screen needs it, built from stored entries and live events.
//!
//! Pure: no clock, no network. The rules are the protocol's (`docs/backend/PROTOCOL.md` §4, §5):
//!
//! - stored entries are the record; live deltas are only a preview of the next entry
//! - a live message is assembled from `message_start` plus deltas keyed by `contentIndex`;
//!   `message_end` carries the finished message and replaces the preview
//! - a streamed message and its stored entry are the same message when role and timestamp
//!   match, so nothing is ever shown twice
//! - after an attach the snapshot's entries, questions, queue and status are taken as they are
//! - anything unknown is skipped, never an error

use std::cell::RefCell;
use std::collections::{BTreeMap, HashMap, HashSet};
use std::sync::Arc;

use serde_json::Value;

use crate::again::Versions;
use crate::api::ModelRef;
use crate::json::JsonExt;
use crate::pictures::Picture;

/// What a chat is doing, as the server derives it.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub enum Status {
    /// Nothing is running.
    #[default]
    Idle,
    /// A run is in progress.
    Streaming,
    /// The run waits for an answer from the person.
    NeedsInput,
    /// The last run ended in an error.
    Error,
}

impl Status {
    /// Reads the wire word; anything unknown is idle.
    pub fn from_wire(s: &str) -> Status {
        match s {
            "streaming" => Status::Streaming,
            "needs_input" => Status::NeedsInput,
            "error" => Status::Error,
            _ => Status::Idle,
        }
    }
}

/// How a piece of assistant text ended.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Ending {
    /// A note between steps, or still being written.
    Open,
    /// This text ended the turn.
    End,
    /// The person stopped the run here.
    Stopped,
    /// The run failed here.
    Failed,
}

/// Where a work step stands.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum StepState {
    /// Still going.
    Running,
    /// Finished.
    Done,
    /// Finished with an error, or refused.
    Failed,
}

/// One thing the assistant did (a tool call).
#[derive(Clone, Debug, PartialEq)]
pub struct Step {
    /// The call's id.
    pub call_id: String,
    /// The tool's name as the server calls it (`bash`, `read`, `web_search`, …).
    pub name: String,
    /// The call's arguments.
    pub args: Value,
    /// Where it stands.
    pub state: StepState,
    /// What came back, as text (may be empty).
    pub result: String,
    /// When it began and when it ended, in ms, where the stored messages say so. Of several calls
    /// in one message only the first has a beginning and only the last an end.
    pub at: (Option<i64>, Option<i64>),
}

/// One block of the conversation.
#[derive(Clone, Debug, PartialEq)]
pub enum Block {
    /// Something the person said, with the pictures and files attached.
    User { text: String, images: Vec<Picture>, files: Vec<crate::attach::SentFile> },
    /// Assistant text (markdown).
    Text { text: String, ending: Ending },
    /// A work step.
    Step(Step),
    /// A step that is a subagent at work.
    Subagent(crate::rich_sub::Subagent),
    /// The assistant laid out Home anew.
    Layout(crate::layout::Change),
    /// The assistant made a live card for this chat. It is drawn here only when no answer has it.
    LiveCard(crate::chat_cards::Made),
    /// A quiet one-line note (an error text, a summary marker).
    Note(String),
    /// Here the earlier part of the chat was shrunk to `summary`. `before`: how many tokens it
    /// was, 0 when unknown.
    Compacted { summary: String, before: i64, at: i64 },
    /// What follows, up to the person's next message, came from the automation of this name. It
    /// stands where the automation's own prompt was.
    Automation(String),
}

/// A block with a key that stays the same while it streams, settles and is stored.
#[derive(Clone, Debug, PartialEq)]
pub struct Item {
    /// Stable identity for the screen.
    pub key: String,
    /// The block.
    pub block: Block,
    /// True while this block is still being written.
    pub live: bool,
    /// The stored entry it came from; empty until the server has stored it.
    pub entry: String,
}

/// A block that views share instead of copying. Two of them are equal when they are the same
/// block, which is checked first and is the usual case, or when their blocks are equal.
#[derive(Clone, Debug)]
pub struct ItemRef(Arc<Item>);

impl std::ops::Deref for ItemRef {
    type Target = Item;
    fn deref(&self) -> &Item {
        &self.0
    }
}

impl PartialEq for ItemRef {
    fn eq(&self, other: &ItemRef) -> bool {
        Arc::ptr_eq(&self.0, &other.0) || *self.0 == *other.0
    }
}

impl From<Item> for ItemRef {
    fn from(item: Item) -> ItemRef {
        ItemRef(Arc::new(item))
    }
}

/// What was made from the stored entries, kept until the transcript changes under it.
#[derive(Debug)]
struct Stored {
    rev: u64,
    items: Vec<ItemRef>,
    /// The tool calls these blocks show.
    shown: HashSet<String>,
    results: HashMap<String, (StepState, String)>,
    named: HashSet<String>,
    versions: Arc<Versions>,
    authors: Arc<HashMap<String, ModelRef>>,
}

/// The kept blocks and the count that tells when they are out of date. Not part of what a
/// transcript is: two transcripts are equal whatever they have kept.
#[derive(Clone, Debug, Default)]
struct Memo {
    rev: u64,
    cached: RefCell<Option<Arc<Stored>>>,
}

impl PartialEq for Memo {
    fn eq(&self, _: &Memo) -> bool {
        true
    }
}

/// A question the server waits on.
#[derive(Clone, Debug, PartialEq)]
pub struct Approval {
    /// The request id to answer with.
    pub id: String,
    /// `confirm`, `select`, `input` or `editor`.
    pub method: String,
    /// A headline only. Never the thing that runs.
    pub title: String,
    /// For a `confirm`: the exact thing that runs, unless `truncated`.
    pub message: String,
    /// True when `message` is not the whole thing. It is never allowed then.
    pub truncated: bool,
    /// Characters of the whole thing, when the server said.
    pub detail_length: Option<usize>,
    /// The tool that asks (`bash` for a shell command), when the server said.
    pub tool: Option<String>,
    /// The connector and the tool of it, when one of those asks.
    pub connector: Option<crate::connector::Ask>,
    /// The choices of a `select`.
    pub options: Vec<String>,
}

impl Approval {
    pub fn from_json(v: &Value) -> Option<Approval> {
        let method = v.str_at("method")?;
        if !matches!(method, "confirm" | "select" | "input" | "editor") {
            return None;
        }
        Some(Approval {
            id: v.str_at("id")?.to_owned(),
            method: method.to_owned(),
            title: v.str_at("title").unwrap_or("").to_owned(),
            message: v.str_at("message").unwrap_or("").to_owned(),
            truncated: method == "confirm" && crate::approval::cut(v.bool_at("truncated"), v.str_at("message").unwrap_or("")),
            detail_length: v.i64_at("detailLength").filter(|n| *n >= 0).map(|n| n as usize),
            tool: v.str_at("tool").map(str::to_owned),
            connector: crate::connector::Ask::from_json(v),
            options: v.arr_at("options").iter().filter_map(|o| o.as_str().map(str::to_owned).or_else(|| o.str_at("label").map(str::to_owned))).collect(),
        })
    }
}

/// What applying something changed, for whoever keeps the outbox and the cache.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Effect {
    /// Texts of the person's messages that were newly stored (they have arrived).
    pub user_texts: Vec<String>,
    /// How many entries were newly stored.
    pub new_entries: usize,
    /// A run settled.
    pub settled: bool,
    /// The history was replaced, not extended.
    pub replaced: bool,
}

#[derive(Clone, Debug, PartialEq)]
enum LivePart {
    Text(String),
    Thinking,
    Tool(Value),
}

#[derive(Clone, Debug, PartialEq)]
struct LiveMessage {
    timestamp: i64,
    parts: BTreeMap<i64, LivePart>,
}

/// The state of one chat.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Transcript {
    entries: Vec<Value>,
    /// The pictures of each message that has some, by the message's key.
    pictures: RefCell<HashMap<String, Vec<Picture>>>,
    ids: HashSet<String>,
    /// Messages that finished streaming and are not stored entries yet.
    settled: Vec<Value>,
    live: Option<LiveMessage>,
    /// Tool runs seen on the stream, in order: call id, name, args, and the key of the message
    /// that was the newest when the run began (a run no message names is drawn right after it).
    tool_events: Vec<(String, String, Value, Option<String>)>,
    /// What the stream said about a tool call: its state and result so far.
    tool_state: HashMap<String, (StepState, String)>,
    status: Status,
    running: bool,
    /// The chat is being shrunk.
    compacting: bool,
    queue: Vec<String>,
    approvals: Vec<Approval>,
    waiting_subagents: i64,
    subagents: crate::rich_sub::Subagents,
    memo: Memo,
}

fn message_text(message: &Value) -> String {
    match message.get("content") {
        Some(Value::String(s)) => s.clone(),
        Some(Value::Array(parts)) => parts.iter().filter(|p| p.str_at("type") == Some("text")).filter_map(|p| p.str_at("text")).collect::<Vec<_>>().join(""),
        _ => String::new(),
    }
}

/// The name of the automation a message came from. A live message may still begin with the line
/// `[[automation:Name]]`; the server takes it off when it stores the message.
fn automation_of(m: &Value) -> Option<String> {
    if let Some(name) = m.str_at("automation").filter(|a| !a.trim().is_empty()) {
        return Some(name.to_owned());
    }
    if m.str_at("source") == Some("automation") {
        return Some(m.str_at("automationName").or(m.str_at("name")).unwrap_or("Automation").to_owned());
    }
    if m.str_at("role") != Some("user") {
        return None;
    }
    let text = message_text(m);
    let name = text.trim_start().strip_prefix("[[automation:")?.lines().next()?.split_once("]]").filter(|(n, rest)| !n.contains(']') && rest.trim().is_empty())?.0.trim();
    (!name.is_empty()).then(|| name.to_owned())
}

/// The automation whose words the last of `items` are; `None` too when a person spoke last.
fn speaks<'a>(items: impl DoubleEndedIterator<Item = &'a Item>) -> Option<&'a str> {
    items.rev().find_map(|i| match &i.block {
        Block::Automation(name) => Some(Some(name.as_str())),
        Block::User { .. } => Some(None),
        _ => None,
    })?
}

fn result_text(v: &Value) -> String {
    match v.get("content") {
        Some(Value::String(s)) => s.clone(),
        Some(Value::Array(parts)) => parts.iter().filter_map(|p| p.str_at("text")).collect::<Vec<_>>().join("\n"),
        _ => String::new(),
    }
}

fn identity(message: &Value) -> Option<(String, i64)> {
    Some((message.str_at("role")?.to_owned(), message.i64_at("timestamp")?))
}

impl Transcript {
    /// An empty chat.
    pub fn new() -> Transcript {
        Transcript::default()
    }

    /// A chat from its saved copy.
    pub fn from_entries(entries: Vec<Value>) -> Transcript {
        let mut t = Transcript::new();
        for e in entries {
            t.add_entry(e);
        }
        t
    }

    /// The stored entries, oldest first (what the cache saves).
    pub fn entries(&self) -> &[Value] {
        &self.entries
    }

    /// The id of the last stored entry: the cursor for the next attach.
    pub fn last_entry_id(&self) -> Option<&str> {
        self.entries.iter().rev().find_map(|e| e.str_at("id"))
    }

    /// What the chat is doing.
    pub fn status(&self) -> Status {
        self.status
    }

    /// True while the chat is being shrunk.
    pub fn compacting(&self) -> bool {
        self.compacting
    }

    /// True between the start of a run and its settling.
    pub fn running(&self) -> bool {
        self.running || self.compacting || self.status == Status::Streaming || self.status == Status::NeedsInput
    }

    /// Messages waiting behind the current run, in order.
    pub fn queue(&self) -> &[String] {
        &self.queue
    }

    /// The questions the server waits on.
    pub fn approvals(&self) -> &[Approval] {
        &self.approvals
    }

    /// More than 0 when the run paused for subagents and will go on by itself.
    pub fn waiting_subagents(&self) -> i64 {
        self.waiting_subagents
    }

    fn add_entry(&mut self, entry: Value) -> Option<String> {
        self.memo.rev += 1;
        let id = entry.str_at("id").unwrap_or("").to_owned();
        if !id.is_empty() && !self.ids.insert(id) {
            return None;
        }
        let mut user_text = None;
        if let Some(message) = entry.get("message") {
            // The stored form of a message that streamed: the preview goes.
            let ident = identity(message);
            let text = message_text(message);
            let role = message.str_at("role").unwrap_or("");
            self.settled.retain(|m| {
                let same_identity = ident.is_some() && identity(m) == ident;
                let same_words = m.str_at("role") == Some(role) && role == "assistant" && !text.is_empty() && message_text(m) == text;
                !(same_identity || same_words)
            });
            let live_is_this = match (&self.live, &ident) {
                (Some(live), Some((r, ts))) => r == "assistant" && live.timestamp == *ts,
                _ => false,
            };
            if live_is_this {
                self.live = None;
            }
            if role == "user" {
                user_text = Some(text);
            }
        }
        self.entries.push(entry);
        user_text
    }

    /// Takes the answer to `sessions.attach`.
    pub fn apply_snapshot(&mut self, snapshot: &Value) -> Effect {
        self.memo.rev += 1;
        let mut effect = Effect::default();
        if snapshot.bool_at("replacedHistory") == Some(true) {
            self.pictures.borrow_mut().clear();
            self.entries.clear();
            self.ids.clear();
            effect.replaced = true;
        }
        // Whatever was streaming is over or will be sent again from its start.
        self.settled.clear();
        self.live = None;
        self.tool_events.clear();
        self.tool_state.clear();
        for e in snapshot.arr_at("entries") {
            if !e.is_object() {
                continue;
            }
            let before = self.entries.len();
            if let Some(text) = self.add_entry(e.clone()) {
                effect.user_texts.push(text);
            }
            effect.new_entries += self.entries.len() - before;
        }
        self.set_pending(snapshot.arr_at("pendingUi"));
        let queue = snapshot.get("queue").cloned().unwrap_or(Value::Null);
        self.queue = crate::json::strings(queue.arr_at("steering")).into_iter().chain(crate::json::strings(queue.arr_at("followUp"))).collect();
        self.status = Status::from_wire(snapshot.str_at("status").unwrap_or("idle"));
        self.running = matches!(self.status, Status::Streaming | Status::NeedsInput);
        self.compacting = false;
        self.waiting_subagents = 0;
        effect
    }

    /// Takes the full set of unanswered questions (`pending_ui`, or the snapshot's).
    pub fn set_pending(&mut self, pending: &[Value]) {
        self.approvals = pending.iter().filter_map(Approval::from_json).collect();
    }

    /// Takes one new question (`pi.ui_request`). Notices and other non-questions are ignored.
    pub fn add_request(&mut self, request: &Value) {
        if let Some(a) = Approval::from_json(request) {
            if !self.approvals.iter().any(|x| x.id == a.id) {
                self.approvals.push(a);
            }
        }
    }

    /// Takes a `sessions.status` push.
    /// The words of the person's messages stored after the entry `cursor` (all of them when
    /// `cursor` is `None`). `None` when that entry is not in this conversation, so nothing can
    /// be said.
    pub fn user_texts_after(&self, cursor: Option<&str>) -> Option<Vec<String>> {
        let from = match cursor {
            None => 0,
            Some(id) => self.entries.iter().position(|e| e.str_at("id") == Some(id))? + 1,
        };
        Some(self.entries[from..].iter().filter_map(|e| e.get("message")).filter(|m| m.str_at("role") == Some("user")).map(message_text).collect())
    }

    /// When the person's last stored message was written (ms since 1970), if it says so.
    pub fn last_user_at(&self) -> Option<i64> {
        self.entries.iter().rev().filter_map(|e| e.get("message")).find(|m| m.str_at("role") == Some("user"))?.i64_at("timestamp").filter(|at| *at > 1_000_000_000_000)
    }

    /// The server took a message while nothing ran: a run starts now, before the server says so.
    pub fn begin_run(&mut self) {
        self.memo.rev += 1;
        self.running = true;
        if self.status == Status::Idle {
            self.status = Status::Streaming;
        }
    }

    pub fn set_status(&mut self, status: &str) {
        self.memo.rev += 1;
        self.status = Status::from_wire(status);
        if self.status == Status::Idle || self.status == Status::Error {
            (self.running, self.compacting) = (false, false);
        }
    }

    /// Takes one event of the run.
    pub fn apply_event(&mut self, event: &Value) -> Effect {
        let mut effect = Effect::default();
        // Words (and thinking) arriving touch only the message being written.
        let words_only = event.str_at("type") == Some("message_update") && matches!(event.get("assistantMessageEvent").and_then(|a| a.str_at("type")), Some("text_start" | "text_delta" | "thinking_start" | "thinking_delta"));
        if !words_only {
            self.memo.rev += 1;
        }
        match event.str_at("type").unwrap_or("") {
            "agent_start" => {
                self.running = true;
                self.waiting_subagents = 0;
                if self.status != Status::NeedsInput {
                    self.status = Status::Streaming;
                }
            }
            "compaction_start" => self.compacting = true,
            "compaction_end" => self.compacting = false,
            "subagent_status" => self.subagents.apply(event),
            "agent_settled" => {
                self.running = false;
                self.live = None;
                self.waiting_subagents = event.i64_at("subagentsRunning").unwrap_or(0).max(0);
                if self.status == Status::Streaming {
                    self.status = Status::Idle;
                }
                effect.settled = true;
            }
            "message_start" => {
                let message = event.get("message").cloned().unwrap_or(Value::Null);
                if message.str_at("role") == Some("assistant") {
                    let mut parts = BTreeMap::new();
                    for (i, p) in message.arr_at("content").iter().enumerate() {
                        let part = match p.str_at("type") {
                            Some("text") => LivePart::Text(p.str_at("text").unwrap_or("").to_owned()),
                            Some("toolCall") => LivePart::Tool(p.clone()),
                            _ => LivePart::Thinking,
                        };
                        parts.insert(i as i64, part);
                    }
                    if let Some(Value::String(s)) = message.get("content") {
                        parts.insert(0, LivePart::Text(s.clone()));
                    }
                    self.live = Some(LiveMessage { timestamp: message.i64_at("timestamp").unwrap_or(0), parts });
                }
            }
            "message_update" => {
                let Some(ame) = event.get("assistantMessageEvent") else { return effect };
                let index = ame.i64_at("contentIndex").unwrap_or(0);
                let live = self.live.get_or_insert_with(|| LiveMessage { timestamp: 0, parts: BTreeMap::new() });
                match ame.str_at("type").unwrap_or("") {
                    "text_start" => {
                        live.parts.entry(index).or_insert_with(|| LivePart::Text(String::new()));
                    }
                    "text_delta" => {
                        let delta = ame.str_at("delta").unwrap_or("");
                        match live.parts.entry(index).or_insert_with(|| LivePart::Text(String::new())) {
                            LivePart::Text(t) => t.push_str(delta),
                            other => *other = LivePart::Text(delta.to_owned()),
                        }
                    }
                    "thinking_start" | "thinking_delta" => {
                        live.parts.entry(index).or_insert(LivePart::Thinking);
                    }
                    "toolcall_end" => {
                        if let Some(call) = ame.get("toolCall") {
                            live.parts.insert(index, LivePart::Tool(call.clone()));
                        }
                    }
                    _ => {}
                }
            }
            "message_end" => {
                let message = event.get("message").cloned().unwrap_or(Value::Null);
                if message.str_at("role") == Some("assistant") {
                    self.live = None;
                    let ident = identity(&message);
                    let stored = self.entries.iter().any(|e| e.get("message").map(|m| ident.is_some() && identity(m) == ident).unwrap_or(false));
                    if !stored {
                        self.settled.retain(|m| ident.is_none() || identity(m) != ident);
                        self.settled.push(message);
                    }
                }
            }
            "tool_execution_start" => {
                if let Some(id) = event.str_at("toolCallId") {
                    if !self.tool_events.iter().any(|(c, _, _, _)| c == id) {
                        let newest = self.settled.last().or_else(|| self.entries.iter().rev().find_map(|e| e.get("message")));
                        let anchor = newest.and_then(identity).map(|(role, ts)| format!("{role}:{ts}"));
                        self.tool_events.push((id.to_owned(), event.str_at("toolName").unwrap_or("").to_owned(), event.get("args").cloned().unwrap_or(Value::Null), anchor));
                    }
                    self.tool_state.insert(id.to_owned(), (StepState::Running, String::new()));
                }
            }
            "tool_execution_update" => {
                // The partial result is the whole result so far: replace, do not append.
                if let Some(id) = event.str_at("toolCallId") {
                    let text = event.get("partialResult").map(result_text).unwrap_or_default();
                    self.tool_state.insert(id.to_owned(), (StepState::Running, text));
                }
            }
            "tool_execution_end" => {
                if let Some(id) = event.str_at("toolCallId") {
                    let state = if event.bool_at("isError") == Some(true) { StepState::Failed } else { StepState::Done };
                    let text = event.get("result").map(result_text).unwrap_or_default();
                    self.tool_state.insert(id.to_owned(), (state, text));
                }
            }
            "entry_appended" => {
                if let Some(entry) = event.get("entry").filter(|e| e.is_object()) {
                    let before = self.entries.len();
                    if let Some(text) = self.add_entry(entry.clone()) {
                        effect.user_texts.push(text);
                    }
                    effect.new_entries = self.entries.len() - before;
                }
            }
            "queue_update" => {
                self.queue = crate::json::strings(event.arr_at("steering")).into_iter().chain(crate::json::strings(event.arr_at("followUp"))).collect();
            }
            _ => {}
        }
        effect
    }

    fn step(&self, step: Step) -> Block {
        self.subagents.get(&step.call_id).cloned().map_or_else(|| Block::Step(step), Block::Subagent)
    }

    /// The conversation as blocks, oldest first.
    pub fn items(&self) -> Vec<Item> {
        self.shared_items().iter().map(|i| (**i).clone()).collect()
    }

    /// The conversation as shared blocks, oldest first. The blocks of stored entries are made
    /// once and handed out again until something other than streamed words changes, so a word
    /// arriving in a long chat costs the same as in a short one.
    pub fn shared_items(&self) -> Vec<ItemRef> {
        let stored = self.stored();
        let (results, named) = (&stored.results, &stored.named);
        let running = self.running();
        // Tool calls shown by this call, beyond the ones the stored part shows.
        let mut late: HashSet<String> = HashSet::new();
        let first_time = |late: &mut HashSet<String>, id: &str| !stored.shown.contains(id) && late.insert(id.to_owned());
        let mut out: Vec<Item> = Vec::new();
        for (n, m) in self.settled.iter().enumerate() {
            let key = key_of(m, &format!("settled{n}"));
            self.emit(&mut out, key.clone(), m, &mut late, results, running);
            self.orphans_after(&mut out, &key, Some(&stored.shown), &mut late, named, results);
        }
        // The stored part ended with the same automation: its name stands there already.
        let named_first = out.iter().position(|i| matches!(i.block, Block::User { .. } | Block::Automation(_))).filter(|&n| out[n].key.ends_with(":by"));
        if let Some(n) = named_first {
            if speaks(stored.items.iter().map(|i| &**i)) == speaks(out[..=n].iter()) {
                out.remove(n);
            }
        }
        // The message being written, and tool runs no message has named yet.
        let mut live_items = Vec::new();
        if let Some(live) = &self.live {
            let last = live.parts.iter().rev().find(|(_, p)| matches!(p, LivePart::Text(_))).map(|(i, _)| *i);
            for (i, part) in &live.parts {
                match part {
                    LivePart::Text(text) if !text.is_empty() => {
                        live_items.push(Item { key: format!("assistant:{}:{i}", live.timestamp), block: Block::Text { text: text.clone(), ending: Ending::Open }, live: Some(*i) == last, entry: String::new() })
                    }
                    LivePart::Tool(call) => {
                        let id = call.str_at("id").unwrap_or("").to_owned();
                        if first_time(&mut late, &id) {
                            let (state, result) = results.get(&id).cloned().unwrap_or((StepState::Running, String::new()));
                            live_items.push(Item {
                                key: format!("step:{id}"),
                                block: self.step(Step { call_id: id, name: call.str_at("name").unwrap_or("").to_owned(), args: call.get("arguments").cloned().unwrap_or(Value::Null), state, result, at: (None, None) }),
                                live: false,
                                entry: String::new(),
                            });
                        }
                    }
                    _ => {}
                }
            }
        }
        for (id, name, args, _) in &self.tool_events {
            if !named.contains(id) && first_time(&mut late, id) {
                let (state, result) = results.get(id).cloned().unwrap_or((StepState::Running, String::new()));
                out.push(Item { key: format!("step:{id}"), block: self.step(Step { call_id: id.clone(), name: name.clone(), args: args.clone(), state, result, at: (None, None) }), live: false, entry: String::new() });
            }
        }
        let mut all = stored.items.clone();
        all.extend(out.into_iter().chain(live_items).map(ItemRef::from));
        all
    }

    /// Which messages stand in a newer version, and what stood there before.
    pub fn versions(&self) -> Arc<Versions> {
        self.stored().versions.clone()
    }

    /// Who wrote each answer that is stored, by its key: see [`crate::own_models`].
    pub fn authors(&self) -> Arc<HashMap<String, ModelRef>> {
        self.stored().authors.clone()
    }

    /// The part of the conversation that comes from stored entries, with what the rest needs
    /// to know about it. Made again only when the transcript changed in a way that can touch it.
    fn stored(&self) -> Arc<Stored> {
        if let Some(s) = self.memo.cached.borrow().as_ref() {
            if s.rev == self.memo.rev {
                return s.clone();
            }
        }
        // What is known about each tool call: stored results first, then the stream.
        let mut results: HashMap<String, (StepState, String)> = HashMap::new();
        let stored_messages = self.entries.iter().filter_map(|e| e.get("message").map(|m| (e, m)));
        // Markers the server took back do not count, wherever that is written.
        let undone: HashSet<&str> = self.entries.iter().filter(|e| e.str_at("customType") == Some("hearth-rewind-undone")).filter_map(|e| e.get("data")?.str_at("of")).collect();
        let mut versions = Versions::default();
        let mut next: Option<(&str, i64)> = None;
        let mut ended: HashMap<&str, i64> = HashMap::new();
        for (e, m) in stored_messages {
            if m.str_at("role") == Some("toolResult") {
                if let Some(id) = m.str_at("toolCallId") {
                    let state = if m.bool_at("isError") == Some(true) { StepState::Failed } else { StepState::Done };
                    results.insert(id.to_owned(), (state, result_text(m)));
                    if let Some(at) = e.str_at("timestamp").and_then(crate::inbox::iso_ms) {
                        ended.insert(id, at);
                    }
                }
            }
        }
        for (id, s) in &self.tool_state {
            results.entry(id.clone()).or_insert_with(|| s.clone());
        }
        // Tool runs that no message names (stored, settled or being written) are drawn where they
        // happened: right after the message that was the newest when they began.
        let mut named: HashSet<String> = HashSet::new();
        let stored_and_settled = self.entries.iter().filter_map(|e| e.get("message")).chain(self.settled.iter());
        for m in stored_and_settled {
            for p in m.arr_at("content") {
                if p.str_at("type") == Some("toolCall") {
                    named.insert(p.str_at("id").unwrap_or("").to_owned());
                }
            }
        }
        if let Some(live) = &self.live {
            for part in live.parts.values() {
                if let LivePart::Tool(call) = part {
                    named.insert(call.str_at("id").unwrap_or("").to_owned());
                }
            }
        }
        let running = self.running();
        let mut out: Vec<Item> = Vec::new();
        let mut shown: HashSet<String> = HashSet::new();
        let mut by: HashMap<String, ModelRef> = HashMap::new();
        for e in &self.entries {
            let id = e.str_at("id").unwrap_or("");
            // From here on a newer version of a message: the old one goes out, with all after it.
            if e.str_at("customType") == Some("hearth-rewind") && !id.is_empty() && !undone.contains(id) {
                let data = e.get("data").unwrap_or(&Value::Null);
                let is_from = |i: &Item| matches!(i.block, Block::User { .. }) && Some(i.entry.as_str()) == data.str_at("from");
                if let Some(at) = out.iter().position(is_from) {
                    versions.took_out(id, out.split_off(at).into_iter().map(ItemRef::from).collect());
                    next = Some((id, data.i64_at("version").unwrap_or(2).max(2)));
                }
            }
            if e.str_at("type") == Some("compaction") && !id.is_empty() {
                let block = Block::Compacted { summary: e.str_at("summary").unwrap_or("").trim().to_owned(), before: e.i64_at("tokensBefore").unwrap_or(0).max(0), at: e.str_at("timestamp").and_then(crate::inbox::iso_ms).unwrap_or(0) };
                out.push(Item { key: format!("compacted:{id}"), block, live: false, entry: id.to_owned() });
            }
            let Some(m) = e.get("message") else { continue };
            if m.str_at("role") == Some("user") {
                if let Some((marker, number)) = next.take() {
                    versions.stands(id, number, marker);
                }
                if automation_of(m).is_some() {
                    versions.by_automation(id);
                }
            }
            let key = key_of(m, e.str_at("id").unwrap_or("entry"));
            if m.str_at("role") == Some("assistant") {
                // The server speaks for itself under its own name; no model wrote that.
                let provider = m.str_at("provider").filter(|p| !p.is_empty() && *p != "hearth");
                if let (Some(provider), Some(id)) = (provider, m.str_at("model").filter(|id| !id.is_empty())) {
                    by.insert(key.clone(), ModelRef { provider: provider.to_owned(), id: id.to_owned(), name: String::new() });
                }
            }
            let from = out.len();
            self.emit(&mut out, key.clone(), m, &mut shown, &results, running);
            for item in &mut out[from..] {
                item.entry = e.str_at("id").unwrap_or("").to_owned();
            }
            let mut steps: Vec<&mut Step> = out[from..].iter_mut().filter_map(|i| if let Block::Step(s) = &mut i.block { Some(s) } else { None }).collect();
            if let Some(first) = steps.first_mut() {
                first.at.0 = e.str_at("timestamp").and_then(crate::inbox::iso_ms);
            }
            if let Some(last) = steps.last_mut() {
                last.at.1 = ended.get(last.call_id.as_str()).copied();
            }
            let details = m.get("details").filter(|_| m.str_at("role") == Some("toolResult") && m.bool_at("isError") != Some(true));
            if let Some(change) = details.and_then(crate::layout::change) {
                out.push(Item { key: format!("layout:{id}"), block: Block::Layout(change), live: false, entry: id.to_owned() });
            }
            if let Some(made) = details.and_then(crate::chat_cards::made) {
                out.push(Item { key: format!("live:{id}"), block: Block::LiveCard(made), live: false, entry: id.to_owned() });
            }
            self.orphans_after(&mut out, &key, None, &mut shown, &named, &results);
        }
        let items: Vec<ItemRef> = out.into_iter().map(ItemRef::from).collect();
        let authors = Arc::new(crate::own_models::authors(&items, &by));
        let stored = Arc::new(Stored { rev: self.memo.rev, items, shown, results, named, versions: Arc::new(versions), authors });
        self.memo.cached.replace(Some(stored.clone()));
        stored
    }

    /// The tool runs no message names that began right after the message `key`.
    fn orphans_after(&self, out: &mut Vec<Item>, key: &str, before: Option<&HashSet<String>>, shown: &mut HashSet<String>, named: &HashSet<String>, results: &HashMap<String, (StepState, String)>) {
        for (id, name, args, anchor) in &self.tool_events {
            if anchor.as_deref() == Some(key) && !named.contains(id) && !before.is_some_and(|b| b.contains(id)) && shown.insert(id.clone()) {
                let (state, result) = results.get(id).cloned().unwrap_or((StepState::Running, String::new()));
                out.push(Item { key: format!("step:{id}"), block: self.step(Step { call_id: id.clone(), name: name.clone(), args: args.clone(), state, result, at: (None, None) }), live: false, entry: String::new() });
            }
        }
    }

    /// The blocks of one message.
    /// True when the last answer is one that the server wrote by itself: no run stands behind it.
    pub fn ends_with_the_server(&self) -> bool {
        let stored = self.entries.iter().rev().filter_map(|e| e.get("message"));
        self.settled.iter().rev().chain(stored).find(|m| m.str_at("role") == Some("assistant")).is_some_and(|m| m.str_at("provider") == Some("hearth"))
    }

    fn emit(&self, out: &mut Vec<Item>, key_base: String, message: &Value, shown: &mut HashSet<String>, results: &HashMap<String, (StepState, String)>, running: bool) {
        let role = message.str_at("role").unwrap_or("");
        match (role, automation_of(message)) {
            // Its own prompt is not shown: what it wrote is what matters.
            ("user", Some(name)) => return out.push(Item { key: format!("{key_base}:0"), block: Block::Automation(name), live: false, entry: String::new() }),
            ("assistant", Some(name)) if speaks(out.iter()) != Some(&name) => out.push(Item { key: format!("{key_base}:by"), block: Block::Automation(name), live: false, entry: String::new() }),
            _ => {}
        }
        match role {
            "user" => {
                // Read once per message: the data is large and this runs for every word that streams.
                let has_images = message.arr_at("content").iter().any(|p| p.str_at("type") == Some("image"));
                let images = if has_images { self.pictures.borrow_mut().entry(key_base.clone()).or_insert_with(|| message.arr_at("content").iter().filter_map(Picture::from_json).collect()).clone() } else { Vec::new() };
                out.push(Item { key: format!("{key_base}:0"), block: Block::User { text: message_text(message), images, files: crate::attach::SentFile::of_message(message) }, live: false, entry: String::new() });
            }
            "assistant" => {
                let ending = match message.str_at("stopReason") {
                    Some("stop") => Ending::End,
                    Some("aborted") => Ending::Stopped,
                    Some("error") => Ending::Failed,
                    _ => Ending::Open,
                };
                let parts: Vec<Value> = match message.get("content") {
                    Some(Value::Array(a)) => a.clone(),
                    Some(Value::String(s)) => vec![serde_json::json!({"type":"text","text":s})],
                    _ => Vec::new(),
                };
                let last_text = parts.iter().rposition(|p| p.str_at("type") == Some("text") && !p.str_at("text").unwrap_or("").trim().is_empty());
                for (i, p) in parts.iter().enumerate() {
                    match p.str_at("type") {
                        Some("text") => {
                            let text = p.str_at("text").unwrap_or("");
                            if !text.trim().is_empty() {
                                let ending = if Some(i) == last_text { ending } else { Ending::Open };
                                out.push(Item { key: format!("{key_base}:{i}"), block: Block::Text { text: text.to_owned(), ending }, live: false, entry: String::new() });
                            }
                        }
                        Some("toolCall") => {
                            let id = p.str_at("id").unwrap_or("").to_owned();
                            let (state, result) = results.get(&id).cloned().unwrap_or((if running { StepState::Running } else { StepState::Done }, String::new()));
                            shown.insert(id.clone());
                            out.push(Item {
                                key: format!("step:{id}"),
                                block: self.step(Step { call_id: id, name: p.str_at("name").unwrap_or("").to_owned(), args: p.get("arguments").cloned().unwrap_or(Value::Null), state, result, at: (None, None) }),
                                live: false,
                                entry: String::new(),
                            });
                        }
                        _ => {}
                    }
                }
                if ending == Ending::Stopped && last_text.is_none() {
                    out.push(Item { key: format!("{key_base}:stopped"), block: Block::Note("Stopped".to_owned()), live: false, entry: String::new() });
                }
                if ending == Ending::Failed {
                    let why = message.str_at("errorMessage").unwrap_or("The run ended with an error");
                    out.push(Item { key: format!("{key_base}:error"), block: Block::Note(why.to_owned()), live: false, entry: String::new() });
                }
            }
            _ => {}
        }
    }
}

fn key_of(message: &Value, fallback: &str) -> String {
    match identity(message) {
        Some((role, ts)) => format!("{role}:{ts}"),
        None => fallback.to_owned(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use pretty_assertions::assert_eq;
    use serde_json::json;

    fn entry(id: &str, role: &str, ts: i64, text: &str) -> Value {
        json!({"type":"message","id":id,"message":{"role":role,"timestamp":ts,"content":[{"type":"text","text":text}]}})
    }

    #[test]
    fn a_block_knows_its_entry_once_it_is_stored() {
        let mut t = Transcript::new();
        let e = entry("e7", "assistant", 5, "Hi");
        t.apply_event(&json!({"type":"message_end","message":e["message"]}));
        assert_eq!(t.items().iter().map(|i| (i.key.as_str(), i.entry.as_str())).collect::<Vec<_>>(), vec![("assistant:5:0", "")]);
        t.apply_event(&json!({"type":"entry_appended","entry":e}));
        assert_eq!(t.items().iter().map(|i| (i.key.as_str(), i.entry.as_str())).collect::<Vec<_>>(), vec![("assistant:5:0", "e7")]);
    }

    fn texts(t: &Transcript) -> Vec<String> {
        t.items()
            .into_iter()
            .map(|i| match i.block {
                Block::User { text, .. } => format!("U:{text}"),
                Block::Text { text, .. } => format!("A:{text}"),
                Block::Step(s) => format!("S:{}:{:?}", s.name, s.state),
                Block::Subagent(s) => format!("A:{}", s.description),
                Block::Note(n) => format!("N:{n}"),
                Block::Layout(c) => format!("L:{}", c.note),
                Block::LiveCard(c) => format!("V:{}", c.id),
                Block::Compacted { summary, before, .. } => format!("C:{summary}:{before}"),
                Block::Automation(name) => format!("R:{name}"),
            })
            .collect()
    }

    #[test]
    fn a_step_no_message_names_stays_where_it_happened() {
        // Some servers send only the tool events. The step must not sink below the answer
        // that came after it once that answer is stored.
        let mut t = Transcript::from_entries(vec![entry("e1", "user", 1000, "delete the old draft")]);
        t.apply_event(&json!({"type":"agent_start"}));
        t.apply_event(&json!({"type":"tool_execution_start","toolCallId":"c1","toolName":"bash","args":{"command":"ls"}}));
        assert_eq!(texts(&t), ["U:delete the old draft", "S:bash:Running"]);
        t.apply_event(&json!({"type":"tool_execution_end","toolCallId":"c1","toolName":"bash","isError":false,"result":{"content":[{"type":"text","text":"ok"}]}}));
        t.apply_event(&json!({"type":"message_start","message":{"role":"assistant","timestamp":2000,"content":[]}}));
        t.apply_event(&json!({"type":"message_update","assistantMessageEvent":{"type":"text_start","contentIndex":0}}));
        t.apply_event(&delta("Done."));
        assert_eq!(texts(&t), ["U:delete the old draft", "S:bash:Done", "A:Done."]);
        t.apply_event(&json!({"type":"message_end","message":{"role":"assistant","timestamp":2000,"stopReason":"stop","content":[{"type":"text","text":"Done."}]}}));
        assert_eq!(texts(&t), ["U:delete the old draft", "S:bash:Done", "A:Done."]);
        t.apply_event(&json!({"type":"entry_appended","entry":{"type":"message","id":"e2","message":{"role":"assistant","timestamp":2000,"stopReason":"stop","content":[{"type":"text","text":"Done."}]}}}));
        t.apply_event(&json!({"type":"agent_settled"}));
        assert_eq!(texts(&t), ["U:delete the old draft", "S:bash:Done", "A:Done."]);
    }

    #[test]
    fn a_step_knows_when_it_began_and_ended() {
        let at = |s: u32| format!("2026-11-02T10:00:{s:02}.500Z");
        let call = |id: &str| json!({"type":"toolCall","id":id,"name":"bash","arguments":{}});
        let result = |id: &str, call: &str, s: u32| json!({"type":"message","id":id,"timestamp":at(s),"message":{"role":"toolResult","toolCallId":call,"timestamp":s,"content":[{"type":"text","text":"ok"}]}});
        let t = Transcript::from_entries(vec![
            json!({"type":"message","id":"e1","timestamp":at(1),"message":{"role":"assistant","timestamp":1,"content":[call("a")]}}),
            result("e2", "a", 4),
            json!({"type":"message","id":"e3","timestamp":at(5),"message":{"role":"assistant","timestamp":5,"content":[call("b"), call("c")]}}),
            result("e4", "b", 9),
            result("e5", "c", 11),
        ]);
        let items = t.items();
        let steps: Vec<_> = items.iter().filter_map(|i| if let Block::Step(s) = &i.block { Some(s) } else { None }).collect();
        assert_eq!(steps[0].at.1.unwrap() - steps[0].at.0.unwrap(), 3000);
        // Of two calls in one message it is not known when the second began or the first ended.
        assert!(steps[1].at.0.is_some() && steps[1].at.1.is_none() && steps[2].at.0.is_none() && steps[2].at.1.is_some());
        assert_eq!(steps[2].at.1.unwrap() - steps[1].at.0.unwrap(), 6000);
    }

    #[test]
    fn a_new_layout_stands_in_the_chat() {
        let details = json!({"kind":"layout","action":"set","profile":"personal","rev":2,"previous":1,"note":"Teal"});
        let result = |id: &str, failed: bool| json!({"type":"message","id":id,"message":{"role":"toolResult","toolCallId":"a","isError":failed,"details":details,"content":[]}});
        let call = json!({"type":"message","id":"e1","message":{"role":"assistant","timestamp":1,"content":[{"type":"toolCall","id":"a","name":"hearth_layout","arguments":{}}]}});
        assert_eq!(texts(&Transcript::from_entries(vec![call.clone(), result("e2", false)])), ["S:hearth_layout:Done", "L:Teal"]);
        assert_eq!(texts(&Transcript::from_entries(vec![call, result("e2", true)])), ["S:hearth_layout:Failed"]);
    }

    #[test]
    fn a_step_a_message_names_is_drawn_once_in_that_message() {
        let mut t = Transcript::from_entries(vec![entry("e1", "user", 1000, "tidy up")]);
        t.apply_event(&json!({"type":"agent_start"}));
        t.apply_event(&json!({"type":"tool_execution_start","toolCallId":"c1","toolName":"bash","args":{}}));
        let call = json!({"role":"assistant","timestamp":1500,"stopReason":"toolUse","content":[{"type":"text","text":"Let me look."},{"type":"toolCall","id":"c1","name":"bash","arguments":{}}]});
        t.apply_event(&json!({"type":"entry_appended","entry":{"type":"message","id":"e2","message":call}}));
        t.apply_event(&json!({"type":"entry_appended","entry":{"type":"message","id":"e3","message":{"role":"assistant","timestamp":2000,"stopReason":"stop","content":[{"type":"text","text":"Done."}]}}}));
        assert_eq!(texts(&t), ["U:tidy up", "A:Let me look.", "S:bash:Running", "A:Done."]);
    }

    fn delta(text: &str) -> Value {
        json!({"type":"message_update","assistantMessageEvent":{"type":"text_delta","contentIndex":0,"delta":text}})
    }

    #[test]
    fn stored_entries_become_the_conversation() {
        let t = Transcript::from_entries(vec![entry("e1", "user", 1, "Hello"), entry("e2", "assistant", 2, "Hi there")]);
        assert_eq!(texts(&t), vec!["U:Hello", "A:Hi there"]);
        assert_eq!(t.last_entry_id(), Some("e2"));
    }

    #[test]
    fn a_message_streams_settles_and_is_stored_without_showing_twice() {
        let mut t = Transcript::from_entries(vec![entry("e1", "user", 1, "Hello")]);
        t.apply_event(&json!({"type":"agent_start"}));
        assert!(t.running());
        t.apply_event(&json!({"type":"message_start","message":{"role":"assistant","timestamp":50,"content":[]}}));
        t.apply_event(&json!({"type":"message_update","assistantMessageEvent":{"type":"text_start","contentIndex":0}}));
        t.apply_event(&delta("Hi "));
        t.apply_event(&delta("there"));
        let live = t.items();
        assert_eq!(texts(&t), vec!["U:Hello", "A:Hi there"]);
        assert!(live[1].live);
        let key_while_live = live[1].key.clone();

        // The finished message is the truth, even when it differs from the deltas.
        t.apply_event(&json!({"type":"message_end","message":{"role":"assistant","timestamp":50,"stopReason":"stop","content":[{"type":"text","text":"Hi there."}]}}));
        assert_eq!(texts(&t), vec!["U:Hello", "A:Hi there."]);
        assert!(!t.items()[1].live);
        assert_eq!(t.items()[1].key, key_while_live, "the row keeps its identity when it settles");

        let fx = t.apply_event(&json!({"type":"agent_settled"}));
        assert!(fx.settled);
        assert!(!t.running());
        let fx = t.apply_event(&json!({"type":"entry_appended","entry":entry("e2", "assistant", 50, "Hi there.")}));
        assert_eq!(fx.new_entries, 1);
        assert_eq!(texts(&t), vec!["U:Hello", "A:Hi there."]);
        assert_eq!(t.items()[1].key, key_while_live, "and when it is stored");
        assert_eq!(t.last_entry_id(), Some("e2"));
    }

    #[test]
    fn the_same_entry_twice_is_stored_once() {
        let mut t = Transcript::new();
        t.apply_event(&json!({"type":"entry_appended","entry":entry("e1", "user", 1, "Hello")}));
        let fx = t.apply_event(&json!({"type":"entry_appended","entry":entry("e1", "user", 1, "Hello")}));
        assert_eq!(fx.new_entries, 0);
        assert!(fx.user_texts.is_empty());
        assert_eq!(texts(&t), vec!["U:Hello"]);
    }

    #[test]
    fn a_stored_message_with_another_timestamp_but_the_same_words_still_replaces_the_preview() {
        let mut t = Transcript::new();
        t.apply_event(&json!({"type":"message_end","message":{"role":"assistant","timestamp":50,"stopReason":"stop","content":[{"type":"text","text":"Done."}]}}));
        t.apply_event(&json!({"type":"entry_appended","entry":entry("e9", "assistant", 77, "Done.")}));
        assert_eq!(texts(&t), vec!["A:Done."]);
    }

    #[test]
    fn opening_a_chat_mid_answer_shows_the_answer_from_its_start() {
        let mut t = Transcript::new();
        t.apply_snapshot(&json!({"entries":[entry("e1", "user", 1, "Tell me a story")],"status":"streaming","pendingUi":[],"queue":{"steering":[],"followUp":[]}}));
        assert!(t.running());
        // The server sends what it has so far in message_start, then only what is added.
        t.apply_event(&json!({"type":"message_start","message":{"role":"assistant","timestamp":9,"content":[{"type":"text","text":"Once upon "}]}}));
        t.apply_event(&delta("a time"));
        assert_eq!(texts(&t), vec!["U:Tell me a story", "A:Once upon a time"]);
    }

    #[test]
    fn catching_up_adds_only_what_is_new_and_keeps_what_is_there() {
        let mut t = Transcript::from_entries(vec![entry("e1", "user", 1, "One"), entry("e2", "assistant", 2, "Two")]);
        let fx = t.apply_snapshot(&json!({"entries":[entry("e2", "assistant", 2, "Two"), entry("e3", "user", 3, "Three")],"replacedHistory":false,"status":"idle"}));
        assert_eq!(fx.new_entries, 1);
        assert_eq!(fx.user_texts, vec!["Three".to_owned()]);
        assert!(!fx.replaced);
        assert_eq!(texts(&t), vec!["U:One", "A:Two", "U:Three"]);
    }

    #[test]
    fn a_replaced_history_discards_the_old_one() {
        let mut t = Transcript::from_entries(vec![entry("e1", "user", 1, "Old"), entry("e2", "assistant", 2, "Older")]);
        let fx = t.apply_snapshot(&json!({"entries":[entry("f1", "user", 5, "New start")],"replacedHistory":true,"status":"idle"}));
        assert!(fx.replaced);
        assert_eq!(texts(&t), vec!["U:New start"]);
        assert_eq!(t.last_entry_id(), Some("f1"));
    }

    #[test]
    fn an_attach_drops_a_half_streamed_preview() {
        let mut t = Transcript::new();
        t.apply_event(&json!({"type":"message_start","message":{"role":"assistant","timestamp":9,"content":[]}}));
        t.apply_event(&delta("half an ans"));
        t.apply_snapshot(&json!({"entries":[entry("e1", "assistant", 9, "half an answer, finished")],"status":"idle"}));
        assert_eq!(texts(&t), vec!["A:half an answer, finished"]);
    }

    #[test]
    fn steps_show_their_state_from_results_and_from_the_stream() {
        let mut t = Transcript::from_entries(vec![
            json!({"type":"message","id":"e1","message":{"role":"assistant","timestamp":5,"stopReason":"toolUse","content":[
                {"type":"text","text":"Looking into it."},
                {"type":"toolCall","id":"c1","name":"web_fetch","arguments":{"url":"https://www.example.org/page"}}]}}),
            json!({"type":"message","id":"e2","message":{"role":"toolResult","toolCallId":"c1","toolName":"web_fetch","isError":false,"content":[{"type":"text","text":"page text"}]}}),
        ]);
        assert_eq!(texts(&t), vec!["A:Looking into it.", "S:web_fetch:Done"]);

        // A tool the stream names before any message does.
        t.apply_event(&json!({"type":"agent_start"}));
        t.apply_event(&json!({"type":"tool_execution_start","toolCallId":"c2","toolName":"bash","args":{"command":"ls"}}));
        assert_eq!(texts(&t).last().unwrap(), "S:bash:Running");
        t.apply_event(&json!({"type":"tool_execution_update","toolCallId":"c2","partialResult":{"content":[{"type":"text","text":"a"}]}}));
        t.apply_event(&json!({"type":"tool_execution_update","toolCallId":"c2","partialResult":{"content":[{"type":"text","text":"a\nb"}]}}));
        match &t.items().last().unwrap().block {
            Block::Step(s) => assert_eq!(s.result, "a\nb", "partial results replace, they do not add up"),
            other => panic!("{other:?}"),
        }
        t.apply_event(&json!({"type":"tool_execution_end","toolCallId":"c2","toolName":"bash","isError":true,"result":{"content":[{"type":"text","text":"denied"}]}}));
        assert_eq!(texts(&t).last().unwrap(), "S:bash:Failed");
        assert_eq!(t.items().iter().filter(|i| matches!(i.block, Block::Step(_))).count(), 2);
    }

    #[test]
    fn a_tool_named_by_the_stream_and_then_by_a_message_is_one_step() {
        let mut t = Transcript::new();
        t.apply_event(&json!({"type":"agent_start"}));
        t.apply_event(&json!({"type":"message_end","message":{"role":"assistant","timestamp":5,"stopReason":"toolUse","content":[{"type":"toolCall","id":"c1","name":"read","arguments":{"path":"notes.md"}}]}}));
        t.apply_event(&json!({"type":"tool_execution_start","toolCallId":"c1","toolName":"read","args":{"path":"notes.md"}}));
        assert_eq!(texts(&t), vec!["S:read:Running"]);
        t.apply_event(&json!({"type":"tool_execution_end","toolCallId":"c1","toolName":"read","isError":false,"result":{}}));
        assert_eq!(texts(&t), vec!["S:read:Done"]);
    }

    #[test]
    fn questions_queue_and_status_follow_the_server() {
        let mut t = Transcript::new();
        t.apply_snapshot(&json!({"entries":[],"status":"needs_input",
            "pendingUi":[{"type":"extension_ui_request","id":"q1","method":"confirm","title":"Run this command?","message":"rm old.txt"},
                         {"type":"extension_ui_request","id":"n1","method":"notify","message":"fyi"}],
            "queue":{"steering":["first"],"followUp":["second"]}}));
        assert_eq!(t.status(), Status::NeedsInput);
        assert_eq!(t.approvals().len(), 1, "a notice is not a question");
        assert_eq!(t.approvals()[0].message, "rm old.txt");
        assert_eq!(t.queue(), ["first".to_owned(), "second".to_owned()]);

        t.add_request(&json!({"id":"q1","method":"confirm","title":"again"}));
        assert_eq!(t.approvals().len(), 1);
        t.add_request(&json!({"id":"q2","method":"select","title":"Which?","options":["A",{"label":"B"}]}));
        assert_eq!(t.approvals()[1].options, vec!["A".to_owned(), "B".to_owned()]);

        t.set_pending(&[]);
        t.set_status("streaming");
        assert!(t.approvals().is_empty());
        assert_eq!(t.status(), Status::Streaming);
        t.apply_event(&json!({"type":"queue_update","steering":[],"followUp":[]}));
        assert!(t.queue().is_empty());
        t.apply_event(&json!({"type":"agent_settled","subagentsRunning":1}));
        assert_eq!(t.waiting_subagents(), 1);
    }

    #[test]
    fn a_stopped_or_failed_answer_says_so() {
        let mut t = Transcript::new();
        t.apply_event(&json!({"type":"message_end","message":{"role":"assistant","timestamp":5,"stopReason":"aborted","content":[{"type":"text","text":"I was sayi"}]}}));
        match &t.items()[0].block {
            Block::Text { ending, .. } => assert_eq!(*ending, Ending::Stopped),
            other => panic!("{other:?}"),
        }
        t.apply_event(&json!({"type":"message_end","message":{"role":"assistant","timestamp":6,"stopReason":"aborted","content":[]}}));
        t.apply_event(&json!({"type":"message_end","message":{"role":"assistant","timestamp":7,"stopReason":"error","errorMessage":"The model is not reachable","content":[]}}));
        assert_eq!(texts(&t), vec!["A:I was sayi", "N:Stopped", "N:The model is not reachable"]);
    }

    #[test]
    fn unknown_things_are_skipped_not_errors() {
        let mut t = Transcript::from_entries(vec![
            json!({"type":"usage","id":"x1","kind":"cache_warm"}),
            json!({"type":"message","id":"x2","message":{"role":"system","sections":[]}}),
            json!({"type":"message","id":"x3","message":{"role":"user","timestamp":3,"content":"plain string"}}),
            json!("not even an object"),
        ]);
        t.apply_event(&json!({"type":"something_new","payload":[1,2,3]}));
        t.apply_event(&json!({"type":"message_update"}));
        t.apply_event(&json!({"type":"message_update","assistantMessageEvent":{"type":"sparkle_delta","contentIndex":"0"}}));
        t.apply_event(&json!({}));
        assert_eq!(texts(&t), vec!["U:plain string"]);
    }

    #[test]
    fn images_on_a_message_are_counted() {
        let t = Transcript::from_entries(vec![json!({"type":"message","id":"e1","message":{"role":"user","timestamp":1,
            "content":[{"type":"text","text":"What is this?"},{"type":"image","data":"QUJD","mimeType":"image/png"}]}})]);
        let items = t.items();
        let Block::User { text, images, .. } = &items[0].block else { panic!("a user item") };
        assert_eq!((text.as_str(), images.len(), images[0].mime.as_str(), &*images[0].data), ("What is this?", 1, "image/png", "QUJD"));
        // Asked again, it is the same data, not a second copy.
        let again = t.items();
        let Block::User { images: second, .. } = &again[0].block else { panic!("a user item") };
        assert!(std::sync::Arc::ptr_eq(&images[0].data, &second[0].data));
    }
    // Review finding 15: the blocks of stored entries are kept between streamed words, and
    // what comes out is the same as when nothing is kept.
    #[test]
    fn kept_blocks_match_fresh_ones_and_are_shared_while_words_arrive() {
        let events = vec![
            json!({"type":"agent_start"}),
            json!({"type":"message_start","message":{"role":"assistant","timestamp":30,"content":[]}}),
            json!({"type":"message_update","assistantMessageEvent":{"type":"text_start","contentIndex":0}}),
            json!({"type":"message_update","assistantMessageEvent":{"type":"text_delta","contentIndex":0,"delta":"Looking "}}),
            json!({"type":"message_update","assistantMessageEvent":{"type":"text_delta","contentIndex":0,"delta":"now."}}),
            json!({"type":"message_update","assistantMessageEvent":{"type":"toolcall_end","contentIndex":1,"toolCall":{"type":"toolCall","id":"t1","name":"read","arguments":{"path":"a.txt"}}}}),
            json!({"type":"tool_execution_start","toolCallId":"t1","toolName":"read","args":{"path":"a.txt"}}),
            json!({"type":"tool_execution_start","toolCallId":"t2","toolName":"bash","args":{"command":"ls"}}),
            json!({"type":"tool_execution_end","toolCallId":"t1","result":{"content":[{"type":"text","text":"ok"}]}}),
            json!({"type":"message_end","message":{"role":"assistant","timestamp":30,"stopReason":"toolUse","content":[{"type":"text","text":"Looking now."},{"type":"toolCall","id":"t1","name":"read","arguments":{"path":"a.txt"}}]}}),
            json!({"type":"message_start","message":{"role":"assistant","timestamp":40,"content":[]}}),
            json!({"type":"message_update","assistantMessageEvent":{"type":"text_delta","contentIndex":0,"delta":"Done"}}),
            json!({"type":"entry_appended","entry":{"type":"message","id":"e3","message":{"role":"assistant","timestamp":30,"stopReason":"toolUse","content":[{"type":"text","text":"Looking now."},{"type":"toolCall","id":"t1","name":"read","arguments":{"path":"a.txt"}}]}}}),
            json!({"type":"message_update","assistantMessageEvent":{"type":"text_delta","contentIndex":0,"delta":" and dusted."}}),
            json!({"type":"message_end","message":{"role":"assistant","timestamp":40,"stopReason":"stop","content":[{"type":"text","text":"Done and dusted."}]}}),
            json!({"type":"agent_settled"}),
        ];
        let start = || Transcript::from_entries(vec![entry("e1", "user", 10, "Hi"), entry("e2", "assistant", 20, "Hello")]);
        let mut warm = start();
        for (n, e) in events.iter().enumerate() {
            warm.apply_event(e);
            let seen = warm.items();
            let mut cold = start();
            for e in &events[..=n] {
                cold.apply_event(e);
            }
            assert_eq!(seen, cold.items(), "after event {n}");
        }

        let mut t = start();
        t.apply_event(&events[0]);
        t.apply_event(&events[1]);
        let a = t.shared_items();
        t.apply_event(&events[3]);
        let b = t.shared_items();
        t.apply_event(&events[4]);
        let c = t.shared_items();
        assert!(Arc::ptr_eq(&a[0].0, &b[0].0) && Arc::ptr_eq(&b[1].0, &c[1].0), "stored blocks are the same ones while words arrive");
        assert_eq!(c.len(), 3);
        assert!(c[2].live);
    }

    fn words(t: &Transcript) -> Vec<String> {
        texts(t).iter().map(|x| x[2..].to_owned()).collect()
    }

    fn marker(id: &str, from: &str, version: i64) -> Value {
        json!({"type":"custom","customType":"hearth-rewind","id":id,"data":{"from":from,"version":version,"retry":false}})
    }

    #[test]
    fn a_newer_version_takes_the_place_of_the_old_one_and_keeps_it() {
        let mut all = vec![entry("e1", "user", 1, "Hi"), entry("e2", "assistant", 2, "Hello."), entry("e3", "user", 3, "Plan"), entry("e4", "assistant", 4, "A plan.")];
        all.extend([marker("m1", "e3", 2), entry("e5", "user", 5, "Plan Monday"), entry("e6", "assistant", 6, "Monday.")]);
        all.extend([marker("m2", "e5", 3), entry("e7", "user", 7, "Plan Tuesday")]);
        let t = Transcript::from_entries(all.clone());
        assert_eq!(words(&t), ["Hi", "Hello.", "Plan Tuesday"]);
        let v = t.versions();
        assert_eq!((v.number("e7"), v.number("e5"), v.number("e1")), (Some(3), Some(2), None));
        let of = |x: &Vec<ItemRef>| x.iter().map(|i| i.entry.clone()).collect::<Vec<_>>();
        assert_eq!(v.older("e7").iter().map(of).collect::<Vec<_>>(), [["e3", "e4"], ["e5", "e6"]], "oldest first");
        assert!(v.is_old("e3") && v.is_old("e5") && !v.is_old("e7") && !v.is_old("e4"));

        // One by one, as they come in, it is the same.
        let mut live = Transcript::new();
        all.iter().for_each(|e| {
            live.apply_event(&json!({"type":"entry_appended","entry":e}));
            live.items();
        });
        assert_eq!((words(&live), live.versions()), (words(&t), t.versions()));

        // The first message of all.
        all.extend([marker("m3", "e1", 2), entry("e8", "user", 8, "Hey")]);
        let t = Transcript::from_entries(all);
        assert_eq!(words(&t), ["Hey"]);
        assert_eq!(of(&t.versions().older("e8")[0]), ["e1", "e2", "e7"]);
    }

    #[test]
    fn a_marker_that_was_taken_back_or_names_nothing_changes_nothing() {
        let mut all = vec![entry("e1", "user", 1, "Hi"), entry("e2", "assistant", 2, "Hello."), marker("m1", "e1", 2), entry("e3", "user", 3, "Hey")];
        assert_eq!(words(&Transcript::from_entries(all.clone())), ["Hey"]);
        all.push(json!({"type":"custom","customType":"hearth-rewind-undone","id":"u1","data":{"of":"m1"}}));
        let t = Transcript::from_entries(all.clone());
        assert_eq!(words(&t), ["Hi", "Hello.", "Hey"]);
        assert_eq!(t.versions().number("e3"), None);
        all.extend([marker("m2", "gone", 2), marker("m3", "e2", 2), json!({"type":"custom","customType":"hearth-rewind","id":"m4"}), entry("e4", "user", 4, "Still here")]);
        let t = Transcript::from_entries(all);
        assert_eq!(words(&t), ["Hi", "Hello.", "Hey", "Still here"], "an answer is not a message of the person");
        assert_eq!(t.versions().number("e4"), None);
    }

    #[test]
    fn what_an_automation_wrote_carries_its_name_once() {
        let by = |mut e: Value, name: &str| {
            e["message"]["automation"] = json!(name);
            e
        };
        let mut t = Transcript::from_entries(vec![
            by(entry("e1", "user", 1, "Look at the news and tell me"), "Morning news"),
            entry("e2", "assistant", 2, "Rain."),
            entry("e3", "assistant", 3, "And wind."),
            entry("e4", "user", 4, "Thanks"),
            entry("e5", "assistant", 5, "Sure."),
            // One that spoke without a prompt.
            by(entry("e6", "assistant", 6, "Water the beds."), "Garden"),
            by(entry("e7", "assistant", 7, "And the pots."), "Garden"),
        ]);
        let stored = ["R:Morning news", "A:Rain.", "A:And wind.", "U:Thanks", "A:Sure.", "R:Garden", "A:Water the beds.", "A:And the pots."];
        assert_eq!(texts(&t), stored);
        // Live, before it is stored: the same name is not said again.
        let end = |e: Value| json!({"type":"message_end","message":e["message"]});
        t.apply_event(&end(by(entry("", "assistant", 8, "And the seeds."), "Garden")));
        assert_eq!(texts(&t)[8..], ["A:And the seeds."]);
        t.apply_event(&end(by(entry("", "assistant", 9, "Backed up."), "Backup")));
        assert_eq!(texts(&t)[9..], ["R:Backup", "A:Backed up."]);
    }

    #[test]
    fn an_automation_is_known_by_each_way_the_server_says_it() {
        let named = |more: Value, text: &str| {
            let mut m = entry("e1", "user", 1, text);
            more.as_object().unwrap().iter().for_each(|(k, v)| m["message"][k] = v.clone());
            texts(&Transcript::from_entries(vec![m]))
        };
        assert_eq!(named(json!({"source":"automation","automationName":"Backup"}), "x"), ["R:Backup"]);
        assert_eq!(named(json!({"source":"automation","name":"Backup"}), "x"), ["R:Backup"]);
        assert_eq!(named(json!({"source":"automation"}), "x"), ["R:Automation"]);
        assert_eq!(named(json!({}), "[[automation: Backup ]]\nCopy the files"), ["R:Backup"], "a live message still has the first line");
        assert_eq!(named(json!({"automation":" "}), "a [[automation:x]] b"), ["U:a [[automation:x]] b"]);
        assert_eq!(named(json!({}), "[[automation: ]]\nHi"), ["U:[[automation: ]]\nHi"]);
        // With the line and without it, it is the same row.
        let key = |more: Value, text: &str| {
            let mut e = entry("e1", "user", 7, text);
            more.as_object().unwrap().iter().for_each(|(k, v)| e["message"][k] = v.clone());
            Transcript::from_entries(vec![e]).items().remove(0).key
        };
        assert_eq!(key(json!({}), "[[automation:Backup]]\nCopy"), key(json!({"automation":"Backup"}), "Copy"));
    }

    #[test]
    fn what_the_server_wrote_itself_ran_no_model() {
        let by_server = |id: &str| {
            let mut e = entry(id, "assistant", 3, "Your timer ended.");
            e["message"]["provider"] = json!("hearth");
            e
        };
        let run = [entry("e1", "user", 1, "Hi"), entry("e2", "assistant", 2, "Hello.")];
        let ends = |more: Vec<Value>| Transcript::from_entries(run.iter().cloned().chain(more).collect()).ends_with_the_server();
        assert!(!ends(vec![]));
        assert!(ends(vec![by_server("e3")]));
        assert!(!ends(vec![by_server("e3"), entry("e4", "assistant", 4, "Something else.")]));
        // Written while the chat is open: it is not among the stored entries yet.
        let mut live = Transcript::from_entries(run.to_vec());
        live.apply_event(&json!({"type":"message_end","message":by_server("e3")["message"]}));
        assert!(live.ends_with_the_server());
        assert!(!Transcript::from_entries(vec![]).ends_with_the_server());
    }

    #[test]
    fn what_an_automation_said_is_not_the_persons_to_change() {
        let mut auto = entry("e1", "user", 1, "Morning");
        auto["message"]["automation"] = json!("Morning news");
        let t = Transcript::from_entries(vec![auto, entry("e2", "assistant", 2, "News."), entry("e3", "user", 3, "Thanks")]);
        let can = crate::attach::ChatCan::from_json(&json!({"again":{"ok":true}}));
        assert!(!t.versions().may("e1", &can, true, false));
        assert!(t.versions().may("e3", &can, true, false));
    }
}
