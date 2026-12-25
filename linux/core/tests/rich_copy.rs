//! What is copied from an answer: over many pieces, and the whole of it.

use hearth_core::rich::parse;
use hearth_core::rich_copy::{answer, chart_rows, cover, join, line_at, links, tabbed, taken, word_at, Gap, Piece, Spot};
use pretty_assertions::assert_eq;

fn spot(piece: usize, at: usize) -> Spot {
    Spot { piece, at }
}

fn piece(text: &str, gap: Gap) -> Piece {
    Piece { text: text.to_owned(), mark: None, from_start: true, gap }
}

#[test]
fn a_selection_covers_the_pieces_between_its_ends_whichever_way_it_was_drawn() {
    let lens = [10, 0, 5, 8];
    let there = cover(&lens, spot(0, 4), spot(3, 2));
    assert_eq!(there, vec![(0, 4..10), (1, 0..0), (2, 0..5), (3, 0..2)]);
    assert_eq!(cover(&lens, spot(3, 2), spot(0, 4)), there);
    assert_eq!(cover(&lens, spot(2, 4), spot(2, 1)), vec![(2, 1..4)]);
}

#[test]
fn a_piece_only_touched_at_its_edge_is_not_in_it() {
    let lens = [10, 5, 8];
    assert_eq!(cover(&lens, spot(0, 10), spot(2, 0)), vec![(1, 0..5)]);
    assert_eq!(cover(&lens, spot(1, 3), spot(1, 3)), vec![]);
    // Places that are no longer there.
    assert_eq!(cover(&lens, spot(2, 3), spot(9, 9)), vec![(2, 3..8)]);
    assert_eq!(cover(&lens, spot(7, 0), spot(9, 9)), vec![]);
    assert_eq!(cover(&[], spot(0, 0), spot(1, 1)), vec![]);
}

#[test]
fn pieces_are_joined_as_a_person_would_write_them() {
    let item = |text: &str, mark: &str, deep, gap| Piece { mark: Some((mark.to_owned(), deep)), ..piece(text, gap) };
    let all = [
        piece("Tip", Gap::Block),
        piece("Bring a map.", Gap::Line),
        item("One", "•", 0, Gap::Block),
        item("Deeper", "•", 1, Gap::Line),
        item("First", "1.", 0, Gap::Block),
        piece("City", Gap::Block),
        piece("Days", Gap::Cell),
        piece("Total", Gap::Line),
        piece("$6", Gap::Pair),
        piece("GB", Gap::Word),
        piece("new", Gap::Comma),
    ];
    assert_eq!(join(&all), "Tip\nBring a map.\n\n- One\n  - Deeper\n\n1. First\n\nCity\tDays\nTotal: $6 GB, new");
}

#[test]
fn a_mark_comes_along_only_with_the_start_of_its_line() {
    let half = Piece { mark: Some(("•".to_owned(), 0)), from_start: false, ..piece("e", Gap::Line) };
    let whole = Piece { mark: Some(("•".to_owned(), 0)), ..piece("Two", Gap::Line) };
    assert_eq!(join(&[half, whole.clone()]), "e\n- Two");
    assert_eq!(join(&[whole]), "Two", "words of one line are just words");
}

#[test]
fn a_link_brings_its_address_when_its_words_do_not_say_it() {
    let m = "See <b>the</b> <a href=\"https://example.com/a?b=1&amp;c=2\">field &amp; guide</a>, <a href=\"https://example.com\">example.com</a> or <a href=\"mailto:a@example.com\">write</a>.";
    let text = "See the field & guide, example.com or write.";
    let l = links(m);
    assert_eq!(l.iter().map(|(r, _)| &text[r.clone()]).collect::<Vec<_>>(), ["field & guide", "example.com", "write"]);
    assert_eq!(taken(text, &l, 0..text.len()), "See the field & guide (https://example.com/a?b=1&c=2), example.com or write (a@example.com).");
    assert_eq!(taken(text, &l, 0..13), "See the field", "part of a link is only its words");
    assert_eq!(taken("é", &[], 1..9), "é", "never in the middle of a letter");
}

