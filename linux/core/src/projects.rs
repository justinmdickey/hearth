//! Hearth Projects as the server writes them, and every sentence the screens say about one.
//! The same rules as the phone (1.29): an unknown field is ignored, a missing one takes a
//! quiet default, and an unknown value of a status never becomes "passed" or "done".

use crate::api::{ApiError, ChatSummary, ModelRef};
use crate::auto_ship::{self, ReleaseFiles};
use crate::chat_list::{clock_label, day_word, mark_of, Mark};
use crate::json::JsonExt;
use serde_json::Value;

/// What the server can do, from `/api/server-info`'s `features`. All false: a server from
/// before projects, and none of this shows.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Features {
    pub projects: bool,
    pub ship: bool,
    /// False when the code is there but project chats cannot run yet; `reason` says why.
    pub ready: bool,
    pub reason: Option<String>,
    /// Shipping is asked for in words in a chat, and a project can ship by itself (auto ship).
    pub ship_chat: bool,
    /// A project can be turned back into plain chats.
    pub to_chats: bool,
    /// There is an Inbox.
    pub inbox: bool,
    /// Files can go on a message, up to these limits.
    pub files: Option<crate::attach::Limits>,
    /// An agent can ask a question that waits, and a reminder can come.
    pub questions: bool,
    pub reminders: bool,
    /// The connectors of the Claude account can be seen and switched per profile.
    pub connectors: bool,
    /// One connector can go back to the profile's default.
    pub connector_default: bool,
    /// The assistant can lay out Home and the side menu.
    pub layout: bool,
    /// Dictation can name its speech model; and a finished recording can be written down.
    pub voice_models: bool,
    pub voice_recordings: bool,
    /// A Claude Code chat can answer with a model of the person's own provider and go back.
    pub own_models: bool,
    /// Cards on Home that keep themselves up to date.
    pub widgets: bool,
    /// The assistant puts cards on a project's page.
    pub project_cards: bool,
    /// Live cards inside the answers of a chat.
    pub chat_cards: bool,
    /// The Tracker board replaces the project's page: tasks in five columns, with agents.
    pub project_tracker: bool,
}

impl Features {
    pub fn from_json(v: &Value) -> Features {
        let on = |k: &str| v.i64_at(k).unwrap_or(0) > 0 || v.bool_at(k) == Some(true);
        Features {
            projects: on("projects"),
            ship: on("ship"),
            ready: v.bool_at("projectsReady") != Some(false),
            reason: v.str_at("projectsReason").map(str::to_owned),
            ship_chat: on("shipChat"),
            to_chats: on("projectToChats"),
            inbox: on("inbox"),
            files: crate::attach::Limits::from_json(v),
            questions: on("questions"),
            reminders: on("reminders"),
            connectors: on("connectors"),
            connector_default: on("connectorDefault"),
            layout: on("layout"),
            voice_models: on("voiceModels"),
            voice_recordings: on("voiceTranscribe"),
            own_models: on("claudeOwnModels"),
            widgets: on("widgets"),
            project_cards: on("projectCards"),
            chat_cards: on("chatCards"),
            project_tracker: on("projectTracker"),
        }
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum State {
    Cloning,
    Working,
    NeedsYou,
    ReadyToShip,
    #[default]
    Idle,
}

impl State {
    fn of(s: Option<&str>) -> State {
        match s {
            Some("cloning") => State::Cloning,
            Some("working") => State::Working,
            Some("needs_you") => State::NeedsYou,
            Some("ready_to_ship") => State::ReadyToShip,
            _ => State::Idle,
        }
    }
}

/// Checks. `Unknown` is its own answer and is never drawn as passed.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum CheckStatus {
    Passed,
    Failed,
    Running,
    #[default]
    Unknown,
}

impl CheckStatus {
    fn of(s: Option<&str>) -> CheckStatus {
        match s {
            Some("passed") => CheckStatus::Passed,
            Some("failed") => CheckStatus::Failed,
            Some("running") => CheckStatus::Running,
            _ => CheckStatus::Unknown,
        }
    }
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct Totals {
    pub files: i64,
    pub additions: i64,
    pub deletions: i64,
}

impl Totals {
    fn from_json(v: &Value) -> Totals {
        Totals { files: v.i64_at("files").unwrap_or(0), additions: v.i64_at("additions").unwrap_or(0), deletions: v.i64_at("deletions").unwrap_or(0) }
    }
}

#[derive(Clone, Debug, PartialEq)]
pub struct CheckSummary {
    pub status: CheckStatus,
    /// `none` when the project has no checks set up.
    pub source: String,
    pub summary: Option<String>,
}

impl Default for CheckSummary {
    fn default() -> Self {
        CheckSummary { status: CheckStatus::Unknown, source: "none".to_owned(), summary: None }
    }
}

impl CheckSummary {
    fn from_json(v: Option<&Value>) -> CheckSummary {
        match v {
            Some(v) if v.is_object() => CheckSummary { status: CheckStatus::of(v.str_at("status")), source: v.str_at("source").unwrap_or("none").to_owned(), summary: v.str_at("summary").filter(|s| !s.trim().is_empty()).map(str::to_owned) },
            _ => CheckSummary::default(),
        }
    }
}

#[derive(Clone, Debug, PartialEq)]
pub struct ShipStep {
    pub n: i64,
    pub title: String,
    /// pending, running, done, failed, skipped. Anything else is waiting, never done.
    pub status: String,
    pub output: String,
    /// The exact command behind the step, when it has one.
    pub command: Option<String>,
    /// `command`, or `wait` for the step that watches the release run.
    pub kind: String,
    /// Exactly what a "save the changes" step puts in.
    pub files: Vec<String>,
}

impl ShipStep {
    fn from_json(v: &Value) -> ShipStep {
        ShipStep {
            n: v.i64_at("n").unwrap_or(0),
            title: v.str_at("title").unwrap_or("").to_owned(),
            status: v.str_at("status").unwrap_or("pending").to_owned(),
            output: v.str_at("output").unwrap_or("").to_owned(),
            command: v.str_at("command").filter(|c| !c.trim().is_empty()).map(str::to_owned),
            kind: v.str_at("kind").unwrap_or("command").to_owned(),
            files: crate::json::strings(v.arr_at("files")),
        }
    }

    /// Done, Running, Failed, Skipped or Waiting.
    pub fn word(&self) -> &'static str {
        match self.status.as_str() {
            "done" => "Done",
            "running" => "Running",
            "failed" => "Failed",
            "skipped" => "Skipped",
            _ => "Waiting",
        }
    }

    pub fn tone(&self) -> Tone {
        match self.status.as_str() {
            "done" => Tone::Good,
            "running" => Tone::Live,
            "failed" => Tone::Bad,
            _ => Tone::Quiet,
        }
    }
}

/// One ship run. `status`: running, done, failed, stopped, interrupted. Anything else is shown
/// as its own word, never as done.
#[derive(Clone, Debug, PartialEq)]
pub struct ShipRun {
    pub id: String,
    pub version: Option<String>,
    pub status: String,
    pub finished_at: Option<i64>,
    pub stop_requested: bool,
    pub steps: Vec<ShipStep>,
    pub message: Option<String>,
}

impl ShipRun {
    /// This is the short form of a run whose steps are held in `had`: they stay. A run that ended
    /// never runs again.
    fn keep_steps(&mut self, had: &ShipRun) {
        if self.id != had.id || !self.steps.is_empty() {
            return;
        }
        if had.ended() && self.running() {
            *self = had.clone();
        } else {
            self.steps.clone_from(&had.steps);
            self.stop_requested |= had.stop_requested;
            self.message = self.message.take().or_else(|| had.message.clone());
        }
    }

    pub fn from_json(v: Option<&Value>) -> Option<ShipRun> {
        let v = v?;
        Some(ShipRun {
            id: v.str_at("id")?.to_owned(),
            version: v.str_at("version").map(str::to_owned),
            status: v.str_at("status").unwrap_or("unknown").to_owned(),
            finished_at: v.i64_at("finishedAt"),
            stop_requested: v.bool_at("stopRequested") == Some(true),
            steps: v.arr_at("steps").iter().map(ShipStep::from_json).collect(),
            message: v.str_at("message").map(str::to_owned),
        })
    }

    pub fn running(&self) -> bool {
        self.status == "running"
    }

    pub fn done(&self) -> bool {
        self.status == "done"
    }

