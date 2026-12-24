//! The chats of one connection. Keeps the rule for the person's messages:
//!
//! From Send until the server has answered for it, a message is on disk and has a chat task
//! that will send it, whatever is closed, switched or killed. So a chat the screen closes keeps
//! running unseen until its messages are settled ([`Chat::close`]), opening it again gives the
//! same task back, and every session with messages left on disk is started when the connection
//! is there ([`Hub::send_waiting`]).

use std::collections::HashMap;
use std::sync::{Arc, Mutex};

use crate::cache::Cache;
use crate::chat::{Chat, ChatOptions};
use crate::json::JsonExt;
use crate::link::Link;
use crate::transcript::Approval;
use crate::wire::WireError;

/// See the module text. Cheap to clone.
#[derive(Clone)]
pub struct Hub {
    rt: tokio::runtime::Handle,
    link: Link,
    server: String,
    cache: Option<Cache>,
    options: ChatOptions,
    /// The running chat tasks, by session.
    chats: Arc<Mutex<HashMap<String, Chat>>>,
}

impl Hub {
    /// `server` is the address text saved copies and kept messages are filed under.
    pub fn new(rt: &tokio::runtime::Handle, link: Link, server: &str, cache: Option<Cache>, options: ChatOptions) -> Hub {
        Hub { rt: rt.clone(), link, server: server.to_owned(), cache, options, chats: Arc::new(Mutex::new(HashMap::new())) }
    }

    fn start(&self, session: &str, chat: &str, unwatched: bool) -> Chat {
        let mut chats = self.chats.lock().unwrap();
        chats.retain(|_, c| c.is_alive());
        if let Some(running) = chats.get(session) {
            if !unwatched {
                running.watch();
            }
            return running.clone();
        }
        let options = ChatOptions { chat: chat.to_owned(), unwatched, ..self.options.clone() };
        let opened = Chat::open(&self.rt, self.link.clone(), &self.server, session, self.cache.clone(), options);
        chats.insert(session.to_owned(), opened.clone());
        opened
    }

    /// Opens the session of `chat` for the screen. A task that still runs unseen is taken up
    /// again, with whatever it has on its way.
    pub fn open(&self, session: &str, chat: &str) -> Chat {
        self.start(session, chat, false)
    }

    /// Starts, unseen, every session that has messages on disk still to go out. `sessions` says
    /// where each chat lives now (chat id, session id): messages kept for a session its chat has
    /// left follow the chat first. Call when the chat list is known, after every connect.
    /// Returns how many sessions were started or already ran.
    pub async fn send_waiting(&self, sessions: &[(String, String)]) -> usize {
        let Some(cache) = self.cache.clone() else { return 0 };
        for q in cache.queues(&self.server) {
            if let Some((_, now)) = sessions.iter().find(|(chat, _)| *chat == q.chat) {
                if *now != q.session {
                    self.moved(&q.session, now, &q.chat).await;
                }
            }
        }
        let mut started = 0;
        for q in cache.queues(&self.server).into_iter().filter(|q| q.to_send) {
            self.start(&q.session, &q.chat, true);
            started += 1;
        }
        started
    }

    /// `chat` left the session `from` for `to` (a model on another engine was picked, here or
    /// elsewhere). The old task stops without sending anything more, and what it had not been
    /// answered for goes to the new session's file. Open the new session after this returns.
    pub async fn moved(&self, from: &str, to: &str, chat: &str) {
        if from == to {
            return;
        }
        let old = self.chats.lock().unwrap().remove(from);
        if let Some(old) = old {
            // The task writes its messages out as it stops.
            old.abandon();
            old.stopped().await;
        }
        if let Some(cache) = &self.cache {
            cache.move_queue(&self.server, from, to, chat);
        }
        // A task that already runs for the new session reads its file again.
        let running = self.chats.lock().unwrap().get(to).cloned();
        if let Some(running) = running {
            running.reload();
        }
    }

    fn task(&self, session: &str) -> Option<Chat> {
        let mut chats = self.chats.lock().unwrap();
        chats.retain(|_, c| c.is_alive());
        chats.get(session).cloned()
    }

