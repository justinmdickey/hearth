//! What the desktop says while a chat is not being looked at. No GTK: the rules are here so
//! they can be tested, the app only hands the result to the desktop.
//!
//! An approval's notification offers Open and Deny. Allow is there only for a whole shell
//! command, by [`crate::approval::note_may_allow`], the phone's rule and one of the desktop's. Anything else is opened in the chat, where the exact text can be read.

use std::collections::HashSet;

use crate::api::ChatSummary;
use crate::approval;
use crate::markdown::{self, MdBlock};
use crate::projects::{CheckStatus, Project};
use crate::questions::{self, Asked};
use crate::reminders::Waiting;
use crate::transcript::Approval;

/// A notification for one question of one chat.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Note {
    /// One per question: a second notification with the same key replaces the first.
    pub key: String,
    pub title: String,
    /// The command itself when `allow`, else the headline. Never a cut or disguised text.
    pub body: String,
    /// Whether the notification may offer Allow.
    pub allow: bool,
    pub profile: String,
    pub chat: String,
    pub session: String,
    pub approval: String,
    /// The answers of a question, as its buttons, and whether Open is a button beside them.
    pub answers: Vec<String>,
    pub open: bool,
}

impl Note {
    /// The body as the desktop gets it. Many read it as markup, so what markup is made of is
    /// written out: an answer or a headline is drawn as it is, never as tags.
    pub fn for_desktop(&self) -> String {
        self.body.replace('&', "&amp;").replace('<', "&lt;").replace('>', "&gt;")
    }
}

/// "Recipe box needs your OK", or the app's name for a chat outside a project.
pub fn approval_title(project: Option<&str>) -> String {
    match project.map(str::trim).filter(|p| !p.is_empty()) {
        Some(p) => format!("{} needs your OK", approval::visible(p).replace('\n', " ")),
        None => "Hearth needs your OK".to_owned(),
    }
}

/// The notification of one question. `None` for anything that is not a yes-or-no question:
/// a choice or a text box is answered in the chat.
pub fn approval_note(profile: &str, chat: &ChatSummary, session: &str, project: Option<&str>, a: &Approval) -> Note {
    let allow = a.method == "confirm" && approval::note_may_allow(a);
    let headline = match a.connector.as_ref().and_then(|c| c.title()) {
        Some(tool) => format!("Use a connector: {tool}"),
        None => approval::visible(&approval::headline(&a.title)).replace('\n', " "),
    };
    Note {
        key: format!("approval:{session}:{}", a.id),
        title: approval_title(project),
        body: if allow { approval::note_text(&a.message) } else { headline },
        allow,
        profile: profile.to_owned(),
        chat: chat.id.clone(),
        session: session.to_owned(),
        approval: a.id.clone(),
        ..Note::default()
    }
}

/// "Recipe box has a question", or the app's name for a chat outside a project.
fn question_title(project: Option<&str>) -> String {
    let name = project.map(str::trim).filter(|p| !p.is_empty()).map(|p| approval::visible(p).replace('\n', " "));
    format!("{} has a question", name.as_deref().unwrap_or("Hearth"))
}

/// The notification of a question an agent waits with. `why`: the last answer did not go.
pub fn question_note(asked: &Asked, session: &str, project: Option<&str>, why: Option<&str>) -> Note {
    let (answers, open) = questions::note_buttons(&asked.q.answers);
    Note {
        key: format!("question:{}", asked.q.id),
        title: question_title(project),
        body: questions::note_text(&asked.q, why),
        profile: asked.profile.clone(),
        chat: asked.q.chat.clone(),
        session: session.to_owned(),
        approval: asked.q.id.clone(),
        answers: answers.to_vec(),
        open,
        ..Note::default()
    }
}

/// The notification of a reminder: its own words, whole. The newest of a chat takes the place of
/// the one before.
pub fn reminder_note(w: &Waiting, now: i64, offset_at: &dyn Fn(i64) -> i64) -> Note {
    Note {
        key: format!("reminder:{}", w.chat.id),
        title: "Reminder".to_owned(),
        body: w.reminder.words(now, offset_at),
        profile: w.chat.profile.clone(),
        chat: w.chat.id.clone(),
        session: w.chat.session_id.clone(),
        approval: "reminder".to_owned(),
        ..Note::default()
    }
}

/// What takes its place when an answer from it came too late.
pub fn question_over(note: &Note, line: &str) -> Note {
    Note { key: format!("question-settled:{}", note.approval), body: line.to_owned(), answers: Vec::new(), open: false, ..note.clone() }
}