    fn ended(&self) -> bool {
        !self.running()
    }
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct Project {
    pub id: String,
    pub profile: Option<String>,
    pub name: String,
    pub folder_label: String,
    pub archived: bool,
    pub created_at: i64,
    pub updated_at: i64,
    pub state: State,
    pub state_since: Option<i64>,
    pub state_detail: Option<String>,
    pub last_worked_at: Option<i64>,
    pub chat_count: i64,
    pub model: Option<ModelRef>,
    /// `None`: the files are on the server. Else a download: (failed, percent).
    pub download: Option<(bool, Option<i64>)>,
    /// What the server says about the download: why it failed.
    pub download_note: Option<String>,
    /// `None`: not read yet, which is never "no changes".
    pub changes: Option<Totals>,
    pub checks: CheckSummary,
    /// (version, when).
    pub last_shipped: Option<(String, i64)>,
    pub ship: Option<ShipRun>,
    /// The project has a repository.
    pub has_repo: bool,
    /// Where the repository is: `github`, `forgejo` or `other`. Empty without one.
    pub repo_source: String,
    /// The lines and the version of its AGENTS.md; `None` when it has none, or it is not known.
    pub agents: Option<(i64, String)>,
    /// It ships by itself when AGENTS.md says so and the checks pass.
    pub auto_ship: bool,
    /// A release file changed, so it waits for the person's yes.
    pub auto_ship_paused: bool,
    /// The files that say yes is for. `None`: this server has none.
    pub release_files: Option<ReleaseFiles>,
}

impl Project {
    pub fn from_json(v: &Value) -> Option<Project> {
        Some(Project {
            id: v.str_at("id")?.to_owned(),
            profile: v.str_at("profile").map(str::to_owned),
            name: v.str_at("name").filter(|n| !n.trim().is_empty()).unwrap_or("Project").to_owned(),
            folder_label: v.str_at("folderLabel").unwrap_or("").to_owned(),
            archived: v.bool_at("archived") == Some(true),
            created_at: v.i64_at("createdAt").unwrap_or(0),
            updated_at: v.i64_at("updatedAt").unwrap_or(0),
            state: State::of(v.str_at("state")),
            state_since: v.i64_at("stateSince"),
            state_detail: v.str_at("stateDetail").map(str::to_owned),
            last_worked_at: v.i64_at("lastWorkedAt"),
            chat_count: v.i64_at("chatCount").unwrap_or(0),
            model: v.get("model").and_then(ModelRef::from_json),
            download: v.get("clone").filter(|c| c.is_object()).map(|c| (c.str_at("status") == Some("failed"), c.i64_at("percent").map(|p| p.clamp(0, 100)))),
            download_note: v.get("clone").and_then(|c| c.str_at("message")).filter(|m| !m.trim().is_empty()).map(str::to_owned),
            changes: v.get("changes").filter(|c| c.is_object()).map(Totals::from_json),
            checks: CheckSummary::from_json(v.get("checks")),
            last_shipped: v.get("lastShipped").and_then(|s| Some((s.str_at("version")?.to_owned(), s.i64_at("at").unwrap_or(0)))),
            ship: ShipRun::from_json(v.get("ship")),
            repo_source: v.get("repo").and_then(|r| r.str_at("source")).unwrap_or("").to_owned(),
            has_repo: v.get("repo").is_some_and(|r| r.str_at("fullName").is_some()),
            agents: v.get("agents").filter(|a| a.bool_at("exists") == Some(true)).map(|a| (a.i64_at("lines").unwrap_or(0), a.str_at("version").unwrap_or("").to_owned())),
            auto_ship: v.bool_at("autoShip") == Some(true),
            auto_ship_paused: v.bool_at("autoShipPaused") == Some(true),
            release_files: ReleaseFiles::from_json(v.get("releaseFiles")),
        })
    }

    /// The project's files are on the server: not still downloading, and not a failed download.
    pub fn has_files(&self) -> bool {
        self.state != State::Cloning && self.download.is_none()
    }

    /// The download ended without the files: it can be tried again or removed.
    pub fn download_failed(&self) -> bool {
        matches!(self.download, Some((true, _)))
    }

    /// A chat needs files to work in, and an archived project runs nothing.
    pub fn can_new_chat(&self) -> bool {
        !self.archived && self.has_files()
    }

    /// When something last happened in it.
    pub fn last_used(&self) -> i64 {
        self.last_worked_at.unwrap_or(0).max(self.updated_at).max(self.created_at)
    }

