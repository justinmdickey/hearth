//! Live cards inside an answer (docs/backend/PROTOCOL.md, "Live cards in a chat"). The answer has an
//! ordinary `ui` block with the card's id in `live`; what is drawn there is the card, as long as
//! this chat has one with that id. The phone app is tested against the same file.

use std::borrow::Cow;
use std::collections::{HashMap, HashSet};

use serde_json::{json, Value};

use crate::json::JsonExt;
use crate::layout::Section;
use crate::live::{Line, Live, Reason};
use crate::rich::{self, Block as Rich};
use crate::rich_ui::Ui;
use crate::transcript::{Block, ItemRef};
use crate::work::Now;

pub const KEEP_HOME: &str = "Keep on Home";
pub const KEEP_PAGE: &str = "Keep on this page";
pub const KEPT_HOME: &str = "Kept on Home";
pub const KEPT_PAGE: &str = "Kept on this project’s page";
/// The question stands in the chat, like any other.
pub const ASKING: &str = "Needs your approval in this chat";
pub const NOT_KEPT: &str = "The card could not be kept";
pub const CHANGED_SINCE: &str = "It has changed again since then";
pub const SWITCH_ON: &str = "Switch on";
pub const SWITCH_OFF: &str = "Switch off";
pub const GONE: &str = "This live card is no longer kept";

/// What a step of the assistant left: the live card `id` of this chat.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Made {
    pub id: String,
    pub title: String,
}

/// `details` of the tool's result.
pub fn made(details: &Value) -> Option<Made> {
    if details.str_at("kind") != Some("live_card") {
        return None;
    }
    let id = details.str_at("id").filter(|i| !i.is_empty())?;
    Some(Made { id: id.to_owned(), title: details.str_at("title").map(crate::approval::visible).map(|t| t.trim().to_owned()).unwrap_or_default() })
}

/// A live card with its values of now.
#[derive(Clone, Debug, PartialEq)]
pub struct Card {
    pub id: String,
    pub title: String,
    pub ui: Ui,
    /// The same as it was sent.
    source: Value,
    /// `None`: a state this app does not know, drawn as the server wrote it.
    pub live: Option<Live>,
    /// Where it can be kept.
    pub home: bool,
    pub page: bool,
}

impl Card {
    /// `None`: it is gone, or nothing of it can be drawn. The block stands there as it was
    /// written then.
    pub fn from_json(v: &Value) -> Option<Card> {
        if v.get("live").and_then(|l| l.str_at("state")) == Some("removed") {
            return None;
        }
        let Section::Card { id, title, ui, live } = crate::layout::card(v)? else { return None };
        let whole = v.get("ui")?;
        let source = if live.is_some() { whole.get("children")?.get(0)? } else { whole }.clone();
        let may = |place: &str| v.get("keep").and_then(|k| k.bool_at(place)) == Some(true);
        Some(Card { id, title, ui: *ui, source, live, home: may("home"), page: may("page") })
    }

    /// It was made again in the same turn, so it is not drawn as a forgotten one. The server knows
    /// more than the title: the same source under another one.
    pub fn replaced(&self) -> bool {
        self.live.as_ref().is_some_and(|l| l.reason == Some(Reason::Replaced))
    }

    /// The words under it. In a chat only the server tells that its project is archived.
    pub fn line(&self, now: i64, connected: bool) -> Option<Line> {
        self.live.as_ref().map(|l| if l.reason == Some(Reason::Archived) { l.at_rest(now) } else { l.line(now, connected) })
    }
}

/// The live cards of one chat.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Cards {
    pub profile: String,
    pub all: HashMap<String, Card>,
    /// False: only what events said so far.
    pub loaded: bool,
}

impl Cards {
    pub fn from_json(v: &Value) -> Cards {
        let all = v.arr_at("cards").iter().filter_map(Card::from_json).map(|c| (c.id.clone(), c)).collect();
        Cards { profile: v.str_at("profile").unwrap_or("").to_owned(), all, loaded: true }
    }

