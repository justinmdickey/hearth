//! The blocks of a reply, read the same way as on the phone: the cases are the phone's own
//! (`Release18ParsersTest`, `ReplyParserTest`, `GaugeTest`, `BoardTest`, `ChartRefTest`,
//! `Release192Test`, `StreamingTest`), and the layout that once broke it is its own fixture.

use hearth_core::markdown::MdBlock;
use hearth_core::rich::{parse, visible, Block, Callout};
use hearth_core::rich_blocks::*;
use hearth_core::{rich_calc, rich_json, rich_tex, rich_ui};
use pretty_assertions::assert_eq;

fn one(md: &str) -> Block {
    let mut b = parse(md);
    assert_eq!(b.len(), 1, "{md}\n{b:?}");
    b.remove(0)
}
fn fence(name: &str, body: &str) -> String {
    format!("```{name}\n{body}\n```")
}
fn is_code(b: &Block) -> bool {
    matches!(b, Block::Md(MdBlock::Code { .. }))
}
fn all_code(name: &str, bodies: &[&str]) {
    for b in bodies {
        assert!(is_code(&one(&fence(name, b))), "{name}: {b}");
    }
}
macro_rules! get {
    ($e:expr, $p:pat => $v:expr) => {
        match $e {
            $p => $v,
            other => panic!("not what was expected: {other:?}"),
        }
    };
}
fn text(s: &str) -> String {
    s.to_owned()
}

// ---- fences and ordinary text ----

#[test]
fn fences_take_backticks_or_tildes_and_close_on_the_same_mark_and_length() {
    assert!(matches!(one("~~~choices\n- a\n- b\n~~~"), Block::Choices { .. }));
    let (summary, body) = get!(one("````details More\nHere is code:\n```kotlin\nval x = 1\n```\nend\n````"), Block::Details { summary, body } => (summary, body));
    assert_eq!(summary, "More");
    assert!(body.iter().any(is_code));
    assert!(is_code(&one("```choices\n- a\n- b")));
    let lang = get!(one("````text\n```choices\n- a\n- b\n```\n````"), Block::Md(MdBlock::Code { lang, .. }) => lang);
    assert_eq!(lang, "text");
}

#[test]
fn ordinary_text_is_untouched_and_the_order_is_kept() {
    let b = parse("Night saver wins.\n\n| a | b |\n|---|---|\n| 1 | 2 |\n\n```chart bar\n| a | b |\n|-|-|\n| x | 1 |\n| y | 2 |\n```\n\nDone.");
    assert!(matches!(b.as_slice(), [Block::Md(MdBlock::Para(_)), Block::Table(_), Block::Chart(_), Block::Md(MdBlock::Para(_))]), "{b:?}");
    let src = "# Title\n\n1. one\n2. two\n\n> a quote\n\n---\n\n```rust\nfn main() {}\n```\nand *more*";
    let same: Vec<Block> = hearth_core::markdown::parse(src).into_iter().map(Block::Md).collect();
    assert_eq!(parse(src), same);
}

#[test]
fn garbage_never_stops_the_reader_and_unknown_names_are_code() {
    assert!(is_code(&one("```wat\nx\n```")));
    let names = ["mermaid", "chart bar", "card", "calc", "artifact", "choices", "form", "map", "weather", "audio", "device", "details", "diff", "timeline", "compare", "steps", "gauge", "board", "sources", "ui"];
    let bodies =
        ["", "|", "||\n||", ":", "::", "-", "- ", "a|b|c|d|e", "🙂: 🙂 | 🙂", "submi", "ref:", "unit:", "ref: -", "ref: 1.", "{", "<", "<a", "<a b=\"", "{\"type\":", "1.", "99999999999999999999. a", "\u{0}", "é = slider 1 to 2\n{é}"];
    for b in bodies {
        parse(b);
        for n in names {
            parse(&fence(n, b));
            parse(&format!("```{n}\n{b}"));
        }
    }
    for s in ["```", "$$", "$", "![](", "[](files/", "> [!", "- [ ]", "\\", "| a |\n|-|\n", "> [!NOTE]", "$$$", "[é](files/é)", "`"] {
        parse(s);
    }
}

#[test]
fn tables_keep_words_and_line_up_numbers() {
    let t = get!(one("| Plan | Year |\n|---|--:|\n| **Flex** | $1,240 |\n| Night | $1,145 |"), Block::Table(t) => t);
    assert_eq!(t.right, [false, true]);
    assert_eq!((t.rows[0][0].text.as_str(), t.rows[0][0].markup.as_str()), ("Flex", "<b>Flex</b>"));
    let t = get!(one("| a | b | c |\n|---|---|---|\n| 1 \\| 2 |"), Block::Table(t) => t);
    assert_eq!((t.rows[0].len(), t.rows[0][0].text.as_str()), (3, "1 | 2"));
    assert!(matches!(one("a | b"), Block::Md(MdBlock::Para(_))));
    assert!(matches!(one("| a | b |\n| x | y |"), Block::Md(MdBlock::Para(_))));
}

#[test]
fn checklists_count_from_the_top_and_skip_code() {
    let lists = |s: &str| parse(s).into_iter().filter_map(|b| if let Block::Checklist { index, items } = b { Some((index, items)) } else { None }).collect::<Vec<_>>();
    let l = lists("- [x] one\n- [ ] two\n\ntext\n\n- [ ] three");
    assert_eq!(l.iter().map(|l| l.0).collect::<Vec<_>>(), [0, 1]);
    assert_eq!(l[0].1, [(text("one"), true), (text("two"), false)]);
    assert_eq!(lists("- [ ] a\n- [x] b\n\n```\n- [ ] in code\n```\n\n- [ ] c").len(), 2);
    assert!(lists("- a\n- b").is_empty());
}

#[test]
fn callouts() {
    assert_eq!(one("> [!WARNING]\n> Passport expires in May."), Block::Callout(Callout::Warning, text("Passport expires in May.")));
    assert_eq!(one("> [!note] inline text"), Block::Callout(Callout::Note, text("inline text")));
    assert!(matches!(one("> [!BOGUS]\n> x"), Block::Md(MdBlock::Quote(_))));
    assert!(matches!(one("> plain quote"), Block::Md(MdBlock::Quote(_))));
}