    /// The newest answer text of a chat that is open here, for its "finished" notification.
    /// `None` for a chat with no task (its list row's preview is used then).
    pub fn last_answer(&self, session: &str) -> Option<String> {
        let view = self.task(session)?.view();
        let view = view.borrow();
        view.items.iter().rev().find_map(|i| match &i.block {
            crate::transcript::Block::Text { text, .. } if !text.trim().is_empty() => Some(text.clone()),
            _ => None,
        })
    }

    /// What `session` is asking right now, for a notification. A chat that is open (seen or
    /// not) is read from its own task. Any other is attached to just long enough to read the
    /// questions, and let go again unless the screen opened it meanwhile.
    pub async fn pending(&self, session: &str) -> Result<Vec<Approval>, WireError> {
        self.pending_with(session, None).await
    }

    /// The same when the question `wanted` was just told of: waits for that one, not for any.
    pub async fn pending_with(&self, session: &str, wanted: Option<&str>) -> Result<Vec<Approval>, WireError> {
        if let Some(task) = self.task(session) {
            // The question travels beside the status that led here: give it a moment.
            let mut view = task.view();
            for _ in 0..40 {
                if view.borrow().approvals.iter().any(|a| wanted.is_none_or(|w| a.id == w)) {
                    break;
                }
                let _ = tokio::time::timeout(std::time::Duration::from_millis(50), view.changed()).await;
            }
            let asked = view.borrow().approvals.clone();
            return Ok(asked);
        }
        let snapshot = self.link.request("sessions.attach", Some(session), serde_json::json!({})).await?;
        let asked = snapshot.arr_at("pendingUi").iter().filter_map(Approval::from_json).collect();
        self.let_go(session);
        Ok(asked)
    }

    /// The stored entries of a session its chat has left, to read: from the server, else as last
    /// saved here. `None` when there is neither.
    pub async fn read(&self, session: &str) -> Option<Vec<serde_json::Value>> {
        let asked = self.link.request("sessions.attach", Some(session), serde_json::json!({})).await;
        if let Ok(snapshot) = asked {
            self.let_go(session);
            return Some(snapshot.arr_at("entries").to_vec());
        }
        self.cache.as_ref()?.load(&self.server, session).map(|saved| saved.entries)
    }

    /// Answers a yes-or-no question of `session` from outside its chat (a notification).
    /// The answer is for that question's id only: one that was answered already is refused
    /// by the server, and that comes back as the error.
    pub async fn answer(&self, session: &str, request: &str, yes: bool) -> Result<(), WireError> {
        let seen = self.task(session).is_some();
        if !seen {
            self.link.request("sessions.attach", Some(session), serde_json::json!({})).await?;
        }
        let response = serde_json::json!({"type": "extension_ui_response", "id": request, "confirmed": yes});
        let sent = self.link.request("pi.ui_response", Some(session), serde_json::json!({ "response": response })).await;
        if !seen {
            self.let_go(session);
        }
        sent.map(|_| ())
    }

    /// Leaves a session that no chat task here has open. The list stays locked until the request
    /// is in the line, so a chat opened meanwhile says hello after it.
    fn let_go(&self, session: &str) {
        let mut chats = self.chats.lock().unwrap();
        chats.retain(|_, c| c.is_alive());
        if !chats.contains_key(session) {
            self.link.request_ordered("sessions.detach", Some(session), serde_json::json!({}), self.link.request_timeout());
        }
    }

    /// The chats with messages on this computer that only the person can send (they were refused).
    pub fn not_sent(&self) -> Vec<String> {
        self.cache.iter().flat_map(|c| c.queues(&self.server)).filter(|q| !q.to_send).map(|q| q.chat).collect()
    }

    /// How many chat tasks run (seen or unseen).
    pub fn running(&self) -> usize {
        let mut chats = self.chats.lock().unwrap();
        chats.retain(|_, c| c.is_alive());
        chats.len()
    }
}
