//! How full a chat is, what its last run did, and what the plan has left: read from the chat's
//! numbers (`get_session_stats`), with the words that say it.

use std::time::Duration;

use serde_json::Value;

use crate::api::{ApiError, ModelRef};
use crate::chat_list::{local_day, WEEKDAYS};
use crate::json::JsonExt;

/// Where a chat shrinks itself when its profile does not say.
pub const AUTOCOMPACT: u8 = 80;

/// What stands in the model's window.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct ContextUse {
    pub tokens: Option<i64>,
    /// How large the window is.
    pub max: Option<i64>,
    /// Unknown right after the chat was shrunk.
    pub percent: Option<f64>,
    /// What fills it, by the server's names; nothing that is empty.
    pub parts: Vec<(String, i64)>,
}

/// How full, in the three steps the ring shows.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Full {
    Unknown,
    Calm,
    Much,
    Nearly,
}

impl ContextUse {
    fn from_json(v: &Value) -> ContextUse {
        let parts = v.arr_at("breakdown").iter().filter_map(|p| Some((p.str_at("kind")?.to_owned(), p.i64_at("tokens")?))).filter(|p| p.1 > 0).collect();
        ContextUse { tokens: v.i64_at("tokens").filter(|n| *n >= 0), max: v.i64_at("maxTokens").or_else(|| v.i64_at("contextWindow")).filter(|n| *n > 0), percent: v.get("percent").and_then(Value::as_f64).filter(|p| p.is_finite()), parts }
    }

    pub fn full(&self) -> Full {
        match self.percent {
            None => Full::Unknown,
            Some(p) if p > 90.0 => Full::Nearly,
            Some(p) if p >= 70.0 => Full::Much,
            Some(_) => Full::Calm,
        }
    }

    /// "18K of 262K tokens".
    pub fn line(&self) -> String {
        match (self.tokens, self.max) {
            (Some(n), Some(max)) => format!("{} of {} tokens", short(n), short(max)),
            (Some(n), None) => format!("{} tokens", short(n)),
            _ => "Not known yet".to_owned(),
        }
    }

    /// The same in full, for the ring's tip and a screen reader.
    pub fn spoken(&self) -> String {
        match (self.tokens, self.max, self.percent) {
            (Some(n), Some(max), _) => format!("{} of {} tokens used", commas(n), commas(max)),
            (_, _, Some(p)) => format!("{p:.0}% of the context used"),
            _ => "Context use isn't known yet".to_owned(),
        }
    }

    /// "7%", or a dash.
    pub fn share(&self) -> String {
        self.percent.map_or_else(|| "—".to_owned(), |p| format!("{p:.0}%"))
    }

    /// The bar of what fills it: each part as a share of the whole window, and how many tokens are
    /// free. Without a known window the parts fill the bar.
    pub fn bar(&self) -> (Vec<(String, f64)>, Option<i64>) {
        let used: i64 = self.parts.iter().map(|p| p.1).sum();
        let whole = self.max.map_or(used, |m| m.max(used)).max(1) as f64;
        (self.parts.iter().map(|(k, n)| (k.clone(), *n as f64 / whole)).collect(), self.max.filter(|_| used > 0).map(|m| (m - used).max(0)))
    }
}

/// What a part of the window is called.
pub fn part_name(kind: &str) -> String {
    match kind {
        "system" => "System".to_owned(),
        "tools" => "Tools".to_owned(),
        "summary" => "Summary".to_owned(),
        "messages" => "Messages".to_owned(),
        "toolResults" => "Tool results".to_owned(),
        "images" => "Images".to_owned(),
        k => k.chars().take(1).flat_map(char::to_uppercase).chain(k.chars().skip(1)).collect(),
    }
}

/// "940", "6.3K", "262K", "1.2M".
pub fn short(n: i64) -> String {
    let f = n as f64;
    match n {
        1_000_000.. => format!("{:.1}M", f / 1e6).replace(".0M", "M"),
        10_000.. => format!("{:.0}K", f / 1e3),
        1000.. => format!("{:.1}K", f / 1e3).replace(".0K", "K"),
        _ => n.to_string(),
    }
}

