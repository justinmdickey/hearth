//! What the cards in replies ask the server for: files the assistant wrote, home devices, and
//! the ticks of a checklist. Nothing here ever talks to another server.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::OnceLock;

use serde_json::{json, Value};

use crate::api::{Api, ApiError};
use crate::json::JsonExt;

/// The largest picture that is loaded.
pub const PICTURE_MAX: usize = 12_000_000;
/// The largest file that is saved, and the largest sound that is played.
pub const FILE_MAX: usize = 50_000_000;

/// Why a file did not come.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FileError {
    /// There is no such file.
    Missing,
    /// It was there and is deleted.
    Deleted,
    /// No connection, a refusal, or too large.
    Other,
}

/// One control of a device.
#[derive(Clone, Debug, PartialEq)]
pub enum Control {
    Toggle(bool),
    /// A slider, or with `stepper` a minus and a plus.
    Level {
        stepper: bool,
        label: String,
        min: f64,
        max: f64,
        step: f64,
        unit: String,
        value: f64,
        action: String,
        field: String,
    },
    /// (label, action) each.
    Buttons(Vec<(String, String)>),
}

/// What a device card shows and can do, as the server says.
#[derive(Clone, Debug, PartialEq, Default)]
pub struct DeviceState {
    pub entity: String,
    pub domain: String,
    pub name: String,
    pub state: String,
    pub display: String,
    pub available: bool,
    pub readonly: bool,
    pub readonly_reason: Option<String>,
    pub controls: Vec<Control>,
    pub details: Vec<(String, String)>,
}

/// Why a device did not answer or act: a sentence to show.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DeviceError(pub String);

fn number(v: &Value, key: &str, default: f64) -> f64 {
    match v.get(key) {
        Some(Value::String(s)) => s.trim().parse().ok(),
        Some(n) => n.as_f64(),
        None => None,
    }
    .filter(|n: &f64| n.is_finite())
    .unwrap_or(default)
}

fn control(c: &Value) -> Option<Control> {
    let text = |k: &str| c.str_at(k).unwrap_or("").to_owned();
    let pair = |b: &Value| Some((b.str_at("label")?.to_owned(), b.str_at("action")?.to_owned()));
    match c.str_at("type")? {
        "toggle" => Some(Control::Toggle(c.bool_at("on") == Some(true))),
        kind @ ("slider" | "stepper") => Some(Control::Level {
            stepper: kind == "stepper",
            label: text("label"),
            min: number(c, "min", 0.0),
            max: number(c, "max", 100.0),
            step: number(c, "step", 1.0),
            unit: text("unit"),
            value: number(c, "value", 0.0),
            action: c.str_at("action")?.to_owned(),
            field: c.str_at("field")?.to_owned(),
        }),
        "buttons" => Some(Control::Buttons(c.arr_at("buttons").iter().filter_map(pair).collect())),
        "button" => Some(Control::Buttons(vec![(text("label"), c.str_at("action")?.to_owned())])),
        _ => None,
    }
}

impl DeviceState {
    /// Reads the server's words. `None` without an id.
    pub fn from_json(v: &Value) -> Option<DeviceState> {
        let entity = v.str_at("entity_id")?.to_owned();
        let reason = v.str_at("readonly_reason").map(str::to_owned);
        let available = v.bool_at("available") != Some(false);
        let text = |k: &str| v.str_at(k).unwrap_or("").to_owned();
        Some(DeviceState {
            domain: text("domain"),
            name: v.str_at("name").unwrap_or(&entity).to_owned(),
            state: text("state"),
            display: text("display"),
            available,
            readonly: v.bool_at("readonly") == Some(true) || reason.is_some(),
            readonly_reason: reason,
            controls: if available { v.arr_at("controls").iter().filter_map(control).collect() } else { Vec::new() },
            details: v.arr_at("details").iter().filter_map(|d| Some((d.str_at("label")?.to_owned(), d.str_at("value").unwrap_or("").to_owned()))).collect(),
            entity,
        })
    }
}

/// The value a slider sends for where it was let go: on a step, inside its range.
pub fn on_step(value: f64, min: f64, max: f64, step: f64) -> f64 {
    let snapped = if step > 0.0 { (value / step).round() * step } else { value };
    // Away with the tail of 0.1 + 0.2.
    let snapped = (snapped * 1e6).round() / 1e6;
    snapped.max(min).min(max.max(min))
}