    fn shipping(&self) -> bool {
        self.ship.as_ref().is_some_and(ShipRun::running)
    }
}

/// How a line of state is drawn. `Act` and `Live` are the only accent-colored ones; `Bad` is
/// the error color; `Good` the green dot.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Tone {
    Quiet,
    Act,
    Live,
    Bad,
    Good,
}

pub type Line = (String, Tone);

/// "just now", "4 min", "2 hr", "3 days": how long something has been going on.
pub fn span(ms: i64) -> String {
    let min = ms / 60_000;
    match min {
        m if m < 1 => "just now".to_owned(),
        m if m < 60 => format!("{m} min"),
        m if m < 60 * 24 => format!("{} hr", m / 60),
        m if m / (60 * 24) == 1 => "1 day".to_owned(),
        m => format!("{} days", m / (60 * 24)),
    }
}

pub fn files(n: i64) -> String {
    if n == 1 {
        "1 file".to_owned()
    } else {
        format!("{n} files")
    }
}

/// 1,234.
pub fn num(n: i64) -> String {
    let digits = n.abs().to_string();
    let mut out = String::new();
    for (i, d) in digits.chars().enumerate() {
        if i > 0 && (digits.len() - i).is_multiple_of(3) {
            out.push(',');
        }
        out.push(d);
    }
    if n < 0 {
        format!("-{out}")
    } else {
        out
    }
}

fn upper_first(s: &str) -> String {
    let mut c = s.chars();
    c.next().map(|f| f.to_uppercase().collect::<String>() + c.as_str()).unwrap_or_default()
}

/// Whether shipping is talked about at all for this project (the phone's rule, the same
/// here): it has a repository, or checks, or was shipped before, or a ship run is held. A
/// plain folder of work offers no Ship, no changes line by the chat and no "Ready to ship".
pub fn offers_ship(p: &Project) -> bool {
    p.has_repo || p.checks.source != "none" || p.last_shipped.is_some() || p.ship.is_some()
}

/// The second line of a project's row.
pub fn state_line(p: &Project, now: i64, offset: i64) -> Line {
    if p.archived {
        return ("Archived".to_owned(), Tone::Quiet);
    }
    // Nothing to ship with: changes waiting are not "ready to ship".
    let state = if p.state == State::ReadyToShip && !offers_ship(p) { State::Idle } else { p.state };
    match state {
        State::Cloning => match p.download {
            Some((true, _)) => ("Needs you · download failed".to_owned(), Tone::Act),
            Some((_, Some(pct))) => (format!("Downloading · {pct}%"), Tone::Live),
            _ => ("Downloading".to_owned(), Tone::Live),
        },
        State::Working => match p.ship.as_ref().filter(|s| s.running()) {
            Some(ship) if !ship.steps.is_empty() => {
                let at = ship.steps.iter().position(|s| s.status == "running").map(|i| i + 1).unwrap_or_else(|| ship.steps.iter().filter(|s| s.status == "done" || s.status == "skipped").count() + 1);
                (format!("Shipping · step {} of {}", at.min(ship.steps.len()), ship.steps.len()), Tone::Live)
            }
            Some(_) => ("Shipping".to_owned(), Tone::Live),
            None => {
                let since = p.state_since.map(|s| now - s).filter(|d| *d >= 60_000).map(|d| format!(" · {}", span(d))).unwrap_or_default();
                (format!("Working{since}"), Tone::Live)
            }
        },
        // "Needs you" always says why.
        State::NeedsYou => (
            match p.state_detail.as_deref() {
                Some("clone_failed") => "Needs you · download failed",
                Some("ship_failed") | Some("ship_interrupted") => "Needs you · shipping failed",
                Some("ship_stopped") => "Needs you · shipping stopped",
                Some("checks_failed") => "Needs you · checks failed",
                _ => "Needs you · waiting for your OK",
            }
            .to_owned(),
            Tone::Act,
        ),
        State::ReadyToShip => ("Ready to ship".to_owned(), Tone::Act),
        State::Idle => {
            if auto_ship::paused(p) {
                return ("Auto ship paused".to_owned(), Tone::Act);
            }
            let no_changes = p.changes.as_ref().map_or(0, |c| c.files) == 0;
            match (&p.last_shipped, p.last_worked_at) {
                (Some((version, at)), worked) if no_changes && worked.is_none_or(|w| *at >= w) => (format!("Shipped {version} · {}", upper_first(&day_word(*at, now, offset))), Tone::Quiet),
                (_, Some(worked)) => {
                    let day = day_word(worked, now, offset);
                    (format!("Last worked {}", if day == "today" || day == "yesterday" { day } else { format!("on {day}") }), Tone::Quiet)
                }
                _ => ("New · no changes yet".to_owned(), Tone::Quiet),
            }
        }
    }
}

/// Most urgent first: needs you, ready to ship, working, downloading, then the latest activity.
pub fn order(projects: &mut [Project]) {
    let rank = |p: &Project| match p.state {
        State::NeedsYou => 0,
        State::ReadyToShip => 1,
        State::Working => 2,
        State::Cloning => 3,
        State::Idle => 4,
    };
    projects.sort_by(|a, b| rank(a).cmp(&rank(b)).then(b.last_used().cmp(&a.last_used())).then(a.id.cmp(&b.id)));
}

/// The side list shows this many; the rest are behind "All projects".
pub const MENU_PROJECTS: usize = 5;

/// The projects the side list shows, in order. The one that is open keeps the row it had the
/// last time the list was drawn (`shown`), whatever its state has become since: a row must
/// not move away from under the page it opened. One opened from "All projects" that is not
/// among the first takes the last row, so what is open is always in the list.
pub fn side_rows(list: &[Project], shown: &[String], open: Option<&str>) -> Vec<Project> {
    let Some(held) = open.and_then(|id| list.iter().find(|p| p.id == id)) else {
        return list.iter().take(MENU_PROJECTS).cloned().collect();
    };
    let mut rows: Vec<Project> = list.iter().filter(|p| p.id != held.id).take(MENU_PROJECTS - 1).cloned().collect();
    let at = match shown.iter().position(|id| *id == held.id) {
        Some(at) => at,
        None => list.iter().position(|p| p.id == held.id).unwrap_or(MENU_PROJECTS),
    };
    rows.insert(at.min(rows.len()), held.clone());
    rows
}

/// "5 files changed", or what is true when there are none. Not read yet is never "No changes".
pub fn changes_line(t: Option<&Totals>) -> String {
    match t {
        None => "Changes not read yet".to_owned(),
        Some(t) if t.files == 0 => "No changes".to_owned(),
        Some(t) => format!("{} changed", files(t.files)),
    }
}

/// The one line above the message box of a project's chat, in a window too narrow for the work
/// beside it: only while the project ships ("Shipping · step 2 of 5", with Stop beside it).
/// Changes, checks and "Ready to ship" are not said in the chat.
pub fn chat_line(p: &Project, now: i64, offset: i64) -> Option<String> {
    p.shipping().then(|| state_line(p, now, offset).0)
}

/// Whether the ship run held was asked to stop.
pub fn stopping(p: &Project) -> bool {
    p.ship.as_ref().is_some_and(|s| s.stop_requested)
}

/// The checks row. Unknown is said as unknown; it is never the passed line.
pub fn checks_line(status: CheckStatus, summary: Option<&str>, source: &str, stale: bool) -> Line {
    let tail = summary.map(|s| format!(" · {s}")).unwrap_or_default();
    match status {
        _ if stale && status != CheckStatus::Running => ("Checks are out of date · files changed since".to_owned(), Tone::Quiet),
        CheckStatus::Passed => (format!("Checks passed{tail}"), Tone::Good),
        CheckStatus::Failed => (format!("Checks failed{tail}"), Tone::Bad),
        CheckStatus::Running => (format!("Checks running{tail}"), Tone::Live),
        CheckStatus::Unknown if source == "none" => ("No checks set up".to_owned(), Tone::Quiet),
        CheckStatus::Unknown => ("Checks not run yet".to_owned(), Tone::Quiet),
    }
}

/// May Ship be pressed? Only with changes, passed checks and nothing running. Unknown checks
/// keep it off.
pub fn can_ask_to_ship(p: &Project) -> bool {
    !p.archived && p.state != State::Cloning && !p.shipping() && p.checks.status == CheckStatus::Passed && p.changes.as_ref().map_or(0, |c| c.files) > 0
}

/// Archive is offered for a project that is not working, downloading or shipping.
pub fn can_archive(p: &Project) -> bool {
    !p.archived && p.state != State::Working && !(p.state == State::Cloning && !matches!(p.download, Some((true, _)))) && !p.shipping()
}

/// What turning a project back into chats does, before it is done.
pub fn to_chats_ask(p: &Project) -> String {
    let chats = match p.chat_count {
        0 => "There are no chats in it.".to_owned(),
        1 => "Its chat moves to Chats with everything in it.".to_owned(),
        n => format!("Its {n} chats move to Chats with everything in them."),
    };
    format!("{chats} The files stay on the server.{}", if p.archived { "" } else { " The project goes to the archive." })
}

pub fn to_chats_done(name: &str, moved: usize) -> String {
    match moved {
        0 => format!("{name} archived"),
        1 => "1 chat moved to Chats".to_owned(),
        n => format!("{n} chats moved to Chats"),
    }
}

/// What "Fix the checks" sends, as an ordinary message.
pub fn fix_message(checks: &Checks, summary: Option<&str>) -> String {
    let said = |s: Option<&str>| s.map(str::trim).filter(|s| !s.is_empty()).map(str::to_owned);
    let what = if checks.failures.is_empty() { said(checks.summary.as_deref()).or(said(summary)) } else { Some(checks.failures.join("; ")) };
    match what {
        None => "The checks failed. Find the cause and fix it.".to_owned(),
        Some(what) => format!("The checks failed: {}. Find the cause and fix it.", what.trim_end_matches('.')),
    }
}

/// A search of the side list: the projects whose name holds `query`, then the archived ones
/// that do. A project is never in both. Fewer than one letter finds nothing.
pub fn search(query: &str, all: &[Project], archived: &[Project]) -> (Vec<Project>, Vec<Project>) {
    let q = query.trim().to_lowercase();
    if q.is_empty() {
        return (Vec::new(), Vec::new());
    }
    let has = |p: &&Project| p.name.to_lowercase().contains(&q);
    let live: Vec<Project> = all.iter().filter(|p| !p.archived).filter(has).cloned().collect();
    let mut old: Vec<Project> = Vec::new();
    for p in archived.iter().chain(all.iter().filter(|p| p.archived)).filter(has) {
        if !live.iter().any(|l| l.id == p.id) && !old.iter().any(|o| o.id == p.id) {
            old.push(p.clone());
        }
    }
    (live, old)
}

/// Why Ship is off, in one line; `None` when it is on.
pub fn ship_off_reason(p: &Project) -> Option<&'static str> {
    if p.archived {
        return Some("This project is archived. Restore it to ship.");
    }
    if p.shipping() {
        return None;
    }
    if p.state == State::Cloning {
        return Some("Ship is off until the download finishes.");
    }
    match (&p.changes, p.checks.status) {
        (None, _) => Some("Ship is off until the changes are read."),
        (Some(c), _) if c.files == 0 => Some("Nothing to ship yet."),
        (_, CheckStatus::Failed) => Some("Ship stays off until the checks pass."),
        (_, CheckStatus::Running) => Some("Ship is off while the checks run."),
        (_, CheckStatus::Unknown) if p.checks.source == "none" => Some("Ship is off: this project has no checks set up."),
        (_, CheckStatus::Unknown) => Some("Ship is off until the checks have run."),
        _ => None,
    }
}

/// The head line of a ship run.
pub fn ship_title(run: &ShipRun, offset: i64) -> Line {
    let v = run.version.as_ref().map(|v| format!(" {v}")).unwrap_or_default();
    match run.status.as_str() {
        "running" if run.stop_requested => (format!("Stopping{v}"), Tone::Live),
        "running" => (format!("Shipping{v}"), Tone::Live),
        "done" => (format!("Shipped{v}{}", run.finished_at.map(|at| format!(" · {}", clock_label(at, offset))).unwrap_or_default()), Tone::Good),
        "failed" => (format!("Ship failed{v}"), Tone::Bad),
        "stopped" => (format!("Ship stopped{v}"), Tone::Quiet),
        "interrupted" => (format!("Ship was cut short{v}"), Tone::Bad),
        other => (format!("Ship: {other}{v}"), Tone::Quiet),
    }
}

/// What to do after a ship that did not finish.
pub fn ship_next(run: &ShipRun) -> Option<&'static str> {
    match run.status.as_str() {
        "failed" => Some("Nothing after the failed step ran. Read the step, fix it in the chat, then ship again."),
        "stopped" => Some("You stopped it. Steps already done stay done; ship again to carry on."),
        "interrupted" => Some("The server restarted while shipping. Check the steps, then ship again."),
        _ => None,
    }
}

/// True when a request to ship failed in a way that does not say whether it started: no
/// answer, one that cannot be read, or an error from something in between.
pub fn ship_unclear(e: &ApiError) -> bool {
    match e {
        ApiError::Unreachable | ApiError::NotHearth => true,
        ApiError::Server { status, .. } => *status >= 500,
        ApiError::Unauthorized => false,
    }
}

/// Why a plan was refused at the last moment; `None`: not one of those.
pub fn stale_reason(code: &str) -> Option<&'static str> {
    match code {
        "tree_changed" => Some("Files changed after the plan was made, so nothing was shipped."),
        "plan_expired" => Some("This plan was made more than 15 minutes ago, so nothing was shipped."),
        "checks_failed" => Some("The checks no longer pass, so nothing was shipped."),
        _ => None,
    }
}

/// A name the server will take: 1 to 60 characters once trimmed. What to say, or `None` when fine.
pub fn name_problem(name: &str) -> Option<&'static str> {
    match name.trim().chars().count() {
        0 => Some("Give it a name"),
        n if n > 60 => Some("Keep the name under 60 characters"),
        _ => None,
    }
}

/// Three numbers with dots.
pub fn version_ok(v: &str) -> bool {
    let parts: Vec<&str> = v.trim().split('.').collect();
    parts.len() == 3 && parts.iter().all(|p| !p.is_empty() && p.chars().all(|c| c.is_ascii_digit()))
}

/// One changed file.
#[derive(Clone, Debug, PartialEq)]
pub struct ChangedFile {
    pub path: String,
    pub status: String,
    pub additions: i64,
    pub deletions: i64,
    pub binary: bool,
    pub old_path: Option<String>,
}

impl ChangedFile {
    pub fn name(&self) -> &str {
        self.path.trim_end_matches('/').rsplit('/').next().unwrap_or("")
    }

