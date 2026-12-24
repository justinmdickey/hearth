//! Changing one of one's own messages, or sending it again, and going on from there. The old
//! version stays to look at. What goes out and when is here; the words are the phone's.

use std::collections::{HashMap, HashSet};

use serde_json::{json, Value};

use crate::api::{seg, Api, ApiError};
use crate::attach::ChatCan;
use crate::json::JsonExt;
use crate::transcript::{Block, ItemRef};

pub const CHANGE: &str = "Change message";
pub const RETRY: &str = "Try again";
pub const CHANGE_SEND: &str = "Change and send";
/// Asked only where the old version used a tool that does more than look.
pub const STAYS: &str = "The chat goes back to this message. Files that were changed, commits and anything already sent stay as they are.";
pub const LOST: &str = "No answer from the server. Try again: it is sent only once.";
const NO: &str = "That can\u{2019}t be done now";

/// Which version of a message stands in the chat, and what stood there before.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Versions {
    /// By a message's entry: its number, and the marker that took the version before out.
    now: HashMap<String, (i64, String)>,
    /// By marker: everything from that message to the end.
    was: HashMap<String, Vec<ItemRef>>,
    /// Messages an automation wrote: not the person's to change.
    automatic: HashSet<String>,
}

impl Versions {
    pub(crate) fn took_out(&mut self, marker: &str, items: Vec<ItemRef>) {
        self.was.insert(marker.to_owned(), items);
    }

    pub(crate) fn stands(&mut self, entry: &str, number: i64, marker: &str) {
        self.now.insert(entry.to_owned(), (number, marker.to_owned()));
    }

    pub(crate) fn by_automation(&mut self, entry: &str) {
        self.automatic.insert(entry.to_owned());
    }

    /// 2 and more for a message that was changed or tried again.
    pub fn number(&self, entry: &str) -> Option<i64> {
        self.now.get(entry).map(|(n, _)| *n)
    }

    /// The versions before the one in the chat, oldest first.
    pub fn older(&self, entry: &str) -> Vec<Vec<ItemRef>> {
        let mut out = Vec::new();
        let mut at = entry.to_owned();
        while out.len() < self.was.len() {
            let Some(was) = self.now.get(&at).and_then(|(_, marker)| self.was.get(marker)) else { break };
            out.push(was.clone());
            let Some(first) = was.first().filter(|i| matches!(i.block, Block::User { .. })) else { break };
            at.clone_from(&first.entry);
        }
        out.reverse();
        out
    }

    /// Whether this message was replaced by a newer version.
    pub fn is_old(&self, entry: &str) -> bool {
        self.was.values().any(|v| v.first().is_some_and(|i| i.entry == entry))
    }

    /// Whether the message can be changed or tried again: only where the server says this chat
    /// can, and while nothing runs.
    pub fn may(&self, entry: &str, can: &ChatCan, online: bool, running: bool) -> bool {
        online && !running && !entry.is_empty() && can.again.as_ref().is_some_and(|c| c.ok) && !self.automatic.contains(entry)
    }
}

/// What the server says it would do.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Ask {
    pub ok: bool,
    pub message: Option<String>,
    /// The message as it was written.
    pub text: String,
    /// A tool was used that does not only look.
    pub changed: bool,
}

/// One message on its way to being changed, or tried again.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Open {
    pub message: String,
    pub change: bool,
    pub text: String,
    pub sending: bool,
    pub problem: Option<String>,
    /// Not there until the server has said what it would do.
    pub ask: Option<Ask>,
}

/// What to do next.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Next {
    Nothing,
    /// Show it: the words to change, or the question whether to try.
    Show,
    /// Nothing to ask: it goes.
    Send,
    /// It is over; one line for the person.
    Say(String),
}

/// What goes to the server.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Request {
    pub message: String,
    pub id: String,
    /// `None`: the same message, exactly as it was.
    pub text: Option<String>,
}

/// The one message that is open, and what was typed for others.
#[derive(Debug, Default)]
pub struct Again {
    open: Option<Open>,
    drafts: HashMap<String, String>,
    /// The id a text of a message went out under: the same words again are the same request.
    ids: HashMap<(String, Option<String>), String>,
}

impl Again {
    pub fn open(&self) -> Option<&Open> {
        self.open.as_ref()
    }