fn device_error(e: ApiError) -> DeviceError {
    DeviceError(match e {
        ApiError::Unreachable => "Can't reach the server".to_owned(),
        ApiError::Unauthorized => "The server said no (401)".to_owned(),
        ApiError::NotHearth => "The server's answer was not readable".to_owned(),
        ApiError::Server { status, message, .. } if message.trim().is_empty() => format!("The server said no ({status})"),
        ApiError::Server { message, .. } => message,
    })
}

/// A client that never follows a redirect: a file comes from the server itself or not at all.
fn direct() -> &'static reqwest::Client {
    static CLIENT: OnceLock<reqwest::Client> = OnceLock::new();
    CLIENT.get_or_init(|| {
        reqwest::Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .connect_timeout(std::time::Duration::from_secs(10))
            .read_timeout(std::time::Duration::from_secs(30))
            .user_agent(concat!("hearth-desktop/", env!("CARGO_PKG_VERSION")))
            .build()
            .unwrap_or_default()
    })
}

impl Api {
    /// A file the assistant wrote, by its path under `files/`, never more than `max` bytes.
    pub async fn file(&self, path: &str, max: usize) -> Result<Vec<u8>, FileError> {
        // Checked when the reply was read; checked again where it counts.
        let whole = format!("files/{path}");
        let path = crate::rich_blocks::safe_path(&whole).ok_or(FileError::Other)?;
        let mut url = url::Url::parse(&self.server.rest("/api/files")).map_err(|_| FileError::Other)?;
        url.path_segments_mut().map_err(|_| FileError::Other)?.extend(path.split('/'));
        self.read_up_to(url, max).await
    }

    /// A file the person sent with a message.
    pub async fn attached_file(&self, id: &str, profile: &str) -> Result<Vec<u8>, FileError> {
        let mut url = url::Url::parse(&self.server.rest("/api/attachments")).map_err(|_| FileError::Other)?;
        url.path_segments_mut().map_err(|_| FileError::Other)?.extend([id, "file"]);
        url.query_pairs_mut().append_pair("profile", profile);
        self.read_up_to(url, FILE_MAX * 2).await
    }

    async fn read_up_to(&self, url: url::Url, max: usize) -> Result<Vec<u8>, FileError> {
        let mut answer = direct().get(url).bearer_auth(&self.token).send().await.map_err(|_| FileError::Other)?;
        match answer.status().as_u16() {
            200 => {}
            404 => return Err(FileError::Missing),
            410 => return Err(FileError::Deleted),
            _ => return Err(FileError::Other),
        }
        if answer.content_length().is_some_and(|n| n > max as u64) {
            return Err(FileError::Other);
        }
        let mut bytes = Vec::new();
        while let Some(piece) = answer.chunk().await.map_err(|_| FileError::Other)? {
            if bytes.len() + piece.len() > max {
                return Err(FileError::Other);
            }
            bytes.extend_from_slice(&piece);
        }
        Ok(bytes)
    }

    /// How a device is now.
    pub async fn device(&self, entity: &str) -> Result<DeviceState, DeviceError> {
        let v = self.get(&format!("/api/devices/{}", crate::api::seg(entity)), &[]).await.map_err(device_error)?;
        DeviceState::from_json(&v).ok_or_else(|| device_error(ApiError::NotHearth))
    }

    /// One action on a device, with at most one value; the answer is its new state.
    pub async fn device_act(&self, entity: &str, action: &str, data: Option<(&str, f64)>, session: Option<&str>) -> Result<DeviceState, DeviceError> {
        let mut body = json!({ "action": action });
        if let Some((field, v)) = data {
            let whole = v == v.round() && v.abs() < 1e9;
            body["data"] = json!({ field: if whole { json!(v as i64) } else { json!(v) } });
        }
        if let Some(s) = session {
            body["session"] = json!(s);
        }
        let v = self.post(&format!("/api/devices/{}/action", crate::api::seg(entity)), body).await.map_err(device_error)?;
        v.get("state").and_then(DeviceState::from_json).ok_or_else(|| device_error(ApiError::NotHearth))
    }