#[test]
fn formulas_and_money() {
    assert!(matches!(one("$$M = P \\frac{r}{1+r}$$"), Block::Math(_)));
    assert!(matches!(one("$$\nx^2 + y^2\n$$"), Block::Math(_)));
    assert!(is_code(&one("$$\\bogus{x}$$")));
    assert!(matches!(one("$$ never closed"), Block::Md(MdBlock::Para(_))));
    assert_eq!(rich_tex::in_text("so $x^2 + a_1$ here"), "so x²+a₁ here");
    for money in ["costs $5 and $10 today", "$165 a year, $1,145 total", "`$x$`"] {
        assert_eq!(rich_tex::in_text(money), money);
    }
    let n = rich_tex::parse("\\sqrt{a^2+b^2} = \\frac{1}{2}\\pi").unwrap();
    assert!(n.iter().any(|n| matches!(n, rich_tex::Tex::Root(..))) && n.iter().any(|n| matches!(n, rich_tex::Tex::Frac(..))));
    for bad in ["x^", "{x", "x}", "", "x^1^2"] {
        assert_eq!(rich_tex::parse(bad), None, "{bad}");
    }
    assert_eq!(rich_tex::parse(&"{".repeat(1900)), None);
    assert_eq!(rich_tex::parse(&"^{".repeat(900)), None);
}

#[test]
fn pictures_and_files_only_from_the_files_folder() {
    let b = parse("Here.\n\n![Birthday invite](files/invite.png)\n\n[guests.csv](files/guests.csv)");
    assert_eq!(b[1], Block::Picture { alt: text("Birthday invite"), path: text("invite.png") });
    assert_eq!(b[2], Block::File { name: text("guests.csv"), path: text("guests.csv") });
    for s in ["![x](https://evil.example/a.png)", "![x](files/../secret.png)", "[x](files//abs)", "[x](http://a.b/c)", "see [a](files/a.txt) now", "words\n![x](files/a.png)"] {
        assert!(matches!(one(s), Block::Md(MdBlock::Para(_))), "{s}");
    }
}

#[test]
fn diagrams_pages_and_cards() {
    assert_eq!(one("```mermaid\nflowchart TD\nA-->B\n```"), Block::Mermaid(text("flowchart TD\nA-->B")));
    let title = |s: &str| get!(one(s), Block::Artifact { title, .. } => title);
    assert_eq!(title("```artifact Cabin cost splitter\n<p>hi</p>\n```"), "Cabin cost splitter");
    assert_eq!(title("```artifact\n<p>x</p>\n```"), "Page");
    assert!(is_code(&one("```mermaid\n\n```")) && is_code(&one("```artifact T\n\n```")) && is_code(&one("```artifact T\n<p>unclosed")));
    let pair = |a: &str, b: &str| (text(a), text(b));
    assert_eq!(one("```card\nPayment: $347.99 a month\nInterest: $2,879\n```"), Block::Card(vec![pair("Payment", "$347.99 a month"), pair("Interest", "$2,879")]));
    all_code("card", &["no colon here", "", ": x"]);
}

// ---- choices and forms ----

#[test]
fn choices_and_the_ones_that_break_a_rule() {
    let c = get!(one(&fence("choices", "Which day suits you?\n- Tuesday 3 PM\n- Wednesday 10 AM\n- Friday 9 AM")), Block::Choices { block, .. } => block);
    assert_eq!((c.question.as_deref(), c.options.len()), (Some("Which day suits you?"), 3));
    let long = format!("- a\n- {}", "x".repeat(61));
    all_code("choices", &["- only one", "- 1\n- 2\n- 3\n- 4\n- 5", "Q?\n- a\n- b\nsecond line", "- a\n- A", &long]);
}

#[test]
fn a_question_is_live_until_the_person_speaks() {
    let o = [text("Tuesday 3 PM"), text("Friday 9 AM")];
    assert_eq!(choice_state(&o, None), ChoiceState::Live);
    assert_eq!(choice_state(&o, Some(" friday 9 am ")), ChoiceState::Picked(1));
    assert_eq!(choice_state(&o, Some("something else")), ChoiceState::Locked);
}

const TRIP: &str = "destination | text | Destination | required | placeholder=Where to?\nnights | number | Nights | min=1 | max=30 | step=1 | default=3\nstart | date | Start date | default=2026-12-24\nleave | time | Leave at | default=08:30\nseat | choice | Seat | options=Window, Aisle, No preference | default=Window\nextras | multi | Extras | options=Bags, Meal, Lounge | default=Bags, Meal\nflex | toggle | Flexible dates | default=off\nsubmit: Book it";

fn a_form(info: &str, body: &str) -> Form {
    get!(one(&fence(&format!("form {info}"), body)), Block::Form { block, .. } => block)
}
fn values(v: &[&str]) -> Values {
    v.iter().map(|s| text(s)).collect()
}

#[test]
fn the_contracts_form() {
    let f = a_form("Trip details", TRIP);
    assert_eq!((f.title.as_str(), f.submit.as_str(), f.fields.len()), ("Trip details", "Book it", 7));
    assert!(f.fields[0].required && f.fields[0].placeholder.as_deref() == Some("Where to?"));
    assert_eq!((f.fields[1].min, f.fields[1].max), (Some(1.0), Some(30.0)));
    assert_eq!(initial_values(&f), values(&["", "3", "2026-12-24", "08:30", "Window", "Bags,Meal", "false"]));
    let bare = a_form("", "a | text | A");
    assert_eq!((bare.title.as_str(), bare.submit.as_str()), ("Form", "Submit"));
}

