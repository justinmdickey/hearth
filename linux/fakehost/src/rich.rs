//! What the cards in replies need from a server: invented files, three invented devices and the
//! ticks of a checklist, and a reply with each kind of block.

use std::collections::HashMap;

use axum::extract::{Path, Query, State};
use axum::http::{header, HeaderMap, StatusCode};
use axum::response::{IntoResponse, Redirect, Response};
use axum::Json;
use serde_json::{json, Value};

use super::{refuse, AppState, FakeHost, Sess};

#[derive(Default)]
pub(crate) struct Rich {
    lamp_off: bool,
    lamp_level: Option<i64>,
    heat: Option<f64>,
    /// Every action taken: (device, the body as it came).
    acts: Vec<(String, Value)>,
    fail_devices: u32,
    ticks: HashMap<String, Vec<bool>>,
    asked: Vec<String>,
}

/// The replies, by name: `Show <name>` streams one of them.
pub const REPLIES: &[(&str, &str)] = &[
    ("card", "Your booking:\n\n```card\nHotel: Harbour House\nCheck in: Fri, Jan 16\nNights: 3\nTotal: $420\n```\n\n- [x] Book the room\n- [ ] Pack the **charger**\n- [ ] Print the tickets\n\n> [!TIP]\n> The desk opens at 7 AM.\n\n> [!WARNING]\n> The bridge is closed on Sunday."),
    ("table", "| City | Days | Cost | Notes |\n|---|---:|---:|---|\n| Lisbon | 4 | $620 | Walk the old town early, before the trams fill up |\n| Porto | 2 | $310 | Port cellars, `book ahead` |\n| Faro | 3 | $450 | Boat to the [islands](https://example.com/islands) |\n| **Total** | 9 | $1,380 | |"),
    ("uneven", "A row with a cell too many:\n\n| Tent | Sleeps | Price |\n|---|---|---|\n| Fern 2 | 2 | $180 |\n| Oak 4 | 4 | $310 | sold out |\n| Moss 1 | 1 |\n\nWhere the power goes:\n\n| Room | Share |\n|---|---|\n| Kitchen | 42% |\n| Living room | 23% |\n| Bath | 17% |\n| Hall | 5% |\n\nThe tents:\n\n| Tent | Sleeps | Weight | Price |\n|---|---|---|---|\n| Fern | 2 | light | $180 |\n| Oak | 4 | heavy | $310 |\n| Moss | 1 | light | $95 |\n\nTrips:\n\n| Trip | Year |\n|---|---|\n| Coast | 2021 |\n| Hills | 2023 |\n| Lake | 2024 |"),
    ("bars", "```chart bar\nunit: GB\nref: 32 limit\n| Box | Used |\n|---|---|\n| Photos | 28 |\n| Music | 12.5 |\n| Backups | 41 |\n| Notes | 0.4 |\n```\n\n```chart bar\nunit: MWh\n| Month | Solar | Wind | Grid |\n|---|---|---|---|\n| Oct | 30 | 20 | 50 |\n| Nov | 22 | 31 | 47 |\n| Dec | 15 | 38 | 47 |\n```\n\n```chart bar stacked\nunit: %\n| Month | Solar | Wind | Grid |\n|---|---|---|---|\n| Oct | 30 | 20 | 50 |\n| Nov | 22 | 31 | 47 |\n| Dec | 15 | 38 | 47 |\n```"),
    ("line", "```chart line\nunit: °\nref: 20 target\n| Hour | Inside | Outside |\n|---|---|---|\n| 6 AM | 18 | 2 |\n| 9 AM | 19.5 | 4 |\n| 12 PM | 21 | 8 |\n| 3 PM | 21.5 | 9 |\n| 6 PM | 20.5 | 5 |\n| 9 PM | 20 | -1 |\n```"),
    ("level", "```chart line\nunit: kg\nref: 80 goal\n| Week | Weight |\n|---|---|\n| 1 | 82.4 |\n| 2 | 82.0 |\n| 3 | 82.1 |\n| 4 | 81.6 |\n| 5 | 81.3 |\n| 6 | 80.9 |\n```\n\n```chart line\nunit: bpm\n| Month | Resting heart rate |\n|---|---|\n| Sep | 61 |\n| Oct | 60 |\n| Nov | 60 |\n| Dec | 58 |\n```\n\n```chart line\nunit: kg\n| Day | Weight |\n|---|---|\n| Mon | 80.0 |\n| Tue | 80.1 |\n| Wed | 80.0 |\n```"),
    ("choices", "```choices\nWhich trail shall we take?\n- Lake loop\n- Ridge walk\n- Forest path\n```"),
    ("form", "```form Trip details\nname | text | Trip name | required | placeholder=Lake weekend\nseats | number | Seats | min=1 | max=6 | default=2\nstyle | choice | Pace | required | options=Slow, Normal, Fast | default=Normal\nextras | multi | Extras | options=Breakfast, Bikes, Guide\nday | date | Start\nleave | time | Leave at | default=09:30\npets | toggle | Bring the dog\nsubmit: Plan it\n```"),
    ("weather", "```weather\nplace: Springfield\nunits: F, mph, in\nupdated: 2026-01-16T08:50\nnow: 41 | partly-cloudy | feels 36 | wind 12 | humidity 78\nhour: 2026-01-16T09:00 | 41 | cloudy\nhour: 2026-01-16T10:00 | 43 | cloudy\nhour: 2026-01-16T11:00 | 46 | partly-cloudy\nhour: 2026-01-16T12:00 | 48 | sunny\nhour: 2026-01-16T13:00 | 50 | sunny\nhour: 2026-01-16T14:00 | 51 | sunny\nhour: 2026-01-16T15:00 | 50 | rainy | 40\nhour: 2026-01-16T16:00 | 47 | rainy | 70\nday: 2026-01-16 | 34 | 51 | sunny\nday: 2026-01-17 | 38 | 47 | rainy | 0.4\nday: 2026-01-18 | 25 | 33 | snowy | 1.2\n```"),
    ("map", "```map\nplace: Harbour House\naddress: 12 Quay Street, Springfield\nnote: Ring twice\n```\n\n```map\nfrom: Springfield Station\nto: Harbour House\ndistance: 2.4 mi\nduration: 9 min\nmode: drive\n```"),
    ("timeline", "```timeline Move day\n8:00 AM | Van arrives | Two movers and a trolley\n11:30 AM | Keys at the new place\n4:00 PM | Boxes unpacked | Kitchen first\n```\n\n```compare Two bikes\nRoad | Gravel\nWeight | 8.1 kg | 9.4 kg\nTires | 28 mm | 42 mm\nPrice | $1,900 | $2,100\npick: Gravel\n```"),
    ("steps", "```steps Change the filter\n1. Turn the tap off | It is under the sink, turn it right\n2. Unscrew the housing | Have a bowl ready\n3. Fit the new one | Hand tight is enough\n```\n\n```gauge Memory\nlabel: In use\nvalue: 26\nmax: 32\nunit: GB\nthreshold: 24\n```\n\n````details How it works\nThe filter holds back **sand** and rust.\n\n- Lasts six months\n- Costs $12\n````"),
    ("diff", "```diff src/lib.rs\n fn add(a: i32, b: i32) -> i32 {\n-    a - b\n+    // Both, at last.\n+    a + b\n }\n```\n\n```sources\nField guide to birds | https://example.com/birds | Second edition\nNotes of the walk | files/notes/walk.txt\n```\n\nThe area is $A = \\pi r^2$, and\n\n$$\nx = \\frac{-b \\pm \\sqrt{b^2 - 4ac}}{2a}\n$$"),
    ("pictures", "![A garden at dusk](files/pictures/garden.png)\n\n[walk.txt](files/notes/walk.txt)\n\n![Not there](files/pictures/none.png)"),
    ("audio", "```audio\ntitle: Voice note\nsrc: files/sound/note.wav\nduration: 0:02\n```"),
    ("device", "```device\nentity: light.desk\n```\n\n```device\nentity: climate.hall\n```\n\n```device\nentity: lock.front\n```"),
    ("calc", "```calc\nBill = slider 10 to 200, start 48\nPeople = stepper 1 to 12, start 2\nEach pays: ${Bill * 1.2 / People}\nTip: ${Bill * 0.2}\n```"),
    ("layout", "```ui\n{\"type\":\"stack\",\"children\":[{\"type\":\"grid\",\"children\":[{\"type\":\"stat\",\"label\":\"Visitors\",\"value\":\"1,284\",\"delta\":\"12% this week\",\"trend\":\"up\"},{\"type\":\"stat\",\"label\":\"Errors\",\"value\":\"3\",\"level\":\"error\"},{\"type\":\"meter\",\"label\":\"Disk\",\"value\":72,\"unit\":\"%\"},{\"type\":\"meter\",\"shape\":\"ring\",\"label\":\"Battery\",\"value\":64,\"unit\":\"%\",\"level\":\"success\"}]},{\"type\":\"notice\",\"level\":\"warning\",\"title\":\"Certificate\",\"text\":\"It ends in 9 days.\"},{\"type\":\"card\",\"title\":\"Order\",\"children\":[{\"type\":\"pairs\",\"items\":[{\"label\":\"Flour\",\"value\":\"$4\"},{\"label\":\"Yeast\",\"value\":\"$2\"}],\"total\":{\"label\":\"Total\",\"value\":\"$6\"}},{\"type\":\"tags\",\"items\":[\"baking\",\"weekend\"]}]},{\"type\":\"tabs\",\"tabs\":[{\"title\":\"Plan\",\"children\":[{\"type\":\"list\",\"ordered\":true,\"items\":[{\"text\":\"Mix\",\"detail\":\"10 minutes\"},\"Rest\"]}]},{\"title\":\"Costs\",\"children\":[{\"type\":\"text\",\"text\":\"About **$6** a loaf.\"}]}]},{\"type\":\"section\",\"title\":\"More\",\"collapsed\":true,\"children\":[\"Hidden until opened.\"]},{\"type\":\"choices\",\"id\":\"size\",\"prompt\":\"How big?\",\"options\":[\"Small\",\"Large\"],\"multi\":true},{\"type\":\"button\",\"label\":\"Bake it\",\"send\":\"Start the bake\"}]}\n```"),
    ("words", "Here they are:\n\n```ui\n{\"type\":\"stack\",\"children\":[{\"type\":\"text\",\"text\":\"**7 garden plans** on the shelf, `3` of them new.\"},{\"type\":\"table\",\"columns\":[\"Plan\",\"Beds\",\"Last change\"],\"rows\":[[\"Herbs\",\"2\",\"Today\"],[\"Roses\",\"4\",\"Monday\"]]},{\"type\":\"grid\",\"children\":[{\"type\":\"stat\",\"label\":\"Beds\",\"value\":\"6\"},{\"type\":\"stat\",\"label\":\"Empty\",\"value\":\"2\"}]}]}\n```\n\nShall I go on?"),
    ("dashboard", "```ui\n{\"type\": \"stack\", \"children\": [{\"type\": \"grid\", \"children\": [{\"type\": \"stat\", \"label\": \"Distance\", \"value\": \"412\", \"unit\": \"mi\", \"delta\": \"38 more than last week\", \"trend\": \"up\"}, {\"type\": \"stat\", \"label\": \"Rides\", \"value\": \"9\", \"unit\": \"\", \"delta\": \"2 fewer\", \"trend\": \"down\"}, {\"type\": \"stat\", \"label\": \"Climb\", \"value\": \"6,120\", \"unit\": \"ft\", \"delta\": \"About the same\", \"trend\": \"flat\"}, {\"type\": \"stat\", \"label\": \"Best day\", \"value\": \"74\", \"unit\": \"mi\", \"delta\": \"Saturday\", \"trend\": \"flat\"}]}, {\"type\": \"grid\", \"children\": [{\"type\": \"card\", \"title\": \"Miles a day\", \"children\": [{\"type\": \"chart\", \"kind\": \"bar\", \"labels\": [\"Mon\", \"Tue\", \"Wed\", \"Thu\", \"Fri\", \"Sat\", \"Sun\"], \"series\": [{\"name\": \"Miles\", \"values\": [42, 0, 58, 61, 33, 74, 44]}], \"unit\": \"mi\"}]}, {\"type\": \"card\", \"title\": \"Pace\", \"children\": [{\"type\": \"chart\", \"kind\": \"line\", \"labels\": [\"Mon\", \"Wed\", \"Thu\", \"Fri\", \"Sat\", \"Sun\"], \"series\": [{\"name\": \"Road\", \"values\": [17.1, 17.8, 18.2, 16.9, 18.8, 18.1]}, {\"name\": \"Trail\", \"values\": [11.2, 12.1, 11.7, 12.6, 12.2, 13]}]}]}, {\"type\": \"card\", \"title\": \"Next up\", \"children\": [{\"type\": \"timeline\", \"events\": [{\"when\": \"9 AM\", \"title\": \"Coffee ride\", \"detail\": \"Easy, 20 miles\"}, {\"when\": \"2 PM\", \"title\": \"Tires\", \"detail\": \"Front one is worn\"}, {\"when\": \"Sunday\", \"title\": \"Ridge loop\"}]}]}]}, {\"type\": \"table\", \"columns\": [\"Day\", \"Route\", \"Miles\", \"Climb\", \"Pace\", \"Wind\"], \"rows\": [[\"Mon\", \"Lake loop\", 42, 610, 17.1, \"Light\"], [\"Wed\", \"Ridge\", 58, 1480, 17.8, \"Strong\"], [\"Thu\", \"River\", 61, 240, 18.2, \"None\"]]}]}\n```"),
    ("board", "```ui\n{\"type\":\"board\",\"title\":\"Releases\",\"rows\":[{\"title\":\"Recipe box\",\"status\":\"ready\",\"version\":\"1.4.0\",\"detail\":\"Shopping list\",\"send\":\"Ship Recipe box 1.4.0\"},{\"title\":\"Star atlas\",\"status\":\"deployed\",\"version\":\"2.0.1\"},{\"title\":\"Field guide\",\"status\":\"next\",\"detail\":\"Bird calls\"}],\"footer\":\"Checked 9 AM\"}\n```"),
    ("broken", "Before it.\n\n```ui\n{\"type\":\"nothing-known\",\"x\":[1,2\n```\n\nAfter it."),
    ("guide", "The hut opens in **May**, and the path to it is dry by then. Take the early bus.\n\n> [!TIP]\n> Book the bunk by the window, see [the hut's page](https://example.com/hut).\n\n````details What to bring\nLess than you think:\n\n- Food for two days\n  - Bread and cheese\n  - Coffee\n- A warm layer\n````\n\nThe last bus back leaves at 6 PM, so be at the gate a little before."),
    ("week", "Here is a plan for the week. Nothing takes longer than an hour, and Thursday uses up what is left.\n\n```ui Dinners\n{\"type\": \"grid\", \"children\": [{\"type\": \"card\", \"title\": \"Monday\", \"children\": [{\"type\": \"text\", \"text\": \"**Lemon chicken**\"}, {\"type\": \"text\", \"text\": \"Roast it with the potatoes; both take 45 minutes.\"}, {\"type\": \"tags\", \"items\": [\"45 min\", \"Oven\"]}]}, {\"type\": \"card\", \"title\": \"Tuesday\", \"children\": [{\"type\": \"text\", \"text\": \"**Bean tacos**\"}, {\"type\": \"text\", \"text\": \"Use the last of the tortillas.\"}, {\"type\": \"tags\", \"items\": [\"20 min\", \"Meatless\"]}]}, {\"type\": \"card\", \"title\": \"Wednesday\", \"children\": [{\"type\": \"text\", \"text\": \"**Tomato soup**\"}, {\"type\": \"text\", \"text\": \"Freeze half of it for next week.\"}, {\"type\": \"tags\", \"items\": [\"30 min\", \"One pot\"]}]}, {\"type\": \"card\", \"title\": \"Thursday\", \"children\": [{\"type\": \"text\", \"text\": \"**Leftovers**\"}, {\"type\": \"text\", \"text\": \"Chicken in the soup works well.\"}, {\"type\": \"tags\", \"items\": [\"10 min\"]}]}, {\"type\": \"card\", \"title\": \"Friday\", \"children\": [{\"type\": \"text\", \"text\": \"**Pizza night**\"}, {\"type\": \"text\", \"text\": \"Start the dough in the morning.\"}, {\"type\": \"tags\", \"items\": [\"Oven\", \"Everyone helps\"]}]}, {\"type\": \"card\", \"title\": \"Saturday\", \"children\": [{\"type\": \"text\", \"text\": \"**Grilled fish**\"}, {\"type\": \"text\", \"text\": \"Buy it the same day.\"}, {\"type\": \"tags\", \"items\": [\"25 min\", \"Outside\"]}]}]}\n```\n\nHow long each one keeps you in the kitchen:\n\n```ui\n{\"type\": \"stack\", \"children\": [{\"type\": \"tabs\", \"tabs\": [{\"title\": \"Mon\", \"children\": [{\"type\": \"chart\", \"kind\": \"bar\", \"unit\": \"min\", \"labels\": [\"Prep\", \"Cook\", \"Clean up\"], \"series\": [{\"name\": \"Minutes\", \"values\": [10, 45, 10]}]}, {\"type\": \"notice\", \"level\": \"info\", \"text\": \"The oven is on for an hour.\"}]}, {\"title\": \"Tue\", \"children\": [{\"type\": \"chart\", \"kind\": \"bar\", \"unit\": \"min\", \"labels\": [\"Prep\", \"Cook\", \"Clean up\"], \"series\": [{\"name\": \"Minutes\", \"values\": [10, 10, 5]}]}, {\"type\": \"notice\", \"level\": \"info\", \"text\": \"Quick one.\"}]}, {\"title\": \"Wed\", \"children\": [{\"type\": \"chart\", \"kind\": \"bar\", \"unit\": \"min\", \"labels\": [\"Prep\", \"Cook\", \"Clean up\"], \"series\": [{\"name\": \"Minutes\", \"values\": [10, 30, 5]}]}, {\"type\": \"notice\", \"level\": \"info\", \"text\": \"One pot.\"}]}, {\"title\": \"Thu\", \"children\": [{\"type\": \"chart\", \"kind\": \"bar\", \"unit\": \"min\", \"labels\": [\"Prep\", \"Cook\", \"Clean up\"], \"series\": [{\"name\": \"Minutes\", \"values\": [2, 8, 5]}]}, {\"type\": \"notice\", \"level\": \"info\", \"text\": \"Nothing to buy.\"}]}, {\"title\": \"Fri\", \"children\": [{\"type\": \"chart\", \"kind\": \"bar\", \"unit\": \"min\", \"labels\": [\"Prep\", \"Cook\", \"Clean up\"], \"series\": [{\"name\": \"Minutes\", \"values\": [30, 15, 20]}]}, {\"type\": \"notice\", \"level\": \"info\", \"text\": \"Dough by 9 AM.\"}]}, {\"title\": \"Sat\", \"children\": [{\"type\": \"chart\", \"kind\": \"bar\", \"unit\": \"min\", \"labels\": [\"Prep\", \"Cook\", \"Clean up\"], \"series\": [{\"name\": \"Minutes\", \"values\": [10, 15, 10]}]}, {\"type\": \"notice\", \"level\": \"info\", \"text\": \"Light the grill at 5 PM.\"}]}]}, {\"type\": \"stack\", \"row\": true, \"children\": [{\"type\": \"stat\", \"label\": \"Dinners\", \"value\": \"6\"}, {\"type\": \"stat\", \"label\": \"Cooking\", \"value\": \"2:03\", \"unit\": \"h\"}, {\"type\": \"stat\", \"label\": \"To buy\", \"value\": \"14\", \"unit\": \"things\"}]}]}\n```\n\nShall I write the shopping list?"),
];

