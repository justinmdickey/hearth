//! The commands behind "/": what the server offers, which of them this app can run, the list
//! while one types, and what Send does with a line that starts with "/". The phone's rules.

use serde_json::Value;

use crate::api::ModelInfo;
use crate::json::JsonExt;

/// Which part of the app runs a command.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Run {
    New,
    Compact,
    Model,
    Effort,
    Context,
    Usage,
    /// Sent as a message, `/name args`: the assistant runs it.
    Prompt,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Entry {
    /// Without the slash.
    pub name: String,
    pub aliases: Vec<String>,
    pub description: String,
    /// What may follow the name, "[name]" say. Empty when nothing does.
    pub hint: String,
    /// Who made it: `hearth`, `claude`, `skill`, `command` or `plugin`.
    pub source: String,
    pub run: Run,
}

/// A command as typed, with the rest of the line.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Invocation {
    pub command: Entry,
    pub args: String,
}

/// What Send does with the box.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Sends {
    Run(Invocation),
    /// The start of several commands: nothing happens, so "/co" never compacts by surprise.
    Hold,
    Message,
}

/// What picking a row of the list does.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Pick {
    Run(Invocation),
    /// Goes into the box, for the words that follow.
    Fill(String),
}

fn name_of(text: &str) -> Option<String> {
    let t = text.trim();
    let name = t.strip_prefix('/').unwrap_or(t).to_lowercase();
    let first = name.chars().next()?;
    let fine = |c: char| c.is_ascii_lowercase() || c.is_ascii_digit();
    (fine(first) && name.len() <= 64 && name.chars().all(|c| fine(c) || matches!(c, ':' | '_' | '-'))).then_some(name)
}

/// One line of at most `max` characters, without what could make it read as something else:
/// the words can come from a file a model wrote.
fn clean(text: &str, max: usize) -> String {
    let bidi = |c: char| matches!(c, '\u{202A}'..='\u{202E}' | '\u{2066}'..='\u{2069}' | '\u{200E}' | '\u{200F}');
    let kept: String = text.chars().filter(|&c| (!c.is_control() || matches!(c, '\n' | '\t')) && !bidi(c)).collect();
    let line = kept.split_whitespace().collect::<Vec<_>>().join(" ");
    if line.chars().count() <= max {
        return line;
    }
    let cut: String = line.chars().take(max - 1).collect();
    format!("{}…", cut.trim_end())
}

impl Entry {
    /// `None` for a name that cannot be typed and for what this app does not know how to run.
    fn from_json(v: &Value) -> Option<Entry> {
        let word = |k: &str| v.str_at(k).unwrap_or("").to_lowercase();
        let run = match (word("run").as_str(), word("target").as_str()) {
            ("client", "new") => Run::New,
            ("client", "compact") => Run::Compact,
            ("picker", "model") => Run::Model,
            ("picker", "effort") => Run::Effort,
            ("panel", "context") => Run::Context,
            ("panel", "usage") => Run::Usage,
            ("prompt", _) => Run::Prompt,
            _ => return None,
        };
        Some(Entry {
            name: name_of(v.str_at("name")?)?,
            aliases: v.arr_at("aliases").iter().filter_map(|a| name_of(a.as_str()?)).collect(),
            description: clean(v.str_at("description").unwrap_or(""), 120),
            hint: clean(v.str_at("argumentHint").unwrap_or(""), 40),
            source: v.str_at("source").unwrap_or("hearth").to_lowercase(),
            run,
        })
    }

    /// "Skill", "Command" or "Plugin"; nothing for the app's own and the assistant's.
    pub fn tag(&self) -> &'static str {
        match self.source.as_str() {
            "skill" => "Skill",
            "command" => "Command",
            "plugin" => "Plugin",
            _ => "",
        }
    }

    fn takes_words(&self) -> bool {
        !self.hint.is_empty() || matches!(self.run, Run::Model | Run::Effort | Run::Prompt)
    }

    /// What a click on its row does. Model and effort open their list; one with a hint waits for
    /// what follows it.
    pub fn pick(&self) -> Pick {
        if !self.hint.is_empty() && !matches!(self.run, Run::Model | Run::Effort) {
            return Pick::Fill(format!("/{} ", self.name));
        }
        Pick::Run(Invocation { command: self.clone(), args: String::new() })
    }
}

