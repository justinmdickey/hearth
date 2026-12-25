//! Cards that keep themselves up to date (docs/backend/PROTOCOL.md, "Live cards"). A stored
//! layout has only a card's id in `live`; what it shows is put in on the way out, as the real server
//! does. Nothing is really read: a reading makes the next number, or fails again.

use axum::extract::{Path, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde_json::{json, Value};

use crate::{layouts, refuse, AppState, FakeHost, Inner};

const ARCHIVED: &str = "This project is archived.";
const MIN: i64 = 60_000;

#[derive(Clone)]
struct Widget {
    id: &'static str,
    on: bool,
    at: i64,
    tried: i64,
    error: Option<&'static str>,
    every: i64,
    source: Value,
    fields: Value,
    value: i64,
}

#[derive(Default)]
pub(crate) struct Widgets {
    on: bool,
    all: Vec<Widget>,
    pub(crate) looks: usize,
}

fn now() -> i64 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |d| d.as_millis() as i64)
}

impl Widgets {
    pub(crate) fn feature(&self) -> Value {
        if self.on {
            json!(1)
        } else {
            Value::Null
        }
    }

    fn some() -> Vec<Widget> {
        let now = now();
        let script = |s: &str| json!({"type": "command", "script": s});
        let of = |id, ago: i64, every, source, fields, value| Widget { id, on: true, at: now - ago * MIN, tried: now - ago * MIN, error: None, every, source, fields, value };
        let disk = "used=$(df --output=pcent / | tail -1 | tr -dc 0-9)\necho \"{\\\"used\\\": $used}\"";
        vec![
            of("wgt_disk", 5, 300, script(disk), json!({"used": "number"}), 41),
            Widget { error: Some("The device did not answer."), tried: now - 15 * MIN, ..of("wgt_shed", 140, 900, json!({"type": "device", "entity": "sensor.shed_warmth"}), json!({"value": "text"}), 19) },
            Widget { on: false, ..of("wgt_mail", 1500, 3600, json!({"type": "hearth", "fact": "inbox"}), json!({"needs_you": "number"}), 3) },
            of("wgt_graph", 2, 900, script(&format!("{disk}\n# kept for the graph")), json!({"used": "number"}), 48),
            of("wgt_old", 90, 7200, json!({"type": "hearth", "fact": "project_checks", "project": "proj-garden"}), json!({"status": "text", "summary": "text"}), 2),
        ]
    }

    fn block(w: &Widget) -> Value {
        match w.id {
            "wgt_disk" => json!({"type": "meter", "label": "Used", "value": w.value, "unit": "%"}),
            "wgt_shed" => json!({"type": "grid", "children": [{"type": "stat", "label": "Warmth", "value": w.value.to_string(), "unit": "°C"}, {"type": "stat", "label": "Moisture", "value": "41", "unit": "%"}]}),
            "wgt_graph" => {
                let labels: Vec<String> = (0..24).map(|h| format!("{} {}", (h + 11) % 12 + 1, if h < 12 { "AM" } else { "PM" })).collect();
                let v = |n: i64| if [3, 4, 6, 12, 13, 14].contains(&n) { Value::Null } else { json!(w.value - (23 - n) / 2) };
                json!({"type": "chart", "kind": "line", "labels": labels, "series": [{"name": "Used", "values": (0..24).map(v).collect::<Vec<_>>()}], "unit": "%"})
            }
            "wgt_old" => json!({"type": "stat", "label": "Checks", "value": format!("{} of 18 failed", w.value)}),
            _ => json!({"type": "stat", "label": "Waiting for you", "value": w.value.to_string()}),
        }
    }

