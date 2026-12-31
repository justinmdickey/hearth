//! The Tracker of a project as the server writes it (`GET /api/projects/:id/tracker`), and
//! every sentence and on/off rule the board says about it. Like [`crate::projects`], an
//! unknown field is ignored, a missing one takes a quiet default, and an unknown value of a
//! status never becomes "passed" or "done".

use crate::api::ChatSummary;
use crate::json::JsonExt;
use serde_json::Value;

/// How many recent chats a project folder shows under its name in the side list.
pub const RECENT_CHATS_PER_PROJECT: usize = 5;

/// The five columns of the board, in the order they are drawn.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum Column {
    #[default]
    Backlog,
    Ready,
    InProgress,
    Review,
    Done,
}

impl Column {
    fn of(s: Option<&str>) -> Column {
        match s {
            Some("ready") => Column::Ready,
            Some("in_progress") => Column::InProgress,
            Some("review") => Column::Review,
            Some("done") => Column::Done,
            // "backlog" and anything unknown: never a column further along than the truth.
            _ => Column::Backlog,
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Column::Backlog => "backlog",
            Column::Ready => "ready",
            Column::InProgress => "in_progress",
            Column::Review => "review",
            Column::Done => "done",
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            Column::Backlog => "Backlog",
            Column::Ready => "Ready",
            Column::InProgress => "In progress",
            Column::Review => "Review",
            Column::Done => "Done",
        }
    }
}

/// The columns, in board order.
pub const COLUMNS: [Column; 5] = [Column::Backlog, Column::Ready, Column::InProgress, Column::Review, Column::Done];

/// What a task's checks say. `NotRun` is its own answer and is never drawn as passed.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum TaskChecks {
    #[default]
    NotRun,
    Passed,
    Failed,
    Running,
}

impl TaskChecks {
    fn of(s: Option<&str>) -> TaskChecks {
        match s {
            Some("passed") => TaskChecks::Passed,
            Some("failed") => TaskChecks::Failed,
            Some("running") => TaskChecks::Running,
            _ => TaskChecks::NotRun,
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            TaskChecks::NotRun => "Checks not run",
            TaskChecks::Passed => "Checks passed",
            TaskChecks::Failed => "Checks failed",
            TaskChecks::Running => "Checks running",
        }
    }
}

/// What an agent is doing.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum AgentState {
    #[default]
    Queued,
    Running,
    Done,
    Failed,
}

impl AgentState {
    fn of(s: Option<&str>) -> AgentState {
        match s {
            Some("running") => AgentState::Running,
            Some("done") => AgentState::Done,
            Some("failed") => AgentState::Failed,
            _ => AgentState::Queued,
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            AgentState::Queued => "Queued",
            AgentState::Running => "Running",
            AgentState::Done => "Done",
            AgentState::Failed => "Failed",
        }
    }
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct HistoryEntry {
    pub at: i64,
    pub actor: String,
    pub text: String,
}

impl HistoryEntry {
    fn from_json(v: &Value) -> HistoryEntry {
        HistoryEntry {
            at: v.i64_at("at").unwrap_or(0),
            actor: v.str_at("actor").unwrap_or("").to_owned(),
            text: v.str_at("text").unwrap_or("").to_owned(),
        }
    }
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct Task {
    pub id: String,
    pub project_id: String,
    pub title: String,
    pub detail: String,
    pub column: Column,
    pub blocked: bool,
    pub blocked_reason: Option<String>,
    pub assignee: Option<String>,
    pub chat_id: Option<String>,
    pub model: Option<String>,
    pub checks: TaskChecks,
    pub reviewer: Option<String>,
    pub created_at: i64,
    pub started_at: Option<i64>,
    pub updated_at: i64,
    pub finished_at: Option<i64>,
    pub history: Vec<HistoryEntry>,
}

impl Task {
    pub fn from_json(v: &Value) -> Option<Task> {
        let text = |key: &str| v.str_at(key).filter(|s| !s.trim().is_empty()).map(str::to_owned);
        Some(Task {
            id: v.str_at("id")?.to_owned(),
            project_id: v.str_at("projectId").unwrap_or("").to_owned(),
            title: text("title").unwrap_or_else(|| "Untitled task".to_owned()),
            detail: v.str_at("detail").unwrap_or("").to_owned(),
            column: Column::of(v.str_at("column")),
            blocked: v.bool_at("blocked") == Some(true),
            blocked_reason: text("blockedReason"),
            assignee: text("assignee"),
            chat_id: text("chatId"),
            model: text("model"),
            checks: TaskChecks::of(v.str_at("checks")),
            reviewer: text("reviewer"),
            created_at: v.i64_at("createdAt").unwrap_or(0),
            started_at: v.i64_at("startedAt"),
            updated_at: v.i64_at("updatedAt").unwrap_or(0),
            finished_at: v.i64_at("finishedAt"),
            history: v.arr_at("history").iter().map(HistoryEntry::from_json).collect(),
        })
    }

