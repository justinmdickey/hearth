//! The saved copy of a chat on disk, so it can be shown before the server answers.
//!
//! One JSON file per chat under the cache folder, named by a hash of server and chat id so that
//! neither appears in a file name. The files hold chat text: they are written with owner-only
//! permissions, and [`Cache::clear`] removes them all (sign-out).

use std::path::{Path, PathBuf};

use serde_json::{json, Value};
use sha2::{Digest, Sha256};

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
        Some(SavedChat {
            entries: v.arr_at("entries").to_vec(),
            last_entry_id: v.str_at("lastEntryId").map(str::to_owned),
            saved_at: v.i64_at("savedAt").unwrap_or(0),
        })
    }

    fn queue_file(&self, server: &str, chat: &str) -> PathBuf {
        self.file(server, chat).with_extension("queue")
    }

    /// Keeps the messages of a chat that wait for a connection, each with the id it is sent
    /// under. An empty list removes the file. `clear` leaves these alone: they are the person's
    /// own words, not a copy of anything.
    pub fn save_queue(&self, server: &str, chat: &str, waiting: &[(String, String, Vec<Picture>)]) {
        let path = self.queue_file(server, chat);
        if waiting.is_empty() {
            let _ = std::fs::remove_file(path);
            return;
        }
        let list: Vec<Value> = waiting.iter().map(|(id, text, images)| json!({"id": id, "text": text, "images": images.iter().map(Picture::to_json).collect::<Vec<_>>()})).collect();
        let _ = write_private(&self.dir, &path, json!({"format": FORMAT, "waiting": list}).to_string().as_bytes());
    }

    /// The waiting messages of a chat, oldest first.
    pub fn load_queue(&self, server: &str, chat: &str) -> Vec<(String, String, Vec<Picture>)> {
        let Some(v) = std::fs::read_to_string(self.queue_file(server, chat)).ok().and_then(|t| crate::json::parse_object(&t)) else { return Vec::new() };
        if v.i64_at("format") != Some(FORMAT) {
            return Vec::new();
        }
        v.arr_at("waiting").iter().filter_map(|m| Some((m.str_at("id")?.to_owned(), m.str_at("text")?.to_owned(), m.arr_at("images").iter().filter_map(Picture::from_json).collect::<Vec<_>>())))
            .filter(|(id, text, images)| !id.is_empty() && (!text.is_empty() || !images.is_empty()))
            .collect()
    }

    /// Removes one chat's saved copy and its waiting messages.
    pub fn forget(&self, server: &str, chat: &str) {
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
    let tmp = path.with_extension("tmp");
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
        let (server, chat) = ("https://hearth.example.com", "chat-1");
        assert!(cache.load_queue(server, chat).is_empty());
        let waiting = vec![("m-1".to_owned(), "First".to_owned(), Vec::new()), ("m-2".to_owned(), "Second\nline".to_owned(), vec![Picture::new("image/jpeg", "QUJD")])];
        cache.save_queue(server, chat, &waiting);
        cache.save(server, chat, &sample());
        assert_eq!(cache.load_queue(server, chat), waiting);
        assert!(cache.load_queue(server, "chat-2").is_empty());
        // Clearing the saved copies leaves the person's own unsent words.
        cache.clear();
        assert_eq!(cache.load(server, chat), None);
        assert_eq!(cache.load_queue(server, chat), waiting);
        cache.save_queue(server, chat, &[]);
        assert!(cache.load_queue(server, chat).is_empty());
        cache.save_queue(server, chat, &waiting);
        cache.forget(server, chat);
        assert!(cache.load_queue(server, chat).is_empty());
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
