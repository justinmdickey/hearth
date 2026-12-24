//! What the cards in replies remember on this computer: a form half filled in, the step a guide
//! is on, and the layouts that took the app down. Small files beside the saved chats.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::Mutex;

use serde_json::{json, Value};
use sha2::{Digest, Sha256};

use crate::rich_ui::Ui;

/// How many drafts are kept; the oldest go first.
const DRAFTS: usize = 300;
/// How many layouts that broke are remembered.
const BAD: usize = 50;

/// The files. Failures are silent: nothing here is the only copy of anything sent.
#[derive(Debug)]
pub struct RichStore {
    dir: Option<PathBuf>,
    server: String,
    guard: Mutex<Guard>,
    /// What was kept during this run: right also where nothing can be written.
    run: Mutex<HashMap<String, Value>>,
}

#[derive(Debug, Default)]
struct Guard {
    bad: Vec<String>,
    drawing: Option<String>,
}

fn hex(parts: &[&str]) -> String {
    let mut h = Sha256::new();
    for p in parts {
        h.update(p.as_bytes());
        h.update([0]);
    }
    h.finalize().iter().take(16).map(|b| format!("{b:02x}")).collect()
}

/// The same layout gives the same key every time the app runs.
pub fn key(ui: &Ui) -> String {
    hex(&[&format!("{:?}", ui.root)])
}

