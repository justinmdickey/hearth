//! The chat list's sections and little times, the same rules as the phone:
//! pinned first, then newest first under Today / Yesterday / Previous 7 days / a month.
//! Pure: the caller says what time it is and how far local time is from UTC.

use crate::api::ChatSummary;

const DAY_MS: i64 = 86_400_000;
pub(crate) const MONTHS: [&str; 12] = ["January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December"];
pub(crate) const WEEKDAYS: [&str; 7] = ["Thu", "Fri", "Sat", "Sun", "Mon", "Tue", "Wed"];

/// Servers have sent seconds and milliseconds; this is always milliseconds.
pub fn to_ms(stamp: i64) -> i64 {
    if stamp > 0 && stamp < 100_000_000_000 {
        stamp * 1000
    } else {
        stamp
    }
}

pub(crate) fn local_day(at_ms: i64, offset_secs: i64) -> i64 {
    (at_ms + offset_secs * 1000).div_euclid(DAY_MS)
}

/// (year, month 1-12, day 1-31) of a day number counted from 1970-01-01.
pub(crate) fn civil(day: i64) -> (i64, usize, i64) {
    let z = day + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097);
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    (yoe + era * 400 + i64::from(m <= 2), m as usize, d)
}

/// The section a chat last touched at `at_ms` belongs under.
pub fn section_label(at_ms: i64, now_ms: i64, offset_secs: i64) -> String {
    let (day, today) = (local_day(to_ms(at_ms), offset_secs), local_day(now_ms, offset_secs));
    match today - day {
        d if d <= 0 => "Today".to_owned(),
        1 => "Yesterday".to_owned(),
        d if d < 7 => "Previous 7 days".to_owned(),
        _ => {
            let (year, month, _) = civil(day);
            let (this_year, _, _) = civil(today);
            if year == this_year {
                MONTHS[month - 1].to_owned()
            } else {
                format!("{} {year}", MONTHS[month - 1])
            }
        }
    }
}

/// The little time at a row's right: "3:05 PM" today, "Yesterday", a weekday within a week, else "Dec 3".
pub fn when_label(at_ms: i64, now_ms: i64, offset_secs: i64) -> String {
    let at_ms = to_ms(at_ms);
    if at_ms <= 0 {
        return String::new();
    }
    let (day, today) = (local_day(at_ms, offset_secs), local_day(now_ms, offset_secs));
    match today - day {
        d if d <= 0 => {
            let minutes = (at_ms + offset_secs * 1000).rem_euclid(DAY_MS) / 60_000;
            let (h, m) = (minutes / 60, minutes % 60);
            format!("{}:{m:02} {}", if h % 12 == 0 { 12 } else { h % 12 }, if h < 12 { "AM" } else { "PM" })
        }
        1 => "Yesterday".to_owned(),
        d if d < 7 => WEEKDAYS[day.rem_euclid(7) as usize].to_owned(),
        _ => {
            let (_, month, d) = civil(day);
            format!("{} {d}", &MONTHS[month - 1][..3])
        }
    }
}

/// "today", "yesterday", "Tuesday" within a week, else "Dec 19" (with the year when it is another one).
pub fn day_word(at_ms: i64, now_ms: i64, offset_secs: i64) -> String {
    const FULL: [&str; 7] = ["Thursday", "Friday", "Saturday", "Sunday", "Monday", "Tuesday", "Wednesday"];
    let (day, today) = (local_day(to_ms(at_ms), offset_secs), local_day(now_ms, offset_secs));
    match today - day {
        d if d <= 0 => "today".to_owned(),
        1 => "yesterday".to_owned(),
        d if d < 7 => FULL[day.rem_euclid(7) as usize].to_owned(),
        _ => {
            let (year, month, d) = civil(day);
            let (this_year, _, _) = civil(today);
            format!("{} {d}{}", &MONTHS[month - 1][..3], if year == this_year { String::new() } else { format!(", {year}") })
        }
    }
}

