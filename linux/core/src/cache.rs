//! The saved copy of a chat on disk, so it can be shown before the server answers.
//!
//! One JSON file per chat under the cache folder, named by a hash of server and chat id so that
//! neither appears in a file name. The files hold chat text: they are written with owner-only
//! permissions, and [`Cache::clear`] removes them all (sign-out).

use std::path::{Path, PathBuf};

use serde_json::{json, Value};
use sha2::{Digest, Sha256};

use crate::attach::{BoxFile, SentFile};
use crate::draft::Draft;
use crate::json::JsonExt;
use crate::pictures::Picture;

/// A chat as it was last saved.
#[derive(Clone, Debug, PartialEq)]
pub struct SavedChat {
    /// The stored entries, oldest first.
    pub entries: Vec<Value>,
    /// The id of the last entry: the cursor for the next attach.
    pub last_entry_id: Option<String>,
    /// When it was saved, in ms since 1970.
    pub saved_at: i64,
}

/// One of the person's messages kept on disk until the server has answered for it.
#[derive(Clone, Debug, PartialEq, Default)]
pub struct Kept {
    /// The command id it is sent under.
    pub id: String,
    pub text: String,
    pub images: Vec<Picture>,
    pub files: Vec<SentFile>,
    /// True once it went out: the server may have taken it even though no answer was seen.
    pub tried: bool,
    /// The last stored entry of the chat when it first went out. If the server took it, it is
    /// stored somewhere after this one.
    pub after: Option<String>,
    /// How many messages with the same words had gone out from here before it and were not
    /// stored yet when it went out. That many stored ones after `after` say nothing about it.
    pub ahead: usize,
    /// True when it will not go out by itself any more: the person has to send it again.
    pub unsent: bool,
    /// When it was typed, in ms since 1970 by this machine's clock. 0 when not known.
    pub at: i64,
}

/// A session with kept messages.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct QueueInfo {
    pub session: String,
    pub chat: String,
    /// True when some message still goes out by itself.
    pub to_send: bool,
    /// How many messages are kept.
    pub count: usize,
}

/// The folder of saved chats.
#[derive(Clone, Debug)]
pub struct Cache {
    dir: PathBuf,
}

const FORMAT: i64 = 1;

impl Cache {
    /// A cache in `dir` (made when first written to).
    pub fn at(dir: impl Into<PathBuf>) -> Cache {
        Cache { dir: dir.into() }
    }

    /// The usual place: `~/.cache/hearth/chats`. `None` when the system has no cache folder.
    pub fn default_location() -> Option<Cache> {
        dirs::cache_dir().map(|d| Cache::at(d.join("hearth").join("chats")))
    }

    fn file(&self, server: &str, chat: &str) -> PathBuf {
        let mut h = Sha256::new();
        h.update(server.as_bytes());
        h.update([0]);
        h.update(chat.as_bytes());
        let name: String = h.finalize().iter().take(16).map(|b| format!("{b:02x}")).collect();
        self.dir.join(format!("{name}.json"))
    }

    /// Saves a chat. Failures are silent: the cache is a convenience, never the truth.
    pub fn save(&self, server: &str, chat: &str, saved: &SavedChat) {
        let path = self.file(server, chat);
        let body = json!({"format": FORMAT, "savedAt": saved.saved_at, "lastEntryId": saved.last_entry_id, "entries": saved.entries});
        let _ = write_private(&self.dir, &path, body.to_string().as_bytes());
    }

    /// The saved copy of a chat, if there is a readable one.
    pub fn load(&self, server: &str, chat: &str) -> Option<SavedChat> {
        let text = std::fs::read_to_string(self.file(server, chat)).ok()?;
        let v = crate::json::parse_object(&text)?;
        if v.i64_at("format") != Some(FORMAT) {
            return None;
        }
        Some(SavedChat { entries: v.arr_at("entries").to_vec(), last_entry_id: v.str_at("lastEntryId").map(str::to_owned), saved_at: v.i64_at("savedAt").unwrap_or(0) })
    }

    fn queue_file(&self, server: &str, chat: &str) -> PathBuf {
        self.file(server, chat).with_extension("queue")
    }

