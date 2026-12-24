//! What was dictated and has no text yet (the phone's `Recordings.kt`). Every recording is a file
//! from its first sound until its text has come, so neither a failed call nor the end of the app
//! loses it. It is filed under its chat, goes where the chat goes and ends with it.

use std::collections::{BTreeMap, HashMap};
use std::fs::{File, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard};

use tokio::sync::watch;

/// Under half a second there is nothing to write down.
const WORTH: u64 = 16_000;

/// The recordings of a chat whose text has not come. `why`: what went wrong, `None` after a
/// restart of the app.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Waiting {
    pub count: usize,
    pub why: Option<String>,
}

impl Waiting {
    /// "Can't reach the speech service. Your recording is kept."
    pub fn line(&self) -> String {
        let why = self.why.as_ref().map(|w| format!("{}. ", w.trim_end_matches('.'))).unwrap_or_default();
        if self.count == 1 {
            format!("{why}Your recording is kept.")
        } else {
            format!("{why}{} recordings are kept.", self.count)
        }
    }
}

struct Busy {
    chat: String,
    path: PathBuf,
    /// Its chat is gone: it may still get its text, but it is not kept if it does not.
    gone: bool,
}

struct State {
    last: u128,
    next: u64,
    /// Being recorded or on their way: not waiting.
    busy: HashMap<u64, Busy>,
    why: HashMap<String, String>,
}

struct Inner {
    dir: PathBuf,
    state: Mutex<State>,
    changed: watch::Sender<BTreeMap<String, Waiting>>,
}

#[derive(Clone)]
pub struct Recordings(Arc<Inner>);

/// One recording: 16 kHz, one channel, 16 bit. Dropped without a word it stays and waits.
pub struct Clip {
    of: Recordings,
    id: u64,
    out: Option<File>,
    pub size: u64,
}

fn chat_of(p: &Path) -> Option<String> {
    let name = p.file_name()?.to_str()?;
    let coded = name.strip_suffix(".pcm")?.split_once('@')?.0;
    url::form_urlencoded::parse(format!("c={coded}").as_bytes()).next().map(|(_, v)| v.into_owned())
}

fn at_of(p: &Path) -> String {
    p.file_name().and_then(|n| n.to_str()).and_then(|n| n.split_once('@')).map(|(_, at)| at.to_owned()).unwrap_or_default()
}

impl Recordings {
    pub fn at(dir: impl Into<PathBuf>) -> Recordings {
        let r = Recordings(Arc::new(Inner { dir: dir.into(), state: Mutex::new(State { last: 0, next: 0, busy: HashMap::new(), why: HashMap::new() }), changed: watch::channel(BTreeMap::new()).0 }));
        for f in r.files() {
            if std::fs::metadata(&f).map(|m| m.len()).unwrap_or(0) < WORTH {
                let _ = std::fs::remove_file(f);
            }
        }
        r.say(&r.lock());
        r
    }

    /// `~/.local/share/hearth/recordings`.
    pub fn default_location() -> Option<Recordings> {
        dirs::data_dir().map(|d| Recordings::at(d.join("hearth").join("recordings")))
    }

