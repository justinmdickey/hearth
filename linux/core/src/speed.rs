//! How fast the model writes, from a chat's events and when they arrived. The phone has the same in
//! `feature/chat/Speed.kt`, and both are held to `docs/fixtures/speed.json`.
//!
//! Tokens are only counted by the server, when a message ends ([`SpeedMeter::last`] is made of those
//! counts). In between [`SpeedMeter::live`] estimates them from how much was written, by how much
//! text a token was in this chat so far. A server with `liveSpeed` says how much, thinking and tool
//! arguments included, and how long each message took; otherwise it is the text that arrived. What
//! cannot be measured is `None`, never a guess.

use std::collections::VecDeque;

use serde_json::Value;

use crate::json::JsonExt;
use crate::usage::commas;

/// The live number covers this much time, and says nothing before `ENOUGH` of it or once nothing
/// came for `STALE`. All in milliseconds.
const WINDOW: i64 = 2_500;
const ENOUGH: i64 = 500;
const STALE: i64 = 2_000;
const GAP: i64 = 1_000;
const AT_ONCE: i64 = 50;
const SHORTEST: i64 = 100;
const SETTLES: i64 = 2_000;
/// Letters in a token before the chat has shown it, and what is believed of a count.
const GUESS: f64 = 4.0;
const LEAST: f64 = 1.5;
const MOST: i64 = 12;
const REMEMBERS: f64 = 8_000.0;
const HISTORY: usize = 60;

/// What one turn wrote, thinking included: tokens per second while the model was writing, the
/// tokens, and the tenths of a second it wrote for.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct LastRun {
    pub per_second: i64,
    pub tokens: i64,
    pub tenths: i64,
}

impl LastRun {
    /// "42 tok/s · 1,240 tokens in 29s". The time is the writing alone, so the three agree.
    pub fn line(&self) -> String {
        let time = if self.tenths < 100 { format!("{}.{}", self.tenths / 10, self.tenths % 10) } else { ((self.tenths + 5) / 10).to_string() };
        format!("{} tok/s · {} tokens in {time}s", self.per_second, commas(self.tokens))
    }
}

/// "~42 tok/s".
pub fn live_line(per_second: i64) -> String {
    format!("~{per_second} tok/s")
}

#[derive(Debug, Default)]
struct Turn {
    tokens: i64,
    measured: f64,
    ms: i64,
    broken: bool,
}

/// A message being written.
#[derive(Debug, Default)]
struct Step {
    stamp: Option<String>,
    model: Option<String>,
    claude: bool,
    /// When the first of it was seen, and what was there then.
    first: Option<i64>,
    first_size: i64,
    size: i64,
    thought: i64,
    thinks: bool,
    argued: bool,
    /// The most that arrived within `AT_ONCE`.
    burst: i64,
    burst_at: i64,
    burst_size: i64,
    key: String,
    /// The server counts, so what arrives is not counted here.
    counted: bool,
    /// How much there was when, and when the last of it was heard of.
    points: VecDeque<(i64, i64)>,
    heard: i64,
}

impl Step {
    fn point(&mut self, t: i64, at: i64) {
        self.heard = at;
        if self.points.back().is_some_and(|p| p.0 == t) {
            self.points.pop_back();
        }
        self.points.push_back((t, self.size));
        while self.points.len() > 2 && self.points[1].0 <= t - WINDOW {
            self.points.pop_front();
        }
    }

    fn arrived(&mut self, key: String, n: i64, at: i64, quiet: bool) {
        if self.counted {
            return;
        }
        // Something else was written meanwhile that is not sent as it is written (thinking, or a
        // tool's input).
        if key != self.key && self.points.back().is_some_and(|p| at - p.0 > GAP) {
            self.points.clear();
        }
        self.key = key;
        self.size += n;
        if at - self.burst_at > AT_ONCE || self.burst_size == 0 {
            (self.burst_at, self.burst_size) = (at, 0);
        }
        self.burst_size += n;
        self.burst = self.burst.max(self.burst_size);
        if !quiet {
            self.point(at, at);
        }
    }
}

#[derive(Debug, Default)]
pub struct SpeedMeter {
    turn: Option<Turn>,
    step: Option<Step>,
    /// Until then, what arrives may be the beginning of an answer sent again to somebody who joined
    /// in the middle of it.
    quiet_until: Option<i64>,
    /// The timestamp of the message that ended last.
    ended: Option<String>,
    model: Option<String>,
    size: f64,
    tokens: f64,
    last: Option<LastRun>,
}

impl SpeedMeter {
    /// The last turn, from its end until the next one begins.
    pub fn last(&self) -> Option<LastRun> {
        self.last
    }