/// Whether a question may be denied from its notification: only a yes-or-no one has a "no".
pub fn may_deny(a: &Approval) -> bool {
    a.method == "confirm"
}

/// Which questions have been said already, so each is said once.
#[derive(Debug, Default)]
pub struct Said {
    keys: HashSet<String>,
}

impl Said {
    /// The notes to show now: every question not said before, unless its chat is the one
    /// being looked at (`looking`: the window is in front and shows this session).
    pub fn fresh(&mut self, looking: bool, notes: Vec<Note>) -> Vec<Note> {
        if looking {
            return Vec::new();
        }
        notes.into_iter().filter(|n| self.keys.insert(n.key.clone())).collect()
    }

    /// The session asks nothing any more: the keys of its notes, to take them down.
    pub fn settled(&mut self, session: &str) -> Vec<String> {
        let prefix = format!("approval:{session}:");
        let gone: Vec<String> = self.keys.iter().filter(|k| k.starts_with(&prefix)).cloned().collect();
        // The keys stay known: an answered question that is told again is not said again.
        gone
    }
}

// ---- A finished answer. The phone's rules (its NotifyLogic and RunWatcher), ported.

/// The server's test-chat rule: the name, ignoring leading spaces and case, starts with
/// `test-` or `e2e-` or is exactly `test` or `e2e`.
pub fn is_test(name: &str) -> bool {
    let n = name.trim_start().to_lowercase();
    n.starts_with("test-") || n.starts_with("e2e-") || n.trim() == "test" || n.trim() == "e2e"
}

/// Whether a finished run of `chat` may be said. Only the chat last opened here and
/// automation chats; never a test chat, and never one the server does not list (`None`).
pub fn may_say_done(chat: Option<&ChatSummary>, current: Option<&str>) -> bool {
    let Some(chat) = chat else { return false };
    // A snoozed chat was put away on purpose: it says nothing before its time.
    // The run ended because the agent asked something: the question is what is said, not "finished".
    if is_test(&chat.title) || chat.inbox.as_ref().is_some_and(|m| m.state == "snoozed" || m.reason == "question") {
        return false;
    }
    current == Some(chat.id.as_str()) || chat.kind == "auto"
}

/// A profile's quiet hours as the server gives them ("22:00" to "07:00").
#[derive(Clone, Debug, PartialEq, Eq, Default)]
pub struct Quiet {
    pub from: String,
    pub to: String,
}

fn minute_of(s: &str) -> Option<u32> {
    let mut parts = s.trim().split(':');
    let (h, m) = (parts.next()?.parse::<u32>().ok()?, parts.next()?.parse::<u32>().ok()?);
    (h < 24 && m < 60).then_some(h * 60 + m)
}

impl Quiet {
    /// `from` is included, `to` is not; 22:00 to 07:00 wraps past midnight; equal or
    /// unreadable times mean never. `now` is the minute of the day.
    pub fn contains(&self, now: u32) -> bool {
        let (Some(a), Some(b)) = (minute_of(&self.from), minute_of(&self.to)) else { return false };
        match a.cmp(&b) {
            std::cmp::Ordering::Equal => false,
            std::cmp::Ordering::Less => now >= a && now < b,
            std::cmp::Ordering::Greater => now >= a || now < b,
        }
    }
}

/// A profile's notification settings. Missing ones mean on, with no quiet hours.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ProfileNotes {
    pub enabled: bool,
    pub quiet: Option<Quiet>,
}

impl Default for ProfileNotes {
    fn default() -> Self {
        ProfileNotes { enabled: true, quiet: None }
    }
}

impl ProfileNotes {
    pub fn from_json(profile: &serde_json::Value) -> ProfileNotes {
        let n = profile.get("notifications");
        let quiet = n.and_then(|n| n.get("quietHours")).filter(|q| q.is_object()).map(|q| {
            let s = |k: &str| q.get(k).and_then(|v| v.as_str()).unwrap_or("").to_owned();
            Quiet { from: s("from"), to: s("to") }
        });
        ProfileNotes { enabled: n.and_then(|n| n.get("enabled")).and_then(|v| v.as_bool()) != Some(false), quiet }
    }

    /// True when a "finished" notice stays silent at minute-of-day `now`: the profile has
    /// them off, or it is inside quiet hours. Questions never ask this.
    pub fn silent_at(&self, now: u32) -> bool {
        !self.enabled || self.quiet.as_ref().is_some_and(|q| q.contains(now))
    }
}