/// Tabs: as many as fit in one layout, and more than that. Only on being asked.
const TABS: &[(&str, &str)] = &[
    ("eight tabs", "Every day has its own page:\n\n```ui A week away\n{\"type\": \"tabs\", \"tabs\": [{\"title\": \"Monday\", \"children\": [{\"type\": \"text\", \"text\": \"What to do for **monday**, in one or two lines.\"}, {\"type\": \"tags\", \"items\": [\"Outside\", \"2 h\"]}]}, {\"title\": \"Tuesday\", \"children\": [{\"type\": \"text\", \"text\": \"What to do for **tuesday**, in one or two lines.\"}, {\"type\": \"tags\", \"items\": [\"Outside\", \"2 h\"]}]}, {\"title\": \"Wednesday\", \"children\": [{\"type\": \"text\", \"text\": \"What to do for **wednesday**, in one or two lines.\"}, {\"type\": \"tags\", \"items\": [\"Outside\", \"2 h\"]}]}, {\"title\": \"Thursday\", \"children\": [{\"type\": \"text\", \"text\": \"What to do for **thursday**, in one or two lines.\"}, {\"type\": \"tags\", \"items\": [\"Outside\", \"2 h\"]}]}, {\"title\": \"Friday\", \"children\": [{\"type\": \"text\", \"text\": \"What to do for **friday**, in one or two lines.\"}, {\"type\": \"tags\", \"items\": [\"Outside\", \"2 h\"]}]}, {\"title\": \"Saturday\", \"children\": [{\"type\": \"text\", \"text\": \"What to do for **saturday**, in one or two lines.\"}, {\"type\": \"tags\", \"items\": [\"Outside\", \"2 h\"]}]}, {\"title\": \"Sunday\", \"children\": [{\"type\": \"text\", \"text\": \"What to do for **sunday**, in one or two lines.\"}, {\"type\": \"tags\", \"items\": [\"Outside\", \"2 h\"]}]}, {\"title\": \"Packing list\", \"children\": [{\"type\": \"text\", \"text\": \"What to do for **packing list**, in one or two lines.\"}, {\"type\": \"tags\", \"items\": [\"Outside\", \"2 h\"]}]}]}\n```"),
    ("ten tabs", "The same with the rest of it:\n\n```ui A week away\n{\"type\": \"tabs\", \"tabs\": [{\"title\": \"Monday\", \"children\": [{\"type\": \"text\", \"text\": \"What to do for **monday**, in one or two lines.\"}, {\"type\": \"tags\", \"items\": [\"Outside\", \"2 h\"]}]}, {\"title\": \"Tuesday\", \"children\": [{\"type\": \"text\", \"text\": \"What to do for **tuesday**, in one or two lines.\"}, {\"type\": \"tags\", \"items\": [\"Outside\", \"2 h\"]}]}, {\"title\": \"Wednesday\", \"children\": [{\"type\": \"text\", \"text\": \"What to do for **wednesday**, in one or two lines.\"}, {\"type\": \"tags\", \"items\": [\"Outside\", \"2 h\"]}]}, {\"title\": \"Thursday\", \"children\": [{\"type\": \"text\", \"text\": \"What to do for **thursday**, in one or two lines.\"}, {\"type\": \"tags\", \"items\": [\"Outside\", \"2 h\"]}]}, {\"title\": \"Friday\", \"children\": [{\"type\": \"text\", \"text\": \"What to do for **friday**, in one or two lines.\"}, {\"type\": \"tags\", \"items\": [\"Outside\", \"2 h\"]}]}, {\"title\": \"Saturday\", \"children\": [{\"type\": \"text\", \"text\": \"What to do for **saturday**, in one or two lines.\"}, {\"type\": \"tags\", \"items\": [\"Outside\", \"2 h\"]}]}, {\"title\": \"Sunday\", \"children\": [{\"type\": \"text\", \"text\": \"What to do for **sunday**, in one or two lines.\"}, {\"type\": \"tags\", \"items\": [\"Outside\", \"2 h\"]}]}, {\"title\": \"Packing list\", \"children\": [{\"type\": \"text\", \"text\": \"What to do for **packing list**, in one or two lines.\"}, {\"type\": \"tags\", \"items\": [\"Outside\", \"2 h\"]}]}, {\"title\": \"Budget\", \"children\": [{\"type\": \"text\", \"text\": \"What to do for **budget**, in one or two lines.\"}, {\"type\": \"tags\", \"items\": [\"Outside\", \"2 h\"]}]}, {\"title\": \"Getting there\", \"children\": [{\"type\": \"text\", \"text\": \"What to do for **getting there**, in one or two lines.\"}, {\"type\": \"tags\", \"items\": [\"Outside\", \"2 h\"]}]}]}\n```"),
];