    /// The chat was attached at `at`. What happened before went by unseen, so a turn that goes on
    /// (`running`) has no average. `missed`: the entries that came with it, `all`: the chat's.
    pub fn joined(&mut self, at: i64, running: bool, missed: &[Value], all: &[Value]) {
        (self.turn, self.step, self.quiet_until) = (None, None, Some(at + SETTLES));
        // The last turn is still the last one when nothing was answered after it.
        if running || answers(missed).last().is_some_and(|m| stamp(m) != self.ended) {
            self.last = None;
        }
        if self.tokens == 0.0 {
            for m in answers(&all[all.len().saturating_sub(HISTORY)..]).filter(|m| !claude(m)) {
                self.learn(m, size_of(m.get("content")), false);
            }
        }
    }

    /// One `pi.event`, which arrived at `at` (milliseconds of a clock that only goes forward).
    pub fn event(&mut self, e: &Value, at: i64) {
        let message = e.get("message").filter(|m| m.str_at("role") == Some("assistant"));
        match (e.str_at("type"), message) {
            (Some("agent_start"), _) => (self.turn, self.step, self.last, self.quiet_until) = (Some(Turn::default()), None, None, None),
            (Some("agent_settled"), _) => {
                self.last = self.turn.take().and_then(|t| t.result());
                self.step = None;
            }
            (Some("message_start"), Some(m)) => self.start(m, at),
            (Some("message_end"), Some(m)) => self.end(m, e.i64_at("generatingMs").unwrap_or(0), at),
            (Some("message_progress"), _) => {
                if let (Some(chars), Some(ms)) = (e.i64_at("chars"), e.i64_at("ms")) {
                    self.progress(chars, ms, at);
                }
            }
            (Some("message_update"), _) => {
                if let Some(e) = e.get("assistantMessageEvent") {
                    self.update(e, at);
                }
            }
            _ => {}
        }
    }

    /// Tokens per second right now, about; `None` when nothing is being written or it cannot be
    /// said yet.
    pub fn live(&self, at: i64) -> Option<i64> {
        let s = self.step.as_ref()?;
        let (t, n) = *s.points.back()?;
        if at - s.heard > STALE || s.points.len() < 3 {
            return None;
        }
        let (t0, n0) = *s.points.iter().rev().find(|p| p.0 <= t - WINDOW).or(s.points.front())?;
        let per = self.per_token(s.model.as_deref()).or((!s.claude).then_some(GUESS))?;
        if t - t0 < ENOUGH {
            return None;
        }
        Some(round((n - n0) as f64 / per * 1000.0 / (t - t0) as f64)).filter(|n| *n > 0)
    }

    fn start(&mut self, m: &Value, at: i64) {
        let stamp = stamp(m);
        // Hearth's own engine says once more that a message starts, right before it ends.
        if stamp.is_some() && self.step.as_ref().is_some_and(|s| s.stamp == stamp) {
            return;
        }
        // The server's own words: no model wrote them.
        if m.str_at("provider") == Some("hearth") {
            self.step = None;
            return;
        }
        let mut s = Step { stamp, model: m.str_at("model").map(str::to_owned), claude: claude(m), ..Step::default() };
        let content = m.arr_at("content");
        if !content.is_empty() {
            let texts = content.iter().filter(|b| b.str_at("type") == Some("text")).count();
            (s.first, s.first_size) = (Some(at), size_of(m.get("content")));
            s.arrived(if texts > 0 { format!("text{}", texts - 1) } else { String::new() }, s.first_size, at, self.quiet(at));
        }
        self.step = Some(s);
    }

    fn update(&mut self, e: &Value, at: i64) {
        let kind = e.str_at("type").unwrap_or("");
        if kind == "start" {
            return;
        }
        let quiet = self.quiet(at);
        let s = self.step.get_or_insert_with(|| Step { claude: true, ..Step::default() });
        s.first.get_or_insert(at);
        s.thinks |= kind.starts_with("thinking");
        let n = if kind.ends_with("_delta") {
            letters(e.str_at("delta").unwrap_or(""))
        } else if kind == "toolcall_end" && !s.argued {
            // A call that came whole.
            e.get("toolCall").and_then(|c| c.get("arguments")).map_or(0, |a| letters(&a.to_string()))
        } else {
            0
        };
        s.argued |= kind == "toolcall_delta";
        if kind.starts_with("thinking") {
            s.thought += n;
        }
        if n > 0 {
            let key = format!("{}{}", kind.split('_').next().unwrap_or(""), e.i64_at("contentIndex").unwrap_or(0));
            s.arrived(key, n, at, quiet);
        }
    }

    /// The server's count: all there is of the message, and for how long it is being written.
    fn progress(&mut self, chars: i64, ms: i64, at: i64) {
        let s = self.step.get_or_insert_with(Step::default);
        // The first count, or another attempt at the message.
        if !s.counted || chars < s.size || s.points.back().is_some_and(|p| ms < p.0) {
            s.points.clear();
        }
        (s.counted, s.size) = (true, chars);
        s.point(ms, at);
    }

