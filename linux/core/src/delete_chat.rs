//! Deleting a chat: asked first, gone at once, and brought back by Undo. The server keeps a
//! deleted chat for 30 days, so it is told right away. Undo before it has answered waits for the
//! answer: a chat brought back too early would be deleted after.

use std::collections::HashMap;

use serde_json::Value;

use crate::api::{order_chats, ChatSummary};
use crate::chat_list::day_word;
use crate::json::JsonExt;

pub const ASK: &str = "Delete this chat?";
pub const KEPT: &str = "You can restore it for 30 days.";
/// Over the list of deleted chats.
pub const KEPT_ANY: &str = "You can restore a chat for 30 days.";
/// Instead of that list.
pub const NONE_GONE: &str = "No deleted chats";
/// How long "Chat deleted" stays, with its Undo.
pub const HOLD: std::time::Duration = std::time::Duration::from_secs(6);

/// A deleted chat the server still has.
#[derive(Clone, Debug, PartialEq)]
pub struct Gone {
    pub chat: ChatSummary,
    /// When it was deleted, in ms since 1970.
    pub at: i64,
}

impl Gone {
    pub fn from_json(v: &Value) -> Option<Gone> {
        // Without its time it is not known to be deleted.
        Some(Gone { chat: ChatSummary::from_json(v)?, at: v.i64_at("deletedAt")? })
    }
}

/// "Deleted yesterday"
pub fn when_deleted(at: i64, now: i64, offset_secs: i64) -> String {
    format!("Deleted {}", day_word(at, now, offset_secs))
}

/// What is to be done after a step.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Next {
    Nothing,
    /// Ask the server to bring it back.
    Restore,
    /// It is still there: say why.
    Back,
}

/// Which chats left the lists, and before which list was asked for: an answer that was on its way
/// meanwhile still names them.
#[derive(Clone, Debug, Default)]
pub struct Left {
    /// How many lists were asked for.
    asked: u64,
    /// How many chats were deleted here.
    deletes: u64,
    /// By chat: lists up to this one do not count. `u64::MAX` until the server has answered.
    gone: HashMap<String, u64>,
}

impl Left {
    /// A list is asked for: its number.
    pub fn ask(&mut self) -> u64 {
        self.asked += 1;
        self.asked
    }

    /// Deleted here, and the server is being told: the number of the delete.
    pub fn delete(&mut self, id: &str) -> u64 {
        self.gone.insert(id.to_owned(), u64::MAX);
        self.deletes += 1;
        self.deletes
    }

    /// The server has deleted it.
    pub fn deleted(&mut self, id: &str) {
        self.gone.insert(id.to_owned(), self.asked);
    }

    /// It is there again, or still.
    pub fn back(&mut self, id: &str) {
        self.gone.remove(id);
    }

    /// Takes what left since out of the list that was asked for as number `asked`.
    pub fn sift(&self, asked: u64, list: &mut Vec<ChatSummary>) {
        list.retain(|c| self.gone.get(&c.id).is_none_or(|n| asked > *n));
    }

    /// A `chats.changed` push. False: it was sent before the server heard of the delete, and says
    /// nothing.
    pub fn heard(&mut self, push: &Value) -> bool {
        let chat = push.get("chat");
        let Some(id) = push.str_at("chatId").or_else(|| chat?.str_at("id")) else { return true };
        if matches!(push.str_at("change"), Some("purged" | "deleted")) || chat.is_some_and(|c| c.val_at("deletedAt").is_some()) {
            self.deleted(id);
            return true;
        }
        if self.gone.get(id) == Some(&u64::MAX) {
            return false;
        }
        self.back(id);
        true
    }
}

/// The chat that was deleted last.
#[derive(Clone, Debug, PartialEq)]
pub struct Deleted {
    pub chat: ChatSummary,
    /// Which delete this is: the same chat can be brought back and deleted again.
    pub nr: u64,
    answered: bool,
    undone: bool,
}

impl Deleted {
    /// Takes it out of the lists.
    pub fn new(chat: ChatSummary, nr: u64, lists: [&mut Vec<ChatSummary>; 2]) -> Deleted {
        lists.into_iter().for_each(|l| l.retain(|c| c.id != chat.id));
        Deleted { chat, nr, answered: false, undone: false }
    }

    /// Undo was pressed.
    pub fn undo(&mut self) -> Next {
        if self.undone {
            return Next::Nothing;
        }
        self.undone = true;
        if self.answered {
            Next::Restore
        } else {
            Next::Nothing
        }
    }

    /// The server answered whether it is deleted.
    pub fn answer(&mut self, worked: bool) -> Next {
        self.answered = true;
        match (worked, self.undone) {
            (true, true) => Next::Restore,
            (false, _) => Next::Back,
            _ => Next::Nothing,
        }
    }

    /// Back in the list, where it was.
    pub fn put_back(&self, list: &mut Vec<ChatSummary>) {
        if !list.iter().any(|c| c.id == self.chat.id) {
            list.push(self.chat.clone());
            order_chats(list);
        }
    }
}

