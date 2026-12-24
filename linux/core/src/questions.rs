//! Questions an agent asked and waits for (hearth-server `docs/questions.md`): what is known of
//! them in every profile, the one answer each gets, and what is said about them. The phone's
//! rules (its QuestionsRepository, QuestionText and QuestionWatcher), ported. A question is never an approval.

use std::collections::{HashMap, HashSet, VecDeque};
use std::time::Duration;

use serde_json::Value;
use sha2::{Digest, Sha256};

use crate::api::{Api, ApiError};
use crate::approval::visible;
use crate::json::JsonExt;

pub const HEADING: &str = "Question";
pub const ELSE: &str = "Something else";
pub const OFFLINE: &str = "Couldn’t reach the server. Tap your answer again.";
pub const GONE: &str = "That question is gone.";
/// As many settled questions are remembered, so that an older list does not bring one back.
const KEEP: usize = 200;
/// The waits before an answer whose reply was lost goes again.
const RETRY: [Duration; 2] = [Duration::from_millis(700), Duration::from_millis(2000)];

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Question {
    pub id: String,
    pub chat: String,
    pub question: String,
    /// The labels exactly as the server takes them.
    pub answers: Vec<String>,
    pub created_at: i64,
    /// `pending`, `answered`, `replied`, `stopped`, `dismissed` or `gone`.
    pub status: String,
    pub answer: Option<String>,
}

impl Question {
    /// `None` when there is nothing to ask in it: then the app says only that the chat needs the person.
    pub fn from_json(v: &Value) -> Option<Question> {
        let text = |k: &str| v.str_at(k).filter(|s| !s.trim().is_empty()).map(str::to_owned);
        let mut answers: Vec<String> = Vec::new();
        for a in v.arr_at("answers").iter().filter_map(Value::as_str).filter(|a| !a.trim().is_empty()) {
            if !answers.iter().any(|b| b == a) {
                answers.push(a.to_owned());
            }
        }
        Some(Question {
            id: text("id")?,
            chat: text("chatId")?,
            question: text("question")?,
            answers,
            created_at: v.i64_at("createdAt").unwrap_or(0),
            status: v.str_at("status").unwrap_or("pending").to_owned(),
            answer: v.str_at("answer").map(str::to_owned),
        })
    }

    pub fn waits(&self) -> bool {
        self.status == "pending"
    }
}

/// A question with the profile its chat is in: every call names it.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Asked {
    pub profile: String,
    pub q: Question,
}

/// How an answer ended.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Outcome {
    /// The server has it: now, or from an earlier try of the same press.
    Taken,
    /// Another answer, a message, Stop or a delete was first.
    Settled { message: String, answer: Option<String> },
    /// Not taken; the question still waits.
    Failed(String),
}

/// A question as its chat draws it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Card {
    pub asked: Asked,
    /// It can still be answered.
    pub open: bool,
    /// The answer that is on its way.
    pub sending: Option<String>,
    /// Why the last answer did not go; or how it was settled elsewhere.
    pub note: Option<String>,
}

/// "This question was already answered. Answer: Paper"
pub fn settled_line(message: &str, answer: Option<&str>) -> String {
    let said = Some(message.trim().to_owned()).filter(|m| !m.is_empty());
    said.into_iter().chain(answer.map(|a| format!("Answer: {}", visible(a)))).collect::<Vec<_>>().join(" ")
}

/// Always the same for one answer to one question, so that a repeat is known as one.
fn request_id(question: &str, label: &str) -> String {
    let sum = Sha256::digest(format!("{question}\n{label}").as_bytes());
    format!("answer-{}", sum[..16].iter().map(|b| format!("{b:02x}")).collect::<String>())
}

/// The questions that wait, of every profile.
#[derive(Clone, Debug, Default)]
pub struct Questions {
    waiting: HashMap<String, Asked>,
    /// Known to wait no longer, oldest first.
    settled: VecDeque<String>,
    /// Chats the person put away for now.
    snoozed: HashSet<String>,
    answering: HashMap<String, String>,
    notes: HashMap<String, String>,
    /// Settled elsewhere while this app was answering: said until the chat is left.
    closed: Vec<(Asked, String)>,
    /// Every profile has been asked on this connection: one that is not here does not wait.
    loaded: bool,
}

impl Questions {
    /// The connection came: nothing is certain until every profile was asked.
    pub fn connected(&mut self) {
        self.loaded = false;
    }