    /// The one line under a card's title: who is on it, on what model, and how its checks stand.
    pub fn card_line(&self) -> String {
        let mut parts: Vec<String> = Vec::new();
        if let Some(assignee) = &self.assignee {
            parts.push(assignee.clone());
        }
        if let Some(model) = &self.model {
            parts.push(model.clone());
        }
        if self.column != Column::Backlog {
            parts.push(self.checks.label().to_owned());
        }
        if self.blocked {
            parts.push("Blocked".to_owned());
        }
        parts.join(" · ")
    }
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct Agent {
    pub id: String,
    pub name: String,
    pub state: AgentState,
    pub task: Option<String>,
    pub step: String,
    pub elapsed_ms: i64,
}

impl Agent {
    pub fn from_json(v: &Value) -> Option<Agent> {
        Some(Agent {
            id: v.str_at("id")?.to_owned(),
            name: v.str_at("name").unwrap_or("").to_owned(),
            state: AgentState::of(v.str_at("state")),
            task: v.str_at("task").filter(|s| !s.trim().is_empty()).map(str::to_owned),
            step: v.str_at("step").unwrap_or("").to_owned(),
            elapsed_ms: v.i64_at("elapsedMs").unwrap_or(0).max(0),
        })
    }

    /// "2 min" for an agent that has been going on.
    pub fn elapsed(&self) -> String {
        crate::projects::span(self.elapsed_ms)
    }
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct Tracker {
    pub project_id: String,
    pub rev: i64,
    pub updated_at: i64,
    pub tasks: Vec<Task>,
    pub agents: Vec<Agent>,
}

impl Tracker {
    /// From the `tracker` object itself (the wrapper's `"tracker"` value), not the envelope.
    pub fn from_json(v: &Value) -> Option<Tracker> {
        Some(Tracker {
            project_id: v.str_at("projectId")?.to_owned(),
            rev: v.i64_at("rev").unwrap_or(0),
            updated_at: v.i64_at("updatedAt").unwrap_or(0),
            tasks: v.arr_at("tasks").iter().filter_map(Task::from_json).collect(),
            agents: v.arr_at("agents").iter().filter_map(Agent::from_json).collect(),
        })
    }

    pub fn task(&self, id: &str) -> Option<&Task> {
        self.tasks.iter().find(|t| t.id == id)
    }