/// The reply `Show <name>` gets.
pub(crate) fn reply(text: &str) -> Option<&'static str> {
    // An answer to a card.
    if text.contains("```json\n{\"hearth\":") {
        return Some("Noted.");
    }
    let name = text.trim().strip_prefix("Show ")?;
    REPLIES.iter().chain(TABS).chain(&ACTS).find(|r| r.0 == name).map(|r| r.1)
}

fn base64(bytes: &[u8]) -> String {
    const SIGNS: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(bytes.len().div_ceil(3) * 4);
    for part in bytes.chunks(3) {
        let n = part.iter().chain([0, 0].iter()).take(3).fold(0usize, |n, b| n << 8 | usize::from(*b));
        (0..4).for_each(|i| out.push(if i <= part.len() { SIGNS[n >> (18 - 6 * i) & 63] as char } else { '=' }));
    }
    out
}

impl FakeHost {
    /// Adds the chat `chat-rich`: every reply of [`REPLIES`], each after its question.
    pub fn add_rich_chat(&self) {
        let mut g = self.inner.lock().unwrap();
        g.sessions.insert("chat-rich".to_owned(), Sess { title: "Cards and charts".to_owned(), profile: "personal".to_owned(), status: "idle".to_owned(), ..Sess::default() });
        g.order.push("chat-rich".to_owned());
        for (name, text) in REPLIES {
            g.add_entry("chat-rich", "user", &format!("Show {name}"), None);
            g.add_entry("chat-rich", "assistant", text, Some("stop"));
        }
    }

