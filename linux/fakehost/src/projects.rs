//! Invented projects for the pretend server: the list, a project's page, its changes, checks
//! and Ship, with the same refusals the real server gives. Nothing here touches a file or
//! runs a command; the "steps" only wait.

use std::collections::HashMap;
use std::time::Duration;

use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde_json::{json, Value};

use crate::{refuse, AppState, Inner, Shared};

/// One invented project.
#[derive(Default)]
pub(crate) struct Proj {
    pub profile: String,
    pub name: String,
    pub state: String,
    pub detail: Option<String>,
    pub since: i64,
    pub worked: Option<i64>,
    pub created: i64,
    pub updated: i64,
    pub archived: bool,
    pub clone: Option<Value>,
    /// path, status, additions, deletions, binary, old path.
    pub files: Vec<(String, String, i64, i64, bool, Option<String>)>,
    pub checks: Value,
    /// The next run of the checks fails.
    pub checks_fail: bool,
    pub shipped: Option<(String, i64)>,
    pub ship: Option<Value>,
    /// The plan that may be run once, the count of file changes it was made from, its version.
    pub plan: Option<(String, u64, String)>,
    /// Counts up whenever the files change.
    pub tree: u64,
    pub plans: u64,
    /// AGENTS.md gives no exact steps for shipping.
    pub no_plan: bool,
    /// Its text, and how often it was written.
    pub agents: Option<String>,
    pub agents_rev: u64,
    /// source, full name.
    pub repo: Option<(String, String)>,
    pub model: Option<String>,
    pub auto_ship: bool,
    /// The version of the release files the person said yes to.
    pub approved: Option<String>,
    /// The version they have now, and what changed since that yes.
    pub release_rev: u64,
    pub release_changed: Vec<String>,
}

impl Proj {
    fn release_version(&self) -> String {
        format!("r{}", self.release_rev)
    }
}

impl Inner {
    /// A release file changes, as a run of a chat or a push from elsewhere would change it.
    pub(crate) fn change_release_file(&mut self, id: &str, name: &str) {
        if let Some(p) = self.projects.get_mut(id) {
            p.release_rev += 1;
            p.release_changed.push(name.to_owned());
        }
        self.project_changed(id);
    }

    pub(crate) fn project_view(&self, id: &str) -> Value {
        let p = &self.projects[id];
        let (add, del) = p.files.iter().fold((0, 0), |(a, d), f| (a + f.2, d + f.3));
        let mut v = json!({
            "id": id, "profile": p.profile, "name": p.name, "folderLabel": format!("{} / {}", if p.profile == "work" { "Work" } else { "Personal" }, p.name.to_lowercase().replace(' ', "-")),
            "archived": p.archived, "createdAt": p.created, "updatedAt": p.updated,
            "state": p.state, "stateSince": p.since, "stateDetail": p.detail, "lastWorkedAt": p.worked,
            "chatCount": self.order.iter().filter(|c| self.sessions[*c].project.as_deref() == Some(id)).count(),
            // Checks that ran on other files are not passed checks.
            "checks": {"status": if p.checks["stale"] == true { &Value::Null } else { &p.checks["status"] }, "source": p.checks["source"], "summary": p.checks["summary"]},
            "ship": p.ship.as_ref().map(|s| json!({"id": s["id"], "status": s["status"], "version": s["version"], "startedAt": s["startedAt"], "finishedAt": s["finishedAt"]})),
        });
        if p.state != "cloning" {
            v["changes"] = json!({"files": p.files.len(), "additions": add, "deletions": del});
        }
        let agents = self.agents_view(id);
        v["agents"] = json!({"exists": agents["exists"], "version": agents["version"], "lines": agents["lines"]});
        v["model"] = p.model.as_deref().map(crate::model_json).unwrap_or(Value::Null);
        v["repo"] = p.repo.as_ref().map(|(source, full)| json!({"source": source, "fullName": full, "private": true, "url": null, "defaultBranch": "main"})).unwrap_or(Value::Null);
        if !self.old_ship {
            v["autoShip"] = json!(p.auto_ship);
            v["autoShipPaused"] = json!(p.auto_ship && p.approved != Some(p.release_version()));
            v["releaseFiles"] = json!({"version": p.release_version(), "changed": if p.auto_ship { p.release_changed.as_slice() } else { &[] }});
        }
        if let Some(c) = &p.clone {
            v["clone"] = c.clone();
        }
        if let Some((version, at)) = &p.shipped {
            v["lastShipped"] = json!({"version": version, "at": at});
        }
        v
    }

