//! Layouts the server lets through and the phone's reading (tests/rich.rs) leaves pieces out of:
//! everything written as tags, a week of tabs, and the reason when a piece is left out.

use hearth_core::rich_ui::{self, Ui};

fn read(body: &str) -> Ui {
    rich_ui::parse("", body).unwrap_or_else(|| panic!("no layout: {body}"))
}

fn kinds(u: &Ui) -> Vec<&str> {
    let mut all = Vec::new();
    u.root.walk(&mut |n| all.push(n.kind.as_str()));
    all
}

#[test]
fn what_tags_hold_inside_becomes_the_same_tree_as_json() {
    let u = read(
        r#"<stack>
  <!-- the week -->
  <tabs>
    <tab title="Week"><chart kind="bar" stacked unit="steps" labels="Mon|Tue"><series name="Steps" values="6200|8,100"/><series name="Goal" values="-|9000"/></chart></tab>
    <tab title='Table'>In numbers:<table cols="Day|Steps"><row>Mon|6200</row><row>Tue|8100</row></table></tab>
  </tabs>
  <pairs><pair label="Bed" value="2"/><pair label="Path">1 &amp; a half</pair><total label="All" value="3"/></pairs>
  <list ordered><item>Dig</item><item detail="by hand">Sow</item></list>
  <timeline><event when="9 AM" title="Leave"/><event when="Noon" detail="by the lake">Lunch</event></timeline>
  <sources><source title="Beds" url="https://example.com/beds"/></sources>
  <card title="Roses">Water them. <stat label="Beds" value="4"/></card>
</stack>"#,
    );
    assert_eq!((u.partial, u.missing.as_slice()), (false, &[][..]));
    assert_eq!(kinds(&u), ["stack", "tabs", "chart", "text", "table", "pairs", "list", "timeline", "sources", "card", "text", "stat"]);
    let tabs = &u.root.kids[0].tabs;
    assert_eq!(tabs.iter().map(|t| t.0.as_str()).collect::<Vec<_>>(), ["Week", "Table"]);
    let chart = tabs[0].1[0].chart().unwrap();
    assert_eq!((chart.stacked, &chart.series[0].values, &chart.series[1].values), (true, &vec![Some(6200.0), Some(8100.0)], &vec![None, Some(9000.0)]));
    let table = tabs[1].1[1].table().unwrap();
    assert_eq!((table.columns, table.rows[1].clone()), (vec!["Day".to_owned(), "Steps".into()], vec!["Tue".to_owned(), "8100".into()]));
    assert_eq!(u.root.kids[1].pairs()[1..], [("Path".to_owned(), "1 & a half".to_owned(), false), ("All".into(), "3".into(), true)]);
    assert_eq!(u.root.kids[3].timeline().unwrap().events.len(), 2);
}

#[test]
fn several_things_side_by_side_as_tags_are_one_layout() {
    let u = read("<stat label=\"Beds\" value=\"4\"/>\n<stat label=\"Paths\" value=\"2\"/>");
    assert_eq!(kinds(&u), ["stack", "stat", "stat"]);
    let w = read("<weather>\nPlace: Springfield\n  Units: F, mph, in\nNow: 41 | cloudy\n</weather>");
    assert_eq!(w.root.s("body").as_deref(), Some("Place: Springfield\nUnits: F, mph, in\nNow: 41 | cloudy"));
}

