//! Editing one text that others can change too (a project's AGENTS.md). The rule: what is
//! typed is never lost and never overwrites what somebody else wrote. A failed save keeps it;
//! a save refused because the text changed keeps both and lets the person choose; an
//! unfinished edit comes back after the app was closed.

use serde_json::Value;

use crate::api::ApiError;
use crate::draft::Draft;
use crate::json::JsonExt;

/// The text on the server, with the version it was read at (`none` = there is no file yet).
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Doc {
    pub text: String,
    pub version: String,
    pub exists: bool,
}

impl Doc {
    pub fn from_json(v: &Value) -> Doc {
        let exists = v.bool_at("exists") != Some(false);
        Doc { text: v.str_at("text").unwrap_or("").to_owned(), version: v.str_at("version").unwrap_or("none").to_owned(), exists }
    }
}

/// How a save ended when the server answered.
#[derive(Clone, Debug, PartialEq)]
pub enum Saved {
    Done(Doc),
    /// Somebody else changed the text since. Nothing was written; this is theirs.
    Changed(Doc),
}

/// Which of two versions was kept just now.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kept {
    Mine,
    Theirs,
}

/// One text being edited. `text` is what is in the box; `base` what the server had when it
/// was read; `theirs` is set while the server has another one and the person has to choose.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Edit {
    pub text: String,
    pub base: Option<Doc>,
    pub theirs: Option<Doc>,
    pub loading: bool,
    pub saving: bool,
    pub problem: Option<String>,
    /// The text came back from this computer's copy of an unfinished edit.
    pub restored: bool,
    /// The one that was not kept, and which one was.
    pub set_aside: Option<(String, Kept)>,
    /// The version typed on, of a text that came back before the server's was read.
    typed_on: Option<String>,
    /// What "keep mine" is replacing, until the save is done.
    replacing: Option<String>,
}

/// The unfinished edit as the box of a chat is kept on disk; the version typed on goes along.
pub fn to_draft(text: &str, version: &str) -> Draft {
    Draft { text: text.to_owned(), pictures: Vec::new(), files: Vec::new(), came_back: vec![("version".to_owned(), version.to_owned())] }
}

/// The name an AGENTS.md is kept under, beside the boxes of the chats.
pub fn draft_key(project: &str) -> String {
    format!("agents:{project}")
}

/// Where the version that was not kept stays.
pub fn aside_key(project: &str) -> String {
    format!("agents-aside:{project}")
}

impl Edit {
    /// Opens the editor: with what was typed and not saved last time, if anything.
    pub fn open(kept: &Draft) -> Edit {
        let typed_on = kept.came_back.first().map(|(_, version)| version.clone());
        let restored = !kept.text.is_empty();
        Edit { text: kept.text.clone(), restored, typed_on: typed_on.filter(|_| restored), loading: true, ..Edit::default() }
    }

    /// Something in the box that the server has not got.
    pub fn dirty(&self) -> bool {
        match &self.base {
            Some(base) => self.text != base.text,
            None => !self.text.is_empty(),
        }
    }

    pub fn can_save(&self) -> bool {
        self.base.is_some() && !self.loading && !self.saving && self.theirs.is_none() && self.dirty()
    }

    /// What to keep on this computer now: the typed text and the version it was typed on.
    pub fn to_keep(&self) -> Draft {
        if !self.dirty() {
            return Draft::default();
        }
        to_draft(&self.text, self.typed_on.as_deref().or(self.base.as_ref().map(|b| b.version.as_str())).unwrap_or(""))
    }

    /// The server's text arrived: at opening, or because a push said it changed.
    pub fn read(&mut self, doc: Doc) {
        self.loading = false;
        self.problem = None;
        if self.saving {
            return;
        }
        let typed_on = self.typed_on.clone().or(self.base.as_ref().map(|b| b.version.clone()));
        if !self.dirty() || self.text == doc.text {
            // Nothing typed, or the very same words: the server's text simply shows.
            self.text = doc.text.clone();
            (self.base, self.theirs, self.restored, self.typed_on) = (Some(doc), None, false, None);
        } else if typed_on.is_none_or(|v| v == doc.version) {
            (self.base, self.theirs, self.typed_on) = (Some(doc), None, None);
        } else {
            // It moved on while the text was being typed: keep both and ask.
            self.theirs = Some(doc);
        }
    }

