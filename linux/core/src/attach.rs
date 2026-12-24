//! Files on a message: they go to the server first, in parts, and the message names them.
//!
//! The words, limits and waits are the phone's (`Uploads.kt`). One thing differs: the file is read
//! where it lies and not copied first. When it changed on the way it is not sent as a mix of both.

use std::io::{Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};
use std::time::Duration;

use serde_json::{json, Value};

use crate::api::{seg, Api, ApiError};
use crate::json::JsonExt;

pub const STOPPED: &str = "Upload stopped";
pub const OLD_SERVER: &str = "This server can\u{2019}t take files yet";
pub const NOT_HERE: &str = "Files can\u{2019}t be attached in this chat";
/// How much goes in one request.
const PART: usize = 2_000_000;
const WAITS: [u64; 3] = [1000, 3000, 8000];

/// A file the server holds: what a message names, and what a message in the chat shows.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct SentFile {
    pub id: String,
    pub name: String,
    pub size: u64,
    pub kind: String,
}

impl SentFile {
    pub fn from_json(v: &Value) -> Option<SentFile> {
        let id = v.str_at("id").filter(|s| !s.trim().is_empty())?;
        Some(SentFile { id: id.to_owned(), name: name(v.str_at("name").unwrap_or("")), size: v.i64_at("size").unwrap_or(0).max(0) as u64, kind: v.str_at("type").unwrap_or("").to_owned() })
    }

    pub fn to_json(&self) -> Value {
        json!({"id": self.id, "name": self.name, "size": self.size, "type": self.kind})
    }

    /// The files of a message in the conversation.
    pub fn of_message(message: &Value) -> Vec<SentFile> {
        message.arr_at("attachments").iter().filter_map(SentFile::from_json).collect()
    }
}

/// What waits, as the server's queue says it: a message without words reads as its files' names.
pub fn as_waiting(text: &str, files: &[SentFile]) -> String {
    if text.trim().is_empty() && !files.is_empty() {
        return files.iter().map(|f| f.name.as_str()).collect::<Vec<_>>().join(", ");
    }
    text.to_owned()
}

/// A file in the message box.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct BoxFile {
    /// This computer's id for it: the same id goes on where a broken upload stopped.
    pub upload_id: String,
    /// Where it lies. Empty for one that came back and is on the server already.
    pub path: PathBuf,
    /// When it was last changed (ms since 1970), as it was picked.
    pub changed: i64,
    pub name: String,
    pub size: u64,
    pub profile: String,
    /// There once the server has announced it.
    pub sent: Option<SentFile>,
    pub received: u64,
    /// All of it arrived.
    pub ready: bool,
    /// Why it is not going, in words.
    pub problem: Option<String>,
    /// Trying again can help.
    pub again: bool,
}

impl BoxFile {
    /// One that the server has already.
    pub fn back(f: &SentFile) -> BoxFile {
        BoxFile { upload_id: format!("sent-{}", f.id), name: f.name.clone(), size: f.size, received: f.size, ready: true, sent: Some(f.clone()), ..BoxFile::default() }
    }

    pub fn going(&self) -> bool {
        !self.ready && self.problem.is_none()
    }

    pub fn percent(&self) -> u64 {
        self.received.saturating_mul(100).checked_div(self.size).unwrap_or(0).min(100)
    }

    /// What stands under its name.
    pub fn line(&self) -> String {
        let size = crate::files::size(self.size);
        match &self.problem {
            Some(p) => p.clone(),
            None if self.ready => size,
            None => format!("{size} \u{b7} {}%", self.percent()),
        }
    }

    pub(crate) fn to_json(&self) -> Value {
        json!({"uploadId": self.upload_id, "path": self.path.to_string_lossy(), "changed": self.changed, "name": self.name, "size": self.size, "profile": self.profile, "sent": self.sent.as_ref().map(SentFile::to_json), "ready": self.ready})
    }

    pub(crate) fn from_json(v: &Value) -> Option<BoxFile> {
        let sent = v.get("sent").and_then(SentFile::from_json);
        let ready = v.bool_at("ready") == Some(true) && sent.is_some();
        let size = v.i64_at("size").unwrap_or(0).max(0) as u64;
        Some(BoxFile {
            upload_id: v.str_at("uploadId")?.to_owned(),
            path: v.str_at("path").unwrap_or("").into(),
            changed: v.i64_at("changed").unwrap_or(0),
            name: name(v.str_at("name").unwrap_or("")),
            size,
            profile: v.str_at("profile").unwrap_or("").to_owned(),
            sent,
            received: if ready { size } else { 0 },
            ready,
            problem: None,
            again: false,
        })
    }
}

