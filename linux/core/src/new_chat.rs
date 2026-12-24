//! The new chat: plain wherever it is asked for, with a chip to put it in a project while
//! nothing was sent. The words and the order are those of the phone app.
//!
//! The chat is on the server from the start, and the server never moves one into a project. So
//! another project means another empty chat, and the chip always names the project the open chat
//! really is in.

use crate::api::{ChatSummary, ModelRef};
use crate::projects::Project;

pub const NO_PROJECT: &str = "No project";

/// The server drops a chat without a message after a day.
const KEPT_MS: i64 = 20 * 3_600_000;

/// The newest chat that was made here, while nothing was sent in it.
#[derive(Clone, Debug, PartialEq)]
pub struct Fresh {
    /// As the server answered it, with the project it is in.
    pub chat: ChatSummary,
    /// The project the person came from: the first to choose.
    pub from: Option<String>,
    pub made_at: i64,
    /// The model that was picked by hand in it.
    pub model: Option<ModelRef>,
    /// The effort it began with, and the one it has now.
    effort: Option<(String, String)>,
}

/// What "New chat" does.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Go {
    /// The empty one is still there: that one.
    Open(String),
    /// The open one is empty, in a project: it becomes a plain one, with what is in the box.
    Leave,
    Make,
}

impl Fresh {
    pub fn new(chat: ChatSummary, from: Option<String>, now: i64) -> Fresh {
        Fresh { chat, from, made_at: now, model: None, effort: None }
    }

    /// The one that takes its place in another project. A model picked by hand goes along.
    pub fn follow(&self, chat: ChatSummary, now: i64) -> Fresh {
        Fresh { from: self.from.clone(), model: self.model.clone(), ..Fresh::new(chat, None, now) }
    }

    pub fn project(&self) -> Option<&str> {
        self.chat.project_id.as_deref()
    }

    /// The effort the open chat shows; the first is its own.
    pub fn shows_effort(&mut self, now: &str) {
        if !now.is_empty() {
            self.effort.get_or_insert_with(|| (now.to_owned(), String::new())).1 = now.to_owned();
        }
    }

    /// What was picked by hand in it: the model, and the effort.
    pub fn picked(&self) -> (Option<&ModelRef>, Option<&str>) {
        let effort = self.effort.as_ref().filter(|(first, now)| self.model.is_some() || first != now).map(|e| e.1.as_str());
        (self.model.as_ref(), effort)
    }

    fn there(&self, now: i64) -> bool {
        now - self.made_at < KEPT_MS
    }
}

/// "New chat", wherever it is pressed, with `open` in the window.
pub fn plain(fresh: Option<&Fresh>, open: Option<&str>, now: i64) -> Go {
    match fresh.filter(|f| f.there(now)) {
        Some(f) if f.project().is_none() => Go::Open(f.chat.id.clone()),
        Some(f) if open == Some(f.chat.id.as_str()) => Go::Leave,
        _ => Go::Make,
    }
}

/// "New chat" on the page of `project`.
pub fn in_project(fresh: Option<&Fresh>, project: &str, now: i64) -> Go {
    match fresh.filter(|f| f.there(now) && f.project() == Some(project)) {
        Some(f) => Go::Open(f.chat.id.clone()),
        None => Go::Make,
    }
}

/// What a new chat's project can be: the one the person came from first, then the last used.
pub fn choices<'a>(projects: &'a [Project], from: Option<&str>) -> Vec<&'a Project> {
    let mut out: Vec<_> = projects.iter().filter(|p| p.can_new_chat()).collect();
    out.sort_by(|a, b| (from == Some(b.id.as_str())).cmp(&(from == Some(a.id.as_str()))).then(b.last_used().cmp(&a.last_used())).then(a.id.cmp(&b.id)));
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use pretty_assertions::assert_eq;

    fn fresh(id: &str, project: Option<&str>) -> Fresh {
        Fresh::new(ChatSummary { id: id.into(), project_id: project.map(str::to_owned), ..ChatSummary::default() }, None, 0)
    }

    #[test]
    fn new_chat_is_plain_and_does_not_pile_up_empty_ones() {
        assert_eq!(plain(None, Some("old"), 1), Go::Make);
        assert_eq!(plain(Some(&fresh("a", None)), Some("old"), 1), Go::Open("a".into()));
        assert_eq!(plain(Some(&fresh("a", Some("boat"))), Some("a"), 1), Go::Leave, "the way out of a project");
        assert_eq!(plain(Some(&fresh("a", Some("boat"))), Some("old"), 1), Go::Make);
        assert_eq!(plain(Some(&fresh("a", None)), Some("a"), KEPT_MS), Go::Make, "the server may have dropped it");
    }

    #[test]
    fn new_chat_on_a_project_is_in_that_project() {
        assert_eq!(in_project(Some(&fresh("a", None)), "boat", 1), Go::Make);
        assert_eq!(in_project(Some(&fresh("a", Some("shed"))), "boat", 1), Go::Make);
        assert_eq!(in_project(Some(&fresh("a", Some("boat"))), "boat", 1), Go::Open("a".into()));
    }

    #[test]
    fn the_choices_are_the_ones_a_chat_can_start_in_the_one_you_came_from_first() {
        let p = |id: &str, at: i64| Project { id: id.into(), last_worked_at: Some(at), ..Project::default() };
        let all = [p("a", 1), p("b", 3), p("c", 2), Project { archived: true, ..p("gone", 9) }, Project { download: Some((true, None)), ..p("broken", 8) }];
        let ids = |from| choices(&all, from).iter().map(|p| p.id.clone()).collect::<Vec<_>>();
        assert_eq!(ids(None), ["b", "c", "a"]);
        assert_eq!(ids(Some("a")), ["a", "b", "c"]);
        assert_eq!(ids(Some("gone")), ["b", "c", "a"]);
    }

    #[test]
    fn only_what_was_picked_by_hand_goes_along() {
        let mut f = fresh("a", None);
        assert_eq!(f.picked(), (None, None));
        f.shows_effort("");
        f.shows_effort("medium");
        assert_eq!(f.picked(), (None, None), "the profile's own is not a choice");
        f.shows_effort("high");
        assert_eq!(f.picked(), (None, Some("high")));
        let model = ModelRef { provider: "p".into(), id: "deep".into(), name: String::new() };
        f.model = Some(model.clone());
        let next = f.follow(ChatSummary { id: "b".into(), ..ChatSummary::default() }, 5);
        assert_eq!((next.model.as_ref(), next.made_at, next.chat.id.as_str()), (Some(&model), 5, "b"));
    }
}