/// A name as the server takes it, or `None` when there is nothing to save.
pub fn new_name(typed: &str, now: &str) -> Option<String> {
    let name: String = typed.split_whitespace().collect::<Vec<_>>().join(" ").chars().take(80).collect();
    (!name.is_empty() && name != now).then_some(name)
}

#[cfg(test)]
mod tests {
    use super::*;
    use pretty_assertions::assert_eq;

    fn chat(id: &str, at: i64) -> ChatSummary {
        ChatSummary { id: id.into(), updated_at: at, ..ChatSummary::default() }
    }
    fn ids(l: &[ChatSummary]) -> Vec<&str> {
        l.iter().map(|c| c.id.as_str()).collect()
    }

    #[test]
    fn it_leaves_both_lists_and_undo_puts_it_where_it_was() {
        let (mut all, mut page) = (vec![chat("a", 3), chat("b", 2), chat("c", 1)], vec![chat("b", 2)]);
        let mut d = Deleted::new(chat("b", 2), 1, [&mut all, &mut page]);
        assert_eq!((ids(&all), ids(&page)), (vec!["a", "c"], vec![]));
        assert_eq!(d.answer(true), Next::Nothing);
        assert_eq!(d.undo(), Next::Restore);
        assert_eq!(d.undo(), Next::Nothing, "pressed twice");
        d.put_back(&mut all);
        d.put_back(&mut all);
        assert_eq!(ids(&all), ["a", "b", "c"]);
    }

    #[test]
    fn a_list_asked_for_before_a_delete_does_not_bring_the_chat_back() {
        let mut left = Left::default();
        let read = |left: &Left, nr: u64| {
            let mut list = vec![chat("a", 2), chat("b", 1)];
            left.sift(nr, &mut list);
            list.into_iter().map(|c| c.id).collect::<String>()
        };
        let before = left.ask();
        assert_eq!((left.delete("a"), left.delete("b")), (1, 2), "two in a row: both stay away");
        let meanwhile = left.ask();
        assert_eq!((read(&left, before), read(&left, meanwhile)), (String::new(), String::new()));
        left.deleted("a");
        left.deleted("b");
        assert_eq!(read(&left, meanwhile), "", "asked before the server had deleted them");
        let after = left.ask();
        assert_eq!(read(&left, after), "ab", "restored elsewhere: the server says so");
        left.back("b");
        assert_eq!(read(&left, before), "b", "undone");
    }

    #[test]
    fn a_push_from_before_the_delete_does_not_bring_it_back_and_one_after_a_restore_does() {
        use serde_json::json;
        let mut left = Left::default();
        let old = left.ask();
        let renamed = json!({"change": "updated", "chat": {"id": "a", "title": "Beds"}});
        assert!(left.heard(&renamed));
        left.delete("a");
        assert!(!left.heard(&renamed));
        assert!(left.heard(&json!({"change": "deleted", "chat": {"id": "a", "deletedAt": 5}})));
        assert!(left.heard(&json!({"change": "purged", "chatId": "b"})), "deleted on another device");
        let mut list = vec![chat("a", 1), chat("b", 1)];
        left.sift(old, &mut list);
        assert_eq!(ids(&list), Vec::<&str>::new());
        assert!(left.heard(&json!({"change": "restored", "chat": {"id": "a"}})));
        let mut list = vec![chat("a", 1), chat("b", 1)];
        left.sift(old, &mut list);
        assert_eq!(ids(&list), ["a"]);
    }

    #[test]
    fn undo_waits_for_the_answer_and_a_refusal_is_not_restored() {
        let mut d = Deleted::new(chat("b", 2), 1, [&mut Vec::new(), &mut Vec::new()]);
        assert_eq!(d.undo(), Next::Nothing);
        assert_eq!(d.answer(true), Next::Restore);
        let mut d = Deleted::new(chat("b", 2), 1, [&mut Vec::new(), &mut Vec::new()]);
        d.undo();
        assert_eq!(d.answer(false), Next::Back);
        let mut d = Deleted::new(chat("b", 2), 1, [&mut Vec::new(), &mut Vec::new()]);
        assert_eq!(d.answer(false), Next::Back);
    }

    #[test]
    fn a_deleted_chat_has_its_day_and_is_read_only_with_its_time() {
        let day = 86_400_000;
        let now = 20_000 * day + 1000;
        assert_eq!((when_deleted(now, now, 0), when_deleted(now - day, now, 0), when_deleted(now - 20 * day, now, 0)), ("Deleted today".into(), "Deleted yesterday".into(), "Deleted Sep 14".into()));
        assert_eq!(Gone::from_json(&serde_json::json!({"id": "a", "title": "Beds", "deletedAt": 5})).map(|g| (g.chat.title, g.at)), Some(("Beds".into(), 5)));
        assert_eq!(Gone::from_json(&serde_json::json!({"id": "a", "deletedAt": null})), None);
    }

    #[test]
    fn a_name_is_one_line_of_at_most_eighty() {
        assert_eq!(new_name("  Beds \n and  paths ", "Beds"), Some("Beds and paths".into()));
        assert_eq!((new_name("  ", "Beds"), new_name(" Beds", "Beds")), (None, None));
        assert_eq!(new_name(&"é".repeat(90), "").unwrap().chars().count(), 80);
    }
}
