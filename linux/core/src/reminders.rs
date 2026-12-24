//! Reminders that came (hearth-server `docs/reminders.md`), of every profile: which ones wait, what
//! is said about them, and the small sound they come with. They arrive with `chats.changed`,
//! which is sent once: after every connection the Inbox of each profile is read for the rest.

use std::collections::{HashMap, HashSet};
use std::f64::consts::TAU;

use serde_json::Value;

use crate::api::{Api, ApiError, ChatSummary};
use crate::approval::visible;
use crate::inbox;
use crate::json::JsonExt;
use crate::questions::Noted;

/// The `reminder` of a chat: the newest one that was not seen yet.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Reminder {
    pub text: String,
    /// When it came, and when it was meant to.
    pub at: i64,
    pub due: i64,
    pub late: bool,
}

impl Reminder {
    pub fn from_json(v: &Value) -> Option<Reminder> {
        let at = v.i64_at("at").filter(|at| *at > 0)?;
        let text = v.str_at("text").filter(|t| !t.trim().is_empty())?.to_owned();
        Some(Reminder { text, at, due: v.i64_at("due").unwrap_or(at), late: v.bool_at("late") == Some(true) })
    }

    /// Its words, and first when it was due if it comes late.
    pub fn words(&self, now: i64, offset_at: &dyn Fn(i64) -> i64) -> String {
        let due = self.late.then(|| format!("Was due {}\n", inbox::due_label(self.due, now, offset_at)));
        due.unwrap_or_default() + &visible(&self.text)
    }
}

/// A reminder that waits in `chat`.
#[derive(Clone, Debug, PartialEq)]
pub struct Waiting {
    pub chat: ChatSummary,
    pub reminder: Reminder,
}

impl Waiting {
    fn of(chat: &ChatSummary) -> Option<Waiting> {
        Some(Waiting { reminder: chat.reminder.clone()?, chat: chat.clone() })
    }

    /// The person put the chat away for now.
    fn snoozed(&self) -> bool {
        self.chat.inbox.as_ref().is_some_and(|m| m.state == "snoozed")
    }

    /// One reminder of one chat, also after a restart.
    fn key(&self) -> String {
        format!("{}@{}", self.chat.id, self.reminder.at)
    }
}

#[derive(Clone, Debug, Default)]
pub struct Reminders {
    waiting: HashMap<String, Waiting>,
    /// Every profile was asked on this connection: one that is not here does not wait.
    loaded: bool,
    /// Chats that said something while the lists were being read: what they said is newer.
    heard: HashSet<String>,
}

impl Reminders {
    pub fn connected(&mut self) {
        self.loaded = false;
    }

    /// `chats.changed`. True when something is different.
    pub fn changed(&mut self, frame: &Value) -> bool {
        let chat = frame.val_at("chat");
        let Some(id) = chat.and_then(|c| c.str_at("id")).or_else(|| frame.str_at("chatId")).map(str::to_owned) else { return false };
        let deleted = chat.and_then(|c| c.val_at("deletedAt")).is_some_and(|d| !d.is_null());
        let now = chat.filter(|_| !deleted).and_then(ChatSummary::from_json).as_ref().and_then(Waiting::of);
        self.heard.insert(id.clone());
        let was = match now.clone() {
            Some(w) => self.waiting.insert(id, w),
            None => self.waiting.remove(&id),
        };
        was != now
    }

    /// The lists are asked for now.
    pub fn reading(&mut self) {
        self.heard.clear();
    }

    /// The chats of every profile's Inbox.
    pub fn read(&mut self, chats: &[ChatSummary]) {
        self.waiting.retain(|id, _| self.heard.contains(id));
        for w in chats.iter().filter(|c| !self.heard.contains(&c.id)).filter_map(Waiting::of) {
            self.waiting.insert(w.chat.id.clone(), w);
        }
        self.loaded = true;
    }