/// What the server takes.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Limits {
    pub bytes: u64,
    pub files: usize,
}

impl Limits {
    /// From the server's features, as [`Api::check`] gives them. `None`: it cannot take files.
    pub fn from_json(features: &Value) -> Option<Limits> {
        let on = features.i64_at("attachments").unwrap_or(0) > 0 || features.bool_at("attachments") == Some(true);
        let a = features.get("attachmentLimits").cloned().unwrap_or(Value::Null);
        let or = |k: &str, d: i64| a.i64_at(k).filter(|n| *n > 0).unwrap_or(d) as u64;
        on.then(|| Limits { bytes: or("maxBytes", 50_000_000), files: or("perMessage", 10) as usize })
    }
}

/// What works in one chat, and if not, why. `None`: the server did not say.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Can {
    pub ok: bool,
    pub reason: Option<String>,
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct ChatCan {
    pub files: Option<Can>,
    pub again: Option<Can>,
    pub side: Option<Can>,
}

impl ChatCan {
    pub fn from_json(v: &Value) -> ChatCan {
        let can = |k: &str| v.get(k).filter(|o| o.is_object()).map(|o| Can { ok: o.bool_at("ok") == Some(true), reason: o.str_at("reason").filter(|r| !r.trim().is_empty()).map(str::to_owned) });
        ChatCan { files: can("files"), again: can("again"), side: can("sideQuestions") }
    }

    /// Why files cannot go in this chat.
    pub fn no_files(&self) -> Option<String> {
        self.files.as_ref().filter(|c| !c.ok).map(|c| c.reason.clone().unwrap_or_else(|| NOT_HERE.to_owned()))
    }
}

pub fn too_big(name: &str, size: u64, max: u64) -> String {
    format!("{name} is {}. The limit is {}.", crate::files::size(size), crate::files::size(max))
}

pub fn too_many(max: usize) -> String {
    format!("Up to {max} {} on a message", if max == 1 { "file" } else { "files" })
}

pub fn unreadable(name: &str) -> String {
    format!("Couldn\u{2019}t read {name}")
}

/// The name as a line can show it: no folders, no line breaks, no marks that turn the writing
/// direction (they make "gpj.exe" look like a picture), not endless.
pub fn name(raw: &str) -> String {
    let turns = |c: char| matches!(c, '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}' | '\u{200e}' | '\u{200f}');
    let clean: String = raw.rsplit('/').next().unwrap_or("").chars().filter(|c| !c.is_control() && !turns(*c)).collect();
    let clean = clean.trim();
    let n = clean.chars().count();
    match n {
        0 => "File".to_owned(),
        1..=120 => clean.to_owned(),
        _ => format!("{}\u{2026}{}", clean.chars().take(100).collect::<String>(), clean.chars().skip(n - 12).collect::<String>()),
    }
}

fn changed_at(m: &std::fs::Metadata) -> i64 {
    m.modified().ok().and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok()).map_or(0, |d| d.as_millis() as i64)
}

/// Looks at a picked file. `Err`: the line that says why it cannot come. Reads the disk.
pub fn take(path: &Path, max: u64, profile: &str) -> Result<BoxFile, String> {
    let called = name(&path.file_name().unwrap_or_default().to_string_lossy());
    let about = std::fs::metadata(path).map_err(|_| unreadable(&called))?;
    if about.is_dir() {
        return Err(format!("{called} is a folder"));
    }
    // A pipe or a device never ends.
    if !about.is_file() || std::fs::File::open(path).is_err() {
        return Err(unreadable(&called));
    }
    if about.len() > max {
        return Err(too_big(&called, about.len(), max));
    }
    Ok(BoxFile { upload_id: format!("up-{}", uuid()), path: path.to_owned(), changed: changed_at(&about), name: called, size: about.len(), profile: profile.to_owned(), ..BoxFile::default() })
}

pub(crate) fn uuid() -> String {
    crate::ids::message_id().chars().filter(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '_')).take(80).collect()
}

/// Why the next message cannot go yet, if a file of it holds it up.
pub fn holds_up(files: &[BoxFile], limits: Option<Limits>) -> Option<String> {
    if let Some(f) = files.iter().find(|f| !f.ready) {
        return Some(if f.problem.is_none() { format!("Still uploading {}", f.name) } else { format!("{} didn\u{2019}t upload. Try again or remove it.", f.name) });
    }
    limits.filter(|l| files.len() > l.files).map(|l| too_many(l.files))
}

/// What the server says about one upload.
struct Upload {
    file: SentFile,
    received: u64,
    ready: bool,
}

enum Trouble {
    /// A break: what arrived is there, go on.
    GoesOn,
    /// The server took nothing.
    Stuck,
    No {
        words: String,
        again: bool,
    },
}

