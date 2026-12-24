//! Work steps in plain words.

use serde_json::Value;

use crate::json::JsonExt;
use crate::transcript::{Step, StepState};

fn short(s: &str, max: usize) -> String {
    let one_line = s.lines().next().unwrap_or("").trim();
    if one_line.chars().count() > max {
        format!("{}…", one_line.chars().take(max).collect::<String>().trim_end())
    } else {
        one_line.to_owned()
    }
}

fn file_name(path: &str) -> String {
    path.trim_end_matches('/').rsplit('/').next().unwrap_or(path).to_owned()
}

fn host(url: &str) -> String {
    let rest = url.split("://").nth(1).unwrap_or(url);
    let host = rest.split(['/', '?', '#']).next().unwrap_or(rest);
    host.strip_prefix("www.").unwrap_or(host).to_owned()
}

fn arg<'a>(args: &'a Value, keys: &[&str]) -> Option<&'a str> {
    keys.iter().find_map(|k| args.str_at(k)).filter(|s| !s.trim().is_empty())
}

/// One line for a step: what it did (or is doing), never the tool's internal name when a plain
/// word exists, never raw JSON.
pub fn step_line(step: &Step) -> String {
    let running = step.state == StepState::Running;
    let a = &step.args;
    let pick = |doing: &str, done: &str| if running { doing.to_owned() } else { done.to_owned() };
    let with = |verb: String, what: Option<String>| match what {
        Some(w) if !w.is_empty() => format!("{verb} {w}"),
        _ => verb,
    };
    let name = step.name.to_ascii_lowercase();
    let line = match name.as_str() {
        "bash" | "shell" | "exec" => pick("Running a command", "Ran a command"),
        "read" | "read_file" => with(pick("Reading", "Read"), arg(a, &["path", "file_path", "file"]).map(file_name)),
        "write" | "write_file" => with(pick("Writing", "Wrote"), arg(a, &["path", "file_path", "file"]).map(file_name)),
        "edit" | "multiedit" | "edit_file" => with(pick("Editing", "Edited"), arg(a, &["path", "file_path", "file"]).map(file_name)),
        "grep" | "find" | "glob" | "search" => with(pick("Searching", "Searched"), arg(a, &["pattern", "query", "glob"]).map(|q| format!("· {}", short(q, 40)))),
        "ls" => pick("Listing files", "Listed files"),
        "web_search" | "websearch" => with(pick("Searching the web", "Searched the web"), arg(a, &["query", "q"]).map(|q| format!("· {}", short(q, 40)))),
        "web_fetch" | "webfetch" | "fetch" => with(pick("Reading", "Read"), arg(a, &["url"]).map(host)),
        "task" | "agent" | "subagent" => pick("Working with a subagent", "Worked with a subagent"),
        _ => {
            let words = step.name.replace(['_', '-'], " ");
            let words = words.trim();
            if words.is_empty() {
                pick("Working", "Worked")
            } else {
                capital(words)
            }
        }
    };
    if step.state == StepState::Failed {
        format!("{line} · failed")
    } else {
        line
    }
}

/// All of a command, as it ran.
pub fn step_command(step: &Step) -> Option<&str> {
    match step.name.to_ascii_lowercase().as_str() {
        "bash" | "shell" | "exec" => arg(&step.args, &["command", "cmd"]).map(str::trim_end),
        _ => None,
    }
}

/// The detail under a step: the command for a command, else nothing.
pub fn step_detail(step: &Step) -> Option<String> {
    match step.name.to_ascii_lowercase().as_str() {
        "bash" | "shell" | "exec" => arg(&step.args, &["command", "cmd"]).map(|c| short(c, 200)),
        _ => None,
    }
}

/// `words` with a capital first letter, in any alphabet.
pub fn capital(words: &str) -> String {
    let mut letters = words.chars();
    letters.next().map(|c| c.to_uppercase().collect::<String>() + letters.as_str()).unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn step(name: &str, args: Value, state: StepState) -> Step {
        Step { call_id: "c".into(), name: name.into(), args, state, result: String::new() }
    }

    #[test]
    fn steps_read_in_plain_words() {
        assert_eq!(step_line(&step("bash", json!({"command": "ls"}), StepState::Running)), "Running a command");
        assert_eq!(step_line(&step("bash", json!({"command": "ls"}), StepState::Done)), "Ran a command");
        assert_eq!(step_line(&step("read", json!({"path": "app/screens/RecipePage.kt"}), StepState::Done)), "Read RecipePage.kt");
        assert_eq!(step_line(&step("edit", json!({"file_path": "model/Amounts.kt"}), StepState::Running)), "Editing Amounts.kt");
        assert_eq!(step_line(&step("web_search", json!({"query": "bin collection day"}), StepState::Done)), "Searched the web · bin collection day");
        assert_eq!(step_line(&step("web_fetch", json!({"url": "https://www.example.org/page?x=1"}), StepState::Done)), "Read example.org");
        assert_eq!(step_line(&step("grep", json!({"pattern": "servings"}), StepState::Done)), "Searched · servings");
    }

    #[test]
    fn unknown_tools_get_their_name_as_words_and_failures_say_so() {
        assert_eq!(step_line(&step("calendar_add", json!({}), StepState::Done)), "Calendar add");
        assert_eq!(step_line(&step("", Value::Null, StepState::Running)), "Working");
        assert_eq!(step_line(&step("éteindre_lampe", json!({}), StepState::Done)), "Éteindre lampe");
        assert_eq!(step_line(&step("灯", json!({}), StepState::Done)), "灯");
        assert_eq!(step_line(&step("bash", json!({}), StepState::Failed)), "Ran a command · failed");
        assert_eq!(step_line(&step("read", json!({"path": 7}), StepState::Done)), "Read");
    }

    #[test]
    fn a_command_is_told_whole() {
        let s = step("bash", json!({"command": "test a == b\n  echo \"->\"\n"}), StepState::Done);
        assert_eq!(step_command(&s), Some("test a == b\n  echo \"->\""));
        assert_eq!(step_command(&step("read", json!({"command": "x"}), StepState::Done)), None);
    }

    #[test]
    fn only_commands_have_a_detail_line() {
        assert_eq!(step_detail(&step("bash", json!({"command": "rm notes/old-draft.txt\nsecond line"}), StepState::Done)).as_deref(), Some("rm notes/old-draft.txt"));
        assert_eq!(step_detail(&step("read", json!({"path": "a"}), StepState::Done)), None);
    }
}
