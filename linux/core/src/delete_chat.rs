//! Deleting a chat: asked first, gone at once, and brought back by Undo. The server keeps a
//! deleted chat for 30 days, so it is told right away. Undo before it has answered waits for the
//! answer: a chat brought back too early would be deleted after.

use crate::api::{order_chats, ChatSummary};

pub const ASK: &str = "Delete this chat?";
pub const KEPT: &str = "You can restore it for 30 days.";
/// How long "Chat deleted" stays, with its Undo.
pub const HOLD: std::time::Duration = std::time::Duration::from_secs(6);

/// What is to be done after a step.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Next {
    Nothing,
    /// Ask the server to bring it back.
    Restore,
    /// It is still there: say why.
    Back,
}

/// The chat that was deleted last.
#[derive(Clone, Debug, PartialEq)]
pub struct Deleted {
    pub chat: ChatSummary,
    /// It was the open one, which Undo opens again.
    pub was_open: bool,
    answered: bool,
    undone: bool,
    refused: bool,
}

impl Deleted {
    /// Takes it out of the lists.
    pub fn new(chat: ChatSummary, was_open: bool, lists: [&mut Vec<ChatSummary>; 2]) -> Deleted {
        lists.into_iter().for_each(|l| l.retain(|c| c.id != chat.id));
        Deleted { chat, was_open, answered: false, undone: false, refused: false }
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
        self.refused = !worked;
        match (worked, self.undone) {
            (true, true) => Next::Restore,
            (false, _) => Next::Back,
            _ => Next::Nothing,
        }
    }

    /// A list that was read meanwhile may still have it.
    pub fn hide(&self, list: &mut Vec<ChatSummary>) {
        if !self.undone && !self.refused {
            list.retain(|c| c.id != self.chat.id);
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
        let mut d = Deleted::new(chat("b", 2), true, [&mut all, &mut page]);
        assert_eq!((ids(&all), ids(&page)), (vec!["a", "c"], vec![]));
        let mut read_late = vec![chat("b", 2)];
        d.hide(&mut read_late);
        assert_eq!(ids(&read_late), Vec::<&str>::new());
        assert_eq!(d.answer(true), Next::Nothing);
        assert_eq!(d.undo(), Next::Restore);
        assert_eq!(d.undo(), Next::Nothing, "pressed twice");
        d.put_back(&mut all);
        d.put_back(&mut all);
        assert_eq!(ids(&all), ["a", "b", "c"]);
        d.hide(&mut all);
        assert_eq!(ids(&all), ["a", "b", "c"], "undone: nothing to hide");
    }

    #[test]
    fn undo_waits_for_the_answer_and_a_refusal_is_not_restored() {
        let mut d = Deleted::new(chat("b", 2), false, [&mut Vec::new(), &mut Vec::new()]);
        assert_eq!(d.undo(), Next::Nothing);
        assert_eq!(d.answer(true), Next::Restore);
        let mut d = Deleted::new(chat("b", 2), false, [&mut Vec::new(), &mut Vec::new()]);
        d.undo();
        assert_eq!(d.answer(false), Next::Back);
        let mut list = vec![chat("b", 2)];
        let mut d = Deleted::new(chat("b", 2), false, [&mut Vec::new(), &mut Vec::new()]);
        assert_eq!(d.answer(false), Next::Back);
        d.hide(&mut list);
        assert_eq!(ids(&list), ["b"], "refused: the list that is read next has it");
    }

    #[test]
    fn a_name_is_one_line_of_at_most_eighty() {
        assert_eq!(new_name("  Beds \n and  paths ", "Beds"), Some("Beds and paths".into()));
        assert_eq!((new_name("  ", "Beds"), new_name(" Beds", "Beds")), (None, None));
        assert_eq!(new_name(&"é".repeat(90), "").unwrap().chars().count(), 80);
    }
}
