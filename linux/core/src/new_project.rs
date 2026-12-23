//! Making a project: from a repo the profile's sign-ins can see (picked from the list, or by
//! its address), or out of a chat. The rules and the words; no screen.

use serde_json::Value;

use crate::api::{ApiError, ChatSummary};
use crate::json::JsonExt;
use crate::projects::Project;

/// One place repos come from, and whether this profile is signed in there.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Source {
    pub id: String,
    pub name: String,
    pub status: String,
    pub message: String,
}

/// One repo that could become a project.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Repo {
    pub source: String,
    pub full_name: String,
    pub name: String,
    /// `None`: named by its address and not in the list, so not known.
    pub private: Option<bool>,
    pub updated_at: Option<i64>,
    /// This profile already has it as a project.
    pub project_id: Option<String>,
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct RepoList {
    pub sources: Vec<Source>,
    pub repos: Vec<Repo>,
}

impl RepoList {
    pub fn from_json(v: &Value) -> RepoList {
        let text = |v: &Value, key: &str| v.str_at(key).unwrap_or("").to_owned();
        RepoList {
            sources: v
                .arr_at("sources")
                .iter()
                .map(|s| Source { id: text(s, "id"), name: s.str_at("name").map(str::to_owned).unwrap_or_else(|| source_name(&text(s, "id"))), status: text(s, "status"), message: text(s, "message") })
                .collect(),
            repos: v
                .arr_at("repos")
                .iter()
                .filter_map(|r| {
                    let full = r.str_at("fullName").filter(|f| !f.is_empty())?;
                    Some(Repo {
                        source: text(r, "source"),
                        full_name: full.to_owned(),
                        name: r.str_at("name").unwrap_or_else(|| last_part(full)).to_owned(),
                        private: r.bool_at("private"),
                        updated_at: r.i64_at("updatedAt"),
                        project_id: r.str_at("projectId").map(str::to_owned),
                    })
                })
                .collect(),
        }
    }

    fn signed_in(&self) -> impl Iterator<Item = &Source> {
        self.sources.iter().filter(|s| s.status == "ok")
    }

    /// "GitHub and Forgejo": what is searched.
    pub fn searched(&self) -> String {
        let names: Vec<&str> = self.signed_in().map(|s| s.name.as_str()).collect();
        if names.is_empty() {
            "GitHub and Forgejo".to_owned()
        } else {
            names.join(" and ")
        }
    }

    /// One line for each place that could not be searched.
    pub fn notes(&self) -> Vec<String> {
        let say = |s: &Source| {
            if !s.message.trim().is_empty() {
                return if s.message.to_lowercase().contains(&s.name.to_lowercase()) { s.message.clone() } else { format!("{}: {}", s.name, s.message) };
            }
            match s.status.as_str() {
                "not_signed_in" => format!("{} is not signed in for this profile. It is added on the server.", s.name),
                _ => format!("{} couldn’t be searched. Try again.", s.name),
            }
        };
        self.sources.iter().filter(|s| s.status != "ok").map(say).collect()
    }

    /// The rows for what is typed, and what to say when there are none.
    pub fn rows(&self, typed: &str) -> (Vec<Repo>, Option<String>) {
        let none_works = !self.sources.is_empty() && self.signed_in().next().is_none();
        if none_works {
            return (Vec::new(), Some("No repos to show: no login works for this profile yet.".to_owned()));
        }
        match Address::read(typed) {
            Some(address) => {
                let same = |r: &&Repo| r.full_name.eq_ignore_ascii_case(&address.full_name) && address.github.is_none_or(|github| (r.source == "github") == github);
                let mut rows: Vec<Repo> = self.repos.iter().filter(same).cloned().collect();
                // The list holds the profile's own repos; GitHub has others its sign-in can open.
                // Elsewhere nothing is guessed: the address could be another server's.
                if rows.is_empty() && address.github == Some(true) && self.signed_in().any(|s| s.id == "github") {
                    rows.push(Repo { source: "github".to_owned(), name: last_part(&address.full_name).to_owned(), full_name: address.full_name.clone(), ..Repo::default() });
                }
                let none = rows.is_empty().then(|| match address.github {
                    Some(true) => format!("{} is on GitHub, and this profile has no GitHub login.", address.full_name),
                    _ => format!("None of this profile’s repos is {}. Only GitHub and your own Forgejo can be added.", address.full_name),
                });
                (rows, none)
            }
            None if self.repos.is_empty() && typed.trim().is_empty() => (Vec::new(), Some("No repos found".to_owned())),
            None if self.repos.is_empty() => (Vec::new(), Some(format!("No repos match “{}”", typed.trim()))),
            None => (self.repos.clone(), None),
        }
    }
}

