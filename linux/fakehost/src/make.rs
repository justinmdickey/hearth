//! Making projects at the pretend server: the repos a profile can see, a download that can
//! fail, a chat that becomes a project, and a project's AGENTS.md. Nothing is downloaded.

use std::collections::HashMap;
use std::time::Duration;

use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde_json::{json, Value};

use crate::projects::{conflict, not_found, Proj};
use crate::{refuse, AppState, Inner, Shared, MODELS};

/// source, full name, private, days since it changed. `kite-drawings` fails its first
/// download; `old-letters` is in the list but its sign-in may no longer open it.
const REPOS: [(&str, &str, bool, i64); 5] =
    [("github", "ada/weather-wall", true, 1), ("github", "ada/kite-drawings", false, 3), ("forgejo", "ada/star-atlas", true, 9), ("forgejo", "ada/tide-tables", true, 20), ("github", "ada/old-letters", false, 300)];

fn bad(message: &str) -> Response {
    (StatusCode::BAD_REQUEST, Json(json!({"error":"bad_request","message":message}))).into_response()
}

fn text<'a>(v: &'a Value, key: &str) -> &'a str {
    v.get(key).and_then(Value::as_str).unwrap_or("")
}

impl Inner {
    pub(crate) fn agents_view(&self, id: &str) -> Value {
        let p = &self.projects[id];
        match &p.agents {
            Some(t) => json!({"exists": true, "text": t, "version": format!("a{}", p.agents_rev), "lines": t.lines().count(), "bytes": t.len()}),
            None => json!({"exists": false, "text": "", "version": "none", "lines": 0, "bytes": 0}),
        }
    }

    pub(crate) fn write_agents(&mut self, id: &str, text: String) {
        if let Some(p) = self.projects.get_mut(id) {
            p.agents = Some(text);
            p.agents_rev += 1;
            // It is a release file too.
            p.release_rev += 1;
            p.release_changed.push("AGENTS.md".to_owned());
        }
        self.project_changed(id);
    }

    fn insert_project(&mut self, profile: &str, name: &str) -> String {
        self.made += 1;
        let (id, ts) = (format!("proj-made-{}", self.made), self.tick());
        let checks = json!({"status":"unknown","source":"none","stale":false,"failures":[],"output":"","reason":"not_set_up"});
        self.projects.insert(id.clone(), Proj { profile: profile.into(), name: name.into(), state: "idle".into(), created: ts, updated: ts, since: ts, checks, ..Proj::default() });
        self.project_order.push(id.clone());
        id
    }
}

pub(crate) async fn repos(State((st, _)): State<AppState>, headers: HeaderMap, Path(profile): Path<String>, Query(q): Query<HashMap<String, String>>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    let asked = q.get("q").map(|q| q.trim().to_lowercase()).unwrap_or_default();
    g.repo_searches.push(asked.clone());
    if asked == "server-trouble" {
        return (StatusCode::BAD_GATEWAY, Json(json!({"error":"upstream_failed","message":"Couldn’t list the repos. Try again."}))).into_response();
    }
    let day = 86_400_000;
    // The work profile is signed in at one of the two.
    let forgejo = profile == "personal";
    let list: Vec<Value> = REPOS
        .iter()
        .filter(|(source, full, ..)| (*source == "github" || forgejo) && full.to_lowercase().contains(&asked))
        .map(|(source, full, private, days)| {
            let known = g.project_order.iter().find(|id| g.projects[*id].profile == profile && g.projects[*id].repo.as_ref().is_some_and(|r| r.1 == *full));
            json!({"source": source, "fullName": full, "name": full.split('/').nth(1), "private": private, "updatedAt": g.clock - days * day, "defaultBranch": "main", "description": null, "projectId": known})
        })
        .collect();
    let second = if forgejo { json!({"id": "forgejo", "name": "Forgejo", "status": "ok"}) } else { json!({"id": "forgejo", "name": "Forgejo", "status": "not_signed_in", "message": "Forgejo is not set up for this profile."}) };
    Json(json!({"sources": [{"id": "github", "name": "GitHub", "status": "ok", "account": "ada"}, second], "repos": list})).into_response()
}