#[test]
fn a_form_sends_exactly_the_contracts_message_and_reads_it_back() {
    let f = a_form("Trip details", TRIP);
    let v = values(&["Lisbon", "4", "2026-12-24", "08:30", "Window", "Bags,Meal", "false"]);
    let expected = "Trip details submitted:\n- Destination: Lisbon\n- Nights: 4\n- Start date: 2026-12-24\n- Leave at: 08:30\n- Seat: Window\n- Extras: Bags, Meal\n- Flexible dates: no\n\n```json\n{\"hearth\":\"form\",\"id\":\"e17:0\",\"title\":\"Trip details\",\"values\":{\"destination\":\"Lisbon\",\"nights\":4,\"start\":\"2026-12-24\",\"leave\":\"08:30\",\"seat\":\"Window\",\"extras\":[\"Bags\",\"Meal\"],\"flex\":false}}\n```";
    assert_eq!(form_answer(&f, "e17:0", &v), expected);
    let (shown, id) = split_form_answer(expected).unwrap();
    assert_eq!(id, "e17:0");
    assert!(shown.ends_with("- Flexible dates: no") && !shown.contains("json"));
    assert_eq!(answer_values(&f, expected), Some(v));
    assert_eq!(shown_text(expected), shown);
    let other = "just a message with ```json\n{\"a\":1}\n```";
    assert_eq!((split_form_answer(other), shown_text(other)), (None, text(other)));
}

#[test]
fn blanks_decimals_and_line_breaks_in_the_answer() {
    let f = a_form("", "t | text | Note\nn | number | Amount\nd | date | Day\nc | choice | Pick | options=a, b\nm | multi | Many | options=x, y\nz | toggle | On");
    let a = form_answer(&f, "e1:0", &values(&["line one\nline two", "2.50", "", "", "", "true"]));
    for part in ["- Note: line one line two", "- Amount: 2.5\n", "- Day: (blank)", "- Pick: (blank)", "- Many: none", "- On: yes", "\"t\":\"line one\\nline two\"", "\"n\":2.5", "\"d\":null", "\"c\":null", "\"m\":[]", "\"z\":true"] {
        assert!(a.contains(part), "{part} in {a}");
    }
    assert_eq!(answer_values(&f, &a).unwrap(), values(&["line one\nline two", "2.5", "", "", "", "true"]));
}

#[test]
fn sending_waits_for_what_must_be_filled_in() {
    let f = a_form("", "a | text | A | required\nb | multi | B | required | options=x, y\nn | number | N | required | min=1 | max=5");
    assert!(!can_submit(&f, &initial_values(&f)));
    assert!(!can_submit(&f, &values(&["hi", "x", "9"])));
    assert!(can_submit(&f, &values(&["hi", "x", "3"])));
}

#[test]
fn forms_that_break_a_rule_are_code() {
    let many = (1..=13).map(|i| format!("f{i} | text | F{i}")).collect::<Vec<_>>().join("\n");
    all_code(
        "form",
        &[
            "destination | text",
            "seat | choice | Seat",
            "n | number | N | options=a,b",
            "a | text | A\na | text | B",
            "submit: Go\na | text | A",
            "a | text | A | required | required",
            "A | text | A",
            "a | colour | A",
            "a | toggle | A | required",
            "n | number | N | min=5 | max=1",
            "n | number | N | default=9 | max=5",
            "d | date | D | default=2026-13-40",
            "t | time | T | default=25:00",
            "c | choice | C | options=a, b | default=z",
            "a | text | A | wat=1",
            "",
            &many,
        ],
    );
}

// ---- map, weather, audio, device ----

fn a_map(body: &str) -> MapCard {
    get!(one(&fence("map", body)), Block::Map(m) => m)
}

#[test]
fn places_and_routes() {
    let p = a_map("Place: Café Central\nAddress: Herrengasse 14, Vienna\nLat: 48.2104\nLng: 16.3664\nNote: Closed Mondays");
    assert_eq!(map_url(&p), "https://www.google.com/maps/search/?api=1&query=48.2104%2C16.3664");
    assert_eq!(map_url(&a_map("Place: Café Central\nAddress: Herrengasse 14")), "https://www.google.com/maps/search/?api=1&query=Caf%C3%A9%20Central%2C%20Herrengasse%2014");
    // The phone's own addresses, letter for letter.
    let route = |more: &str| map_url(&a_map(&format!("From: Vienna\nTo: Salzburg\nDistance: 295 km\nDuration: 2 h 50 min\n{more}")));
    assert_eq!(route("Mode: drive"), "https://www.google.com/maps/dir/?api=1&origin=Vienna&destination=Salzburg&travelmode=driving");
    assert!(route("Mode: walk").ends_with("=walking") && route("Mode: bike").ends_with("=bicycling") && route("Mode: transit").ends_with("=transit"));
    assert!(route("FromLat: 1\nFromLng: 2").contains("origin=1%2C2"));
}

#[test]
fn maps_that_break_a_rule_are_code() {
    let lines = [
        "Note: nothing",
        "Place: A\nFrom: B\nTo: C",
        "From: A",
        "Place: A\nLat: 1",
        "Place: A\nLat: 91\nLng: 0",
        "Place: A\nLat: 1\nLng: 181",
        "Place: A\nColour: red",
        "From: A\nTo: B\nMode: fly",
        "From: A\nTo: B\nLat: 1\nLng: 1",
        "Place: A\nPlace: B",
    ];
    all_code("map", &lines);
}

#[test]
fn weather_blocks() {
    let w = "Place: Vienna, Austria\nUnits: F, mph, in\nUpdated: 2026-12-19T09:00\nNow: 41 | cloudy | feels 36 | wind 12 | humidity 78\nHour: 2026-12-19T10:00 | 42 | cloudy | 10\nHour: 2026-12-19T11:00 | 43 | partly-cloudy | 5\nHour: 2026-12-19T12:00 | 44 | clear | 0\nDay: 2026-12-19 | 35 | 44 | rain | 0.12\nDay: 2026-12-20 | 33 | 41 | snow | 0.30";
    let w = get!(one(&fence("weather", w)), Block::Weather(w) => w);
    let now = w.now.unwrap();
    assert_eq!((w.place.as_str(), w.metric, now.temp, now.feels, now.humidity), ("Vienna, Austria", false, 41.0, Some(36.0), Some(78.0)));
    assert_eq!((w.hours.len(), w.hours[0].rain, w.days.len(), w.days[0].amount), (3, Some(10.0), 2, Some(0.12)));
    assert!(matches!(one(&fence("weather", "Place: Graz\nUnits: C, km/h, mm\nNow: 3 | mist")), Block::Weather(w) if w.metric));
    let many = format!("Place: A\nUnits: F, mph, in\n{}", (1..=49).map(|i| format!("Hour: 2026-12-19T{:02}:00 | 1 | clear", i % 24)).collect::<Vec<_>>().join("\n"));
    all_code(
        "weather",
        &[
            "Units: F, mph, in\nNow: 1 | clear",
            "Place: A\nNow: 1 | clear",
            "Place: A\nUnits: K, mph, in\nNow: 1 | clear",
            "Place: A\nUnits: F, mph, in",
            "Place: A\nUnits: F, mph, in\nNow: hot | clear",
            "Place: A\nUnits: F, mph, in\nHour: 2026-12-19T10:00 | 1 | clear",
            "Place: A\nUnits: F, mph, in\nDay: 2026-13-01 | 1 | 2 | rain",
            &many,
        ],
    );
}

