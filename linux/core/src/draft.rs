//! What happens to the message box when a message comes back.
//!
//! A message the server refused (or never answered) goes back into the box so it is not lost.
//! By then the person may have typed something else. The returned words go ABOVE whatever was
//! typed since, and nothing typed is ever dropped. If the message turns out to have arrived
//! after all, the returned words are taken out again so it is not sent twice.

use std::collections::HashMap;
use std::sync::mpsc;

use crate::cache::Cache;
use crate::pictures::Picture;

/// What is in the message box of one chat.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Draft {
    pub text: String,
    pub pictures: Vec<Picture>,
    pub files: Vec<crate::attach::BoxFile>,
    /// Messages among the words that came back, with the id each had: sent again unchanged, one
    /// goes out under its old id, so a message that did arrive is not run twice.
    pub came_back: Vec<(String, String)>,
}

impl Draft {
    /// Nothing worth keeping.
    pub fn is_empty(&self) -> bool {
        self.text.trim().is_empty() && self.pictures.is_empty() && self.files.is_empty()
    }
}

enum Job {
    Save(String, Draft),
    Sync(mpsc::Sender<()>),
}

/// The drafts of one server on disk. They outlive the app, a crash, a token the server no
/// longer takes, and Disconnect. Written on a thread of their own, in order, newest only.
#[derive(Clone)]
pub struct Drafts {
    cache: Cache,
    server: String,
    jobs: mpsc::Sender<Job>,
}

impl Drafts {
    pub fn new(cache: Cache, server: &str) -> Drafts {
        let (jobs, todo) = mpsc::channel();
        let (disk, home) = (cache.clone(), server.to_owned());
        std::thread::spawn(move || {
            // The pictures each file holds, so that typing does not write them again.
            let mut held: HashMap<String, Vec<Picture>> = HashMap::new();
            while let Ok(first) = todo.recv() {
                let (mut newest, mut waiting) = (HashMap::new(), Vec::new());
                for job in std::iter::once(first).chain(todo.try_iter()) {
                    match job {
                        Job::Save(chat, draft) => drop(newest.insert(chat, draft)),
                        Job::Sync(done) => waiting.push(done),
                    }
                }
                for (chat, draft) in newest {
                    let changed = held.get(&chat) != Some(&draft.pictures);
                    disk.save_draft(&home, &chat, &draft, changed);
                    held.insert(chat, draft.pictures);
                }
                for done in waiting {
                    let _ = done.send(());
                }
            }
        });
        Drafts { cache, server: server.to_owned(), jobs }
    }

    /// Keeps the box of `chat`, soon.
    pub fn save(&self, chat: &str, draft: Draft) {
        let _ = self.jobs.send(Job::Save(chat.to_owned(), draft));
    }

    /// Returns when everything saved so far is on disk.
    pub fn sync(&self) {
        let (done, wait) = mpsc::channel();
        if self.jobs.send(Job::Sync(done)).is_ok() {
            let _ = wait.recv();
        }
    }

    pub fn load(&self, chat: &str) -> Draft {
        self.sync();
        self.cache.load_draft(&self.server, chat)
    }
}

/// The box after `returned` comes back, given what is in it now.
pub fn merge_returned(current: &str, returned: &str) -> String {
    let returned = returned.trim_end_matches('\n');
    if returned.trim().is_empty() {
        return current.to_owned();
    }
    if current.trim().is_empty() {
        return returned.to_owned();
    }
    // Already there (it came back twice, or the person never cleared it): leave the box alone.
    if current == returned || current.starts_with(&format!("{returned}\n")) {
        return current.to_owned();
    }
    format!("{returned}\n{current}")
}

/// The box after a returned message arrived after all: its words are removed if they are still
/// at the top untouched; anything else in the box stays.
pub fn retract_returned(current: &str, returned: &str) -> String {
    let returned = returned.trim_end_matches('\n');
    if returned.is_empty() {
        return current.to_owned();
    }
    if current == returned {
        return String::new();
    }
    match current.strip_prefix(&format!("{returned}\n")) {
        Some(rest) => rest.to_owned(),
        None => current.to_owned(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_draft_is_there_after_a_restart_and_gone_when_the_box_is_empty() {
        let dir = tempfile::tempdir().unwrap();
        let cache = Cache::at(dir.path().join("chats"));
        let picture = Picture::new("image/jpeg", "QUJD");
        let draft = Draft { text: "half a thought".into(), pictures: vec![picture], files: Vec::new(), came_back: vec![("half a thought".into(), "m-1".into())] };
        let drafts = Drafts::new(cache.clone(), "https://hearth.example.com");
        drafts.save("chat-1", Draft { text: "half".into(), ..Draft::default() });
        drafts.save("chat-1", draft.clone());
        drafts.sync();
        // Another run of the app, and the saved copies cleared: still there, for this server only.
        cache.clear();
        assert_eq!(Drafts::new(cache.clone(), "https://hearth.example.com").load("chat-1"), draft);
        assert_eq!(Drafts::new(cache.clone(), "https://other.example.com").load("chat-1"), Draft::default());
        // Only the words change: the pictures stay as they are.
        drafts.save("chat-1", Draft { text: "a whole thought".into(), ..draft.clone() });
        assert_eq!(drafts.load("chat-1"), Draft { text: "a whole thought".into(), ..draft });
        drafts.save("chat-1", Draft::default());
        assert_eq!(drafts.load("chat-1"), Draft::default());
        assert_eq!(std::fs::read_dir(dir.path().join("chats")).unwrap().count(), 0);
    }

    #[test]
    fn a_returned_message_fills_an_empty_box() {
        assert_eq!(merge_returned("", "water the plants"), "water the plants");
        assert_eq!(merge_returned("  \n", "water the plants"), "water the plants");
    }

    #[test]
    fn it_goes_above_what_was_typed_since() {
        assert_eq!(merge_returned("and feed the cat", "water the plants"), "water the plants\nand feed the cat");
    }

    #[test]
    fn typing_that_happens_to_start_like_it_is_not_taken_for_an_echo() {
        // The phone once treated the returning words as an echo of typing and lost one of the two.
        assert_eq!(merge_returned("water", "water the plants"), "water the plants\nwater");
        assert_eq!(merge_returned("water the plants too", "water the plants"), "water the plants\nwater the plants too");
    }

    #[test]
    fn coming_back_twice_does_not_double_it() {
        let once = merge_returned("next thing", "water the plants");
        assert_eq!(merge_returned(&once, "water the plants"), once);
        assert_eq!(merge_returned("water the plants", "water the plants"), "water the plants");
    }

    #[test]
    fn nothing_returned_changes_nothing() {
        assert_eq!(merge_returned("typing", ""), "typing");
        assert_eq!(merge_returned("typing", " \n"), "typing");
    }

    #[test]
    fn a_message_that_arrived_after_all_is_taken_out_again() {
        assert_eq!(retract_returned("water the plants", "water the plants"), "");
        assert_eq!(retract_returned("water the plants\nnext thing", "water the plants"), "next thing");
    }

    #[test]
    fn retracting_never_removes_edited_text() {
        assert_eq!(retract_returned("water the plants today", "water the plants"), "water the plants today");
        assert_eq!(retract_returned("something else", "water the plants"), "something else");
        assert_eq!(retract_returned("", "water the plants"), "");
    }

    #[test]
    fn multi_line_messages_come_back_whole() {
        let msg = "line one\nline two";
        let merged = merge_returned("typed", msg);
        assert_eq!(merged, "line one\nline two\ntyped");
        assert_eq!(retract_returned(&merged, msg), "typed");
    }
}