/// `POST /api/projects` with a repo or a chat in it. `None`: a plain new project.
pub(crate) fn create(st: &Shared, body: &Value) -> Option<Response> {
    let (profile, name) = (body.get("profile").and_then(Value::as_str).unwrap_or("personal").to_owned(), text(body, "name").trim().to_owned());
    let mut g = st.lock().unwrap();
    let taken = |g: &Inner, name: &str| g.projects.values().any(|p| p.profile == profile && p.name.eq_ignore_ascii_case(name));
    if let Some(repo) = body.get("repo").filter(|r| r.is_object()) {
        let (source, full) = (text(repo, "source").to_owned(), text(repo, "fullName").to_owned());
        if !REPOS.iter().any(|r| (r.0, r.1) == (source.as_str(), full.as_str())) || full == "ada/old-letters" {
            return Some((StatusCode::NOT_FOUND, Json(json!({"error":"not_found","message":"GitHub won’t open that repo for this profile’s sign-in."}))).into_response());
        }
        let name = if name.is_empty() { full.split('/').nth(1).unwrap_or("").to_owned() } else { name };
        if g.projects.values().any(|p| p.profile == profile && p.repo.as_ref().is_some_and(|r| r.1 == full)) || taken(&g, &name) {
            return Some(conflict("conflict", "There is already a project for that repo"));
        }
        let id = g.insert_project(&profile, &name);
        g.projects.get_mut(&id).unwrap().repo = Some((source, full.clone()));
        start_download(&mut g, st, &id, full == "ada/kite-drawings");
        let view = g.project_view(&id);
        return Some((StatusCode::CREATED, Json(json!({ "project": view }))).into_response());
    }
    let chat = body.get("fromChat").and_then(Value::as_str)?.to_owned();
    if name.is_empty() || name.chars().count() > 60 {
        return Some(bad("A project needs a name of 1 to 60 characters"));
    }
    match g.sessions.get(&chat) {
        None => return Some((StatusCode::NOT_FOUND, Json(json!({"error":"not_found","message":"No such chat"}))).into_response()),
        Some(s) if s.project.is_some() => return Some(conflict("conflict", "This chat is already in a project")),
        Some(s) if s.status != "idle" => return Some(conflict("busy", "The chat is still working")),
        _ => {}
    }
    if taken(&g, &name) {
        return Some(conflict("conflict", "There is already a project with that name"));
    }
    let id = g.insert_project(&profile, &name);
    g.projects.get_mut(&id).unwrap().agents = Some(text(body, "agentsMd").to_owned());
    if let Some(s) = g.sessions.get_mut(&chat) {
        s.project = Some(id.clone());
    }
    g.project_changed(&id);
    let view = g.chat_view(&chat);
    g.push_all(json!({"v":1,"type":"chats.changed","reason":"updated","chat":view}));
    let mut out = json!({"project": g.project_view(&id), "chat": view});
    // The pretend GitHub makes no repos: the project is there all the same.
    if body.get("createRepo") == Some(&json!(true)) {
        out["repoError"] = json!("GitHub did not take the new repo");
    }
    if body.get("copyFiles") == Some(&json!(true)) {
        out["filesCopied"] = json!({"count": 3, "skipped": [".env"]});
    }
    Some((StatusCode::CREATED, Json(out)).into_response())
}

fn start_download(g: &mut Inner, st: &Shared, id: &str, fails: bool) {
    let ms = g.chunk_ms * 10;
    if let Some(p) = g.projects.get_mut(id) {
        (p.state, p.detail, p.clone) = ("cloning".into(), None, Some(json!({"status": "cloning", "percent": 0})));
    }
    g.project_changed(id);
    let (st, id) = (st.clone(), id.to_owned());
    tokio::spawn(async move {
        for percent in [20, 45, 70, 90] {
            tokio::time::sleep(Duration::from_millis(ms)).await;
            let mut g = st.lock().unwrap();
            let Some(p) = g.projects.get_mut(&id) else { return };
            if fails && percent == 70 {
                (p.state, p.detail) = ("needs_you".into(), Some("clone_failed".into()));
                p.clone = Some(json!({"status": "failed", "percent": 45, "message": "The connection to GitHub was lost."}));
                g.project_changed(&id);
                return;
            }
            p.clone = Some(json!({"status": "cloning", "stage": "receiving", "percent": percent}));
            g.project_changed(&id);
        }
        tokio::time::sleep(Duration::from_millis(ms)).await;
        let mut g = st.lock().unwrap();
        let Some(p) = g.projects.get_mut(&id) else { return };
        (p.state, p.clone) = ("idle".into(), None);
        p.agents = Some(format!("# {}\n\nFrom the repo.\n", p.name));
        g.project_changed(&id);
    });
}