/// "3:05 PM": times shown to people are 12-hour.
pub fn clock_label(at_ms: i64, offset_secs: i64) -> String {
    let minutes = (to_ms(at_ms) + offset_secs * 1000).rem_euclid(DAY_MS) / 60_000;
    let (h, m) = (minutes / 60, minutes % 60);
    format!("{}:{m:02} {}", if h % 12 == 0 { 12 } else { h % 12 }, if h < 12 { "AM" } else { "PM" })
}

/// One section of the list.
#[derive(Clone, Debug, PartialEq)]
pub struct Section {
    pub label: String,
    pub chats: Vec<ChatSummary>,
}

/// The list in sections.
pub fn sections(chats: &[ChatSummary], now_ms: i64, offset_secs: i64) -> Vec<Section> {
    let newest_first = |a: &&ChatSummary, b: &&ChatSummary| to_ms(b.updated_at).cmp(&to_ms(a.updated_at)).then(a.id.cmp(&b.id));
    let mut out = Vec::new();
    let mut pinned: Vec<&ChatSummary> = chats.iter().filter(|c| c.pinned).collect();
    pinned.sort_by(newest_first);
    if !pinned.is_empty() {
        out.push(Section { label: "Pinned".to_owned(), chats: pinned.into_iter().cloned().collect() });
    }
    let mut rest: Vec<&ChatSummary> = chats.iter().filter(|c| !c.pinned).collect();
    rest.sort_by(newest_first);
    for chat in rest {
        let label = section_label(chat.updated_at, now_ms, offset_secs);
        match out.last_mut() {
            Some(last) if last.label == label && label != "Pinned" => last.chats.push(chat.clone()),
            _ => out.push(Section { label, chats: vec![chat.clone()] }),
        }
    }
    out
}

/// The mark in front of a row. Needing an answer beats working beats unread.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Mark {
    None,
    Unread,
    Working,
    NeedsYou,
}

/// The mark for a chat, given the newest status known for it (`idle`, `streaming`, `needs_input`, `error`).
pub fn mark(chat: &ChatSummary, status: Option<&str>) -> Mark {
    // The list says only that a chat runs; that it waits for a yes is in its place in the Inbox.
    let asks = || chat.inbox.as_ref().is_some_and(|i| i.state == "needs_you" && i.reason == "approval");
    let listed = || {
        if !chat.running {
            "idle"
        } else if asks() {
            "needs_input"
        } else {
            "streaming"
        }
    };
    match status.unwrap_or_else(listed) {
        "needs_input" => Mark::NeedsYou,
        "streaming" => Mark::Working,
        _ if chat.unread => Mark::Unread,
        _ => Mark::None,
    }
}

/// The same with what was heard since. That comes by session, and a chat may live in another one
/// than it began in.
pub fn mark_of(chat: &ChatSummary, heard: &std::collections::HashMap<String, String>) -> Mark {
    let session = if chat.session_id.is_empty() { &chat.id } else { &chat.session_id };
    mark(chat, heard.get(session).map(String::as_str))
}

#[cfg(test)]
mod tests {
    use super::*;
    use pretty_assertions::assert_eq;
    use serde_json::json;

    // 2026-03-11 (a Wednesday) 15:05 UTC.
    const NOW: i64 = 1_773_241_500_000;
    const HOUR: i64 = 3_600_000;

    fn chat(id: &str, at: i64, pinned: bool) -> ChatSummary {
        ChatSummary::from_json(&json!({"id": id, "title": id, "updatedAt": at, "pinned": pinned})).unwrap()
    }

    #[test]
    fn the_calendar_is_right() {
        assert_eq!(civil(0), (1970, 1, 1));
        assert_eq!(civil(local_day(NOW, 0)), (2026, 3, 11));
        assert_eq!(civil(19_782), (2024, 2, 29));
    }

    #[test]
    fn times_are_12_hour_and_get_shorter_with_age() {
        assert_eq!(when_label(NOW, NOW, 0), "3:05 PM");
        assert_eq!(when_label(NOW - 15 * HOUR, NOW, 0), "12:05 AM");
        assert_eq!(when_label(NOW - 3 * HOUR - 5 * 60_000, NOW, 0), "12:00 PM");
        assert_eq!(when_label(NOW - 16 * HOUR, NOW, 0), "Yesterday");
        assert_eq!(when_label(NOW - 2 * DAY_MS, NOW, 0), "Mon");
        assert_eq!(when_label(NOW - 6 * DAY_MS, NOW, 0), "Thu");
        assert_eq!(when_label(NOW - 7 * DAY_MS, NOW, 0), "Mar 4");
        assert_eq!(when_label(0, NOW, 0), "");
        // Seconds are read as seconds.
        assert_eq!(when_label(NOW / 1000, NOW, 0), "3:05 PM");
    }

