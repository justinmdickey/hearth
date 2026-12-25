//! Live cards inside the answers of the pretend agent (docs/backend/PROTOCOL.md, "Live cards in a
//! chat"): `show a live card` puts one in the answer, `show a live graph` another one, and `make a
//! live card` forgets to. Keeping one on the project's page asks first.

use axum::extract::{Path, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde_json::{json, Value};

use crate::{ask_request, layouts, project_cards, refuse, AppState, FakeHost, Inner};

/// One of the live cards, and the chat it was made in.
pub(crate) struct Placed {
    pub(crate) chat: String,
    pub(crate) id: &'static str,
    pub(crate) title: &'static str,
    created: i64,
    home: bool,
    page: bool,
}

/// How the answer has it: the words, the card, and whether its block is in there.
pub(crate) fn by_agent(g: &mut Inner, sid: &str, text: &str, ts: i64) -> Option<(i64, String)> {
    let (id, title, pasted) = match text {
        "show a live card" => ("wgt_disk", "Disk", true),
        "show a live graph" => ("wgt_graph", "Disk today", true),
        "make a live card" => ("wgt_old", "Checks", false),
        _ => return None,
    };
    let written = g.widgets.written(id)?;
    if !g.chat_cards.iter().any(|c| c.id == id && c.chat == sid) {
        let page = g.sessions[sid].project.is_some();
        g.chat_cards.push(Placed { chat: sid.to_owned(), id, title, created: ts, home: true, page });
    }
    let profile = g.sessions[sid].profile.clone();
    let details = json!({"kind": "live_card", "profile": profile, "chatId": sid, "id": id, "title": title});
    // The event may come before the answer that has the card.
    tell(g, sid, id);
    let ts = layouts::step(g, sid, "hearth_live_card", details, ts);
    let answer = if pasted { format!("Here it is.\n\n```ui {title}\n{written}\n```\n\nIt stays up to date here.") } else { "Done. The card is in this chat.".to_owned() };
    Some((ts, answer))
}

fn card(g: &Inner, c: &Placed) -> Option<Value> {
    let (ui, live) = g.widgets.now(c.id)?;
    Some(json!({"id": c.id, "title": c.title, "createdAt": c.created, "ui": ui, "live": live, "keep": {"home": c.home, "page": c.page}}))
}

pub(crate) fn tell(g: &Inner, chat: &str, id: &str) {
    let Some(c) = g.chat_cards.iter().find(|c| c.chat == chat && c.id == id) else { return };
    let gone = || json!({"id": id, "title": c.title, "createdAt": c.created, "ui": {"type": "text", "text": "This live card is no longer kept."}, "live": {"id": id, "state": "removed", "at": null, "triedAt": null, "error": null, "every": null}, "keep": {"home": false, "page": false}});
    g.push_all(json!({"v": 1, "type": "chat.card", "profile": g.sessions[chat].profile, "chatId": chat, "card": card(g, c).unwrap_or_else(gone)}));
}

fn no(g: &Inner, chat: &str) -> Option<Response> {
    let what = if g.widgets.feature().is_null() {
        "feature"
    } else if !g.sessions.contains_key(chat) {
        "chat"
    } else {
        return None;
    };
    Some((StatusCode::NOT_FOUND, Json(json!({"error": "not_found", "message": "no such chat", "what": what}))).into_response())
}

pub(crate) async fn read(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    if let Some(r) = no(&g, &id) {
        return r;
    }
    g.chat_looks.push(format!("read {id}"));
    let cards: Vec<Value> = g.chat_cards.iter().filter(|c| c.chat == id).filter_map(|c| card(&g, c)).collect();
    Json(json!({"profile": g.sessions[&id].profile, "chatId": id, "cards": cards})).into_response()
}

pub(crate) async fn look(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>, Json(b): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    if let Some(r) = no(&g, &id) {
        return r;
    }
    if b != json!({}) {
        return (StatusCode::BAD_REQUEST, Json(json!({"error": "bad_request", "message": "unknown field"}))).into_response();
    }
    g.chat_looks.push(format!("look {id}"));
    Json(json!({"ok": true, "forMs": 120_000})).into_response()
}

pub(crate) async fn keep(State((st, wake)): State<AppState>, headers: HeaderMap, Path((id, wid)): Path<(String, String)>, Json(b): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    if let Some(r) = no(&g, &id) {
        return r;
    }
    let conflict = |message: &str| (StatusCode::CONFLICT, Json(json!({"error": "conflict", "message": message}))).into_response();
    let Some(at) = g.chat_cards.iter().position(|c| c.chat == id && c.id == wid) else {
        return (StatusCode::NOT_FOUND, Json(json!({"error": "not_found", "message": "no such card", "what": "widget"}))).into_response();
    };
    let (of, title, home) = (g.chat_cards[at].id, g.chat_cards[at].title, g.chat_cards[at].home);
    match b["place"].as_str() {
        Some("home") if !home => conflict("Home has this card already."),
        Some("home") => {
            g.chat_cards[at].home = false;
            let copy = g.widgets.copy(of);
            let profile = g.sessions[&id].profile.clone();
            let mut doc = g.layouts.now(&profile);
            if doc.is_null() {
                doc = json!({"v": 1, "home": [{"type": "chats", "limit": 3}]});
            }
            doc["home"].as_array_mut().expect("a list").insert(0, json!({"type": "card", "id": "kept", "title": title, "ui": {"type": "text", "text": "This card shows live values."}, "live": copy}));
            let (rev, previous) = g.layouts.add(&profile, doc);
            layouts::tell(&g, &profile);
            tell(&g, &id, of);
            Json(json!({"place": "home", "projectId": null, "card": "kept", "rev": rev, "previous": previous})).into_response()
        }
        Some("page") => {
            let Some(project) = g.sessions[&id].project.clone() else { return conflict("This chat has no project page to keep it on.") };
            let of_page = project.clone();
            let rid = format!("keep-{of}-{}", g.tick());
            ask_request(&mut g, &id, json!({"type": "extension_ui_request", "id": rid, "method": "confirm", "title": "Hearth wants to: keep a live card", "message": format!("Keep “{title}” on this project’s page"), "timeout": 300_000}));
            let st = st.clone();
            tokio::spawn(async move {
                let yes = loop {
                    let waiting = wake.notified();
                    if let Some((_, a)) = st.lock().unwrap().answers.iter().find(|(r, _)| *r == rid) {
                        break a["confirmed"] == json!(true);
                    }
                    waiting.await;
                };
                let mut g = st.lock().unwrap();
                let mut said = json!({"v": 1, "type": "chat.kept", "profile": g.sessions[&id].profile, "chatId": id, "card": of, "place": "page", "projectId": project, "ok": yes, "rev": null, "previous": null, "message": "The card was not kept, because it was not approved."});
                if yes {
                    let copy = g.widgets.copy(of);
                    let live = json!({"type": "card", "id": "kept", "title": title, "ui": {"type": "text", "text": "This card shows live values."}, "live": copy});
                    let (rev, previous) = g.pages.add(&project, json!({"v": 1, "cards": [live]}));
                    project_cards::tell(&g, &project);
                    (said["rev"], said["previous"], said["message"]) = (json!(rev), json!(previous), Value::Null);
                }
                g.push_all(said);
            });
            (StatusCode::ACCEPTED, Json(json!({"asking": true, "place": "page", "projectId": of_page}))).into_response()
        }
        _ => (StatusCode::BAD_REQUEST, Json(json!({"error": "bad_request", "message": "place is home or page"}))).into_response(),
    }
}

impl FakeHost {
    /// What apps asked about the live cards of chats: "read" and "look", with the chat.
    pub fn chat_looks(&self) -> Vec<String> {
        self.inner.lock().unwrap().chat_looks.clone()
    }
}
