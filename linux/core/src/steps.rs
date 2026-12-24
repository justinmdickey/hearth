//! Work steps in plain words.

use serde_json::Value;

use crate::json::JsonExt;
use crate::rich_blocks::{Diff, DiffKind};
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
        "bash" | "shell" | "exec" if step_command(step).is_some_and(tests) => pick("Running tests", "Ran tests"),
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

/// What a tool of this name does right now, when nothing more is known: "Running a command".
pub fn going(tool: &str) -> String {
    step_line(&Step { call_id: String::new(), name: tool.to_owned(), args: Value::Null, state: StepState::Running, result: String::new(), at: (None, None) })
}

/// A command that is nothing but a run of tests, after a change of folder at most.
fn tests(command: &str) -> bool {
    let c = command.trim();
    let c = if c.starts_with("cd ") { c.split_once("&&").or_else(|| c.split_once('\n')).map_or(c, |(_, rest)| rest.trim()) } else { c };
    let runs = ["cargo test", "npm test", "npm run test", "pnpm test", "yarn test", "bun test", "go test", "pytest", "python -m pytest", "python3 -m pytest", "make test", "./gradlew test"];
    !c.contains(['\n', ';', '&', '|']) && runs.iter().any(|r| c.strip_prefix(r).is_some_and(|rest| rest.is_empty() || rest.starts_with(' ')))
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

/// The line under a step's title: what it was about, or nothing.
pub fn about(step: &Step) -> Option<String> {
    let a = &step.args;
    let what = match kind(step) {
        // Where it ran says less than what ran.
        Kind::Command => step_command(step).map(|c| c.split_once('\n').filter(|(first, rest)| first.starts_with("cd ") && !rest.trim().is_empty()).map_or(c, |(_, rest)| rest)),
        Kind::Change | Kind::Read => arg(a, &["path", "file_path", "file", "url"]),
        Kind::Look => arg(a, &["path", "glob"]),
        Kind::Web => arg(a, &["url", "query", "q"]),
        Kind::Other => a.as_object().and_then(|o| o.values().find_map(|v| v.as_str())).filter(|s| !s.trim().is_empty()),
    };
    what.map(|w| crate::approval::visible(&short(w, 200))).filter(|w| !w.is_empty())
}

/// A step as a row of its own: its title, and what it was about under it. Nothing is said twice:
/// what the title holds whole is not under it, and what it could only begin is only under it.
pub fn titled(step: &Step) -> (String, Option<String>) {
    let (title, about) = (step_line(step), about(step));
    let Some(what) = about.as_deref() else { return (title, about) };
    if title.strip_suffix(what).is_some_and(|before| before.ends_with(' ')) {
        return (title, None);
    }
    let cut = title.split_once(" · ").and_then(|(name, said)| said.strip_suffix('…').filter(|begun| what.starts_with(begun.trim_end())).map(|_| name.to_owned()));
    (cut.unwrap_or(title), about)
}

/// What a step did, in kinds that can be counted.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kind {
    Command,
    Change,
    Read,
    Look,
    Web,
    Other,
}

pub fn kind(step: &Step) -> Kind {
    match step.name.to_ascii_lowercase().as_str() {
        "bash" | "shell" | "exec" => Kind::Command,
        "write" | "write_file" | "edit" | "multiedit" | "edit_file" => Kind::Change,
        "read" | "read_file" => Kind::Read,
        "grep" | "find" | "glob" | "search" | "ls" => Kind::Look,
        "web_search" | "websearch" | "web_fetch" | "webfetch" | "fetch" => Kind::Web,
        _ => Kind::Other,
    }
}

/// The file a step changed or read.
pub fn file(step: &Step) -> Option<&str> {
    arg(&step.args, &["path", "file_path", "file"])
}