    /// False while another one is open.
    pub fn begin(&mut self, message: &str, change: bool) -> bool {
        if self.open.is_some() {
            return false;
        }
        self.open = Some(Open { message: message.to_owned(), change, ..Open::default() });
        true
    }

    /// The server said what it would do.
    pub fn asked(&mut self, message: &str, ask: Ask) -> Next {
        let Some(o) = self.open.as_mut().filter(|o| o.message == message && o.ask.is_none()) else { return Next::Nothing };
        if !ask.ok {
            self.open = None;
            return Next::Say(ask.message.unwrap_or_else(|| NO.to_owned()));
        }
        o.text = self.drafts.get(message).cloned().unwrap_or_else(|| ask.text.clone());
        let goes = !o.change && !ask.changed;
        o.ask = Some(ask);
        if goes {
            Next::Send
        } else {
            Next::Show
        }
    }

    /// The server's word on [`begin`](Self::begin), or why there is none.
    pub fn heard(&mut self, message: &str, ask: Result<Ask, ApiError>) -> Next {
        match ask {
            Ok(ask) => self.asked(message, ask),
            Err(_) if self.open.as_ref().is_none_or(|o| o.message != message) => Next::Nothing,
            Err(e) => {
                self.close();
                Next::Say(e.plain())
            }
        }
    }

    pub fn typed(&mut self, text: &str) {
        if let Some(o) = self.open.as_mut().filter(|o| o.text != text) {
            self.drafts.insert(o.message.clone(), text.to_owned());
            text.clone_into(&mut o.text);
            o.problem = None;
        }
    }

    /// An empty box is fine only for a message that had no words (pictures or files alone).
    pub fn may_send(&self) -> bool {
        self.open.as_ref().is_some_and(|o| !o.sending && o.ask.as_ref().is_some_and(|a| !o.change || !o.text.trim().is_empty() || a.text.trim().is_empty()))
    }

    /// What goes out now, once: `None` while it is on its way.
    pub fn send(&mut self) -> Option<Request> {
        if !self.may_send() {
            return None;
        }
        let o = self.open.as_mut()?;
        (o.sending, o.problem) = (true, None);
        let was = o.ask.as_ref().map_or("", |a| a.text.trim());
        let text = Some(o.text.trim().to_owned()).filter(|t| o.change && t != was);
        let id = self.ids.entry((o.message.clone(), text.clone())).or_insert_with(crate::attach::uuid).clone();
        Some(Request { message: o.message.clone(), id, text })
    }

    /// The server took it.
    pub fn sent(&mut self, message: &str) {
        self.drafts.remove(message);
        self.open.take_if(|o| o.message == message);
    }

    /// Refused is an answer; no answer may mean it went. Either way the words stay in sight.
    pub fn failed(&mut self, message: &str, e: &ApiError) -> Next {
        let Some(o) = self.open.as_mut().filter(|o| o.message == message) else { return Next::Nothing };
        let lost = *e == ApiError::Unreachable;
        let line = if lost { LOST.to_owned() } else { e.plain() };
        if !o.change && !lost && !o.ask.as_ref().is_some_and(|a| a.changed) {
            self.open = None;
            return Next::Say(line);
        }
        (o.sending, o.problem) = (false, Some(line));
        Next::Show
    }

    /// Closed without a word: what was typed is there again when it opens.
    pub fn close(&mut self) {
        self.open = None;
    }

    /// Cancel lets go of what was typed.
    pub fn cancel(&mut self) {
        if let Some(o) = self.open.take() {
            self.drafts.remove(&o.message);
        }
    }

    /// A newer version of the open message is in the chat already, so it went. True when it closed.
    pub fn arrived(&mut self, versions: &Versions) -> bool {
        let gone = self.open.as_ref().map(|o| o.message.clone()).filter(|m| versions.is_old(m));
        gone.iter().for_each(|m| self.sent(m));
        gone.is_some()
    }
}

