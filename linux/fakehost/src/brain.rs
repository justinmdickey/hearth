//! The pretend server's brain (`/api/brain`), as in hearth-server's `brain-api.ts`: memories,
//! notes, skills and automations of a profile, with a version for every text.

use std::collections::HashMap;

use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde_json::{json, Value};

use super::inbox::no;
use super::{refuse, AppState, FakeHost, Inner};

#[derive(Default)]
pub(crate) struct Brain {
    /// Kind, profile, and the item as it is sent.
    items: Vec<(String, String, Value)>,
    /// The next changes are refused, as if the server had a problem.
    fail: u32,
}

fn version(text: &str) -> String {
    format!("{:016x}", text.bytes().fold(0xcbf2_9ce4_8422_2325_u64, |h, b| (h ^ u64::from(b)).wrapping_mul(0x0100_0000_01b3)))
}

impl Inner {
    pub(crate) fn fill_brain(&mut self) {
        let memory = |id: &str, kind: &str, text: &str| json!({ "id": id, "kind": "memory", "name": id, "description": text, "body": text, "type": kind });
        let doc = |kind: &str, id: &str, name: &str, about: &str, text: &str| json!({ "id": id, "kind": kind, "name": name, "description": about, "body": text, "enabled": true });
        let auto = |id: &str, name: &str, cron: &str, when: &str, prompt: &str, on: bool| json!({ "id": id, "kind": "automations", "name": name, "description": "", "body": "", "enabled": on, "schedule": cron, "whenText": when, "once": null, "prompt": prompt, "tell": "always", "chatId": null, "lastRun": null, "lastStatus": null });
        let mut off = doc("skills", "bread", "Bread baker", "Turns a flour and an oven into a schedule", "Ask for the flour, the kitchen temperature and when the bread should be ready.");
        off["enabled"] = json!(false);
        let mut week = auto("week-plan", "Week plan", "0 18 * * 0", "Sundays at 6:00 PM", "Plan the week from the notes and the weather.", true);
        week["chatId"] = json!("chat-week");
        let mut seeds = auto("seed-stock", "Seed stock", "0 7 1 * *", "Day 1 of the month at 7:00 AM", "List the seeds that run out this month.", false);
        seeds["lastStatus"] = json!("error: no list");
        let once = |id: &str, name: &str, action: &str, when: &str, prompt: &str, done: Value| {
            let mut a = auto(id, name, "", when, prompt, true);
            (a["once"], a["action"], a["done"]) = (json!("2026-03-06T09:00"), json!(action), done);
            a
        };
        let all = [
            memory("metric", "preference", "Metric units, except for bicycle tires, which are in psi."),
            memory("short", "preference", "Short answers first, details when asked."),
            memory("garden", "project", "The garden has four beds. Bed 1 gets the most sun, beds 2 and 3 dry out in the afternoon and are watered in the evening."),
            memory("oven", "fact", "The oven runs 10 degrees hot."),
            memory("starter", "fact", "The sourdough starter is fed on Fridays."),
            doc("knowledge", "tools", "Garden tools", "What is in the shed, and where", "# Shed\n\n- Left wall: spade, rake, hoe\n- Shelf: gloves, twine, labels\n"),
            doc("knowledge", "routes", "Bike routes", "Three loops from the front door", "## Short\n\n12 km, flat.\n\n## Long\n\n48 km, two hills.\n"),
            doc("skills", "labels", "Plant labels", "Makes labels to print from a list of plants", "One label for each plant, 30 mm wide. Name first, then the day it was sown."),
            off,
            week,
            seeds,
            once("call-bank", "Call the bank", "remind", "Friday, March 6 at 9:00 AM", "Call the bank and ask about the card", Value::Null),
            once("frost", "Frost check", "task", "Done · Monday, March 2 at 6:00 PM", "Look whether it freezes tonight.", json!(1_772_492_400_000i64)),
        ];
        self.brain.items = all.into_iter().map(|v| (v["kind"].as_str().unwrap_or("").to_owned(), "personal".to_owned(), v)).collect();
        self.brain.items.push(("memory".into(), "work".into(), memory("minutes", "fact", "Minutes go out on the same day.")));
    }

