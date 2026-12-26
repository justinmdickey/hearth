//! A figure that counts down by itself: a `stat` with `until`. The server (`hearth-ui-time.ts`)
//! and the phone (`UiTime.kt`) have the same rules; the shared cases are in `ui-parity.json`
//! under `times` and `countdown`.

const DAY: i64 = 86_400_000;
const MONTHS: [&str; 12] = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];

/// A moment as it was written: the wall clock, and its offset if it has one.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Moment {
    pub year: i32,
    pub month: i32,
    pub day: i32,
    pub hour: i32,
    pub minute: i32,
    pub second: i32,
    /// In minutes. `None`: it is the time where the app runs.
    pub offset: Option<i32>,
    utc: bool,
    /// It names a day and no time.
    pub whole_day: bool,
}

/// `n` digits at the front of `s`, and what follows them.
fn digits(s: &str, n: usize) -> Option<(i32, &str)> {
    let head = s.get(..n).filter(|h| h.bytes().all(|b| b.is_ascii_digit()))?;
    Some((head.parse().ok()?, &s[n..]))
}

/// "+02:00", "-0500" or "Z" in minutes.
fn offset(s: &str) -> Option<i32> {
    if s.eq_ignore_ascii_case("z") {
        return Some(0);
    }
    let sign = if s.starts_with('-') { -1 } else { 1 };
    let (h, s) = digits(s.strip_prefix(['+', '-'])?, 2)?;
    let (m, s) = digits(s.strip_prefix(':').unwrap_or(s), 2)?;
    (s.is_empty() && m <= 59 && h * 60 + m <= 18 * 60).then_some(sign * (h * 60 + m))
}

/// "2026-12-31T23:59:00-05:00", or less of it, down to the day alone. `None`: it is no moment.
pub fn read(until: &str) -> Option<Moment> {
    let (year, s) = digits(until.trim(), 4)?;
    let (month, s) = digits(s.strip_prefix('-')?, 2)?;
    let (day, s) = digits(s.strip_prefix('-')?, 2)?;
    let leap = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0);
    let last = match month {
        2 if leap => 29,
        2 => 28,
        4 | 6 | 9 | 11 => 30,
        _ => 31,
    };
    if year < 1 || !(1..=12).contains(&month) || !(1..=last).contains(&day) {
        return None;
    }
    let mut m = Moment { year, month, day, hour: 0, minute: 0, second: 0, offset: None, utc: false, whole_day: s.is_empty() };
    if m.whole_day {
        return Some(m);
    }
    let (hour, s) = digits(s.strip_prefix(['T', 't', ' '])?, 2)?;
    let (minute, mut s) = digits(s.strip_prefix(':')?, 2)?;
    (m.hour, m.minute) = (hour, minute);
    if let Some(rest) = s.strip_prefix(':') {
        (m.second, s) = digits(rest, 2)?;
        if let Some(rest) = s.strip_prefix('.') {
            s = rest.trim_start_matches(|c: char| c.is_ascii_digit());
            if s.len() == rest.len() {
                return None;
            }
        }
    }
    let s = s.trim_start();
    if !s.is_empty() {
        m.offset = Some(offset(s)?);
        m.utc = s.eq_ignore_ascii_case("z");
    }
    (m.hour <= 23 && m.minute <= 59 && m.second <= 59).then_some(m)
}

impl Moment {
    /// Its wall clock in milliseconds, as if that were UTC.
    fn wall(&self) -> i64 {
        // The days since 1970, counted in years that begin in March.
        let (y, m) = if self.month > 2 { (i64::from(self.year), i64::from(self.month) - 3) } else { (i64::from(self.year) - 1, i64::from(self.month) + 9) };
        let days = y * 365 + y.div_euclid(4) - y.div_euclid(100) + y.div_euclid(400) + (m * 153 + 2) / 5 + i64::from(self.day) - 1 - 719_468;
        days * DAY + (i64::from(self.hour) * 3600 + i64::from(self.minute) * 60 + i64::from(self.second)) * 1000
    }

    /// The moment in milliseconds, when it was written with its offset.
    pub fn millis(&self) -> Option<i64> {
        self.offset.map(|o| self.wall() - i64::from(o) * 60_000)
    }
}

/// The moment as it was written, in words: "Dec 31, 2026, 11:59 PM", a day alone "Dec 31, 2026".
pub fn words(until: &str) -> Option<String> {
    let m = read(until)?;
    let date = format!("{} {}, {}", MONTHS[m.month as usize - 1], m.day, m.year);
    if m.whole_day {
        return Some(date);
    }
    let hour = if m.hour % 12 == 0 { 12 } else { m.hour % 12 };
    Some(format!("{date}, {hour}:{:02} {}{}", m.minute, if m.hour < 12 { "AM" } else { "PM" }, if m.utc { " UTC" } else { "" }))
}

/// The milliseconds from `now` to `at`. For a whole `day` as the clock on the wall counts them: a
/// day of 23 or 25 hours is one day. `ahead` is how far that clock is ahead of UTC at a moment.
pub fn left(at: i64, now: i64, day: bool, ahead: impl Fn(i64) -> i64) -> i64 {
    at - now + if day { ahead(at) - ahead(now) } else { 0 }
}

/// The words `left` milliseconds before the moment (after it: below 0), and how many milliseconds
/// they stay true. Whole units, never rounded up. `still`: no seconds, for someone who asked for
/// less motion. `day`: days are counted as on a calendar.
pub fn countdown(left: i64, still: bool, day: bool) -> (String, i64) {
    let days = |n: i64| if n == 1 { "day" } else { "days" };
    if day && left > 0 {
        let n = (left + DAY - 1) / DAY;
        return (format!("{n} {}", days(n)), left - (n - 1) * DAY);
    }
    if day && left > -DAY {
        return ("Today".to_owned(), left + DAY);
    }
    if left > 0 {
        let s = (left + 999) / 1000;
        let at = |unit: i64, text: String| (text, left - (s / unit * unit - 1) * 1000);
        let (d, h, m) = (s / 86_400, s / 3600 % 24, s / 60 % 60);
        return match (d, h, m) {
            (7.., ..) => at(86_400, format!("{d} days")),
            (1.., 0, _) => at(3600, format!("{d} {}", days(d))),
            (1.., ..) => at(3600, format!("{d} {} {h} h", days(d))),
            (_, 1.., 0) => at(60, format!("{h} h")),
            (_, 1.., _) => at(60, format!("{h} h {m} min")),
            _ if !still => at(1, format!("{m}:{:02}", s % 60)),
            (_, _, 1..) => at(60, format!("{m} min")),
            _ => ("Under 1 min".to_owned(), left),
        };
    }
    let s = -left / 1000;
    let ago = |unit: i64, name: &str| (format!("Ended {} {name} ago", s / unit), (s / unit + 1) * unit * 1000 + left);
    match s {
        ..60 => ("Just ended".to_owned(), 60_000 + left),
        60..3600 => ago(60, "min"),
        3600..86_400 => ago(3600, "h"),
        _ => ago(86_400, days(s / 86_400)),
    }
}
