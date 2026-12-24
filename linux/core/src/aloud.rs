//! Text to speech: an address that speaks as OpenAI's does, what it offers, and an answer read
//! aloud with it (the phone's `VoiceLogic.kt`, `EndpointCheck.kt`, `EndpointModels.kt` and
//! `RemoteSpeech`). The app calls the address itself; the server is not asked, and its token
//! never goes there.
//!
//! The sound is asked for as WAV, which needs no decoder on the computer. The phone asks for MP3.

use std::sync::Arc;
use std::time::Duration;

use serde_json::{json, Value};
use tokio::sync::watch;
use url::Url;

use crate::json::{parse_object, JsonExt};

const TTS_MODEL: &str = "tts-1";
const VOICE: &str = "alloy";
/// The longest piece that is asked for at once, in characters.
const PIECE: usize = 280;
/// Far more than a piece of speech takes.
const MOST: usize = 32 << 20;
const LIST_WAIT: Duration = Duration::from_secs(15);
const SPEECH_WAIT: Duration = Duration::from_secs(120);

pub const NOT_SET_UP: &str = "Set up text to speech in Settings first.";
const NO_ADDRESS: &str = "Enter an address.";
const BAD_ADDRESS: &str = "Can’t connect. Check the address.";
const NO_SOUND: &str = "It sent no sound Hearth can play.";

/// A speech address and what is chosen there. The key is kept apart, in the keyring.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Voice {
    pub address: String,
    pub model: String,
    pub voice: String,
    /// A key for it is in the keyring.
    pub keyed: bool,
}

impl Voice {
    pub fn is_set(&self) -> bool {
        !self.address.is_empty()
    }

    pub fn from_json(v: &Value) -> Voice {
        let text = |k: &str| v.str_at(k).unwrap_or("").to_owned();
        Voice { address: text("address"), model: text("model"), voice: text("voice"), keyed: v.bool_at("keyed") == Some(true) }
    }

    pub fn to_json(&self) -> Value {
        json!({"address": self.address, "model": self.model, "voice": self.voice, "keyed": self.keyed})
    }
}

/// The key that goes to `address`: the typed one, else the saved one, which goes to no other
/// address than its own.
pub fn key_for(address: &str, typed: &str, saved_address: &str, saved_key: &str) -> String {
    match typed.trim() {
        "" if address.trim() == saved_address => saved_key.to_owned(),
        typed => typed.to_owned(),
    }
}

/// Takes a base address or the full one of a call. `leaf` is what is asked for.
pub fn endpoint(address: &str, leaf: &str) -> Option<Url> {
    let a = address.trim().trim_end_matches('/');
    if a.is_empty() || a.ends_with(':') {
        return None;
    }
    let full = if a.contains("://") { a.to_owned() } else { format!("https://{a}") };
    // The full address of one call leads to its neighbors too.
    let base = ["/audio/transcriptions", "/audio/speech"].iter().find_map(|l| full.strip_suffix(l)).unwrap_or(&full);
    let url = Url::parse(&if base.ends_with("/v1") { format!("{base}/{leaf}") } else { format!("{base}/v1/{leaf}") }).ok()?;
    (matches!(url.scheme(), "http" | "https") && url.has_host()).then_some(url)
}

// ---- what is said ----

/// `text` without what stands between two `mark`s, or with only the marks gone.
fn between(text: &str, mark: &str, keep: bool) -> String {
    let (mut out, mut rest) = (String::with_capacity(text.len()), text);
    while let Some(a) = rest.find(mark) {
        out.push_str(&rest[..a]);
        let inside = &rest[a + mark.len()..];
        let end = inside.find(mark);
        if keep {
            out.push_str(&inside[..end.unwrap_or(inside.len())]);
        } else {
            out.push(' ');
        }
        rest = end.map_or("", |e| &inside[e + mark.len()..]);
    }
    out + rest
}

/// Links and pictures as their words.
fn unlinked(text: &str) -> String {
    let (mut out, mut rest) = (String::with_capacity(text.len()), text);
    while let Some(a) = rest.find('[') {
        let after = &rest[a + 1..];
        let link = after.find(']').and_then(|b| after[b + 1..].strip_prefix('(').and_then(|to| to.find(')')).map(|e| (b, b + 3 + e)));
        let Some((words, end)) = link else {
            out.push_str(&rest[..=a]);
            rest = after;
            continue;
        };
        out.push_str(rest[..a].strip_suffix('!').unwrap_or(&rest[..a]));
        out.push_str(&after[..words]);
        rest = &after[end..];
    }
    out + rest
}

