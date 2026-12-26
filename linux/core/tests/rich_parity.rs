//! The cases the server, the phone and this app must read alike. The file is the phone's test
//! fixture, the same file byte for byte as `server/test/fixtures/ui-parity.json` in the server's
//! repository. A limit changed in `rich_trim.rs` and not in the file fails the first test; a case
//! that comes out differently fails the second. Invented data only.

use hearth_core::rich_ui::{self, trim, Node};
use hearth_core::{rich_json, rich_pieces, rich_time};
use serde_json::Value;

const SHARED: &str = include_str!("../../../app/src/test/resources/fixtures/ui-parity.json");

fn shared() -> Value {
    serde_json::from_str(SHARED).expect("the shared cases are JSON")
}

/// A drawn tree as one line, the same in every app: `stack[text(Hello),tabs{A:[stat],B:[list]}]`.
fn outline(n: &Node) -> String {
    let all = |kids: &[Node]| kids.iter().map(outline).collect::<Vec<_>>().join(",");
    if n.kind == "text" {
        format!("text({})", n.s("text").unwrap_or_default())
    } else if n.kind == "tabs" {
        format!("tabs{{{}}}", n.tabs.iter().map(|(title, kids)| format!("{title}:[{}]", all(kids))).collect::<Vec<_>>().join(","))
    } else if n.props.get("children").is_some_and(Value::is_array) {
        format!("{}[{}]", n.kind, all(&n.kids))
    } else {
        n.kind.clone()
    }
}

fn words(v: &Value) -> Vec<String> {
    v.as_array().into_iter().flatten().filter_map(|w| w.as_str().map(str::to_owned)).collect()
}

fn sorted(mut v: Vec<String>) -> Vec<String> {
    v.sort();
    v
}

#[test]
fn the_limits_here_are_the_limits_in_the_shared_file() {
    assert_eq!(trim::spec(), shared()["spec"]);
    assert!(trim::WORDS.iter().all(|(kind, _)| trim::KNOWN.contains(kind)));
    assert!(shared()["cases"].as_array().unwrap().len() > 45);
}

#[test]
fn every_shared_case_is_read_as_the_server_reads_it() {
    let mut wrong = Vec::new();
    for c in shared()["cases"].as_array().unwrap() {
        let name = c["name"].as_str().unwrap();
        let body = c["body"].as_str().unwrap();
        let r = rich_ui::reading(c["info"].as_str().unwrap_or_default(), body);
        let got = r.ui.as_ref().ok().map(|u| outline(&u.root));
        let want = c["outline"].as_str().map(str::to_owned);
        if got != want {
            let short = |t: &Option<String>| t.as_deref().map(|t| t.chars().take(300).collect::<String>());
            wrong.push(format!("{name}: outline\n  want {:?}\n  got  {:?} {:?}", short(&want), short(&got), r.ui.as_ref().err()));
        }
        if sorted(r.trims.clone()) != words(&c["trims"]) {
            wrong.push(format!("{name}: trims {:?} want {:?}", sorted(r.trims.clone()), words(&c["trims"])));
        }
        if sorted(r.broken.clone()) != words(&c["broken"]) {
            wrong.push(format!("{name}: broken {:?} want {:?}", sorted(r.broken.clone()), words(&c["broken"])));
        }
        if c.get("info").is_some() && r.ui.as_ref().ok().and_then(|u| u.title.clone()) != c["title"].as_str().map(str::to_owned) {
            wrong.push(format!("{name}: title"));
        }
        // The parts under their own names, in full: what stands in which column is the same in every app.
        if let Some(want) = c.get("read") {
            let tree = trim::trim(&serde_json::from_str(body).unwrap()).0.unwrap();
            let kids = tree["children"].as_array().unwrap();
            let read: Vec<Value> = kids[..kids.len() - 1].iter().map(|k| Value::Object(rich_pieces::norm_part(k.as_object().unwrap()))).collect();
            if Value::Array(read.clone()) != *want {
                wrong.push(format!("{name}: read\n  want {want}\n  got  {}", Value::Array(read)));
            }
        }
        if let Some(want) = c.get("trimmed") {
            let tree: Value = serde_json::from_str(body).unwrap();
            if trim::trim(&tree).0.as_ref() != Some(want) {
                wrong.push(format!("{name}: the trimmed tree differs"));
            }
        }
    }
    assert!(wrong.is_empty(), "{}", wrong.join("\n"));
}

/// Which columns stand right, heading and all: the phone reads the same file.
#[test]
fn a_column_stands_left_or_right_as_one() {
    let file: Value = serde_json::from_str(include_str!("../../../app/src/test/resources/fixtures/table-columns.json")).expect("the cases are JSON");
    for c in file["cases"].as_array().expect("cases") {
        let body = serde_json::json!({ "type": "stack", "children": [c["table"]] }).to_string();
        let ui = rich_ui::reading("", &body).ui.expect("a block");
        let right = ui.root.kids[0].table().expect("a table").right;
        assert_eq!(serde_json::json!(right), c["right"], "{}", c["name"]);
    }
}

#[test]
fn quotes_left_out_around_keys_and_formulas() {
    for l in shared()["loose"].as_array().unwrap() {
        let body = l["body"].as_str().unwrap();
        assert_eq!(rich_json::parse(body).unwrap_or_default(), l["tree"], "{body}");
    }
}

#[test]
fn the_words_of_a_part_that_cannot_be_drawn() {
    for f in shared()["fallbacks"].as_array().unwrap() {
        assert_eq!(trim::fallback_text(&f["value"]), f["text"].as_str().unwrap(), "{}", f["value"]);
    }
}