    /// The server's text could not be read.
    pub fn read_failed(&mut self, e: &ApiError) {
        self.loading = false;
        self.problem = Some(format!("Couldn’t load it. {}.", e.plain().trim_end_matches('.')));
    }

    pub fn typed(&mut self, text: &str) {
        if self.text == text {
            return;
        }
        self.text = text.to_owned();
        self.set_aside = None;
        if self.base.is_some() {
            self.problem = None;
        }
    }

    /// Starts a save: the text and the version it goes over. `None` while it cannot be saved.
    pub fn save(&mut self) -> Option<(String, String)> {
        if !self.can_save() {
            return None;
        }
        self.saving = true;
        self.problem = None;
        Some((self.text.clone(), self.base.as_ref()?.version.clone()))
    }

    /// The save of `sent` ended.
    pub fn saved(&mut self, sent: &str, result: Result<Saved, ApiError>) {
        self.saving = false;
        let replacing = self.replacing.take();
        match result {
            Ok(Saved::Done(doc)) => {
                // Typing went on meanwhile: the box keeps it, on top of what is saved now.
                self.base = Some(Doc { text: sent.to_owned(), exists: true, ..doc });
                (self.restored, self.typed_on) = (false, None);
                self.set_aside = replacing.map(|text| (text, Kept::Mine));
            }
            Ok(Saved::Changed(theirs)) => self.theirs = Some(theirs),
            // No answer is not a no: the next look at the server's text tells.
            Err(ApiError::Unreachable) => self.problem = Some("Not saved: the server did not answer. Your text is kept on this computer.".to_owned()),
            Err(e) => self.problem = Some(format!("Not saved. {}. Your text is kept on this computer.", e.plain().trim_end_matches('.'))),
        }
    }

    /// Keep mine: it goes over the version that is there now, which is set aside.
    pub fn keep_mine(&mut self) -> Option<(String, String)> {
        let theirs = self.theirs.take()?;
        self.replacing = Some(theirs.text.clone());
        self.base = Some(theirs);
        self.typed_on = None;
        self.save()
    }

    /// Keep the saved one; mine is set aside.
    pub fn keep_theirs(&mut self) {
        let Some(theirs) = self.theirs.take() else { return };
        self.set_aside = Some((std::mem::replace(&mut self.text, theirs.text.clone()), Kept::Theirs));
        (self.base, self.restored, self.typed_on, self.problem) = (Some(theirs), false, None, None);
    }

    /// Throws away what was typed: the server's text comes back.
    pub fn discard(&mut self) {
        if let Some(theirs) = self.theirs.take() {
            self.base = Some(theirs);
        }
        self.text = self.base.as_ref().map(|b| b.text.clone()).unwrap_or_default();
        (self.restored, self.typed_on, self.problem) = (false, None, None);
    }

