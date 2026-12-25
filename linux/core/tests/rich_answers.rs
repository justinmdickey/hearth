//! What goes to the assistant when something in a layout is answered: the cases the phone and this
//! app must read alike. The file is the phone's test fixture. Invented data only.

use hearth_core::rich_axis;
use hearth_core::rich_pieces::{self, Vars};
use hearth_core::rich_sheet::{self as sheet, Sheet};
use hearth_core::rich_table;
use hearth_core::rich_ui::{self, Ui};
use serde_json::Value;

fn shared() -> Value {
    serde_json::from_str(include_str!("../../../app/src/test/resources/fixtures/ui-answers.json")).expect("the shared cases are JSON")
}

fn read(v: &Value) -> Ui {
    let r = rich_ui::reading("", &v.to_string());
    assert!(r.broken.is_empty() && r.trims.is_empty(), "{v}: {:?} {:?}", r.broken, r.trims);
    r.ui.expect("it can be drawn")
}

fn all(v: &Value) -> impl Iterator<Item = &Value> {
    v.as_array().expect("a list").iter()
}

fn words(v: &Value) -> Vec<String> {
    all(v).map(|w| w.as_str().expect("words").to_owned()).collect()
}

/// Only its words are shown, and it is found again among what was said later.
fn sent(text: &str, id: &str) -> serde_json::Map<String, Value> {
    assert!(!hearth_core::rich_blocks::shown_text(text).contains("```"));
    assert_eq!(sheet::find(&["Hello".to_owned(), text.to_owned(), "And then?".to_owned()], "e:0/other"), None);
    sheet::find(&["Hello".to_owned(), text.to_owned(), "And then?".to_owned()], id).expect("the answer is found again")
}

#[test]
fn a_list_or_a_table_that_was_changed_is_sent_and_read_back_alike() {
    for c in all(&shared()["sheets"]) {
        let name = &c["name"];
        let ui = read(&c["node"]);
        let s = Sheet::of(&ui.root, &Vars::new(), None);
        assert_eq!(s.is_some(), c["sheet"] != false, "{name}");
        let Some(s) = s else { continue };
        let mut now = s.start();
        for step in all(&c["do"]) {
            let at = |i: usize| step[i].as_u64().unwrap() as usize;
            match step[0].as_str().unwrap() {
                "move" => Sheet::shift(&mut now, at(1), at(2)),
                "set" => s.set(&mut now, at(1), at(2), step[3].as_str().unwrap()),
                "drop" => Sheet::drop(&mut now, at(1)),
                _ => Sheet::add(&mut now, step[1].as_str().unwrap()),
            }
        }
        assert_eq!(s.changed(&now), c["changed"] != false, "{name}");
        assert_eq!(s.restore(&Sheet::write(&now)).as_ref(), Some(&now), "{name}");
        if let Some(total) = c.get("total") {
            assert_eq!(s.total_now(&now), Some(words(total)), "{name}");
        }
        if let Some(answer) = c.get("answer").and_then(Value::as_str) {
            assert_eq!(s.answer("e:0/x", &now), answer, "{name}");
            assert_eq!(s.read(&sent(answer, "e:0/x")), Some(now), "{name}");
        }
    }
}

#[test]
fn a_kept_change_of_another_list_is_not_used() {
    let list = |items: &str| Sheet::of(&read(&serde_json::from_str(&format!(r#"{{"type":"list","edit":true,"items":[{items}]}}"#)).unwrap()).root, &Vars::new(), None).unwrap();
    let kept = Sheet::write(&list(r#""A","B","C""#).start());
    assert_eq!(list(r#""A","B""#).restore(&kept), None);
    assert_eq!(list(r#""A","B""#).restore(&Value::from("nonsense")), None);
}

#[test]
fn a_bare_number_keeps_the_sign_and_the_unit() {
    for c in all(&shared()["like"]) {
        let c = words(c);
        assert_eq!(sheet::like(&c[0], &c[1]), c[2], "{c:?}");
    }
}

#[test]
fn a_table_is_filtered_by_every_word() {
    let f = &shared()["filter"];
    let rows: Vec<Vec<String>> = all(&f["rows"]).map(words).collect();
    let rows: Vec<Vec<&str>> = rows.iter().map(|r| r.iter().map(String::as_str).collect()).collect();
    for c in all(&f["cases"]) {
        let want: Vec<usize> = all(&c[1]).map(|n| n.as_u64().unwrap() as usize).collect();
        assert_eq!(rich_table::matching(&rows, c[0].as_str().unwrap()), want, "{c}");
    }
}

#[test]
fn several_questions_go_out_as_one_answer() {
    for c in all(&shared()["picks"]) {
        let root = read(&c["layout"]).root;
        assert!(sheet::together(&root));
        let picked: sheet::Picks = c["picked"].as_object().unwrap().iter().map(|(k, v)| (k.clone(), all(v).map(|n| n.as_u64().unwrap() as usize).collect())).collect();
        let answer = c["answer"].as_str().unwrap();
        assert_eq!(sheet::picks(&root, "e:0/choices", c["title"].as_str().unwrap(), &picked), answer);
        let back = sheet::read_picks(&root, &sent(answer, "e:0/choices"));
        for (name, at) in back {
            let mut want = picked.get(&name).cloned().unwrap_or_default();
            want.sort_unstable();
            assert_eq!(at, want, "{name}");
        }
    }
}

#[test]
fn a_button_sends_the_values_that_were_set() {
    for c in all(&shared()["buttons"]) {
        let root = read(&c["layout"]).root;
        let setters = sheet::setters(&root);
        let stand: sheet::Stand = c["set"].as_object().unwrap().iter().map(|(k, v)| (k.clone(), v.as_f64().unwrap())).collect();
        let vars = rich_pieces::vars(&Value::Object(root.props.clone()), &stand.iter().filter(|(k, _)| *k != "size").map(|(k, v)| (k.clone(), *v)).collect());
        let answer = c["answer"].as_str().unwrap();
        assert_eq!(sheet::pressed(c["send"].as_str().unwrap(), "e:0/set", "Book", &setters, &stand, &vars), answer, "{}", c["name"]);
        if answer.contains("```") {
            let back = sheet::read_set(&setters, &sent(answer, "e:0/set"));
            assert!(setters.iter().all(|s| back[&s.name] == stand.get(&s.name).copied().unwrap_or(s.first)));
        }
    }
}

#[test]
fn the_legend_hides_a_series_and_never_all_of_them() {
    let places = |v: &Value| all(v).map(|n| n.as_u64().unwrap() as usize).collect::<Vec<_>>();
    for c in all(&shared()["legend"]["cases"]) {
        let at = |i: usize| c[i].as_u64().unwrap() as usize;
        assert_eq!(rich_axis::hide(&places(&c[0]), at(1), at(2)), places(&c[3]), "{c}");
    }
}