impl Invocation {
    /// The message a command of the assistant goes out as, under its full name.
    pub fn as_message(&self) -> String {
        format!("/{} {}", self.command.name, self.args).trim_end().to_owned()
    }
}

/// The two every server understands.
pub fn builtin() -> Vec<Entry> {
    let own = |name: &str, description: &str, hint: &str, run| Entry { name: name.into(), aliases: vec![], description: description.into(), hint: hint.into(), source: "hearth".into(), run };
    vec![own("new", "Start a new chat", "", Run::New), own("compact", "Shrink this chat", "[instructions]", Run::Compact)]
}

/// The commands of `GET /api/commands` this app can run, in the server's order; the two that
/// always work when there are none.
pub fn from_json(v: &Value) -> Vec<Entry> {
    let mut out: Vec<Entry> = Vec::new();
    for e in v.arr_at("commands").iter().filter_map(Entry::from_json) {
        if !out.iter().any(|o| o.name == e.name) {
            out.push(e);
        }
    }
    if out.is_empty() {
        out = builtin();
    }
    out
}

/// A line as a command: its name or an alias in any case, and what follows. One that takes
/// nothing is no command with words after it.
fn matches(text: &str, commands: &[Entry]) -> Option<Invocation> {
    let line = text.trim().strip_prefix('/')?;
    let (head, args) = line.split_once(char::is_whitespace).unwrap_or((line, ""));
    let (head, args) = (head.to_lowercase(), args.trim());
    let command = commands.iter().find(|c| c.name == head).or_else(|| commands.iter().find(|c| c.aliases.contains(&head)))?;
    (args.is_empty() || command.takes_words()).then(|| Invocation { command: command.clone(), args: args.to_owned() })
}

/// The list while the box holds "/" and the start of a name: the exact one, then the names that
/// start so, then the aliases.
pub fn suggest<'a>(text: &str, commands: &'a [Entry]) -> Vec<&'a Entry> {
    let Some(typed) = text.strip_prefix('/').filter(|t| !t.contains(char::is_whitespace)) else { return Vec::new() };
    let typed = typed.to_lowercase();
    let rank = |c: &Entry| match () {
        _ if c.name == typed => Some(0),
        _ if c.name.starts_with(&typed) => Some(1),
        _ if c.aliases.iter().any(|a| a.starts_with(&typed)) => Some(2),
        _ => None,
    };
    let mut out: Vec<(i32, &Entry)> = commands.iter().filter_map(|c| Some((rank(c)?, c))).collect();
    out.sort_by_key(|(r, _)| *r);
    out.into_iter().map(|(_, c)| c).collect()
}

/// What Send does with the box: a whole command runs, and so does the start of only one.
pub fn sends(text: &str, commands: &[Entry]) -> Sends {
    if let Some(i) = matches(text, commands) {
        return Sends::Run(i);
    }
    let t = text.trim();
    if t.len() < 2 {
        return Sends::Message;
    }
    match suggest(t, commands).as_slice() {
        [] => Sends::Message,
        [one] => Sends::Run(Invocation { command: (*one).clone(), args: String::new() }),
        _ => Sends::Hold,
    }
}

const CLAUDE: &str = "claude-code";

/// The model `/model <words>` means: its id or a name in any case, else the only one that has
/// the words in it. First among those that keep the chat on the engine it runs on, then among all.
/// `claude`: it is a Claude Code chat; `own`: where own models can answer too. A full Claude id goes along as typed: the server knows whether it exists.
pub fn model_named(words: &str, models: &[ModelInfo], claude: bool, own: bool) -> Option<ModelInfo> {
    let w = words.trim().to_lowercase();
    if w.is_empty() {
        return None;
    }
    let among = |some: Vec<&ModelInfo>| {
        let names = |m: &ModelInfo| [m.id.to_lowercase(), m.name.to_lowercase(), m.label().to_lowercase()];
        if let Some(m) = some.iter().find(|m| m.id.to_lowercase() == w).or_else(|| some.iter().find(|m| names(m).contains(&w))) {
            return Some((*m).clone());
        }
        let has: Vec<_> = some.iter().filter(|m| names(m).iter().any(|n| n.contains(&w))).collect();
        if let [one] = has.as_slice() {
            return Some((**one).clone());
        }
        None
    };
    let usable = || models.iter().filter(|m| m.usable);
    among(usable().filter(|m| (m.provider == CLAUDE || claude && own && m.in_claude_chat) == claude).collect()).or_else(|| among(usable().collect())).or_else(|| {
        let id = w.strip_prefix("claude-").map(|r| r.strip_suffix("[1m]").unwrap_or(r))?;
        let fine = (3..=60).contains(&id.len()) && id.chars().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || matches!(c, '.' | '-'));
        (claude && fine).then(|| ModelInfo::from_json(&serde_json::json!({ "provider": CLAUDE, "id": w, "name": w })))?
    })
}