    /// The folder, then where it came from when it was renamed.
    pub fn line(&self) -> String {
        let path = self.path.trim_end_matches('/');
        let folder = match path.rfind('/') {
            Some(i) => format!("{}/", &path[..i]),
            None => "top folder".to_owned(),
        };
        match (&self.old_path, self.status.as_str()) {
            (Some(old), "renamed") => format!("{folder} · was {}", old.trim_end_matches('/').rsplit('/').next().unwrap_or("")),
            _ => folder,
        }
    }

    pub fn tag(&self) -> Option<&'static str> {
        match self.status.as_str() {
            "added" | "untracked" => Some("New"),
            "deleted" => Some("Deleted"),
            "renamed" => Some("Renamed"),
            _ if self.binary => Some("Not text"),
            _ => None,
        }
    }

    /// "+12 −3"; nothing for a file that is not text.
    pub fn counts(&self) -> String {
        if self.binary {
            String::new()
        } else {
            format!("+{} \u{2212}{}", num(self.additions), num(self.deletions))
        }
    }
}

/// The changes of a project's working folder.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Changes {
    pub is_repo: bool,
    pub branch: Option<String>,
    pub files: Vec<ChangedFile>,
    pub totals: Totals,
    /// The list was cut: there are more files than shown.
    pub truncated: bool,
    pub message: Option<String>,
    /// What the files were compared with: `default-branch`, `upstream` or `head`.
    pub base: String,
    /// When it was read (ms since 1970).
    pub at: Option<i64>,
    /// The folders of the project's other working copies. Their changes are not in here.
    pub others: Vec<String>,
}

impl Changes {
    pub fn from_json(v: &Value) -> Changes {
        let mut files: Vec<ChangedFile> = v
            .arr_at("files")
            .iter()
            .filter_map(|f| {
                Some(ChangedFile {
                    path: f.str_at("path")?.to_owned(),
                    status: f.str_at("status").unwrap_or("modified").to_owned(),
                    additions: f.i64_at("additions").unwrap_or(0),
                    deletions: f.i64_at("deletions").unwrap_or(0),
                    binary: f.bool_at("binary") == Some(true),
                    old_path: f.str_at("oldPath").map(str::to_owned),
                })
            })
            .collect();
        // Text before files that are not text, the most changed first.
        files.sort_by(|a, b| a.binary.cmp(&b.binary).then((b.additions + b.deletions).cmp(&(a.additions + a.deletions))).then(a.path.cmp(&b.path)));
        Changes {
            is_repo: v.bool_at("isRepo") != Some(false),
            branch: v.str_at("branch").map(str::to_owned),
            files,
            totals: v.get("totals").map(Totals::from_json).unwrap_or_default(),
            truncated: v.bool_at("truncated") == Some(true),
            message: v.str_at("message").map(str::to_owned),
            base: v.get("base").and_then(|b| b.str_at("kind")).unwrap_or("").to_owned(),
            at: v.i64_at("at"),
            others: v.arr_at("worktrees").iter().filter(|w| w.bool_at("current") != Some(true)).filter_map(|w| w.str_at("path")).filter(|p| *p != ".").map(|p| p.rsplit('/').next().unwrap_or(p).to_owned()).collect(),
        }
    }

    /// "Compared with the main copy · 9:41 AM". `source` is where the project's repository is.
    pub fn compared(&self, source: &str, offset_secs: i64) -> Option<String> {
        let with = match self.base.as_str() {
            "default-branch" => "Compared with the main copy".to_owned(),
            "upstream" => format!(
                "Compared with the copy on {}",
                match source {
                    "github" => "GitHub",
                    "forgejo" => "Forgejo",
                    _ => "the server it came from",
                }
            ),
            "head" => "Changes since the last save point".to_owned(),
            _ => return None,
        };
        Some(match self.at {
            Some(at) => format!("{with} \u{b7} {}", crate::chat_list::clock_label(at, offset_secs)),
            None => with,
        })
    }
}

/// One file's diff.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct FileDiff {
    pub path: String,
    pub binary: bool,
    pub truncated: bool,
    pub diff: String,
}

impl FileDiff {
    pub fn from_json(v: &Value) -> FileDiff {
        FileDiff { path: v.str_at("path").unwrap_or("").to_owned(), binary: v.bool_at("binary") == Some(true), truncated: v.bool_at("truncated") == Some(true), diff: v.str_at("diff").unwrap_or("").to_owned() }
    }
}

/// A piece of a diff as it is drawn.
#[derive(Clone, Debug, PartialEq)]
pub enum DiffPiece {
    /// "Lines 12 to 30".
    Place(String),
    /// Unchanged lines left out between two places.
    Gap(i64),
    /// `+`, `-` or a space, and the line.
    Line(char, String),
}

/// How a file's changes open.
#[derive(Clone, Debug, PartialEq)]
pub enum Opens {
    /// Line by line.
    Lines,
    /// Nothing to read, and why.
    Nothing(String),
    /// Folded: a title, what is in it, and the button that opens it.
    Folded { title: &'static str, about: String, button: &'static str },
}

/// From so many changed lines on, the changes of a file open folded.
pub const BIG_FILE: usize = 400;

/// How the changes of one file open: a deleted file and a very large change are folded.
pub fn opens(name: &str, status: &str, binary: bool, pieces: &[DiffPiece]) -> Opens {
    let lines = pieces.iter().filter(|p| matches!(p, DiffPiece::Line(..))).count();
    let changed = pieces.iter().filter(|p| matches!(p, DiffPiece::Line('+' | '-', _))).count();
    let is_new = matches!(status, "added" | "untracked");
    match () {
        _ if binary => Opens::Nothing(format!("Not text. {name} changed, but it is a picture or another file with nothing to read line by line.")),
        _ if pieces.is_empty() && status == "renamed" => Opens::Nothing("Renamed only. Nothing inside changed.".to_owned()),
        _ if pieces.is_empty() => Opens::Nothing("Nothing to show for this file.".to_owned()),
        _ if status == "deleted" => Opens::Folded {
            title: "Deleted",
            about: if lines == 1 { "This file is gone. Its 1 line is folded.".to_owned() } else { format!("This file is gone. Its {} lines are folded.", num(lines as i64)) },
            button: "Show what was removed",
        },
        _ if !is_new && changed > BIG_FILE => Opens::Folded { title: "A very large change", about: format!("{} lines changed in this file. It is folded so the others stay quick to read.", num(changed as i64)), button: "Show the changes" },
        _ => Opens::Lines,
    }
}

/// The server's diff text as places, gaps and lines. File headers are left out; anything
/// unreadable is kept as plain lines.
pub fn diff_pieces(diff: &str) -> Vec<DiffPiece> {
    const HEADERS: [&str; 10] = ["diff ", "index ", "--- ", "+++ ", "new file", "deleted file", "similarity ", "rename ", "old mode", "new mode"];
    let mut out: Vec<DiffPiece> = Vec::new();
    let mut next_new = 1;
    for l in diff.lines() {
        if HEADERS.iter().any(|h| l.starts_with(h)) || l.starts_with("\\ No newline") {
            continue;
        }
        if let Some((start, count)) = hunk(l) {
            if start - next_new > 0 && start > 0 {
                out.push(DiffPiece::Gap(start - next_new));
            }
            out.push(DiffPiece::Place(if count <= 1 { format!("Line {}", num(start.max(1))) } else { format!("Lines {} to {}", num(start), num(start + count - 1)) }));
            next_new = start + count;
            continue;
        }
        if l.is_empty() && out.is_empty() {
            continue;
        }
        out.push(match l.chars().next() {
            Some('+') => DiffPiece::Line('+', l[1..].to_owned()),
            Some('-') => DiffPiece::Line('-', l[1..].to_owned()),
            _ => DiffPiece::Line(' ', l.strip_prefix(' ').unwrap_or(l).to_owned()),
        });
    }
    while matches!(out.last(), Some(DiffPiece::Line(' ', t)) if t.is_empty()) {
        out.pop();
    }
    out
}

/// `@@ -a,b +c,d @@` -> (c, d).
fn hunk(line: &str) -> Option<(i64, i64)> {
    let rest = line.strip_prefix("@@ -")?;
    let plus = rest.split(" +").nth(1)?;
    let new = plus.split(' ').next()?;
    let mut parts = new.split(',');
    let start = parts.next()?.parse().ok()?;
    let count = parts.next().map(|c| c.parse().unwrap_or(1)).unwrap_or(1);
    Some((start, count))
}

/// A project's checks in full.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Checks {
    pub status: CheckStatus,
    pub source: String,
    /// Ran on other files than the ones there now: shown as not run, never as passed.
    pub stale: bool,
    pub summary: Option<String>,
    pub command: Option<String>,
    pub failures: Vec<String>,
    pub output: String,
    /// For a command from AGENTS.md: whether the person has accepted exactly this text. The
    /// server never runs it before.
    pub accepted: Option<bool>,
    pub reason: Option<String>,
    pub test_build: TestBuild,
}

/// A build of the project's own app to try, made after the checks pass.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct TestBuild {
    pub status: String,
    pub version: Option<String>,
    /// Where it can be downloaded. Only a web address, whatever the server says.
    pub url: Option<String>,
    pub message: Option<String>,
    pub command: Option<String>,
    pub accepted: Option<bool>,
}

