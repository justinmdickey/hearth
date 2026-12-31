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

struct Spec {
    id: &'static str,
    title: &'static str,
    detail: &'static str,
    column: &'static str,
    blocked: bool,
    blocked_reason: Option<&'static str>,
    assignee: Option<&'static str>,
    chat_id: Option<&'static str>,
    model: Option<&'static str>,
    checks: &'static str,
    reviewer: Option<&'static str>,
}

impl Spec {
    fn plain(id: &'static str, title: &'static str, detail: &'static str, column: &'static str) -> Self {
        Spec { id, title, detail, column, blocked: false, blocked_reason: None, assignee: None, chat_id: None, model: None, checks: "not_run", reviewer: None }
    }
}

fn task(spec: &Spec, project: &str, at: i64) -> Value {
    json!({
        "id": spec.id, "projectId": project, "title": spec.title, "detail": spec.detail, "column": spec.column,
        "blocked": spec.blocked, "blockedReason": spec.blocked_reason, "assignee": spec.assignee, "chatId": spec.chat_id,
        "model": spec.model, "checks": spec.checks, "reviewer": spec.reviewer,
        "createdAt": at - 86_400_000, "startedAt": if spec.column == "backlog" { Value::Null } else { json!(at - 3_600_000) },
        "updatedAt": at, "finishedAt": if spec.column == "done" { json!(at) } else { Value::Null },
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
    let mut backlog = Spec::plain("task-backlog", "Write the release notes draft", "Short notes for the next release, in plain words.", "backlog");
    let mut ready = Spec::plain("task-ready", "Add a search box to the list", "Type two letters and the list narrows, as the side list already does.", "ready");
    ready.assignee = Some("ana");
    ready.model = Some("sonnet");
    let mut blocked = Spec::plain("task-blocked", "Fix the flaky download test", "The download test fails one run in ten; it waits on a newer test server.", "in_progress");
    blocked.blocked = true;
    blocked.blocked_reason = Some("Waiting on the newer test server");
    blocked.assignee = Some("bo");
    blocked.model = Some("opus");
    blocked.checks = "running";
    let mut passed = Spec::plain("task-review-passed", "Rename the project folder label", "The label shows the folder as the person sees it, not its path.", "review");
    passed.assignee = Some("ana");
    passed.chat_id = Some("chat-1");
    passed.model = Some("sonnet");
    passed.checks = "passed";
    passed.reviewer = Some("bo");
    let mut failed = Spec::plain("task-review-failed", "Tighten the chat list spacing", "The rows sit too close when a chat is working.", "review");
    failed.assignee = Some("bo");
    failed.model = Some("haiku");
    failed.checks = "failed";
    failed.reviewer = Some("ana");
    let mut done = Spec::plain("task-done", "Ship the first test build", "Made, signed and offered in Settings.", "done");
    done.assignee = Some("ana");
    done.model = Some("sonnet");
    done.checks = "passed";
    done.reviewer = Some("bo");
    let specs = [&backlog, &ready, &blocked, &passed, &failed, &done];
    let tasks: Vec<Value> = specs.iter().map(|spec| task(spec, &id, at)).collect();
    let agents = vec![
        json!({"id": "agent-1", "name": "Worker", "state": "running", "task": "task-blocked", "step": "Running the download test", "elapsedMs": 240000}),
        json!({"id": "agent-2", "name": "Reviewer", "state": "running", "task": "task-review-passed", "step": "Reading the diff", "elapsedMs": 90000}),
        json!({"id": "agent-3", "name": "Helper", "state": "queued", "task": "task-ready", "step": "", "elapsedMs": 0}),
        json!({"id": "agent-4", "name": "Finisher", "state": "done", "task": "task-done", "step": "Shipped", "elapsedMs": 600000}),
    ];
    Json(json!({"tracker": {"projectId": id, "rev": 3, "updatedAt": at, "tasks": tasks, "agents": agents}})).into_response()
}