    /// `chats.changed`. The chat and its profile when its questions have to be read.
    pub fn changed(&mut self, frame: &Value) -> Option<(String, String)> {
        let chat = frame.val_at("chat");
        let id = chat.and_then(|c| c.str_at("id")).or_else(|| frame.str_at("chatId")).filter(|i| !i.is_empty())?;
        let mark = chat.and_then(|c| c.val_at("inbox"));
        if mark.and_then(|m| m.str_at("state")) == Some("snoozed") {
            self.snoozed.insert(id.to_owned());
        } else {
            self.snoozed.remove(id);
        }
        let known = self.waiting.values().find(|a| a.q.chat == id).map(|a| a.profile.clone());
        if mark.and_then(|m| m.str_at("reason")) != Some("question") && known.is_none() {
            return None;
        }
        let profile = chat.and_then(|c| c.str_at("profile")).filter(|p| !p.is_empty()).map(str::to_owned).or(known)?;
        Some((id.to_owned(), profile))
    }

    /// All that wait in every profile, and which of their chats are snoozed.
    pub fn read_all(&mut self, all: Vec<Asked>, snoozed: HashSet<String>) {
        self.replace(all);
        self.snoozed = snoozed;
        self.loaded = true;
    }

    /// What one chat asks now.
    pub fn read_chat(&mut self, chat: &str, profile: &str, list: Vec<Question>) {
        let others = self.waiting.values().filter(|a| a.q.chat != chat).cloned();
        let now = others.chain(list.into_iter().filter(|q| q.chat == chat).map(|q| Asked { profile: profile.to_owned(), q })).collect();
        self.replace(now);
    }

    /// One this app has just answered does not come back from a list read before that.
    fn replace(&mut self, now: Vec<Asked>) {
        let fresh: HashMap<String, Asked> = now.into_iter().filter(|a| a.q.waits() && !self.settled.contains(&a.q.id)).map(|a| (a.q.id.clone(), a)).collect();
        for id in self.waiting.keys().filter(|id| !fresh.contains_key(*id)).cloned().collect::<Vec<_>>() {
            self.settle(&id);
        }
        self.notes.retain(|id, _| fresh.contains_key(id));
        self.waiting = fresh;
    }

    fn settle(&mut self, id: &str) {
        self.waiting.remove(id);
        self.notes.remove(id);
        if !self.settled.iter().any(|s| s == id) {
            self.settled.push_back(id.to_owned());
        }
        while self.settled.len() > KEEP {
            self.settled.pop_front();
        }
    }

    /// `label`, one of the question's own answers, is on its way from here on. `None` when it
    /// cannot be given: another one is on its way, or the question waits no more.
    pub fn begin(&mut self, id: &str, label: &str) -> Option<Asked> {
        let asked = self.waiting.get(id).filter(|a| a.q.answers.iter().any(|l| l == label))?.clone();
        if self.answering.contains_key(id) {
            return None;
        }
        self.answering.insert(id.to_owned(), label.to_owned());
        self.notes.remove(id);
        Some(asked)
    }

    /// How that ended.
    pub fn ended(&mut self, asked: &Asked, how: &Outcome) {
        let id = &asked.q.id;
        self.answering.remove(id);
        match how {
            Outcome::Taken => self.settle(id),
            Outcome::Settled { message, answer } => {
                self.settle(id);
                self.closed.retain(|(a, _)| a.q.id != *id);
                self.closed.push((asked.clone(), settled_line(message, answer.as_deref())));
            }
            Outcome::Failed(why) => {
                if self.waiting.contains_key(id) {
                    self.notes.insert(id.clone(), why.clone());
                }
            }
        }
    }

    /// The chat was left: what was said about questions settled elsewhere has been seen.
    pub fn seen(&mut self, chat: &str) {
        self.closed.retain(|(a, _)| a.q.chat != chat);
    }

    /// What `chat` shows: what waits, oldest first, then what was settled elsewhere.
    pub fn cards(&self, chat: &str) -> Vec<Card> {
        let mut open: Vec<&Asked> = self.waiting.values().filter(|a| a.q.chat == chat).collect();
        open.sort_by(|a, b| (a.q.created_at, &a.q.id).cmp(&(b.q.created_at, &b.q.id)));
        let open = open.into_iter().map(|a| Card { asked: a.clone(), open: true, sending: self.answering.get(&a.q.id).cloned(), note: self.notes.get(&a.q.id).cloned() });
        open.chain(self.closed.iter().filter(|(a, _)| a.q.chat == chat).map(|(a, said)| Card { asked: a.clone(), open: false, sending: None, note: Some(said.clone()) })).collect()
    }

