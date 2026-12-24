//! Links in an answer to an older chat, `hearth://chat/<chat>/<message>` (the server's
//! docs/old-chats.md): which addresses are one, and where in a chat a message stands.

use crate::again::Versions;
use crate::transcript::Block;
use crate::work::Row;

pub const GONE: &str = "That chat is gone";
pub const ELSEWHERE: &str = "That chat is in another profile";

/// A chat, at one of its messages when that is known.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ChatLink {
    pub chat: String,
    pub message: Option<String>,
}

/// The chat behind an address (both ids URL-encoded, the message may be missing), or `None` for
/// everything else.
pub fn chat_link(url: &str) -> Option<ChatLink> {
    const HEAD: &str = "hearth://chat/";
    let url = url.trim();
    let rest = url.get(..HEAD.len()).filter(|h| h.eq_ignore_ascii_case(HEAD)).map(|_| &url[HEAD.len()..])?;
    if rest.contains(['?', '#']) {
        return None;
    }
    let (chat, message) = rest.split_once('/').unwrap_or((rest, ""));
    if message.contains('/') {
        return None;
    }
    Some(ChatLink { chat: decoded(chat)?, message: if message.is_empty() { None } else { Some(decoded(message)?) } })
}

fn decoded(s: &str) -> Option<String> {
    let (mut out, mut bytes) = (Vec::with_capacity(s.len()), s.bytes());
    while let Some(b) = bytes.next() {
        let mut digit = || bytes.next().and_then(|d| char::from(d).to_digit(16));
        out.push(if b == b'%' { (digit()? * 16 + digit()?) as u8 } else { b });
    }
    String::from_utf8(out).ok().filter(|t| !t.trim().is_empty() && t.chars().count() <= 200 && !t.chars().any(char::is_control))
}

/// Where a message stands in its chat.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Place {
    /// In this row of the page.
    Row(usize),
    /// Among the steps of the work in this row.
    Step(usize),
    /// In a version of `message` that was replaced; `n` counts from the oldest.
    Older { message: String, n: usize },
}

/// Where the message of the stored entry `entry` stands. `None`: not in this chat, as far as it is here.
pub fn place(entry: &str, rows: &[Row], versions: &Versions) -> Option<Place> {
    if entry.is_empty() {
        return None;
    }
    let own = |r: &Row| matches!(r, Row::Item(i) if i.entry == entry);
    if let Some(at) = rows.iter().position(own) {
        return Some(Place::Row(at));
    }
    if let Some(at) = rows.iter().position(|r| matches!(r, Row::Work(w) if w.items.iter().any(|i| i.entry == entry))) {
        return Some(Place::Step(at));
    }
    rows.iter().find_map(|r| {
        let Row::Item(i) = r else { return None };
        if !matches!(i.block, Block::User { .. }) {
            return None;
        }
        let n = versions.older(&i.entry).iter().position(|was| was.iter().any(|x| x.entry == entry))?;
        Some(Place::Older { message: i.entry.clone(), n })
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::transcript::{Ending, Item, ItemRef};
    use crate::work::{Work, WorkState};

    #[test]
    fn an_address_of_a_chat_is_read_and_nothing_else_is() {
        let link = |c: &str, m: Option<&str>| Some(ChatLink { chat: c.into(), message: m.map(str::to_owned) });
        assert_eq!(chat_link("hearth://chat/c1/m1"), link("c1", Some("m1")));
        assert_eq!(chat_link(" HEARTH://chat/c1 "), link("c1", None));
        assert_eq!(chat_link("hearth://chat/c1/"), link("c1", None));
        assert_eq!(chat_link("hearth://chat/a%2Fb%20c/x%3A1+2"), link("a/b c", Some("x:1+2")));
        let long = format!("hearth://chat/{}", "a".repeat(201));
        for no in [
            "hearth://chat/",
            "hearth://chat",
            "hearth://app/c1",
            "hearth://chat//m1",
            "hearth://chat/c1/m1/x",
            "hearth://chat/c1?x=1",
            "hearth://chat/c1#x",
            "hearth://chat/%zz",
            "hearth://chat/%2",
            "hearth://chat/%0Aa",
            "hearth://chat/%ff",
            "https://chat/c1",
            "hearth:chat/c1",
            "\u{e9}earth://chat/c1",
            &long,
        ] {
            assert_eq!(chat_link(no), None, "{no}");
        }
    }

    fn item(entry: &str, person: bool) -> ItemRef {
        let block = if person { Block::User { text: entry.into(), images: vec![], files: vec![] } } else { Block::Text { text: entry.into(), ending: Ending::Open } };
        Item { key: entry.into(), block, live: false, entry: entry.into() }.into()
    }

    #[test]
    fn a_message_is_found_on_the_page_among_steps_and_in_an_older_version() {
        let mut versions = Versions::default();
        versions.took_out("mark", vec![item("q-old", true), item("a-old", false)]);
        versions.stands("q", 2, "mark");
        let work = Work { key: "w".into(), items: vec![item("s1", false), item("a", false)], state: WorkState::Done, before: 0 };
        let rows = [Row::Item(item("q", true)), Row::Work(work), Row::Item(item("a", false))];
        let at = |e: &str| place(e, &rows, &versions);
        assert_eq!(at("q"), Some(Place::Row(0)));
        assert_eq!(at("a"), Some(Place::Row(2)), "its words, not the step of the same message");
        assert_eq!(at("s1"), Some(Place::Step(1)));
        assert_eq!(at("a-old"), Some(Place::Older { message: "q".into(), n: 0 }));
        assert_eq!((at("other"), at("")), (None, None));
    }
}