    /// Keeps the messages of a session that the server has not answered for: an empty list
    /// removes the file. `chat` is the chat the session belongs to (a chat can move to another
    /// session). `clear` leaves these alone: they are the person's own words, not a copy.
    pub fn save_queue(&self, server: &str, session: &str, chat: &str, waiting: &[Kept]) {
        let path = self.queue_file(server, session);
        if waiting.is_empty() {
            let _ = std::fs::remove_file(path);
            return;
        }
        let list: Vec<Value> =
            waiting.iter().map(|k| json!({"id": k.id, "text": k.text, "images": k.images.iter().map(Picture::to_json).collect::<Vec<_>>(), "files": k.files.iter().map(SentFile::to_json).collect::<Vec<_>>(), "tried": k.tried, "after": k.after, "ahead": k.ahead, "at": k.at, "unsent": k.unsent})).collect();
        let _ = write_private(&self.dir, &path, json!({"format": FORMAT, "server": server, "session": session, "chat": chat, "waiting": list}).to_string().as_bytes());
    }

    fn read_queue(v: &Value) -> Vec<Kept> {
        if v.i64_at("format") != Some(FORMAT) {
            return Vec::new();
        }
        v.arr_at("waiting")
            .iter()
            .filter_map(|m| {
                Some(Kept {
                    id: m.str_at("id")?.to_owned(),
                    text: m.str_at("text")?.to_owned(),
                    images: m.arr_at("images").iter().filter_map(Picture::from_json).collect(),
                    files: m.arr_at("files").iter().filter_map(SentFile::from_json).collect(),
                    tried: m.bool_at("tried").unwrap_or(false),
                    after: m.str_at("after").map(str::to_owned),
                    ahead: m.i64_at("ahead").unwrap_or(0).max(0) as usize,
                    unsent: m.bool_at("unsent").unwrap_or(false),
                    at: m.i64_at("at").unwrap_or(0),
                })
            })
            .filter(|k| !k.id.is_empty() && (!k.text.is_empty() || !k.images.is_empty() || !k.files.is_empty()))
            .collect()
    }

    /// The kept messages of a session, oldest first.
    pub fn load_queue(&self, server: &str, session: &str) -> Vec<Kept> {
        std::fs::read_to_string(self.queue_file(server, session)).ok().and_then(|t| crate::json::parse_object(&t)).map(|v| Cache::read_queue(&v)).unwrap_or_default()
    }

    /// Every session of `server` with kept messages: the session, its chat, and whether any of
    /// them still has to go out by itself.
    pub fn queues(&self, server: &str) -> Vec<QueueInfo> {
        let Ok(dir) = std::fs::read_dir(&self.dir) else { return Vec::new() };
        let mut found = Vec::new();
        for entry in dir.flatten() {
            let path = entry.path();
            if path.extension().and_then(|e| e.to_str()) != Some("queue") {
                continue;
            }
            let Some(v) = std::fs::read_to_string(&path).ok().and_then(|t| crate::json::parse_object(&t)) else { continue };
            if v.str_at("server") != Some(server) {
                continue;
            }
            let kept = Cache::read_queue(&v);
            if let (Some(session), false) = (v.str_at("session"), kept.is_empty()) {
                found.push(QueueInfo { session: session.to_owned(), chat: v.str_at("chat").unwrap_or("").to_owned(), to_send: kept.iter().any(|k| !k.unsent), count: kept.len() });
            }
        }
        found.sort_by(|a, b| a.session.cmp(&b.session));
        found
    }

    /// A chat moved to another session: its kept messages go along, behind any already there.
    /// One that had gone out before cannot be checked against the new session, so it is kept
    /// as not sent, for the person to send again.
    pub fn move_queue(&self, server: &str, from: &str, to: &str, chat: &str) {
        if from == to {
            return;
        }
        let moving: Vec<Kept> = self.load_queue(server, from).into_iter().map(|k| Kept { unsent: k.unsent || k.tried, after: None, ahead: 0, tried: false, ..k }).collect();
        if moving.is_empty() {
            return;
        }
        let mut all = self.load_queue(server, to);
        all.extend(moving.into_iter().filter(|k| !all.iter().any(|a| a.id == k.id)).collect::<Vec<_>>());
        self.save_queue(server, to, chat, &all);
        let _ = std::fs::remove_file(self.queue_file(server, from));
    }

    fn draft_file(&self, server: &str, chat: &str) -> PathBuf {
        self.file(server, chat).with_extension("draft")
    }

    /// Keeps what is in a chat's message box. Nothing in it removes the files. The pictures have
    /// a file of their own, written only when `pictures` says they changed: they are large, and
    /// the words change with every key. `clear` leaves both alone, as it does unsent messages.
    pub fn save_draft(&self, server: &str, chat: &str, draft: &Draft, pictures: bool) {
        let path = self.draft_file(server, chat);
        let beside = path.with_extension("draftpics");
        if pictures && !draft.pictures.is_empty() {
            let list: Vec<Value> = draft.pictures.iter().map(Picture::to_json).collect();
            let _ = write_private(&self.dir, &beside, json!({"format": FORMAT, "pictures": list}).to_string().as_bytes());
        }
        if draft.is_empty() {
            let _ = std::fs::remove_file(&path);
        } else {
            let back: Vec<Value> = draft.came_back.iter().map(|(text, id)| json!({"text": text, "id": id})).collect();
            let _ = write_private(&self.dir, &path, json!({"format": FORMAT, "text": draft.text, "cameBack": back, "files": draft.files.iter().map(BoxFile::to_json).collect::<Vec<_>>()}).to_string().as_bytes());
        }
        if draft.pictures.is_empty() {
            let _ = std::fs::remove_file(beside);
        }
    }

