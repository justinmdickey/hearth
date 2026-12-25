//! The pretend server's connectors of a Claude account (hearth-server `docs/connectors.md`):
//! each profile has its own switches, default and "always allow".

use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde_json::{json, Value};
use std::collections::{BTreeMap, HashMap};

use super::inbox::no;
use super::{refuse, AppState, FakeHost};

struct One {
    id: &'static str,
    name: &'static str,
    /// How it is when it is on.
    state: &'static str,
    message: Option<&'static str>,
    /// Name, only reads, deletes.
    tools: &'static [(&'static str, bool, bool)],
}

const ALL: [One; 6] = [
    One {
        id: "Example_Mail",
        name: "Example Mail",
        state: "ready",
        message: None,
        tools: &[("search_mail", true, false), ("read_thread", true, false), ("create_draft", false, false), ("send_message", false, false), ("delete_thread", false, true)],
    },
    One { id: "Example_Notes", name: "Example Notes", state: "ready", message: None, tools: &[("find_notes", true, false), ("add_note", false, false)] },
    One { id: "Example_Chat", name: "Example Chat", state: "not_answering", message: Some("Example Chat did not answer in time."), tools: &[("list_rooms", true, false)] },
    One { id: "Example_Calendar", name: "Example Calendar", state: "needs_sign_in", message: Some("Sign in to Example Calendar on claude.ai."), tools: &[("list_events", true, false), ("create_event", false, false)] },
    One { id: "Example_Drive", name: "Example Drive", state: "needs_sign_in", message: Some("Sign in to Example Drive on claude.ai."), tools: &[] },
    One { id: "Example_Board", name: "Example Board", state: "blocked", message: Some("Your organization does not allow Example Board."), tools: &[] },
];

#[derive(Clone, Default)]
struct Own {
    not_used: bool,
    new_on: bool,
    /// Switched by hand.
    by_hand: BTreeMap<String, bool>,
}

pub(crate) struct Connectors {
    own: HashMap<String, Own>,
    /// Those the person signed in to in the browser.
    signed_in: Vec<String>,
    /// Where a sign-in leads.
    link: String,
    /// The next change is refused.
    fail: bool,
    /// Each change as it came: method, the end of the path and the body.
    calls: Vec<(String, String, Value)>,
    /// How many times Claude was asked.
    asked: u32,
    reason: Option<(String, String)>,
}

impl Default for Connectors {
    fn default() -> Connectors {
        let mine = Own { by_hand: [("Example_Mail", true), ("Example_Chat", true), ("Example_Notes", false)].map(|(k, v)| (k.to_owned(), v)).into(), ..Own::default() };
        Connectors { own: [("personal".to_owned(), mine)].into(), signed_in: Vec::new(), link: "https://claude.ai/settings/connectors?example=1".into(), fail: false, calls: Vec::new(), asked: 0, reason: None }
    }
}

type Always = Vec<(String, String, String)>;