    #[test]
    fn the_day_turns_at_local_midnight_not_utc() {
        // 15:05 UTC is 1:05 AM the next day at +10: something from 13:30 UTC was yesterday there.
        let offset = 10 * 3600;
        assert_eq!(when_label(NOW - 95 * 60_000, NOW, offset), "Yesterday");
        assert_eq!(when_label(NOW - 95 * 60_000, NOW, 0), "1:30 PM");
        assert_eq!(when_label(NOW, NOW, -5 * 3600), "10:05 AM");
    }

    #[test]
    fn sections_follow_the_phone() {
        let chats = vec![
            chat("old", NOW - 400 * DAY_MS, false),
            chat("today-early", NOW - 5 * HOUR, false),
            chat("pin-old", NOW - 30 * DAY_MS, true),
            chat("yesterday", NOW - 20 * HOUR, false),
            chat("today-late", NOW - HOUR, false),
            chat("week", NOW - 3 * DAY_MS, false),
            chat("month", NOW - 9 * DAY_MS, false),
            chat("feb", NOW - 20 * DAY_MS, false),
            chat("pin-new", NOW, true),
        ];
        let got: Vec<(String, Vec<String>)> = sections(&chats, NOW, 0).into_iter().map(|s| (s.label, s.chats.into_iter().map(|c| c.id).collect())).collect();
        let want: Vec<(String, Vec<String>)> = [
            ("Pinned", vec!["pin-new", "pin-old"]),
            ("Today", vec!["today-late", "today-early"]),
            ("Yesterday", vec!["yesterday"]),
            ("Previous 7 days", vec!["week"]),
            ("March", vec!["month"]),
            ("February", vec!["feb"]),
            ("February 2025", vec!["old"]),
        ]
        .into_iter()
        .map(|(l, c)| (l.to_owned(), c.into_iter().map(str::to_owned).collect()))
        .collect();
        assert_eq!(got, want);
        assert!(sections(&[], NOW, 0).is_empty());
    }

    #[test]
    fn marks_needing_an_answer_wins() {
        let mut c = chat("a", NOW, false);
        assert_eq!(mark(&c, None), Mark::None);
        c.unread = true;
        assert_eq!(mark(&c, None), Mark::Unread);
        assert_eq!(mark(&c, Some("streaming")), Mark::Working);
        assert_eq!(mark(&c, Some("needs_input")), Mark::NeedsYou);
        assert_eq!(mark(&c, Some("idle")), Mark::Unread);
        // As the server's list says it.
        let listed = |v| ChatSummary::from_json(&v).unwrap();
        assert_eq!(mark(&listed(json!({"id":"a","running":true,"inbox":{"state":"working","reason":"running","since":1}})), None), Mark::Working);
        assert_eq!(mark(&listed(json!({"id":"a","running":true,"inbox":{"state":"needs_you","reason":"approval","since":1}})), None), Mark::NeedsYou);
        c.running = true;
        assert_eq!(mark(&c, None), Mark::Working);
        // The newest status known beats the one the list came with.
        assert_eq!(mark(&c, Some("idle")), Mark::Unread);
    }

    #[test]
    fn what_a_chat_does_is_heard_under_the_session_it_moved_to() {
        let heard = [("s2".to_owned(), "needs_input".to_owned()), ("c".to_owned(), "streaming".to_owned())].into();
        let chat = |session: &str| ChatSummary { id: "c".into(), session_id: session.into(), ..ChatSummary::default() };
        assert_eq!([chat("s2"), chat(""), chat("s3")].map(|c| mark_of(&c, &heard)), [Mark::NeedsYou, Mark::Working, Mark::None]);
    }
}
