//! The newer parts of the `ui` block: values and the words that follow them, drawings, tables,
//! timers. The same cases as the phone's `UiPiecesTest`, against the same shared files.
//! Invented data only.

use hearth_core::rich_pieces::{self as p, Obj, Vars};
use hearth_core::rich_ui::{self, trim};
use serde_json::Value;

const DRAW: &str = include_str!("../../../docs/fixtures/ui-draw.json");
const ICONS: &str = include_str!("../../../docs/fixtures/ui-icons.json");
const REPLIES: &[(&str, &str)] = &[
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

/// The body of the `ui` block of a reply.
fn body(reply: &str) -> &str {
    let from = reply.find("```ui").expect("a ui block");
    let start = from + reply[from..].find('\n').unwrap() + 1;
    &reply[start..start + reply[start..].find("\n```").expect("its end")]
}

fn reply(name: &str) -> rich_ui::Ui {
    let (_, text) = REPLIES.iter().find(|(n, _)| *n == name).unwrap();
    rich_ui::parse("", body(text)).unwrap_or_else(|| panic!("{name} is not read"))
}

fn obj(json: &str) -> Obj {
    serde_json::from_str::<Value>(json).unwrap().as_object().unwrap().clone()
}

fn vars(all: &[(&str, f64)]) -> Vars {
    all.iter().map(|(k, v)| ((*k).to_owned(), *v)).collect()
}

fn close(a: f64, b: f64) -> bool {
    (a - b).abs() <= 0.01
}

#[test]
fn every_example_reply_is_read_whole() {
    for (name, _) in REPLIES {
        let u = reply(name);
        assert!(!u.partial, "{name} lost a part: {:?}", u.missing);
    }
}

#[test]
fn a_small_line_and_its_words() {
    let v = |a: &[f64]| a.iter().map(|x| if x.is_nan() { None } else { Some(*x) }).collect::<Vec<_>>();
    assert_eq!(p::spark_words(&v(&[50.0, f64::NAN, 48.0, 63.0, 0.25])).as_deref(), Some("50 to 0.25, lowest 0.25, highest 63"));
    assert_eq!(p::spark_runs(&v(&[1.0, 3.0, f64::NAN, 2.0, f64::NAN])), [vec![(0.0, 1.0), (0.25, 0.0)], vec![(0.75, 0.5)]]);
    assert_eq!(p::spark_runs(&v(&[4.0, 4.0])), [vec![(0.0, 0.5), (1.0, 0.5)]]);
    assert_eq!(p::mark_room(Some(&obj(r#"{"spark":[1,2]}"#))), 72.0);
}

#[test]
fn this_app_says_in_hello_that_it_reads_the_newer_parts() {
    assert_eq!((trim::FEATURE, trim::VERSION), ("ui2", 2));
    let hello = hearth_core::wire::hello(1, "t", "0.0.0");
    assert!(hello.contains(r#""features":["ui2"]"#), "{hello}");
}

#[test]
fn words_follow_the_values_they_are_worked_out_from() {
    let rate = vars(&[("rate", 18.0)]);
    assert!((p::calc("round(86.40 * rate / 100, 2)", &rate).unwrap() - 15.55).abs() < 1e-9);
    assert_eq!(p::fill("Each pays {round(86.40 * (1 + rate / 100) / 3, 2)}", &rate), "Each pays 33.98");
    assert_eq!(p::fill("{round(86.40 * (1 + rate / 100) / 3, 2)}", &vars(&[("rate", 20.0)])), "34.56");
    assert_eq!((p::number(1234.5), p::number(3.0), p::number(-0.125)), ("1,234.5".to_owned(), "3".to_owned(), "-0.13".to_owned()));
    // What cannot be worked out is a dash, never a 0, a blank or the formula itself.
    assert_eq!(p::fill("{rate / nothing} left", &rate), "\u{2014} left");
    // A figure never shows its formula: worked out without any set value, or a dash.
    assert_eq!((p::fill("{sum_all / 7}", &Vars::new()), p::figure("{sum_all / 7}", &Vars::new())), ("{sum_all / 7}".to_owned(), "\u{2014}".to_owned()));
    assert_eq!((p::figure("{round(22 / 60 * 100, 0)}", &Vars::new()), p::figure("about 5", &Vars::new())), ("37".to_owned(), "about 5".to_owned()));
    // Steps written as JSON are the same steps.
    let st = hearth_core::rich_blocks::steps("", r#"{"type":"steps","title":"Jump start","items":[{"text":"Park close","detail":"Engines off."},"Clamp red"]}"#).unwrap();
    assert_eq!((st.title.as_deref(), st.steps.len(), st.steps[0].1.as_deref(), st.steps[1].1.as_deref()), (Some("Jump start"), 2, Some("Engines off."), None));
    assert!(hearth_core::rich_blocks::steps("", r#"{"type":"steps","items":[{"text":"Only one"}]}"#).is_none() && hearth_core::rich_blocks::steps("", "{not json").is_none());
    assert_eq!(p::fill("{1 / 0}", &rate), "\u{2014}");
    // A block without values leaves braces alone: they are only words there.
    assert_eq!(p::fill("{rate}", &Vars::new()), "{rate}");
}

#[test]
fn a_value_the_person_sets_moves_everything_named_after_it() {
    let root = Value::Object(reply("controls").root.props);
    let first = p::vars(&root, &Vars::new());
    assert_eq!((first["km"], first["pace"], first["hills"], first["mins"]), (10.0, 6.0, 0.0, 60.0));
    let set = p::vars(&root, &vars(&[("km", 20.0), ("hills", 1.0)]));
    assert_eq!(set["mins"], 132.0);
    assert_eq!(p::fill("{round(mins / 20 * 0.15, 1)} L", &set), "1 L");
}

#[test]
fn a_part_that_breaks_a_rule_is_its_words_and_the_rest_stays() {
    // A slider nothing follows, a pick with one option, a timer of no length: each is words, none is an empty frame.
    let b = rich_ui::parse(
        "",
        r#"{"type":"stack","children":[{"type":"text","text":"Before"},{"type":"slider","name":"a","label":"Amount","min":1,"max":5},{"type":"pick","name":"p","label":"Plan","options":["Only one"]},{"type":"timer","seconds":0,"label":"Tea"},{"type":"toggle","name":"t"}]}"#,
    )
    .unwrap();
    assert!(b.partial);
    assert!(b.root.kids.iter().all(|k| k.kind == "text" && !k.s("text").unwrap_or_default().trim().is_empty()));
    let first: Vec<String> = b.root.kids.iter().take(3).map(|k| k.s("text").unwrap().lines().next().unwrap().to_owned()).collect();
    assert_eq!(first, ["Before", "Amount", "Plan"]);
    // A drawing loses only the shape that cannot be read.
    let d = rich_ui::parse("", r#"{"type":"stack","children":[{"type":"draw","caption":"Bed","shapes":[{"shape":"rect","x":0,"y":0,"w":50,"h":20,"label":"Peas"},{"shape":"rect","x":0,"y":0,"w":"{nothing * 2}","h":20}]}]}"#).unwrap();
    assert_eq!((d.root.kids.len(), d.root.kids[0].kind.as_str(), d.root.kids[0].props["shapes"].as_array().unwrap().len(), d.partial), (1, "draw", 1, true));
    // A drawing with nothing left is its caption and its labels.
    let w = rich_ui::parse("", r#"{"type":"stack","children":[{"type":"draw","caption":"The bed from above","shapes":[{"shape":"blob","label":"Peas"}]}]}"#).unwrap();
    let words = w.root.kids[0].s("text").unwrap();
    assert_eq!(w.root.kids[0].kind, "text");
    assert!(words.contains("The bed from above") && words.contains("Peas"), "{words}");
}

#[test]
fn a_shape_whose_numbers_stop_working_out_is_left_out_never_drawn_wrong() {
    let u = rich_ui::parse(
        "",
        r#"{"type":"stack","children":[{"type":"slider","name":"n","min":0,"max":10,"value":4},{"type":"draw","shapes":[{"shape":"rect","x":0,"y":0,"w":"{40 / n}","h":10,"label":"{n} wide"},{"shape":"circle","x":50,"y":30,"r":5}]}]}"#,
    )
    .unwrap();
    let n = &u.root.kids[1];
    let now = p::shapes(&n.props, &vars(&[("n", 4.0)]));
    assert_eq!(now.iter().map(|s| s.kind).collect::<Vec<_>>(), ["rect", "circle"]);
    assert_eq!((now[0].w, now[0].label.as_deref()), (10.0, Some("4 wide")));
    assert_eq!(p::shapes(&n.props, &vars(&[("n", 0.0)])).iter().map(|s| s.kind).collect::<Vec<_>>(), ["circle"]);
}

#[test]
fn money_is_written_with_its_sign_in_front() {
    for (value, unit, want) in [
        ("33.98", "$", "$33.98"),
        ("74.9", "$", "$74.90"),
        ("-1,200.5", "$", "-$1,200.50"),
        ("7.5", "kg", "7.5 kg"),
        ("-5", "$", "-$5"),
        ("12", "€", "€12"),
        ("72", "%", "72%"),
        ("21", "°C", "21°C"),
        ("5", "kg", "5 kg"),
        ("$740", "$", "$740"),
        ("5 kg", "kg", "5 kg"),
        ("5", "", "5"),
    ] {
        assert_eq!(p::with_unit(value, unit), want);
    }
    assert_eq!((p::share(1450.0, 3460.0), p::share(1.0, 0.0)), ("42%".to_owned(), "0%".to_owned()));
}

#[test]
fn a_table_that_is_too_wide_puts_its_longest_column_under_each_row() {
    // Model, Price, Rating, Reviews, Notes: the notes are long.
    let (lens, heads) = ([13, 4, 5, 5, 44], [5, 5, 6, 7, 5]);
    assert_eq!(p::table_under(&lens, &heads, 328.0, 8.0), [4]);
    assert!(p::table_fits(&lens, &heads, &[4], 328.0, 8.0));
    assert!(p::table_under(&lens, &heads, 700.0, 8.0).is_empty());
    assert_eq!(p::table_under(&lens, &heads, 328.0 * 1.3, 8.0 * 1.3), [4]);
    // Two long columns: the longest goes first, then the next. The first column never moves.
    assert_eq!(p::table_under(&[40, 30, 20, 4], &[4, 4, 4, 4], 200.0, 8.0), [1, 2]);
    // Many short columns: none is moved (the table stacks as it always did).
    let short = [5; 8];
    assert!(p::table_under(&short, &short, 328.0, 8.0).is_empty());
    assert!(!p::table_fits(&short, &short, &[], 328.0, 8.0));
    assert!(p::table_under(&[10, 60], &[4, 4], 100.0, 8.0).is_empty());
    // Three things compared in words, with room for a few on each line: they stay side by side.
    assert!(p::table_roomy(4, 700.0, 8.0) && !p::table_roomy(4, 600.0, 8.0));
    assert!(p::table_under(&[12, 40, 30, 35], &[0, 5, 5, 8], 700.0, 8.0).is_empty());
    assert_eq!(p::table_under(&[12, 8, 8, 90], &[0, 5, 5, 8], 330.0, 8.0), [3], "one long note is not a comparison");
}

#[test]
fn every_row_keeps_the_place_of_the_icon_when_one_row_has_one() {
    let icons = |v: serde_json::Value| p::list_icons(v.as_array().unwrap());
    assert!(icons(serde_json::json!([{"text": "a", "icon": "star"}, {"text": "b"}])));
    assert!(!icons(serde_json::json!(["a", {"text": "b", "icon": null}])));
    assert!(!icons(serde_json::json!([{"text": "a", "icon": "star", "bar": 40}])));
}

#[test]
fn columns_beside_the_first_keep_their_width_and_the_rest_goes_under_the_row() {
    assert_eq!(p::table_room(&[4], &[120.0, 60.0, 126.0, 80.0, 300.0], &[false, false, true, false, false], 388.0, 96.0), [4]);
    assert_eq!(p::table_room(&[4], &[150.0, 78.0, 150.0, 102.0, 300.0], &[false, false, true, false, false], 388.0, 124.0), [3, 4]);
    assert_eq!(p::table_room(&[], &[100.0, 900.0], &[false, false], 388.0, 96.0), [1]);
}

#[test]
fn a_timer_counts_from_when_it_was_started_and_keeps_its_place_when_paused() {
    assert_eq!((p::clock(90), p::clock(5), p::clock(3700), p::clock(-3)), ("1:30".to_owned(), "0:05".to_owned(), "1:01:40".to_owned(), "0:00".to_owned()));
    assert_eq!(p::timer_left(None, 90, 1_000), 90);
    assert!(!p::timer_runs(None, 90, 1_000));
    let run = p::timer_tap(None, 90, 1_000);
    assert_eq!(run, "r:91000");
    assert!(p::timer_runs(Some(&run), 90, 1_000));
    assert_eq!(p::timer_left(Some(&run), 90, 31_000), 60);
    let paused = p::timer_tap(Some(&run), 90, 31_000);
    assert_eq!(paused, "p:60");
    assert_eq!(p::timer_left(Some(&paused), 90, 999_000), 60);
    assert!(!p::timer_runs(Some(&paused), 90, 999_000));
    assert_eq!(p::timer_tap(Some(&paused), 90, 100_000), "r:160000");
    assert_eq!(p::timer_left(Some(&run), 90, 200_000), 0);
    assert!(!p::timer_runs(Some(&run), 90, 200_000));
    // Run out: the next tap starts it again from the top.
    assert_eq!(p::timer_tap(Some(&run), 90, 200_000), "r:290000");
    assert_eq!(p::timer_left(Some("nonsense"), 90, 0), 90);
}

#[test]
fn a_slider_stops_on_its_step() {
    assert!((p::snap(6.52, 3.0, 10.0, Some(0.125)) - 6.5).abs() < 1e-9);
    assert_eq!(p::snap(17.4, 1.0, 42.0, None), 17.0);
    assert!((p::snap(0.3712, 0.0, 1.0, None) - 0.37).abs() < 1e-9);
    assert_eq!((p::snap(99.0, 3.0, 10.0, Some(0.125)), p::snap(-4.0, 3.0, 10.0, Some(1.0))), (10.0, 3.0));
}

#[test]
fn scale_labels_are_thinned_out_before_they_run_into_each_other() {
    assert_eq!(["kg", "km/h", "18% of income", "per day"].map(p::unit_under), [false, false, true, true]);
    let bare = |ordered: bool, items: Value| p::list_bare(ordered, items.as_array().unwrap());
    assert!(!bare(false, serde_json::json!(["a", {"text": "b"}])) && bare(false, serde_json::json!([{"text": "b", "bar": 40}])) && bare(false, serde_json::json!(["a", {"text": "b", "detail": "more"}])));
    assert!(!bare(true, serde_json::json!([{"text": "b", "detail": "more"}])) && !bare(false, serde_json::json!([{"text": "b", "icon": "sun"}])));
    let t = |a: &str, b: &str| (a.to_owned(), b.to_owned());
    let rows = [
        ("Run".to_owned(), vec![t("0", "jog"), t("4", "jog")]),
        ("Rest".to_owned(), vec![]),
        ("Finish".to_owned(), vec![t("20", "stretch")]),
        ("Bike".to_owned(), vec![t("0", "warm up"), t("10", "tempo")]),
        (String::new(), vec![t("", "alone")]),
    ];
    assert_eq!(p::lane_notes(&rows), ["Run: jog", "Finish: stretch", "Bike: warm up (0) · tempo (10)", "alone"]);
    assert_eq!((p::lane_step(7, 30.0, 230.0), p::lane_step(31, 20.0, 230.0), p::lane_step(0, 20.0, 230.0)), (1, 3, 1));
}

#[test]
fn a_mark_says_in_words_what_it_shows() {
    let none = Vars::new();
    assert_eq!(p::mark_words(&obj(r#"{"bar":35}"#), &none).as_deref(), Some("35 of 100"));
    assert_eq!(p::mark_words(&obj(r#"{"dots":3}"#), &none).as_deref(), Some("3 of 5"));
    assert_eq!(p::mark_words(&obj(r#"{"ring":"{n * 5}"}"#), &vars(&[("n", 10.0)])).as_deref(), Some("50 of 100"));
    assert_eq!(p::mark_words(&obj(r#"{"icon":"leaf"}"#), &none).as_deref(), Some("leaf"));
    assert_eq!(p::mark_words(&obj(r#"{"text":"x"}"#), &none), None);
}

#[test]
fn the_icons_are_the_shared_table_and_every_one_can_be_drawn() {
    let shared: Value = serde_json::from_str(ICONS).unwrap();
    let shared = shared["icons"].as_object().unwrap();
    assert_eq!(shared.len(), p::ICON_PATHS.len());
    for (name, path) in p::ICON_PATHS {
        assert_eq!(shared.get(*name).and_then(Value::as_str), Some(*path), "{name}");
        let strokes = p::strokes(name);
        assert!(!strokes.is_empty() && "MO".contains(strokes[0].op), "{name}");
        for s in &strokes {
            let n = match s.op {
                'M' | 'L' => 2,
                'Q' => 4,
                'Z' => 0,
                'O' => 3,
                other => panic!("{name}: {other}"),
            };
            assert_eq!(s.n.len(), n, "{name} {}", s.op);
            assert!(s.n.iter().all(|v| (0.0..=24.0).contains(v)), "{name}");
        }
    }
}

#[test]
fn the_labels_of_a_drawing_go_where_the_shared_cases_say() {
    let doc: Value = serde_json::from_str(DRAW).unwrap();
    let cases = doc["cases"].as_array().unwrap();
    assert!(cases.len() >= 13);
    for c in cases {
        let name = c["name"].as_str().unwrap();
        let part = c["part"].as_object().unwrap();
        let scale = c["scale"].as_f64().unwrap();
        let (shapes, high) = p::crop(p::shapes(part, &Vars::new()), p::num(part.get("width")).unwrap_or(100.0), p::num(part.get("height")).unwrap_or(60.0), c["avail"].as_f64().unwrap());
        assert!(close(c["height"].as_f64().unwrap(), high), "{name}: height");
        let f = p::fit(p::num(part.get("width")).unwrap_or(100.0), high, c["avail"].as_f64().unwrap());
        for (i, v) in c["fit"].as_array().unwrap().iter().enumerate() {
            assert!(close(v.as_f64().unwrap(), f[i]), "{name}: fit {i}");
        }
        let wants = p::wants(&shapes, f[0], p::num(part.get("width")).unwrap_or(100.0), high);
        let wanted = c["wants"].as_array().unwrap();
        assert_eq!(wanted.len(), wants.len(), "{name}");
        for (w, got) in wanted.iter().zip(&wants) {
            assert_eq!((w["text"].as_str().unwrap(), w["tone"].as_str().unwrap()), (got.text.as_str(), got.tone.as_str()), "{name}");
            assert!(close(w["x"].as_f64().unwrap(), got.x) && close(w["y"].as_f64().unwrap(), got.y), "{name}: {}", got.text);
            match (w.get("room").and_then(Value::as_f64), got.room) {
                (None, None) => {}
                (Some(a), Some(b)) => assert!(close(a, b), "{name}: room of {}", got.text),
                other => panic!("{name}: room of {} {other:?}", got.text),
            }
        }
        let width = |t: &str, size: u32| t.encode_utf16().count() as f64 * 0.56 * f64::from(size) * scale;
        let got = p::place(&wants, f[1], f[2], scale, &width);
        let placed = c["placed"].as_array().unwrap();
        assert_eq!(placed.iter().map(|w| w["text"].as_str().unwrap()).collect::<Vec<_>>(), got.placed.iter().map(|w| w.text.as_str()).collect::<Vec<_>>(), "{name}");
        for (w, g) in placed.iter().zip(&got.placed) {
            assert_eq!((w["size"].as_u64().unwrap(), w["tone"].as_str().unwrap()), (u64::from(g.size), g.tone.as_str()), "{name}: {}", g.text);
            assert!(close(w["x"].as_f64().unwrap(), g.x) && close(w["y"].as_f64().unwrap(), g.y), "{name}: {} at {} {}", g.text, g.x, g.y);
        }
        assert_eq!(c["key"].as_array().unwrap().iter().map(|k| k.as_str().unwrap()).collect::<Vec<_>>(), got.key.iter().map(String::as_str).collect::<Vec<_>>(), "{name}");
        // The rules themselves, whatever the case: nothing under 11, no label on another.
        assert!(got.placed.iter().all(|l| l.size >= 11), "{name}");
        for a in 0..got.placed.len() {
            for b in 0..a {
                let (la, lb) = (&got.placed[a], &got.placed[b]);
                let apart = (la.x - lb.x).abs() >= (width(&la.text, la.size) + width(&lb.text, lb.size)) / 2.0 || (la.y - lb.y).abs() >= 14.0 * scale * 0.9;
                assert!(apart || la.text.encode_utf16().count() <= 2, "{name}: {} lies on {}", la.text, lb.text);
            }
        }
    }
}

#[test]
fn a_share_is_cut_straight_from_its_side_and_a_curve_goes_through_its_points() {
    let s = p::shapes(&obj(r#"{"shapes":[{"shape":"circle","x":50,"y":30,"r":10,"share":0.25,"side":"right"},{"shape":"rect","x":0,"y":0,"w":40,"h":20,"share":0.5}]}"#), &Vars::new());
    assert_eq!(p::share_box(&s[0]).1, [55.0, 20.0, 5.0, 20.0]);
    assert_eq!(p::share_box(&s[1]).1, [0.0, 10.0, 40.0, 10.0]);
    let curve = p::curve(&[(0.0, 0.0), (10.0, 10.0), (20.0, 0.0)], false);
    assert_eq!((curve.len(), curve[0][4], curve[0][5], curve[1][4]), (2, 10.0, 10.0, 20.0));
    assert_eq!(p::curve(&[(0.0, 0.0), (10.0, 10.0), (20.0, 0.0)], true).len(), 3);
}

#[test]
fn a_named_figure_hands_on_its_value_before_it_was_rounded_and_money_as_shown() {
    let root: Value = serde_json::from_str(r#"{"type":"stack","children":[{"type":"slider","name":"miles","min":100,"max":2000,"value":600},{"type":"stat","name":"gallons","label":"Gas","value":"{round(miles / 28, 1)}"},{"type":"stat","name":"cans","label":"Cans","value":"{round(miles / 28, 0)}"},{"type":"stat","name":"more","label":"More","value":"{round(miles / 28, 1) + 1}"},{"type":"stat","name":"monthly","label":"Monthly","value":"{round(1000 / 3, 2)}","unit":"$"}]}"#).unwrap();
    let vars = p::vars(&root, &Vars::new());
    assert_eq!(p::fill("{round(gallons * 3.5, 2)}", &vars), "75"); // not 74.9, the cost of the rounded amount
    assert_eq!(vars["cans"], 21.0);
    assert!((vars["more"] - 22.4).abs() < 1e-9);
    assert_eq!(p::fill("{monthly * 3}", &vars), "999.99"); // money is what is paid
    assert_eq!(p::exact(&Value::from("round(min(a, b) * (c + 1), 1)")), Value::from("{min(a, b) * (c + 1)}"));
    for same in ["{round(a, 0)}", "{round(a)}", "{round(a, 1) * 2}", "{round(a, 1) + round(b, 1)}", "{ceil(a)}", "{round(a, n)}"] {
        assert_eq!(p::exact(&Value::from(same)), Value::from(same));
    }
}

#[test]
fn sum_avg_min_and_max_take_a_whole_list_of_given_numbers() {
    assert_eq!(p::fill("{sum(6.5, 7, 5.5, 8, 7.5, 6, 9)} {round(avg(6.5, 7, 5.5, 8, 7.5, 6, 9), 2)} {max(1, 2, 3, 4, 5, 6, 7, 8, 9, 10)} {min(a, 3)}", &vars(&[("a", 1.0)])), "49.5 7.07 10 1");
}

#[test]
fn compare_written_as_a_part_is_the_table_it_means() {
    let norm = |json: &str| Value::Object(p::norm_part(&obj(json)));
    let is = |json: &str| serde_json::from_str::<Value>(json).unwrap();
    assert_eq!(
        norm(r#"{"type":"compare","title":"Rent or buy","left":"Rent","right":"Buy","rows":[{"label":"Cost","left":"low","right":"high"},["Risk","none",{"text":"some","icon":"warn"}]]}"#),
        is(r#"{"type":"table","title":"Rent or buy","columns":["","Rent","Buy"],"rows":[["Cost","low","high"],["Risk","none",{"text":"some","icon":"warn"}]]}"#)
    );
    assert_eq!(norm(r#"{"type":"compare","columns":["Thing","A","B"],"rows":[["Speed","1","2"],["Price",3,4]]}"#), is(r#"{"type":"table","columns":["Thing","A","B"],"rows":[["Speed","1","2"],["Price","3","4"]]}"#));
    assert_eq!(
        norm(r#"{"type":"compare","a":"Tea","b":"Coffee","items":[{"name":"Caffeine","a":"less","b":"more"},{"name":"Taste","values":["mild","strong"]}]}"#),
        is(r#"{"type":"table","columns":["","Tea","Coffee"],"rows":[["Caffeine","less","more"],["Taste","mild","strong"]]}"#)
    );
    assert_eq!(
        norm(r#"{"type":"compare","name":"Drinks","text":"Tea | Coffee\nCaffeine | low | high\nPick: Tea"}"#),
        is(r#"{"type":"stack","children":[{"type":"table","title":"Drinks","columns":["","Tea","Coffee"],"rows":[["Caffeine","low","high"]]},{"type":"notice","level":"success","title":"Pick","text":"Tea"}]}"#)
    );
    assert_eq!(norm(r#"{"type":"compare","children":[{"type":"text","text":"One"},{"type":"pairs","items":[]}]}"#), is(r#"{"type":"stack","children":[{"type":"text","text":"One"},{"type":"pairs","items":[]}]}"#));
    let unread = r#"{"type":"compare","A":"x","B":"y","rows":["a","b"]}"#;
    assert_eq!(norm(unread), is(unread));
}

#[test]
fn a_heading_row_needs_two_names() {
    // "", Overwatered, Underwatered: one column went under, one name would be left: both go under.
    assert_eq!(p::table_alone(&[1], &[false, true, true], &[false, false, false]), [1, 2]);
    // Item, Price, Notes: two names are left, the grid stays.
    assert_eq!(p::table_alone(&[2], &[true, true, true], &[false, false, false]), [2]);
    // A column of marks stays in the grid; and nothing under, nothing changes.
    assert_eq!(p::table_alone(&[2], &[false, true, true], &[false, true, false]), [2]);
    assert!(p::table_alone(&[], &[false, true], &[false, false]).is_empty());
}

#[test]
fn a_money_sign_behind_a_number_goes_in_front() {
    assert_eq!(p::money_front("2,078 $"), "$2,078");
    assert_eq!(p::money_front("650 \u{2013} 5196 $ gross"), "650 \u{2013} $5196 gross");
    assert_eq!(p::money_front("12.50\u{20ac} a head"), "\u{20ac}12.50 a head");
    assert_eq!(p::money_front("-5 $"), "-$5");
    assert_eq!(p::money_front("3 $ and 4$"), "$3 and $4");
    for same in ["$2,078", "5 US$", "A$ 5", "about $", "x2 $", "$5 $", "5 $x", "1. $"] {
        assert_eq!(p::money_front(same), same);
    }
    assert_eq!(p::figure("{round(a, 0)} $", &vars(&[("a", 2078.0)])), "$2,078");
    // A money sign with words behind it as a unit: the sign in front, the words behind.
    assert_eq!(p::with_unit("5,196", "$ per month"), "$5,196 per month");
    assert_eq!(p::with_unit("40", "$/h"), "$40/h");
    assert_eq!(p::stat_parts("180", "$/mo"), ("$180".to_owned(), Some("/mo".to_owned())));
    assert_eq!(p::stat_parts("251", "$ less"), ("$251".to_owned(), Some("less".to_owned())));
    assert_eq!(p::stat_parts("9.5", "$"), ("$9.50".to_owned(), None));
    assert_eq!(p::stat_parts("12", "km"), ("12".to_owned(), Some("km".to_owned())));
    assert_eq!(p::stat_parts("12 km", "km"), ("12 km".to_owned(), None));
    assert_eq!(p::with_unit("5", "$x"), "5 $x");
    assert_eq!(hearth_core::rich_blocks::with_unit(5196.0, "$ per month"), "$5,196 per month");
    assert_eq!(p::axis_unit("$ per month"), ("$", "per month"));
    assert_eq!(p::axis_unit("hours of sleep"), ("", "hours of sleep"));
    assert_eq!(p::axis_unit("kg"), ("kg", ""));
    assert_eq!(p::axis_unit("$"), ("$", ""));
    assert_eq!(p::money_values(&["650".to_owned(), "487".to_owned()], "$ per month").as_deref(), Some("$650 \u{b7} $487 per month"));
    assert_eq!(p::money_values(&["1".to_owned(), "2".to_owned()], "$").as_deref(), Some("$1 \u{b7} $2"));
    assert_eq!(p::money_values(&["1".to_owned()], "kg"), None);
}

#[test]
fn bars_stand_upright_only_when_every_label_fits_under_its_group() {
    assert!(p::bars_upright(&[30.0, 40.0, 34.0], 150.0));
    assert!(!p::bars_upright(&[30.0, 46.0, 34.0], 150.0));
    assert!(!p::bars_upright(&[], 150.0));
}

#[test]
fn words_outside_a_shape_do_not_name_what_lies_inside_it() {
    // Three rings, one inside the other, and words written over the outer rim: they stay there, not at the small middle one.
    let rings =
        p::shapes(&obj(r#"{"shapes":[{"shape":"circle","x":50,"y":32,"r":28},{"shape":"circle","x":50,"y":32,"r":15.3},{"shape":"circle","x":50,"y":32,"r":5.4},{"shape":"label","x":50,"y":6,"text":"Crust and mantle"}]}"#), &Vars::new());
    assert!(p::owners(&rings, 3.9, 100.0, 64.0).is_empty());
    // A seat in a room with its name right under it: both lie inside the room, so the name is the seat's.
    let room = p::shapes(&obj(r#"{"shapes":[{"shape":"rect","x":0,"y":0,"w":100,"h":60},{"shape":"circle","x":50,"y":30,"r":4},{"shape":"label","x":50,"y":38,"text":"Armchair"}]}"#), &Vars::new());
    assert_eq!(p::owners(&room, 3.9, 100.0, 60.0), std::collections::HashMap::from([(2, 1)]));
}

#[test]
fn a_formula_of_numbers_is_worked_out_also_where_nothing_can_be_set() {
    let none = p::Vars::new();
    assert_eq!(p::fill("{2890 - 35} km thick", &none), "2,855 km thick");
    assert_eq!(p::fill("Use {name} and {a + b} here", &none), "Use {name} and {a + b} here");
    let mut set = p::Vars::new();
    set.insert("b".to_owned(), 2.0);
    assert_eq!(p::fill("{a + 1} km", &set), "\u{2014} km");
}

#[test]
fn small_slips_that_have_one_meaning_are_read_as_meant() {
    let norm = |json: &str| Value::Object(p::norm_part(&obj(json)));
    let is = |json: &str| serde_json::from_str::<Value>(json).unwrap();
    assert_eq!(norm(r#"{"type":"compare","names":"Cloud | Ridge","rows":["Price | 899 | 1,150","Rating | 4.6 | 4.4"]}"#), is(r#"{"type":"table","columns":["","Cloud","Ridge"],"rows":[["Price","899","1,150"],["Rating","4.6","4.4"]]}"#));
    assert_eq!(
        norm(r#"{"type":"steps","title":"Method","lines":["1. Heat the oil | medium heat","2) Add the onion","Blend"]}"#),
        is(r#"{"type":"stack","children":[{"type":"text","text":"Method"},{"type":"list","ordered":true,"items":[{"text":"Heat the oil","detail":"medium heat"},{"text":"Add the onion"},{"text":"Blend"}]}]}"#)
    );
    assert_eq!(norm(r#"{"type":"steps","items":[{"title":"Soak","text":"20 minutes"},{"text":"Drain"}]}"#), is(r#"{"type":"list","ordered":true,"items":[{"text":"Soak","detail":"20 minutes"},{"text":"Drain"}]}"#));
    assert_eq!(norm(r#"{"type":"steps","lines":["1. One",{"n":2}]}"#), is(r#"{"type":"steps","lines":["1. One",{"n":2}]}"#));
    assert_eq!(
        norm(r#"{"type":"table","columns":["Sign","Too wet"],"rows":[["Soil",[{"text":"Soggy","icon":"warn","tone":"bad"}]],["Leaves",["soft"]],["Pot","[[{\"text\":\"Heavy\",\"icon\":\"info\"}]]"],["Note","[sic] {not json}"]]}"#),
        is(r#"{"type":"table","columns":["Sign","Too wet"],"rows":[["Soil",{"text":"Soggy","icon":"warn","tone":"bad"}],["Leaves","soft"],["Pot",{"text":"Heavy","icon":"info"}],["Note","[sic] {not json}"]]}"#)
    );
    assert_eq!(norm(r#"{"type":"chart","kind":"stacked","labels":["Last week"]}"#), is(r#"{"type":"chart","kind":"bar","labels":["Last week"],"stacked":true}"#));
    assert_eq!(norm(r#"{"type":"form","children":[{"name":"role","label":"The job"},{"type":"text","text":"x"}]}"#), is(r#"{"type":"form","children":[{"type":"field","name":"role","label":"The job"},{"type":"text","text":"x"}]}"#));
    assert_eq!(norm(r#"{"type":"field","name":"format","options":"Video call, Phone, In person"}"#), is(r#"{"type":"field","name":"format","options":["Video call","Phone","In person"]}"#));
    let line = r#"{"type":"chart","kind":"line","labels":["a"]}"#;
    assert_eq!(norm(line), is(line));
}