    /// The chats whose notification comes down, and the reminders to say now. A newer one of the
    /// same chat takes the place of the older by itself; one that was put away is said again when
    /// the snooze ends.
    pub fn say(&self, noted: &mut Noted) -> (Vec<String>, Vec<Waiting>) {
        let mut open: Vec<&Waiting> = self.waiting.values().filter(|w| !w.snoozed()).collect();
        open.sort_by_key(|w| (w.reminder.at, w.chat.id.clone()));
        let mut down = Vec::new();
        for key in noted.all() {
            let chat = key.rsplit_once('@').map_or(key.as_str(), |(chat, _)| chat);
            let known = self.loaded || self.heard.contains(chat) || self.waiting.contains_key(chat);
            if open.iter().any(|w| w.key() == key) || !known {
                continue;
            }
            noted.remove(&key);
            if !open.iter().any(|w| w.chat.id == chat) {
                down.push(chat.to_owned());
            }
        }
        (down, open.into_iter().filter(|w| noted.add(&w.key())).cloned().collect())
    }
}

impl Api {
    /// The chats in the Inbox of every profile.
    pub async fn inbox_chats(&self, profiles: &[String]) -> Result<Vec<ChatSummary>, ApiError> {
        let mut all = Vec::new();
        for p in profiles {
            all.extend(self.inbox(p).await?.items.into_iter().map(|i| i.chat));
        }
        Ok(all)
    }
}

