//! Questions of the pretend server (hearth-server `docs/questions.md`): asked once, answered once.

use std::collections::HashMap;

use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde_json::{json, Value};

use super::{begin_turn, refuse, AppState, FakeHost, Inner};
use crate::inbox::no;

#[derive(Default)]
pub(crate) struct Asked {
    /// Every question there was, oldest first.
    all: Vec<Value>,
    /// The next answer is refused, and the question still waits.
    pub refuse: bool,
    /// Somebody else was first with this answer when the next one comes.
    first: Option<String>,
    /// Request ids taken, with their question.
    taken: HashMap<String, String>,
}

impl Inner {
    /// The question that waits in a chat.
    pub(crate) fn waits(&self, chat: &str) -> Option<&Value> {
        self.asked.all.iter().find(|q| q["chatId"] == json!(chat) && q["status"] == "pending")
    }

    pub(crate) fn ask(&mut self, chat: &str, id: &str, question: &str, answers: &[&str]) {
        let at = self.tick();
        // Asked again it is another question.
        let again = self.asked.all.iter().filter(|q| q["id"].as_str().is_some_and(|i| i.starts_with(id))).count();
        let id = if again > 0 { format!("{id}_{again}") } else { id.to_owned() };
        self.asked.all.push(json!({"id": id, "chatId": chat, "question": question, "answers": answers, "createdAt": at, "status": "pending", "answer": null, "settledAt": null}));
        self.wake_up(chat);
        self.moved(chat, "updated");
    }

    /// `status` of the question that waits in `chat`, if one does.
    pub(crate) fn settle_question(&mut self, chat: &str, status: &str, answer: Option<&str>) {
        let now = self.tick();
        let Some(q) = self.asked.all.iter_mut().find(|q| q["chatId"] == json!(chat) && q["status"] == "pending") else { return };
        (q["status"], q["answer"], q["settledAt"]) = (json!(status), json!(answer), json!(now));
        self.moved(chat, "updated");
    }

    /// Three that wait, one of them in another profile.
    pub(crate) fn questions_come(&mut self) {
        self.ask("chat-shopping", "qst_seeds", "The seeds for bed 3 are not in stock.\nWhat goes there instead?", &["Peas", "Beans", "Leave it empty"]);
        self.ask("chat-bike", "qst_round", "Which way should the recipe be rounded?", &["To whole grams", "To 5 grams", "To the spoon a kitchen has, even when that is a little off", "Not at all"]);
        self.ask("chat-work", "qst_work", "Send the plan today?", &["Today", "Tomorrow"]);
    }
}

impl FakeHost {
    pub fn ask_person(&self, chat: &str, id: &str, question: &str, answers: &[&str]) {
        self.inner.lock().unwrap().ask(chat, id, question, answers);
    }

    /// A question ends without an answer from here.
    pub fn settle_question(&self, chat: &str, status: &str, answer: Option<&str>) {
        self.inner.lock().unwrap().settle_question(chat, status, answer);
    }

    /// The next answer to a question is refused: `None` for now, else because `answer` was first.
    pub fn refuse_answer(&self, first: Option<&str>) {
        let g = &mut *self.inner.lock().unwrap();
        (g.asked.refuse, g.asked.first) = (first.is_none(), first.map(str::to_owned));
    }
}

impl Inner {
    /// Somebody answers before the next answer arrives.
    pub(crate) fn first_with(&mut self, answer: &str) {
        self.asked.first = Some(answer.to_owned());
    }
}

pub(crate) async fn list(State((st, _)): State<AppState>, headers: HeaderMap, Query(q): Query<HashMap<String, String>>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    let Some(profile) = q.get("profile").filter(|p| !p.is_empty()) else { return no(StatusCode::BAD_REQUEST, "bad_request", "profile is needed") };
    let mine = |v: &&Value| g.sessions.get(v["chatId"].as_str().unwrap_or("")).is_some_and(|s| s.profile == *profile);
    let all = g.asked.all.iter().filter(mine);
    let list: Vec<Value> = match q.get("chat") {
        Some(chat) => all.filter(|v| v["chatId"] == json!(chat)).rev().take(50).cloned().collect(),
        None => all.filter(|v| v["status"] == "pending").cloned().collect(),
    };
    Json(json!({ "questions": list })).into_response()
}

pub(crate) async fn answer(State((st, wake)): State<AppState>, headers: HeaderMap, Path(id): Path<String>, Query(query): Query<HashMap<String, String>>, Json(body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    let Some(q) = g.asked.all.iter().find(|q| q["id"] == json!(id)).cloned() else { return no(StatusCode::NOT_FOUND, "not_found", "No such question") };
    let chat = q["chatId"].as_str().unwrap_or("").to_owned();
    if g.sessions.get(&chat).is_none_or(|s| Some(&s.profile) != query.get("profile")) {
        return no(StatusCode::NOT_FOUND, "not_found", "No such question");
    }
    let given = body["answer"].as_str().filter(|a| q["answers"].as_array().is_some_and(|all| all.contains(&json!(a)))).or(body["text"].as_str());
    let Some(given) = given.map(str::to_owned) else { return no(StatusCode::BAD_REQUEST, "bad_request", "answer is not one of the answers") };
    let request = body["requestId"].as_str().unwrap_or("").to_owned();
    if !request.is_empty() && g.asked.taken.get(&request) == Some(&id) {
        return Json(json!({"question": q, "again": true})).into_response();
    }
    if std::mem::take(&mut g.asked.refuse) {
        return (StatusCode::CONFLICT, Json(json!({"error": "conflict", "reason": "shipping", "message": "The project is being shipped. Try again in a moment."}))).into_response();
    }
    if let Some(first) = g.asked.first.take() {
        g.settle_question(&chat, "answered", Some(&first));
    }
    let now = g.asked.all.iter().find(|q| q["id"] == json!(id)).cloned().unwrap_or_default();
    if now["status"] != "pending" {
        let (reason, message) = if now["status"] == "answered" { ("already_answered", "This question was already answered.") } else { ("already_settled", "This question is settled already.") };
        return (StatusCode::CONFLICT, Json(json!({"error": "conflict", "reason": reason, "message": message, "question": now}))).into_response();
    }
    g.asked.taken.insert(request, id.clone());
    g.settle_question(&chat, "answered", Some(&given));
    begin_turn(&mut g, &st, &wake, &chat, &given, Vec::new(), Vec::new());
    let q = g.asked.all.iter().find(|q| q["id"] == json!(id)).cloned();
    Json(json!({"question": q, "again": false})).into_response()
}

pub(crate) async fn dismiss(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    let Some(chat) = g.asked.all.iter().find(|q| q["id"] == json!(id)).and_then(|q| q["chatId"].as_str()).map(str::to_owned) else { return no(StatusCode::NOT_FOUND, "not_found", "No such question") };
    g.settle_question(&chat, "dismissed", None);
    let q = g.asked.all.iter().find(|q| q["id"] == json!(id)).cloned();
    Json(json!({ "question": q })).into_response()
}