/// "1,240".
pub fn commas(n: i64) -> String {
    let digits = n.unsigned_abs().to_string();
    let mut out = String::from(if n < 0 { "-" } else { "" });
    for (i, c) in digits.chars().enumerate() {
        if i > 0 && (digits.len() - i).is_multiple_of(3) {
            out.push(',');
        }
        out.push(c);
    }
    out
}

/// "just now", "5 min ago", "3 h ago", "2 d ago".
pub fn ago(ms: i64) -> String {
    match (ms / 60_000).max(0) {
        0 => "just now".to_owned(),
        m if m < 60 => format!("{m} min ago"),
        m if m < 1440 => format!("{} h ago", m / 60),
        m => format!("{} d ago", m / 1440),
    }
}

/// What the plan says while it warns or refuses. Reset times are in milliseconds here.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct RateLimit {
    status: String,
    kind: String,
    used: Option<f64>,
    resets: Option<i64>,
    five_hour: (Option<f64>, Option<i64>),
    seven_day: (Option<f64>, Option<i64>),
    /// When the server saw it.
    at: Option<i64>,
}

impl RateLimit {
    /// Reads the numbers' `rateLimit`, or the `info` of the event.
    pub fn from_json(v: &Value) -> Option<RateLimit> {
        let number = |v: &Value, k: &str| v.get(k).and_then(Value::as_f64).filter(|n| n.is_finite());
        let window = |v: &Value| (number(v, "utilization"), number(v, "resetsAt").map(|s| (s * 1000.0) as i64));
        let of = |k: &str| v.get(k).map(window).unwrap_or_default();
        let (used, resets) = window(v);
        Some(RateLimit { status: v.str_at("status")?.to_owned(), kind: v.str_at("rateLimitType").unwrap_or("").to_owned(), used, resets, five_hour: of("fiveHour"), seven_day: of("sevenDay"), at: number(v, "at").map(|n| n as i64) })
    }

    /// "Weekly limit 92% · resets Thu 9:00 AM", only while the plan warns or refuses. One whose
    /// reset has passed is old news; so is one without a reset seen longer ago than its window.
    pub fn line(&self, now: i64, offset_at: &dyn Fn(i64) -> i64) -> Option<String> {
        if !matches!(self.status.as_str(), "allowed_warning" | "rejected") {
            return None;
        }
        let (label, window) = match self.kind.as_str() {
            "five_hour" => ("5-hour limit", self.five_hour),
            "seven_day" => ("Weekly limit", self.seven_day),
            "seven_day_opus" => ("Weekly Opus limit", self.seven_day),
            "seven_day_sonnet" => ("Weekly Sonnet limit", self.seven_day),
            // Not said which: the fuller one.
            _ => match (self.five_hour.0, self.seven_day.0) {
                (None, None) => ("Usage limit", (None, None)),
                (five, seven) if seven.unwrap_or(-1.0) >= five.unwrap_or(-1.0) => ("Weekly limit", self.seven_day),
                _ => ("5-hour limit", self.five_hour),
            },
        };
        let resets = self.resets.or(window.1);
        let lasts = if self.kind.starts_with("seven_day") { 7 * 24 } else { 5 } * 3_600_000;
        match (resets, self.at) {
            (Some(at), _) if at <= now => return None,
            (None, Some(seen)) if now - seen > lasts => return None,
            _ => {}
        }
        let percent = self.used.or(window.0).map(|u| (if u <= 1.0 { u * 100.0 } else { u }).round().clamp(0.0, 100.0));
        let head = match percent {
            _ if self.status == "rejected" => format!("{label} reached"),
            Some(p) => format!("{label} {p:.0}%"),
            None => format!("{label} almost reached"),
        };
        Some(head + &resets.map(|at| format!(" · resets {}", day_and_time(at, offset_at(at)))).unwrap_or_default())
    }
}

