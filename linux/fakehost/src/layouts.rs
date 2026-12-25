//! The layouts of the pretend server: one line of revisions for each profile, as the real one
//! keeps them (its docs/apps.md, section 9).

use axum::extract::{Path, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde_json::{json, Value};

use crate::{refuse, AppState, FakeHost, Inner};

#[derive(Default)]
pub(crate) struct Layouts {
    /// The server is from before layouts.
    off: bool,
    made: i64,
    kept: Vec<(String, i64, Value)>,
    now: Vec<(String, i64)>,
}

impl Layouts {
    pub(crate) fn feature(&self) -> Value {
        if self.off {
            Value::Null
        } else {
            json!(2)
        }
    }

    pub(crate) fn rev(&self, profile: &str) -> i64 {
        self.now.iter().find(|n| n.0 == profile).map_or(0, |n| n.1)
    }

    pub(crate) fn doc(&self, profile: &str, rev: i64) -> Value {
        self.kept.iter().find(|k| k.0 == profile && k.1 == rev).map_or(Value::Null, |k| k.2.clone())
    }

    /// The layout in use as it is stored.
    pub(crate) fn now(&self, profile: &str) -> Value {
        self.doc(profile, self.rev(profile))
    }

    /// Another one for `key`: its `rev`, and the one before.
    pub(crate) fn add(&mut self, key: &str, doc: Value) -> (i64, i64) {
        let was = self.rev(key);
        self.made += 1;
        self.kept.push((key.to_owned(), self.made, doc));
        self.turn(key, self.made);
        (self.made, was)
    }

    pub(crate) fn turn(&mut self, profile: &str, rev: i64) {
        self.now.retain(|n| n.0 != profile);
        self.now.push((profile.to_owned(), rev));
    }
}

pub(crate) fn tell(g: &Inner, profile: &str) {
    g.push_all(json!({"v": 1, "type": "layout.changed", "profile": profile, "rev": g.layouts.rev(profile), "layout": g.widgets.shown(g.layouts.now(profile))}));
}

fn set(g: &mut Inner, profile: &str, doc: Value) -> (i64, i64) {
    let (rev, was) = g.layouts.add(profile, doc);
    tell(g, profile);
    (rev, was)
}

pub(crate) async fn read(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    let rev = g.layouts.rev(&id);
    Json(json!({"layout": g.widgets.shown(g.layouts.doc(&id, rev)), "rev": rev, "revs": []})).into_response()
}

fn go(g: &mut Inner, profile: &str, rev: i64) -> Response {
    let was = g.layouts.rev(profile);
    g.layouts.turn(profile, rev);
    tell(g, profile);
    Json(json!({"layout": g.widgets.shown(g.layouts.doc(profile, rev)), "rev": rev, "previous": was})).into_response()
}

pub(crate) async fn restore(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>, Json(b): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    let rev = b["rev"].as_i64().unwrap_or(-1);
    if rev != 0 && g.layouts.doc(&id, rev).is_null() {
        return (StatusCode::CONFLICT, Json(json!({"error": "conflict", "message": "That layout is no longer kept"}))).into_response();
    }
    go(&mut g, &id, rev)
}

pub(crate) async fn reset(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    go(&mut g, &id, 0)
}

/// The pretend agent's layouts, by the words asked with.
fn doc(what: &str) -> Value {
    let day = json!({"type": "actions", "items": [
        {"label": "Plan my day", "prompt": "Plan my day with what is in my calendar."},
        {"label": "Water the plants", "prompt": "Which plants need water today?"},
        {"label": "Shopping list", "prompt": "Show me the shopping list."},
        {"label": "Open the board", "app": "board"}]});
    let water = json!({"type": "card", "id": "water", "title": "Plants", "ui": {"type": "stack", "children": [
        {"type": "grid", "children": [{"type": "stat", "label": "Fern", "value": "41", "unit": "%"}, {"type": "stat", "label": "Basil", "value": "18", "unit": "%"}]},
        {"type": "meter", "label": "Water tank", "value": 62, "max": 100},
        {"type": "text", "text": "More at [the notes](https://example.com/plants)."},
        {"type": "button", "label": "Water now", "send": "Water the plants"}]}});
    let week = json!({"type": "card", "id": "week", "title": "This week", "ui": {"type": "table", "columns": ["Day", "What", "Done"],
        "rows": [["Mon", "Bike to the shop", true], ["Wed", "Call the dentist", false], ["Sat", "Repot the fern", null]]}});
    match what {
        "live cards" => crate::widgets::layout(),
        "nothing you know" => json!({"v": 7, "home": []}),
        "too much" => {
            let deep = (0..9).fold(json!({"type": "text", "text": "At the bottom"}), |kid, _| json!({"type": "stack", "children": [kid]}));
            let mut kids = vec![json!({"type": "text", "text": "The first line of a long card."}), deep];
            kids.extend((1..=30).map(|n| json!({"type": "stat", "label": format!("Bed {n}"), "value": n.to_string()})));
            let long = json!({"type": "card", "id": "long", "title": "Every bed in the garden and all that grows in it", "ui": {"type": "stack", "children": kids}});
            let rows: Vec<Value> = (1..=70).map(|n| json!([format!("Row {n}"), "Beans"])).collect();
            let table = json!({"type": "card", "id": "rows", "title": "Rows", "ui": {"type": "table", "columns": ["Row", "What"], "rows": rows}});
            let mut home = vec![day, long, table, water, week];
            home.push(json!({"type": "card", "id": "fifth", "title": "The fifth card", "ui": {"type": "text", "text": "One too many"}}));
            home.extend([json!({"type": "inbox"}), json!({"type": "projects"}), json!({"type": "chats"})]);
            json!({"v": 1, "home": home})
        }
        "the menu" => json!({"v": 1, "menu": {"order": ["chats", "projects"], "hidden": ["brain", "files"]}}),
        "only chats" => json!({"v": 1, "theme": "light", "accent": "purple", "home": [day, {"type": "chats", "limit": 4}]}),
        _ => json!({"v": 1, "theme": "dark", "accent": "teal", "menu": {"order": ["files", "projects", "chats"], "hidden": ["brain", "chats"]},
            "home": [day, water, {"type": "inbox", "limit": 3}, {"type": "projects", "limit": 2}, week, {"type": "chats", "limit": 4}]}),
    }
}

/// The agent's tool sets a layout: the call, its result with what changed, and the push.
pub(crate) fn by_agent(g: &mut Inner, sid: &str, what: &str, ts: i64) -> i64 {
    let profile = g.sessions[sid].profile.clone();
    let project = g.sessions[sid].project.clone().filter(|_| what == "this page");
    let details = match project {
        Some(id) => {
            let (rev, previous) = crate::project_cards::set(g, &id);
            json!({"kind": "page", "action": "set", "profile": profile, "projectId": id, "rev": rev, "previous": previous, "note": "Checks, the plan and the disk"})
        }
        None => {
            let (rev, previous) = set(g, &profile, doc(what));
            json!({"kind": "layout", "action": "set", "profile": profile, "rev": rev, "previous": previous, "note": "Shortcuts and your plants first"})
        }
    };
    step(g, sid, "hearth_layout", details, ts)
}

/// One step of the agent, done at once: the call of the tool `name`, and its result with `details`.
pub(crate) fn step(g: &mut Inner, sid: &str, name: &str, details: Value, ts: i64) -> i64 {
    let call = format!("{name}-{ts}");
    let message = json!({"role": "assistant", "timestamp": ts, "stopReason": "toolUse", "content": [{"type": "toolCall", "id": call, "name": name, "arguments": {}}]});
    g.event(sid, json!({"type": "message_start", "message": {"role": "assistant", "timestamp": ts, "content": []}}));
    g.event(sid, json!({"type": "message_end", "message": message}));
    let entry = g.store(sid, ts, message);
    g.push(sid, json!({"v": 1, "type": "pi.event", "sessionId": sid, "synthesized": true, "event": {"type": "entry_appended", "entry": entry}}));
    g.event(sid, json!({"type": "tool_execution_start", "toolCallId": call, "toolName": name, "args": {}}));
    let content = json!([{"type": "text", "text": "Set."}]);
    g.event(sid, json!({"type": "tool_execution_end", "toolCallId": call, "toolName": name, "isError": false, "result": {"content": content, "details": details}}));
    let rts = g.tick();
    let entry = g.store(sid, rts, json!({"role": "toolResult", "toolCallId": call, "toolName": name, "timestamp": rts, "isError": false, "content": content, "details": details}));
    g.push(sid, json!({"v": 1, "type": "pi.event", "sessionId": sid, "synthesized": true, "event": {"type": "entry_appended", "entry": entry}}));
    let ts = g.tick();
    if let Some(r) = g.sessions.get_mut(sid).and_then(|s| s.run.as_mut()) {
        r.ts = ts;
    }
    ts
}

impl FakeHost {
    /// From now on a server from before layouts.
    pub fn no_layouts(&self) {
        self.inner.lock().unwrap().layouts.off = true;
    }

    /// The agent lays the profile out anew: the new `rev`.
    pub fn lay_out(&self, profile: &str, layout: Value) -> i64 {
        set(&mut self.inner.lock().unwrap(), profile, layout).0
    }
}