/// The answer to one call, or what it means for the upload.
fn answer(status: u16, body: Option<Value>) -> Result<Upload, Trouble> {
    let body = body.unwrap_or(Value::Null);
    let said = |k: &str| body.str_at(k).unwrap_or("").trim().to_owned();
    match status {
        200..=299 => {
            let a = body.get("attachment").ok_or(Trouble::Stuck)?;
            let file = SentFile::from_json(a).ok_or(Trouble::Stuck)?;
            Ok(Upload { file, received: a.i64_at("received").unwrap_or(0).max(0) as u64, ready: a.str_at("status") == Some("ready") })
        }
        500.. => Err(Trouble::GoesOn),
        409 if matches!(said("reason").as_str(), "offset" | "interrupted" | "busy" | "complete") => Err(Trouble::GoesOn),
        _ => {
            let words = match (said("message"), status) {
                (m, _) if !m.is_empty() => m,
                (_, 413) => "That\u{2019}s too big".to_owned(),
                _ => "The server had a problem".to_owned(),
            };
            Err(Trouble::No { words, again: said("error") == "too_many" || said("reason") == "too_many" })
        }
    }
}

/// One part of the file from `at`, or `None` when it is not the file that was picked any more.
fn piece(f: &BoxFile, at: u64) -> std::io::Result<Option<Vec<u8>>> {
    let mut file = std::fs::File::open(&f.path)?;
    let about = file.metadata()?;
    if about.len() != f.size || changed_at(&about) != f.changed || !about.is_file() {
        return Ok(None);
    }
    file.seek(SeekFrom::Start(at))?;
    let mut bytes = Vec::with_capacity(PART.min((f.size.saturating_sub(at)) as usize));
    file.take(PART as u64).read_to_end(&mut bytes)?;
    Ok(Some(bytes))
}

impl Api {
    async fn upload(&self, request: reqwest::RequestBuilder) -> Result<Upload, Trouble> {
        // A part may take a while on a slow line.
        let (status, body) = self.exchange(request.timeout(Duration::from_secs(180))).await.map_err(|_| Trouble::GoesOn)?;
        answer(status, body)
    }

    fn attachment(&self, rest: &str, profile: &str) -> String {
        self.server.rest(&format!("/api/attachments{rest}?profile={}", seg(profile)))
    }

    /// Sends `f` to its profile, from where it stopped. `say` gets every step; the last one is
    /// ready or has a problem.
    pub async fn attach(&self, f: BoxFile, say: impl FnMut(&BoxFile)) {
        self.attach_waiting(f, &WAITS, say).await;
    }

    /// As [`attach`](Self::attach), waiting so many ms before each new try after a break.
    pub async fn attach_waiting(&self, f: BoxFile, waits: &[u64], mut say: impl FnMut(&BoxFile)) {
        let mut f = BoxFile { problem: None, again: false, ready: false, ..f };
        say(&f);
        let mut tries = 0;
        loop {
            let (problem, again) = match self.attach_once(&mut f, &mut tries, &mut say).await {
                Ok(()) => return,
                Err(Trouble::GoesOn) if tries < waits.len() => {
                    tokio::time::sleep(Duration::from_millis(waits[tries])).await;
                    tries += 1;
                    continue;
                }
                Err(Trouble::GoesOn | Trouble::Stuck) => (STOPPED.to_owned(), true),
                Err(Trouble::No { words, again }) => (words, again),
            };
            f.problem = Some(problem);
            f.again = again;
            return say(&f);
        }
    }

    async fn attach_once(&self, f: &mut BoxFile, tries: &mut usize, say: &mut impl FnMut(&BoxFile)) -> Result<(), Trouble> {
        let up = self.upload(self.http.post(self.attachment("", &f.profile)).json(&json!({"uploadId": f.upload_id, "name": f.name, "size": f.size}))).await?;
        let id = up.file.id.clone();
        (f.sent, f.received, f.ready) = (Some(up.file), up.received.min(f.size), up.ready);
        say(f);
        while !f.ready {
            let (at, from) = (f.received, f.clone());
            let read = tokio::task::spawn_blocking(move || piece(&from, at)).await.map_err(|_| Trouble::Stuck)?;
            let bytes = match read {
                Ok(Some(bytes)) => bytes,
                Ok(None) => return Err(Trouble::No { words: format!("{} changed. Attach it again.", f.name), again: false }),
                Err(_) => return Err(Trouble::No { words: unreadable(&f.name), again: false }),
            };
            let to = format!("{}&offset={at}", self.attachment(&format!("/{}", seg(&id)), &f.profile));
            let up = self.upload(self.http.put(to).header("content-type", "application/octet-stream").body(bytes)).await?;
            // A server that answers but takes nothing must not keep this going for ever.
            if !up.ready && up.received <= at {
                return Err(Trouble::Stuck);
            }
            *tries = 0;
            (f.received, f.ready) = (up.received.min(f.size), up.ready);
            say(f);
        }
        Ok(())
    }