    /// Adds the chat `chat-pieces`: replies with the newer parts of a layout (values that are set,
    /// drawings, lanes, marks, timers). The same invented replies the phone is tested with.
    pub fn add_pieces_chat(&self) {
        let mut g = self.inner.lock().unwrap();
        g.sessions.insert("chat-pieces".to_owned(), Sess { title: "Plans and figures".to_owned(), profile: "personal".to_owned(), status: "idle".to_owned(), ..Sess::default() });
        g.order.push("chat-pieces".to_owned());
        for (name, text) in PIECES {
            g.add_entry("chat-pieces", "user", &format!("Show {name}"), None);
            g.add_entry("chat-pieces", "assistant", &from_now(text), Some("stop"));
        }
    }

    /// Adds the chat `chat-acts`: replies that are answered in place. Also the phone's samples.
    pub fn add_acts_chat(&self) {
        let mut g = self.inner.lock().unwrap();
        g.sessions.insert("chat-acts".to_owned(), Sess { title: "Things to answer".to_owned(), profile: "personal".to_owned(), status: "idle".to_owned(), ..Sess::default() });
        g.order.push("chat-acts".to_owned());
        for (name, text) in ACTS {
            g.add_entry("chat-acts", "user", &format!("Show {name}"), None);
            g.add_entry("chat-acts", "assistant", text, Some("stop"));
        }
    }