#[test]
fn a_double_press_takes_a_word_and_a_triple_one_a_line_of_code() {
    let t = "Don't touch it, é là.";
    let word = |at| &t[word_at(t, at)];
    assert_eq!([word(0), word(3), word(5), word(12), word(14), word(16), word(t.len())], ["Don't", "Don't", " ", "it", ",", "é", "."]);
    assert_eq!(word_at("", 0), 0..0);
    let code = "one\ntwo two\n\nlast";
    assert_eq!([line_at(code, 1), line_at(code, 6), line_at(code, 12), line_at(code, 99)], [0..3, 4..11, 12..12, 13..17]);
}

#[test]
fn ordinary_markdown_is_copied_as_it_was_written() {
    let src = "# Title\n\nSome **bold** text with a [link](https://example.com).\n\n1. one\n   - deeper\n2. two\n\n| a | b |\n|---|---|\n| 1 | 2 |\n\n```rust\nfn main() {}\n```\n\n- [x] done\n\n$$\nx^2\n$$\n\n> said";
    assert_eq!(answer(src), src);
}

#[test]
fn drawn_blocks_become_words_and_what_is_folded_is_in_it() {
    let src = "Look:\n\n> [!TIP]\n> The desk opens\n> at **7 AM**.\n\n````details How it works\nIt holds back **sand**.\n\n- Lasts six months\n\n```card\nPrice: $12\n```\n````\n\nBye.";
    assert_eq!(answer(src), "Look:\n\nTip\nThe desk opens\nat **7 AM**.\n\nHow it works\nIt holds back **sand**.\n\n- Lasts six months\n\nPrice: $12\n\nBye.");
    let ui = "```ui Trip\n{\"type\":\"stack\",\"children\":[{\"type\":\"stat\",\"label\":\"Beds\",\"value\":\"6\",\"delta\":\"2 more\"},{\"type\":\"meter\",\"label\":\"Disk\",\"value\":72,\"unit\":\"%\"},{\"type\":\"section\",\"title\":\"More\",\"collapsed\":true,\"children\":[\"Hidden.\"]},{\"type\":\"tabs\",\"tabs\":[{\"title\":\"Plan\",\"children\":[{\"type\":\"list\",\"ordered\":true,\"items\":[{\"text\":\"Mix\",\"detail\":\"10 minutes\"},\"Rest\"]}]},{\"title\":\"Costs\",\"children\":[\"About $6.\"]}]},{\"type\":\"button\",\"label\":\"Bake it\"}]}\n```";
    assert_eq!(answer(ui), "Trip\nBeds: 6 (2 more)\nDisk: 72%\n\nMore\nHidden.\n\nPlan\n1. Mix\n  10 minutes\n2. Rest\n\nCosts\nAbout $6.");
}

#[test]
fn a_chart_is_its_numbers() {
    let src = "```chart bar\nunit: GB\nref: 32 limit\n| Box | Used | Free |\n|---|---|---|\n| Photos | 28 | 4 |\n| Music | 12.5 | - |\n```";
    assert_eq!(answer(src), "|  | Used (GB) | Free (GB) |\n|---|---|---|\n| Photos | 28 | 4 |\n| Music | 12.5 |  |\n\nlimit: 32 GB");
    let [hearth_core::rich::Block::Chart(c)] = &parse(src)[..] else { panic!("a chart") };
    assert_eq!(tabbed(&chart_rows(c)), "\tUsed (GB)\tFree (GB)\nPhotos\t28\t4\nMusic\t12.5\t");
}