/// The level `/effort <words>` means, or the line that says which there are.
pub fn effort_named(words: &str, levels: &[String]) -> Result<String, String> {
    let w = words.trim();
    levels.iter().find(|l| l.eq_ignore_ascii_case(w)).cloned().ok_or_else(|| {
        let short: String = w.chars().take(24).collect();
        format!("No effort called {short}; try {}", levels.join(", "))
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use pretty_assertions::assert_eq;
    use serde_json::json;

    /// The list the phone's tests read too.
    fn all() -> Vec<Entry> {
        from_json(&serde_json::from_str(include_str!("../../../docs/fixtures/commands-claude.json")).unwrap())
    }

    fn names(l: &[Entry]) -> Vec<&str> {
        l.iter().map(|c| c.name.as_str()).collect()
    }

    fn typed(text: &str) -> Vec<String> {
        suggest(text, &all()).iter().map(|c| c.name.clone()).collect()
    }

    fn sent(text: &str) -> String {
        match sends(text, &all()) {
            Sends::Run(i) => format!("{}|{}", i.command.name, i.args),
            Sends::Hold => "hold".into(),
            Sends::Message => "message".into(),
        }
    }

    #[test]
    fn the_list_reads_in_the_servers_order() {
        let c = all();
        assert_eq!(names(&c), ["model", "usage", "context", "effort", "compact", "new", "review", "simplify", "garden-plan", "tidy-notes", "notes:sync"]);
        let of = |n: &str| c.iter().find(|e| e.name == n).unwrap();
        assert_eq!((of("garden-plan").source.as_str(), of("garden-plan").run, of("garden-plan").hint.as_str()), ("skill", Run::Prompt, "[month]"));
        assert_eq!(of("usage").hint, "");
        assert_eq!((of("garden-plan").tag(), of("tidy-notes").tag(), of("review").tag(), of("model").tag()), ("Skill", "Command", "", ""));
    }

    #[test]
    fn what_cannot_be_run_is_hidden_and_an_alias_counts() {
        let c = from_json(&json!({"commands":[
            {"name":"effort","aliases":["think"],"argumentHint":"[level]","run":"picker","target":"effort"},
            {"name":"teleport","run":"warp","target":"elsewhere"},
            {"name":"rewind","run":"panel","target":"rewind"}]}));
        assert_eq!(names(&c), ["effort"]);
        assert_eq!(matches("/THINK high", &c).unwrap().command.name, "effort");
        assert_eq!(suggest("/th", &c).len(), 1);
        for nothing in [json!({}), json!({"commands":[]}), json!({"commands":[{"name":"x","run":"warp"}]}), json!("no")] {
            assert_eq!(names(&from_json(&nothing)), ["new", "compact"]);
        }
    }

    #[test]
    fn bad_names_go_and_words_are_cleaned() {
        let c = from_json(&json!({"commands":[
            {"name":"Bad Name","run":"prompt"},{"name":"-dash","run":"prompt"},
            {"name":"/ok","run":"prompt","description":"line one\u{7}\nline two","argumentHint":"x".repeat(60)},
            {"name":"ok","run":"prompt","description":"twice"},
            {"name":"long","run":"prompt","description":"d".repeat(200)}]}));
        assert_eq!(names(&c), ["ok", "long"]);
        assert_eq!(c[0].description, "line one line two");
        assert_eq!((c[0].hint.chars().count(), c[1].description.chars().count()), (40, 120));
        assert_eq!(clean("a\u{202E}b\u{2066}c\u{200F}", 120), "abc");
    }

    #[test]
    fn the_list_has_the_exact_name_then_names_then_aliases() {
        assert_eq!(typed("/"), names(&all()));
        assert_eq!(typed("/co"), ["context", "compact"]);
        assert_eq!(typed("/n"), ["new", "notes:sync"]);
        assert_eq!(typed("/new"), ["new"]);
        assert!(typed("/model x").is_empty() && typed("model").is_empty() && typed(" /model").is_empty());
    }

    #[test]
    fn send_runs_a_command_or_the_start_of_only_one() {
        for (text, want) in [
            ("/model sonnet", "model|sonnet"),
            ("/compact", "compact|"),
            ("  /compact keep the garden notes  ", "compact|keep the garden notes"),
            ("/review x y", "review|x y"),
            ("/us", "usage|"),
            ("/mo", "model|"),
            ("/gar", "garden-plan|"),
            ("/new", "new|"),
            ("/co", "hold"),
            ("/c", "hold"),
            ("/n", "hold"),
            ("/", "message"),
            ("/zz", "message"),
            ("/co and more", "message"),
            ("/new thing", "message"),
            ("/usage please", "message"),
            ("hello /new", "message"),
            ("", "message"),
        ] {
            assert_eq!(sent(text), want, "{text:?}");
        }
        assert!(matches!(sends("/co", &builtin()), Sends::Run(_)), "one built-in starts so");
    }

    #[test]
    fn a_click_runs_or_waits_for_words() {
        let pick = |n: &str| match all().iter().find(|e| e.name == n).unwrap().pick() {
            Pick::Fill(t) => t,
            Pick::Run(i) => format!("run {}", i.command.name),
        };
        assert_eq!((pick("compact"), pick("garden-plan")), ("/compact ".into(), "/garden-plan ".into()));
        assert_eq!((pick("model"), pick("effort"), pick("usage"), pick("review"), pick("new")), ("run model".into(), "run effort".into(), "run usage".into(), "run review".into(), "run new".into()));
        assert_eq!(matches("/garden-plan  march", &all()).unwrap().as_message(), "/garden-plan march");
        assert_eq!(matches("/review", &all()).unwrap().as_message(), "/review");
    }

    #[test]
    fn a_model_and_an_effort_by_name() {
        let m = |provider: &str, id: &str, name: &str, usable: bool| ModelInfo::from_json(&json!({"provider":provider,"id":id,"name":name,"usable":usable})).unwrap();
        let list = [m(CLAUDE, "opus", "Opus 5.6", true), m(CLAUDE, "opusplan", "Opus plan", true), m("local", "lake-35b", "Lake 35B", true), m("local", "lake-4b", "Lake 4B", false)];
        let id = |w: &str, on: &str| model_named(w, &list, on == CLAUDE, false).map(|m| m.id);
        assert_eq!(id("OPUS", CLAUDE).as_deref(), Some("opus"));
        assert_eq!(id("plan", CLAUDE).as_deref(), Some("opusplan"));
        assert_eq!(id("lake", CLAUDE).as_deref(), Some("lake-35b"), "one that cannot be used does not count");
        assert_eq!(id("opus 5.6", "local").as_deref(), Some("opus"));
        assert_eq!((id("op", CLAUDE), id("", CLAUDE), id("pond", "local")), (None, None, None));
        assert_eq!(id("claude-opus-5-5[1m]", CLAUDE).as_deref(), Some("claude-opus-5-5[1m]"));
        assert_eq!(id("claude-opus-5-5", "local"), None);
        // Where own models can answer, those that keep the chat what it is go before the others.
        let near = ModelInfo { in_claude_chat: true, ..m("my-models", "lake-9b", "Lake 9B", true) };
        let more = [&list[..], &[near]].concat();
        assert_eq!(model_named("lake", &more, true, true).map(|m| m.id).as_deref(), Some("lake-9b"));
        assert_eq!(model_named("lake", &more, true, false), None, "two of them, and neither goes first");
        let levels = ["low".to_owned(), "high".to_owned()];
        assert_eq!(effort_named(" High", &levels), Ok("high".into()));
        assert_eq!(effort_named("warp", &levels), Err("No effort called warp; try low, high".into()));
    }
}