#[test]
fn audio_and_devices() {
    let a = get!(one(&fence("audio", "Title: Morning briefing\nSrc: files/briefing.mp3\nDuration: 0:42")), Block::Audio(a) => a);
    assert_eq!((a.title.as_str(), a.path.as_str(), a.duration.as_deref()), ("Morning briefing", "briefing.mp3", Some("0:42")));
    assert!(matches!(one(&fence("audio", "Src: files/audio/a.wav")), Block::Audio(a) if a.title == "a.wav"));
    all_code("audio", &["Title: x", "Src: other/a.mp3", "Src: files/../a.mp3", "Src: files/a.mp3?x=1", "Src: https://x/files/a.mp3", "Src: files/a.txt", "Src: files/a.mp3\nColour: red", "Src: files/a.mp3\nDuration: soon"]);
    let d = get!(one(&fence("device", "Entity: light.kitchen\nName: Kitchen light")), Block::Device(d) => d);
    assert_eq!((d.entity.as_str(), d.name.as_deref()), ("light.kitchen", Some("Kitchen light")));
    all_code("device", &["Name: x", "Entity: Light.kitchen", "Entity: kitchen", "Entity: light.kitchen\nColour: red"]);
}

// ---- charts ----

fn a_chart(info: &str, body: &str) -> Chart {
    get!(one(&fence(&format!("chart {info}"), body)), Block::Chart(c) => c)
}
const TWO: &str = "| a | b |\n|---|---|\n| x | 1 |\n| y | 2 |";

#[test]
fn charts_with_several_series_stacks_and_gaps() {
    let c = a_chart("bar stacked", "unit: $ thousand\n| Month | Food | Rent | Fun |\n|---|---|---|---|\n| Oct | 1.2 | 2.0 | 0.4 |\n| Nov | 1.4 | - | |");
    assert!(c.stacked && c.unit == "$ thousand" && c.series.len() == 3);
    assert_eq!((c.series[0].values[1], c.series[1].values[1], c.series[2].values[1]), (Some(1.4), None, None));
    assert!(!a_chart("bar", TWO).stacked && !a_chart("line stacked", TWO).stacked);
    let c = a_chart("bar", "| Plan | Year |\n|---|---|\n| Fixed | 1310 |\n| Flex | $1,240 |");
    assert_eq!((c.labels, c.series[0].values.clone()), (values(&["Fixed", "Flex"]), vec![Some(1310.0), Some(1240.0)]));
}

#[test]
fn a_chart_that_cannot_be_drawn_shows_its_table() {
    let wide = "| a | 1 | 2 | 3 | 4 | 5 | 6 | 7 |\n|---|---|---|---|---|---|---|---|\n| x | 1 | 1 | 1 | 1 | 1 | 1 | 1 |\n| y | 1 | 1 | 1 | 1 | 1 | 1 | 1 |";
    for (kind, body) in [("bar wat", TWO), ("pie", TWO), ("bar", "| a | b |\n|---|---|\n| x | 1 |"), ("bar", "| a | b |\n|---|---|\n| x | 1 |\n| y | many |"), ("bar", wide)] {
        assert!(matches!(one(&fence(&format!("chart {kind}"), body)), Block::Table(_)), "{kind}");
    }
    all_code("chart bar", &["not a table"]);
}

#[test]
fn chart_units_and_the_line_to_measure_against() {
    let reference = |body: &str| a_chart("line", &format!("{body}\n{TWO}")).reference;
    assert_eq!(reference("ref: 32 limit"), Some((32.0, text("limit"))));
    assert_eq!(reference("ref: -2 low"), Some((-2.0, text("low"))));
    for order in ["unit: GB\nref: 16", "ref: 16\nunit: GB"] {
        let c = a_chart("bar", &format!("{order}\n{TWO}"));
        assert_eq!((c.unit.as_str(), c.reference), ("GB", Some((16.0, String::new()))));
    }
    assert_eq!(a_chart("line", &format!("\n  UNIT : ms\n{TWO}")).unit, "ms");
    assert_eq!(a_chart("bar", TWO).reference, None);
    for bad in ["ref: lots", "ref", "ref: 32 limit extra words that run long past the label limit here"] {
        assert!(is_code(&one(&fence("chart bar", &format!("{bad}\n{TWO}")))), "{bad}");
    }
    assert_eq!([with_unit(16.0, "GB"), with_unit(34.0, "%"), with_unit(12.0, "ms"), with_unit(16.0, "")], ["16 GB", "34%", "12 ms", "16"]);
}

