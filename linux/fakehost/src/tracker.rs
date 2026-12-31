//! Invented Tracker boards for the pretend server: one task in each of the five columns, a
//! blocked task, a task in review whose checks passed and one whose checks failed, and four
//! agents. Nothing here runs; the board is read-only, as the desktop shows it.

use axum::extract::{Path, State};
use axum::http::HeaderMap;
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde_json::{json, Value};

use crate::projects::not_found;

use crate::{refuse, AppState};

fn task(
    id: &str,
    project: &str,
    title: &str,
    detail: &str,
    column: &str,
    blocked: bool,
    blocked_reason: Option<&str>,
    assignee: Option<&str>,
    chat_id: Option<&str>,
    model: Option<&str>,
    checks: &str,
    reviewer: Option<&str>,
    at: i64,
) -> Value {
    json!({
        "id": id, "projectId": project, "title": title, "detail": detail, "column": column,
        "blocked": blocked, "blockedReason": blocked_reason, "assignee": assignee, "chatId": chat_id,
        "model": model, "checks": checks, "reviewer": reviewer,
        "createdAt": at - 86_400_000, "startedAt": if column == "backlog" { Value::Null } else { json!(at - 3_600_000) },
        "updatedAt": at, "finishedAt": if column == "done" { json!(at) } else { Value::Null },
        "history": [
            {"at": at - 86_400_000, "actor": "you", "text": "Made the task"},
            {"at": at - 3_600_000, "actor": "agent", "text": "Picked it up"}
        ]
    })
}

pub(crate) async fn read(State((st, _)): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let g = st.lock().unwrap();
    if !g.projects.contains_key(&id) {
        return not_found();
    }
    let at = g.clock;
    let tasks = vec![
        task("task-backlog", &id, "Write the release notes draft", "Short notes for the next release, in plain words.", "backlog", false, None, None, None, None, "not_run", None, at),
        task("task-ready", &id, "Add a search box to the list", "Type two letters and the list narrows, as the side list already does.", "ready", false, None, Some("ana"), None, Some("sonnet"), "not_run", None, at),
        task(
            "task-blocked",
            &id,
            "Fix the flaky download test",
            "The download test fails one run in ten; it waits on a newer test server.",
            "in_progress",
            true,
            Some("Waiting on the newer test server"),
            Some("bo"),
            None,
            Some("opus"),
            "running",
            None,
            at,
        ),
        task("task-review-passed", &id, "Rename the project folder label", "The label shows the folder as the person sees it, not its path.", "review", false, None, Some("ana"), Some("chat-1"), Some("sonnet"), "passed", Some("bo"), at),
        task("task-review-failed", &id, "Tighten the chat list spacing", "The rows sit too close when a chat is working.", "review", false, None, Some("bo"), None, Some("haiku"), "failed", Some("ana"), at),
        task("task-done", &id, "Ship the first test build", "Made, signed and offered in Settings.", "done", false, None, Some("ana"), None, Some("sonnet"), "passed", Some("bo"), at),
    ];
    let agents = vec![
        json!({"id": "agent-1", "name": "Worker", "state": "running", "task": "task-blocked", "step": "Running the download test", "elapsedMs": 240000}),
        json!({"id": "agent-2", "name": "Reviewer", "state": "running", "task": "task-review-passed", "step": "Reading the diff", "elapsedMs": 90000}),
        json!({"id": "agent-3", "name": "Helper", "state": "queued", "task": "task-ready", "step": "", "elapsedMs": 0}),
        json!({"id": "agent-4", "name": "Finisher", "state": "done", "task": "task-done", "step": "Shipped", "elapsedMs": 600000}),
    ];
    Json(json!({"tracker": {"projectId": id, "rev": 3, "updatedAt": at, "tasks": tasks, "agents": agents}})).into_response()
}