fn last_part(full: &str) -> &str {
    full.rsplit('/').next().unwrap_or(full)
}

pub fn source_name(source: &str) -> String {
    match source {
        "github" => "GitHub".to_owned(),
        "forgejo" => "Forgejo".to_owned(),
        "" | "other" => "Git".to_owned(),
        other => other.to_owned(),
    }
}

impl Repo {
    /// "GitHub · private · changed Sunday".
    pub fn line(&self, now: i64, offset: i64) -> String {
        if self.project_id.is_some() {
            return "Already a project here · open it".to_owned();
        }
        let mut parts = vec![source_name(&self.source)];
        match self.private {
            Some(private) => parts.push(if private { "private" } else { "public" }.to_owned()),
            None => parts.push(self.full_name.clone()),
        }
        if let Some(at) = self.updated_at {
            parts.push(format!("changed {}", crate::chat_list::when_label(at, now, offset).replace("Yesterday", "yesterday")));
        }
        parts.join(" · ")
    }

    /// What the server will do, in three lines.
    pub fn promises(&self, profile: &str, name: &str) -> [String; 3] {
        let folder = Some(slug(name)).filter(|s| !s.is_empty()).unwrap_or_else(|| self.name.clone());
        [format!("Downloads its own copy into {profile} / {folder}"), "If it has an AGENTS.md, Claude and the local models follow it".to_owned(), format!("The copy on {} is not touched until you ship", source_name(&self.source))]
    }
}

/// A repo named by its address. Only the owner and the name are ever used: a password in the
/// address goes nowhere.
#[derive(Clone, Debug, PartialEq)]
pub struct Address {
    pub full_name: String,
    /// Whether it is on GitHub; `None` when only "owner/name" was typed.
    pub github: Option<bool>,
}

impl Address {
    /// Reads `https://host/owner/name(.git)(/...)`, `git@host:owner/name.git`, `ssh://...`,
    /// `host.tld/owner/name` and `owner/name`. `None`: these are words to search for.
    pub fn read(typed: &str) -> Option<Address> {
        let typed = typed.trim();
        if typed.is_empty() || typed.contains(char::is_whitespace) {
            return None;
        }
        let (host, path) = if typed.contains("://") {
            let url = url::Url::parse(typed).ok()?;
            (Some(url.host_str()?.to_owned()), url.path().to_owned())
        } else if let Some((who, path)) = typed.split_once(':').filter(|(who, _)| !who.contains('/')) {
            (Some(who.rsplit('@').next().unwrap_or(who).to_owned()), path.to_owned())
        } else {
            match typed.split_once('/') {
                Some((host, path)) if host.contains('.') && path.contains('/') => (Some(host.rsplit('@').next().unwrap_or(host).to_owned()), path.to_owned()),
                _ => (None, typed.to_owned()),
            }
        };
        let mut parts = path.split('/').filter(|p| !p.is_empty());
        let (owner, name) = (parts.next()?, parts.next()?);
        // Without a host, "a/b/c" is no repo.
        if host.is_none() && parts.next().is_some() {
            return None;
        }
        let name = name.strip_suffix(".git").unwrap_or(name);
        let fits = |s: &str, first: fn(char) -> bool| s.len() <= 100 && s.starts_with(first) && s.chars().all(|c| c.is_ascii_alphanumeric() || matches!(c, '_' | '.' | '-'));
        if !fits(owner, |c| c.is_ascii_alphanumeric()) || !fits(name, |c| c.is_ascii_alphanumeric() || c == '_') {
            return None;
        }
        let github = host.map(|h| matches!(h.to_ascii_lowercase().as_str(), "github.com" | "www.github.com" | "ssh.github.com"));
        Some(Address { full_name: format!("{owner}/{name}"), github })
    }
}

/// Something that looks like an address but names no repo is never sent out as a search.
fn looks_like_address(typed: &str) -> bool {
    typed.contains("://") || typed.contains('@')
}

/// What the server is asked for: the repo's name out of an address, else the words. `None`:
/// nothing to ask (`UNREADABLE` says why).
pub fn query_for(typed: &str) -> Option<String> {
    match Address::read(typed) {
        Some(a) => Some(last_part(&a.full_name).to_owned()),
        None if looks_like_address(typed) => None,
        None => Some(typed.trim().to_owned()),
    }
}

