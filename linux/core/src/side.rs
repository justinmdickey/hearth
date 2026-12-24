//! Something asked about a chat that does not go into it. It is answered apart, while the chat's
//! own work goes on, and can be let go or made a chat of its own. The words are the phone's.

use std::collections::{HashMap, HashSet};

use serde_json::{json, Value};

use crate::api::{seg, Api, ApiError};
use crate::json::JsonExt;

pub const ASK: &str = "Ask on the side";
pub const APART: &str = "This does not go into the chat.";
pub const CHAT: &str = "Make it a chat";
pub const OPEN: &str = "Open chat";
pub const CUT: &str = "The answer stopped at its length limit.";
pub const FAILED: &str = "No answer came";
pub const LOST: &str = "No answer from the server. Ask again: it is asked only once.";
pub const STAYS: &str = "No answer from the server. Try again.";

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum State {
    #[default]
    Running,
    Done,
    Failed,
}

/// One question and its answer.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Question {
    pub id: String,
    pub chat: String,
    pub question: String,
    pub state: State,
    pub answer: String,
    /// The answer stopped at its length limit.
    pub cut: bool,
    pub error: Option<String>,
    pub at: i64,
    /// The chat it was made into.
    pub became: Option<String>,
}

impl Question {
    pub fn from_json(v: &Value) -> Option<Question> {
        let words = |k: &str| v.str_at(k).filter(|s| !s.trim().is_empty()).map(str::to_owned);
        Some(Question {
            id: words("id")?,
            chat: v.str_at("chatId").unwrap_or("").to_owned(),
            question: v.str_at("question").unwrap_or("").to_owned(),
            state: match v.str_at("status") {
                Some("running") => State::Running,
                Some("done") => State::Done,
                _ => State::Failed,
            },
            answer: v.str_at("answer").unwrap_or("").to_owned(),
            cut: v.bool_at("cut") == Some(true),
            error: words("error"),
            at: v.i64_at("at").unwrap_or(0),
            became: words("becameChat"),
        })
    }

    /// The line above the message box.
    pub fn line(&self) -> &'static str {
        match self.state {
            State::Running => "Answering on the side\u{2026}",
            State::Done => "Answered on the side",
            State::Failed => "No answer on the side",
        }
    }
}

/// What the server said about a question that changed.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Change {
    Gone(String),
    Read(String),
}

/// The questions on the side of one chat, newest first.
#[derive(Clone, Debug, Default)]
pub struct Side {
    pub list: Vec<Question>,
    /// The one that is looked at; `None`: the page to ask.
    pub shown: Option<String>,
    pub open: bool,
    pub text: String,
    pub sending: bool,
    pub problem: Option<String>,
    /// Asked here, and the answer not looked at yet.
    unseen: HashSet<String>,
    /// Let go: these never come back with an older look.
    gone: HashSet<String>,
    /// What changed while the list was being read is newer than the list.
    heard: HashSet<String>,
    ids: HashMap<String, String>,
}

impl Side {
    pub fn one(&self) -> Option<&Question> {
        self.list.iter().find(|q| Some(&q.id) == self.shown.as_ref())
    }

    /// What waits above the message box while the questions are closed: one with an answer first.
    pub fn waiting(&self) -> Option<&Question> {
        let mine = || self.list.iter().filter(|q| self.unseen.contains(&q.id));
        if self.open {
            return None;
        }
        mine().find(|q| q.state != State::Running).or_else(|| mine().next())
    }

    /// One question as the server has it now. An answer that is here is not taken back by an
    /// older look at the same question.
    pub fn keep(&mut self, q: Question) {
        if self.gone.contains(&q.id) {
            return;
        }
        self.heard.insert(q.id.clone());
        match self.list.iter_mut().find(|x| x.id == q.id) {
            Some(was) if q.state == State::Running && was.state != State::Running => {}
            Some(was) => *was = q,
            None => self.list.push(q),
        }
        self.sort();
    }

    fn sort(&mut self) {
        self.list.sort_by_key(|q| std::cmp::Reverse(q.at));
    }

    pub fn drop(&mut self, id: &str) {
        self.gone.insert(id.to_owned());
        self.unseen.remove(id);
        self.list.retain(|q| q.id != id);
        self.shown.take_if(|s| s == id);
    }

    /// Before the list is read.
    pub fn reading(&mut self) {
        self.heard.clear();
    }

    pub fn read(&mut self, all: Vec<Question>) {
        self.list.retain(|q| self.heard.contains(&q.id));
        self.list.extend(all.into_iter().filter(|q| !self.heard.contains(&q.id) && !self.gone.contains(&q.id)));
        self.sort();
        let there: HashSet<&String> = self.list.iter().map(|q| &q.id).collect();
        self.shown.take_if(|s| !there.contains(s));
        self.unseen.retain(|s| there.contains(s));
    }