    fn lock(&self) -> MutexGuard<'_, State> {
        self.0.state.lock().unwrap_or_else(|e| e.into_inner())
    }

    /// Oldest first.
    fn files(&self) -> Vec<PathBuf> {
        let mut l: Vec<PathBuf> = std::fs::read_dir(&self.0.dir).into_iter().flatten().flatten().map(|e| e.path()).filter(|p| chat_of(p).is_some()).collect();
        l.sort_by_key(|p| at_of(p));
        l
    }

    fn file_of(&self, chat: &str, at: &str) -> PathBuf {
        let coded: String = url::form_urlencoded::byte_serialize(chat.as_bytes()).collect();
        self.0.dir.join(format!("{coded}@{at}"))
    }

    fn idle(&self, s: &State) -> Vec<(String, PathBuf)> {
        self.files().into_iter().filter(|f| !s.busy.values().any(|b| b.path == *f)).filter_map(|f| Some((chat_of(&f)?, f))).collect()
    }

    fn say(&self, s: &State) {
        let mut all: BTreeMap<String, Waiting> = BTreeMap::new();
        for (chat, _) in self.idle(s) {
            let why = s.why.get(&chat).cloned();
            all.entry(chat).or_insert(Waiting { count: 0, why }).count += 1;
        }
        self.0.changed.send_replace(all);
    }

    /// What waits, by chat; it changes as they come and go.
    pub fn waiting(&self) -> watch::Receiver<BTreeMap<String, Waiting>> {
        self.0.changed.subscribe()
    }

    pub fn waiting_in(&self, chat: &str) -> Option<Waiting> {
        self.0.changed.borrow().get(chat).cloned()
    }

    fn clip(&self, s: &mut State, chat: String, path: PathBuf) -> Clip {
        s.next += 1;
        // A sound is two bytes: a write that broke off may have left half of one.
        let size = std::fs::metadata(&path).map(|m| m.len()).unwrap_or(0) & !1;
        s.busy.insert(s.next, Busy { chat, path, gone: false });
        Clip { of: self.clone(), id: s.next, out: None, size }
    }

    pub fn start(&self, chat: &str) -> Clip {
        let mut s = self.lock();
        let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_millis()).unwrap_or(0);
        s.last = now.max(s.last + 1);
        let path = self.file_of(chat, &format!("{}.pcm", s.last));
        self.clip(&mut s, chat.to_owned(), path)
    }

    /// The recordings that wait in `chat`, oldest first; each is on its way from now on.
    pub fn take(&self, chat: &str) -> Vec<Clip> {
        let mut s = self.lock();
        let l = self.idle(&s).into_iter().filter(|(c, _)| c == chat).collect::<Vec<_>>();
        let l = l.into_iter().map(|(c, f)| self.clip(&mut s, c, f)).collect();
        self.say(&s);
        l
    }

    /// Nobody wants them.
    pub fn drop_all(&self, chat: &str) {
        self.take(chat).into_iter().for_each(Clip::sent);
    }

    /// The box of `from` went to the chat `to`, and its recordings go along, one that is on its
    /// way right now too.
    pub fn move_to(&self, from: &str, to: &str) {
        if from == to {
            return;
        }
        let mut s = self.lock();
        for (_, f) in self.idle(&s).into_iter().filter(|(c, _)| c == from) {
            let _ = std::fs::rename(&f, self.file_of(to, &at_of(&f)));
        }
        for b in s.busy.values_mut().filter(|b| b.chat == from) {
            let next = self.file_of(to, &at_of(&b.path));
            // Not one sound yet: there is no file to rename.
            if !b.path.exists() || std::fs::rename(&b.path, &next).is_ok() {
                b.path = next;
                b.chat = to.to_owned();
            }
        }
        if let Some(why) = s.why.remove(from) {
            s.why.insert(to.to_owned(), why);
        }
        self.say(&s);
    }

    /// The chats that have a recording here.
    pub fn chats(&self) -> Vec<String> {
        let s = self.lock();
        let mut l: Vec<String> = self.files().iter().filter_map(|f| chat_of(f)).chain(s.busy.values().map(|b| b.chat.clone())).collect();
        l.sort();
        l.dedup();
        l
    }

    /// `chat` is gone for good: so is every sound recorded in it.
    pub fn forget(&self, chat: &str) {
        self.forget_those(|c| c == chat);
    }

    /// The app was disconnected from its server.
    pub fn forget_all(&self) {
        self.forget_those(|_| true);
    }

    fn forget_those(&self, which: impl Fn(&str) -> bool) {
        let mut s = self.lock();
        for f in self.files().iter().filter(|f| chat_of(f).is_some_and(|c| which(&c))) {
            let _ = std::fs::remove_file(f);
        }
        s.busy.values_mut().filter(|b| which(&b.chat)).for_each(|b| b.gone = true);
        s.why.retain(|c, _| !which(c));
        self.say(&s);
    }
}

impl Clip {
    fn path(&self) -> Option<(PathBuf, bool)> {
        self.of.lock().busy.get(&self.id).map(|b| (b.path.clone(), b.gone))
    }

    /// The chat it is filed under now.
    pub fn chat(&self) -> String {
        self.of.lock().busy.get(&self.id).map(|b| b.chat.clone()).unwrap_or_default()
    }

    /// Fails when there is no room for it.
    pub fn write(&mut self, pcm: &[u8]) -> io::Result<()> {
        let Some((path, false)) = self.path() else { return Ok(()) };
        if self.out.is_none() {
            // Somebody's voice: for nobody else on this computer.
            std::fs::DirBuilder::new().recursive(true).mode(0o700).create(&self.of.0.dir)?;
            self.out = Some(OpenOptions::new().create(true).append(true).mode(0o600).open(path)?);
        }
        self.out.as_mut().map_or(Ok(()), |o| o.write_all(pcm))?;
        self.size += pcm.len() as u64;
        Ok(())
    }

    /// All of it, from the start.
    pub fn read(&self) -> io::Result<Vec<u8>> {
        let Some((path, _)) = self.path() else { return Ok(Vec::new()) };
        let mut all = Vec::with_capacity(self.size as usize);
        File::open(path)?.take(self.size).read_to_end(&mut all)?;
        Ok(all)
    }

    fn end(&mut self, why: Option<&str>) {
        self.out = None;
        let r = self.of.clone();
        let mut s = r.lock();
        let Some(b) = s.busy.remove(&self.id) else { return };
        match why {
            Some(why) if !b.gone && self.size >= WORTH => {
                s.why.insert(b.chat, why.to_owned());
            }
            _ => {
                let _ = std::fs::remove_file(b.path);
            }
        }
        r.say(&s);
    }

    /// Its text has come, or nobody wants it: it is let go.
    pub fn sent(mut self) {
        self.end(None);
    }

    /// It could not be written down; `why` is a line to show.
    pub fn failed(mut self, why: &str) {
        self.end(Some(why));
    }
}