pub const UNREADABLE: &str = "That address does not name a repo. It ends in owner/name.";

/// Why a repo was not added, and what to do.
pub fn add_problem(e: &ApiError, repo: &Repo, profile: &str) -> String {
    match e {
        ApiError::Unreachable => "The server did not answer. It may have been added all the same: look under Projects before you try again.".to_owned(),
        ApiError::Server { code, message, .. } => {
            let said = message.trim();
            match code.as_str() {
                "conflict" if said.is_empty() => format!("{} is already a project in {profile}.", repo.name),
                "conflict" => said.to_owned(),
                "not_found" | "forbidden" | "upstream_failed" => {
                    let said = if said.is_empty() { format!("{} won’t open {} for {profile}’s sign-in.", source_name(&repo.source), repo.name) } else { sentence(said) };
                    format!("{said} Nothing was added. It may have been made private, or moved, since the list was loaded.")
                }
                _ => format!("{} Nothing was added.", if said.is_empty() { "Couldn’t add it.".to_owned() } else { sentence(said) }),
            }
        }
        other => format!("{}. Nothing was added.", other.plain()),
    }
}

/// The words with a full stop, so that another sentence can follow.
fn sentence(said: &str) -> String {
    let said = said.trim();
    if said.ends_with(['.', '!', '?']) {
        said.to_owned()
    } else {
        format!("{said}.")
    }
}

/// The folder the server will most likely make: shown before, decided there.
pub fn slug(name: &str) -> String {
    let mut out = String::new();
    for c in name.trim().to_lowercase().chars() {
        if c.is_ascii_alphanumeric() {
            out.push(c);
        } else if !out.is_empty() && !out.ends_with('-') {
            out.push('-');
        }
    }
    out.truncate(40);
    out.trim_end_matches('-').to_owned()
}

/// An AGENTS.md to fill in. The server reads commands from the blocks under the last two heads.
pub fn starter(name: &str) -> String {
    format!("# {name}\n\n## How to work here\n\n\n## Checks\n\n```sh\n```\n\n## How to ship\n\n```sh\n```\n")
}

/// What the server made of a chat: a name and a first AGENTS.md. Nothing exists yet.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct ProjectDraft {
    pub name: String,
    pub folder_label: String,
    pub agents_md: String,
    /// A model wrote it; else it is a blank starter.
    pub by_model: bool,
    pub files: i64,
    pub skipped: Vec<String>,
    /// False: the chat also ran commands, which may have made files the server cannot see.
    pub complete: bool,
}

impl ProjectDraft {
    pub fn from_json(v: &Value) -> ProjectDraft {
        let files = v.get("files");
        ProjectDraft {
            name: v.str_at("name").unwrap_or("").to_owned(),
            folder_label: v.str_at("folderLabel").unwrap_or("").to_owned(),
            agents_md: v.str_at("agentsMd").unwrap_or("").to_owned(),
            by_model: v.str_at("drafted") == Some("model"),
            files: files.and_then(|f| f.i64_at("count")).unwrap_or(0),
            skipped: files.map(|f| crate::json::strings(f.arr_at("skipped"))).unwrap_or_default(),
            complete: files.and_then(|f| f.bool_at("complete")) != Some(false),
        }
    }

    /// "Personal / recipe-box" for the name in the box.
    pub fn folder(&self, name: &str) -> String {
        match self.folder_label.rsplit_once(" / ") {
            Some((place, _)) if name.trim() != self.name.trim() => format!("{place} / {}", Some(slug(name)).filter(|s| !s.is_empty()).unwrap_or_else(|| "…".to_owned())),
            _ => self.folder_label.clone(),
        }
    }
}

/// What is asked for when a chat becomes a project.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct MakeWish {
    pub chat: String,
    pub name: String,
    pub agents_md: String,
    pub create_repo: bool,
    pub copy_files: bool,
}

/// The project a chat became, and what did not work beside it.
#[derive(Clone, Debug, PartialEq)]
pub struct Made {
    pub project: Project,
    pub chat: Option<ChatSummary>,
    pub repo_error: Option<String>,
    pub files_error: Option<String>,
}

impl Made {
    pub fn from_json(v: &Value) -> Option<Made> {
        let said = |key: &str| v.str_at(key).filter(|s| !s.trim().is_empty()).map(str::to_owned);
        Some(Made { project: v.get("project").and_then(Project::from_json)?, chat: v.get("chat").and_then(ChatSummary::from_json), repo_error: said("repoError"), files_error: said("filesError") })
    }

