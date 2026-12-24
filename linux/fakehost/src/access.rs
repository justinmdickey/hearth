//! Profiles that can be changed, what each may use, and the model providers.

use axum::extract::{Path, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde_json::{json, Value};

use crate::{refuse, AppState, FakeHost, Inner};

pub(crate) struct Access {
    pub profiles: Vec<Value>,
    sources: Vec<Value>,
    /// `profile/provider` that is off.
    off: Vec<String>,
    /// The instructions of a profile that has its own.
    instructions: std::collections::HashMap<String, String>,
}

impl Default for Access {
    fn default() -> Self {
        Access {
            instructions: Default::default(),
            profiles: vec![
                json!({"id":"personal","name":"Personal","icon":"home","template":"personal","autocompactPercent":70,"archived":false,"active":true,"engine":"durable","model":null,
                    "permissions":{"shell":"workspace"},"permissionLevels":{"shell":"ask","files":"allow","devices":"allow","weather":"allow","web":"allow"},"knowledgeDirs":["/srv/notes/garden"],
                    "notifications":{"enabled":true,"quietHours":{"from":"22:00","to":"07:00"}}}),
                json!({"id":"work","name":"Work","icon":"briefcase","template":"work","archived":false,"active":false,"engine":"durable","model":null,"permissions":{"shell":"off"},"knowledgeDirs":[]}),
            ],
            sources: vec![
                json!({"id":"example","name":"Example AI","configured":true,"enabled":true,"builtin":true,"status":"ok","modelCount":4,"keyHint":"…a1b2"}),
                json!({"id":"shed","name":"Shed models","configured":true,"enabled":true,"builtin":false,"status":"error","error":"No answer","modelCount":0,"keyHint":null,"baseUrl":"https://models.example.com/v1"}),
            ],
            off: vec!["personal/shed".to_owned()],
        }
    }
}

fn no(status: StatusCode, code: &str, message: &str) -> Response {
    (status, Json(json!({"error": code, "message": message}))).into_response()
}

fn gone() -> Response {
    no(StatusCode::NOT_FOUND, "not_found", "That is no longer there.")
}

fn merge(into: &mut Value, change: &Value) {
    for (k, v) in change.as_object().into_iter().flatten() {
        if v.is_object() && into[k].is_object() && k != "model" && k != "quietHours" {
            merge(&mut into[k], v);
        } else {
            into[k] = v.clone();
        }
    }
}

pub(crate) async fn profiles(State((st, _)): State<AppState>, headers: HeaderMap) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    Json(json!({"profiles": g.access.profiles, "active": "personal"})).into_response()
}