/// A line without the sign that makes it a heading, a point or a quote.
fn unmarked(line: &str) -> &str {
    let line = line.trim();
    let digits = line.len() - line.trim_start_matches(|c: char| c.is_ascii_digit()).len();
    let hashes = line.len() - line.trim_start_matches('#').len();
    let sign = match line.chars().next() {
        Some('-' | '*' | '+' | '>') => 1,
        Some('#') if hashes <= 6 => hashes,
        Some(c) if c.is_ascii_digit() && line[digits..].starts_with(['.', ')']) => digits + 1,
        _ => return line,
    };
    match &line[sign..] {
        rest if rest.starts_with(char::is_whitespace) => rest.trim_start(),
        _ => line,
    }
}

/// What is worth saying aloud: no code and no blocks, links as their words, no signs.
pub fn speakable(markdown: &str) -> String {
    let text = unlinked(&between(&between(markdown, "```", false), "`", true));
    let mut out = String::new();
    for line in text.lines() {
        let line = unmarked(line);
        // A row of a table is its cells; the line under its head is nothing.
        let line = if line.starts_with('|') {
            if line.chars().all(|c| matches!(c, '|' | '-' | ':' | ' ')) {
                continue;
            }
            line.split('|').map(str::trim).filter(|c| !c.is_empty()).collect::<Vec<_>>().join(", ")
        } else {
            line.to_owned()
        };
        let line: String = line.chars().filter(|c| !matches!(c, '*' | '_' | '~' | '#')).collect();
        if !line.chars().any(char::is_alphanumeric) {
            continue;
        }
        if !out.is_empty() {
            out.push_str(if out.ends_with(['.', '!', '?', ':', ',', ';']) { " " } else { ". " });
        }
        out.push_str(&line.split_whitespace().collect::<Vec<_>>().join(" "));
    }
    while let Some(i) = out.find("..") {
        out.remove(i);
    }
    out
}

/// Sentences in pieces of at most `max` characters: the first words play while the rest is made.
pub fn pieces(text: &str, max: usize) -> Vec<String> {
    let mut sentences: Vec<String> = Vec::new();
    let mut new = true;
    for word in text.split_whitespace() {
        let len = word.chars().count();
        match sentences.last_mut().filter(|s| !new && s.chars().count() + 1 + len <= max) {
            Some(s) => {
                s.push(' ');
                s.push_str(word);
            }
            None => {
                let all: Vec<char> = word.chars().collect();
                sentences.extend(all.chunks(max).map(|c| c.iter().collect::<String>()));
            }
        }
        new = word.ends_with(['.', '!', '?']);
    }
    let mut out: Vec<String> = Vec::new();
    for s in sentences {
        match out.last_mut().filter(|o| o.chars().count() + 1 + s.chars().count() <= max) {
            Some(o) => {
                o.push(' ');
                o.push_str(&s);
            }
            None => out.push(s),
        }
    }
    out
}

// ---- the sound ----

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Sample {
    S16,
    F32,
}

/// Sound as it goes to the speaker.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Sound {
    pub rate: u32,
    pub channels: u8,
    pub sample: Sample,
    pub data: Vec<u8>,
}

impl Sound {
    /// A WAV file. A server that writes while it speaks does not know the size yet: then it is
    /// all that came.
    pub fn from_wav(b: &[u8]) -> Option<Sound> {
        if b.get(..4)? != b"RIFF" || b.get(8..12)? != b"WAVE" {
            return None;
        }
        let u16_at = |i: usize| Some(u16::from_le_bytes(b.get(i..i + 2)?.try_into().ok()?));
        let u32_at = |i: usize| Some(u32::from_le_bytes(b.get(i..i + 4)?.try_into().ok()?));
        let (mut at, mut kind) = (12, None);
        loop {
            let (name, size, start) = (b.get(at..at + 4)?, u32_at(at + 4)? as usize, at + 8);
            if name == b"fmt " {
                // The long form names its kind behind the usual fields.
                let format = if u16_at(start)? == 0xFFFE { u16_at(start + 24)? } else { u16_at(start)? };
                let sample = match (format, u16_at(start + 14)?) {
                    (1, 16) => Sample::S16,
                    (3, 32) => Sample::F32,
                    _ => return None,
                };
                let (channels, rate) = (u16_at(start + 2)?, u32_at(start + 4)?);
                if !(1..=8).contains(&channels) || !(4_000..=192_000).contains(&rate) {
                    return None;
                }
                kind = Some((channels as u8, rate, sample));
            } else if name == b"data" {
                let (channels, rate, sample) = kind?;
                let frame = usize::from(channels) * if sample == Sample::S16 { 2 } else { 4 };
                let end = start.saturating_add(size).min(b.len());
                let end = if size == 0 { b.len() } else { end };
                let data = b[start..start + (end - start) / frame * frame].to_vec();
                return (!data.is_empty()).then_some(Sound { rate, channels, sample, data });
            }
            at = start.checked_add(size)?.checked_add(size % 2)?;
        }
    }
}