    /// Adds the chat `chat-long` with this many stored messages of every kind: cards, code, lists,
    /// pictures (sent and shown) and plain words.
    pub fn add_mixed_chat(&self, entries: usize) {
        let photo = base64(&garden(640, 360));
        let mut g = self.inner.lock().unwrap();
        g.sessions.insert("chat-long".to_owned(), Sess { title: "A long chat".to_owned(), profile: "personal".to_owned(), status: "idle".to_owned(), ..Sess::default() });
        g.order.push("chat-long".to_owned());
        for n in 0..entries {
            let turn = n / 2;
            if n % 2 == 0 {
                g.add_entry("chat-long", "user", &format!("Question {turn}: what comes next, and how long does it take?"), None);
                if turn % 12 == 5 {
                    let s = g.sessions.get_mut("chat-long").unwrap();
                    let content = s.entries.last_mut().unwrap()["message"]["content"].as_array_mut().unwrap();
                    content.push(json!({"type": "image", "data": photo, "mimeType": "image/png"}));
                }
                continue;
            }
            let code: String = (0..30).map(|l| format!("    let step_{l} = plan.step({l}).unwrap_or_default(); // number {l}\n")).collect();
            let text = match turn % 4 {
                0 => REPLIES[turn / 4 % REPLIES.len()].1.to_owned(),
                1 => format!("Answer {turn}. Put this in `plan.rs`:\n\n```rust\nfn plan() {{\n{code}}}\n```\n\nRun it once."),
                2 => format!("Answer {turn}, as a list:\n\n1. First do **this**\n2. Then that\n3. Then wait\n\nThat is all of it."),
                _ => format!("Answer {turn}. {}", "It takes about **two hours**, give or take, and the `timer` tells you when. ".repeat(6)),
            };
            g.add_entry("chat-long", "assistant", &text, Some("stop"));
        }
    }