/// Pango markup back to the plain text it shows.
fn unmarked(markup: &str) -> String {
    let mut out = String::new();
    let mut in_tag = false;
    for c in markup.chars() {
        match c {
            '<' => in_tag = true,
            '>' if in_tag => in_tag = false,
            _ if !in_tag => out.push(c),
            _ => {}
        }
    }
    out.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'").replace("&amp;", "&")
}

/// What a finished answer says in its notification: its first sentence with the markup
/// removed, at most 140 characters. An answer with no sentence names what it holds
/// ("Table", "Code and table"); an empty one says nothing.
pub fn summary(answer: &str) -> String {
    if answer.trim().is_empty() {
        return String::new();
    }
    let blocks = markdown::parse(answer);
    let sentences = |headings: bool| {
        let mut out: Vec<String> = Vec::new();
        let mut add = |markup: &str| {
            let t = unmarked(markup).trim().to_owned();
            if let Some(last) = t.chars().last() {
                out.push(if ".!?:".contains(last) { t } else { format!("{t}.") });
            }
        };
        for b in &blocks {
            match b {
                MdBlock::Para(t) | MdBlock::Quote(t) => add(t),
                MdBlock::Heading(_, t) if headings => add(t),
                MdBlock::List { items, .. } => items.iter().for_each(|i| add(i)),
                _ => {}
            }
        }
        out.join(" ").split_whitespace().collect::<Vec<_>>().join(" ")
    };
    let mut text = sentences(false);
    if text.is_empty() {
        text = sentences(true);
    }
    if !text.is_empty() {
        // The first sentence: up to the first . ! or ? that ends a word.
        let chars: Vec<char> = text.chars().collect();
        let end = (0..chars.len()).find(|&i| i > 0 && ".!?".contains(chars[i]) && chars.get(i + 1).is_none_or(|c| c.is_whitespace()));
        let first: String = match end {
            Some(i) => chars[..=i].iter().collect(),
            None => text,
        };
        return first.chars().take(140).collect();
    }
    let mut names: Vec<&str> = Vec::new();
    for b in &blocks {
        let name = match b {
            MdBlock::Table { .. } => "table",
            MdBlock::Code { .. } => "code",
            _ => continue,
        };
        if !names.contains(&name) {
            names.push(name);
        }
    }
    let label = match names.as_slice() {
        [] => return "Reply".to_owned(),
        [one] => (*one).to_owned(),
        [first @ .., last] => format!("{} and {last}", first.join(", ")),
    };
    let mut c = label.chars();
    c.next().map(|f| f.to_uppercase().collect::<String>() + c.as_str()).unwrap_or_default()
}

/// Title and text when a run ends. In a project with changed files it says what the checks
/// say, and never calls them passed unless the server did; anywhere else it is the first
/// sentence of the answer.
pub fn done_text(project: Option<&Project>, answer: &str) -> (String, String) {
    let Some(p) = project.filter(|p| !p.name.trim().is_empty()) else { return ("Hearth".to_owned(), answer.to_owned()) };
    let name = approval::visible(&p.name).replace('\n', " ");
    let n = p.changes.as_ref().map(|c| c.files).unwrap_or(0);
    if n <= 0 {
        return (format!("{name} is done"), answer.to_owned());
    }
    let files = if n == 1 { "1 file changed.".to_owned() } else { format!("{n} files changed.") };
    match p.checks.status {
        CheckStatus::Passed => (format!("{name} is ready to ship"), format!("{files} Checks passed.")),
        CheckStatus::Failed => (format!("{name}: checks failed"), p.checks.summary.clone().filter(|s| !s.trim().is_empty()).unwrap_or(format!("{files} Checks failed."))),
        CheckStatus::Running => (format!("{name} is done"), format!("{files} Checks running.")),
        CheckStatus::Unknown if p.checks.source == "none" => (format!("{name} is ready to ship"), format!("{files} No checks are set up.")),
        CheckStatus::Unknown => (format!("{name} is done"), format!("{files} Checks haven’t run yet.")),
    }
}