    pub fn agent_for(&self, task_id: &str) -> Option<&Agent> {
        self.agents.iter().find(|a| a.task.as_deref() == Some(task_id))
    }
}

/// The tasks in one column, in the order the server gave them.
pub fn tasks_in_column<'a>(tracker: &'a Tracker, column: Column) -> Vec<&'a Task> {
    tracker.tasks.iter().filter(|t| t.column == column).collect()
}

/// How many tasks sit in each column, in board order.
pub fn counts(tracker: &Tracker) -> [(Column, usize); 5] {
    let mut out = [(Column::Backlog, 0), (Column::Ready, 0), (Column::InProgress, 0), (Column::Review, 0), (Column::Done, 0)];
    for (column, n) in out.iter_mut() {
        *n = tracker.tasks.iter().filter(|t| t.column == *column).count();
    }
    out
}

/// May a task be approved? In review, its checks are not failed, and a reviewer other than the
/// assignee is named. (The server still decides; this only keeps the button honest.)
pub fn can_approve(task: &Task) -> bool {
    task.column == Column::Review && task.checks != TaskChecks::Failed && task.reviewer.is_some() && task.reviewer != task.assignee
}

/// Why Approve is off, in one line; `None` when it is on.
pub fn approve_off_reason(task: &Task) -> Option<&'static str> {
    if task.column != Column::Review {
        return Some("Only a task in review can be approved.");
    }
    if task.checks == TaskChecks::Failed {
        return Some("Approve stays off until the checks pass.");
    }
    if task.reviewer.is_none() {
        return Some("No reviewer is named for this task.");
    }
    if task.reviewer == task.assignee {
        return Some("The reviewer must not be the assignee.");
    }
    None
}

/// The newest chats of a project, most recent first, at most [`RECENT_CHATS_PER_PROJECT`].
/// What the side list shows under an expanded project folder.
pub fn recent_chats(chats: &[ChatSummary], project_id: &str) -> Vec<ChatSummary> {
    let mut out: Vec<ChatSummary> = chats.iter().filter(|c| c.project_id.as_deref() == Some(project_id)).cloned().collect();
    out.sort_by(|a, b| b.updated_at.cmp(&a.updated_at).then(a.id.cmp(&b.id)));
    out.truncate(RECENT_CHATS_PER_PROJECT);
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn tracker() -> Tracker {
        Tracker::from_json(&json!({
            "projectId": "p1", "rev": 7, "updatedAt": 1000,
            "tasks": [
                {"id": "t1", "projectId": "p1", "title": "First", "detail": "d", "column": "backlog", "blocked": false, "blockedReason": null, "assignee": null, "chatId": null, "model": null, "checks": "not_run", "reviewer": null, "createdAt": 10, "startedAt": null, "updatedAt": 20, "finishedAt": null, "history": [{"at": 15, "actor": "you", "text": "made"}]},
                {"id": "t2", "projectId": "p1", "title": "Second", "column": "review", "blocked": false, "assignee": "ana", "model": "sonnet", "checks": "passed", "reviewer": "bo"},
                {"id": "t3", "projectId": "p1", "title": "Third", "column": "review", "checks": "failed", "assignee": "ana", "reviewer": "bo"},
                {"id": "t4", "projectId": "p1", "title": "Fourth", "column": "review", "checks": "passed", "assignee": "ana", "reviewer": "ana"},
                {"id": "t5", "projectId": "p1", "title": "Fifth", "column": "weird", "checks": "weird"},
                {"id": "t6", "projectId": "p1", "title": "Sixth", "column": "in_progress", "blocked": true, "blockedReason": "waiting on the repo"}
            ],
            "agents": [
                {"id": "a1", "name": "Worker", "state": "running", "task": "t6", "step": "editing", "elapsedMs": 120000},
                {"id": "a2", "name": "Queued one", "state": "queued", "task": null, "step": "", "elapsedMs": 0}
            ]
        }))
        .unwrap()
    }

    #[test]
    fn parses_all_fields_and_defaults_the_unknown() {
        let t = tracker();
        assert_eq!((t.project_id.as_str(), t.rev, t.updated_at, t.tasks.len(), t.agents.len()), ("p1", 7, 1000, 6, 2));
        let first = &t.tasks[0];
        assert_eq!((first.column, first.checks, first.assignee.as_ref(), first.history.len()), (Column::Backlog, TaskChecks::NotRun, None, 1));
        // Unknown column/checks never read as further along.
        assert_eq!((t.tasks[4].column, t.tasks[4].checks), (Column::Backlog, TaskChecks::NotRun));
        assert!(t.tasks[5].blocked && t.tasks[5].blocked_reason.as_deref() == Some("waiting on the repo"));
        assert_eq!(t.agent_for("t6").map(|a| a.state), Some(AgentState::Running));
        assert_eq!(t.agent_for("t6").unwrap().elapsed(), "2 min");
    }

    #[test]
    fn column_order_and_counts_follow_the_board() {
        let t = tracker();
        assert_eq!(COLUMNS, [Column::Backlog, Column::Ready, Column::InProgress, Column::Review, Column::Done]);
        assert_eq!(counts(&t), [(Column::Backlog, 2), (Column::Ready, 0), (Column::InProgress, 1), (Column::Review, 3), (Column::Done, 0)]);
        assert_eq!(tasks_in_column(&t, Column::Review).iter().map(|x| x.id.as_str()).collect::<Vec<_>>(), ["t2", "t3", "t4"]);
    }

    #[test]
    fn approve_needs_review_passing_checks_and_a_different_reviewer() {
        let t = tracker();
        let by_id = |id: &str| t.task(id).unwrap();
        assert!(can_approve(by_id("t2")) && approve_off_reason(by_id("t2")).is_none());
        assert!(!can_approve(by_id("t3")) && approve_off_reason(by_id("t3")) == Some("Approve stays off until the checks pass."));
        assert!(!can_approve(by_id("t4")) && approve_off_reason(by_id("t4")) == Some("The reviewer must not be the assignee."));
        assert!(!can_approve(by_id("t1")));
        let mut no_reviewer = by_id("t2").clone();
        no_reviewer.reviewer = None;
        assert!(!can_approve(&no_reviewer));
        let mut running = by_id("t2").clone();
        running.checks = TaskChecks::Running;
        assert!(can_approve(&running), "only failed checks hold approval");
    }

    #[test]
    fn recent_chats_are_the_five_newest_of_the_project() {
        let chat = |id: &str, project: Option<&str>, at: i64| ChatSummary {
            id: id.into(),
            project_id: project.map(str::to_owned),
            updated_at: at,
            ..Default::default()
        };
        let chats = vec![chat("a", Some("p1"), 10), chat("b", Some("p1"), 50), chat("c", Some("p2"), 99), chat("d", Some("p1"), 40), chat("e", Some("p1"), 30), chat("f", Some("p1"), 20), chat("g", Some("p1"), 5), chat("h", None, 100)];
        let recent = recent_chats(&chats, "p1");
        assert_eq!(recent.iter().map(|c| c.id.as_str()).collect::<Vec<_>>(), ["b", "d", "e", "f", "a"]);
    }
}