    /// Every action a device was given: (device, the body as it came).
    pub fn device_acts(&self) -> Vec<(String, Value)> {
        self.inner.lock().unwrap().rich.acts.clone()
    }

    /// The next `n` calls about devices fail.
    pub fn fail_devices(&self, n: u32) {
        self.inner.lock().unwrap().rich.fail_devices = n;
    }

    /// The files that were asked for, with a token, in order.
    pub fn files_asked(&self) -> Vec<String> {
        self.inner.lock().unwrap().rich.asked.clone()
    }
}

fn refusal(code: StatusCode, error: &str, message: &str) -> Response {
    (code, Json(json!({"error": error, "message": message}))).into_response()
}

pub(crate) async fn file(State((st, _)): State<AppState>, headers: HeaderMap, Path(path): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    st.lock().unwrap().rich.asked.push(path.clone());
    let (kind, bytes) = match path.as_str() {
        "pictures/garden.png" => ("image/png", garden(960, 540)),
        "sound/note.wav" => ("audio/wav", tone()),
        "notes/walk.txt" => ("text/plain", b"Out at nine, back by noon.\n".to_vec()),
        "notes/a b#1.txt" => ("text/plain", b"odd name".to_vec()),
        "pictures/moved.png" => return Redirect::temporary("/api/files/pictures/garden.png").into_response(),
        "sound/gone.wav" => return refusal(StatusCode::GONE, "gone", "Deleted"),
        _ => return refusal(StatusCode::NOT_FOUND, "not_found", "No such file"),
    };
    ([(header::CONTENT_TYPE, kind)], bytes).into_response()
}

