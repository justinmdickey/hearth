//! The cards on the projects' pages of the pretend server, each project with its own line of
//! revisions (docs/backend/PROTOCOL.md, "Cards on a project's page").

use axum::extract::{Path, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde_json::{json, Value};

use crate::{refuse, AppState, Inner};

fn shown(g: &Inner, project: &str) -> Value {
    g.widgets.on_page(g.pages.now(project), g.projects.get(project).is_some_and(|p| p.archived))
}

fn answer(g: &Inner, project: &str) -> Value {
    json!({"profile": g.projects[project].profile, "projectId": project, "rev": g.pages.rev(project), "page": shown(g, project)})
}

pub(crate) fn tell(g: &Inner, project: &str) {
    let mut frame = answer(g, project);
    frame["v"] = json!(1);
    frame["type"] = json!("page.changed");
    g.push_all(frame);
}

/// The page of the pretend agent: `lay out this page`, in a chat of the project.
pub(crate) fn set(g: &mut Inner, project: &str) -> (i64, i64) {
    let live = |id: &str, title: &str, live: &str| json!({"type": "card", "id": id, "title": title, "ui": {"type": "text", "text": "This card shows live values."}, "live": live});
    let plan = json!({"type": "card", "id": "plan", "title": "Plan", "ui": {"type": "text", "text": "Row gaps first, then the paths."}});
    let made = g.pages.add(project, json!({"v": 1, "cards": [live("checks", "Checks", "wgt_old"), plan, live("disk", "Disk", "wgt_disk")]}));
    tell(g, project);
    made
}

fn no(g: &Inner, project: &str) -> Option<Response> {
    let what = if g.widgets.feature().is_null() {
        "feature"
    } else if !g.projects.contains_key(project) {
        "project"
    } else {
        return None;
    };
    Some((StatusCode::NOT_FOUND, Json(json!({"error": "not_found", "message": "no such page", "what": what}))).into_response())
}

pub(crate) async fn read(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    if let Some(r) = no(&g, &id) {
        return r;
    }
    let mut all = answer(&g, &id);
    all["revs"] = json!([]);
    Json(all).into_response()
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
    g.widgets.looks += 1;
    Json(json!({"ok": true, "forMs": 120_000})).into_response()
}

fn go(g: &mut Inner, id: &str, rev: i64) -> Response {
    if let Some(r) = no(g, id) {
        return r;
    }
    let conflict = |message: &str| (StatusCode::CONFLICT, Json(json!({"error": "conflict", "message": message}))).into_response();
    if g.projects[id].archived {
        return conflict("This project is archived.");
    }
    if rev != 0 && g.pages.doc(id, rev).is_null() {
        return conflict("That page is no longer kept.");
    }
    let was = g.pages.rev(id);
    g.pages.turn(id, rev);
    tell(g, id);
    let mut all = answer(g, id);
    all["previous"] = json!(was);
    Json(all).into_response()
}

pub(crate) async fn restore(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>, Json(b): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    go(&mut st.lock().unwrap(), &id, b["rev"].as_i64().unwrap_or(-1))
}

pub(crate) async fn reset(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    go(&mut st.lock().unwrap(), &id, 0)
}