    /// A push says the text has this version now: whether to read it again.
    pub fn is_news(&self, version: &str) -> bool {
        !self.loading && !self.saving && self.base.as_ref().is_some_and(|b| b.version != version) && self.theirs.as_ref().is_none_or(|t| t.version != version)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn doc(text: &str, version: &str) -> Doc {
        Doc { text: text.into(), version: version.into(), exists: true }
    }

    fn opened(text: &str, version: &str) -> Edit {
        let mut e = Edit::open(&Draft::default());
        e.read(doc(text, version));
        e
    }

    #[test]
    fn a_save_goes_over_the_version_it_was_read_at() {
        let mut e = opened("one", "v1");
        assert!(!e.can_save());
        e.typed("two");
        assert_eq!(e.save(), Some(("two".into(), "v1".into())));
        assert_eq!(e.save(), None, "not twice");
        e.typed("two and more");
        e.saved("two", Ok(Saved::Done(doc("", "v2"))));
        assert!(e.can_save(), "what was typed during the save is still to be saved");
        assert_eq!(e.save(), Some(("two and more".into(), "v2".into())));
    }

    #[test]
    fn a_text_somebody_else_changed_is_never_overwritten() {
        let mut e = opened("one", "v1");
        e.typed("mine");
        e.save();
        e.saved("mine", Ok(Saved::Changed(doc("theirs", "v2"))));
        assert_eq!(e.save(), None, "no save until the person has chosen");
        assert_eq!((e.text.as_str(), e.can_save()), ("mine", false));
        let mut other = e.clone();

        assert_eq!(e.keep_mine(), Some(("mine".into(), "v2".into())));
        e.saved("mine", Ok(Saved::Done(doc("mine", "v3"))));
        assert_eq!(e.set_aside, Some(("theirs".into(), Kept::Mine)));
        assert!(!e.dirty());

        other.keep_theirs();
        assert_eq!((other.text.as_str(), other.set_aside.clone()), ("theirs", Some(("mine".into(), Kept::Theirs))));
        assert!(!other.dirty());
    }

    #[test]
    fn keeping_mine_asks_again_when_it_changed_once_more() {
        let mut e = opened("one", "v1");
        e.typed("mine");
        e.save();
        e.saved("mine", Ok(Saved::Changed(doc("theirs", "v2"))));
        e.keep_mine();
        e.saved("mine", Ok(Saved::Changed(doc("theirs again", "v3"))));
        assert_eq!((e.text.as_str(), e.theirs.as_ref().map(|t| t.version.as_str()), &e.set_aside), ("mine", Some("v3"), &None));
    }

    #[test]
    fn an_unfinished_edit_comes_back_and_notices_a_change() {
        let mut e = opened("one", "v1");
        e.typed("mine");
        let kept = e.to_keep();
        let mut same = Edit::open(&kept);
        assert!(!same.can_save(), "not before the server's text is known");
        same.read(doc("one", "v1"));
        assert_eq!((same.text.as_str(), same.restored, same.can_save()), ("mine", true, true));

        let mut changed = Edit::open(&kept);
        changed.read(doc("theirs", "v2"));
        assert_eq!((changed.text.as_str(), changed.theirs.is_some(), changed.can_save()), ("mine", true, false));
        // Closed again without choosing: it still asks the next time.
        let mut again = Edit::open(&changed.to_keep());
        again.read(doc("theirs", "v2"));
        assert!(again.theirs.is_some());

        // The save had arrived after all: nothing to choose.
        let mut arrived = Edit::open(&kept);
        arrived.read(doc("mine", "v2"));
        assert!(!arrived.dirty() && arrived.theirs.is_none() && arrived.to_keep().is_empty());
    }

    #[test]
    fn a_failed_save_keeps_the_text_and_says_so() {
        let mut e = opened("one", "v1");
        e.typed("mine");
        e.save();
        e.saved("mine", Err(ApiError::Unreachable));
        assert!(e.problem.as_deref().is_some_and(|p| p.contains("kept on this computer")));
        assert!(e.can_save() && e.to_keep().text == "mine");
        e.discard();
        assert_eq!((e.text.as_str(), e.dirty(), &e.problem), ("one", false, &None));
    }

    #[test]
    fn a_change_elsewhere_shows_or_asks() {
        let mut e = opened("one", "v1");
        assert!(e.is_news("v2") && !e.is_news("v1"));
        e.read(doc("two", "v2"));
        assert_eq!(e.text, "two");
        e.typed("two, mine");
        e.read(doc("three", "v3"));
        assert_eq!((e.text.as_str(), e.theirs.is_some(), e.is_news("v3")), ("two, mine", true, false));
    }

    #[test]
    fn a_project_without_the_file_gets_its_first() {
        let mut e = Edit::open(&Draft::default());
        e.read(Doc::from_json(&serde_json::json!({"exists": false, "text": "", "version": "none"})));
        e.typed("# Atlas");
        assert_eq!(e.save(), Some(("# Atlas".into(), "none".into())));
    }

    #[test]
    fn an_edit_that_could_not_be_read_first_is_not_saved_over_anything() {
        let mut e = Edit::open(&to_draft("mine", "v1"));
        e.read_failed(&ApiError::Unreachable);
        assert!(!e.can_save() && e.text == "mine" && e.problem.is_some());
        e.read(doc("one", "v1"));
        assert!(e.can_save() && e.problem.is_none());
    }
}