fn state_of(r: &Rich, entity: &str) -> Option<Value> {
    Some(match entity {
        "light.desk" => {
            let (on, level) = (!r.lamp_off, r.lamp_level.unwrap_or(60));
            json!({"entity_id": entity, "domain": "light", "name": "Desk lamp", "state": if on {"on"} else {"off"}, "display": if on {format!("On, {level}%")} else {"Off".to_owned()}, "available": true, "readonly": false,
                "controls": [{"type":"toggle","on":on},{"type":"slider","key":"brightness","label":"Brightness","min":0,"max":100,"step":5,"unit":"%","value":level,"action":"set_brightness","field":"brightness_pct"}], "details": []})
        }
        "climate.hall" => {
            let heat = r.heat.unwrap_or(20.5);
            json!({"entity_id": entity, "domain": "climate", "name": "Hall heating", "state": "heat", "display": format!("Heating to {heat}°"), "available": true, "readonly": false,
                "controls": [{"type":"stepper","key":"temperature","label":"Target","min":15,"max":25,"step":0.5,"unit":"°","value":heat,"action":"set_temperature","field":"temperature"},
                    {"type":"buttons","buttons":[{"label":"Eco","action":"eco"},{"label":"Away","action":"away"}]}],
                "details": [{"label":"Now","value":"19.5°"},{"label":"Humidity","value":"44%"}]})
        }
        "lock.front" => json!({"entity_id": entity, "domain": "lock", "name": "Front door", "state": "locked", "display": "Locked", "available": true, "readonly": true, "readonly_reason": "safety", "controls": [], "details": []}),
        _ => return None,
    })
}

pub(crate) async fn device(State((st, _)): State<AppState>, headers: HeaderMap, Path(entity): Path<String>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    if g.rich.fail_devices > 0 {
        g.rich.fail_devices -= 1;
        return refusal(StatusCode::BAD_GATEWAY, "ha_unavailable", "The home server does not answer");
    }
    state_of(&g.rich, &entity).map(|s| Json(s).into_response()).unwrap_or_else(|| refusal(StatusCode::NOT_FOUND, "not_found", "No such device"))
}

pub(crate) async fn device_act(State((st, _)): State<AppState>, headers: HeaderMap, Path(entity): Path<String>, Json(body): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let mut g = st.lock().unwrap();
    g.rich.acts.push((entity.clone(), body.clone()));
    if g.rich.fail_devices > 0 {
        g.rich.fail_devices -= 1;
        return (StatusCode::BAD_GATEWAY, "not json").into_response();
    }
    match (entity.as_str(), body["action"].as_str().unwrap_or("")) {
        ("light.desk", "turn_on") => g.rich.lamp_off = false,
        ("light.desk", "turn_off") => g.rich.lamp_off = true,
        ("light.desk", "set_brightness") => g.rich.lamp_level = body["data"]["brightness_pct"].as_i64(),
        ("climate.hall", "set_temperature") => g.rich.heat = body["data"]["temperature"].as_f64(),
        ("climate.hall", "eco" | "away") => {}
        _ => return refusal(StatusCode::FORBIDDEN, "forbidden", "This device can't do that"),
    }
    let state = state_of(&g.rich, &entity);
    Json(json!({"ok": true, "state": state})).into_response()
}

pub(crate) async fn checks(State((st, _)): State<AppState>, headers: HeaderMap, Query(q): Query<HashMap<String, String>>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let from = format!("{}|", q.get("session").cloned().unwrap_or_default());
    let g = st.lock().unwrap();
    let found: serde_json::Map<String, Value> = g.rich.ticks.iter().filter_map(|(k, v)| Some((k.strip_prefix(&from)?.to_owned(), json!(v)))).collect();
    Json(json!({ "checks": found })).into_response()
}

pub(crate) async fn set_check(State((st, _)): State<AppState>, headers: HeaderMap, Json(b): Json<Value>) -> Response {
    if let Some(r) = refuse(&st, &headers) {
        return r;
    }
    let (Some(session), Some(entry), Some(list), Some(index), Some(checked)) = (b["session"].as_str(), b["entry"].as_str(), b["list"].as_u64(), b["index"].as_u64(), b["checked"].as_bool()) else {
        return refusal(StatusCode::BAD_REQUEST, "bad_request", "Something is missing");
    };
    let mut g = st.lock().unwrap();
    let marks = g.rich.ticks.entry(format!("{session}|{entry}:{list}")).or_default();
    let index = index.min(500) as usize;
    if marks.len() <= index {
        marks.resize(index + 1, false);
    }
    marks[index] = checked;
    Json(json!({"ok": true})).into_response()
}

/// Two seconds of a soft tone.
fn tone() -> Vec<u8> {
    let rate = 8000u32;
    let samples: Vec<u8> = (0..rate * 2).flat_map(|i| (((i as f32 * 330.0 * std::f32::consts::TAU / rate as f32).sin() * 6000.0) as i16).to_le_bytes()).collect();
    let mut v = b"RIFF".to_vec();
    v.extend((36 + samples.len() as u32).to_le_bytes());
    v.extend(b"WAVEfmt ");
    v.extend(16u32.to_le_bytes());
    v.extend([1, 0, 1, 0]);
    v.extend(rate.to_le_bytes());
    v.extend((rate * 2).to_le_bytes());
    v.extend([2, 0, 16, 0]);
    v.extend(b"data");
    v.extend((samples.len() as u32).to_le_bytes());
    v.extend(samples);
    v
}