    /// What was in a chat's message box. Empty when nothing was, or nothing readable.
    pub fn load_draft(&self, server: &str, chat: &str) -> Draft {
        let read = |path: PathBuf| std::fs::read_to_string(path).ok().and_then(|t| crate::json::parse_object(&t)).filter(|v| v.i64_at("format") == Some(FORMAT));
        let path = self.draft_file(server, chat);
        let Some(v) = read(path.clone()) else { return Draft::default() };
        Draft {
            text: v.str_at("text").unwrap_or("").to_owned(),
            pictures: read(path.with_extension("draftpics")).map(|p| p.arr_at("pictures").iter().filter_map(Picture::from_json).collect()).unwrap_or_default(),
            files: v.arr_at("files").iter().filter_map(BoxFile::from_json).collect(),
            came_back: v.arr_at("cameBack").iter().filter_map(|b| Some((b.str_at("text")?.to_owned(), b.str_at("id")?.to_owned()))).collect(),
        }
    }

    /// The last list of a profile's connectors, so the page opens without a connection.
    pub fn save_connectors(&self, server: &str, profile: &str, page: &Value) {
        let _ = write_private(&self.dir, &self.connectors_file(server, profile), json!({"format": FORMAT, "page": page}).to_string().as_bytes());
    }

    pub fn load_connectors(&self, server: &str, profile: &str) -> Option<Value> {
        let v = crate::json::parse_object(&std::fs::read_to_string(self.connectors_file(server, profile)).ok()?)?;
        v.val_at("page").filter(|_| v.i64_at("format") == Some(FORMAT)).cloned()
    }

    /// Ends in `.json`, so [`Cache::clear`] takes it too.
    fn connectors_file(&self, server: &str, profile: &str) -> PathBuf {
        self.file(server, &format!("connectors\n{profile}"))
    }

    /// Removes one chat's saved copy, its waiting messages and its draft.
    pub fn forget(&self, server: &str, chat: &str) {
        self.save_draft(server, chat, &Draft::default(), true);
        let _ = std::fs::remove_file(self.file(server, chat));
        let _ = std::fs::remove_file(self.queue_file(server, chat));
    }

    /// Removes every saved copy (only the files this cache wrote).
    pub fn clear(&self) {
        let Ok(dir) = std::fs::read_dir(&self.dir) else { return };
        for entry in dir.flatten() {
            let path = entry.path();
            if path.extension().and_then(|e| e.to_str()) == Some("json") {
                let _ = std::fs::remove_file(path);
            }
        }
    }
}

fn write_private(dir: &Path, path: &Path, bytes: &[u8]) -> std::io::Result<()> {
    use std::io::Write;
    use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt};
    std::fs::DirBuilder::new().recursive(true).mode(0o700).create(dir)?;
    // Write beside the file and rename, so a crash never leaves half a chat.
    // Named after the whole file name: a chat's copy, queue and draft are written side by side.
    let mut tmp = path.as_os_str().to_owned();
    tmp.push(".tmp");
    let tmp = PathBuf::from(tmp);
    let mut f = std::fs::OpenOptions::new().write(true).create(true).truncate(true).mode(0o600).open(&tmp)?;
    f.write_all(bytes)?;
    f.sync_all()?;
    std::fs::rename(&tmp, path)
}

#[cfg(test)]
mod tests {
    use super::*;
    use pretty_assertions::assert_eq;

    fn sample() -> SavedChat {
        SavedChat { entries: vec![json!({"type":"message","id":"e1"}), json!({"type":"message","id":"e2"})], last_entry_id: Some("e2".into()), saved_at: 1234 }
    }