/// A part of a step that is opened.
#[derive(Clone, Debug, PartialEq)]
pub enum Part {
    Command(String),
    /// What a file lost and got.
    Change(Diff),
    /// All that was written into a file.
    Written(String),
    /// What the tool was asked, when it is none of the above.
    Asked(String),
    Output(String),
}

/// Everything there is to say about a step, whole.
pub fn parts(step: &Step) -> Vec<Part> {
    let a = &step.args;
    let mut out = Vec::new();
    match kind(step) {
        Kind::Command => out.extend(step_command(step).map(|c| Part::Command(c.to_owned()))),
        Kind::Change => {
            let one = std::slice::from_ref(a);
            let edits = a.get("edits").and_then(Value::as_array).map_or(one, Vec::as_slice);
            let mut lines = Vec::new();
            for e in edits {
                let of = |keys: [&str; 3]| keys.iter().find_map(|k| e.str_at(k));
                if let (Some(old), Some(new)) = (of(["oldText", "old_string", "old_text"]), of(["newText", "new_string", "new_text"])) {
                    if !lines.is_empty() {
                        lines.push((DiffKind::Hunk, "…".to_owned()));
                    }
                    lines.extend(changed(old, new));
                }
            }
            if !lines.is_empty() {
                out.push(Part::Change(Diff { title: file(step).map(file_name), lines }));
            } else if let Some(text) = arg(a, &["content", "text"]) {
                out.push(Part::Written(text.to_owned()));
            }
        }
        Kind::Read | Kind::Look | Kind::Web => {}
        Kind::Other => {
            if a.as_object().is_some_and(|o| !o.is_empty()) {
                out.push(Part::Asked(serde_json::to_string_pretty(a).unwrap_or_default()));
            }
        }
    }
    if !step.result.trim().is_empty() {
        out.push(Part::Output(step.result.trim_end().to_owned()));
    }
    out
}

/// The lines of one replacement: what both texts begin and end with stands once.
fn changed(old: &str, new: &str) -> Vec<(DiffKind, String)> {
    let (old, new): (Vec<&str>, Vec<&str>) = (old.lines().collect(), new.lines().collect());
    let start = old.iter().zip(&new).take_while(|(a, b)| a == b).count();
    let end = old[start..].iter().rev().zip(new[start..].iter().rev()).take_while(|(a, b)| a == b).count();
    let line = |sign: &str, kind: DiffKind, all: &[&str]| all.iter().map(|l| (kind, format!("{sign}{l}"))).collect::<Vec<_>>();
    let mut out = line(" ", DiffKind::Context, &old[..start]);
    out.extend(line("-", DiffKind::Del, &old[start..old.len() - end]));
    out.extend(line("+", DiffKind::Add, &new[start..new.len() - end]));
    out.extend(line(" ", DiffKind::Context, &old[old.len() - end..]));
    out
}

/// "9 s", "2 min 14 s", "1 h 5 min"; nothing below a second.
pub fn lasted(ms: i64) -> Option<String> {
    let s = ms / 1000;
    Some(match s {
        ..=0 => return None,
        1..=59 => format!("{s} s"),
        60..=3599 if s % 60 == 0 => format!("{} min", s / 60),
        60..=3599 => format!("{} min {} s", s / 60, s % 60),
        _ if s % 3600 < 60 => format!("{} h", s / 3600),
        _ => format!("{} h {} min", s / 3600, s % 3600 / 60),
    })
}