#[test]
fn a_layouts_chart_takes_its_line_as_a_number_or_with_words() {
    let node = |r: &str| rich_ui::parse("", &format!(r#"{{"type":"chart","kind":"line","labels":["a","b"],"series":[{{"name":"s","values":[1,null]}}],"ref":{r}}}"#)).map(|u| u.root.chart().unwrap());
    assert_eq!(node("32").unwrap().reference, Some((32.0, String::new())));
    assert_eq!(node(r#"{"value":32,"label":"limit"}"#).unwrap().reference, Some((32.0, text("limit"))));
    assert_eq!(node("null").unwrap().reference, None);
    assert_eq!(node("null").unwrap().series[0].values, [Some(1.0), None]);
    for bad in ["\"32 GB\"", r#"{"value":"lots"}"#, "[32]", "true"] {
        assert_eq!(node(bad), None, "{bad}");
    }
}

// ---- diff, timeline, compare, steps, sources, board, gauge ----

#[test]
fn details_hold_text_but_not_another_details() {
    let (summary, body) = get!(one("````details More about the warranty\nCovers **2 years**.\n\n- Excludes water\n\n```details\nx\n```\n````"), Block::Details { summary, body } => (summary, body));
    assert_eq!(summary, "More about the warranty");
    assert!(matches!(body.as_slice(), [Block::Md(MdBlock::Para(_)), Block::Md(MdBlock::List { .. }), Block::Md(MdBlock::Code { .. })]));
    assert!(matches!(one("```details\nbody\n```"), Block::Details { summary, .. } if summary == "Details"));
    all_code("details x", &[""]);
}

#[test]
fn a_diffs_lines_are_told_apart_by_their_start() {
    use DiffKind::*;
    let d = get!(one(&fence("diff src/app.py", "diff --git a b\nindex 1..2\n--- a/x\n+++ b/x\n@@ -1,3 +1,3 @@\n def total(xs):\n-    return sum(xs)\n+    return sum(x for x in xs if x)")), Block::Diff(d) => d);
    assert_eq!(d.title.as_deref(), Some("src/app.py"));
    assert_eq!(d.lines.iter().map(|l| l.0).collect::<Vec<_>>(), [Header, Header, Header, Header, Hunk, Context, Del, Add]);
}

#[test]
fn timelines_comparisons_steps_and_sources() {
    let t = get!(one(&fence("timeline Project plan", "Dec 20 | Kickoff | Everyone in the room\nJan 8 | Design review\nFeb 1 | Beta | Invite 20 testers")), Block::Timeline(t) => t);
    assert_eq!((t.title.as_deref(), t.events.len(), &t.events[1].detail), (Some("Project plan"), 3, &None));
    all_code("timeline", &["Dec 20 | Kickoff", "a | b\nc |", "a | b | c | d\ne | f"]);
    let c = get!(one(&fence("compare Two laptops", "Aria | Brisa\nPrice | $199 | $299\nBattery | 40 min | 70 min\nWeight | 1.2 kg | 1.5 kg\nPick: Brisa")), Block::Compare(c) => c);
    assert_eq!((c.pick, c.rows.len()), (Some(1), 3));
    assert!(matches!(one(&fence("compare", "A | B\na | 1 | 2\nb | 3 | 4\nPick: LEFT")), Block::Compare(c) if c.pick == Some(0)));
    all_code("compare", &["A | B\na | 1 | 2", "A\na | 1 | 2\nb | 3 | 4", "A | B\na | 1\nb | 3 | 4", "A | B\na | 1 | 2\nb | 3 | 4\nPick: C", "A | B\na | 1 | 2\nPick: A\nb | 3 | 4"]);
    let s = get!(one(&fence("steps Change a tire", "1. Loosen the lug nuts | Turn counter-clockwise.\n2) Jack up the car | Under the frame.\n3. Swap the tire")), Block::Steps { block, .. } => block);
    assert_eq!((s.steps.len(), &s.steps[2].1), (3, &None));
    all_code("steps", &["1. Only one", "1. a\n3. b", "1. a\n2.", "a\nb"]);
    let s = get!(one(&fence("sources", "Guide | https://example.com/guide | Chapter 2\nNotes | files/notes.md")), Block::Sources(s) => s);
    assert!(!s[0].is_file() && s[1].is_file() && s[0].note.as_deref() == Some("Chapter 2"));
    all_code("sources", &["Guide | http://example.com", "Guide | https://", "Notes | files/../x", "Guide", ""]);
}

#[test]
fn blocks_count_per_kind_within_a_message() {
    let l = parse(&[fence("choices", "- a\n- b"), fence("form", "a | text | A"), fence("choices", "- c\n- d"), fence("steps", "1. a\n2. b")].join("\n\n"));
    let n: Vec<usize> = l.iter().map(|b| if let Block::Choices { index, .. } | Block::Form { index, .. } | Block::Steps { index, .. } = b { *index } else { 9 }).collect();
    assert_eq!(n, [0, 0, 1, 0]);
}

#[test]
fn work_boards() {
    let b = get!(one("```board Work board\nWidget states | chips, plain steps | deployed | 1.15.0\nCancel queued messages | CI green | ready | Ship: cancel queued messages\nColour exploration | issue #5 | next\nfooter: Ship the vision fix\n```"), Block::Board(b) => b);
    assert_eq!((b.title.as_deref(), b.footer.as_deref(), b.rows.len()), (Some("Work board"), Some("Ship the vision fix"), 3));
    assert_eq!((b.rows[0].version.as_deref(), b.rows[0].send.as_deref()), (Some("1.15.0"), None));
    assert_eq!((b.rows[1].version.as_deref(), b.rows[1].send.as_deref()), (None, Some("Ship: cancel queued messages")));
    let many = (1..=13).map(|i| format!("Row {i} | a | next")).collect::<Vec<_>>().join("\n");
    all_code("board", &["Nope | detail | waiting", "| detail | ready", "Ready thing | d | next | extra\nMore | d | ready", &many]);
    let ui = |s: &str| rich_ui::parse("x", s).and_then(|u| u.root.board());
    let b = ui(r#"{"type":"board","rows":[{"title":"Out","status":"deployed","version":"1.1","send":"Ship: nope"},{"title":"Fix","status":"ready","send":"Ship: fix"},{"title":"Next","status":"next","send":"Ship: nope"}],"footer":"One sentence."}"#).unwrap();
    assert_eq!(b.rows.iter().map(|r| r.send.as_deref()).collect::<Vec<_>>(), [None, Some("Ship: fix"), None]);
    assert!(ui(r#"{"type":"board","rows":[]}"#).is_none() && ui(r#"{"type":"board","rows":[{"title":"t","status":"later"}]}"#).is_none());
}

#[test]
fn gauges() {
    let g = |info: &str, body: &str| gauge(info, body).unwrap();
    let b = get!(one("```gauge Memory use\nlabel: Memory used\nvalue: 22.4\nunit: GB\nmax: 32\nthreshold: 28\nnote: cleanup ran; it helps\n```"), Block::Gauge(b) => b);
    assert_eq!((b.title.as_deref(), b.label.as_str(), b.value, b.unit.as_str(), b.min, b.max, b.threshold), (Some("Memory use"), "Memory used", 22.4, "GB", 0.0, 32.0, Some(28.0)));
    let b = g("Disk", "value: 61");
    assert_eq!((b.label.as_str(), b.max, b.fill()), ("Disk", 100.0, 0.61));
    assert_eq!(g("", "value: 40").label, "Value");
    let b = g("x", "value: 120\nmax: 32\nthreshold: 64");
    assert_eq!((b.fill(), b.mark()), (1.0, Some(1.0)));
    let b = g("Temp", "value: -3.5\nmin: -10\nmax: 40\nthreshold: 30");
    assert_eq!((b.fill(), b.mark(), b.over()), (0.13, Some(0.8), false));
    assert!(g("x", "value: 29\nmax: 32\nthreshold: 28").over() && !g("x", "value: 28\nmax: 32\nthreshold: 28").over() && !g("x", "value: 99\nmax: 32").over());
    let long = format!("label: {}\nvalue: 5", "L".repeat(61));
    all_code("gauge", &["label: Memory\nunit: GB", "value: lots", "value: 5\nmin: 10\nmax: 4", "value: 5\nmin: 4\nmax: 4", "value: 5\nlimit: 10", "value: 5\nunit: kg\nunit: GB", &long, "value: 5\nthreshold: high"]);
    all_code(&format!("gauge {}", "T".repeat(81)), &["value: 5"]);
}

// ---- calc ----

fn work(e: &str, inputs: &[(&str, f64)]) -> Option<f64> {
    let names: Vec<String> = inputs.iter().map(|i| text(i.0)).collect();
    let v: Vec<f64> = inputs.iter().map(|i| i.1).collect();
    rich_calc::eval(&rich_calc::parse(e, &names)?, &v)
}

#[test]
fn arithmetic_from_the_contract() {
    for (e, v) in [
        ("2^3^2", 512.0),
        ("-2^2", -4.0),
        ("round(2.675, 2)", 2.68),
        ("round(-2.5)", -3.0),
        ("round(9.99, 1)", 10.0),
        ("log(1000)", 3.0),
        ("log(8, 2)", 3.0),
        ("ln(e)", 1.0),
        ("sqrt(16) + 1", 5.0),
        ("max(1, 5, 3)", 5.0),
        ("7 % 3", 1.0),
        ("10 / 4", 2.5),
        ("1e3", 1000.0),
        ("pow(2, 10)", 1024.0),
        ("cbrt(27)", 3.0),
        ("trunc(-2.7)", -2.0),
        ("log2(8)", 3.0),
        ("abs(-3)", 3.0),
    ] {
        assert!((work(e, &[]).unwrap() - v).abs() < 1e-9, "{e}");
    }
    assert_eq!(work("e * 2", &[("e", 3.0)]), Some(6.0));
    assert_eq!(work("ceil(number  of GUESTS / 3)", &[("Number of guests", 6.0)]), Some(2.0));
    assert_eq!(work("a × 1 ÷ 1", &[("a", 2.5)]), Some(2.5));
    for bad in ["1/0", "sqrt(-1)", "ln(0)", "nope(1)", "sqrt(1, 2)", "(1 + 2", "x + 1", "System.exit(0)", "1; 1", "2 ** 2 +", "\"a\"", "round()"] {
        assert_eq!(work(bad, &[]), None, "{bad}");
    }
    assert_eq!(work(&format!("{}1", "1+".repeat(300)), &[]), None);
    assert_eq!(work(&format!("{}1{}", "(".repeat(25), ")".repeat(25)), &[]), None);
    assert_eq!([1234.5, 3.0, 1.0 / 3.0, -1000.0, 0.0].map(rich_calc::format), ["1,234.5", "3", "0.33", "-1,000", "0"]);
}

#[test]
fn calculators() {
    let c = |b: &str| get!(one(&fence("calc", b)), Block::Calc(c) => c);
    let a = c("Principal = slider 1000 to 50000, start 10000\nRate = stepper 1 to 12, start 5\nFinal: {round(Principal * (1 + Rate / 100) ^ 2, 2)} dollars\nBad: {nope(Rate)} units\nignored line");
    assert!(!a.inputs[0].stepper && a.inputs[1].stepper);
    assert_eq!(a.results(&[10_000.0, 5.0]), ["Final: 11,025 dollars", "Bad: — units"]);
    let b = c("Servings = slider 1 to 12, start 4, step 2\nFlour: {Servings * 60} g\nEggs: {ceil(Servings / 2)}");
    assert_eq!((b.inputs[0].step, b.results(&[5.0])), (2.0, vec![text("Flour: 300 g"), text("Eggs: 3")]));
    all_code(
        "calc",
        &["A = slider 1 to 5, start 9\nR: {A}", "A = slider 5 to 1\nR: {A}", "A = slider 1 to 5\nA = slider 1 to 5\nR: {A}", "A b = slider 1 to 5\nA B = slider 1 to 5\nX: {a b}", "A = slider 1 to 5", "R: {1}", "A = slider 1 to 5\nY: {A"],
    );
}

// ---- layouts ----

fn a_layout(body: &str) -> rich_ui::Ui {
    rich_ui::parse("", body).unwrap_or_else(|| panic!("no layout: {body}"))
}
fn kinds(u: &rich_ui::Ui) -> Vec<&str> {
    u.root.kids.iter().map(|k| k.kind.as_str()).collect()
}

#[test]
fn a_layout_reads_from_json_and_from_tags() {
    let json = r#"{"type":"stack","children":["A sentence.",{"type":"metric","label":"Steps","value":"8,200","unit":"today"},{"type":"stack","row":true,"children":[{"type":"notice","level":"warning","text":"Low"},{"type":"tags","items":["a","b"]}]},{"type":"section","title":"More","collapsed":true,"children":[{"type":"pairs","items":[{"label":"x","value":"1"}],"total":{"label":"Sum","value":"1"}}]},{"type":"choices","id":"food","options":["Pizza","Tacos"]},{"type":"mystery","text":"fallback text","children":[{"type":"stat","label":"x","value":"1"}]}]}"#;
    let u = get!(one(&fence("ui Dashboard", json)), Block::Ui { block, .. } => block);
    assert_eq!((u.title.as_deref(), u.partial), (Some("Dashboard"), true)); // the piece it does not know is shown as words
    assert_eq!(kinds(&u), ["text", "stat", "stack", "section", "choices", "text"]);
    assert_eq!(u.root.kids[5].s("text").as_deref(), Some("fallback text\n\nx · 1"));
    let t = a_layout("<stack><stat label=\"Steps\" value=\"8,200\"/><tags items=\"a|b\"/><notice level=\"info\">Hello &amp; bye</notice></stack>");
    assert_eq!(kinds(&t), ["stat", "tags", "notice"]);
    assert_eq!((t.root.kids[2].s("text").as_deref(), t.root.kids[1].words("items").len()), (Some("Hello & bye"), 2));
}

#[test]
fn a_layout_that_breaks_a_rule_becomes_the_small_card() {
    let wide = format!(r#"{{"type":"stack","children":[{}]}}"#, vec!["\"t\""; 13].join(","));
    for b in [
        r#"{"type":"stat","label":"x"}"#,
        r#"{"type":"notice","level":"loud","text":"x"}"#,
        r##"{"type":"card","title":"#ff0000","children":["x"]}"##,
        r#"{"type":"tabs","tabs":[{"title":"a","children":[]}]}"#,
        r#"{"type":"choices","options":["only"]}"#,
        r#"{"type":"sources","items":[{"title":"x","url":"http://x"}]}"#,
        r#"{"type":"form","children":[{"type":"form","children":[]}]}"#,
        r#"{"type":"field","name":"a","label":"A","kind":"text"}"#,
        "not json",
        "word",
        r#"{"type":"image","src":"files/../x.png","alt":"a"}"#,
        "<stack><a",
    ] {
        assert_eq!(one(&fence("ui", b)), Block::UiFailed(text(b)));
    }
    // Too many pieces are cut to twelve, not refused; a piece that asks for a color is shown as its words.
    let u = a_layout(&wide);
    assert_eq!((u.root.kids.len(), u.partial), (12, false));
    let u = a_layout(r##"{"type":"card","children":[{"type":"stat","label":"x","value":"#ff0000"}]}"##);
    assert_eq!((kinds(&u), u.root.kids[0].s("text").as_deref(), u.partial), (vec!["text"], Some("x · #ff0000"), true));
}

const BROKEN: &str = r#"{"type":"stack","children":[
  {"type":"text","text":"Here is the page"},
  {"type":"sources","items":[{"title":"Notes","file:"files/x.html"}]},
  {"type":"stat","label":"Items","value":"3"}]}"#;

#[test]
fn the_usual_slips_are_mended() {
    let u = a_layout(BROKEN);
    assert_eq!((kinds(&u), u.partial), (vec!["text", "sources", "stat"], false));
    assert_eq!(u.root.kids[1].sources().unwrap()[0].target, "files/x.html");
    for s in [
        r#"{"type":"text","text":"hi",}"#,
        r#"{"type":"stack","children":[{"type":"text","text":"a"},]}"#,
        "{'type':'text','text':'hi'}",
        r#"{type:"text",text:"hi"}"#,
        "{\u{201C}type\u{201D}:\u{201C}text\u{201D},\u{201C}text\u{201D}:\u{201C}hi\u{201D}}",
        r#"{"type" "text", "text" "hi"}"#,
        r#"{"type":"text" "text":"hi"}"#,
    ] {
        assert!(rich_ui::parse("", s).is_some(), "{s}");
    }
    assert_eq!(rich_json::parse(r#"{"type":"text","text":"hi" "#), None);
    assert_eq!(rich_json::parse("just words"), None);
    assert_eq!(rich_json::parse(&"[".repeat(5000)), None);
    assert_eq!(rich_json::parse(r#"{"a":"\ud83d\ude42"}"#).unwrap()["a"], "🙂");
}

#[test]
fn the_sound_part_of_a_layout_is_drawn_and_says_so() {
    let u = a_layout(r#"{"type":"stack","children":[{"type":"text","text":"Fine"},{"type":"stat","label":"Broken"}]}"#);
    assert_eq!((kinds(&u), u.partial), (vec!["text", "text"], true));
    assert_eq!(u.root.kids[1].s("text").as_deref(), Some("Broken"));
}

#[test]
fn a_layouts_form_and_choices_answer_like_the_phone() {
    let u = a_layout(
        r#"{"type":"form","title":"Trip","children":[{"type":"card","children":[{"type":"field","name":"city","label":"City","kind":"text","required":true}]},{"type":"field","name":"n","label":"N","kind":"slider","min":1,"max":5,"default":"2"}]}"#,
    );
    let f = u.root.form().unwrap();
    assert_eq!((f.fields.len(), f.fields[1].kind, f.submit.as_str()), (2, FieldKind::Number, "Submit"));
    assert!(form_answer(&f, "e1:0", &values(&["Rome", "2"])).starts_with("Trip submitted:"));
    let o = [text("Pizza"), text("Tacos"), text("Soup")];
    let a = choice_answer("e5:0/food", &o, &[2, 0]);
    assert_eq!(a, "Pizza, Soup\n\n```json\n{\"hearth\":\"choice\",\"id\":\"e5:0/food\",\"choice\":[1,3],\"labels\":[\"Pizza\",\"Soup\"]}\n```");
    assert_eq!(split_choice_answer(&a), Some((text("Pizza, Soup"), text("e5:0/food"), vec![0, 2])));
    assert_eq!(shown_text(&a), "Pizza, Soup");
}

#[test]
fn the_layout_that_once_broke_the_phone_reads_whole() {
    let u = a_layout(include_str!("../../../app/src/test/resources/fixtures/ui-crash-1219.json"));
    assert!(!u.partial);
    let mut kinds = Vec::new();
    u.root.walk(&mut |n| kinds.push(n.kind.clone()));
    for k in ["notice", "grid", "card", "stat", "meter", "table", "section", "choices"] {
        assert!(kinds.iter().any(|x| x == k), "{k} in {kinds:?}");
    }
}

#[test]
fn every_container_takes_every_leaf() {
    let leaves = [
        r#""plain""#,
        r#"{"type":"text","text":"t"}"#,
        r#"{"type":"stat","label":"a","value":1}"#,
        r#"{"type":"gauge","value":40}"#,
        r#"{"type":"notice","level":"info","text":"t"}"#,
        r#"{"type":"tags","items":["a"]}"#,
        r#"{"type":"list","items":["a"]}"#,
        r#"{"type":"pairs","items":[{"label":"a","value":"b"}]}"#,
        r#"{"type":"sources","items":[{"title":"a","url":"https://example.com"}]}"#,
        r#"{"type":"image","src":"files/a.png","alt":"a"}"#,
        r#"{"type":"chart","kind":"bar","labels":["a"],"series":[{"name":"s","values":[1]}]}"#,
        r#"{"type":"table","columns":["a"],"rows":[["1"]]}"#,
        r#"{"type":"timeline","events":[{"when":"a","title":"b"},{"when":"c","title":"d"}]}"#,
        r#"{"type":"map","place":"Museum","lat":1.5,"lng":2}"#,
        r#"{"type":"weather","body":"Place: A\nUnits: F, mph, in\nNow: 1 | clear"}"#,
        r#"{"type":"audio","src":"files/a.mp3"}"#,
        r#"{"type":"device","entity":"light.desk"}"#,
        r#"{"type":"choices","options":["a","b"]}"#,
        r#"{"type":"button","label":"Go"}"#,
        r#"{"type":"form","children":[{"type":"field","name":"a","label":"A","kind":"text"}]}"#,
        r#"{"type":"board","rows":[{"title":"a","status":"next"}]}"#,
    ];
    for leaf in leaves {
        for box_ in ["stack", "grid", "card", "section"] {
            let u = a_layout(&format!(r#"{{"type":"{box_}","title":"T","children":[{leaf}]}}"#));
            assert!(!u.partial && u.root.kids.len() == 1, "{box_} {leaf}");
        }
        assert!(!a_layout(&format!(r#"{{"type":"tabs","tabs":[{{"title":"a","children":[{leaf}]}},{{"title":"b","children":[]}}]}}"#)).partial, "{leaf}");
    }
}

// ---- while a reply is still arriving ----

#[test]
fn what_is_not_whole_yet_is_held_back() {
    assert_eq!(visible("Hello\n\n| a | b |\n|---|---|\n| 1 |").trim_end(), "Hello");
    assert_eq!(visible("| a | b |\n|---|---|\n| 1 | 2 |\n\n"), "| a | b |\n|---|---|\n| 1 | 2 |\n\n");
    assert_eq!(visible("x\n$$\na^2"), "x");
    let closed = "x\n```chart bar\n| a | b |\n|---|---|\n| x | 1 |\n| y | 2 |\n```";
    assert_eq!(visible(closed), closed);
    // Plain code goes on streaming as it always did; only its first line waits.
    assert_eq!(visible("Hello\n```pyth"), "Hello");
    assert_eq!(visible("Hello\n```python\nprint(1)"), "Hello\n```python\nprint(1)");
}

#[test]
fn no_block_is_ever_seen_half_written() {
    let src = "Start of it.\n\n```chart bar\nunit: GB\n| Plan | Year |\n|---|---|\n| a | 1 |\n| b | 2 |\n```\n\nThen a table\n\n| a | b |\n|---|---|\n| 1 | 2 |\n| 3 | 4 |\n\n> [!WARNING]\n> Careful now.\n\n- [x] done\n- [ ] not\n\n$$\nx^2\n$$\n\n![Alt words](files/a.png)\n\n````details More\n```rust\nfn a() {}\n```\n````\n\n```ui\n{\"type\":\"stack\",\"children\":[\"a\"]}\n```\n\n```rust\nlet x = 1;\n```\nEnd.";
    let whole = parse(src);
    assert_eq!(whole.len(), 12, "{whole:?}");
    let mut seen = 0;
    for end in (0..=src.len()).filter(|&e| src.is_char_boundary(e)) {
        let now = parse(visible(&src[..end]));
        assert!(now.len() >= seen, "a block went away at {end}: {now:?}");
        seen = now.len();
        // Everything before the last block is final, and the last one already has its kind.
        for (i, b) in now.iter().enumerate() {
            if i + 1 < now.len() {
                assert_eq!(b, &whole[i], "at {end}");
            }
            assert_eq!(std::mem::discriminant(b), std::mem::discriminant(&whole[i]), "at {end}: {b:?}");
            assert!(!is_code(b) || is_code(&whole[i]), "shown as code at {end}");
            if !matches!(b, Block::Md(_) | Block::Callout(..) | Block::Checklist { .. }) {
                assert_eq!(b, &whole[i], "half a block at {end}");
            }
        }
    }
    assert_eq!(seen, whole.len());
}

/// As the server sends most of them: words around it, and the whole layout on one long line
/// that starts with markdown words.
#[test]
fn a_layout_on_one_line_that_starts_with_words_is_drawn() {
    let json = r#"{"type":"stack","children":[{"type":"text","text":"**7 garden plans** on the shelf, `3` of them new."},{"type":"table","columns":["Plan","Beds"],"rows":[["Herbs","2"],["Roses","4"]]},{"type":"grid","children":[{"type":"stat","label":"Beds","value":"6"},{"type":"stat","label":"Empty","value":"2"}]}]}"#;
    for (before, after) in [("", ""), ("Here they are:\n\n", "\n\nShall I go on?"), ("Here they are:\n", "\nShall I go on?")] {
        let all = parse(&format!("{before}```ui\n{json}\n```{after}"));
        let ui: Vec<_> = all.iter().filter_map(|b| if let Block::Ui { block, .. } = b { Some(block) } else { None }).collect();
        assert_eq!(ui.len(), 1, "{all:?}");
        let kinds: Vec<_> = ui[0].root.kids.iter().map(|k| k.kind.as_str()).collect();
        assert_eq!(kinds, ["text", "table", "grid"]);
        assert_eq!(ui[0].root.kids[0].s("text").as_deref(), Some("**7 garden plans** on the shelf, `3` of them new."));
        assert!(!all.iter().any(|b| matches!(b, Block::Md(hearth_core::markdown::MdBlock::Code { .. }))), "never as code");
    }
}