impl Connectors {
    fn state(&self, c: &One) -> &'static str {
        if c.state == "needs_sign_in" && self.signed_in.iter().any(|s| s == c.id) {
            "ready"
        } else {
            c.state
        }
    }

    fn one(&self, profile: &str, c: &One, always: &Always, tools: bool) -> Value {
        let own = self.own.get(profile).cloned().unwrap_or_default();
        let on = own.by_hand.get(c.id).copied().unwrap_or(own.new_on);
        let state = self.state(c);
        let allowed = |t: &str| always.contains(&(profile.to_owned(), c.id.to_owned(), t.to_owned()));
        let mut v = json!({"id": c.id, "name": c.name, "state": if on { state } else { "off" }, "message": c.message.filter(|_| on && state == c.state), "on": on,
            "followsDefault": !own.by_hand.contains_key(c.id), "toolCount": c.tools.len(), "canSignIn": state == "needs_sign_in", "blocked": state == "blocked"});
        if tools {
            v["tools"] = c
                .tools
                .iter()
                .map(|(name, reads, deletes)| {
                    let always = allowed(name);
                    json!({"name": name, "readOnly": reads, "destructive": deletes, "asks": !reads && !always, "alwaysAllowed": always, "canAlwaysAllow": !reads && !deletes})
                })
                .collect();
        }
        v
    }

    fn list(&self, profile: &str, always: &Always) -> Value {
        let own = self.own.get(profile).cloned().unwrap_or_default();
        let off = own.not_used.then(|| ("account_connectors_off".to_owned(), "Connectors are off for this profile.".to_owned())).or_else(|| self.reason.clone());
        let mut all: Vec<Value> = ALL.iter().map(|c| self.one(profile, c, always, false)).collect();
        all.sort_by_key(|c| c["on"] != true);
        json!({"profile": profile, "available": off.is_none(), "reason": off.as_ref().map(|o| &o.0), "message": off.as_ref().map(|o| &o.1),
            "newConnectors": if own.new_on { "on" } else { "off" }, "checkedAt": now(), "checking": false, "connectors": if off.is_some() { Vec::new() } else { all }})
    }

    fn change(&mut self, method: &str, path: String, body: &Value) -> Option<Response> {
        self.calls.push((method.to_owned(), path, body.clone()));
        std::mem::take(&mut self.fail).then(|| no(StatusCode::SERVICE_UNAVAILABLE, "unavailable", "Claude is busy. Try again soon."))
    }
}

fn find(id: &str) -> Result<&'static One, Box<Response>> {
    ALL.iter().find(|c| c.id == id).ok_or_else(|| Box::new(no(StatusCode::NOT_FOUND, "not_found", "No such connector")))
}

pub(crate) async fn list(State((st, _)): State<AppState>, headers: HeaderMap, Path(profile): Path<String>, Query(q): Query<HashMap<String, String>>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    g.connectors.asked += u32::from(q.get("refresh").is_some_and(|r| r == "1"));
    Json(g.connectors.list(&profile, &g.always)).into_response()
}