    fn brain_at(&self, kind: &str, profile: &str, id: &str) -> Option<usize> {
        self.brain.items.iter().position(|(k, p, v)| k == kind && p == profile && v["id"] == id)
    }

    /// Whether this change is refused; counts down.
    fn brain_refuses(&mut self) -> bool {
        let refuses = self.brain.fail > 0;
        self.brain.fail = self.brain.fail.saturating_sub(1);
        refuses
    }

    /// Somebody else saves another text of the note about the tools.
    pub(crate) fn move_the_tools(&mut self) {
        if let Some(at) = self.brain_at("knowledge", "personal", "tools") {
            self.brain.items[at].2["body"] = json!("# Garage\n\n- Everything moved to the garage in June.\n");
        }
    }

    pub(crate) fn refuse_brain_changes(&mut self, n: u32) {
        self.brain.fail = n;
    }
}

impl FakeHost {
    /// The next `n` changes to the brain are refused.
    pub fn fail_next_brain_changes(&self, n: u32) {
        self.inner.lock().unwrap().refuse_brain_changes(n);
    }

    /// Somebody else changes one: `field` of an item is `value` now.
    pub fn change_brain(&self, kind: &str, id: &str, field: &str, value: &str) {
        let mut g = self.inner.lock().unwrap();
        let at = g.brain_at(kind, "personal", id).expect("the item is there");
        g.brain.items[at].2[field] = json!(value);
    }

    /// An item as the server has it.
    pub fn brain_item(&self, kind: &str, id: &str) -> Option<Value> {
        let g = self.inner.lock().unwrap();
        g.brain_at(kind, "personal", id).map(|at| g.brain.items[at].2.clone())
    }
}

type Ask = Query<HashMap<String, String>>;

fn profile_of(q: &HashMap<String, String>) -> String {
    q.get("profile").cloned().unwrap_or_else(|| "personal".to_owned())
}

fn known(kind: &str) -> bool {
    ["memory", "knowledge", "skills", "automations"].contains(&kind)
}

pub(crate) async fn list(State((st, _)): State<AppState>, headers: HeaderMap, Path(kind): Path<String>, Query(q): Ask) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    if !known(&kind) {
        return no(StatusCode::NOT_FOUND, "not_found", "unknown kind");
    }
    let (g, profile) = (st.lock().unwrap(), profile_of(&q));
    let items: Vec<&Value> = g.brain.items.iter().filter(|(k, p, _)| *k == kind && *p == profile).map(|i| &i.2).collect();
    Json(json!({ "items": items })).into_response()
}

pub(crate) async fn one(State((st, _)): State<AppState>, headers: HeaderMap, Path((kind, id)): Path<(String, String)>, Query(q): Ask) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    let Some(at) = g.brain_at(&kind, &profile_of(&q), &id) else { return no(StatusCode::NOT_FOUND, "not_found", "no such item") };
    let mut item = g.brain.items[at].2.clone();
    item["version"] = json!(version(item["body"].as_str().unwrap_or("")));
    Json(item).into_response()
}

/// What the server checks and fills in, on top of what it had.
fn merged(kind: &str, mut item: Value, input: &Value) -> Result<Value, Response> {
    let bad = |why: &str| Err(no(StatusCode::BAD_REQUEST, "bad_request", why));
    for (key, value) in input.as_object().into_iter().flatten().filter(|(k, _)| *k != "baseVersion") {
        item[key] = value.clone();
    }
    let has = |item: &Value, key: &str| item[key].as_str().is_some_and(|s| !s.trim().is_empty());
    if !has(&item, "name") {
        return bad("name is required");
    }
    match kind {
        "memory" if !has(&item, "description") => item["description"] = json!(item["body"].as_str().unwrap_or("").lines().next().unwrap_or("")),
        "automations" => {
            if !has(&item, "prompt") {
                return bad("prompt is required");
            }
            if input.get("schedule").is_some() && !item["once"].is_null() {
                return bad("Give a schedule or one time, not both");
            }
            if input.get("schedule").is_some() {
                item["whenText"] = json!(format!("At {}", item["schedule"].as_str().unwrap_or("")));
            }
        }
        _ => {}
    }
    Ok(item)
}