/// Where sound goes.
pub trait Speaker: Send + Sync + 'static {
    /// Plays all of it and comes back when it was heard, or soon after `off` says so.
    fn play(&self, sound: &Sound, off: &dyn Fn() -> bool) -> Result<(), String>;
}

// ---- the address ----

/// What an address offers: `fit` are models that speak, `rest` the others, which may or may not.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Found {
    pub fit: Vec<String>,
    pub rest: Vec<String>,
}

impl Found {
    fn has(&self, id: &str) -> bool {
        self.fit.iter().chain(&self.rest).any(|m| m == id)
    }

    /// The one that needs no choosing.
    fn only(&self) -> Option<&String> {
        match (&self.fit[..], &self.rest[..]) {
            ([one], _) | ([], [one]) => Some(one),
            _ => None,
        }
    }

    pub fn from_json(v: &Value) -> Option<Found> {
        let list = v.val_at("data").and_then(Value::as_array).or_else(|| v.val_at("models").and_then(Value::as_array))?;
        let mut found = Found::default();
        for m in list {
            let Some(id) = m.str_at("id").filter(|i| !i.trim().is_empty()) else { continue };
            if !found.has(id) {
                if speaks(m, id) { &mut found.fit } else { &mut found.rest }.push(id.to_owned());
            }
        }
        (found != Found::default()).then_some(found)
    }
}

const SAYS_SPEAKS: [&str; 4] = ["text-to-speech", "audio/speech", "tts", "speech-synthesis"];
const SAYS_HEARS: [&str; 5] = ["transcri", "speech-to-text", "speech-recognition", "asr", "stt"];
const SPEAKS: [&str; 7] = ["tts", "kokoro", "piper", "chatterbox", "xtts", "orpheus", "bark"];
const HEARS: [&str; 9] = ["whisper", "transcribe", "transcription", "asr", "stt", "parakeet", "moonshine", "canary", "voxtral"];

/// Of a model only what tells its job; its description could mention anything.
fn told(m: &Value) -> String {
    fn put(v: &Value, out: &mut String) {
        match v {
            Value::String(s) => {
                out.push_str(&s.to_lowercase().replace(['_', ' '], "-"));
                out.push(' ');
            }
            Value::Array(a) => a.iter().for_each(|v| put(v, out)),
            // {"transcription": true}
            Value::Object(o) => o.iter().filter(|(_, v)| **v == Value::Bool(true)).for_each(|(k, _)| put(&Value::String(k.clone()), out)),
            _ => {}
        }
    }
    let mut out = String::new();
    for k in ["type", "task", "tasks", "mode", "capabilities", "supported_parameters", "endpoints", "supported_endpoints"] {
        m.val_at(k).iter().for_each(|v| put(v, &mut out));
    }
    m.val_at("architecture").and_then(|a| a.val_at("output_modalities")).iter().for_each(|v| put(v, &mut out));
    out
}

fn speaks(m: &Value, id: &str) -> bool {
    let t = told(m);
    if SAYS_SPEAKS.iter().any(|w| t.contains(w)) {
        return true;
    }
    if SAYS_HEARS.iter().any(|w| t.contains(w)) {
        return false;
    }
    let id = id.to_lowercase();
    let words: Vec<&str> = id.split(|c: char| !c.is_ascii_alphanumeric()).collect();
    // "speech-to-text" is not for speaking.
    words.iter().any(|w| SPEAKS.contains(w) || ["speech", "voice"].contains(w)) && !id.contains("speech-to-text") && !words.iter().any(|w| HEARS.contains(w) || w.starts_with("whisper"))
}

