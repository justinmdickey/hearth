//! The parts of a chat that changed engine. A chat runs in one session at a time; the ones it
//! left can only be read, and each change has a handoff that says what the next engine was given.

use serde_json::Value;

use crate::json::JsonExt;

/// One side of a change: the model's name and the session it ran in.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Side {
    pub name: String,
    pub session: String,
}

/// What the next engine was given, in the server's words.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Handoff {
    pub id: String,
    pub at: i64,
    /// It goes with the person's next message.
    pub pending: bool,
    pub from: Side,
    pub to: Side,
    /// Back to an engine the chat used before, which still has its own memory.
    pub resumed: bool,
    pub carried: Vec<String>,
    pub not_carried: Vec<String>,
}

impl Handoff {
    pub fn from_json(v: &Value) -> Option<Handoff> {
        let side = |k: &str| {
            let s = |f: &str| v.get(k).and_then(|s| s.str_at(f)).unwrap_or("").trim().to_owned();
            Side { name: s("name"), session: s("sessionId") }
        };
        let labels = |k: &str| v.arr_at(k).iter().filter_map(|i| i.str_at("label")).filter(|l| !l.trim().is_empty()).map(str::to_owned).collect();
        Some(Handoff {
            id: v.str_at("id").filter(|s| !s.is_empty())?.to_owned(),
            at: v.i64_at("at").unwrap_or(0),
            pending: v.bool_at("pending") == Some(true),
            from: side("from"),
            to: side("to"),
            resumed: v.bool_at("resumed") == Some(true),
            carried: labels("carried"),
            not_carried: labels("notCarried"),
        })
    }

    /// The card's words. `sent`: a message has gone out since. `time`: when it happened.
    pub fn card(&self, sent: bool, time: &str) -> Card {
        let or = |name: &str, other: &str| if name.is_empty() { other.to_owned() } else { name.to_owned() };
        let (old, new) = (or(&self.from.name, "the other model"), or(&self.to.name, "the new model"));
        Card {
            line: if self.resumed { format!("Switched back from {old} to {new} · {time}") } else { format!("Switched from {old} to {new} · {time}") },
            title: if self.resumed { format!("Back to {new}") } else { format!("Handoff to {new}") },
            first: if self.resumed { format!("{new} still has its own memory of this chat. It also gets what happened while it was away:") } else { format!("{new} starts from a summary, not from {old}’s memory.") },
            waits: self.pending && !sent,
            folded: format!("Handed off to {new} · {time}"),
        }
    }
}

/// The words of a handoff's card.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Card {
    pub line: String,
    pub title: String,
    pub first: String,
    /// The next message carries it: the card stands open. After that it is one line.
    pub waits: bool,
    pub folded: String,
}

pub const WAITS: &str = "Sent with your next message.";
/// A switch while an answer is being written.
pub const BUSY: &str = "You can switch when this run ends.";

/// What is known of a chat's history.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Parts {
    /// Its sessions, oldest first. One used twice is there twice.
    pub sessions: Vec<String>,
    pub handoffs: Vec<Handoff>,
}

impl Parts {
    pub fn from_json(v: &Value) -> Parts {
        Parts { sessions: v.arr_at("sessions").iter().filter_map(|s| s.str_at("sessionId")).map(str::to_owned).collect(), handoffs: v.arr_at("handoffs").iter().filter_map(Handoff::from_json).collect() }
    }

    /// The server just answered a switch: the card can be drawn before the history is read.
    pub fn switched(&mut self, h: Handoff) {
        self.handoffs.retain(|x| x.id != h.id);
        self.handoffs.push(h);
    }

    /// The history as just read. A switch answered a moment ago may be newer than it.
    pub fn read(&mut self, fresh: Parts) {
        let newer: Vec<Handoff> = self.handoffs.drain(..).filter(|h| fresh.handoffs.iter().all(|x| x.id != h.id)).collect();
        *self = fresh;
        self.handoffs.extend(newer);
    }

    /// The change that led into the session `active`, which the chat runs in now.
    pub fn current(&self, active: &str) -> Option<&Handoff> {
        self.handoffs.iter().rev().find(|h| h.to.session == active).or_else(|| self.handoffs.last().filter(|h| h.to.session.is_empty()))
    }

    /// The sessions the chat has left, oldest first, once each.
    pub fn earlier(&self, active: &str) -> Vec<String> {
        let mut out: Vec<String> = Vec::new();
        for s in self.sessions.iter().filter(|s| *s != active) {
            if !out.contains(s) {
                out.push(s.clone());
            }
        }
        out
    }

    /// An earlier part, named after the model it ran on.
    pub fn title(&self, session: &str) -> String {
        let left = self.handoffs.iter().rev().find(|h| h.from.session == session).map(|h| &h.from.name);
        let name = left.or_else(|| self.handoffs.iter().rev().find(|h| h.to.session == session).map(|h| &h.to.name));
        name.filter(|n| !n.is_empty()).map_or("Earlier".to_owned(), |n| format!("Earlier · with {n}"))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn parts() -> Parts {
        let side = |name: &str, s: &str| json!({"name": name, "sessionId": s});
        Parts::from_json(&json!({
            "sessions": [{"sessionId": "a"}, {"sessionId": "b"}, {"sessionId": "a"}],
            "handoffs": [
                {"id": "1", "at": 5, "from": side("Ember", "a"), "to": side("Kindle", "b"), "carried": [{"kind": "messages", "label": "Your last 2 messages"}], "notCarried": [{"kind": "x"}]},
                {"id": "2", "at": 9, "pending": true, "resumed": true, "from": side("Kindle", "b"), "to": side("Ember", "a")},
            ]
        }))
    }

    #[test]
    fn the_parts_a_chat_left_are_named_after_their_model() {
        let p = parts();
        assert_eq!(p.earlier("a"), ["b"]);
        assert_eq!(p.earlier("c"), ["a", "b"]);
        assert_eq!((p.title("b").as_str(), p.title("z").as_str()), ("Earlier · with Kindle", "Earlier"));
        assert_eq!(p.current("a").unwrap().id, "2");
        assert_eq!(p.current("b").unwrap().id, "1");
        assert!(p.current("c").is_none());
        assert_eq!((p.handoffs[0].carried.len(), p.handoffs[0].not_carried.len()), (1, 0));
    }

    #[test]
    fn a_switch_answered_just_now_outlives_an_older_list() {
        let mut p = Parts::default();
        p.switched(Handoff { id: "3".into(), ..Handoff::default() });
        p.read(parts());
        assert_eq!(p.handoffs.iter().map(|h| h.id.as_str()).collect::<Vec<_>>(), ["1", "2", "3"]);
        p.read(parts());
        assert_eq!(p.handoffs.len(), 3);
    }

    #[test]
    fn the_card_waits_open_until_a_message_went() {
        let p = parts();
        let (first, back) = (p.handoffs[0].card(false, "9:05 AM"), p.handoffs[1].card(false, "9:05 AM"));
        assert_eq!(first.line, "Switched from Ember to Kindle · 9:05 AM");
        assert_eq!(first.first, "Kindle starts from a summary, not from Ember’s memory.");
        assert!(!first.waits && back.waits && !p.handoffs[1].card(true, "").waits);
        assert_eq!((back.line.as_str(), back.title.as_str()), ("Switched back from Kindle to Ember · 9:05 AM", "Back to Ember"));
    }
}