pub(crate) async fn retry(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    match g.projects.get(&id).map(|p| p.clone.as_ref().map(|c| c["status"] == "failed")) {
        None => return not_found(),
        Some(None) => return conflict("conflict", "The project is already downloaded"),
        Some(Some(false)) => return conflict("busy", "It is still downloading"),
        Some(Some(true)) => {}
    }
    start_download(&mut g, &st, &id, false);
    (StatusCode::ACCEPTED, Json(json!({ "project": g.project_view(&id) }))).into_response()
}

pub(crate) async fn remove(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    match g.projects.get(&id) {
        None => return not_found(),
        Some(p) if p.clone.as_ref().is_some_and(|c| c["status"] == "failed") => {}
        Some(_) => return conflict("conflict", "Only a project whose download never finished can be removed. Archive it instead."),
    }
    g.projects.remove(&id);
    g.project_order.retain(|p| *p != id);
    g.push_all(json!({"v":1,"type":"projects.changed","change":"removed","projectId":id,"project":null}));
    Json(json!({"ok": true, "removed": id})).into_response()
}

pub(crate) async fn project_draft(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let (ms, title) = {
        let mut g = st.lock().unwrap();
        let Some(s) = g.sessions.get(&id) else { return not_found() };
        let title = if s.title.is_empty() { "New project".to_owned() } else { s.title.clone() };
        // The first look at this chat fails: the person can go on without, or try again.
        if title == "Sourdough timings" && !g.draft_failed {
            g.draft_failed = true;
            return (StatusCode::BAD_GATEWAY, Json(json!({"error":"upstream_failed","message":"No model answered."}))).into_response();
        }
        (g.chunk_ms * 15, title)
    };
    tokio::time::sleep(Duration::from_millis(ms)).await;
    let slug = title.to_lowercase().replace(' ', "-");
    Json(json!({
        "name": title, "slug": slug, "folderLabel": format!("Personal / {slug}"), "drafted": "model",
        "agentsMd": format!("# {title}\n\nWhat this chat worked out, as a project.\n\n## How to work here\n\n- Weigh in grams\n- Keep the times in one table\n\n## Checks\n\n```sh\nmake check\n```\n"),
        "files": {"count": 3, "paths": ["timer/index.html", "timer/app.js", "timer/style.css"], "truncated": false, "folder": "timer", "skipped": [".env"], "complete": false}
    }))
    .into_response()
}

pub(crate) async fn agents(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    if !g.projects.contains_key(&id) {
        return not_found();
    }
    Json(g.agents_view(&id)).into_response()
}

pub(crate) async fn save_agents(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>, Json(body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    if !g.projects.contains_key(&id) {
        return not_found();
    }
    let now = g.agents_view(&id);
    let Some(base) = body.get("baseVersion").and_then(Value::as_str) else { return bad("baseVersion is missing") };
    if now["version"] != base {
        return (StatusCode::CONFLICT, Json(json!({"error": "conflict", "message": "AGENTS.md was changed since you opened it.", "current": now}))).into_response();
    }
    g.write_agents(&id, text(&body, "text").to_owned());
    Json(g.agents_view(&id)).into_response()
}

pub(crate) async fn agents_draft(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let ms = st.lock().unwrap().chunk_ms * 15;
    tokio::time::sleep(Duration::from_millis(ms)).await;
    let g = st.lock().unwrap();
    let Some(p) = g.projects.get(&id) else { return not_found() };
    Json(json!({"agentsMd": format!("# {}\n\nWritten from what is in the project.\n", p.name), "drafted": "model", "exists": p.agents.is_some(), "version": g.agents_view(&id)["version"]})).into_response()
}

pub(crate) async fn make_repo(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    let Some(p) = g.projects.get_mut(&id) else { return not_found() };
    if p.repo.is_some() {
        return conflict("conflict", "The project already has a repo");
    }
    p.repo = Some(("github".into(), format!("ada/{}", p.name.to_lowercase().replace(' ', "-"))));
    g.project_changed(&id);
    Json(json!({ "project": g.project_view(&id) })).into_response()
}

/// The model of a project, from a PATCH. `Some`: the refusal.
pub(crate) fn set_model(p: &mut Proj, wanted: &Value) -> Option<Response> {
    if wanted.is_null() {
        p.model = None;
        return None;
    }
    let id = text(wanted, "modelId");
    match MODELS.iter().find(|m| m.0 == id && m.4) {
        Some(m) => p.model = Some(m.0.to_owned()),
        None => return Some(conflict("model_not_allowed", "That model is off for this profile")),
    }
    None
}