    /// `side.changed`, when it is about this chat.
    pub fn changed(&self, frame: &Value, chat: &str, profile: &str) -> Option<Change> {
        if frame.str_at("chatId") != Some(chat) || frame.str_at("profile").is_some_and(|p| p != profile) {
            return None;
        }
        let id = frame.str_at("id")?.to_owned();
        Some(if frame.str_at("status") == Some("discarded") { Change::Gone(id) } else { Change::Read(id) })
    }

    /// Opens the page to ask. `typed`, what stands in the message box, is the question unless
    /// another one was begun here.
    pub fn ask_page(&mut self, typed: &str) {
        (self.open, self.shown, self.problem) = (true, None, None);
        if self.text.trim().is_empty() {
            typed.clone_into(&mut self.text);
        }
    }

    pub fn show(&mut self, id: Option<&str>) {
        self.seen();
        (self.open, self.shown, self.problem) = (true, id.map(str::to_owned), None);
        self.seen();
    }

    pub fn close(&mut self) {
        self.seen();
        (self.open, self.shown, self.problem) = (false, None, None);
    }

    /// The one that is open was looked at, when it has its answer.
    fn seen(&mut self) {
        if let Some(id) = self.one().filter(|q| q.state != State::Running).map(|q| q.id.clone()) {
            self.unseen.remove(&id);
        }
    }

    pub fn typed(&mut self, text: &str) {
        if self.text != text {
            text.clone_into(&mut self.text);
            self.problem = None;
        }
    }

    pub fn may_ask(&self) -> bool {
        !self.sending && !self.text.trim().is_empty()
    }

    /// The words and the id they go out under, once. The same words again after no answer are
    /// the same question.
    pub fn ask(&mut self) -> Option<(String, String)> {
        if !self.may_ask() {
            return None;
        }
        (self.sending, self.problem) = (true, None);
        let words = self.text.trim().to_owned();
        let id = self.ids.entry(words.clone()).or_insert_with(crate::attach::uuid).clone();
        Some((words, id))
    }

    /// The server has the question.
    pub fn asked(&mut self, words: &str, q: Question) {
        self.ids.remove(words);
        self.sending = false;
        self.unseen.insert(q.id.clone());
        if self.text.trim() == words {
            self.text.clear();
        }
        if self.open {
            self.shown = Some(q.id.clone());
        }
        self.keep(q);
    }

    pub fn not_asked(&mut self, words: &str, e: &ApiError) {
        let lost = *e == ApiError::Unreachable;
        if !lost {
            self.ids.remove(words);
        }
        (self.sending, self.problem) = (false, Some(if lost { LOST.to_owned() } else { e.plain() }));
    }

    /// Begins to let one go, or to make it a chat. False while something else is on its way.
    pub fn act(&mut self) -> bool {
        let free = !self.sending;
        if free {
            (self.sending, self.problem) = (true, None);
        }
        free
    }

    pub fn acted(&mut self, e: Option<&ApiError>) {
        self.sending = false;
        self.problem = e.map(|e| if *e == ApiError::Unreachable { STAYS.to_owned() } else { e.plain() });
    }

    pub fn became(&mut self, id: &str, chat: &str) {
        self.unseen.remove(id);
        if let Some(q) = self.list.iter_mut().find(|q| q.id == id) {
            q.became = Some(chat.to_owned());
        }
        self.close();
    }
}

impl Api {
    fn side(id: &str, what: &str, profile: &str) -> String {
        format!("/api/side-questions/{}{what}?profile={}", seg(id), seg(profile))
    }

    pub async fn ask_side(&self, chat: &str, profile: &str, text: &str, id: &str) -> Result<Question, ApiError> {
        let v = self.post(&format!("/api/chats/{}/side-questions?profile={}", seg(chat), seg(profile)), json!({"text": text, "requestId": id})).await?;
        v.get("sideQuestion").and_then(Question::from_json).ok_or(ApiError::NotHearth)
    }

    pub async fn sides(&self, chat: &str, profile: &str) -> Result<Vec<Question>, ApiError> {
        let v = self.get(&format!("/api/chats/{}/side-questions", seg(chat)), &[("profile", profile)]).await?;
        Ok(v.arr_at("sideQuestions").iter().filter_map(Question::from_json).collect())
    }

    pub async fn side_question(&self, id: &str, profile: &str) -> Result<Question, ApiError> {
        let v = self.get(&format!("/api/side-questions/{}", seg(id)), &[("profile", profile)]).await?;
        v.get("sideQuestion").and_then(Question::from_json).ok_or(ApiError::NotHearth)
    }