    /// `chat.card`. It may come before the answer that has the card, so it is kept by its id.
    pub fn pushed(&mut self, frame: &Value) {
        let Some((id, card)) = frame.get("card").and_then(|c| Some((c.str_at("id")?, c))) else { return };
        if self.profile.is_empty() {
            self.profile = frame.str_at("profile").unwrap_or("").to_owned();
        }
        match Card::from_json(card) {
            Some(c) => self.all.insert(id.to_owned(), c),
            None => self.all.remove(id),
        };
    }
}

/// What became of keeping a card: it is there, or the person is asked first.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Kept {
    Asking,
    /// `rev` and `previous` of the layout or the page, for Undo, and whose page it is.
    There(Option<(i64, i64)>, Option<String>),
}

impl Kept {
    pub fn from_json(v: &Value) -> Kept {
        if v.bool_at("asking") == Some(true) {
            return Kept::Asking;
        }
        Kept::There(v.i64_at("rev").zip(v.i64_at("previous")), v.str_at("projectId").map(str::to_owned))
    }
}

/// The card a block of an answer names, if any.
pub fn id_of(ui: &Ui) -> Option<&str> {
    ui.root.props.get("live").and_then(Value::as_str).filter(|i| !i.is_empty())
}

/// Quick: could `text` have the block of a live card?
pub fn mentions(text: &str) -> bool {
    (text.contains("```") || text.contains("~~~")) && (text.contains("\"live\"") || text.contains("live="))
}

/// The ids of the cards in the blocks of `text`.
pub fn ids(text: &str) -> Vec<String> {
    fn walk(all: &[Rich], out: &mut Vec<String>) {
        for b in all {
            match b {
                Rich::Ui { block, .. } => out.extend(id_of(block).map(str::to_owned)),
                Rich::Details { body, .. } => walk(body, out),
                _ => {}
            }
        }
    }
    let mut out = Vec::new();
    if mentions(text) {
        walk(&rich::parse(text), &mut out);
    }
    out
}

/// `items` without the live cards that were made, and those of them that no answer of their turn
/// has: each once, at its last step, with how many of the items stand before it. A turn that still
/// goes on, or a saved copy that ends before the answer, may yet have it. One that was made again
/// later in the turn, under the same title, was not forgotten.
pub(crate) fn loose(items: &[ItemRef], now: Now) -> (Cow<'_, [ItemRef]>, Vec<(usize, ItemRef)>) {
    let is_card = |i: &ItemRef| matches!(i.block, Block::LiveCard(_));
    if !items.iter().any(is_card) {
        return (Cow::Borrowed(items), Vec::new());
    }
    let begins = |i: &ItemRef| matches!(i.block, Block::User { .. } | Block::Automation(_) | Block::Compacted { .. });
    let (mut kept, mut out) = (Vec::with_capacity(items.len()), Vec::new());
    let mut a = 0;
    while a < items.len() {
        let b = (a + 1..items.len()).find(|&i| begins(&items[i])).unwrap_or(items.len());
        let turn = &items[a..b];
        let answered = turn.iter().rfind(|i| !is_card(i)).is_some_and(|i| matches!(i.block, Block::Text { .. }));
        let open = b == items.len() && (now.running || now.waiting || now.saved && !answered);
        let mut had: HashSet<String> = turn.iter().filter_map(|i| if let Block::Text { text, .. } = &i.block { Some(ids(text)) } else { None }).flatten().collect();
        let (mut cards, mut later) = (Vec::new(), HashSet::new());
        let mut seen = HashSet::new();
        let before = kept.len();
        kept.extend(turn.iter().filter(|i| !is_card(i)).cloned());
        for (n, i) in turn.iter().enumerate().rev() {
            if let Block::LiveCard(made) = &i.block {
                let title = made.title.split_whitespace().collect::<Vec<_>>().join(" ").to_lowercase();
                let again = seen.insert(made.id.clone()) && !title.is_empty() && !later.insert(title);
                if !open && had.insert(made.id.clone()) && !again {
                    cards.push((before + turn[..n].iter().filter(|i| !is_card(i)).count(), i.clone()));
                }
            }
        }
        out.extend(cards.into_iter().rev());
        a = b;
    }
    (Cow::Owned(kept), out)
}