    #[test]
    fn waiting_messages_are_kept_apart_from_the_saved_copies() {
        let dir = tempfile::tempdir().unwrap();
        let cache = Cache::at(dir.path().join("chats"));
        let (server, session) = ("https://hearth.example.com", "s-1");
        assert!(cache.load_queue(server, session).is_empty());
        let waiting = vec![
            Kept { id: "m-1".into(), text: "First".into(), ..Kept::default() },
            Kept {
                id: "m-2".into(),
                text: "Second\nline".into(),
                images: vec![Picture::new("image/jpeg", "QUJD")],
                files: vec![SentFile { id: "att_1".into(), name: "Plan.pdf".into(), size: 3, kind: "application/pdf".into() }],
                tried: true,
                after: Some("e7".into()),
                ahead: 2,
                unsent: false,
                at: 1_768_000_000_000,
            },
        ];
        cache.save_queue(server, session, "chat-1", &waiting);
        cache.save(server, session, &sample());
        assert_eq!(cache.load_queue(server, session), waiting);
        assert!(cache.load_queue(server, "s-2").is_empty());
        assert_eq!(cache.queues(server), vec![QueueInfo { session: "s-1".into(), chat: "chat-1".into(), to_send: true, count: 2 }]);
        assert!(cache.queues("https://other.example.com").is_empty());
        // Clearing the saved copies leaves the person's own unsent words.
        cache.clear();
        assert_eq!(cache.load(server, session), None);
        assert_eq!(cache.load_queue(server, session), waiting);
        // The chat moves to another session: one never sent still goes out, one that went out
        // waits for the person.
        cache.save_queue(server, "s-9", "chat-1", &[Kept { id: "m-0".into(), text: "Already there".into(), ..Kept::default() }]);
        cache.move_queue(server, session, "s-9", "chat-1");
        assert!(cache.load_queue(server, session).is_empty());
        let moved = cache.load_queue(server, "s-9");
        assert_eq!(moved.iter().map(|k| (k.id.as_str(), k.unsent, k.tried)).collect::<Vec<_>>(), vec![("m-0", false, false), ("m-1", false, false), ("m-2", true, false)]);
        cache.save_queue(server, "s-9", "chat-1", &[]);
        assert!(cache.queues(server).is_empty());
        cache.save_queue(server, session, "chat-1", &waiting);
        cache.forget(server, session);
        assert!(cache.load_queue(server, session).is_empty());
    }

    #[test]
    fn a_saved_chat_reads_back_the_same() {
        let dir = tempfile::tempdir().unwrap();
        let cache = Cache::at(dir.path().join("chats"));
        assert_eq!(cache.load("https://hearth.example.com", "chat-1"), None);
        cache.save("https://hearth.example.com", "chat-1", &sample());
        assert_eq!(cache.load("https://hearth.example.com", "chat-1"), Some(sample()));
        // Another server or chat does not see it.
        assert_eq!(cache.load("https://other.example.com", "chat-1"), None);
        assert_eq!(cache.load("https://hearth.example.com", "chat-2"), None);
    }

    #[test]
    fn file_names_reveal_nothing_and_files_are_private() {
        use std::os::unix::fs::PermissionsExt;
        let dir = tempfile::tempdir().unwrap();
        let cache = Cache::at(dir.path().join("chats"));
        cache.save("https://hearth.example.com", "chat-secret-name", &sample());
        let files: Vec<_> = std::fs::read_dir(dir.path().join("chats")).unwrap().flatten().collect();
        assert_eq!(files.len(), 1);
        let name = files[0].file_name().to_string_lossy().into_owned();
        assert!(!name.contains("chat") && !name.contains("example"), "{name}");
        assert_eq!(files[0].metadata().unwrap().permissions().mode() & 0o777, 0o600);
        assert_eq!(std::fs::metadata(dir.path().join("chats")).unwrap().permissions().mode() & 0o777, 0o700);
    }

    #[test]
    fn a_broken_or_foreign_file_reads_as_nothing() {
        let dir = tempfile::tempdir().unwrap();
        let cache = Cache::at(dir.path());
        cache.save("s", "c", &sample());
        let path = cache.file("s", "c");
        std::fs::write(&path, "{ half a file").unwrap();
        assert_eq!(cache.load("s", "c"), None);
        std::fs::write(&path, r#"{"format": 99, "entries": []}"#).unwrap();
        assert_eq!(cache.load("s", "c"), None);
    }

    #[test]
    fn forget_and_clear_remove_only_saved_chats() {
        let dir = tempfile::tempdir().unwrap();
        let cache = Cache::at(dir.path());
        cache.save("s", "a", &sample());
        cache.save("s", "b", &sample());
        std::fs::write(dir.path().join("keep.txt"), "not ours").unwrap();
        cache.forget("s", "a");
        assert_eq!(cache.load("s", "a"), None);
        assert!(cache.load("s", "b").is_some());
        cache.clear();
        assert_eq!(cache.load("s", "b"), None);
        assert!(dir.path().join("keep.txt").exists());
    }
}