fn voices_of(v: &Value) -> Option<Vec<String>> {
    let list = v.val_at("voices").and_then(Value::as_array).or_else(|| v.val_at("data").and_then(Value::as_array))?;
    let mut out: Vec<String> = Vec::new();
    for v in list {
        let name = v.as_str().or_else(|| ["voice_id", "id", "name"].iter().find_map(|k| v.str_at(k)));
        if let Some(n) = name.filter(|n| !n.trim().is_empty() && !out.iter().any(|o| o == n)) {
            out.push(n.to_owned());
        }
    }
    (!out.is_empty()).then_some(out)
}

/// What is typed or chosen for the address.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Draft {
    pub address: String,
    pub key: String,
    pub model: String,
    pub voice: String,
}

/// What the address offers. `None`: it does not say, and the name has to be typed.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Offers {
    pub models: Option<Found>,
    pub voices: Option<Vec<String>>,
}

/// What came of Connect.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Connected {
    /// It speaks, with this draft: a model or a voice may have been picked for the person.
    Works(Draft, Offers),
    /// It is there and has more than one model: the person chooses.
    Choose(Offers),
    /// `reached`: it answered, so a name may have to be typed.
    Failed { line: String, offers: Offers, reached: bool },
}

enum Trouble {
    Refused,
    Unreachable,
}

impl Trouble {
    fn line(&self) -> &'static str {
        match self {
            Trouble::Refused => "That key was refused.",
            Trouble::Unreachable => BAD_ADDRESS,
        }
    }
}

/// Calls to a speech address, over a connection of their own.
#[derive(Clone)]
pub struct Line {
    http: reqwest::Client,
}

impl Default for Line {
    fn default() -> Line {
        Line { http: reqwest::Client::builder().connect_timeout(Duration::from_secs(10)).user_agent(concat!("hearth-desktop/", env!("CARGO_PKG_VERSION"))).build().unwrap_or_default() }
    }
}

impl Line {
    async fn ask(&self, request: reqwest::RequestBuilder, key: &str) -> Result<(u16, Vec<u8>), Trouble> {
        let request = if key.is_empty() { request } else { request.bearer_auth(key) };
        let mut answer = request.send().await.map_err(|_| Trouble::Unreachable)?;
        let (status, mut body) = (answer.status().as_u16(), Vec::new());
        while let Some(b) = answer.chunk().await.map_err(|_| Trouble::Unreachable)? {
            if body.len() + b.len() > MOST {
                return Err(Trouble::Unreachable);
            }
            body.extend_from_slice(&b);
        }
        Ok((status, body))
    }

    async fn models(&self, d: &Draft) -> Result<Option<Found>, Trouble> {
        let url = endpoint(&d.address, "models").ok_or(Trouble::Unreachable)?;
        match self.ask(self.http.get(url).timeout(LIST_WAIT), &d.key).await? {
            (401, _) => Err(Trouble::Refused),
            (200..=299, b) => Ok(parse_object(&String::from_utf8_lossy(&b)).and_then(|v| Found::from_json(&v))),
            _ => Ok(None),
        }
    }

    async fn voices(&self, d: &Draft, model: &str) -> Option<Vec<String>> {
        let mut url = endpoint(&d.address, "audio/voices")?;
        url.query_pairs_mut().append_pair("model", model);
        match self.ask(self.http.get(url).timeout(LIST_WAIT), &d.key).await.ok()? {
            (200..=299, b) => voices_of(&parse_object(&String::from_utf8_lossy(&b))?),
            _ => None,
        }
    }

    /// `text`, spoken. A failure is a line to show.
    async fn speech(&self, d: &Draft, text: &str) -> Result<Sound, String> {
        let url = endpoint(&d.address, "audio/speech").ok_or(NOT_SET_UP)?;
        let body = json!({"model": d.model, "input": text, "voice": d.voice, "response_format": "wav"});
        match self.ask(self.http.post(url).timeout(SPEECH_WAIT).json(&body), &d.key).await {
            Ok((200..=299, b)) => Sound::from_wav(&b).ok_or_else(|| NO_SOUND.to_owned()),
            Ok((401 | 403, _)) => Err("The voice key was refused".into()),
            Ok(_) => Err("Couldn’t speak".into()),
            Err(_) => Err("Can’t reach the voice server".into()),
        }
    }