/// "As of Dec 25, 2026, 2:05 PM", the server's own words.
pub fn as_of(at: i64, offset_secs: i64) -> String {
    let (year, month, day) = crate::chat_list::civil(crate::chat_list::local_day(at, offset_secs));
    format!("As of {} {day}, {year}, {}", &crate::chat_list::MONTHS[month - 1][..3], crate::chat_list::clock_label(at, offset_secs))
}

/// `text` with the values that are shown now, and when they were true. The id goes: somewhere else
/// the block is only its words. `offset_at` is how far local time was from UTC then.
pub fn shown(text: &str, cards: &HashMap<String, Card>, offset_at: &dyn Fn(i64) -> i64) -> String {
    if cards.is_empty() || !mentions(text) {
        return text.to_owned();
    }
    let lines: Vec<&str> = text.split('\n').collect();
    let (mut out, mut i): (Vec<String>, usize) = (Vec::new(), 0);
    while i < lines.len() {
        let t = lines[i].trim();
        let fence = rich::fence(t);
        out.push(lines[i].to_owned());
        i += 1;
        let Some(f) = fence else { continue };
        let Some(end) = (i..lines.len()).find(|&j| f.closes(lines[j])) else {
            out.extend(lines[i..].iter().map(|l| (*l).to_owned()));
            break;
        };
        let body = lines[i..end].join("\n");
        let (tag, info) = f.info.split_once(' ').map_or((f.info, ""), |(a, b)| (a, b.trim()));
        let now = if tag.eq_ignore_ascii_case("details") {
            Some(shown(&body, cards, offset_at))
        } else if tag.eq_ignore_ascii_case("ui") {
            crate::rich_ui::parse(info, &body).and_then(|ui| cards.get(id_of(&ui)?)).and_then(|c| match &c.live {
                None => Some(c.source.to_string()),
                Some(l) => l.at.map(|at| json!({"type": "stack", "children": [c.source, {"type": "text", "text": as_of(at, offset_at(at))}]}).to_string()),
            })
        } else {
            None
        };
        out.push(now.unwrap_or(body));
        out.push(lines[end].to_owned());
        i = end + 1;
    }
    out.join("\n")
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::transcript::{Ending, Item, Step, StepState};
    use crate::work::{rows, Row};

    fn fixture() -> Value {
        serde_json::from_str(include_str!("../../../docs/fixtures/chat-cards.json")).unwrap()
    }
    fn answer(k: &str) -> String {
        fixture()["answers"][k].as_str().unwrap().to_owned()
    }
    fn cards() -> Cards {
        Cards::from_json(&fixture()["cards"])
    }
    const DISK: &str = "wgt_0000000000000001";
    const FERN: &str = "wgt_0000000000000002";
    const NEW_YORK: i64 = -5 * 3600;

    #[test]
    fn a_card_is_what_the_server_sent_of_it_and_a_deleted_one_is_none() {
        let f = fixture();
        let all = cards();
        assert!(all.loaded && all.profile == "personal" && all.all.len() == 2);
        assert_eq!((all.all[DISK].home, all.all[DISK].page, all.all[FERN].page), (true, true, false));
        assert_eq!(all.all[DISK].ui.root.kids.iter().map(|k| k.kind.as_str()).collect::<Vec<_>>(), ["stat", "chart"], "the line for older apps is not drawn");
        assert_eq!(Card::from_json(&f["states"]["removed"]), None);
        assert!(Cards::from_json(&f["none"]).all.is_empty());
        assert!(crate::projects::Features::from_json(&f["features"]).chat_cards);
    }

    #[test]
    fn events_may_come_first_and_a_deleted_card_goes() {
        let f = fixture();
        let mut all = Cards::default();
        all.pushed(&f["events"]["card"]);
        assert!(!all.loaded && all.all.contains_key(DISK) && all.profile == "personal");
        all.pushed(&json!({"card": f["states"]["removed"]}));
        assert!(all.all.is_empty());
    }

    #[test]
    fn the_words_under_a_card() {
        let f = fixture();
        for l in f.arr_at("lines") {
            let words = l.str_at("words").unwrap();
            let mut card = f["states"]["old"].clone();
            for k in ["state", "at", "error", "reason"] {
                card["live"][k] = l[k].clone();
            }
            let card = Card::from_json(&card).unwrap();
            let line = card.line(f["now"].as_i64().unwrap(), l["connected"] == true).unwrap();
            assert_eq!((line.words.as_str(), line.warns), (words, l["warns"] == true));
            let live = card.live.unwrap();
            assert_eq!((live.why(), live.rests()), (l.str_at("why"), l["rests"] == true), "{words}");
        }
    }

    #[test]
    fn a_block_names_its_card() {
        for (k, want) in fixture()["ids"].as_object().unwrap() {
            assert_eq!(json!(ids(&answer(k))), *want, "{k}");
        }
    }

    #[test]
    fn what_is_copied_has_the_values_of_now_their_time_and_no_id() {
        let all = cards().all;
        let now = |t: &str| shown(t, &all, &|_| NEW_YORK);
        assert_eq!(rich::parse(&now(&answer("one"))), rich::parse(fixture()["copied"].as_str().unwrap()));
        assert!(!now(&answer("one")).contains("wgt_"));
        for k in ["unknown", "plain", "forgot"] {
            assert_eq!(now(&answer(k)), answer(k), "{k}");
        }
        let folded = now(&format!("`````details More\n{}\n`````\nend", answer("one")));
        assert!(folded.contains("2:19 PM") && !folded.contains("2:05 PM, ") && folded.ends_with("`````\nend"), "{folded}");
        let open = answer("one").split("\n```\n").next().unwrap().to_owned();
        assert_eq!(now(&open), open, "not finished");
        assert!(crate::rich_copy::answer(&now(&answer("one"))).contains("As of Dec 25, 2026, 2:19 PM"));
    }

    fn item(key: &str, block: Block) -> ItemRef {
        Item { key: key.to_owned(), block, live: false, entry: key.to_owned() }.into()
    }
    fn user(key: &str) -> ItemRef {
        item(key, Block::User { text: "Show my disk".to_owned(), images: Vec::new(), files: Vec::new() })
    }
    fn step(n: u32, id: &str) -> [ItemRef; 2] {
        titled(n, id, if id == FERN { "Fern" } else { "Disk use" })
    }
    fn titled(n: u32, id: &str, title: &str) -> [ItemRef; 2] {
        let step = Step { call_id: n.to_string(), name: "live_card".to_owned(), args: Value::Null, state: StepState::Done, result: String::new(), at: (None, None) };
        [item(&format!("s{n}"), Block::Step(step)), item(&format!("live:{n}"), Block::LiveCard(Made { id: id.to_owned(), title: title.to_owned() }))]
    }
    fn says(key: &str, text: &str) -> ItemRef {
        item(key, Block::Text { text: text.to_owned(), ending: Ending::End })
    }
    fn drawn(items: &[&[ItemRef]], now: Now) -> Vec<String> {
        rows(&items.concat(), now).into_iter().map(|r| if let Row::Item(i) = r { i.key.clone() } else { "work".to_owned() }).collect()
    }

    #[test]
    fn a_card_that_was_not_pasted_stands_once_under_its_last_step() {
        let done = Now::default();
        let (u, forgot, pasted) = ([user("u")], [says("a", &answer("forgot"))], [says("a", &answer("one"))]);
        assert_eq!(drawn(&[&u, &step(1, DISK), &step(2, DISK), &forgot], done), ["u", "work", "live:2", "a"]);
        assert_eq!(drawn(&[&u, &step(1, DISK), &step(2, FERN), &forgot], done), ["u", "work", "live:1", "live:2", "a"]);
        assert_eq!(drawn(&[&u, &step(1, DISK), &pasted], done), ["u", "work", "a"]);
        assert_eq!(drawn(&[&u, &step(1, DISK), &[says("a", &answer("unknown"))]], done), ["u", "work", "live:1", "a"]);
        assert_eq!(drawn(&[&u, &step(1, DISK), &forgot, &[user("v")], &pasted], done), ["u", "work", "live:1", "a", "v", "a"], "pasted in another turn");
        assert_eq!(drawn(&[&u, &step(1, DISK)], done), ["u", "work", "live:1"]);
        assert_eq!(drawn(&[&u, &step(1, DISK)], Now { running: true, ..done }), ["u", "work"], "it may still come");
        let saved = Now { saved: true, ..done };
        assert_eq!(drawn(&[&u, &step(1, DISK)], saved), ["u", "work"]);
        assert_eq!(drawn(&[&u, &step(1, DISK), &forgot], saved), ["u", "work", "live:1", "a"]);
    }

    #[test]
    fn a_card_made_again_in_the_same_turn_is_not_a_forgotten_one() {
        let done = Now::default();
        let (u, forgot, pasted) = ([user("u")], [says("a", &answer("forgot"))], [says("a", &answer("one"))]);
        assert_eq!(drawn(&[&u, &titled(1, FERN, " disk  USE"), &step(2, DISK), &pasted], done), ["u", "work", "a"], "the later one is in the answer");
        assert_eq!(drawn(&[&u, &titled(1, FERN, "Disk use"), &step(2, DISK), &forgot], done), ["u", "work", "live:2", "a"], "and one of two that were both forgotten is drawn");
        assert_eq!(drawn(&[&u, &step(1, FERN), &step(2, DISK), &pasted], done), ["u", "work", "live:1", "a"], "another one has no successor");
        assert_eq!(drawn(&[&u, &step(1, DISK), &titled(2, FERN, "Disk use"), &pasted], done), ["u", "work", "live:2", "a"], "an earlier one is none either");
        assert_eq!(drawn(&[&u, &titled(1, FERN, ""), &titled(2, DISK, ""), &pasted], done), ["u", "work", "live:1", "a"], "no title says nothing");
        assert_eq!(drawn(&[&u, &titled(1, FERN, "Disk use"), &forgot, &[user("v")], &step(2, DISK), &pasted], done), ["u", "work", "live:1", "a", "v", "work", "a"], "made in another turn");
        let mut old = fixture()["states"]["old"].clone();
        (old["live"]["state"], old["live"]["reason"]) = (json!("off"), json!("replaced"));
        assert!(Card::from_json(&old).unwrap().replaced() && !cards().all[DISK].replaced());
    }

    #[test]
    fn the_tools_result_names_the_card_and_what_keeping_it_came_to() {
        let f = fixture();
        assert_eq!(made(&f["details"]), Some(Made { id: DISK.to_owned(), title: "Disk use".to_owned() }));
        assert_eq!(made(&json!({"kind": "page", "id": "x"})), None);
        assert_eq!(Kept::from_json(&f["kept"]), Kept::There(Some((5, 4)), None));
        assert_eq!(Kept::from_json(&json!({"place": "page", "projectId": "prj_1", "rev": 5, "previous": 4})), Kept::There(Some((5, 4)), Some("prj_1".to_owned())));
        assert_eq!(Kept::from_json(&f["asking"]), Kept::Asking);
        let mut t = crate::transcript::Transcript::from_entries(vec![json!({"type": "message", "id": "e", "message": {"role": "toolResult", "toolCallId": "a", "isError": false, "content": [], "details": f["details"]}})]);
        assert!(t.items().iter().any(|i| matches!(&i.block, Block::LiveCard(m) if m.id == DISK)));
        t = crate::transcript::Transcript::from_entries(vec![json!({"type": "message", "id": "e", "message": {"role": "toolResult", "toolCallId": "a", "isError": true, "content": [], "details": f["details"]}})]);
        assert!(!t.items().iter().any(|i| matches!(i.block, Block::LiveCard(_))), "it failed");
    }

    #[test]
    fn the_list_names_the_chat_of_a_card() {
        let f = fixture();
        let w = &crate::live::list(&json!({"widgets": [f["widget"]]}))[0];
        let r = &f["row"];
        assert_eq!((w.name(), w.about().as_str(), w.rests), (r.str_at("title").unwrap(), r.str_at("about").unwrap(), false));
        assert_eq!(w.line(f["now"].as_i64().unwrap(), true).words, r.str_at("line").unwrap());
    }
}