    fn state(w: &Widget) -> &'static str {
        match w.error {
            _ if !w.on => "off",
            Some(_) => "stale",
            None => "ok",
        }
    }

    /// `doc` as an app gets it.
    pub(crate) fn shown(&self, doc: Value) -> Value {
        self.on_page(doc, false)
    }

    /// The same of a project's page: `archived`, its live cards are at rest.
    pub(crate) fn on_page(&self, mut doc: Value, archived: bool) -> Value {
        let part = if doc.get("cards").is_some() { "cards" } else { "home" };
        for card in doc.get_mut(part).and_then(Value::as_array_mut).into_iter().flatten() {
            let Some(id) = card["live"].as_str().map(str::to_owned) else { continue };
            (card["ui"], card["live"]) = match self.all.iter().find(|w| w.id == id) {
                Some(w) => (
                    json!({"type": "stack", "children": [Widgets::block(w), {"type": "text", "text": "Updated at some time"}]}),
                    if archived && w.on {
                        json!({"id": id, "state": "stale", "at": w.at, "triedAt": w.tried, "error": ARCHIVED, "every": w.every})
                    } else {
                        json!({"id": id, "state": Widgets::state(w), "at": w.at, "triedAt": w.tried, "error": w.error.filter(|_| w.on), "every": w.every})
                    },
                ),
                None => (json!({"type": "text", "text": "This live card is no longer kept. Ask for it again to get it back."}), json!({"id": id, "state": "removed", "at": null, "triedAt": null, "error": null, "every": null})),
            };
        }
        doc
    }

    /// A live card as it is now: its layout with a line for older apps, and how fresh it is.
    pub(crate) fn now(&self, id: &str) -> Option<(Value, Value)> {
        let doc = self.shown(json!({"cards": [{"live": self.all.iter().find(|w| w.id == id)?.id}]}));
        Some((doc["cards"][0]["ui"].clone(), doc["cards"][0]["live"].clone()))
    }

    /// The block of it as the agent writes it into its answer: values of a while ago, and its id.
    pub(crate) fn written(&self, id: &str) -> Option<Value> {
        let mut w = self.all.iter().find(|w| w.id == id)?.clone();
        w.value -= 6;
        Some(json!({"type": "stack", "live": id, "children": [Widgets::block(&w), {"type": "text", "text": "As of Dec 25, 2026, 2:05 PM"}]}))
    }

    /// Another one that reads the same.
    pub(crate) fn copy(&mut self, id: &str) -> &'static str {
        const KEPT: &str = "wgt_kept";
        if let Some(w) = self.all.iter().find(|w| w.id == id).cloned().filter(|_| !self.all.iter().any(|w| w.id == KEPT)) {
            self.all.push(Widget { id: KEPT, ..w });
        }
        KEPT
    }

    fn info(g: &Inner, w: &Widget, profile: &str) -> Value {
        let of = |doc: Value, part: &str| doc[part].as_array().and_then(|all| all.iter().find(|c| c["live"] == w.id).cloned());
        let page = Widgets::page_of(g, w.id);
        let place = match (&page, of(g.layouts.now(profile), "home")) {
            (_, Some(c)) => json!({"type": "home", "card": c["id"], "title": c["title"]}),
            (Some(id), _) => of(g.pages.now(id), "cards").map_or(Value::Null, |c| json!({"type": "project", "project": id, "name": g.projects[id].name, "card": c["id"], "title": c["title"]})),
            _ => g.chat_cards.iter().find(|c| c.id == w.id).map_or(Value::Null, |c| json!({"type": "chat", "chat": c.chat, "name": g.sessions[&c.chat].title, "card": c.id, "title": c.title})),
        };
        let next = if w.on && !place.is_null() && !page.is_some_and(|id| g.projects[&id].archived) { json!(w.tried + w.every * 1000) } else { Value::Null };
        json!({"id": w.id, "place": place, "source": w.source, "fields": w.fields, "every": w.every, "span": 24, "approved": true, "on": w.on, "state": Widgets::state(w),
            "at": w.at, "triedAt": w.tried, "error": w.error.filter(|_| w.on), "nextAt": next, "createdAt": w.at - 86_400_000})
    }

    /// The project on whose page the widget is.
    fn page_of(g: &Inner, id: &str) -> Option<String> {
        g.projects.keys().find(|p| g.pages.now(p)["cards"].as_array().is_some_and(|all| all.iter().any(|c| c["live"] == id))).cloned()
    }

    fn read(w: &mut Widget) {
        w.tried = now();
        if w.error.is_none() {
            w.at = w.tried;
            w.value += 1;
        }
    }
}

/// The layout with the live cards of the pretend agent: `lay out live cards`.
pub(crate) fn layout() -> Value {
    let card = |id: &str, title: &str, live: &str| json!({"type": "card", "id": id, "title": title, "ui": {"type": "text", "text": "This card shows live values."}, "live": live});
    json!({"v": 1, "accent": "teal", "home": [card("disk", "Disk", "wgt_disk"), card("shed", "Shed", "wgt_shed"), card("graph", "Disk today", "wgt_graph"), card("mail", "Mail", "wgt_mail"), {"type": "chats", "limit": 3}]})
}

fn no(status: StatusCode, error: &str, message: &str, what: &str) -> Response {
    (status, Json(json!({"error": error, "message": message, "what": what}))).into_response()
}