    /// Tells every connection that a project changed.
    pub(crate) fn project_changed(&mut self, id: &str) {
        let ts = self.tick();
        let Some(p) = self.projects.get_mut(id) else { return };
        p.updated = p.updated.max(ts);
        let view = self.project_view(id);
        self.push_all(json!({"v":1,"type":"projects.changed","change":"updated","projectId":id,"profile":view["profile"],"project":view}));
    }

    /// A file of the project changes, as a run of one of its chats would change it: checks
    /// that ran before no longer count, and a plan made before is out of date.
    pub(crate) fn touch_project(&mut self, id: &str) {
        let ts = self.tick();
        if let Some(p) = self.projects.get_mut(id) {
            p.tree += 1;
            p.files.push((format!("notes/later-{}.md", p.tree), "untracked".to_owned(), 3, 0, false, None));
            p.checks["stale"] = json!(true);
            p.worked = Some(ts);
            if p.state == "ready_to_ship" {
                p.state = "idle".to_owned();
            }
        }
        self.project_changed(id);
    }

    fn ship_changed(&self, id: &str) {
        if let Some((ship, profile)) = self.projects.get(id).and_then(|p| Some((p.ship.clone()?, &p.profile))) {
            self.push_all(json!({"v":1,"type":"projects.ship","projectId":id,"profile":profile,"ship":ship}));
        }
    }
}

const DIFF_APP: &str = "diff --git a/src/list.rs b/src/list.rs\nindex 3f1..9ac 100644\n--- a/src/list.rs\n+++ b/src/list.rs\n@@ -4,6 +4,9 @@ pub struct Item {\n     pub name: String,\n     pub amount: f32,\n-    pub unit: String,\n+    pub unit: Unit,\n+    /// Bought already; drawn struck through.\n+    pub done: bool,\n+    pub aisle: Option<String>,\n }\n \n@@ -31,4 +34,7 @@ impl List {\n     pub fn add(&mut self, item: Item) {\n-        self.items.push(item);\n+        match self.items.iter_mut().find(|i| i.name == item.name) {\n+            Some(had) => had.amount += item.amount,\n+            None => self.items.push(item),\n+        }\n     }\n";