/// The notification for a finished run. It offers Open only. An automation's chat is titled
/// with the chat's own name.
pub fn done_note(chat: &ChatSummary, session: &str, project: Option<&Project>, answer: &str) -> Note {
    let said = summary(answer);
    let (title, body) = if chat.inbox.as_ref().is_some_and(|m| m.failed()) {
        (project.map(|p| approval::visible(&p.name)).unwrap_or_else(|| "Hearth".to_owned()), "Failed".to_owned())
    } else if chat.kind == "auto" {
        (if chat.title.trim().is_empty() { "Automation".to_owned() } else { approval::visible(&chat.title).replace('\n', " ") }, said)
    } else {
        done_text(project, &said)
    };
    Note {
        key: format!("done:{session}"),
        title,
        body: if body.is_empty() { "Finished".to_owned() } else { body },
        allow: false,
        profile: chat.profile.clone(),
        chat: chat.id.clone(),
        session: session.to_owned(),
        approval: "done".to_owned(),
        ..Note::default()
    }
}

/// What a press on a notification carries, as one text (the desktop hands back a string).
pub fn target(n: &Note) -> String {
    target_with(n, "")
}

/// The same for the button of an answer.
pub fn target_with(n: &Note, answer: &str) -> String {
    serde_json::json!({"profile": n.profile, "chat": n.chat, "session": n.session, "approval": n.approval, "key": n.key, "answer": answer}).to_string()
}

/// The answer in [`target_with`].
pub fn read_answer(text: &str) -> Option<String> {
    let v: serde_json::Value = serde_json::from_str(text).ok()?;
    v.get("answer").and_then(|a| a.as_str()).filter(|a| !a.is_empty()).map(str::to_owned)
}

/// Reads [`target`] back: (profile, chat, session, approval, key). `None` for anything else.
pub fn read_target(text: &str) -> Option<(String, String, String, String, String)> {
    let v: serde_json::Value = serde_json::from_str(text).ok()?;
    let s = |k: &str| v.get(k).and_then(|x| x.as_str()).filter(|x| !x.is_empty()).map(str::to_owned);
    Some((s("profile")?, s("chat")?, s("session")?, s("approval")?, s("key")?))
}

#[cfg(test)]
mod question_tests {
    use super::*;
    use crate::questions::Question;

    #[test]
    fn a_question_is_answered_from_its_notification_and_a_late_answer_says_what_was_chosen() {
        let q = Question { id: "q".into(), chat: "c".into(), question: "Which?".into(), answers: vec!["A\"".into(), "B".into()], status: "pending".into(), ..Question::default() };
        let asked = Asked { profile: "work".into(), q };
        let note = question_note(&asked, "s", Some("Recipe box"), None);
        assert_eq!((note.title.as_str(), note.body.as_str(), note.open), ("Recipe box has a question", "Which?", false));
        assert_eq!(question_note(&asked, "s", None, None).title, "Hearth has a question");
        let target = target_with(&note, &note.answers[0]);
        assert_eq!(read_answer(&target).as_deref(), Some("A\""));
        assert_eq!(read_target(&target).unwrap().4, note.key);
        assert_eq!(read_answer(&super::target(&note)), None);
        let over = question_over(&note, "Answer: B");
        assert!(over.answers.is_empty() && over.key != note.key && over.body == "Answer: B");
    }

    #[test]
    fn a_run_that_ended_with_a_question_is_not_said_as_finished() {
        let mark = |reason: &str| crate::inbox::Mark { state: "needs_you".into(), reason: reason.into(), ..Default::default() };
        let chat = |reason: &str| ChatSummary { id: "a".into(), inbox: Some(mark(reason)), ..ChatSummary::default() };
        assert!(!may_say_done(Some(&chat("question")), Some("a")));
        assert!(may_say_done(Some(&chat("failed")), Some("a")));
    }
}

#[cfg(test)]
mod done_tests {
    use super::*;

    fn chat(id: &str, title: &str, kind: &str) -> ChatSummary {
        ChatSummary { id: id.into(), title: title.into(), kind: kind.into(), profile: "personal".into(), ..ChatSummary::default() }
    }

    #[test]
    fn only_the_current_chat_and_automations_say_done_and_never_a_test_chat() {
        let a = chat("a", "Week plan", "chat");
        assert!(may_say_done(Some(&a), Some("a")));
        assert!(!may_say_done(Some(&a), Some("b")), "another plain chat stays silent");
        assert!(!may_say_done(Some(&a), None));
        assert!(may_say_done(Some(&chat("m", "Morning brief", "auto")), Some("a")));
        assert!(!may_say_done(None, Some("a")), "a chat the server does not list");
        for name in ["test-run", " E2E-flow", "test", "e2e "] {
            assert!(!may_say_done(Some(&chat("a", name, "chat")), Some("a")), "{name}");
            assert!(!may_say_done(Some(&chat("a", name, "auto")), Some("a")), "{name}");
        }
        assert!(may_say_done(Some(&chat("a", "testing the oven", "chat")), Some("a")));
    }