/// An invented evening: a sky, a low sun and two hills, as a PNG (not compressed).
fn garden(w: u32, h: u32) -> Vec<u8> {
    let mut raw = Vec::with_capacity((h * (w * 3 + 1)) as usize);
    for y in 0..h {
        raw.push(0);
        for x in 0..w {
            let (fx, fy) = (x as f32 / w as f32, y as f32 / h as f32);
            let far = 0.62 - 0.10 * (fx * 5.0).sin();
            let near = 0.78 + 0.07 * (fx * 7.0 + 1.0).cos();
            let sun = ((fx - 0.68).powi(2) * 3.1 + (fy - 0.46).powi(2)).sqrt() < 0.09;
            let c: [f32; 3] = if fy > near {
                [24.0, 44.0, 34.0]
            } else if fy > far {
                [48.0, 74.0, 66.0]
            } else if sun {
                [250.0, 214.0, 140.0]
            } else {
                [60.0 + 170.0 * fy, 70.0 + 90.0 * fy, 120.0]
            };
            raw.extend(c.map(|v| v as u8));
        }
    }
    let mut z = vec![0x78, 0x01];
    let mut pieces = raw.chunks(65535).peekable();
    while let Some(p) = pieces.next() {
        z.push(u8::from(pieces.peek().is_none()));
        z.extend((p.len() as u16).to_le_bytes());
        z.extend((!(p.len() as u16)).to_le_bytes());
        z.extend(p);
    }
    let (mut a, mut b) = (1u32, 0u32);
    for v in &raw {
        a = (a + u32::from(*v)) % 65521;
        b = (b + a) % 65521;
    }
    z.extend(((b << 16) | a).to_be_bytes());
    let mut out = b"\x89PNG\r\n\x1a\n".to_vec();
    let mut head = w.to_be_bytes().to_vec();
    head.extend(h.to_be_bytes());
    head.extend([8, 2, 0, 0, 0]);
    for (kind, data) in [(b"IHDR", &head), (b"IDAT", &z), (b"IEND", &Vec::new())] {
        out.extend((data.len() as u32).to_be_bytes());
        let mut body = kind.to_vec();
        body.extend(data);
        let mut crc = !0u32;
        for v in &body {
            crc ^= u32::from(*v);
            for _ in 0..8 {
                crc = (crc >> 1) ^ (0xEDB8_8320 & (0u32.wrapping_sub(crc & 1)));
            }
        }
        out.extend(body);
        out.extend((!crc).to_be_bytes());
    }
    out
}

/// The reply about moments, which is written for noon on June 1, 2026: moved so that this is now.
fn from_now(text: &str) -> String {
    let now = crate::connectors::now();
    [("2026-06-13", 12 * 86_400), ("2026-06-01T14:14:30Z", 8070), ("2026-06-01T12:09:42Z", 582), ("2026-06-01T11:55:00Z", -300)].iter().fold(text.to_owned(), |t, (written, after)| {
        let at = crate::inbox::iso(now + after * 1000);
        t.replace(written, if written.len() == 10 { &at[..10] } else { &at })
    })
}

/// The replies of `chat-acts`, by name.
pub const ACTS: [(&str, &str); 10] = [
    ("order", include_str!("../../../app/src/test/resources/fixtures/ui-act/order.md")),
    ("packing", include_str!("../../../app/src/test/resources/fixtures/ui-act/packing.md")),
    ("budget", include_str!("../../../app/src/test/resources/fixtures/ui-act/budget.md")),
    ("details", include_str!("../../../app/src/test/resources/fixtures/ui-act/details.md")),
    ("questions", include_str!("../../../app/src/test/resources/fixtures/ui-act/questions.md")),
    ("chart", include_str!("../../../app/src/test/resources/fixtures/ui-act/chart.md")),
    ("bars", include_str!("../../../app/src/test/resources/fixtures/ui-act/bars.md")),
    ("cities", include_str!("../../../app/src/test/resources/fixtures/ui-act/cities.md")),
    ("ticks", include_str!("../../../app/src/test/resources/fixtures/ui-act/ticks.md")),
    ("tune", include_str!("../../../app/src/test/resources/fixtures/ui-act/tune.md")),
];

/// The replies of `chat-pieces`, by name.
pub const PIECES: [(&str, &str); 12] = [
    ("workout", include_str!("../../../app/src/test/resources/fixtures/ui-pieces/workout.md")),
    ("budget", include_str!("../../../app/src/test/resources/fixtures/ui-pieces/budget.md")),
    ("garden", include_str!("../../../app/src/test/resources/fixtures/ui-pieces/garden.md")),
    ("tip", include_str!("../../../app/src/test/resources/fixtures/ui-pieces/tip.md")),
    ("vacuums", include_str!("../../../app/src/test/resources/fixtures/ui-pieces/vacuums.md")),
    ("running", include_str!("../../../app/src/test/resources/fixtures/ui-pieces/running.md")),
    ("planets", include_str!("../../../app/src/test/resources/fixtures/ui-pieces/planets.md")),
    ("heatpump", include_str!("../../../app/src/test/resources/fixtures/ui-pieces/heatpump.md")),
    ("controls", include_str!("../../../app/src/test/resources/fixtures/ui-pieces/controls.md")),
    ("fits", include_str!("../../../app/src/test/resources/fixtures/ui-pieces/fits.md")),
    ("moments", include_str!("../../../app/src/test/resources/fixtures/ui-pieces/moments.md")),
    ("asked", include_str!("../../../app/src/test/resources/fixtures/ui-pieces/asked.md")),
];