    /// What did not work, for the person. `None`: all of it did.
    pub fn note(&self) -> Option<String> {
        let files = self.files_error.as_ref().map(|e| format!("The project was made, the files were not copied. {}", sentence(e)));
        let repo = self.repo_error.as_ref().map(|e| repo_not_made(e));
        match (repo, files) {
            (Some(a), Some(b)) => Some(format!("{a} {b}")),
            (a, b) => a.or(b),
        }
    }
}

pub fn repo_not_made(said: &str) -> String {
    format!("The project was made, the GitHub repo was not. {}", sentence(said))
}

/// Why no project was made of a chat.
pub fn make_problem(e: &ApiError) -> String {
    match e {
        ApiError::Unreachable => "The server did not answer. It may have been made all the same: look under Projects before you try again.".to_owned(),
        e => format!("{} Nothing was created.", sentence(&e.plain())),
    }
}

/// A chat can become a project once: not one that is in a project, nor an automation's.
pub fn can_become_project(chat: &ChatSummary) -> bool {
    chat.project_id.is_none() && chat.kind != "auto"
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn list() -> RepoList {
        RepoList::from_json(&json!({
            "sources": [{"id": "github", "name": "GitHub", "status": "ok"}, {"id": "forgejo", "name": "Forgejo", "status": "ok"}],
            "repos": [
                {"source": "github", "fullName": "ada/weather-wall", "name": "weather-wall", "private": true, "updatedAt": 0},
                {"source": "forgejo", "fullName": "ada/star-atlas", "name": "star-atlas", "private": false, "projectId": "p1"}
            ]
        }))
    }

    #[test]
    fn an_address_is_read_in_every_form_it_is_copied_in() {
        for (typed, github) in [
            ("https://github.com/ada/weather-wall", Some(true)),
            ("https://github.com/ada/weather-wall.git", Some(true)),
            (" https://www.github.com/ada/weather-wall/tree/main/src?x=1#top ", Some(true)),
            // Split, so that the privacy check does not take a sign-in for an e-mail address.
            (concat!("https://ada:secret", "@github.com/ada/weather-wall"), Some(true)),
            (concat!("git", "@github.com:ada/weather-wall.git"), Some(true)),
            (concat!("ssh://git", "@github.com:22/ada/weather-wall.git"), Some(true)),
            ("github.com/ada/weather-wall", Some(true)),
            ("https://git.example.org/ada/weather-wall", Some(false)),
            ("https://github.com.example.org/ada/weather-wall", Some(false)),
            ("ada/weather-wall", None),
        ] {
            assert_eq!(Address::read(typed), Some(Address { full_name: "ada/weather-wall".into(), github }), "{typed}");
        }
        for typed in ["", "weather", "weather wall", "a/b/c", "https://github.com/ada", "https://github.com", "ada/..%2f", "/etc/passwd/x", "-x/y", "ada/.git"] {
            assert_eq!(Address::read(typed), None, "{typed}");
        }
    }

    #[test]
    fn a_password_in_an_address_is_never_searched_for() {
        assert_eq!(query_for(concat!("https://ada:secret", "@github.com/ada/weather-wall")).as_deref(), Some("weather-wall"));
        assert_eq!(query_for(concat!("https://ada:secret", "@github.com/")), None);
        assert_eq!(query_for(concat!("https://ada:secret", "@github.com/ada")), None);
        assert_eq!(query_for(" wea ").as_deref(), Some("wea"));
    }

    #[test]
    fn an_address_finds_its_repo_and_only_github_is_taken_unseen() {
        let l = list();
        let names = |typed: &str| l.rows(typed).0.iter().map(|r| format!("{}:{}", r.source, r.full_name)).collect::<Vec<_>>();
        assert_eq!(names("https://github.com/Ada/Weather-Wall"), ["github:ada/weather-wall"]);
        assert_eq!(names("https://git.example.org/ada/star-atlas"), ["forgejo:ada/star-atlas"]);
        // Not in the list: GitHub's own answer decides when it is added.
        assert_eq!(names("https://github.com/bob/kite"), ["github:bob/kite"]);
        // The same name on GitHub is not the one at this address.
        assert_eq!(names("https://git.example.org/ada/weather-wall"), Vec::<String>::new());
        assert!(l.rows("https://git.example.org/bob/kite").1.unwrap().contains("bob/kite"));
        assert_eq!(names("ada/weather-wall"), ["github:ada/weather-wall"]);
        assert_eq!(l.rows("wea").0.len(), 2);
        let none = RepoList { repos: vec![], ..l };
        assert_eq!(none.rows("").1.unwrap(), "No repos found");
        assert_eq!(none.rows(" wea ").1.unwrap(), "No repos match “wea”");
    }

    #[test]
    fn a_place_that_could_not_be_searched_is_said() {
        let l = RepoList::from_json(&json!({"sources": [{"id": "github", "name": "GitHub", "status": "not_signed_in"}, {"id": "forgejo", "name": "Forgejo", "status": "error", "message": "It timed out."}], "repos": []}));
        assert_eq!(l.notes(), ["GitHub is not signed in for this profile. It is added on the server.", "Forgejo: It timed out."]);
        assert_eq!(l.rows("").1.unwrap(), "No repos to show: no login works for this profile yet.");
        assert_eq!(list().searched(), "GitHub and Forgejo");
    }

    #[test]
    fn a_repo_reads_as_one_line() {
        let l = list();
        assert!(l.repos[0].line(1000, 0).starts_with("GitHub · private · changed "));
        // In the middle of a line a day has no capital unless it is a name.
        let day = 86_400_000;
        let at = 1_700_000_000_000;
        let repo = Repo { updated_at: Some(at), ..l.repos[0].clone() };
        let line = |days: i64| repo.line(at + days * day, 0);
        assert!(line(1).ends_with(" · changed yesterday"), "{}", line(1));
        assert!(!line(2).contains("yesterday") && line(2).rsplit(' ').next().unwrap().starts_with(char::is_uppercase), "{}", line(2));
        assert_eq!(l.repos[1].line(1000, 0), "Already a project here · open it");
        assert_eq!(l.repos[0].promises("Personal", "Weather  Wall!")[0], "Downloads its own copy into Personal / weather-wall");
    }

    #[test]
    fn a_failed_add_says_whether_anything_happened() {
        let repo = list().repos[0].clone();
        let server = |code: &str, message: &str| ApiError::Server { status: 400, message: message.into(), code: code.into() };
        // No answer is not a no: the project may be there.
        assert!(add_problem(&ApiError::Unreachable, &repo, "Personal").contains("may have been added"));
        assert_eq!(add_problem(&server("conflict", ""), &repo, "Personal"), "weather-wall is already a project in Personal.");
        assert!(add_problem(&server("not_found", "That repo is gone"), &repo, "Personal").starts_with("That repo is gone. Nothing was added. It may have been made private"));
        assert_eq!(add_problem(&server("bad_request", "No."), &repo, "Personal"), "No. Nothing was added.");
        assert!(make_problem(&ApiError::Unreachable).contains("may have been made"));
        assert_eq!(make_problem(&server("busy", "The chat is working")), "The chat is working. Nothing was created.");
    }

    #[test]
    fn a_draft_shows_the_folder_for_the_name_typed() {
        let d = ProjectDraft::from_json(&json!({"name": "Recipe box", "folderLabel": "Personal / recipe-box-2", "agentsMd": "x", "drafted": "model", "files": {"count": 3, "skipped": [".env"], "complete": false}}));
        assert_eq!((d.folder("Recipe box"), d.folder("Soup & Co"), d.folder("  ")), ("Personal / recipe-box-2".into(), "Personal / soup-co".into(), "Personal / …".into()));
        assert_eq!((d.files, d.complete, d.by_model), (3, false, true));
        assert_eq!(slug(&"long name ".repeat(9)).len(), 39);
    }

    #[test]
    fn a_project_made_without_its_repo_says_both() {
        let made = Made::from_json(&json!({"project": {"id": "p", "name": "Recipe box"}, "repoError": "GitHub said no"})).unwrap();
        assert_eq!(made.note().unwrap(), "The project was made, the GitHub repo was not. GitHub said no.");
        assert_eq!(Made { repo_error: None, ..made }.note(), None);
    }

    #[test]
    fn only_a_plain_chat_becomes_a_project() {
        let chat = |v: Value| ChatSummary::from_json(&v).unwrap();
        assert!(can_become_project(&chat(json!({"id": "a"}))));
        assert!(!can_become_project(&chat(json!({"id": "a", "projectId": "p"}))));
        assert!(!can_become_project(&chat(json!({"id": "a", "kind": "auto"}))));
    }
}