    /// Lets one go; while it is being answered this stops that too.
    pub async fn discard_side(&self, id: &str, profile: &str) -> Result<(), ApiError> {
        self.send(self.http.delete(self.server.rest(&Api::side(id, "", profile)))).await.map(|_| ())
    }

    /// Makes it a chat, and says which. Asked again, it is the same chat.
    pub async fn side_to_chat(&self, id: &str, profile: &str) -> Result<String, ApiError> {
        let v = self.post(&Api::side(id, "/chat", profile), json!({})).await?;
        let chat = v.get("chat").and_then(|c| c.str_at("id").or(c.as_str()));
        chat.map(str::to_owned).ok_or(ApiError::NotHearth)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use pretty_assertions::assert_eq;

    fn q(id: &str, at: i64, state: State) -> Question {
        Question { id: id.into(), chat: "c".into(), question: format!("{id}?"), at, state, ..Question::default() }
    }

    #[test]
    fn an_answer_is_not_taken_back_and_what_was_let_go_stays_away() {
        let mut s = Side::default();
        s.keep(q("a", 1, State::Done));
        s.keep(q("a", 1, State::Running));
        s.keep(q("b", 2, State::Running));
        assert_eq!(s.list.iter().map(|q| (q.id.as_str(), q.state)).collect::<Vec<_>>(), [("b", State::Running), ("a", State::Done)]);
        s.reading();
        s.keep(q("b", 2, State::Done));
        s.drop("a");
        s.read(vec![q("b", 2, State::Running), q("a", 1, State::Done), q("old", 0, State::Done)]);
        assert_eq!(s.list.iter().map(|q| (q.id.as_str(), q.state)).collect::<Vec<_>>(), [("b", State::Done), ("old", State::Done)], "what was heard is newer than the list");
        s.keep(q("a", 1, State::Done));
        assert_eq!(s.list.len(), 2);
        s.reading();
        s.show(Some("old"));
        s.read(vec![q("b", 2, State::Done)]);
        assert_eq!((s.list.len(), s.shown.clone()), (1, None));
    }

    #[test]
    fn an_answer_waits_above_the_box_until_it_was_looked_at() {
        let mut s = Side::default();
        s.ask_page("Which day?");
        let (words, _) = s.ask().unwrap();
        s.asked(&words, q("a", 1, State::Running));
        assert_eq!((s.shown.as_deref(), s.text.as_str()), (Some("a"), ""));
        assert_eq!(s.waiting(), None, "it is open");
        s.close();
        assert_eq!(s.waiting().unwrap().line(), "Answering on the side\u{2026}");
        s.keep(q("a", 1, State::Done));
        assert_eq!(s.waiting().unwrap().line(), "Answered on the side");
        s.show(Some("a"));
        s.close();
        assert_eq!(s.waiting(), None);
        s.keep(q("elsewhere", 2, State::Done));
        assert_eq!(s.waiting(), None, "asked on another device");
    }

    #[test]
    fn a_question_goes_once_and_keeps_its_words_when_it_does_not() {
        let mut s = Side::default();
        assert_eq!(s.ask(), None);
        s.ask_page("Which day?");
        let (words, id) = s.ask().unwrap();
        s.not_asked(&words, &ApiError::Unreachable);
        assert_eq!((s.problem.as_deref(), s.text.as_str()), (Some(LOST), "Which day?"));
        assert_eq!(s.ask().unwrap().1, id, "the same question");
        s.not_asked(&words, &ApiError::Server { status: 409, message: "One at a time".into(), code: "conflict".into() });
        assert_eq!(s.problem.as_deref(), Some("One at a time"));
        assert_ne!(s.ask().unwrap().1, id, "a refused one is over");
        assert!(!s.act(), "while it is on its way");
        s.ask_page("typed in the chat");
        assert_eq!(s.text, "Which day?", "what was begun here stays");
    }

    #[test]
    fn only_news_of_this_chat_counts() {
        let s = Side::default();
        let f = |chat: &str, profile: &str, status: &str| json!({"type": "side.changed", "chatId": chat, "profile": profile, "id": "a", "status": status});
        assert_eq!(s.changed(&f("c", "personal", "done"), "c", "personal"), Some(Change::Read("a".into())));
        assert_eq!(s.changed(&f("c", "personal", "discarded"), "c", "personal"), Some(Change::Gone("a".into())));
        assert_eq!(s.changed(&f("d", "personal", "done"), "c", "personal"), None);
        assert_eq!(s.changed(&f("c", "work", "done"), "c", "personal"), None);
    }
}