pub(crate) async fn set_new(State((st, _)): State<AppState>, headers: HeaderMap, Path(profile): Path<String>, Json(body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    if let Some(r) = g.connectors.change("PATCH", String::new(), &body) {
        return r;
    }
    let on = match body["newConnectors"].as_str() {
        Some("on") => true,
        Some("off") => false,
        _ => return no(StatusCode::BAD_REQUEST, "bad_request", "on or off"),
    };
    g.connectors.own.entry(profile.clone()).or_default().new_on = on;
    Json(g.connectors.list(&profile, &g.always)).into_response()
}

pub(crate) async fn one(State((st, _)): State<AppState>, headers: HeaderMap, Path((profile, id)): Path<(String, String)>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    match find(&id) {
        Ok(c) => Json(json!({"connector": g.connectors.one(&profile, c, &g.always, true)})).into_response(),
        Err(r) => *r,
    }
}

pub(crate) async fn set(State((st, _)): State<AppState>, headers: HeaderMap, Path((profile, id)): Path<(String, String)>, Json(body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    if let Some(r) = g.connectors.change("PATCH", id.clone(), &body) {
        return r;
    }
    let c = match find(&id) {
        Ok(c) => c,
        Err(r) => return *r,
    };
    let own = g.connectors.own.entry(profile.clone()).or_default();
    let on = match (body["on"].as_bool(), body["followsDefault"].as_bool()) {
        (Some(on), None) => {
            own.by_hand.insert(id, on);
            on
        }
        // From the next message only when that switched it on.
        (None, Some(true)) => own.by_hand.remove(&id).is_some_and(|was| !was) && own.new_on,
        _ => return no(StatusCode::BAD_REQUEST, "bad_request", "on is needed, or followsDefault"),
    };
    Json(json!({"connector": g.connectors.one(&profile, c, &g.always, true), "applies": if on { "next_message" } else { "now" }})).into_response()
}

pub(crate) async fn sign_in(State((st, _)): State<AppState>, headers: HeaderMap, Path((_, id)): Path<(String, String)>, Json(body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    if let Some(r) = g.connectors.change("POST", format!("{id}/sign-in"), &body) {
        return r;
    }
    // The person signs in in the browser meanwhile.
    g.connectors.signed_in.push(id);
    Json(json!({"url": g.connectors.link, "message": "Sign in on claude.ai, then check again."})).into_response()
}

pub(crate) async fn check(State((st, _)): State<AppState>, headers: HeaderMap, Path((profile, id)): Path<(String, String)>, Json(body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    if let Some(r) = g.connectors.change("POST", format!("{id}/check"), &body) {
        return r;
    }
    let c = match find(&id) {
        Ok(c) => c,
        Err(r) => return *r,
    };
    let said = if g.connectors.state(c) == "ready" { format!("{} is ready, with {} tools.", c.name, c.tools.len()) } else { format!("{} still does not answer.", c.name) };
    Json(json!({"connector": g.connectors.one(&profile, c, &g.always, true), "message": said})).into_response()
}

/// `PUT .../always`. The first call after a question fails.
pub(crate) async fn always(State((st, _)): State<AppState>, headers: HeaderMap, Path((profile, id)): Path<(String, String)>, Json(body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    if std::mem::take(&mut g.fail_always) {
        return no(StatusCode::SERVICE_UNAVAILABLE, "unavailable", "The server is busy");
    }
    if let Some(r) = g.connectors.change("PUT", format!("{id}/always"), &body) {
        return r;
    }
    let (Some(tool), Some(allow)) = (body["tool"].as_str(), body["allow"].as_bool()) else { return no(StatusCode::BAD_REQUEST, "bad_request", "tool and allow are needed") };
    if ALL.iter().any(|c| c.id == id && c.tools.iter().any(|t| t.0 == tool && (t.1 || t.2))) {
        return no(StatusCode::CONFLICT, "conflict", "That tool can't be always allowed.");
    }
    let entry = (profile.clone(), id.clone(), tool.to_owned());
    g.always.retain(|e| *e != entry);
    if allow {
        g.always.push(entry);
    }
    let c = find(&id).map(|c| g.connectors.one(&profile, c, &g.always, true)).unwrap_or(json!({}));
    Json(json!({ "connector": c })).into_response()
}

/// `PATCH /api/profiles/:id/access`: only whether the account's connectors are used.
pub(crate) async fn access(State((st, _)): State<AppState>, headers: HeaderMap, Path(profile): Path<String>, Json(body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    if body["providers"].is_object() {
        return crate::access::switch(&mut g.access, &profile, &body["providers"]);
    }
    if let Some(r) = g.connectors.change("PATCH", "access".to_owned(), &body) {
        return r;
    }
    let Some(on) = body["accountConnectors"].as_bool() else { return no(StatusCode::BAD_REQUEST, "bad_request", "accountConnectors is needed") };
    g.connectors.own.entry(profile).or_default().not_used = !on;
    Json(json!({"accountConnectors": on})).into_response()
}

impl FakeHost {
    /// The next change of a connector is refused.
    pub fn fail_connector(&self) {
        self.inner.lock().unwrap().connectors.fail = true;
    }

    /// Where a sign-in leads from now on.
    pub fn sign_in_leads_to(&self, url: &str) {
        self.inner.lock().unwrap().connectors.link = url.to_owned();
    }

    /// No profile has connectors, for this reason, said in these words.
    pub fn no_connectors(&self, reason: Option<(&str, &str)>) {
        self.inner.lock().unwrap().connectors.reason = reason.map(|(r, m)| (r.to_owned(), m.to_owned()));
    }

    /// Each change of a connector as it came: method, the end of the path and the body.
    pub fn connector_calls(&self) -> Vec<(String, String, Value)> {
        self.inner.lock().unwrap().connectors.calls.clone()
    }

    /// How many times Claude itself was asked for the list.
    pub fn asked_claude(&self) -> u32 {
        self.inner.lock().unwrap().connectors.asked
    }
}

pub(crate) fn now() -> i64 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_millis() as i64).unwrap_or(0)
}