impl RichStore {
    /// The files in `dir`, for one server. `None` keeps nothing past this run. A layout that was
    /// being drawn when the app last ended without finishing it is counted as broken from now on.
    pub fn open(dir: Option<PathBuf>, server: &str) -> RichStore {
        let store = RichStore { dir, server: server.to_owned(), guard: Mutex::new(Guard::default()), run: Mutex::default() };
        let read = store.guard_file().and_then(|f| std::fs::read_to_string(f).ok()).and_then(|t| crate::json::parse_object(&t));
        if let Some(v) = read {
            let mut bad: Vec<String> = v["bad"].as_array().into_iter().flatten().filter_map(|b| b.as_str().map(str::to_owned)).collect();
            if let Some(left) = v["drawing"].as_str() {
                bad.retain(|b| b != left);
                bad.push(left.to_owned());
            }
            let over = bad.len().saturating_sub(BAD);
            bad.drain(..over);
            let mut g = store.lock();
            *g = Guard { bad, drawing: None };
            store.write_guard(&g);
        }
        store
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, Guard> {
        self.guard.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn guard_file(&self) -> Option<PathBuf> {
        Some(self.dir.as_ref()?.join("rich-guard.state"))
    }

    fn write_guard(&self, g: &Guard) {
        if let (Some(dir), Some(file)) = (&self.dir, self.guard_file()) {
            let _ = write(dir, &file, &json!({"bad": g.bad, "drawing": g.drawing}));
        }
    }

    /// True for a layout that once took the app down.
    pub fn is_bad(&self, key: &str) -> bool {
        self.lock().bad.iter().any(|b| b == key)
    }

    /// Written down before a layout is drawn for the first time.
    pub fn drawing(&self, key: &str) {
        let mut g = self.lock();
        g.drawing = Some(key.to_owned());
        self.write_guard(&g);
    }

    /// The layout is on the screen, and the app still lives.
    pub fn drawn(&self, key: &str) {
        let mut g = self.lock();
        if g.drawing.as_deref() == Some(key) {
            g.drawing = None;
            self.write_guard(&g);
        }
    }

    fn run(&self) -> std::sync::MutexGuard<'_, HashMap<String, Value>> {
        self.run.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn file(&self, key: &str) -> Option<PathBuf> {
        Some(self.dir.as_ref()?.join(format!("rich-{}.json", hex(&[&self.server, key]))))
    }

    /// Keeps `value` for `key` (`form:<id>`, `steps:<id>`).
    pub fn set(&self, key: &str, value: &Value) {
        self.run().insert(key.to_owned(), value.clone());
        if let (Some(dir), Some(file)) = (&self.dir, self.file(key)) {
            if !file.exists() {
                prune(dir);
            }
            let _ = write(dir, &file, &json!({"key": key, "value": value}));
        }
    }

    /// What was kept for `key`.
    pub fn get(&self, key: &str) -> Option<Value> {
        if let Some(v) = self.run().get(key) {
            return Some(v.clone());
        }
        let mut v = crate::json::parse_object(&std::fs::read_to_string(self.file(key)?).ok()?)?;
        (v["key"].as_str() == Some(key)).then(|| v["value"].take())
    }

    /// Forgets `key`.
    pub fn remove(&self, key: &str) {
        self.run().remove(key);
        if let Some(file) = self.file(key) {
            let _ = std::fs::remove_file(file);
        }
    }
}

fn prune(dir: &Path) {
    let Ok(all) = std::fs::read_dir(dir) else { return };
    let ours = |p: &Path| p.file_name().and_then(|n| n.to_str()).is_some_and(|n| n.starts_with("rich-") && n.ends_with(".json"));
    let mut files: Vec<_> = all.flatten().map(|e| e.path()).filter(|p| ours(p)).filter_map(|p| Some((p.metadata().ok()?.modified().ok()?, p))).collect();
    if files.len() >= DRAFTS {
        files.sort();
        for (_, old) in &files[..files.len() + 1 - DRAFTS] {
            let _ = std::fs::remove_file(old);
        }
    }
}

/// Written beside and renamed. Not flushed to the disk: a lost draft is no harm, and this runs
/// while a chat is being drawn.
fn write(dir: &Path, path: &Path, value: &Value) -> std::io::Result<()> {
    use std::io::Write;
    use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt};
    std::fs::DirBuilder::new().recursive(true).mode(0o700).create(dir)?;
    let tmp = path.with_extension("tmp");
    std::fs::OpenOptions::new().write(true).create(true).truncate(true).mode(0o600).open(&tmp)?.write_all(value.to_string().as_bytes())?;
    std::fs::rename(&tmp, path)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ui(text: &str) -> Ui {
        crate::rich_ui::parse("", &format!(r#"{{"type":"notice","level":"info","text":"{text}"}}"#)).expect("a layout")
    }

    #[test]
    fn a_layout_that_ended_the_app_is_not_drawn_again() {
        let dir = tempfile::tempdir().unwrap();
        let open = || RichStore::open(Some(dir.path().into()), "s");
        let (good, bad) = (key(&ui("good")), key(&ui("bad")));
        assert_ne!(good, bad);
        assert_eq!(good, key(&ui("good")));
        let s = open();
        s.drawing(&good);
        s.drawn(&good);
        s.drawing(&bad);
        assert!(!s.is_bad(&bad), "it may still turn out well");
        drop(s);
        let s = open();
        assert!(s.is_bad(&bad) && !s.is_bad(&good));
        drop(s);
        assert!(open().is_bad(&bad), "and it stays so");
    }

    #[test]
    fn only_the_newest_broken_layouts_are_remembered() {
        let dir = tempfile::tempdir().unwrap();
        for n in 0..=BAD {
            RichStore::open(Some(dir.path().into()), "s").drawing(&format!("k{n}"));
        }
        let s = RichStore::open(Some(dir.path().into()), "s");
        assert!(!s.is_bad("k0") && s.is_bad("k1") && s.is_bad(&format!("k{BAD}")));
    }

    #[test]
    fn drafts_come_back_per_server_and_the_oldest_go() {
        let dir = tempfile::tempdir().unwrap();
        let s = RichStore::open(Some(dir.path().into()), "one");
        s.set("form:e1:0", &json!(["a", "b"]));
        assert_eq!(s.get("form:e1:0"), Some(json!(["a", "b"])));
        assert_eq!(RichStore::open(Some(dir.path().into()), "two").get("form:e1:0"), None);
        s.remove("form:e1:0");
        assert_eq!(s.get("form:e1:0"), None);
        for n in 0..DRAFTS + 5 {
            s.set(&format!("steps:{n}"), &json!(n));
        }
        assert!(std::fs::read_dir(dir.path()).unwrap().count() <= DRAFTS);
        assert_eq!(s.get(&format!("steps:{}", DRAFTS + 4)), Some(json!(DRAFTS + 4)));
    }

    #[test]
    fn without_a_folder_things_are_kept_for_this_run_only() {
        let s = RichStore::open(None, "s");
        s.set("steps:a", &json!(1));
        s.drawing("k");
        assert_eq!(s.get("steps:a"), Some(json!(1)));
        s.remove("steps:a");
        assert_eq!(s.get("steps:a"), None);
        s.set("steps:a", &json!(1));
        assert_eq!(RichStore::open(None, "s").get("steps:a"), None);
    }
}