    #[test]
    fn quiet_hours_wrap_midnight_and_off_is_silent() {
        let q = Quiet { from: "22:00".into(), to: "07:00".into() };
        assert!(q.contains(22 * 60) && q.contains(23 * 60 + 59) && q.contains(0) && q.contains(6 * 60 + 59));
        assert!(!q.contains(7 * 60) && !q.contains(12 * 60) && !q.contains(21 * 60 + 59));
        let day = Quiet { from: "09:00".into(), to: "17:00".into() };
        assert!(day.contains(9 * 60) && !day.contains(17 * 60) && !day.contains(8 * 60 + 59));
        assert!(!Quiet { from: "08:00".into(), to: "08:00".into() }.contains(8 * 60));
        assert!(!Quiet { from: "soon".into(), to: "07:00".into() }.contains(60));
        let p = ProfileNotes::from_json(&serde_json::json!({"notifications": {"enabled": true, "quietHours": {"from": "22:00", "to": "07:00"}}}));
        assert!(p.silent_at(23 * 60) && !p.silent_at(12 * 60));
        assert!(ProfileNotes::from_json(&serde_json::json!({"notifications": {"enabled": false}})).silent_at(12 * 60));
        assert!(!ProfileNotes::from_json(&serde_json::json!({})).silent_at(0), "missing means on");
    }

    #[test]
    fn the_summary_is_the_first_sentence_without_markup() {
        assert_eq!(summary("# Plan\n\nThe **oven** goes to 220 degrees. Then wait."), "The oven goes to 220 degrees.");
        assert_eq!(summary("- first thing\n- second"), "first thing.");
        assert_eq!(summary("Version 1.2 is out! More below."), "Version 1.2 is out!");
        assert_eq!(summary("# Only a heading"), "Only a heading.");
        assert_eq!(summary("```sh\nls\n```"), "Code");
        assert_eq!(summary("| a | b |\n|---|---|\n| 1 | 2 |\n\n```\nx\n```"), "Table and code");
        assert_eq!(summary("  "), "");
        assert_eq!(summary(&"word ".repeat(100)).chars().count(), 140);
        assert_eq!(summary("a < b & c"), "a < b & c.");
    }