/// Each reply of the pretend server: no block is left out and none comes as raw data.
#[test]
fn every_kind_of_block_has_words() {
    let cases = [
        ("```card\nHotel: Harbour House\nNights: 3\n```", "Hotel: Harbour House\nNights: 3"),
        ("```choices\nWhich?\n- Lake\n- Ridge\n```", "Which?\n- Lake\n- Ridge"),
        ("```form Trip\nname | text | Name | required\nstyle | choice | Pace | options=Slow, Fast | default=Slow\n```", "Trip\n- Name\n- Pace: Slow"),
        ("```map\nplace: Quay\naddress: 12 Quay Street\nnote: Ring twice\n```", "Quay\n12 Quay Street\nRing twice\nhttps://"),
        (
            "```weather\nplace: Springfield\nunits: F, mph, in\nnow: 41 | partly-cloudy | feels 36\nhour: 2026-01-16T15:00 | 50 | rainy | 40\nday: 2026-01-17 | 38 | 47 | rainy | 0.4\n```",
            "Springfield\nNow 41°, partly cloudy, feels 36°\n3:00 PM: 50°, rainy, 40%\n2026-01-17: 38° to 47°, rainy, 0.4 in",
        ),
        ("```timeline Move\n8 AM | Van | Two movers\n4 PM | Boxes\n```", "Move\n- 8 AM: Van (Two movers)\n- 4 PM: Boxes"),
        ("```compare Bikes\nRoad | Gravel\nWeight | 8 kg | 9 kg\nTires | 28 | 42\npick: Gravel\n```", "Bikes\n\n|  | Road | Gravel |\n|---|---|---|\n| Weight | 8 kg | 9 kg |\n| Tires | 28 | 42 |\n\nPick: Gravel"),
        ("```steps Filter\n1. Tap off | Under the sink\n2. Unscrew\n```", "Filter\n1. Tap off\n   Under the sink\n2. Unscrew"),
        ("```gauge Memory\nlabel: In use\nvalue: 26\nmax: 32\nunit: GB\nthreshold: 24\n```", "Memory\nIn use: 26GB of 32GB\nLimit: 24GB"),
        ("```diff src/lib.rs\n-a\n+b\n```", "src/lib.rs\n```diff\n-a\n+b\n```"),
        ("```sources\nBirds | https://example.com/birds | Second edition\nWalk | files/notes/walk.txt\n```", "Sources\n1. Birds (https://example.com/birds), Second edition\n2. Walk (walk.txt)"),
        ("```audio\ntitle: Voice note\nsrc: files/sound/note.wav\n```", "Voice note"),
        ("```device\nentity: light.desk\nname: Desk\n```", "Desk"),
        ("```calc\nBill = slider 10 to 200, start 50\nTip: ${Bill * 0.2}\n```", "Bill: 50\nTip: $10"),
        ("```board Releases\nRecipe box | Shopping list | ready\n```", "Releases\nReady, not deployed\n- Recipe box: Shopping list"),
        ("```ui\n{\"type\":\"stat\",\"label\":\"Race\",\"until\":\"2026-06-13T09:00\"}\n```", "Race: Jun 13, 2026, 9:00 AM"),
        ("```ui\n{\"type\":\"pairs\",\"items\":[{\"label\":\"Weight\",\"spark\":[71,70.2]}]}\n```", "Weight: 70.2"),
        (
            "```ui\n{\"type\":\"lanes\",\"title\":\"Thursday\",\"labels\":[\"1 PM\",\"2 PM\",\"3 PM\"],\"rows\":[{\"label\":\"Ada\",\"items\":[{\"from\":0,\"to\":1,\"label\":\"free\"},{\"from\":2}]},{\"label\":\"Ben\",\"items\":[]}]}\n```",
            "Thursday\nAda: 1 PM free, 3 PM",
        ),
        ("```artifact Garden plan\n<p>hi</p>\n```", "Garden plan"),
        ("```mermaid\ngraph TD\n```", "```mermaid\ngraph TD\n```"),
        ("```ui\n{\"type\":\"nothing-known\",\"x\":[1,2\n```", "```\n{\"type\":\"nothing-known\",\"x\":[1,2\n```"),
    ];
    for (src, says) in cases {
        let got = answer(src);
        assert!(got.starts_with(says), "{src}\n---\n{got}\n--- is not\n{says}");
    }
    assert_eq!(answer("```card\nHotel: Harb"), "```card\nHotel: Harb", "one that never ended is as it came");
}

#[test]
fn a_list_in_a_list_is_deeper() {
    use hearth_core::markdown::{parse, MdBlock};
    let items = |src: &str| parse(src).into_iter().filter_map(|b| if let MdBlock::List { items, .. } = b { Some(items) } else { None }).collect::<Vec<_>>();
    assert_eq!(items("- a\n  - b\n    - c\n  - d\n- e"), [["a", "\tb", "\t\tc", "\td", "e"].map(str::to_owned).to_vec()]);
    assert_eq!(items("1. a\n   - b\n2. c"), [vec!["a".to_owned()], vec!["\tb".to_owned()], vec!["c".to_owned()]]);
    // A list that starts away from the edge is not in another one.
    assert_eq!(items("  - a\n  - b\n\nText\n\n  - c"), [vec!["a".to_owned(), "b".to_owned()], vec!["c".to_owned()]]);
}