/// How long a step took, when both ends are known.
pub fn took(step: &Step) -> Option<String> {
    lasted(step.at.1? - step.at.0?)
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
        Step { call_id: "c".into(), name: name.into(), args, state, result: String::new(), at: (None, None) }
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

    #[test]
    fn a_step_opens_to_all_there_is() {
        let of = |name: &str, args: serde_json::Value, result: &str| Step { result: result.into(), ..step(name, args, StepState::Done) };
        assert_eq!(parts(&of("bash", json!({"command": "ls\npwd"}), "a\nb\n")), [Part::Command("ls\npwd".into()), Part::Output("a\nb".into())]);
        let edit = parts(&of("edit", json!({"path": "src/a.rs", "edits": [{"oldText": "one\ntwo\nthree", "newText": "one\n2\nthree"}, {"oldText": "x", "newText": "x\ny"}]}), ""));
        let Part::Change(d) = &edit[0] else { panic!("{edit:?}") };
        assert_eq!(d.title.as_deref(), Some("a.rs"));
        assert_eq!(d.lines.iter().map(|l| l.1.as_str()).collect::<Vec<_>>(), [" one", "-two", "+2", " three", "…", " x", "+y"]);
        assert_eq!(parts(&of("write", json!({"path": "a", "content": "hello"}), "")), [Part::Written("hello".into())]);
        assert_eq!(parts(&of("read", json!({"path": "a"}), "text")), [Part::Output("text".into())]);
        assert!(matches!(&parts(&of("lights", json!({"room": "hall"}), ""))[..], [Part::Asked(a)] if a.contains("hall")));
        assert!(parts(&of("ls", json!({}), " \n")).is_empty());
    }

    #[test]
    fn the_line_under_a_step_hides_nothing_and_stays_one_line() {
        assert_eq!(about(&step("bash", json!({"command": "ls\nrm x"}), StepState::Done)).as_deref(), Some("ls"));
        assert_eq!(about(&step("bash", json!({"command": "cd linux\ncargo test"}), StepState::Done)).as_deref(), Some("cargo test"));
        assert_eq!(about(&step("bash", json!({"command": "cd linux"}), StepState::Done)).as_deref(), Some("cd linux"));
        assert_eq!(about(&step("edit", json!({"path": "src/a.rs"}), StepState::Done)).as_deref(), Some("src/a.rs"));
        assert!(!about(&step("bash", json!({"command": "ls \u{202e}x"}), StepState::Done)).unwrap().contains('\u{202e}'));
        assert_eq!(about(&step("ls", json!({}), StepState::Done)), None);
    }

    #[test]
    fn only_a_command_that_is_a_test_run_says_so() {
        let line = |c: &str| step_line(&step("bash", json!({"command": c}), StepState::Running));
        for c in ["cargo test", "cd linux && cargo test --workspace", "cd linux\ncargo test", "pytest -q"] {
            assert_eq!(line(c), "Running tests", "{c}");
        }
        for c in ["cargo testing", "cargo test; rm -r notes", "echo cargo test", "cargo test && ./ship", "cd linux\ncargo test\n./ship", "cat x | pytest"] {
            assert_eq!(line(c), "Running a command", "{c}");
        }
    }

    #[test]
    fn a_row_says_a_thing_once() {
        let row = |name: &str, args| titled(&step(name, args, StepState::Done));
        let long = "when is the bin collection day in the week after the new year";
        assert_eq!(row("web_search", json!({"query": "bin collection day"})), ("Searched the web · bin collection day".into(), None));
        assert_eq!(row("web_search", json!({ "query": long })), ("Searched the web".into(), Some(long.into())));
        assert_eq!(row("write", json!({"path": "NOTES.md"})), ("Wrote NOTES.md".into(), None));
        assert_eq!(row("write", json!({"path": "docs/NOTES.md"})), ("Wrote NOTES.md".into(), Some("docs/NOTES.md".into())));
        assert_eq!(row("grep", json!({"pattern": "loaves", "path": "src"})), ("Searched · loaves".into(), Some("src".into())));
    }

    #[test]
    fn a_time_is_said_in_words() {
        let all = [(400, None), (9_400, Some("9 s")), (60_000, Some("1 min")), (134_000, Some("2 min 14 s")), (3_600_000, Some("1 h")), (3_900_000, Some("1 h 5 min"))];
        for (ms, says) in all {
            assert_eq!(lasted(ms).as_deref(), says);
        }
    }
}
