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
use crate::link::Link;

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

    /// How many chat tasks run (seen or unseen).
    pub fn running(&self) -> usize {
        let mut chats = self.chats.lock().unwrap();
        chats.retain(|_, c| c.is_alive());
        chats.len()
    }
}