pub(crate) fn seed(g: &mut Inner) {
    let t = g.clock;
    let day = 86_400_000;
    let checks = |status: &str, source: &str, summary: Option<&str>, command: Option<&str>, accepted: Option<bool>| json!({"status": status, "source": source, "summary": summary, "command": command, "accepted": accepted, "stale": false, "failures": [], "output": ""});
    let file = |path: &str, status: &str, a: i64, d: i64| (path.to_owned(), status.to_owned(), a, d, false, None::<String>);
    let add = |g: &mut Inner, id: &str, p: Proj| {
        g.projects.insert(id.to_owned(), Proj { created: t - 30 * day, updated: p.worked.unwrap_or(t - 30 * day), since: t - 120_000, ..p });
        g.project_order.push(id.to_owned());
    };
    add(
        g,
        "proj-recipes",
        Proj {
            profile: "personal".into(),
            name: "Recipe box".into(),
            state: "ready_to_ship".into(),
            worked: Some(t - 3_600_000),
            files: vec![
                file("src/list.rs", "modified", 9, 2),
                file("src/units.rs", "added", 34, 0),
                file("README.md", "modified", 5, 10),
                ("assets/icon.png".into(), "modified".into(), 0, 0, true, None),
                ("src/pantry.rs".into(), "renamed".into(), 2, 2, false, Some("src/store.rs".into())),
            ],
            checks: {
                let mut c = checks("passed", "command", Some("41 passed"), Some("cargo test"), Some(true));
                c["testBuild"] = json!({"status": "unknown", "source": "command", "command": "make test-build", "accepted": false});
                c
            },
            agents: Some("# Recipe box\n\nA list of recipes with a servings switch.\n\n## How to work here\n\n- Amounts are in grams\n- Every recipe has a test\n\n## Checks\n\n```sh\ncargo test\n```\n".into()),
            shipped: Some(("1.1.0".into(), t - 12 * day)),
            ..Proj::default()
        },
    );
    add(
        g,
        "proj-garden",
        Proj {
            profile: "personal".into(),
            name: "Garden planner".into(),
            state: "needs_you".into(),
            detail: Some("checks_failed".into()),
            worked: Some(t - 2 * 3_600_000),
            files: vec![file("beds/layout.py", "modified", 21, 4), file("tests/test_layout.py", "modified", 12, 1)],
            checks: {
                let mut c = checks("failed", "command", Some("2 of 18 failed"), Some("pytest -q"), Some(true));
                c["failures"] = json!(["test_layout.py: a bed may not overlap a path", "test_layout.py: rows keep 30 cm apart"]);
                c["output"] = json!("FAILED tests/test_layout.py::test_no_overlap\nFAILED tests/test_layout.py::test_row_gap\n2 failed, 16 passed in 0.84s");
                c
            },
            checks_fail: true,
            ..Proj::default()
        },
    );
    add(
        g,
        "proj-site",
        Proj {
            profile: "personal".into(),
            name: "Club site".into(),
            state: "working".into(),
            worked: Some(t - 60_000),
            files: vec![file("pages/events.md", "modified", 6, 1), file("pages/old-news.md", "deleted", 0, 60), file("data/members.json", "modified", 1200, 300)],
            checks: checks("unknown", "command", None, Some("npm test"), Some(true)),
            ..Proj::default()
        },
    );
    add(
        g,
        "proj-notes",
        Proj {
            profile: "personal".into(),
            name: "Trail notes".into(),
            state: "idle".into(),
            worked: Some(t - 2 * day),
            files: vec![file("notes/ridge.md", "untracked", 18, 0)],
            checks: checks("unknown", "command", None, Some("make test"), Some(false)),
            ..Proj::default()
        },
    );
    add(
        g,
        "proj-guide",
        Proj {
            profile: "personal".into(),
            name: "Field guide".into(),
            state: "ready_to_ship".into(),
            worked: Some(t - 4 * day),
            files: vec![file("birds/wren.md", "added", 22, 0), file("index.md", "modified", 1, 0)],
            checks: checks("passed", "command", Some("9 passed"), Some("make check"), Some(true)),
            no_plan: true,
            ..Proj::default()
        },
    );
    add(
        g,
        "proj-atlas",
        Proj {
            profile: "personal".into(),
            name: "Star atlas".into(),
            state: "cloning".into(),
            repo: Some(("forgejo".into(), "ada/star-atlas".into())),
            clone: Some(json!({"status": "cloning", "percent": 40})),
            checks: checks("unknown", "none", None, None, None),
            ..Proj::default()
        },
    );
    add(
        g,
        "proj-budget",
        Proj {
            profile: "personal".into(),
            name: "Budget sheets".into(),
            state: "idle".into(),
            worked: Some(t - 20 * day),
            checks: checks("passed", "command", Some("12 passed"), Some("make check"), Some(true)),
            shipped: Some(("2.0.0".into(), t - 19 * day)),
            ..Proj::default()
        },
    );
    add(
        g,
        "proj-kite",
        Proj {
            profile: "personal".into(),
            name: "Kite plans".into(),
            state: "idle".into(),
            checks: {
                let mut c = checks("unknown", "none", None, None, None);
                c["reason"] = json!("not_set_up");
                c
            },
            ..Proj::default()
        },
    );
    add(g, "proj-rota", Proj { profile: "work".into(), name: "Rota".into(), state: "idle".into(), worked: Some(t - day), checks: checks("unknown", "none", None, None, None), ..Proj::default() });
}

pub(crate) fn not_found() -> Response {
    (StatusCode::NOT_FOUND, Json(json!({"error":"not_found","message":"No such project"}))).into_response()
}

pub(crate) fn conflict(code: &str, message: &str) -> Response {
    (StatusCode::CONFLICT, Json(json!({"error": code, "message": message}))).into_response()
}

pub(crate) async fn list(State((st, _)): State<AppState>, headers: HeaderMap, Query(q): Query<HashMap<String, String>>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    // Without `archived=1` only the live ones; with it, all of them.
    let all = q.get("archived").is_some_and(|a| a == "1");
    let list: Vec<Value> = g.project_order.iter().filter(|id| (all || !g.projects[*id].archived) && q.get("profile").is_none_or(|p| &g.projects[*id].profile == p)).map(|id| g.project_view(id)).collect();
    Json(json!({ "projects": list })).into_response()
}