impl TestBuild {
    fn from_json(v: Option<&Value>) -> TestBuild {
        let Some(v) = v else { return TestBuild::default() };
        let text = |key: &str| v.str_at(key).filter(|s| !s.trim().is_empty()).map(str::to_owned);
        let web = |u: &String| url::Url::parse(u).is_ok_and(|u| matches!(u.scheme(), "http" | "https") && u.username().is_empty() && u.password().is_none());
        TestBuild { status: text("status").unwrap_or_default(), version: text("version"), url: text("installUrl").filter(web).or(text("url").filter(web)), message: text("message"), command: text("command"), accepted: v.bool_at("accepted") }
    }

    /// The line about it; `None` while nothing real is known.
    pub fn line(&self) -> Option<Line> {
        match self.status.as_str() {
            "ready" => Some((self.version.as_ref().map(|v| format!("Test build {v}")).unwrap_or_else(|| "Test build".to_owned()), Tone::Good)),
            "building" => Some(("Building a test build".to_owned(), Tone::Live)),
            "failed" => Some((self.message.clone().unwrap_or_else(|| "The test build failed.".to_owned()), Tone::Bad)),
            _ => None,
        }
    }

    /// Its command must be accepted, as written, before the server will run it.
    pub fn needs_accept(&self) -> bool {
        self.command.is_some() && self.accepted == Some(false)
    }
}

/// Why the checks say nothing, in words. The server's word for it is never shown.
pub fn checks_reason(reason: &str) -> Option<&'static str> {
    match reason {
        "not_set_up" => Some("No checks are set up, so nothing is tested. AGENTS.md can name a command under “Checks”."),
        "ci_not_seen" | "ci_no_run" => Some("This repo runs its own checks, and they have not seen these files yet."),
        "stale" => Some("Files changed since the last run."),
        _ => None,
    }
}

impl Checks {
    pub fn from_json(v: &Value) -> Checks {
        Checks {
            status: CheckStatus::of(v.str_at("status")),
            source: v.str_at("source").unwrap_or("none").to_owned(),
            stale: v.bool_at("stale") == Some(true),
            summary: v.str_at("summary").filter(|s| !s.trim().is_empty()).map(str::to_owned),
            command: v.str_at("command").filter(|s| !s.trim().is_empty()).map(str::to_owned),
            failures: crate::json::strings(v.arr_at("failures")),
            output: v.str_at("output").unwrap_or("").to_owned(),
            accepted: v.bool_at("accepted"),
            reason: v.str_at("reason").map(str::to_owned),
            test_build: TestBuild::from_json(v.get("testBuild")),
        }
    }

    pub fn line(&self) -> Line {
        checks_line(self.status, self.summary.as_deref(), &self.source, self.stale)
    }

    /// The command must be accepted, as written, before the server will run it.
    pub fn needs_accept(&self) -> bool {
        self.command.is_some() && self.accepted == Some(false)
    }

    pub fn can_run(&self) -> bool {
        self.command.is_some() && self.accepted != Some(false) && self.status != CheckStatus::Running
    }
}

/// What Ship would do, before anything happens.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct ShipPlan {
    pub plan_id: String,
    pub can_ship: bool,
    /// What is in the way: the server's word for it, and a sentence.
    pub blockers: Vec<(String, String)>,
    pub version: Option<String>,
    pub steps: Vec<ShipStep>,
    pub warnings: Vec<String>,
    /// Steps an earlier, unfinished ship already did: title, why.
    pub already_done: Vec<(String, String)>,
}

impl ShipPlan {
    pub fn from_json(v: &Value) -> Option<ShipPlan> {
        Some(ShipPlan {
            plan_id: v.str_at("planId")?.to_owned(),
            can_ship: v.bool_at("canShip") == Some(true),
            blockers: v.arr_at("blockers").iter().map(|b| (b.str_at("code").unwrap_or("").to_owned(), b.str_at("message").unwrap_or("Something is in the way").to_owned())).collect(),
            version: v.str_at("version").map(str::to_owned),
            steps: v.arr_at("steps").iter().map(ShipStep::from_json).collect(),
            warnings: crate::json::strings(v.arr_at("warnings")),
            already_done: v.arr_at("alreadyDone").iter().map(|d| (d.str_at("title").unwrap_or("").to_owned(), d.str_at("why").unwrap_or("").to_owned())).collect(),
        })
    }
}

impl ShipPlan {
    /// The only thing missing is a version number: the project has never shipped.
    pub fn version_needed(&self) -> bool {
        self.blockers.iter().any(|b| b.0 == "version_needed")
    }
}

/// A project page: the project and its chats.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Detail {
    pub project: Project,
    pub chats: Vec<ChatSummary>,
}

/// The page's chats: what the page call returned, kept fresh by the chat list (which wins). Those
/// at work or waiting for the person come first, then the newest; `heard` are the newest statuses
/// by session. A chat that moved to another project leaves.
pub fn page_chats(from_page: &[ChatSummary], from_list: &[ChatSummary], project: &str, heard: &std::collections::HashMap<String, String>) -> Vec<ChatSummary> {
    let mut out: Vec<ChatSummary> = from_list.iter().filter(|c| c.project_id.as_deref() == Some(project)).cloned().collect();
    out.extend(from_page.iter().filter(|c| !from_list.iter().any(|l| l.id == c.id)).cloned());
    let rests = |c: &ChatSummary| !matches!(mark_of(c, heard), Mark::Working | Mark::NeedsYou);
    out.sort_by(|a, b| rests(a).cmp(&rests(b)).then(b.updated_at.cmp(&a.updated_at)).then(a.id.cmp(&b.id)));
    out
}

/// What a pushed frame did to the list.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Pushed {
    Changed,
    Same,
    /// It could not be read: ask the server for the list again.
    Unreadable,
}

/// The projects of one profile, kept fresh by the `projects.changed` and `projects.ship` pushes.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Projects {
    pub profile: String,
    pub list: Vec<Project>,
}

impl Projects {
    pub fn new(profile: &str, mut list: Vec<Project>) -> Projects {
        list.retain(|p| !p.archived);
        order(&mut list);
        Projects { profile: profile.to_owned(), list }
    }

    /// The list as the server gave it now, after `held`: it tells how a ship stands and not its
    /// steps, so those held stay. The second part: the projects whose steps are to be asked for,
    /// because some may have gone by unheard.
    pub fn after(held: &Projects, profile: &str, list: Vec<Project>) -> (Projects, Vec<String>) {
        let mut now = Projects::new(profile, list);
        let mut ask = Vec::new();
        for p in &mut now.list {
            let had = if held.profile == profile { held.by_id(&p.id).and_then(|h| h.ship.as_ref()) } else { None };
            if had.is_some_and(ShipRun::running) || p.ship.as_ref().is_some_and(ShipRun::running) {
                ask.push(p.id.clone());
            }
            if let (Some(new), Some(had)) = (p.ship.as_mut(), had) {
                new.keep_steps(had);
            }
        }
        (now, ask)
    }

    pub fn by_id(&self, id: &str) -> Option<&Project> {
        self.list.iter().find(|p| p.id == id)
    }

    /// Takes a `projects.changed` or `projects.ship` frame.
    pub fn on_push(&mut self, frame: &Value) -> Pushed {
        match self.take(frame) {
            Some(true) => Pushed::Changed,
            Some(false) => Pushed::Same,
            None => Pushed::Unreadable,
        }
    }

    fn take(&mut self, frame: &Value) -> Option<bool> {
        match frame.str_at("type") {
            Some("projects.ship") => {
                let (Some(id), Some(run)) = (frame.str_at("projectId"), ShipRun::from_json(frame.get("ship"))) else { return Some(false) };
                Some(self.apply_ship(id, run))
            }
            Some("projects.changed") => {
                if frame.str_at("change") == Some("removed") {
                    let before = self.list.len();
                    if let Some(id) = frame.str_at("projectId") {
                        self.list.retain(|p| p.id != id);
                    }
                    return Some(self.list.len() != before);
                }
                let p = frame.get("project").and_then(Project::from_json)?;
                // Another profile's project is not this list's.
                if p.profile.as_deref().is_some_and(|pr| !self.profile.is_empty() && pr != self.profile) {
                    return Some(false);
                }
                Some(self.apply(p))
            }
            _ => Some(false),
        }
    }

    /// Puts `p` in the list. One older than the one held (by `updatedAt`) is dropped: a late
    /// answer never undoes a newer state. One of another profile is dropped too: an answer
    /// asked for before the person switched does not belong in this list.
    pub fn apply(&mut self, mut p: Project) -> bool {
        if !self.profile.is_empty() && p.profile.as_deref().is_some_and(|other| !other.is_empty() && other != self.profile) {
            return false;
        }
        let held = self.list.iter().position(|h| h.id == p.id);
        if let Some(i) = held {
            let h = &self.list[i];
            if p.updated_at != 0 && h.updated_at > p.updated_at {
                return false;
            }
            // A push may not carry the ship run in full; the one held is kept while it runs.
            if p.ship.is_none() && p.state == State::Working && h.ship.as_ref().is_some_and(ShipRun::running) {
                p.ship = h.ship.clone();
            }
            // A project says how its ship stands and nothing of the steps; those come on their own.
            if let (Some(new), Some(had)) = (p.ship.as_mut(), h.ship.as_ref()) {
                new.keep_steps(had);
            }
            if *h == p {
                return false;
            }
            self.list.remove(i);
        }
        if !p.archived {
            self.list.push(p);
        } else if held.is_none() {
            return false;
        }
        order(&mut self.list);
        true
    }