    pub fn get(&self, id: &str) -> Option<&Asked> {
        self.waiting.get(id)
    }

    /// An answer to it is on its way.
    pub fn busy(&self, id: &str) -> bool {
        self.answering.contains_key(id)
    }

    /// It is known to wait no more.
    pub fn over(&self, id: &str) -> bool {
        self.settled.iter().any(|s| s == id)
    }

    /// What the desktop has to do: the questions whose notification comes down, and those to say
    /// now. `noted` are the ones said before; it is kept on disk.
    pub fn say(&self, noted: &mut Noted) -> (Vec<String>, Vec<Asked>) {
        let mut down = Vec::new();
        for id in noted.all() {
            // Put away for now counts as gone too: it is said again, once, when the snooze ends.
            let gone = match self.waiting.get(&id) {
                None => self.loaded || self.over(&id),
                Some(a) => self.snoozed.contains(&a.q.chat),
            };
            if gone {
                noted.remove(&id);
                down.push(id);
            }
        }
        let mut up: Vec<Asked> = self.waiting.values().filter(|a| !self.snoozed.contains(&a.q.chat)).filter(|a| noted.add(&a.q.id)).cloned().collect();
        up.sort_by(|a, b| (a.q.created_at, &a.q.id).cmp(&(b.q.created_at, &b.q.id)));
        (down, up)
    }
}

/// What the person was told about already, by key, also before the app was closed.
#[derive(Debug, Default)]
pub struct Noted {
    file: Option<std::path::PathBuf>,
    keys: Vec<String>,
}

impl Noted {
    /// Kept in `file`; `None` keeps nothing.
    pub fn open(file: Option<std::path::PathBuf>) -> Noted {
        let keys = file.as_ref().and_then(|f| std::fs::read_to_string(f).ok()).map(|t| t.lines().filter(|l| !l.is_empty()).map(str::to_owned).collect()).unwrap_or_default();
        Noted { file, keys }
    }

    pub fn all(&self) -> Vec<String> {
        self.keys.clone()
    }

    pub fn has(&self, key: &str) -> bool {
        self.keys.iter().any(|k| k == key)
    }

    /// False when it was there before.
    pub fn add(&mut self, key: &str) -> bool {
        let new = !self.has(key);
        if new {
            self.keys.push(key.to_owned());
            self.save();
        }
        new
    }

    pub fn remove(&mut self, key: &str) {
        let before = self.keys.len();
        self.keys.retain(|k| k != key);
        if self.keys.len() != before {
            self.save();
        }
    }

    fn save(&self) {
        if let Some(f) = &self.file {
            if let Some(dir) = f.parent() {
                let _ = std::fs::create_dir_all(dir);
            }
            let _ = std::fs::write(f, self.keys.join("\n"));
        }
    }
}

/// The answers that are buttons of a notification, and whether Open is there too: a desktop
/// shows three buttons at most.
pub fn note_buttons(answers: &[String]) -> (&[String], bool) {
    if answers.len() <= 3 {
        (answers, answers.is_empty())
    } else {
        (&answers[..2], true)
    }
}

/// The question, and under it every answer when the buttons cannot hold them all. `why` = why the
/// last answer did not go.
pub fn note_text(q: &Question, why: Option<&str>) -> String {
    let mut lines: Vec<String> = why.map(str::to_owned).into_iter().collect();
    lines.push(visible(&q.question));
    if note_buttons(&q.answers).1 {
        lines.extend(q.answers.iter().map(|a| format!("• {}", visible(a))));
    }
    lines.join("\n")
}

impl Api {
    /// All that wait in a profile, or what `chat` asked in any state.
    pub async fn questions(&self, profile: &str, chat: Option<&str>) -> Result<Vec<Question>, ApiError> {
        let mut query = vec![("profile", profile)];
        query.extend(chat.map(|c| ("chat", c)));
        let v = self.get("/api/questions", &query).await?;
        Ok(v.arr_at("questions").iter().filter_map(Question::from_json).collect())
    }