impl Drop for Clip {
    fn drop(&mut self) {
        self.end(Some("Couldn’t transcribe"));
    }
}

/// `pcm` as a WAV file.
pub fn wav(pcm: &[u8]) -> Vec<u8> {
    let (n, rate) = (pcm.len() as u32, 16_000u32);
    let mut o = Vec::with_capacity(pcm.len() + 44);
    o.extend_from_slice(b"RIFF");
    o.extend_from_slice(&(36 + n).to_le_bytes());
    o.extend_from_slice(b"WAVEfmt ");
    o.extend_from_slice(&16u32.to_le_bytes());
    o.extend_from_slice(&1u16.to_le_bytes());
    o.extend_from_slice(&1u16.to_le_bytes());
    o.extend_from_slice(&rate.to_le_bytes());
    o.extend_from_slice(&(rate * 2).to_le_bytes());
    o.extend_from_slice(&2u16.to_le_bytes());
    o.extend_from_slice(&16u16.to_le_bytes());
    o.extend_from_slice(b"data");
    o.extend_from_slice(&n.to_le_bytes());
    o.extend_from_slice(pcm);
    o
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::PermissionsExt;

    const SECOND: usize = 32_000;

    fn record(r: &Recordings, chat: &str, fill: u8) -> Clip {
        let mut c = r.start(chat);
        c.write(&[fill; SECOND]).unwrap();
        c
    }

    #[test]
    fn a_recording_stays_until_its_text_has_come_also_after_a_restart() {
        let dir = tempfile::tempdir().unwrap();
        let r = Recordings::at(dir.path().join("rec"));
        let c = record(&r, "chat/1 ä@b", 1);
        let file = r.files().remove(0);
        assert_eq!((file.metadata().unwrap().permissions().mode() & 0o777, dir.path().join("rec").metadata().unwrap().permissions().mode() & 0o777), (0o600, 0o700));
        assert_eq!(r.waiting_in("chat/1 ä@b"), None, "it is being recorded");
        c.failed("Can’t reach the speech service");
        assert_eq!(r.waiting_in("chat/1 ä@b").unwrap().line(), "Can’t reach the speech service. Your recording is kept.");
        record(&r, "chat/1 ä@b", 2).failed("Busy.");
        // The app ends: half a sound was written.
        std::fs::OpenOptions::new().append(true).open(&file).unwrap().write_all(&[9]).unwrap();
        let r = Recordings::at(dir.path().join("rec"));
        assert_eq!(r.waiting_in("chat/1 ä@b").unwrap().line(), "2 recordings are kept.");
        let l = r.take("chat/1 ä@b");
        assert_eq!(l.iter().map(|c| (c.read().unwrap()[0], c.size)).collect::<Vec<_>>(), [(1, SECOND as u64), (2, SECOND as u64)], "oldest first");
        assert_eq!(r.waiting_in("chat/1 ä@b"), None, "they are on their way");
        l.into_iter().for_each(Clip::sent);
        assert!(r.files().is_empty());
    }

    #[test]
    fn one_that_is_let_go_without_a_word_waits_and_a_very_short_one_does_not() {
        let dir = tempfile::tempdir().unwrap();
        let r = Recordings::at(dir.path());
        drop(record(&r, "a", 1));
        assert_eq!(r.waiting_in("a").map(|w| w.count), Some(1));
        let mut c = r.start("b");
        c.write(&[1; 100]).unwrap();
        c.failed("x");
        assert_eq!((r.waiting_in("b"), r.files().len()), (None, 1));
        r.drop_all("a");
        assert!(r.files().is_empty() && r.waiting_in("a").is_none());
    }

    #[test]
    fn they_go_where_the_box_goes_and_end_with_the_chat() {
        let dir = tempfile::tempdir().unwrap();
        let r = Recordings::at(dir.path());
        record(&r, "old", 1).failed("Busy");
        let mut going = record(&r, "old", 2);
        r.move_to("old", "new");
        going.write(&[2; 10]).unwrap();
        assert_eq!((going.chat().as_str(), r.waiting_in("new").unwrap().line().as_str()), ("new", "Busy. Your recording is kept."));
        assert_eq!(going.read().unwrap().len(), SECOND + 10);
        assert_eq!(r.chats(), ["new"]);
        record(&r, "other", 3).failed("x");
        r.forget("new");
        assert_eq!(r.waiting_in("new"), None);
        going.failed("x");
        assert_eq!((r.waiting_in("new"), r.chats()), (None, vec!["other".to_owned()]), "one on its way is not kept either");
        r.forget_all();
        assert!(r.chats().is_empty());
    }

    #[test]
    fn a_wav_says_how_long_it_is() {
        let w = wav(&[7; 100]);
        assert_eq!((&w[..4], &w[8..16], w.len()), (&b"RIFF"[..], &b"WAVEfmt "[..], 144));
        assert_eq!((u32::from_le_bytes(w[4..8].try_into().unwrap()), u32::from_le_bytes(w[24..28].try_into().unwrap()), u32::from_le_bytes(w[40..44].try_into().unwrap())), (136, 16_000, 100));
    }
}