/// The chats that have it hear of it.
fn in_chats(g: &Inner, id: &str) {
    g.chat_cards.iter().filter(|c| c.id == id).for_each(|c| crate::chat_cards::tell(g, &c.chat, id));
}

/// Does `act` with the widget `id`, or says why not.
fn with(g: &mut Inner, id: &str, act: impl FnOnce(&mut Widget) -> Option<Response>, profile: &str) -> Response {
    if !g.widgets.on {
        return no(StatusCode::NOT_FOUND, "not_found", "live widgets are not available on this server", "feature");
    }
    let Some(w) = g.widgets.all.iter_mut().find(|w| w.id == id) else { return no(StatusCode::NOT_FOUND, "not_found", "no such widget", "widget") };
    if let Some(r) = act(w) {
        return r;
    }
    match Widgets::page_of(g, id) {
        Some(project) => crate::project_cards::tell(g, &project),
        None => layouts::tell(g, profile),
    }
    in_chats(g, id);
    let w = g.widgets.all.iter().find(|w| w.id == id).expect("it was there");
    Json(json!({"widget": Widgets::info(g, w, profile)})).into_response()
}

pub(crate) async fn list(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    if !g.widgets.on {
        return no(StatusCode::NOT_FOUND, "not_found", "live widgets are not available on this server", "feature");
    }
    Json(json!({"widgets": g.widgets.all.iter().map(|w| Widgets::info(&g, w, &id)).collect::<Vec<_>>()})).into_response()
}

pub(crate) async fn look(State((st, _)): State<AppState>, headers: HeaderMap, Path(_): Path<String>, Json(b): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    if !g.widgets.on {
        return no(StatusCode::NOT_FOUND, "not_found", "live widgets are not available on this server", "feature");
    }
    if b != json!({}) {
        return (StatusCode::BAD_REQUEST, Json(json!({"error": "bad_request", "message": "unknown field"}))).into_response();
    }
    g.widgets.looks += 1;
    Json(json!({"ok": true, "forMs": 120_000})).into_response()
}

pub(crate) async fn switch(State((st, _)): State<AppState>, headers: HeaderMap, Path((id, wid)): Path<(String, String)>, Json(b): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let Some(on) = b["on"].as_bool() else { return (StatusCode::BAD_REQUEST, Json(json!({"error": "bad_request", "message": "on is true or false"}))).into_response() };
    let act = |w: &mut Widget| {
        if on && !w.on {
            Widgets::read(w);
        }
        w.on = on;
        None
    };
    with(&mut st.lock().unwrap(), &wid, act, &id)
}

pub(crate) async fn refresh(State((st, _)): State<AppState>, headers: HeaderMap, Path((id, wid)): Path<(String, String)>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let act = |w: &mut Widget| {
        if !w.on {
            return Some((StatusCode::CONFLICT, Json(json!({"error": "conflict", "message": "this live card is switched off"}))).into_response());
        }
        let wait = w.tried + 10_000 - now();
        if wait > 0 {
            return Some((StatusCode::TOO_MANY_REQUESTS, Json(json!({"error": "slow_down", "message": "it was read a moment ago", "retryAfterMs": wait}))).into_response());
        }
        Widgets::read(w);
        None
    };
    let mut g = st.lock().unwrap();
    if Widgets::page_of(&g, &wid).is_some_and(|p| g.projects[&p].archived) {
        return no(StatusCode::CONFLICT, "conflict", ARCHIVED, "project");
    }
    with(&mut g, &wid, act, &id)
}

pub(crate) async fn remove(State((st, _)): State<AppState>, headers: HeaderMap, Path((id, wid)): Path<(String, String)>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    let page = Widgets::page_of(&g, &wid);
    let had = g.widgets.all.len();
    g.widgets.all.retain(|w| w.id != wid);
    if g.widgets.all.len() == had {
        return no(StatusCode::NOT_FOUND, "not_found", "no such widget", "widget");
    }
    match page {
        Some(project) => crate::project_cards::tell(&g, &project),
        None => layouts::tell(&g, &id),
    }
    in_chats(&g, &wid);
    g.chat_cards.retain(|c| c.id != wid);
    Json(json!({"ok": true})).into_response()
}

impl FakeHost {
    /// From now on the server has live cards, five of them made already.
    pub fn live_cards(&self) {
        self.inner.lock().unwrap().widgets = Widgets { on: true, all: Widgets::some(), looks: 0 };
    }

    /// How often an app said that somebody looks at Home.
    pub fn looks(&self) -> usize {
        self.inner.lock().unwrap().widgets.looks
    }
}