    /// Every profile's questions, and which of their chats are snoozed.
    pub async fn all_questions(&self, profiles: &[String]) -> Result<(Vec<Asked>, HashSet<String>), ApiError> {
        let (mut all, mut snoozed) = (Vec::new(), HashSet::new());
        for p in profiles {
            let mine = self.questions(p, None).await?;
            if mine.is_empty() {
                continue;
            }
            // Whether a chat is snoozed is not in the list, but in its Inbox row.
            if let Ok(list) = self.inbox(p).await {
                snoozed.extend(list.items.iter().filter(|i| i.chat.inbox.as_ref().is_some_and(|m| m.state == "snoozed")).map(|i| i.chat.id.clone()));
            }
            all.extend(mine.into_iter().map(|q| Asked { profile: p.clone(), q }));
        }
        Ok((all, snoozed))
    }

    /// Gives one of the question's own answers. When the reply is lost the same call goes again
    /// with the same id, so the server takes it once.
    pub async fn answer_question(&self, asked: &Asked, label: &str) -> Outcome {
        let body = serde_json::json!({ "answer": label, "requestId": request_id(&asked.q.id, label) });
        let path = format!("/api/questions/{}/answer?profile={}", crate::api::seg(&asked.q.id), crate::api::seg(&asked.profile));
        let mut waits = RETRY.iter();
        loop {
            match self.post_whole(&path, &body).await {
                Err(_) => match waits.next() {
                    Some(wait) => tokio::time::sleep(*wait).await,
                    None => return Outcome::Failed(OFFLINE.to_owned()),
                },
                Ok((200..=299, _)) => return Outcome::Taken,
                Ok((status, v)) => {
                    let v = v.unwrap_or_default();
                    let message = v.str_at("message").unwrap_or("").to_owned();
                    let answer = v.val_at("question").and_then(|q| q.str_at("answer")).map(str::to_owned);
                    return match v.str_at("reason") {
                        _ if status == 404 => Outcome::Settled { message: GONE.to_owned(), answer: None },
                        Some("already_answered" | "already_settled") => Outcome::Settled { message, answer },
                        _ if message.trim().is_empty() => Outcome::Failed("That wasn’t taken".to_owned()),
                        _ => Outcome::Failed(message),
                    };
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use pretty_assertions::assert_eq;
    use serde_json::json;

    fn asked(id: &str, chat: &str, at: i64) -> Asked {
        Asked { profile: "personal".into(), q: q(id, chat, at) }
    }

    fn q(id: &str, chat: &str, at: i64) -> Question {
        Question { id: id.into(), chat: chat.into(), question: "Which bed?".into(), answers: vec!["The first".into(), "The second".into()], created_at: at, status: "pending".into(), answer: None }
    }

    fn ids(cards: &[Card]) -> Vec<(&str, bool)> {
        cards.iter().map(|c| (c.asked.q.id.as_str(), c.open)).collect()
    }

    #[test]
    fn a_question_is_read_and_one_with_nothing_to_ask_is_none() {
        let v = json!({"id": "q", "chatId": "c", "question": "Which?", "answers": ["A", "", "A", 3, "B"], "createdAt": 5, "status": "answered", "answer": "A"});
        let q = Question::from_json(&v).unwrap();
        assert_eq!((q.answers.clone(), q.waits(), q.answer.as_deref()), (vec!["A".to_owned(), "B".to_owned()], false, Some("A")));
        assert_eq!(Question::from_json(&json!({"id": "q", "chatId": "c", "question": " "})), None);
    }

    #[test]
    fn one_answer_at_a_time_and_an_answered_one_does_not_come_back() {
        let mut s = Questions::default();
        s.read_all(vec![asked("b", "c", 2), asked("a", "c", 1)], HashSet::new());
        assert_eq!(ids(&s.cards("c")), [("a", true), ("b", true)], "oldest first");
        assert_eq!(s.begin("a", "The third"), None, "only its own answers");
        let mine = s.begin("a", "The first").unwrap();
        assert_eq!(s.begin("a", "The second"), None);
        assert_eq!(s.cards("c")[0].sending.as_deref(), Some("The first"));
        s.ended(&mine, &Outcome::Taken);
        // A list read before the answer still has it.
        s.read_chat("c", "personal", vec![q("a", "c", 1), q("b", "c", 2)]);
        assert_eq!(ids(&s.cards("c")), [("b", true)]);
        assert!(s.over("a"));
    }

    #[test]
    fn a_failed_answer_says_why_and_can_be_given_again() {
        let mut s = Questions::default();
        s.read_all(vec![asked("a", "c", 1)], HashSet::new());
        let mine = s.begin("a", "The first").unwrap();
        s.ended(&mine, &Outcome::Failed(OFFLINE.into()));
        assert_eq!((s.cards("c")[0].note.as_deref(), s.cards("c")[0].open), (Some(OFFLINE), true));
        assert!(s.begin("a", "The second").is_some());
        assert_eq!(s.cards("c")[0].note, None);
    }

    #[test]
    fn settled_elsewhere_is_said_until_the_chat_is_left() {
        let mut s = Questions::default();
        s.read_all(vec![asked("a", "c", 1)], HashSet::new());
        let mine = s.begin("a", "The first").unwrap();
        s.ended(&mine, &Outcome::Settled { message: "This question was already answered.".into(), answer: Some("Paper".into()) });
        let cards = s.cards("c");
        assert_eq!((cards[0].open, cards[0].note.as_deref()), (false, Some("This question was already answered. Answer: Paper")));
        s.seen("c");
        assert!(s.cards("c").is_empty());
    }

    #[test]
    fn a_push_names_the_chat_to_read() {
        let mut s = Questions::default();
        let frame = |state: &str, reason: &str| json!({"type": "chats.changed", "chat": {"id": "c", "profile": "work", "inbox": {"state": state, "reason": reason}}});
        let place = Some(("c".to_owned(), "work".to_owned()));
        assert_eq!(s.changed(&frame("needs_you", "failed")), None);
        assert_eq!(s.changed(&frame("needs_you", "question")), place);
        s.read_chat("c", "work", vec![q("a", "c", 1)]);
        // Any later change of a chat that asked is a reason to look: it may be answered.
        assert_eq!(s.changed(&frame("working", "")), place);
        s.read_chat("c", "work", vec![]);
        assert_eq!(s.changed(&frame("working", "")), None);
    }

    #[test]
    fn a_question_is_said_once_and_taken_back_when_settled() {
        let (mut s, mut noted) = (Questions::default(), Noted::default());
        s.read_all(vec![asked("a", "c", 1)], HashSet::new());
        let said = |s: &Questions, noted: &mut Noted| {
            let (down, up) = s.say(noted);
            (down, up.into_iter().map(|a| a.q.id).collect::<Vec<_>>())
        };
        let (none, a) = (Vec::<String>::new(), vec!["a".to_owned()]);
        assert_eq!(said(&s, &mut noted), (none.clone(), a.clone()));
        assert_eq!(said(&s, &mut noted), (none.clone(), none.clone()));
        // A connection that just came knows nothing yet: that is no reason to take it down.
        let mut fresh = Questions::default();
        assert_eq!(said(&fresh, &mut noted), (none.clone(), none.clone()));
        fresh.read_all(vec![], HashSet::new());
        assert_eq!(said(&fresh, &mut noted), (a.clone(), none.clone()));
        // Snoozed: down, and said again when it ends.
        assert_eq!(said(&s, &mut noted).1, a);
        s.changed(&json!({"chat": {"id": "c", "profile": "personal", "inbox": {"state": "snoozed"}}}));
        assert_eq!(said(&s, &mut noted), (a.clone(), none.clone()));
        s.changed(&json!({"chat": {"id": "c", "profile": "personal", "inbox": {"state": "needs_you", "reason": "question"}}}));
        assert_eq!(said(&s, &mut noted), (none, a));
    }

    #[test]
    fn what_was_said_is_remembered_on_disk() {
        let dir = tempfile::tempdir().unwrap();
        let file = Some(dir.path().join("deep").join("noted"));
        let mut n = Noted::open(file.clone());
        assert!(n.add("a") && n.add("b") && !n.add("a"));
        n.remove("b");
        let mut n = Noted::open(file);
        assert!(!n.add("a") && n.add("b"));
    }

    #[test]
    fn a_notification_has_the_answers_as_buttons_or_lists_them() {
        let mut one = q("a", "c", 1);
        assert_eq!((note_buttons(&one.answers).1, note_text(&one, None)), (false, "Which bed?".to_owned()));
        one.answers = ["A", "B", "C", "D"].map(str::to_owned).to_vec();
        let (labels, open) = note_buttons(&one.answers);
        assert_eq!((labels, open), (&one.answers[..2], true));
        assert_eq!(note_text(&one, Some(OFFLINE)), format!("{OFFLINE}\nWhich bed?\n• A\n• B\n• C\n• D"));
    }

    #[test]
    fn an_answer_has_one_name_and_another_answer_another() {
        assert_eq!(request_id("q", "A"), request_id("q", "A"));
        assert_ne!(request_id("q", "A"), request_id("q", "B"));
    }
}