    #[test]
    fn a_project_run_says_what_the_checks_say() {
        use crate::projects::{CheckSummary, Totals};
        let project = |files: i64, status: CheckStatus, source: &str, summary: Option<&str>| {
            let mut p = Project::from_json(&serde_json::json!({"id": "p", "name": "Recipe box"})).unwrap();
            p.changes = Some(Totals { files, additions: 1, deletions: 0 });
            p.checks = CheckSummary { status, source: source.into(), summary: summary.map(str::to_owned) };
            p
        };
        let t = |p: &Project| done_text(Some(p), "Done.");
        assert_eq!(done_text(None, "Done."), ("Hearth".into(), "Done.".into()));
        assert_eq!(t(&project(0, CheckStatus::Passed, "agents", None)), ("Recipe box is done".into(), "Done.".into()));
        assert_eq!(t(&project(1, CheckStatus::Passed, "agents", None)), ("Recipe box is ready to ship".into(), "1 file changed. Checks passed.".into()));
        assert_eq!(t(&project(3, CheckStatus::Failed, "agents", Some("2 tests failed"))), ("Recipe box: checks failed".into(), "2 tests failed".into()));
        assert_eq!(t(&project(3, CheckStatus::Failed, "agents", None)).1, "3 files changed. Checks failed.");
        assert_eq!(t(&project(2, CheckStatus::Running, "agents", None)), ("Recipe box is done".into(), "2 files changed. Checks running.".into()));
        assert_eq!(t(&project(2, CheckStatus::Unknown, "none", None)), ("Recipe box is ready to ship".into(), "2 files changed. No checks are set up.".into()));
        assert_eq!(t(&project(2, CheckStatus::Unknown, "agents", None)), ("Recipe box is done".into(), "2 files changed. Checks haven’t run yet.".into()));
        // The note itself: Open only, "Finished" when the answer says nothing.
        let c = chat("a", "Week plan", "chat");
        let n = done_note(&c, "s-1", None, "");
        assert_eq!((n.title.as_str(), n.body.as_str(), n.allow, n.key.as_str()), ("Hearth", "Finished", false, "done:s-1"));
        let auto = done_note(&chat("m", "Morning brief", "auto"), "s-2", None, "Rain until noon. Take a coat.");
        assert_eq!((auto.title.as_str(), auto.body.as_str()), ("Morning brief", "Rain until noon."));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ask(tool: Option<&str>, message: &str, truncated: bool) -> Approval {
        Approval { id: "q1".into(), method: "confirm".into(), title: "Hearth wants to: run a command".into(), message: message.into(), truncated, detail_length: None, tool: tool.map(str::to_owned), connector: None, options: Vec::new() }
    }

    fn chat() -> ChatSummary {
        ChatSummary { id: "chat-1".into(), ..ChatSummary::default() }
    }

    #[test]
    fn allow_is_offered_only_for_a_whole_shell_command() {
        let n = approval_note("personal", &chat(), "s1", None, &ask(Some("bash"), "ls -la notes", false));
        assert!(n.allow);
        assert_eq!(n.body, "ls -la notes", "the notification shows the command itself");
        assert_eq!(n.title, "Hearth needs your OK");
        let n = approval_note("personal", &chat(), "s1", None, &ask(Some("bash"), "ls\nrm -r notes", false));
        assert!(n.allow && n.body == "ls \u{2026} 1 more line", "a longer one says how much more there is");
        // Everything else gets Open and Deny, and the headline instead of the text.
        for (tool, message, cut) in [(Some("write"), "notes.txt", false), (None, "ls -la notes", false), (Some("bash"), "ls -la notes", true), (Some("bash"), "ls \u{202e}seton", false), (Some("bash"), "", false)] {
            let n = approval_note("personal", &chat(), "s1", None, &ask(tool, message, cut));
            assert!(!n.allow, "{tool:?} {message:?} {cut}");
            assert_eq!(n.body, "run a command");
        }
        // A choice is not a yes-or-no question: no Allow and no Deny.
        let mut pick = ask(Some("bash"), "ls", false);
        pick.method = "select".into();
        assert!(!approval_note("personal", &chat(), "s1", None, &pick).allow);
        assert!(!may_deny(&pick) && may_deny(&ask(None, "x", false)));
    }

    #[test]
    fn a_projects_chat_is_named_after_the_project() {
        let n = approval_note("work", &chat(), "s1", Some("Recipe box"), &ask(Some("bash"), "make test", false));
        assert_eq!(n.title, "Recipe box needs your OK");
        assert_eq!((n.profile.as_str(), n.chat.as_str(), n.session.as_str(), n.approval.as_str()), ("work", "chat-1", "s1", "q1"));
    }

    #[test]
    fn nothing_is_said_for_the_chat_being_looked_at_and_nothing_twice() {
        let mut said = Said::default();
        let n = approval_note("personal", &chat(), "s1", None, &ask(Some("bash"), "ls", false));
        assert!(said.fresh(true, vec![n.clone()]).is_empty(), "the chat is on screen");
        assert_eq!(said.fresh(false, vec![n.clone()]).len(), 1, "looked away: now it is said");
        assert!(said.fresh(false, vec![n.clone()]).is_empty(), "once");
        assert_eq!(said.settled("s1"), std::slice::from_ref(&n.key));
        assert!(said.settled("s2").is_empty());
    }

    #[test]
    fn a_failed_run_says_so_and_a_snoozed_chat_says_nothing() {
        let mark = |state: &str, reason: &str| crate::inbox::Mark::from_json(Some(&serde_json::json!({"state": state, "reason": reason, "since": 1, "snoozedUntil": 2})));
        let mut c = ChatSummary { inbox: mark("needs_you", "failed"), ..chat() };
        let project = Project { name: "Recipe box".into(), ..Project::default() };
        let n = done_note(&c, "s1", Some(&project), "Half an answer.");
        assert_eq!((n.title.as_str(), n.body.as_str()), ("Recipe box", "Failed"));
        assert_eq!(done_note(&c, "s1", None, "").title, "Hearth");
        assert!(may_say_done(Some(&c), Some("chat-1")));
        c.inbox = mark("snoozed", "");
        assert!(!may_say_done(Some(&c), Some("chat-1")));
    }

    #[test]
    fn a_press_carries_where_to_go() {
        let n = approval_note("work", &chat(), "s1", None, &ask(Some("bash"), "ls", false));
        assert_eq!(read_target(&target(&n)), Some(("work".into(), "chat-1".into(), "s1".into(), "q1".into(), n.key.clone())));
        assert_eq!(read_target("{}"), None);
        assert_eq!(read_target("not json"), None);
    }
}