/// The sound of a reminder, as a WAV file: two soft notes that fade out.
pub fn chime() -> Vec<u8> {
    const RATE: u32 = 44_100;
    const LONG: f64 = 1.4;
    let samples = (f64::from(RATE) * LONG) as u32;
    let note = |t: f64, start: f64, pitch: f64| {
        let t = t - start;
        if t < 0.0 {
            return 0.0;
        }
        // Rises in 6 ms, so that it doesn't click.
        (t / 0.006).min(1.0) * (-t * 4.5).exp() * ((TAU * pitch * t).sin() + 0.25 * (TAU * pitch * 2.0 * t).sin())
    };
    let size = samples * 2;
    let mut out = Vec::with_capacity(size as usize + 44);
    out.extend(b"RIFF");
    out.extend((size + 36).to_le_bytes());
    out.extend(b"WAVEfmt ");
    out.extend(16u32.to_le_bytes());
    out.extend(1u16.to_le_bytes());
    out.extend(1u16.to_le_bytes());
    out.extend(RATE.to_le_bytes());
    out.extend((RATE * 2).to_le_bytes());
    out.extend(2u16.to_le_bytes());
    out.extend(16u16.to_le_bytes());
    out.extend(b"data");
    out.extend(size.to_le_bytes());
    for i in 0..samples {
        let t = f64::from(i) / f64::from(RATE);
        let end = ((LONG - t) / 0.05).min(1.0);
        let v = (note(t, 0.0, 659.26) + note(t, 0.18, 880.0)) * 0.28 * end;
        out.extend(((v.clamp(-1.0, 1.0) * f64::from(i16::MAX)) as i16).to_le_bytes());
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    const HOUR: i64 = 3_600_000;
    /// 2026-12-23, 3:10 PM in UTC.
    const NOW: i64 = 1_798_038_600_000;

    fn chat(id: &str, at: i64, state: &str) -> Value {
        json!({"id": id, "profile": "personal", "inbox": {"state": state, "reason": "reminder", "since": at, "snoozedUntil": null},
            "reminder": if at > 0 { json!({"text": "Call the bank", "at": at, "due": at, "late": false}) } else { Value::Null }})
    }
    fn push(id: &str, at: i64, state: &str) -> Value {
        json!({"type": "chats.changed", "chat": chat(id, at, state)})
    }
    fn chats(all: &[Value]) -> Vec<ChatSummary> {
        all.iter().filter_map(ChatSummary::from_json).collect()
    }
    fn ats(all: &[Waiting]) -> Vec<i64> {
        all.iter().map(|w| w.reminder.at).collect()
    }

    #[test]
    fn a_reminder_is_said_once_and_a_newer_one_takes_its_place() {
        let (mut r, mut noted) = (Reminders::default(), Noted::default());
        r.read(&chats(&[chat("c", 5, "needs_you")]));
        let (down, up) = r.say(&mut noted);
        assert_eq!((down.len(), ats(&up)), (0, vec![5]));
        assert_eq!(r.say(&mut noted), (vec![], vec![]));
        assert!(r.changed(&push("c", 9, "needs_you")));
        let (down, up) = r.say(&mut noted);
        assert_eq!((down.len(), ats(&up), noted.all()), (0, vec![9], vec!["c@9".to_owned()]));
        assert!(r.changed(&push("c", 0, "unseen")));
        assert_eq!(r.say(&mut noted).0, ["c"]);
        assert!(noted.all().is_empty());
    }

    #[test]
    fn a_snooze_takes_it_down_and_its_end_says_it_again() {
        let (mut r, mut noted) = (Reminders::default(), Noted::default());
        r.changed(&push("c", 5, "needs_you"));
        r.say(&mut noted);
        r.changed(&push("c", 5, "snoozed"));
        assert_eq!(r.say(&mut noted), (vec!["c".to_owned()], vec![]));
        r.changed(&push("c", 5, "needs_you"));
        assert_eq!(ats(&r.say(&mut noted).1), [5]);
    }

    #[test]
    fn what_came_while_the_lists_were_read_is_newer_than_they_are() {
        let mut r = Reminders::default();
        r.reading();
        r.changed(&push("seen", 0, "unseen"));
        r.changed(&push("new", 9, "needs_you"));
        r.read(&chats(&[chat("seen", 5, "needs_you"), chat("other", 7, "needs_you")]));
        assert_eq!(ats(&r.say(&mut Noted::default()).1), [7, 9]);
        r.changed(&json!({"type": "chats.changed", "change": "deleted", "chatId": "new"}));
        assert_eq!(ats(&r.say(&mut Noted::default()).1), [7]);
    }

    #[test]
    fn after_a_restart_nothing_is_taken_down_before_every_profile_was_asked() {
        let (mut r, mut noted) = (Reminders::default(), Noted::default());
        noted.add("c@5");
        assert_eq!(r.say(&mut noted), (vec![], vec![]));
        r.read(&[]);
        assert_eq!(r.say(&mut noted).0, ["c"]);
        noted.add("c@5");
        r.connected();
        r.reading();
        assert_eq!(r.say(&mut noted).0.len(), 0);
    }

    #[test]
    fn a_late_one_says_when_it_was_due() {
        let utc = &|_| 0;
        let r = |due: i64, late: bool| Reminder { text: "Call\u{202e} the bank".into(), at: NOW, due, late }.words(NOW, utc);
        let words = visible("Call\u{202e} the bank");
        assert_eq!(r(NOW - HOUR, false), words);
        assert_eq!(r(NOW - 6 * HOUR - 10 * 60_000, true), format!("Was due 9 AM\n{words}"));
        assert_eq!(r(NOW - 24 * HOUR, true), format!("Was due yesterday, 3:10 PM\n{words}"));
        assert_eq!(r(NOW - 72 * HOUR, true), format!("Was due Dec 20, 3:10 PM\n{words}"));
        assert_eq!(Reminder::from_json(&json!({"text": " ", "at": 4})), None);
    }

    #[test]
    fn the_sound_is_a_whole_wav_file_that_starts_and_ends_quietly() {
        let wav = chime();
        let n = |at: usize| u32::from_le_bytes(wav[at..at + 4].try_into().unwrap()) as usize;
        assert_eq!((n(4) + 8, n(40) + 44), (wav.len(), wav.len()));
        let sample = |i: usize| i16::from_le_bytes([wav[44 + 2 * i], wav[45 + 2 * i]]).unsigned_abs();
        let all = n(40) / 2;
        let loudest = (0..all).map(sample).max().unwrap();
        assert!(sample(0) < 50 && sample(all - 1) < 50 && (6_000..25_000).contains(&loudest), "{loudest}");
    }
}