    /// `took`: how long the server says the model wrote, 0 when it does not.
    fn end(&mut self, m: &Value, took: i64, at: i64) {
        let s = self.step.take();
        self.ended = stamp(m);
        if m.str_at("provider") == Some("hearth") {
            return;
        }
        let made = made(m).unwrap_or(0);
        let shown = size_of(m.get("content"));
        // A message that was cut off carries the count it began with, and so does one whose count is
        // far too small for its text.
        let counted = made > 0 && !matches!(m.str_at("stopReason"), Some("aborted" | "error")) && shown <= made * MOST;
        if !counted {
            if let Some(t) = self.turn.as_mut().filter(|_| shown > 0 || s.as_ref().is_some_and(|s| s.size > 0)) {
                t.broken = true;
            }
            return;
        }
        let per = self.per_token(m.str_at("model")).unwrap_or(GUESS);
        if let Some(t) = self.turn.as_mut() {
            t.tokens += made;
            if took > 0 {
                t.measured += made as f64;
                t.ms += took;
            } else if let Some((s, first)) = s.as_ref().filter(|s| !s.counted).and_then(|s| Some((s, s.first?))) {
                if at - first >= SHORTEST && s.first_size.max(s.burst) as f64 / per <= made as f64 / 2.0 {
                    // What was there at the first sight was written before the clock ran.
                    t.measured += made as f64 - s.first_size as f64 / per;
                    t.ms += at - first;
                }
            }
        }
        self.learn(m, shown, s.is_some_and(|s| s.thinks && s.thought == 0));
    }

    /// `hidden`: the model thought and did not show it, so its tokens say nothing about the text.
    fn learn(&mut self, m: &Value, shown: i64, hidden: bool) {
        let Some(made) = made(m) else { return };
        let unseen = m.get("usage").and_then(|u| u.i64_at("reasoning")).unwrap_or(0) > 0 && !m.arr_at("content").iter().any(|b| b.str_at("type") == Some("thinking"));
        if hidden || unseen || made < 10 || (shown as f64) < made as f64 * LEAST || shown > made * MOST {
            return;
        }
        if m.str_at("model") != self.model.as_deref() {
            (self.model, self.size, self.tokens) = (m.str_at("model").map(str::to_owned), 0.0, 0.0);
        }
        self.size += shown as f64;
        self.tokens += made as f64;
        if self.tokens > REMEMBERS {
            self.size /= 2.0;
            self.tokens /= 2.0;
        }
    }

    fn per_token(&self, of: Option<&str>) -> Option<f64> {
        (self.tokens > 0.0 && (of.is_none() || of == self.model.as_deref())).then_some(self.size / self.tokens)
    }

    fn quiet(&self, at: i64) -> bool {
        self.quiet_until.is_some_and(|until| at < until)
    }
}

impl Turn {
    /// A step too short to time counts as written at the speed of the others; when too much is like
    /// that, nothing is said.
    fn result(&self) -> Option<LastRun> {
        if self.broken || self.ms < 1000 || self.measured < self.tokens as f64 * 0.7 {
            return None;
        }
        let rate = self.measured * 1000.0 / self.ms as f64;
        (rate >= 1.0).then(|| LastRun { per_second: round(rate), tokens: self.tokens, tenths: round(self.tokens as f64 / rate * 10.0) })
    }
}

fn answers(entries: &[Value]) -> impl Iterator<Item = &Value> {
    entries.iter().filter_map(|e| e.get("message")).filter(|m| m.str_at("role") == Some("assistant"))
}

fn claude(m: &Value) -> bool {
    m.str_at("api") == Some("claude-code")
}

fn stamp(m: &Value) -> Option<String> {
    m.val_at("timestamp").map(|t| t.as_str().map_or_else(|| t.to_string(), str::to_owned))
}

fn made(m: &Value) -> Option<i64> {
    m.get("usage")?.i64_at("output")
}

fn round(x: f64) -> i64 {
    (x + 0.5).floor() as i64
}

/// How much text there is, in letters. One of Chinese, Japanese or Korean counts for three: a token
/// is about one of those, and four of ours.
fn letters(text: &str) -> i64 {
    text.encode_utf16().map(|u| if u < 0x2e80 { 1 } else { 3 }).sum()
}

fn size_of(content: Option<&Value>) -> i64 {
    match content {
        Some(Value::String(s)) => letters(s),
        Some(Value::Array(blocks)) => blocks
            .iter()
            .map(|b| match b.str_at("type") {
                Some("text") => letters(b.str_at("text").unwrap_or("")),
                Some("thinking") => letters(b.str_at("thinking").unwrap_or("")),
                Some("toolCall") => b.get("arguments").map_or(0, |a| letters(&a.to_string())),
                _ => 0,
            })
            .sum(),
        _ => 0,
    }
}