impl Api {
    /// What changing a message would do. Changes nothing.
    pub async fn again_ask(&self, chat: &str, profile: &str, message: &str) -> Result<Ask, ApiError> {
        let v = self.get(&format!("/api/chats/{}/again", seg(chat)), &[("profile", profile), ("message", message)]).await?;
        let said = v.str_at("message").filter(|m| !m.trim().is_empty()).map(str::to_owned);
        Ok(Ask { ok: v.bool_at("ok") == Some(true), message: said, text: v.str_at("text").unwrap_or("").to_owned(), changed: v.bool_at("mayHaveChanged") == Some(true) })
    }

    /// Goes back to a message and sends it, changed or as it was. Pictures and files stay on it.
    pub async fn again(&self, chat: &str, profile: &str, r: &Request) -> Result<(), ApiError> {
        let mut body = json!({"messageId": r.message, "requestId": r.id});
        if let Some(t) = &r.text {
            body["text"] = Value::String(t.clone());
        }
        self.post(&format!("/api/chats/{}/again?profile={}", seg(chat), seg(profile)), body).await.map(|_| ())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use pretty_assertions::assert_eq;

    fn ask(text: &str, changed: bool) -> Ask {
        Ask { ok: true, message: None, text: text.into(), changed }
    }

    #[test]
    fn trying_again_asks_only_where_something_may_have_changed() {
        let mut a = Again::default();
        assert!(a.begin("m", false));
        assert!(!a.begin("n", true), "one at a time");
        assert_eq!(a.send(), None, "not before the server has said what it would do");
        assert_eq!(a.asked("other", ask("x", false)), Next::Nothing);
        assert_eq!(a.asked("m", ask("Hello", false)), Next::Send);
        let r = a.send().unwrap();
        assert_eq!((r.message.as_str(), r.text.clone()), ("m", None));
        assert_eq!(a.send(), None, "once");
        a.sent("m");
        a.begin("m", false);
        assert_eq!(a.asked("m", ask("Hello", true)), Next::Show);
        assert_ne!(a.send(), None);
    }

    #[test]
    fn words_typed_are_kept_until_they_went_or_were_let_go() {
        let mut a = Again::default();
        a.begin("m", true);
        a.asked("m", ask("Hello", false));
        assert_eq!(a.open().unwrap().text, "Hello");
        a.typed("Hello there");
        a.close();
        a.begin("m", true);
        a.asked("m", ask("Hello", false));
        assert_eq!(a.open().unwrap().text, "Hello there", "closed, not cancelled");
        a.cancel();
        a.begin("m", true);
        a.asked("m", ask("Hello", false));
        assert_eq!(a.open().unwrap().text, "Hello");
        a.typed("  ");
        assert!(!a.may_send(), "nothing is no message");
        a.typed(" Hello ");
        assert_eq!(a.send().unwrap().text, None, "the same words are the same message");
        a.sent("m");
        a.begin("p", true);
        a.asked("p", ask("", false));
        assert!(a.may_send(), "a picture alone had no words");
    }

    #[test]
    fn the_same_words_are_the_same_request_and_others_are_not() {
        let mut a = Again::default();
        a.begin("m", true);
        a.asked("m", ask("Hello", false));
        a.typed("One");
        let one = a.send().unwrap();
        assert_eq!(a.failed("m", &ApiError::Unreachable), Next::Show);
        assert_eq!(a.open().unwrap().problem.as_deref(), Some(LOST));
        let again = a.send().unwrap();
        a.failed("m", &ApiError::Unreachable);
        a.typed("Two");
        assert_eq!(a.open().unwrap().problem, None);
        let two = a.send().unwrap();
        assert_eq!((again.id == one.id, two.id == one.id), (true, false));
    }

    #[test]
    fn a_refused_try_says_why_and_a_refused_change_keeps_its_words() {
        let no = ApiError::Server { status: 409, message: "Stop the chat first".into(), code: "conflict".into() };
        let mut a = Again::default();
        a.begin("m", false);
        a.asked("m", ask("Hello", false));
        a.send();
        assert_eq!(a.failed("m", &no), Next::Say("Stop the chat first".into()));
        assert!(a.open().is_none());
        a.begin("m", true);
        a.asked("m", ask("Hello", false));
        a.typed("Other");
        a.send();
        assert_eq!(a.failed("m", &no), Next::Show);
        assert_eq!((a.open().unwrap().text.as_str(), a.open().unwrap().problem.as_deref()), ("Other", Some("Stop the chat first")));
    }
}