pub(crate) async fn create(State((st, _)): State<AppState>, headers: HeaderMap, Json(body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    if let Some(r) = crate::make::create(&st, &body) {
        return r;
    }
    let mut g = st.lock().unwrap();
    let name = body.get("name").and_then(Value::as_str).unwrap_or("").trim().to_owned();
    if name.is_empty() || name.chars().count() > 60 {
        return (StatusCode::BAD_REQUEST, Json(json!({"error":"bad_request","message":"A project needs a name of 1 to 60 characters"}))).into_response();
    }
    let profile = body.get("profile").and_then(Value::as_str).unwrap_or("personal").to_owned();
    if g.projects.values().any(|p| p.profile == profile && p.name.eq_ignore_ascii_case(&name)) {
        return conflict("conflict", "There is already a project with that name");
    }
    let id = format!("proj-new-{}", g.project_order.len() + 1);
    let ts = g.tick();
    g.projects.insert(id.clone(), Proj { profile, name, state: "idle".into(), created: ts, updated: ts, since: ts, checks: json!({"status":"unknown","source":"none","stale":false,"failures":[],"output":""}), ..Proj::default() });
    g.project_order.push(id.clone());
    g.project_changed(&id);
    Json(json!({ "project": g.project_view(&id) })).into_response()
}

/// Rename, archive or restore.
/// The project's chats are plain ones again; it goes to the archive.
pub(crate) async fn to_chats(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    let Some(p) = g.projects.get_mut(&id) else { return not_found() };
    if p.state == "working" || p.state == "cloning" {
        return conflict("busy", "A chat in this project is working. Try again when it is done.");
    }
    p.archived = true;
    let mine: Vec<String> = g.order.iter().filter(|c| g.sessions[*c].project.as_deref() == Some(id.as_str())).cloned().collect();
    for c in &mine {
        g.sessions.get_mut(c).unwrap().project = None;
    }
    let chats: Vec<Value> = mine.iter().map(|c| g.chat_view(c)).collect();
    g.touch_project(&id);
    Json(json!({"project": g.project_view(&id), "chats": chats})).into_response()
}

pub(crate) async fn patch(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>, Json(body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    let Some(p) = g.projects.get(&id) else { return not_found() };
    let profile = p.profile.clone();
    if let Some(name) = body.get("name").and_then(Value::as_str).map(str::trim) {
        if name.is_empty() || name.chars().count() > 60 {
            return (StatusCode::BAD_REQUEST, Json(json!({"error":"bad_request","message":"A project needs a name of 1 to 60 characters"}))).into_response();
        }
        if g.projects.iter().any(|(other, p)| *other != id && p.profile == profile && p.name.eq_ignore_ascii_case(name)) {
            return conflict("conflict", "There is already a project with that name");
        }
        g.projects.get_mut(&id).unwrap().name = name.to_owned();
    }
    if let Some(archived) = body.get("archived").and_then(Value::as_bool) {
        let p = g.projects.get_mut(&id).unwrap();
        if archived && (p.state == "working" || p.state == "cloning") {
            return conflict("conflict", "The project is busy");
        }
        p.archived = archived;
    }
    if let Some(on) = body.get("autoShip").and_then(Value::as_bool) {
        let p = g.projects.get_mut(&id).unwrap();
        if on {
            // A yes to anything but what is there now is no yes.
            let Some(seen) = body.get("releaseFiles").and_then(Value::as_str) else {
                return (StatusCode::BAD_REQUEST, Json(json!({"error":"bad_request","message":"Say which release files you saw"}))).into_response();
            };
            if seen != p.release_version() {
                let files = json!({"version": p.release_version(), "changed": p.release_changed});
                return (StatusCode::CONFLICT, Json(json!({"error":"conflict","message":"The release files changed","releaseFiles":files}))).into_response();
            }
            p.approved = Some(seen.to_owned());
            p.release_changed.clear();
        }
        p.auto_ship = on;
    }
    if let Some(wanted) = body.get("model") {
        if let Some(refused) = crate::make::set_model(g.projects.get_mut(&id).unwrap(), wanted) {
            return refused;
        }
    }
    g.project_changed(&id);
    Json(json!({ "project": g.project_view(&id) })).into_response()
}

pub(crate) async fn page(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    if !g.projects.contains_key(&id) {
        return not_found();
    }
    let mut chats: Vec<&String> = g.order.iter().filter(|c| g.sessions[*c].project.as_deref() == Some(id.as_str())).collect();
    chats.sort_by_key(|c| std::cmp::Reverse(g.sessions[*c].updated));
    let chats: Vec<Value> = chats.into_iter().map(|c| g.chat_view(c)).collect();
    Json(json!({"project": g.project_view(&id), "chats": chats, "git": {"isRepo": true, "branch": "main"}})).into_response()
}

pub(crate) async fn changes(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    let Some(p) = g.projects.get(&id) else { return not_found() };
    if p.state == "cloning" {
        return conflict("conflict", "The project is still downloading");
    }
    let files: Vec<Value> = p.files.iter().map(|(path, status, a, d, binary, old)| json!({"path": path, "status": status, "additions": a, "deletions": d, "binary": binary, "oldPath": old})).collect();
    let (a, d) = p.files.iter().fold((0, 0), |(a, d), f| (a + f.2, d + f.3));
    Json(json!({"isRepo": true, "branch": "main", "files": files, "totals": {"files": files.len(), "additions": a, "deletions": d}, "truncated": false, "at": g.clock,
        "base": {"kind": "default-branch", "ref": "main", "commit": "0a1b2c3"},
        "worktrees": if id == "proj-recipes" { json!([{"path": ".", "current": true}, {"path": "../recipe-box-scale", "current": false}]) } else { json!([]) }}))
    .into_response()
}

pub(crate) async fn diff(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>, Query(q): Query<HashMap<String, String>>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    let Some(p) = g.projects.get(&id) else { return not_found() };
    let path = q.get("path").cloned().unwrap_or_default();
    let Some(f) = p.files.iter().find(|f| f.0 == path) else {
        return (StatusCode::NOT_FOUND, Json(json!({"error":"not_found","message":"That file has no changes"}))).into_response();
    };
    let text = if f.4 {
        String::new()
    } else if path == "src/list.rs" {
        DIFF_APP.to_owned()
    } else {
        let mut d = format!("--- a/{path}\n+++ b/{path}\n@@ -1,{} +1,{} @@\n", f.3 + 1, f.2 + 1);
        (0..f.3).for_each(|i| d.push_str(&format!("-old line {}\n", i + 1)));
        (0..f.2).for_each(|i| d.push_str(&format!("+new line {}\n", i + 1)));
        if f.1 != "deleted" {
            d.push_str(" the line after\n");
        }
        d
    };
    Json(json!({"path": path, "status": f.1, "binary": f.4, "truncated": false, "diff": text})).into_response()
}

pub(crate) async fn checks(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    match g.projects.get(&id) {
        Some(p) => Json(p.checks.clone()).into_response(),
        None => not_found(),
    }
}

pub(crate) async fn checks_accept(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>, Json(body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    let Some(p) = g.projects.get_mut(&id) else { return not_found() };
    match body.get("kind").and_then(Value::as_str) {
        Some("checks") => {}
        Some("testBuild") if p.checks["testBuild"]["command"].is_string() => {
            if body.get("command") != p.checks["testBuild"].get("command") {
                return conflict("conflict", "The command changed. Read it again.");
            }
            p.checks["testBuild"]["accepted"] = json!(true);
            p.checks["testBuild"]["status"] = json!("ready");
            p.checks["testBuild"]["version"] = json!("1.1.1-test");
            p.checks["testBuild"]["installUrl"] = json!("https://example.org/recipe-box-test.apk");
            let out = p.checks.clone();
            g.project_changed(&id);
            return Json(out).into_response();
        }
        _ => return (StatusCode::BAD_REQUEST, Json(json!({"error":"bad_request","message":"kind is checks or testBuild"}))).into_response(),
    }
    // Only exactly the text that was shown can be accepted.
    if body.get("command").and_then(Value::as_str) != p.checks["command"].as_str() || p.checks["command"].is_null() {
        return conflict("conflict", "The check command changed. Read it again.");
    }
    p.checks["accepted"] = json!(true);
    let out = p.checks.clone();
    g.project_changed(&id);
    Json(out).into_response()
}

pub(crate) async fn checks_run(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let (ms, started) = {
        let mut g = st.lock().unwrap();
        let chunk = g.chunk_ms;
        let Some(p) = g.projects.get_mut(&id) else { return not_found() };
        if p.checks["command"].is_null() {
            return conflict("conflict", "This project has no checks set up");
        }
        if p.checks["accepted"] == json!(false) {
            return conflict("not_accepted", "Accept the check command first");
        }
        if p.checks["status"] == "running" {
            return conflict("busy", "The checks are already running");
        }
        p.checks["status"] = json!("running");
        p.checks["summary"] = Value::Null;
        p.checks["stale"] = json!(false);
        let started = p.checks.clone();
        g.checks_runs.push(id.clone());
        g.project_changed(&id);
        (chunk * 40, started)
    };
    let st2 = st.clone();
    tokio::spawn(async move {
        tokio::time::sleep(Duration::from_millis(ms)).await;
        let mut g = st2.lock().unwrap();
        let Some(p) = g.projects.get_mut(&id) else { return };
        let failed = p.checks_fail;
        p.checks["status"] = json!(if failed { "failed" } else { "passed" });
        p.checks["summary"] = json!(if failed { "2 of 18 failed" } else { "18 passed" });
        if !failed {
            p.checks["failures"] = json!([]);
            p.checks["output"] = json!("18 passed in 0.80s");
        }
        if p.state != "working" && p.state != "cloning" {
            (p.state, p.detail) = match (failed, p.files.is_empty()) {
                (true, _) => ("needs_you".to_owned(), Some("checks_failed".to_owned())),
                (false, false) => ("ready_to_ship".to_owned(), None),
                (false, true) => ("idle".to_owned(), None),
            };
        }
        g.project_changed(&id);
    });
    (StatusCode::ACCEPTED, Json(started)).into_response()
}

fn steps_for(p: &Proj, version: &str) -> Vec<Value> {
    let files: Vec<&str> = p.files.iter().map(|f| f.0.as_str()).collect();
    vec![
        json!({"n": 1, "title": "Save the changes", "kind": "command", "command": format!("git commit -m \"Version {version}\""), "files": files}),
        json!({"n": 2, "title": format!("Tag version {version}"), "kind": "command", "command": format!("git tag v{version}")}),
        json!({"n": 3, "title": "Send it to the server it came from", "kind": "command", "command": "git push --follow-tags"}),
        json!({"n": 4, "title": "Watch the release build", "kind": "wait"}),
    ]
}

/// The same steps as a run has them: without what they do, with what came out.
fn running_steps(p: &Proj, version: &str) -> Vec<Value> {
    steps_for(p, version).iter().map(|s| json!({"n": s["n"], "title": s["title"], "kind": s["kind"], "status": "pending", "startedAt": null, "finishedAt": null, "output": ""})).collect()
}

fn next_version(last: &str) -> String {
    let mut parts: Vec<u64> = last.split('.').filter_map(|p| p.parse().ok()).collect();
    if parts.len() != 3 {
        return "1.0.0".to_owned();
    }
    parts[2] += 1;
    format!("{}.{}.{}", parts[0], parts[1], parts[2])
}

pub(crate) async fn ship_plan(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>, Json(body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    let clock = g.clock;
    let Some(p) = g.projects.get_mut(&id) else { return not_found() };
    if p.no_plan {
        return conflict("no_plan", "AGENTS.md has no “Ship” section with exact commands.");
    }
    let asked = body.get("version").and_then(Value::as_str).map(str::to_owned);
    let version = asked.or_else(|| p.shipped.as_ref().map(|s| next_version(&s.0)));
    let mut blockers = Vec::new();
    if version.is_none() {
        blockers.push(json!({"code": "version_needed", "message": "This project has never shipped, so it needs a version"}));
    }
    if p.files.is_empty() {
        blockers.push(json!({"code": "no_changes", "message": "There is nothing to ship"}));
    }
    if p.checks["status"] != "passed" || p.checks["stale"] == true {
        blockers.push(json!({"code": "checks", "message": "The checks have not passed on these files"}));
    }
    if p.ship.as_ref().is_some_and(|s| s["status"] == "running") {
        blockers.push(json!({"code": "running", "message": "A ship is already running"}));
    }
    p.plans += 1;
    let plan_id = format!("plan-{id}-{}", p.plans);
    p.plan = Some((plan_id.clone(), p.tree, version.clone().unwrap_or_default()));
    let steps = version.as_deref().map(|v| steps_for(p, v)).unwrap_or_default();
    Json(json!({"planId": plan_id, "canShip": blockers.is_empty(), "blockers": blockers, "version": version, "versionSource": "last", "steps": steps, "warnings": [], "alreadyDone": [], "createdAt": clock, "expiresAt": clock + 900_000}))
        .into_response()
}

pub(crate) async fn ship_run(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>, Json(body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let (ship, ms) = {
        let mut g = st.lock().unwrap();
        let (chunk, ts) = (g.chunk_ms, g.tick());
        let Some(p) = g.projects.get_mut(&id) else { return not_found() };
        // A plan is used once, and only on the files it was made from.
        let Some((plan, tree, version)) = p.plan.take() else { return conflict("plan_expired", "That plan is no longer there") };
        if body.get("planId").and_then(Value::as_str) != Some(plan.as_str()) {
            return conflict("plan_expired", "That plan is no longer there");
        }
        if tree != p.tree {
            return conflict("tree_changed", "Files changed after the plan was made");
        }
        if p.checks["status"] != "passed" || p.checks["stale"] == true {
            return conflict("checks_failed", "The checks no longer pass");
        }
        if version.is_empty() {
            return conflict("version_needed", "This project needs a version first");
        }
        let ship = json!({"id": format!("ship-{plan}"), "version": version, "status": "running", "startedAt": ts, "finishedAt": null, "stopRequested": false, "steps": running_steps(p, &version)});
        p.ship = Some(ship.clone());
        p.state = "working".into();
        p.detail = None;
        p.since = ts;
        g.project_changed(&id);
        (ship, chunk * 30)
    };
    tokio::spawn(run_ship(st.clone(), id, ms));
    Json(json!({ "ship": ship })).into_response()
}

async fn run_ship(st: Shared, id: String, ms: u64) {
    for i in 0..4 {
        {
            let mut g = st.lock().unwrap();
            let ts = g.tick();
            let Some(p) = g.projects.get_mut(&id) else { return };
            let Some(ship) = p.ship.as_mut() else { return };
            if ship["stopRequested"] == true {
                ship["status"] = json!("stopped");
                ship["finishedAt"] = json!(ts);
                (i..4).for_each(|n| ship["steps"][n]["status"] = json!("skipped"));
                p.state = "needs_you".into();
                p.detail = Some("ship_stopped".into());
                g.ship_changed(&id);
                g.project_changed(&id);
                return;
            }
            ship["steps"][i]["status"] = json!("running");
            g.ship_changed(&id);
        }
        tokio::time::sleep(Duration::from_millis(ms)).await;
        let mut g = st.lock().unwrap();
        let Some(ship) = g.projects.get_mut(&id).and_then(|p| p.ship.as_mut()) else { return };
        ship["steps"][i]["status"] = json!("done");
        ship["steps"][i]["output"] = json!(if i == 3 { "The release build ended well." } else { "ok" });
        g.ship_changed(&id);
    }
    let mut g = st.lock().unwrap();
    let ts = g.tick();
    let Some(p) = g.projects.get_mut(&id) else { return };
    if let Some(ship) = p.ship.as_mut() {
        ship["status"] = json!("done");
        ship["finishedAt"] = json!(ts);
        p.shipped = Some((ship["version"].as_str().unwrap_or("").to_owned(), ts));
    }
    p.files.clear();
    p.tree += 1;
    p.state = "idle".into();
    p.worked = Some(ts);
    g.ship_changed(&id);
    g.project_changed(&id);
}

pub(crate) async fn ship_stop(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    let Some(p) = g.projects.get_mut(&id) else { return not_found() };
    match p.ship.as_mut().filter(|s| s["status"] == "running") {
        Some(ship) => ship["stopRequested"] = json!(true),
        None => return conflict("conflict", "Nothing is shipping"),
    }
    let ship = p.ship.clone();
    g.ship_changed(&id);
    Json(json!({ "ship": ship })).into_response()
}

pub(crate) async fn ship_get(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    match g.projects.get(&id) {
        Some(p) => Json(json!({ "ship": p.ship })).into_response(),
        None => not_found(),
    }
}