    /// Asks for the models, settles on one, and tries it.
    pub async fn connect(&self, d: &Draft) -> Connected {
        let d = Draft { address: d.address.trim().to_owned(), key: d.key.trim().to_owned(), model: d.model.trim().to_owned(), voice: d.voice.trim().to_owned() };
        let mut offers = Offers::default();
        if endpoint(&d.address, "models").is_none() {
            return Connected::Failed { line: if d.address.is_empty() { NO_ADDRESS } else { BAD_ADDRESS }.into(), offers, reached: false };
        }
        offers.models = match self.models(&d).await {
            Ok(m) => m,
            Err(t) => return Connected::Failed { line: t.line().into(), offers, reached: false },
        };
        let model = match &offers.models {
            None if d.model.is_empty() => TTS_MODEL.to_owned(),
            None => d.model.clone(),
            Some(f) if f.has(&d.model) => d.model.clone(),
            Some(f) => match f.only() {
                Some(m) => m.clone(),
                None => return Connected::Choose(offers),
            },
        };
        offers.voices = self.voices(&d, &model).await;
        let voice = match &offers.voices {
            Some(l) if !l.contains(&d.voice) => l[0].clone(),
            None if d.voice.is_empty() => VOICE.to_owned(),
            _ => d.voice.clone(),
        };
        let tried = Draft { model, voice, ..d };
        match self.speech(&tried, "Hello.").await {
            Ok(_) => Connected::Works(tried, offers),
            Err(line) => Connected::Failed { line: if line.contains("refused") { Trouble::Refused.line().into() } else { line }, offers, reached: true },
        }
    }

    /// What a saved address offers now.
    pub async fn offers(&self, d: &Draft) -> Result<Offers, String> {
        let models = self.models(d).await.map_err(|t| t.line().to_owned())?;
        Ok(Offers { models, voices: self.voices(d, &d.model).await })
    }