#[test]
fn a_moment_in_words_and_the_words_that_count_down_to_it() {
    let shared = shared();
    for c in shared["times"].as_array().unwrap() {
        assert_eq!(rich_time::words(c["until"].as_str().unwrap()).as_deref(), c["words"].as_str(), "{c}");
    }
    for c in shared["countdown"].as_array().unwrap() {
        let (text, next) = rich_time::countdown(c["left"].as_i64().unwrap(), c["still"] == true, c["day"] == true);
        assert_eq!((text.as_str(), next), (c["text"].as_str().unwrap(), c["next"].as_i64().unwrap()), "{c}");
    }
}

#[test]
fn a_moment_in_milliseconds() {
    let at = |s: &str| rich_time::read(s).unwrap().millis();
    assert_eq!(at("2025-12-31T23:59:00-05:00"), Some(1_767_243_540_000));
    assert_eq!(at("2024-02-29T12:00:00.250Z"), Some(1_709_208_000_000));
    assert_eq!(at("1970-01-01 00:00z"), Some(0));
    assert_eq!(at("2026-01-01"), None);
    assert_eq!(rich_time::read("2026-01-01T10:00:00.Z"), None);
}

#[test]
fn days_are_counted_as_on_a_calendar_also_over_a_change_of_the_clocks() {
    const H: i64 = 3_600_000;
    // The clocks go back an hour at 24 h: the day from 4 h to 29 h is 25 hours long.
    let ahead = |t: i64| if t < 24 * H { -4 * H } else { -5 * H };
    let words = |at: i64, now: i64| rich_time::countdown(rich_time::left(at, now, true, ahead), false, true).0;
    assert_eq!(words(29 * H, 4 * H + H / 2), "1 day");
    assert_eq!(words(29 * H, 3 * H + H / 2), "2 days");
    assert_eq!(rich_time::left(29 * H, 0, false, ahead), 29 * H);
}

#[test]
fn a_cut_never_splits_a_pair_and_leaves_what_fits_alone() {
    for (written, cut) in [("abcdef", "abcdef"), ("abcdefg", "abcde…"), ("abcd  fgh", "abcd…"), ("  abcdef  ", "  abcdef  "), ("abcd😀fg", "abcd…"), ("abc😀fgh", "abc😀…")] {
        assert_eq!(trim::cut(written, 6), cut);
    }
}

#[test]
fn what_is_answered_with_is_never_cut() {
    // Five options where four are allowed: words, not four options.
    let u = rich_ui::parse("", r#"{"type":"stack","children":[{"type":"choices","id":"d","prompt":"Day?","options":["a","b","c","d","e"]},{"type":"text","text":"after"}]}"#).unwrap();
    assert_eq!((u.root.kids.iter().map(|k| k.kind.as_str()).collect::<Vec<_>>(), u.partial), (vec!["text", "text"], true));
    assert!(rich_ui::parse("", r#"{"type":"choices","id":"d","prompt":"Day?","options":["a","b","c","d","e"]}"#).is_none());
}

#[test]
fn trimming_never_panics_on_what_it_does_not_understand() {
    for body in [
        "null",
        "5",
        "\"x\"",
        "[]",
        "{}",
        r#"{"type":5}"#,
        r#"{"type":"tabs","tabs":5}"#,
        r#"{"type":"tabs","tabs":[5,null,{}]}"#,
        r#"{"type":"stack","children":"x"}"#,
        r#"{"type":"table","columns":5,"rows":[5]}"#,
        r#"{"type":"chart","labels":[1],"series":[5,{"values":5}]}"#,
        r#"{"type":"pairs","items":[5],"total":5}"#,
    ] {
        trim::trim(&serde_json::from_str(body).unwrap());
        rich_ui::reading("", body);
    }
}

/// Plain Markdown tables: every cell kept, the same columns to the right, the same bars.
#[test]
fn plain_tables_as_both_apps_read_them() {
    let file: Value = serde_json::from_str(include_str!("../../../app/src/test/resources/fixtures/table-columns.json")).expect("the cases are JSON");
    for c in file["markdown"].as_array().expect("cases") {
        let blocks = hearth_core::rich::parse(c["md"].as_str().unwrap());
        let [hearth_core::rich::Block::Table(t)] = blocks.as_slice() else { panic!("{}: not one table: {blocks:?}", c["name"]) };
        fn words(r: &[hearth_core::rich::Cell]) -> Vec<&str> {
            r.iter().map(|c| c.text.as_str()).collect()
        }
        let rows: Vec<Vec<&str>> = t.rows.iter().map(|r| words(r)).collect();
        assert_eq!(serde_json::json!(words(&t.head)), c["head"], "{}", c["name"]);
        assert_eq!(serde_json::json!(rows), c["rows"], "{}", c["name"]);
        assert_eq!(serde_json::json!(t.right), c["right"], "{}", c["name"]);
        let bars = hearth_core::rich_table::bars(&words(&t.head), &rows);
        assert_eq!(bars.as_ref().map(|b| b.col as u64), c["bars"]["col"].as_u64(), "{}", c["name"]);
        let Some(bars) = bars else { continue };
        let want: Vec<Option<f64>> = c["bars"]["parts"].as_array().unwrap().iter().map(Value::as_f64).collect();
        let near = |a: &Option<f64>, b: &Option<f64>| a.is_some() == b.is_some() && (a.unwrap_or(0.0) - b.unwrap_or(0.0)).abs() < 1e-9;
        assert!(want.len() == bars.parts.len() && want.iter().zip(&bars.parts).all(|(a, b)| near(a, b)), "{}: {:?}", c["name"], bars.parts);
    }
}