fn tabs(n: usize) -> String {
    let all: Vec<_> = (1..=n).map(|i| format!(r#"{{"title":"Day {i}","children":["Dinner {i}"]}}"#)).collect();
    format!(r#"{{"type":"stack","children":["This week's dinners",{{"type":"tabs","tabs":[{}]}}]}}"#, all.join(","))
}

#[test]
fn a_week_of_tabs_is_drawn() {
    for n in [2, 5, 6, 7, 8] {
        let u = read(&tabs(n));
        assert_eq!((u.partial, u.root.kids[1].tabs.len()), (false, n));
    }
    // More than eight: the first seven stay, the rest become sections of a last tab. Nothing is refused.
    for n in [9, 12, 13, 30] {
        let u = read(&tabs(n));
        let all = &u.root.kids[1].tabs;
        let last = &all[7];
        assert_eq!((u.partial, u.missing.len(), all.len(), all[6].0.as_str(), last.0.as_str()), (false, 0, 8, "Day 7", "More"), "{n}");
        assert_eq!(last.1.len(), (n - 7).min(12), "{n}");
        assert_eq!((last.1[0].kind.as_str(), last.1[0].s("title").as_deref(), last.1[0].kids[0].s("text").as_deref()), ("section", Some("Day 8"), Some("Dinner 8")));
    }
}

#[test]
fn tabs_with_other_names_for_the_same_things_are_read() {
    let u = read(r#"{"type":"tabs","tabs":[{"label":"Mon","content":[{"type":"text","text":"Tacos"}]},{"name":"Tue","children":"Soup"}]}"#);
    let titles: Vec<_> = u.root.tabs.iter().map(|t| (t.0.as_str(), t.1.len())).collect();
    assert_eq!((u.partial, titles), (false, vec![("Mon", 1), ("Tue", 1)]));
}

#[test]
fn a_piece_that_is_left_out_says_why_in_plain_words() {
    let why = |piece: &str| read(&format!(r#"{{"type":"stack","children":["Fine",{piece}]}}"#)).missing.join(" / ");
    for (piece, said) in [
        (r#"{"type":"stat","label":"Beds"}"#, "Stat shown as words: it needs a label and a value"),
        (r#"{"type":"tabs"}"#, "Tabs left out: there are no tabs in it"),
        (r#"{"type":"tabs","tabs":[{"title":"A"},{"title":"B"}]}"#, "Tabs shown as words: the tab “A” has nothing in it"),
        (r#"{"type":"table","columns":["a","b"],"rows":[["1"]]}"#, ""),
        (r#"{"type":"table","columns":["a","b"],"rows":[[1,2,3,4,5,6,7,8,9]]}"#, "Table shown as words: row 1 has 9 cells, and there are 2 columns"),
        (r#"{"type":"chart","kind":"pie","labels":["a"],"series":[{"name":"s","values":[1]}]}"#, "Chart left out: only bar and line charts can be drawn, not “pie”"),
        (r#"{"type":"chart","kind":"bar","labels":["a","b"],"series":[{"name":"s","values":[1]}]}"#, "Chart left out: “s” has 1 value, and there are 2 labels"),
        (r##"{"type":"card","color":"#ff0000","children":[]}"##, "Card left out: it asks for a color of its own"),
        (r#"{"label":"x"}"#, "A piece shown as words: it does not say what it is"),
        (r#"{"type":"carousel","items":[1]}"#, "Carousel shown as words: this app does not know it"),
        (r#"{"type":"meter","value":"half"}"#, "Meter shown as words: its value is not a number"),
    ] {
        assert_eq!(why(piece), said);
    }
    let deep = why(r#"{"type":"card","title":"In","children":[{"type":"stat","label":"Beds"},{"type":"text","text":"ok"}]}"#);
    assert_eq!(deep, "Stat shown as words: it needs a label and a value");
    // The words stand where the piece stood.
    let u = read(r#"{"type":"stack","children":["Fine",{"type":"stat","label":"Beds"},"After"]}"#);
    let texts: Vec<_> = u.root.kids.iter().map(|k| k.s("text").unwrap_or_default()).collect();
    assert_eq!((u.partial, texts), (true, vec!["Fine".to_owned(), "Beds".to_owned(), "After".to_owned()]));
}

#[test]
fn a_layout_that_cannot_be_drawn_at_all_says_why() {
    assert_eq!(rich_ui::problem(r#"{"type":"stat","label":"Beds"}"#), "It needs a label and a value");
    assert_eq!(rich_ui::problem("just words"), "It is neither JSON nor tags");
    assert_eq!(rich_ui::problem("<card><stat/>"), "Its tags do not close as they open");
    assert_eq!(rich_ui::problem(&format!(r#"{{"type":"text","text":"{}"}}"#, "a".repeat(12_000))), "It is longer than 12,000 characters");
}