pub(crate) async fn create(State((st, _)): State<AppState>, headers: HeaderMap, Json(body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let name = body["name"].as_str().unwrap_or_default();
    if name.is_empty() || name.len() > 40 {
        return no(StatusCode::BAD_REQUEST, "bad_request", "name must be 1 to 40 characters");
    }
    let made = json!({"id": name.to_lowercase().replace(' ', "-"), "name": name, "template": body["template"].as_str().unwrap_or("custom"), "archived": false, "active": false, "engine": "durable", "permissions": {"shell": "off"}, "knowledgeDirs": []});
    st.lock().unwrap().access.profiles.push(made.clone());
    Json(json!({ "profile": made })).into_response()
}

pub(crate) async fn change(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>, Json(body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    let Some(p) = g.access.profiles.iter_mut().find(|p| p["id"] == id.as_str()) else { return gone() };
    merge(p, &body);
    Json(json!({ "profile": p })).into_response()
}

pub(crate) async fn archive(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    let Some(p) = g.access.profiles.iter_mut().find(|p| p["id"] == id.as_str()) else { return gone() };
    p["archived"] = json!(true);
    Json(json!({ "profile": p })).into_response()
}

fn shown(a: &Access, profile: &str) -> Value {
    let on = |id: &str| !a.off.contains(&format!("{profile}/{id}"));
    let mut all = vec![json!({"id":"claude-code","name":"Claude","kind":"claude","enabled":on("claude-code"),"status":"ready","message":null,"modelCount":1,
        "account":{"shared":true,"signedIn":true,"expiresAt":null,"plan":"team","limits":{"exhausted":null,"weekly":{"usedPercent":62,"resetsAt":1766998800000i64,"exhausted":false},"fiveHour":{"usedPercent":18,"resetsAt":1766570400000i64,"exhausted":false}}},"signIn":null})];
    for s in &a.sources {
        let id = s["id"].as_str().unwrap_or_default();
        let status = if s["status"] == "error" { "unreachable" } else { "ready" };
        all.push(json!({"id":id,"name":s["name"],"kind":"custom","enabled":on(id),"status":status,"message":null,"modelCount":s["modelCount"],"keyHint":s["keyHint"]}));
    }
    json!({"profile":profile,"providers":all,"defaultModelBlocked":false,"logins":[
        {"id":"github","name":"GitHub","status":"signed_in","account":"example-person","usedFor":"Adding and shipping repos","message":null},
        {"id":"forgejo","name":"Forgejo","status":"not_set","account":null,"usedFor":"Adding and shipping repos","message":"Not set up. It is added on the server, in this profile's secrets file."}]})
}

pub(crate) async fn read(State((st, _)): State<AppState>, headers: HeaderMap, Path(profile): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    Json(shown(&st.lock().unwrap().access, &profile)).into_response()
}

/// Moves the switches of a profile's providers.
pub(crate) fn switch(a: &mut Access, profile: &str, providers: &Value) -> Response {
    let mut chats = json!({});
    for (id, on) in providers.as_object().into_iter().flatten() {
        let key = format!("{profile}/{id}");
        a.off.retain(|o| *o != key);
        if on == false {
            a.off.push(key);
            chats[id] = json!(2);
        }
    }
    let mut v = shown(a, profile);
    v["chatsUsing"] = chats;
    Json(v).into_response()
}

pub(crate) async fn sources(State((st, _)): State<AppState>, headers: HeaderMap) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    Json(json!({"providers": st.lock().unwrap().access.sources})).into_response()
}

/// The key "bad" is refused by the provider, as a real one would be.
fn with_key(s: &mut Value, key: &Value) {
    let Some(k) = key.as_str() else { return };
    s["keyHint"] = if k.is_empty() { Value::Null } else { json!("…c3d4") };
    let bad = k == "bad";
    s["status"] = json!(if bad { "error" } else { "ok" });
    s["error"] = if bad { json!("HTTP 401") } else { Value::Null };
}

pub(crate) async fn add_source(State((st, _)): State<AppState>, headers: HeaderMap, Json(body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let name = body["name"].as_str().unwrap_or_default();
    let mut s = json!({"id": name.to_lowercase().replace(' ', "-"), "name": name, "baseUrl": body["baseUrl"], "configured": true, "enabled": true, "builtin": false, "status": "ok", "modelCount": 3, "keyHint": null});
    with_key(&mut s, &body["apiKey"]);
    st.lock().unwrap().access.sources.push(s.clone());
    Json(s).into_response()
}

pub(crate) async fn change_source(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>, Json(mut body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    let Some(s) = g.access.sources.iter_mut().find(|p| p["id"] == id.as_str()) else { return gone() };
    let key = body["apiKey"].take();
    with_key(s, &key);
    if let Some(b) = body.as_object_mut() {
        b.remove("apiKey");
    }
    merge(s, &body);
    Json(s.clone()).into_response()
}

pub(crate) async fn delete_source(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    if g.access.sources.iter().any(|s| s["id"] == id.as_str() && s["builtin"] == true) {
        return no(StatusCode::CONFLICT, "builtin", "This provider belongs to the server.");
    }
    g.access.sources.retain(|s| s["id"] != id.as_str());
    StatusCode::NO_CONTENT.into_response()
}

fn said(g: &Inner, id: &str) -> Value {
    let text = g.access.instructions.get(id).cloned().unwrap_or_else(|| "Answer in plain words.\nAsk before anything that can't be undone.\n".to_owned());
    json!({"version": format!("v{}", text.len()), "text": text})
}

pub(crate) async fn instructions(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    let mut now = said(&g, &id);
    now["addendum"] = json!("");
    now["shared"] = json!(!g.access.instructions.contains_key(&id));
    Json(now).into_response()
}

pub(crate) async fn save_instructions(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>, Json(body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    let now = said(&g, &id);
    if body["baseVersion"] != now["version"] {
        return (StatusCode::CONFLICT, Json(json!({"error": "conflict", "message": "These instructions were changed somewhere else since you opened them.", "current": now}))).into_response();
    }
    let Some(profile) = g.access.profiles.iter().find(|p| p["id"] == id.as_str()).cloned() else { return gone() };
    g.access.instructions.insert(id.clone(), body["text"].as_str().unwrap_or("").to_owned());
    Json(json!({"profile": profile, "version": said(&g, &id)["version"]})).into_response()
}

impl FakeHost {
    /// Another device writes a profile's instructions.
    pub fn write_instructions(&self, profile: &str, text: &str) {
        self.inner.lock().unwrap().access.instructions.insert(profile.to_owned(), text.to_owned());
    }

    /// A profile as the server keeps it, and how often the models were read again.
    pub fn profile(&self, id: &str) -> (Value, usize) {
        let g = self.inner.lock().unwrap();
        (g.access.profiles.iter().find(|p| p["id"] == id).cloned().unwrap_or(Value::Null), g.refreshed)
    }

    /// The names of the model providers.
    pub fn sources(&self) -> Vec<String> {
        self.inner.lock().unwrap().access.sources.iter().filter_map(|s| s["name"].as_str().map(str::to_owned)).collect()
    }
}