/// "Thu 9:00 AM".
fn day_and_time(at: i64, offset: i64) -> String {
    let minutes = (at + offset * 1000).rem_euclid(86_400_000) / 60_000;
    let (h, m) = (minutes / 60, minutes % 60);
    let day = WEEKDAYS[local_day(at, offset).rem_euclid(7) as usize];
    format!("{day} {}:{m:02} {}", if h % 12 == 0 { 12 } else { h % 12 }, if h < 12 { "AM" } else { "PM" })
}

/// What the last run wrote, and how fast.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct LastRun {
    pub per_second: i64,
    pub tokens: i64,
    pub seconds: i64,
}

impl LastRun {
    /// "42 tok/s · 1,240 tokens · 29s".
    pub fn line(&self) -> String {
        format!("{} tok/s · {} tokens · {}s", self.per_second, commas(self.tokens), self.seconds)
    }
}

/// Finds a run's speed: what the chat had written before it and after it, over the time it took.
#[derive(Debug, Default)]
pub struct Meter {
    /// How much the chat had written when it was last idle.
    written: Option<i64>,
    began: Option<Duration>,
    took: Option<Duration>,
    pub last: Option<LastRun>,
}

impl Meter {
    /// A run begins at `now` (a clock that only goes forward).
    pub fn began(&mut self, now: Duration) {
        if self.took.take().is_some() {
            // The numbers of the run before never came: what this one adds cannot be told.
            self.written = None;
        }
        (self.began, self.last) = (Some(now), None);
    }

    pub fn ended(&mut self, now: Duration) {
        self.took = self.began.take().map(|at| now.saturating_sub(at));
    }

    /// The end of a run was not seen (the connection was away): nobody knows how long it took.
    pub fn missed(&mut self) {
        (self.began, self.took) = (None, None);
    }

    /// The chat has written `output` tokens in all. During a run that says nothing yet.
    pub fn read(&mut self, output: i64) {
        if self.began.is_some() {
            return;
        }
        let before = self.written.replace(output);
        let (Some(took), Some(before)) = (self.took.take(), before) else { return };
        let made = output - before;
        if made > 0 && took >= Duration::from_secs(1) {
            let per_second = ((made as f64 / took.as_secs_f64()) as i64).max(1);
            self.last = Some(LastRun { per_second, tokens: made, seconds: took.as_secs() as i64 });
        }
    }
}

/// The numbers of a chat, as `get_session_stats` gives them.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Stats {
    pub model: Option<ModelRef>,
    pub effort: Option<String>,
    pub context: Option<ContextUse>,
    /// Tokens written by the model in all.
    pub output: Option<i64>,
    pub limit: Option<RateLimit>,
}

impl Stats {
    pub fn from_json(v: &Value) -> Stats {
        Stats {
            model: v.get("model").and_then(ModelRef::from_json),
            effort: v.str_at("thinkingLevel").map(str::to_owned),
            context: v.get("contextUsage").filter(|c| c.is_object()).map(ContextUse::from_json),
            output: v.get("tokens").and_then(|t| t.i64_at("output")),
            limit: v.get("rateLimit").and_then(RateLimit::from_json),
        }
    }
}

/// What the server draws for `/usage`: a layout as in an answer, or plain words.
#[derive(Clone, Debug, PartialEq)]
pub struct Panel {
    pub title: String,
    pub text: String,
    /// The layout's source, as a `ui` block has it.
    pub ui: Option<String>,
}

impl Panel {
    pub fn from_json(v: &Value) -> Panel {
        let text: String = v.str_at("text").unwrap_or("").trim().chars().take(2000).collect();
        Panel {
            title: v.str_at("title").filter(|t| !t.trim().is_empty()).unwrap_or("Usage").chars().take(80).collect(),
            text: if text.is_empty() { "Nothing to show yet".to_owned() } else { text },
            ui: v.get("ui").filter(|u| u.is_object()).map(Value::to_string),
        }
    }
}