    /// Reads `markdown` aloud: comes back when all of it was heard, when `off` turns true, or
    /// with a line that says what went wrong. The next piece is made while one is heard.
    pub async fn read(&self, d: &Draft, markdown: &str, speaker: Arc<dyn Speaker>, mut off: watch::Receiver<bool>) -> Result<(), String> {
        let all = pieces(&speakable(markdown), PIECE);
        let flag = off.clone();
        let work = async {
            let Some(first) = all.first() else { return Err("There is nothing to read aloud".to_owned()) };
            let mut sound = Some(self.speech(d, first).await?);
            let mut rest = all[1..].iter();
            while let Some(now) = sound {
                let (speaker, flag) = (speaker.clone(), flag.clone());
                let heard = tokio::task::spawn_blocking(move || speaker.play(&now, &|| *flag.borrow() || flag.has_changed().is_err()));
                let made = async {
                    match rest.next() {
                        Some(text) => self.speech(d, text).await.map(Some),
                        None => Ok(None),
                    }
                };
                let (heard, made) = tokio::join!(heard, made);
                heard.unwrap_or_else(|_| Err(String::new())).map_err(|_| "Can’t play sound on this computer".to_owned())?;
                sound = made?;
            }
            Ok(())
        };
        tokio::select! {
            // Also when nobody is left who could turn it off.
            _ = off.wait_for(|off| *off) => Ok(()),
            done = work => done,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn an_address_leads_to_every_call() {
        let to = |a: &str| endpoint(a, "audio/speech").map(|u| u.to_string());
        for a in ["speech.example.com", "https://speech.example.com/v1/", "https://speech.example.com/v1/audio/speech", " https://speech.example.com/v1/audio/transcriptions "] {
            assert_eq!(to(a).as_deref(), Some("https://speech.example.com/v1/audio/speech"), "{a}");
        }
        assert_eq!(to("http://box:8300").as_deref(), Some("http://box:8300/v1/audio/speech"));
        for a in ["", "  ", "file:///etc/x", "ftp://example.com", "https://"] {
            assert_eq!(to(a), None, "{a}");
        }
    }

    #[test]
    fn only_what_is_worth_saying_is_said() {
        let md = "## Plan\n\nMove it to **Thursday**, see [the page](https://example.com/a_b).\n\n```ui\n{\"type\":\"card\"}\n```\n\n- Bring the `blue` folder\n1. Ask Kim?\n\n| Day | Time |\n|---|---|\n| Mon | 9 AM |\n\n![A map](files/map.png)\n\n---\nWait...";
        assert_eq!(speakable(md), "Plan. Move it to Thursday, see the page. Bring the blue folder. Ask Kim? Day, Time. Mon, 9 AM. A map. Wait.");
        assert_eq!(speakable("Before\n```\nnever closed"), "Before");
        assert_eq!(speakable("```\nonly code\n```"), "");
        assert_eq!(speakable("3.5 miles, [x] and -4 degrees"), "3.5 miles, [x] and -4 degrees");
    }

    #[test]
    fn sentences_come_in_pieces_and_no_word_is_lost() {
        assert_eq!(pieces("One. Two! Three?", 9), ["One. Two!", "Three?"]);
        assert_eq!(pieces("a long sentence without an end", 12), ["a long", "sentence", "without an", "end"]);
        assert_eq!(pieces("ääääääää b", 4), ["ääää", "ääää", "b"]);
        assert!(pieces("  ", 10).is_empty());
        let text = "It is a fine day for a walk by the lake. ".repeat(40);
        let all = pieces(&text, PIECE);
        assert!(all.iter().all(|p| p.chars().count() <= PIECE) && all.len() < 8);
        assert_eq!(all.join(" "), text.trim());
    }

    #[test]
    fn a_key_goes_to_its_own_address_only() {
        let key = |address, typed| key_for(address, typed, "https://a.example.com", "old");
        assert_eq!(key("https://a.example.com ", ""), "old");
        assert_eq!(key("https://a.example.com", "new"), "new");
        assert_eq!(key("https://b.example.com", ""), "");
        assert_eq!(key("https://b.example.com", " new "), "new");
    }

    #[test]
    fn models_that_speak_come_first() {
        let v = json!({"data": [
            {"id": "whisper-large-v3"}, {"id": "kokoro"}, {"id": "gpt-4o-mini-tts"}, {"id": "gpt-4o-mini-transcribe"}, {"id": "speech-to-text"}, {"id": "llama"},
            {"id": "plain", "task": "text_to_speech"}, {"id": "voice-box", "task": "automatic-speech-recognition"}, {"id": "kokoro"}, {"id": ""}, 7,
        ]});
        let f = Found::from_json(&v).unwrap();
        assert_eq!(f.fit, ["kokoro", "gpt-4o-mini-tts", "plain"]);
        assert_eq!(f.rest, ["whisper-large-v3", "gpt-4o-mini-transcribe", "speech-to-text", "llama", "voice-box"]);
        assert_eq!(Found::from_json(&json!({"data": []})), None);
        assert_eq!(voices_of(&json!({"voices": ["Ada", {"voice_id": "b", "name": "Bea"}, {"name": "Cy"}, "Ada", 3]})).unwrap(), ["Ada", "b", "Cy"]);
        assert_eq!(voices_of(&json!({"voices": []})), None);
    }

    fn wav(format: u16, bits: u16, size: u32, data: &[u8]) -> Vec<u8> {
        let mut b = b"RIFF\0\0\0\0WAVEfmt \x10\0\0\0".to_vec();
        b.extend(format.to_le_bytes());
        b.extend(1u16.to_le_bytes());
        b.extend(24_000u32.to_le_bytes());
        b.extend(0u32.to_le_bytes());
        b.extend((bits / 8).to_le_bytes());
        b.extend(bits.to_le_bytes());
        // Another part, of an odd size, stands before the sound.
        b.extend(b"LIST\x03\0\0\0abc\0data");
        b.extend(size.to_le_bytes());
        b.extend(data);
        b
    }

    #[test]
    fn sound_is_read_and_nothing_else_is_played() {
        let s = Sound::from_wav(&wav(1, 16, 4, &[1, 2, 3, 4, 9, 9])).unwrap();
        assert_eq!((s.rate, s.channels, s.sample, s.data), (24_000, 1, Sample::S16, vec![1, 2, 3, 4]));
        // Its size is not known while it is written; half a sample at the end is left out.
        assert_eq!(Sound::from_wav(&wav(1, 16, u32::MAX, &[1, 2, 3, 4, 5])).unwrap().data, [1, 2, 3, 4]);
        assert_eq!(Sound::from_wav(&wav(3, 32, 0, &[0; 8])).unwrap().sample, Sample::F32);
        for bad in [wav(1, 24, 6, &[0; 6]), wav(85, 16, 4, &[0; 4]), wav(1, 16, 0, &[]), b"ID3\x04 not a wav at all".to_vec(), b"RIFF".to_vec(), Vec::new()] {
            assert_eq!(Sound::from_wav(&bad), None);
        }
        let whole = wav(1, 16, 4, &[1, 2, 3, 4]);
        for n in 0..whole.len() {
            let _ = Sound::from_wav(&whole[..n]);
        }
    }
}