    /// A ship run's news. Steps only move forward: a late "running" never replaces a run that
    /// already ended.
    pub fn apply_ship(&mut self, project: &str, run: ShipRun) -> bool {
        let Some(p) = self.list.iter_mut().find(|p| p.id == project) else { return false };
        if let Some(held) = &p.ship {
            let over = |r: &ShipRun| r.steps.iter().filter(|s| matches!(s.status.as_str(), "done" | "failed" | "skipped")).count();
            // An answer asked for before the last push is older than what is held.
            if held.id == run.id && run.running() && (held.ended() || over(&run) < over(held)) {
                return false;
            }
            if *held == run {
                return false;
            }
        }
        p.ship = Some(run);
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    const NOW: i64 = 1_766_500_000_000; // a Tuesday afternoon, UTC

    fn project(v: Value) -> Project {
        let mut base = json!({"id": "p1", "name": "Recipe box", "profile": "personal", "updatedAt": 10});
        for (k, val) in v.as_object().unwrap() {
            base[k] = val.clone();
        }
        Project::from_json(&base).unwrap()
    }

    #[test]
    fn a_deleted_file_and_a_very_large_change_open_folded() {
        let lines = |n: usize, c: char| vec![DiffPiece::Line(c, "x".into()); n];
        let title = |o: Opens| if let Opens::Folded { title, about, .. } = o { format!("{title}: {about}") } else { panic!("{o:?}") };
        assert_eq!(title(opens("a.txt", "deleted", false, &lines(1, '-'))), "Deleted: This file is gone. Its 1 line is folded.");
        assert!(title(opens("a.txt", "deleted", false, &lines(1200, '-'))).contains("1,200 lines are folded"));
        assert_eq!(opens("a.txt", "modified", false, &lines(400, '+')), Opens::Lines);
        assert!(title(opens("a.txt", "modified", false, &lines(401, '+'))).starts_with("A very large change: 401 lines"));
        // Lines around the changes do not count, and a new file is all new: it stays open.
        assert_eq!(opens("a.txt", "modified", false, &lines(900, ' ')), Opens::Lines);
        assert_eq!(opens("a.txt", "added", false, &lines(900, '+')), Opens::Lines);
        assert_eq!(opens("a.txt", "renamed", false, &[]), Opens::Nothing("Renamed only. Nothing inside changed.".into()));
        assert!(matches!(opens("a.png", "deleted", true, &[]), Opens::Nothing(w) if w.starts_with("Not text. a.png")));
    }

    #[test]
    fn the_open_project_keeps_its_row_in_the_side_list() {
        let p = |id: &str, state: State, at: i64| Project { id: id.to_owned(), state, updated_at: at, ..Project::default() };
        let mut list = vec![p("a", State::NeedsYou, 9), p("b", State::ReadyToShip, 8), p("c", State::ReadyToShip, 7), p("d", State::Working, 6), p("e", State::Idle, 5), p("f", State::Idle, 4), p("g", State::Idle, 3)];
        order(&mut list);
        let ids = |rows: &[Project]| rows.iter().map(|p| p.id.clone()).collect::<Vec<_>>();
        let shown = ids(&side_rows(&list, &[], None));
        assert_eq!(shown, ["a", "b", "c", "d", "e"]);
        // "b" is open and starts shipping: by urgency it would drop under "c". It stays second.
        list.iter_mut().find(|p| p.id == "b").unwrap().state = State::Working;
        order(&mut list);
        assert_eq!(ids(&list)[..3], ["a", "c", "b"]);
        assert_eq!(ids(&side_rows(&list, &shown, Some("b"))), ["a", "b", "c", "d", "e"]);
        // Once it is no longer open the list is by urgency again.
        assert_eq!(ids(&side_rows(&list, &shown, None)), ["a", "c", "b", "d", "e"]);
        // It goes idle and would leave the first five: still in its row while open.
        list.iter_mut().find(|p| p.id == "b").unwrap().state = State::Idle;
        list.iter_mut().find(|p| p.id == "b").unwrap().updated_at = 0;
        order(&mut list);
        assert_eq!(ids(&side_rows(&list, &shown, Some("b"))), ["a", "b", "c", "d", "e"]);
        // One opened from "All projects" that was not shown takes the last row.
        assert_eq!(ids(&side_rows(&list, &["a".to_owned(), "c".to_owned(), "d".to_owned(), "e".to_owned(), "f".to_owned()], Some("g"))), ["a", "c", "d", "e", "g"]);
        // Never more than the list has, and never the same project twice.
        assert_eq!(ids(&side_rows(&list[..2], &shown, Some("a"))).len(), 2);
    }

    #[test]
    fn a_project_reads_with_quiet_defaults() {
        let p = Project::from_json(&json!({"id": "p9"})).unwrap();
        assert_eq!((p.name.as_str(), p.state, p.checks.status, p.changes.clone()), ("Project", State::Idle, CheckStatus::Unknown, None));
        assert!(Project::from_json(&json!({"name": "no id"})).is_none());
        // An unknown status is never passed, and an unknown state is idle.
        let p = project(json!({"state": "celebrating", "checks": {"status": "great", "source": "command"}}));
        assert_eq!((p.state, p.checks.status), (State::Idle, CheckStatus::Unknown));
    }

    #[test]
    fn the_state_line_says_what_is_going_on() {
        let line = |v| state_line(&project(v), NOW, 0).0;
        assert_eq!(line(json!({"state": "needs_you"})), "Needs you · waiting for your OK");
        assert_eq!(line(json!({"state": "needs_you", "stateDetail": "checks_failed"})), "Needs you · checks failed");
        assert_eq!(line(json!({"state": "ready_to_ship", "checks": {"status": "passed", "source": "command"}})), "Ready to ship");
        assert_eq!(line(json!({"state": "working", "stateSince": NOW - 130_000})), "Working · 2 min");
        assert_eq!(line(json!({"state": "working", "stateSince": NOW - 5_000})), "Working");
        assert_eq!(line(json!({"state": "cloning", "clone": {"status": "cloning", "percent": 40}})), "Downloading · 40%");
        assert_eq!(line(json!({"state": "cloning", "clone": {"status": "failed"}})), "Needs you · download failed");
        assert_eq!(line(json!({"state": "working", "ship": {"id": "s1", "status": "running", "steps": [{"n": 1, "status": "done"}, {"n": 2, "status": "running"}, {"n": 3}]}})), "Shipping · step 2 of 3");
        assert_eq!(line(json!({"lastShipped": {"version": "1.2.0", "at": NOW - 9 * 86_400_000}, "changes": {"files": 0}})), "Shipped 1.2.0 · Dec 14");
        assert_eq!(line(json!({"lastWorkedAt": NOW - 86_400_000})), "Last worked yesterday");
        assert_eq!(line(json!({"lastWorkedAt": NOW - 3 * 86_400_000})), "Last worked on Saturday");
        assert_eq!(line(json!({})), "New · no changes yet");
        assert_eq!(line(json!({"archived": true, "state": "working"})), "Archived");
    }

    #[test]
    fn the_most_urgent_project_is_first() {
        let mut list = vec![
            project(json!({"id": "idle", "lastWorkedAt": 900})),
            project(json!({"id": "working", "state": "working"})),
            project(json!({"id": "ready", "state": "ready_to_ship"})),
            project(json!({"id": "needs", "state": "needs_you"})),
            project(json!({"id": "older", "lastWorkedAt": 100})),
        ];
        order(&mut list);
        assert_eq!(list.iter().map(|p| p.id.as_str()).collect::<Vec<_>>(), vec!["needs", "ready", "working", "idle", "older"]);
    }

    #[test]
    fn an_answer_for_another_profiles_project_stays_out_of_the_list() {
        let mut held = Projects::new("work", vec![]);
        // Renamed or restored under Personal, answered after the switch to Work.
        assert!(!held.apply(project(json!({"profile": "personal"}))));
        assert!(held.list.is_empty());
        assert!(held.apply(project(json!({"id": "p2", "profile": "work"}))));
        // A server that does not say the profile: taken, as before.
        assert!(held.apply(Project { id: "p3".into(), ..Project::default() }));
        assert_eq!(held.list.len(), 2);
    }

    #[test]
    fn only_a_clear_no_says_that_nothing_shipped() {
        let server = |status| ApiError::Server { status, message: String::new(), code: String::new() };
        assert!(ship_unclear(&ApiError::Unreachable) && ship_unclear(&ApiError::NotHearth) && ship_unclear(&server(504)));
        assert!(!ship_unclear(&server(409)) && !ship_unclear(&ApiError::Unauthorized));
    }

    #[test]
    fn archive_is_not_offered_while_a_project_is_busy() {
        assert!(can_archive(&project(json!({}))));
        assert!(can_archive(&project(json!({"state": "ready_to_ship"}))));
        assert!(!can_archive(&project(json!({"state": "working"}))));
        assert!(!can_archive(&project(json!({"archived": true}))));
        assert!(!can_archive(&project(json!({"state": "cloning", "clone": {"status": "cloning", "percent": 40}}))));
        assert!(can_archive(&project(json!({"state": "cloning", "clone": {"status": "failed"}}))), "a download that failed can be put away");
        assert!(!can_archive(&project(json!({"ship": {"id": "s", "status": "running", "steps": []}}))));
    }

    #[test]
    fn a_search_finds_projects_by_name_and_archived_ones_apart() {
        let named = |id: &str, name: &str, archived: bool| project(json!({"id": id, "name": name, "archived": archived}));
        let all = [named("a", "Recipe box", false), named("b", "Garden planner", false), named("c", "Old recipes", true)];
        let archived = [named("c", "Old recipes", true), named("d", "Recipe drafts", true)];
        let (live, old) = search(" RECIPE ", &all, &archived);
        assert_eq!(live.iter().map(|p| p.id.as_str()).collect::<Vec<_>>(), ["a"]);
        assert_eq!(old.iter().map(|p| p.id.as_str()).collect::<Vec<_>>(), ["c", "d"], "each once");
        assert_eq!(search("  ", &all, &archived), (vec![], vec![]));
        assert_eq!(search("zebra", &all, &archived), (vec![], vec![]));
    }

    #[test]
    fn ship_is_off_unless_there_are_changes_and_passed_checks() {
        let ready = project(json!({"changes": {"files": 3}, "checks": {"status": "passed", "source": "command"}}));
        assert!(can_ask_to_ship(&ready));
        assert_eq!(ship_off_reason(&ready), None);
        let cases = [
            (json!({"checks": {"status": "passed", "source": "command"}}), "Ship is off until the changes are read."),
            (json!({"changes": {"files": 0}, "checks": {"status": "passed", "source": "command"}}), "Nothing to ship yet."),
            (json!({"changes": {"files": 3}, "checks": {"status": "failed", "source": "command"}}), "Ship stays off until the checks pass."),
            (json!({"changes": {"files": 3}, "checks": {"status": "running", "source": "command"}}), "Ship is off while the checks run."),
            (json!({"changes": {"files": 3}, "checks": {"status": "unknown", "source": "command"}}), "Ship is off until the checks have run."),
            (json!({"changes": {"files": 3}}), "Ship is off: this project has no checks set up."),
            (json!({"changes": {"files": 3}, "checks": {"status": "passed", "source": "command"}, "archived": true}), "This project is archived. Restore it to ship."),
        ];
        for (v, why) in cases {
            let p = project(v);
            assert!(!can_ask_to_ship(&p), "{why}");
            assert_eq!(ship_off_reason(&p), Some(why));
        }
    }

    #[test]
    fn checks_that_did_not_run_on_these_files_are_never_passed() {
        assert_eq!(checks_line(CheckStatus::Passed, Some("41 passed"), "command", false), ("Checks passed · 41 passed".to_owned(), Tone::Good));
        assert_eq!(checks_line(CheckStatus::Passed, Some("41 passed"), "command", true).0, "Checks are out of date · files changed since");
        assert_eq!(checks_line(CheckStatus::Unknown, None, "none", false).0, "No checks set up");
        assert_eq!(checks_line(CheckStatus::Unknown, None, "command", false).0, "Checks not run yet");
        let c = Checks::from_json(&json!({"status": "unknown", "source": "agents", "command": "make test", "accepted": false}));
        assert!(c.needs_accept() && !c.can_run(), "a command nobody accepted is not run");
        let c = Checks::from_json(&json!({"status": "unknown", "source": "agents", "command": "make test", "accepted": true}));
        assert!(!c.needs_accept() && c.can_run());
    }

    #[test]
    fn a_late_answer_never_undoes_a_newer_state() {
        let mut all = Projects::new("personal", vec![project(json!({"state": "ready_to_ship", "updatedAt": 50}))]);
        assert!(!all.apply(project(json!({"state": "working", "updatedAt": 40}))));
        assert_eq!(all.list[0].state, State::ReadyToShip);
        assert!(all.apply(project(json!({"state": "working", "updatedAt": 60}))));
        assert_eq!(all.list[0].state, State::Working);
        // `seq` counts one connection's frames and begins again with the next: it orders nothing here.
        // Another profile's project stays out.
        assert_eq!(all.on_push(&json!({"type": "projects.changed", "seq": 7, "project": {"id": "p1", "profile": "personal", "state": "needs_you", "updatedAt": 70}})), Pushed::Changed);
        assert_eq!(all.on_push(&json!({"type": "projects.changed", "seq": 1, "project": {"id": "p1", "profile": "personal", "state": "idle", "updatedAt": 80}})), Pushed::Changed);
        assert_eq!(all.on_push(&json!({"type": "projects.changed", "project": {"id": "w1", "profile": "work", "updatedAt": 80}})), Pushed::Same);
        assert_eq!(all.list.len(), 1);
        assert_eq!(all.on_push(&json!({"type": "projects.changed", "project": "nonsense"})), Pushed::Unreadable);
        assert_eq!(all.on_push(&json!({"type": "projects.changed", "change": "removed", "projectId": "p1"})), Pushed::Changed);
        assert!(all.list.is_empty());
    }

    #[test]
    fn ship_steps_only_move_forward() {
        let mut all = Projects::new("personal", vec![project(json!({"state": "working"}))]);
        let run = |status: &str| ShipRun::from_json(Some(&json!({"id": "s1", "status": status, "steps": [{"n": 1, "title": "Tag", "status": status}]}))).unwrap();
        assert!(all.apply_ship("p1", run("running")));
        assert!(all.apply_ship("p1", run("done")));
        assert!(!all.apply_ship("p1", run("running")), "a late running does not replace a run that ended");
        assert!(all.list[0].ship.as_ref().unwrap().done());
        // A state the app does not know is its own word, never done.
        let odd = run("paused");
        assert!(!odd.done() && !odd.running());
        assert_eq!(ship_title(&odd, 0).0, "Ship: paused");
        assert_eq!(odd.steps[0].word(), "Waiting");
    }

    #[test]
    fn a_project_without_the_steps_keeps_the_ones_that_are_known() {
        let mut all = Projects::new("personal", vec![project(json!({"state": "working"}))]);
        let run = json!({"id": "s1", "status": "running", "stopRequested": true, "steps": [{"n": 1, "title": "Tag", "status": "running"}]});
        assert_eq!(all.on_push(&json!({"type": "projects.ship", "projectId": "p1", "ship": run})), Pushed::Changed);
        let says = |status: &str, id: &str, at: i64| json!({"type": "projects.changed", "project": {"id": "p1", "profile": "personal", "name": "Recipe box", "updatedAt": at, "ship": {"id": id, "status": status, "version": "1.0", "finishedAt": null}}});
        all.on_push(&says("running", "s1", 20));
        let held = all.list[0].ship.clone().unwrap();
        assert_eq!((held.steps.len(), held.stop_requested), (1, true));
        all.on_push(&says("stopped", "s1", 30));
        let held = all.list[0].ship.clone().unwrap();
        assert_eq!((held.status.as_str(), held.steps.len()), ("stopped", 1));
        // The next ship begins with none.
        all.on_push(&says("running", "s2", 40));
        assert!(all.list[0].ship.as_ref().unwrap().steps.is_empty());
    }

    #[test]
    fn a_diff_reads_as_places_gaps_and_lines() {
        let diff = "diff --git a/a.txt b/a.txt\nindex 1..2 100644\n--- a/a.txt\n+++ b/a.txt\n@@ -1,3 +1,3 @@\n one\n-two\n+2\n three\n@@ -40,2 +40,3 @@ fn x()\n a\n+b\n c\n\\ No newline at end of file\n";
        assert_eq!(
            diff_pieces(diff),
            vec![
                DiffPiece::Place("Lines 1 to 3".into()),
                DiffPiece::Line(' ', "one".into()),
                DiffPiece::Line('-', "two".into()),
                DiffPiece::Line('+', "2".into()),
                DiffPiece::Line(' ', "three".into()),
                DiffPiece::Gap(36),
                DiffPiece::Place("Lines 40 to 42".into()),
                DiffPiece::Line(' ', "a".into()),
                DiffPiece::Line('+', "b".into()),
                DiffPiece::Line(' ', "c".into()),
            ]
        );
        assert_eq!(diff_pieces("not a diff\nat all"), vec![DiffPiece::Line(' ', "not a diff".into()), DiffPiece::Line(' ', "at all".into())]);
    }

    #[test]
    fn changed_files_are_listed_most_changed_first_with_their_words() {
        let c = Changes::from_json(&json!({"files": [
            {"path": "logo.png", "status": "added", "binary": true},
            {"path": "src/a.rs", "additions": 2, "deletions": 1},
            {"path": "src/deep/b.rs", "status": "renamed", "oldPath": "src/old.rs", "additions": 1200, "deletions": 3},
            {"path": "README.md", "status": "untracked", "additions": 5}
        ], "totals": {"files": 4, "additions": 1207, "deletions": 4}}));
        assert_eq!(c.files.iter().map(|f| f.name()).collect::<Vec<_>>(), vec!["b.rs", "README.md", "a.rs", "logo.png"]);
        assert_eq!(c.files[0].line(), "src/deep/ · was old.rs");
        assert_eq!(c.files[0].counts(), "+1,200 \u{2212}3");
        assert_eq!((c.files[1].line().as_str(), c.files[1].tag()), ("top folder", Some("New")));
        assert_eq!((c.files[3].counts().as_str(), c.files[3].tag()), ("", Some("New")));
        assert_eq!(changes_line(Some(&c.totals)), "4 files changed");
        assert_eq!(changes_line(None), "Changes not read yet");
        assert_eq!(changes_line(Some(&Totals::default())), "No changes");
    }

    #[test]
    fn a_plan_and_its_refusals_have_their_own_sentences() {
        let plan = ShipPlan::from_json(&json!({"planId": "pl1", "canShip": false, "blockers": [{"code": "dirty", "message": "Two files are not saved"}, {}], "steps": [{"n": 1, "title": "Tag", "command": "git tag v1"}, {"n": 2, "title": "Watch the release", "kind": "wait"}]})).unwrap();
        assert_eq!(plan.blockers, vec![("dirty".to_owned(), "Two files are not saved".to_owned()), (String::new(), "Something is in the way".to_owned())]);
        assert!(!plan.version_needed());
        assert_eq!((plan.steps[0].command.as_deref(), plan.steps[1].kind.as_str()), (Some("git tag v1"), "wait"));
        assert!(ShipPlan::from_json(&json!({"canShip": true})).is_none());
        assert_eq!(stale_reason("tree_changed"), Some("Files changed after the plan was made, so nothing was shipped."));
        assert_eq!(stale_reason("other"), None);
        assert_eq!((name_problem("  "), name_problem(&"x".repeat(61)), name_problem(" Bird log ")), (Some("Give it a name"), Some("Keep the name under 60 characters"), None));
        assert!(version_ok("1.0.0") && version_ok(" 12.3.45 ") && !version_ok("1.0") && !version_ok("1.0.x") && !version_ok("1..0"));
    }

    #[test]
    fn a_plain_folder_offers_no_ship_until_it_has_a_repository_checks_or_a_ship() {
        let base = || json!({"state": "ready_to_ship", "changes": {"files": 3}, "checks": {"status": "unknown", "source": "none"}});
        let plain = project(base());
        assert!(!offers_ship(&plain));
        assert_ne!(state_line(&plain, 0, 0).0, "Ready to ship");
        for more in [
            json!({"repo": {"source": "other", "fullName": "someone/thing"}}),
            json!({"checks": {"status": "unknown", "source": "command"}}),
            json!({"lastShipped": {"version": "1.0.0", "at": 5}}),
            json!({"ship": {"id": "s1", "status": "running", "steps": []}}),
            json!({"ship": {"id": "s1", "status": "failed", "steps": []}}),
        ] {
            let mut v = base();
            for (k, val) in more.as_object().unwrap() {
                v[k] = val.clone();
            }
            let p = project(v.clone());
            assert!(offers_ship(&p), "{v}");
            assert!(state_line(&p, 0, 0).0.starts_with("Ready to ship") || p.ship.as_ref().is_some_and(ShipRun::running), "{v}");
        }
        // A repo entry without a name is not a repository.
        let mut v = base();
        v["repo"] = json!({});
        assert!(!offers_ship(&project(v)));
    }

    #[test]
    fn the_line_above_the_message_box_is_only_there_while_shipping() {
        let line = |v: Value| chat_line(&project(v), 0, 0);
        let checks = json!({"status": "passed", "source": "command"});
        // Changes, checks and "Ready to ship" are not said in the chat.
        assert_eq!(line(json!({"changes": {"files": 3}, "checks": {"status": "running", "source": "command"}})), None);
        assert_eq!(line(json!({"changes": {"files": 3}, "checks": {"status": "failed", "source": "command"}, "state": "needs_you"})), None);
        assert_eq!(line(json!({"changes": {"files": 3}, "checks": checks, "state": "ready_to_ship"})), None);
        // A run that ended is not shipping.
        assert_eq!(line(json!({"state": "needs_you", "checks": checks, "ship": {"id": "s1", "status": "failed", "steps": []}})), None);
        let running = json!({"state": "working", "checks": checks, "ship": {"id": "s1", "status": "running", "steps": [{"id": "a", "status": "done"}, {"id": "b", "status": "running"}, {"id": "c", "status": "pending"}]}});
        assert_eq!(line(running.clone()).as_deref(), Some("Shipping · step 2 of 3"));
        assert!(!stopping(&project(running)));
        assert!(stopping(&project(json!({"state": "working", "ship": {"id": "s1", "status": "running", "stopRequested": true, "steps": []}}))));
    }

    #[test]
    fn a_project_page_lists_what_is_at_work_or_waits_first_then_the_newest() {
        let chat = |id: &str, project: Option<&str>, at: i64| ChatSummary { id: id.into(), project_id: project.map(str::to_owned), updated_at: at, ..ChatSummary::default() };
        let page = vec![chat("a", Some("p1"), 1), chat("gone", Some("p1"), 2), chat("old", Some("p1"), 0)];
        let list = vec![chat("a", Some("p1"), 9), chat("b", Some("p1"), 5), chat("gone", Some("p2"), 7), chat("plain", None, 8)];
        assert_eq!(page_chats(&page, &list, "p1", &Default::default()).iter().map(|c| c.id.as_str()).collect::<Vec<_>>(), vec!["a", "b", "old"]);
        // The newest status counts, not the one of the list; a question is as good as work.
        let list = vec![
            chat("a", Some("p1"), 9),
            ChatSummary { running: true, ..chat("b", Some("p1"), 5) },
            ChatSummary { running: true, inbox: crate::inbox::Mark::from_json(Some(&json!({"state": "needs_you", "reason": "approval"}))), ..chat("c", Some("p1"), 3) },
            ChatSummary { unread: true, ..chat("d", Some("p1"), 7) },
        ];
        let order = |heard: &[(&str, &str)]| page_chats(&[], &list, "p1", &heard.iter().map(|(a, b)| (a.to_string(), b.to_string())).collect()).iter().map(|c| c.id.clone()).collect::<Vec<_>>();
        assert_eq!(order(&[]), ["b", "c", "a", "d"]);
        assert_eq!(order(&[("b", "idle"), ("d", "streaming")]), ["d", "c", "a", "b"]);
    }

    #[test]
    fn a_failed_download_and_the_agents_file_are_read() {
        let p = Project::from_json(&json!({"id": "a", "state": "needs_you", "clone": {"status": "failed", "message": "GitHub closed the line."}, "agents": {"exists": true, "lines": 12, "version": "v1"}})).unwrap();
        assert!(p.download_failed() && !p.has_files());
        assert_eq!((p.download_note.as_deref(), p.agents.clone()), (Some("GitHub closed the line."), Some((12, "v1".to_owned()))));
        let none = Project::from_json(&json!({"id": "a", "agents": {"exists": false, "version": "none"}})).unwrap();
        assert_eq!((none.agents, none.download), (None, None));
    }

    #[test]
    fn a_test_build_is_offered_only_with_a_web_address() {
        let build = |v: Value| Checks::from_json(&json!({ "testBuild": v })).test_build;
        let ready = build(json!({"status": "ready", "version": "1.2", "installUrl": "https://example.org/a.apk", "url": "https://example.org/run"}));
        assert_eq!((ready.line().unwrap().0.as_str(), ready.url.as_deref()), ("Test build 1.2", Some("https://example.org/a.apk")));
        for bad in ["file:///etc/passwd", "javascript:alert(1)", "https://ada:secret@example.org/a", "x"] {
            assert_eq!(build(json!({"status": "ready", "installUrl": bad})).url, None, "{bad}");
        }
        assert_eq!(build(json!({"status": "unknown"})).line(), None);
        assert_eq!(build(json!({"status": "failed", "message": "No SDK"})).line().unwrap(), ("No SDK".to_owned(), Tone::Bad));
        assert!(build(json!({"command": "make apk", "accepted": false})).needs_accept());
    }

    #[test]
    fn the_servers_word_for_a_reason_is_not_shown() {
        assert!(checks_reason("not_set_up").unwrap().contains("No checks are set up"));
        assert_eq!(checks_reason("some_new_word"), None);
    }

    #[test]
    fn the_steps_of_a_ship_stay_when_the_list_is_read_again() {
        let ship = |status: &str, steps: Value| json!({ "id": "r1", "status": status, "steps": steps });
        let one = |ship: Value| Project::from_json(&json!({ "id": "a", "name": "A", "state": "working", "ship": ship })).unwrap();
        let held = Projects::new("home", vec![one(ship("running", json!([{ "id": "s1", "label": "Build", "status": "running" }])))]);
        // The connection was gone while it ended.
        let (now, ask) = Projects::after(&held, "home", vec![one(ship("done", json!([])))]);
        let run = now.list[0].ship.clone().unwrap();
        assert_eq!((run.status.as_str(), run.steps.len()), ("done", 1), "the news, and the steps held");
        assert_eq!(ask, ["a"], "what went by unheard is asked for");
        let (again, ask) = Projects::after(&now, "home", vec![one(ship("done", json!([])))]);
        assert_eq!((again.list[0].ship.as_ref().unwrap().steps.len(), ask.len()), (1, 0), "a run that is over is not asked for each time");
        assert!(Projects::after(&held, "work", vec![one(ship("done", json!([])))]).0.list[0].ship.as_ref().unwrap().steps.is_empty(), "another profile's are not");
    }
}
