//! Auto ship: a project that ships by itself. Switching it on is a yes to the release files
//! exactly as they were seen, so every yes carries the version that was on screen.

use serde_json::{json, Value};

use crate::api::ApiError;
use crate::json::JsonExt;
use crate::projects::{Features, Project};

pub const TITLE: &str = "Auto ship";
pub const NOTE: &str = "Ships by itself when AGENTS.md says so and the checks pass";

/// AGENTS.md, the workflows, and the scripts and build files its steps name.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct ReleaseFiles {
    pub version: String,
    /// The files that changed since the last yes.
    pub changed: Vec<String>,
}

impl ReleaseFiles {
    /// `None` without a version: a yes to that would be a yes to nothing in particular.
    pub fn from_json(v: Option<&Value>) -> Option<ReleaseFiles> {
        let v = v?;
        let version = v.str_at("version").filter(|s| !s.trim().is_empty())?.to_owned();
        Some(ReleaseFiles { version, changed: v.arr_at("changed").iter().filter_map(Value::as_str).filter(|s| !s.trim().is_empty()).map(str::to_owned).collect() })
    }
}

/// The question before a yes. It keeps the files as they were when it was asked.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Ask {
    pub files: ReleaseFiles,
    /// It is on and paused; else it is off.
    pub resume: bool,
    /// Asked again, because the files changed while the person was looking.
    pub changed: bool,
}

/// What the person wants.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Wish {
    /// On, or on again: a yes to this version of the release files.
    On(String),
    Off,
}

impl Wish {
    pub(crate) fn body(&self) -> Value {
        match self {
            Wish::On(seen) => json!({ "autoShip": true, "releaseFiles": seen }),
            Wish::Off => json!({ "autoShip": false }),
        }
    }

    /// Why it did not happen.
    pub fn refused(&self, e: &ApiError) -> String {
        match e {
            ApiError::Unreachable => format!("Couldn’t turn {} auto ship: no connection.", if *self == Wish::Off { "off" } else { "on" }),
            e => e.plain(),
        }
    }
}

/// How the server took it.
#[derive(Clone, Debug, PartialEq)]
pub enum Answer {
    Done(Box<Project>),
    /// Nothing was switched: the release files are not the ones that were seen.
    Changed(ReleaseFiles),
}

/// The switch is there where the server can do it and AGENTS.md can say when. One that is on
/// can always be switched off.
pub fn offered(p: &Project, f: &Features) -> bool {
    f.ship_chat && p.release_files.is_some() && !p.archived && p.has_files() && (p.agents.is_some() || p.auto_ship)
}

pub fn paused(p: &Project) -> bool {
    p.auto_ship && p.auto_ship_paused
}

fn names(files: &[String]) -> Option<String> {
    match files {
        [] => None,
        [one] => Some(one.clone()),
        [most @ .., last] => Some(format!("{} and {last}", most.join(", "))),
    }
}

/// Every changed file is named: Resume is a yes to all of them.
pub fn paused_line(p: &Project) -> Option<String> {
    let changed = p.release_files.as_ref().and_then(|f| names(&f.changed));
    paused(p).then(|| format!("Auto ship is paused: {} changed", changed.as_deref().unwrap_or("a release file")))
}

impl Ask {
    pub fn title(&self) -> &'static str {
        if self.resume {
            "Resume auto ship?"
        } else {
            "Turn on auto ship?"
        }
    }

    pub fn text(&self) -> String {
        if self.changed {
            return format!("{} changed since you looked. Read what changed before you say yes.", names(&self.files.changed).as_deref().unwrap_or("The release files"));
        }
        "You say yes to the release files as they are now: AGENTS.md, the workflows, and the scripts and build files its steps name. If one changes, auto ship pauses.".to_owned()
    }

    pub fn yes(&self) -> &'static str {
        if self.resume {
            "Resume"
        } else {
            "Turn on"
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::projects::{state_line, Tone};

    fn project(v: Value) -> Project {
        let mut base = json!({"id": "p1", "name": "Recipe box", "agents": {"exists": true, "lines": 4, "version": "a1"}, "releaseFiles": {"version": "r1", "changed": []}});
        for (k, val) in v.as_object().unwrap() {
            base[k] = val.clone();
        }
        Project::from_json(&base).unwrap()
    }

    fn on() -> Features {
        Features::from_json(&json!({"projects": 1, "shipChat": 1}))
    }

    #[test]
    fn the_switch_is_there_only_where_it_can_work() {
        assert!(offered(&project(json!({})), &on()));
        assert!(!offered(&project(json!({})), &Features::from_json(&json!({"projects": 1, "ship": 1}))));
        assert!(!offered(&project(json!({"archived": true})), &on()));
        assert!(!offered(&project(json!({"state": "cloning"})), &on()));
        assert!(!offered(&project(json!({"releaseFiles": {"version": " "}})), &on()), "a yes needs a version");
        assert!(!offered(&project(json!({"agents": {"exists": false}})), &on()));
        assert!(offered(&project(json!({"agents": {"exists": false}, "autoShip": true})), &on()), "one that is on can be switched off");
    }

    #[test]
    fn a_pause_names_every_file_and_is_the_state_of_an_idle_project() {
        let p = |changed: Value| project(json!({"autoShip": true, "autoShipPaused": true, "releaseFiles": {"version": "r2", "changed": changed}}));
        assert_eq!(paused_line(&p(json!(["AGENTS.md"]))).unwrap(), "Auto ship is paused: AGENTS.md changed");
        assert_eq!(paused_line(&p(json!(["a", "b", "c"]))).unwrap(), "Auto ship is paused: a, b and c changed");
        assert_eq!(paused_line(&p(json!([]))).unwrap(), "Auto ship is paused: a release file changed");
        assert_eq!(state_line(&p(json!([])), 0, 0), ("Auto ship paused".to_owned(), Tone::Act));
        // Off is off, whatever else is said.
        assert_eq!(paused_line(&project(json!({"autoShipPaused": true}))), None);
        // Something more urgent comes first.
        let busy = project(json!({"autoShip": true, "autoShipPaused": true, "state": "needs_you", "stateDetail": "checks_failed"}));
        assert_eq!(state_line(&busy, 0, 0).0, "Needs you · checks failed");
    }

    #[test]
    fn a_yes_carries_the_version_that_was_seen() {
        assert_eq!(Wish::On("r7".into()).body(), json!({"autoShip": true, "releaseFiles": "r7"}));
        assert_eq!(Wish::Off.body(), json!({"autoShip": false}));
        assert_eq!(Wish::Off.refused(&ApiError::Unreachable), "Couldn’t turn off auto ship: no connection.");
    }

    #[test]
    fn a_question_asked_again_says_what_changed() {
        let ask = |changed: &[&str]| Ask { files: ReleaseFiles { version: "r2".into(), changed: changed.iter().map(|s| (*s).to_owned()).collect() }, resume: false, changed: true };
        assert_eq!(ask(&["AGENTS.md", "release.yml"]).text(), "AGENTS.md and release.yml changed since you looked. Read what changed before you say yes.");
        assert!(ask(&[]).text().starts_with("The release files changed"));
    }
}