/// Why there is no usage panel, in words.
pub fn why(e: &ApiError) -> String {
    match e {
        ApiError::Unreachable => "Offline".to_owned(),
        ApiError::Server { status: 404, code, .. } if code == "not_found" => "Usage isn't available for this chat".to_owned(),
        // Without that word it is the address that is not there, not the chat.
        ApiError::Server { status: 404, .. } => "This server has no usage panel".to_owned(),
        e => e.plain(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    // Wednesday, November 25, 2026, noon UTC, and the next day at 9.
    const WED_NOON: i64 = 1_795_608_000_000;
    const THU_9: i64 = 1_795_683_600;
    const HOUR: i64 = 3_600_000;

    fn line(v: Value, now: i64) -> Option<String> {
        RateLimit::from_json(&v)?.line(now, &|_| 0)
    }

    #[test]
    fn the_plan_is_named_only_while_it_warns() {
        let warn = json!({"status":"allowed_warning","rateLimitType":"seven_day","utilization":0.92,"resetsAt":THU_9});
        assert_eq!(line(warn.clone(), WED_NOON).unwrap(), "Weekly limit 92% · resets Thu 9:00 AM");
        assert_eq!(RateLimit::from_json(&warn).unwrap().line(WED_NOON, &|_| -5 * 3600).unwrap(), "Weekly limit 92% · resets Thu 4:00 AM");
        assert!(line(warn.clone(), THU_9 * 1000 - 60_000).is_some());
        assert_eq!(line(warn.clone(), THU_9 * 1000), None);
        let mut fine = warn;
        fine["status"] = json!("allowed");
        assert_eq!(line(fine, WED_NOON), None);
        assert_eq!(line(json!({}), WED_NOON), None);
        let hit = json!({"status":"rejected","rateLimitType":"five_hour","fiveHour":{"utilization":1.0,"resetsAt":THU_9}});
        assert_eq!(line(hit, WED_NOON).unwrap(), "5-hour limit reached · resets Thu 9:00 AM");
        // Not said which: the fuller one.
        assert_eq!(line(json!({"status":"allowed_warning","fiveHour":{"utilization":0.2},"sevenDay":{"utilization":0.81}}), WED_NOON).unwrap(), "Weekly limit 81%");
        assert_eq!(line(json!({"status":"allowed_warning","fiveHour":{"utilization":0.9},"sevenDay":{"utilization":0.81}}), WED_NOON).unwrap(), "5-hour limit 90%");
        assert_eq!(line(json!({"status":"allowed_warning"}), WED_NOON).unwrap(), "Usage limit almost reached");
        assert_eq!(line(json!({"status":"allowed_warning","rateLimitType":"seven_day_opus","utilization":88}), WED_NOON).unwrap(), "Weekly Opus limit 88%");
    }

    #[test]
    fn a_warning_without_a_reset_is_forgotten_after_its_window() {
        let seen = |kind: &str, ago: i64| line(json!({"status":"allowed_warning","rateLimitType":kind,"utilization":0.9,"at":WED_NOON - ago}), WED_NOON);
        assert_eq!(seen("five_hour", HOUR).unwrap(), "5-hour limit 90%");
        assert_eq!(seen("five_hour", 6 * HOUR), None);
        assert_eq!(seen("seven_day", 6 * HOUR).unwrap(), "Weekly limit 90%");
        assert_eq!(seen("seven_day", 8 * 24 * HOUR), None);
    }

    #[test]
    fn how_full_a_chat_is_in_words() {
        let u = ContextUse::from_json(&json!({"tokens":6_900,"contextWindow":262_144,"percent":2.6,"breakdown":[{"kind":"system","tokens":5000},{"kind":"images","tokens":0},{"kind":"messages","tokens":1300}]}));
        assert_eq!((u.line().as_str(), u.share().as_str(), u.full()), ("6.9K of 262K tokens", "3%", Full::Calm));
        assert_eq!(u.spoken(), "6,900 of 262,144 tokens used");
        let (parts, free) = u.bar();
        assert_eq!((parts.len(), free), (2, Some(255_844)));
        assert!((parts[0].1 - 5000.0 / 262_144.0).abs() < 1e-9);
        // More in it than the window has, or no window known: the parts fill the bar.
        let over = ContextUse { max: Some(200), parts: vec![("messages".into(), 300)], ..Default::default() };
        assert_eq!(over.bar(), (vec![("messages".to_owned(), 1.0)], Some(0)));
        let open = ContextUse { parts: vec![("system".into(), 1000), ("messages".into(), 3000)], ..Default::default() };
        assert_eq!(open.bar(), (vec![("system".to_owned(), 0.25), ("messages".to_owned(), 0.75)], None));
        // Right after it was shrunk nothing is known.
        let none = ContextUse::from_json(&json!({"tokens":null,"maxTokens":262_144,"percent":null}));
        assert_eq!((none.line().as_str(), none.share().as_str(), none.full()), ("Not known yet", "—", Full::Unknown));
        let full = |p: f64| ContextUse { percent: Some(p), ..Default::default() }.full();
        assert_eq!([full(69.9), full(70.0), full(90.0), full(90.1)], [Full::Calm, Full::Much, Full::Much, Full::Nearly]);
        assert_eq!(["system", "toolResults", "notes"].map(part_name), ["System", "Tool results", "Notes"]);
        assert_eq!([940, 1000, 6300, 262_144, 1_000_000, 1_240_000].map(short), ["940", "1K", "6.3K", "262K", "1M", "1.2M"]);
        assert_eq!([0, 5 * 60_000, 3 * HOUR, 50 * HOUR].map(ago), ["just now", "5 min ago", "3 h ago", "2 d ago"]);
    }

    #[test]
    fn a_run_is_measured_by_what_it_added() {
        let s = Duration::from_secs;
        let mut m = Meter::default();
        // The first numbers of a chat are only where it starts.
        m.read(5_000);
        m.began(s(10));
        m.read(5_600);
        m.ended(s(39));
        assert_eq!(m.last, None);
        m.read(6_240);
        assert_eq!(m.last.unwrap().line(), "42 tok/s · 1,240 tokens · 29s");
        // The same numbers again change nothing; the next run takes the line away.
        m.read(6_240);
        assert!(m.last.is_some());
        m.began(s(50));
        assert_eq!(m.last, None);
        // Too short, or nothing written.
        m.ended(s(50));
        m.read(6_300);
        assert_eq!(m.last, None);
        m.began(s(60));
        m.ended(s(70));
        m.read(6_300);
        assert_eq!(m.last, None);
    }

    #[test]
    fn a_run_that_cannot_be_measured_has_no_line() {
        let s = Duration::from_secs;
        let mut m = Meter::default();
        // Opened during a run: nothing to compare with.
        m.began(s(0));
        m.ended(s(9));
        m.read(700);
        assert_eq!(m.last, None);
        // Its end went by unseen.
        m.began(s(10));
        m.missed();
        m.read(900);
        assert_eq!(m.last, None);
        // The numbers of the run before had not come when the next began.
        m.began(s(20));
        m.ended(s(30));
        m.began(s(31));
        m.ended(s(35));
        m.read(2_000);
        assert_eq!(m.last, None);
        m.began(s(40));
        m.ended(s(50));
        m.read(2_100);
        assert_eq!(m.last.unwrap().line(), "10 tok/s · 100 tokens · 10s");
    }

    #[test]
    fn a_panel_is_a_layout_or_words() {
        let fixture: Value = serde_json::from_str(include_str!("../../../docs/fixtures/panel-usage.json")).unwrap();
        let p = Panel::from_json(&fixture);
        assert_eq!(p.title, "Usage");
        let ui = crate::rich_ui::parse("", p.ui.as_deref().unwrap()).unwrap();
        assert!(ui.missing.is_empty());
        let empty = Panel::from_json(&json!({"text":" "}));
        assert_eq!((empty.title.as_str(), empty.text.as_str(), empty.ui), ("Usage", "Nothing to show yet", None));
    }
}