pub(crate) async fn create(State((st, _)): State<AppState>, headers: HeaderMap, Path(kind): Path<String>, Query(q): Ask, Json(input): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let (mut g, profile) = (st.lock().unwrap(), profile_of(&q));
    if g.brain_refuses() {
        return no(StatusCode::INTERNAL_SERVER_ERROR, "internal", "");
    }
    let name = input["name"].as_str().unwrap_or("").to_lowercase();
    let stem = name.split(|c: char| !c.is_ascii_alphanumeric()).filter(|p| !p.is_empty()).take(6).collect::<Vec<_>>().join("-");
    let mut id = stem.clone();
    let mut n = 2;
    while g.brain_at(&kind, &profile, &id).is_some() {
        id = format!("{stem}-{n}");
        n += 1;
    }
    match merged(&kind, json!({ "id": id, "kind": kind, "description": "", "body": "", "enabled": kind == "skills" }), &input) {
        Err(r) => r,
        Ok(item) => {
            g.brain.items.push((kind, profile, item.clone()));
            (StatusCode::CREATED, Json(item)).into_response()
        }
    }
}

pub(crate) async fn put(State((st, _)): State<AppState>, headers: HeaderMap, Path((kind, id)): Path<(String, String)>, Query(q): Ask, Json(input): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let (mut g, profile) = (st.lock().unwrap(), profile_of(&q));
    if g.brain_refuses() {
        return no(StatusCode::INTERNAL_SERVER_ERROR, "internal", "");
    }
    let at = g.brain_at(&kind, &profile, &id);
    let old = at.map_or_else(|| json!({ "id": id, "kind": kind, "description": "", "body": "", "enabled": kind == "skills" }), |at| g.brain.items[at].2.clone());
    let text = old["body"].as_str().unwrap_or("");
    if input.get("baseVersion").is_some_and(|b| *b != version(text)) {
        return (StatusCode::CONFLICT, Json(json!({ "error": "conflict", "message": "This note was changed somewhere else since you opened it.", "current": { "text": text, "version": version(text) } }))).into_response();
    }
    match merged(&kind, old, &input) {
        Err(r) => r,
        Ok(item) => {
            match at {
                Some(at) => g.brain.items[at].2 = item.clone(),
                None => g.brain.items.push((kind, profile, item.clone())),
            }
            Json(item).into_response()
        }
    }
}

pub(crate) async fn delete(State((st, _)): State<AppState>, headers: HeaderMap, Path((kind, id)): Path<(String, String)>, Query(q): Ask) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    if g.brain_refuses() {
        return no(StatusCode::INTERNAL_SERVER_ERROR, "internal", "");
    }
    let Some(at) = g.brain_at(&kind, &profile_of(&q), &id) else { return no(StatusCode::NOT_FOUND, "not_found", "no such item") };
    g.brain.items.remove(at);
    Json(json!({ "ok": true })).into_response()
}

pub(crate) async fn run(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>, Query(q): Ask) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    if g.brain_refuses() {
        return no(StatusCode::SERVICE_UNAVAILABLE, "bad_request", "automation runner not available");
    }
    let Some(at) = g.brain_at("automations", &profile_of(&q), &id) else { return no(StatusCode::NOT_FOUND, "not_found", "no such automation") };
    let item = &mut g.brain.items[at].2;
    item["lastStatus"] = json!("ok");
    item["chatId"] = json!("chat-week");
    (StatusCode::ACCEPTED, Json(json!({ "ok": true, "sessionId": "chat-week", "chatId": "chat-week" }))).into_response()
}