    /// The ticks of a session's checklists: `<entry>:<list>` to one mark per line.
    pub async fn ticks(&self, session: &str) -> Result<HashMap<String, Vec<bool>>, ApiError> {
        let v = self.get("/api/brain/checks", &[("session", session)]).await?;
        let lists = v.get("checks").and_then(Value::as_object).cloned().unwrap_or_default();
        Ok(lists.into_iter().map(|(k, marks)| (k, marks.as_array().into_iter().flatten().map(|m| m.as_bool() == Some(true)).collect())).collect())
    }

    /// Ticks or clears one line.
    pub async fn set_tick(&self, session: &str, entry: &str, list: usize, index: usize, checked: bool) -> Result<(), ApiError> {
        self.put("/api/brain/checks", json!({"session": session, "entry": entry, "list": list, "index": index, "checked": checked})).await.map(|_| ())
    }
}

/// Saves `bytes` in `dir` under `name`, beside what is there and never over it. Returns where.
pub fn save_beside(dir: &Path, name: &str, bytes: &[u8]) -> std::io::Result<PathBuf> {
    use std::io::Write;
    let clean: String = name.rsplit('/').next().unwrap_or("").chars().filter(|c| !c.is_control()).take(120).collect();
    let clean = clean.trim_start_matches('.').trim();
    let clean = if clean.is_empty() { "file" } else { clean };
    let (stem, ext) = match clean.rsplit_once('.') {
        Some((s, e)) if !s.is_empty() => (s, format!(".{e}")),
        _ => (clean, String::new()),
    };
    std::fs::create_dir_all(dir)?;
    for n in 1..1000 {
        let path = dir.join(if n == 1 { format!("{stem}{ext}") } else { format!("{stem} ({n}){ext}") });
        match std::fs::OpenOptions::new().write(true).create_new(true).open(&path) {
            Ok(mut f) => {
                if let Err(e) = f.write_all(bytes) {
                    let _ = std::fs::remove_file(&path);
                    return Err(e);
                }
                return Ok(path);
            }
            Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => {}
            Err(e) => return Err(e),
        }
    }
    Err(std::io::ErrorKind::AlreadyExists.into())
}

/// The ticks of one session's checklists as they are shown, with the changes the server has not
/// taken yet. A change that fails stays queued and wins over what the server says.
#[derive(Clone, Debug, Default)]
pub struct Ticks {
    shown: HashMap<String, Vec<bool>>,
    queue: Vec<Tick>,
}

/// One changed line of a checklist.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Tick {
    pub entry: String,
    pub list: usize,
    pub index: usize,
    pub checked: bool,
}

impl Ticks {
    /// Whether a line is ticked; `written` is what the reply said.
    pub fn is_on(&self, entry: &str, list: usize, index: usize, written: bool) -> bool {
        self.shown.get(&format!("{entry}:{list}")).and_then(|m| m.get(index)).copied().unwrap_or(written)
    }

    /// Changes a line of a list that was written as `written`, and queues it for the server.
    pub fn set(&mut self, tick: Tick, written: &[bool]) {
        let marks = self.shown.entry(format!("{}:{}", tick.entry, tick.list)).or_default();
        let have = marks.len();
        marks.extend(written.iter().skip(have));
        put(marks, &tick);
        self.queue.retain(|q| (&q.entry, q.list, q.index) != (&tick.entry, tick.list, tick.index));
        self.queue.push(tick);
    }

    /// The server's ticks arrived.
    pub fn read(&mut self, server: HashMap<String, Vec<bool>>) {
        let before = std::mem::replace(&mut self.shown, server);
        for tick in &self.queue {
            let key = format!("{}:{}", tick.entry, tick.list);
            let marks = self.shown.entry(key.clone()).or_insert_with(|| before.get(&key).cloned().unwrap_or_default());
            put(marks, tick);
        }
    }

    /// The change to send next.
    pub fn next(&self) -> Option<Tick> {
        self.queue.first().cloned()
    }

    /// The server took `tick`. One changed again since stays queued.
    pub fn taken(&mut self, tick: &Tick) {
        self.queue.retain(|q| q != tick);
    }
}

fn put(marks: &mut Vec<bool>, tick: &Tick) {
    if marks.len() <= tick.index {
        marks.resize(tick.index + 1, false);
    }
    marks[tick.index] = tick.checked;
}