    /// Takes back one that was not sent.
    pub async fn unattach(&self, f: &BoxFile) {
        if let Some(sent) = &f.sent {
            let _ = self.exchange(self.http.delete(self.attachment(&format!("/{}", seg(&sent.id)), &f.profile))).await;
        }
    }

    /// What works in a chat.
    pub async fn can(&self, chat: &str, profile: &str) -> Result<ChatCan, ApiError> {
        self.get(&format!("/api/chats/{}/can", seg(chat)), &[("profile", profile)]).await.map(|v| ChatCan::from_json(&v))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_name_is_safe_to_show() {
        assert_eq!(name("/home/you/Report.pdf"), "Report.pdf");
        assert_eq!(name("a\nb\u{202e}gpj.exe"), "abgpj.exe");
        assert_eq!(name("  "), "File");
        let long = name(&format!("{}.pdf", "x".repeat(400)));
        assert!(long.chars().count() == 113 && long.ends_with("xxxxxxxx.pdf"), "{long}");
    }

    #[test]
    fn the_line_under_a_name() {
        let mut f = BoxFile { name: "a.pdf".into(), size: 2_000_000, received: 500_000, ..BoxFile::default() };
        assert_eq!(f.line(), "2.0 MB \u{b7} 25%");
        f.ready = true;
        assert_eq!(f.line(), "2.0 MB");
        f.problem = Some(STOPPED.into());
        assert_eq!(f.line(), STOPPED);
        assert_eq!(BoxFile::default().percent(), 0, "an empty file");
    }

    #[test]
    fn a_message_waits_for_its_files() {
        let l = Some(Limits { bytes: 10, files: 1 });
        let ready = BoxFile { ready: true, name: "a".into(), ..BoxFile::default() };
        let going = BoxFile { name: "b".into(), ..BoxFile::default() };
        let failed = BoxFile { problem: Some("x".into()), ..going.clone() };
        assert_eq!(holds_up(std::slice::from_ref(&ready), l), None);
        assert_eq!(holds_up(&[ready.clone(), going], l).as_deref(), Some("Still uploading b"));
        assert_eq!(holds_up(&[failed], l).as_deref(), Some("b didn\u{2019}t upload. Try again or remove it."));
        assert_eq!(holds_up(&[ready.clone(), ready], l).as_deref(), Some("Up to 1 file on a message"));
    }

    #[test]
    fn what_a_server_takes() {
        assert_eq!(Limits::from_json(&json!({"projects": 1})), None);
        assert_eq!(Limits::from_json(&json!({"attachments": 1})), Some(Limits { bytes: 50_000_000, files: 10 }));
        assert_eq!(Limits::from_json(&json!({"attachments": 1, "attachmentLimits": {"maxBytes": 7, "perMessage": 2}})), Some(Limits { bytes: 7, files: 2 }));
    }

    #[test]
    fn what_a_chat_can() {
        let can = ChatCan::from_json(&json!({"files": {"ok": false, "reason": "This profile has no files"}, "again": {"ok": true}}));
        assert_eq!(can.no_files().as_deref(), Some("This profile has no files"));
        assert!(can.again.unwrap().ok && can.side.is_none());
        assert_eq!(ChatCan::from_json(&json!({"files": {"ok": false}})).no_files().as_deref(), Some(NOT_HERE));
        assert_eq!(ChatCan::from_json(&json!({})).no_files(), None, "an older server says nothing");
    }

    #[test]
    fn a_file_in_the_box_outlives_the_app() {
        let f = BoxFile { upload_id: "up-1".into(), path: "/tmp/a b.pdf".into(), changed: 7, name: "a b.pdf".into(), size: 9, profile: "work".into(), received: 4, problem: Some("x".into()), again: true, ..BoxFile::default() };
        let read = BoxFile::from_json(&f.to_json()).unwrap();
        assert_eq!(read, BoxFile { received: 0, problem: None, again: false, ..f.clone() }, "an unfinished one starts over with its id");
        let done = BoxFile { sent: Some(SentFile { id: "att_1".into(), name: "a b.pdf".into(), size: 9, kind: String::new() }), ready: true, received: 9, problem: None, again: false, ..f };
        assert_eq!(BoxFile::from_json(&done.to_json()).unwrap(), done);
    }
}
