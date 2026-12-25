//! Find in chat (`HEARTH_WALK=find`, with `HEARTH_FAKE_FIND=120` and `HEARTH_FAKE_PARTS=1`): from
//! the newest match up, through folds, a chart and steps, to rows that were not built; what it says
//! of a chat that is not all here; and that the page stays where it is.

use super::rich::all;
use super::sizes::press;
use super::*;
use gtk::gdk::{Key, ModifierType};
use hearth_core::find::{NONE, SEARCHING};

/// The words that are marked now, with a letter after them where we are.
fn marked(page: &gtk::Widget) -> Vec<(gtk::Label, String, bool)> {
    let mut out = Vec::new();
    for l in all::<gtk::Label>(page).into_iter().filter(|l| l.is_mapped()) {
        let text = l.text().to_string();
        let Some(list) = l.attributes() else { continue };
        let mut strong = Vec::new();
        for a in list.attributes() {
            if a.type_() == gtk::pango::AttrType::BackgroundAlpha {
                let v = a.downcast_ref::<gtk::pango::AttrInt>().map_or(0, |a| a.value());
                strong.push((a.start_index() as usize, a.end_index() as usize, v > 20000));
            }
        }
        out.extend(strong.into_iter().filter_map(|(a, b, here)| Some((l.clone(), text.get(a..b)?.to_owned(), here))));
    }
    out
}

pub async fn walk(app: Rc<App>, dir: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    let _ = std::fs::create_dir_all(&dir);
    app.connect.fill(&server, &token);
    app.connect_with(server, token).await;
    until("connected", || app.session.borrow().as_ref().is_some_and(|s| !s.chats.is_empty()) && idle(&app)).await;
    app.open_chat("chat-garden", true);
    let pane = app.shell.pane.clone();
    let page: gtk::Widget = pane.page().clone().upcast();
    let find = &pane.find;
    let bar: gtk::Widget = find.root.clone().upcast();
    let adj = pane.scroller.vadjustment();
    until("the garden", || idle(&app) && has_text(&page, "That is all.")).await;
    pause(400).await;
    if pane.row_counts().1 == 0 {
        fail("all rows are built: there is nothing to build for a match");
    }
    let says = |words: &str| has_text(&bar, words);
    let here = || marked(&page).into_iter().find(|m| m.2).map(|m| (m.0, m.1));
    // Where the match is, from the top of the page.
    let top = |l: &gtk::Label| l.compute_point(&pane.scroller, &gtk::graphene::Point::new(0.0, 0.0)).map_or(-1.0, |p| p.y());
    let seen = |l: &gtk::Label| top(l) + l.height() as f32 > 0.0 && top(l) < pane.scroller.height() as f32 - 20.0;

    // ---- it opens where we are, and starts at the newest match ----
    let at = adj.value();
    press(&app, Key::f, ModifierType::CONTROL_MASK);
    pause(300).await;
    if !find.has_focus() || (adj.value() - at).abs() > 1.0 {
        fail("the bar has no keyboard, or the page moved");
    }
    shot(&app, &dir, "find-open").await;
    find.set_words("garlic");
    until("the newest match", || says("1 of 6") && here().is_some_and(|(l, w)| w == "garlic" && l.text() == "Press the garlic in" && seen(&l))).await;
    if !find.has_focus() {
        fail("going to a step took the keyboard");
    }
    press(&app, Key::g, ModifierType::CONTROL_MASK);
    until("the chart is marked as a whole", || says("2 of 6") && super::find(&page, &|w| w.has_css_class("found")).is_some()).await;
    pause(500).await;
    shot(&app, &dir, "find-chart").await;
    find.next(&pane, true);
    until("the fold opened", || says("3 of 6") && here().is_some_and(|(l, _)| l.text() == "A garlic planter and a rake." && seen(&l))).await;
    find.next(&pane, true);
    until("the paragraph", || says("4 of 6") && here().is_some_and(|(l, _)| l.text().starts_with("Put the garlic") && seen(&l))).await;
    pause(500).await;
    shot(&app, &dir, "find-words").await;
    find.next(&pane, true);
    until("the cell", || says("5 of 6") && here().is_some_and(|(l, w)| w == "Garlic" && l.text() == "Garlic" && seen(&l))).await;
    if marked(&page).len() < 4 {
        fail("the other matches are not marked");
    }
    pause(500).await;
    shot(&app, &dir, "find-cell").await;
    // The first message: its row was not built, and it is written another way.
    find.next(&pane, true);
    until("the first message", || says("6 of 6") && here().is_some_and(|(l, w)| w == "GÄRLIC" && seen(&l) && top(&l) >= 0.0)).await;
    pause(500).await;
    shot(&app, &dir, "find-first").await;
    find.next(&pane, true);
    until("around to the newest", || says("1 of 6") && here().is_some_and(|(l, _)| l.text() == "Press the garlic in" && seen(&l))).await;
    press(&app, Key::G, ModifierType::CONTROL_MASK | ModifierType::SHIFT_MASK);
    until("around the other way", || says("6 of 6")).await;
    find.next(&pane, false);
    until("a cell again", || says("5 of 6") && here().is_some_and(|(l, _)| seen(&l))).await;
    pause(500).await;

    // ---- an answer that comes moves nothing, and closing leaves the page there ----
    let (cell, _) = here().unwrap_or_else(|| fail("no match"));
    let was = top(&cell);
    pane.set_text("Give me the long version");
    pane.send();
    until("it runs", || !idle(&app)).await;
    find.next(&pane, true);
    find.next(&pane, false);
    until("the cell while it runs", || says("5 of") && here().is_some_and(|(l, _)| l == cell && seen(&l))).await;
    pause(500).await;
    let was = if (top(&cell) - was).abs() < 1.0 { was } else { top(&cell) };
    until("the answer is there", || idle(&app)).await;
    pause(400).await;
    if (top(&cell) - was).abs() > 1.0 {
        fail(&format!("the match went from {was} to {} while an answer came", top(&cell)));
    }
    press(&app, Key::Escape, ModifierType::empty());
    pause(400).await;
    if find.is_open() || (top(&cell) - was).abs() > 1.0 || !marked(&page).is_empty() || super::find(&page, &|w| w.has_css_class("found")).is_some() {
        fail("closing it moved the page or left marks");
    }
    if pane.root.root().and_then(|r| r.focus()).as_ref() != Some(pane.input.upcast_ref()) {
        fail("the keyboard is not in the message box");
    }

    // ---- nothing to be found ----
    find.begin(&pane);
    find.set_words("walnut");
    until("no matches", || says(NONE)).await;
    pause(300).await;
    shot(&app, &dir, "find-none").await;
    app.open_chat("chat-bike", true);
    until("another chat has no bar", || idle(&app) && !find.is_open()).await;

    // ---- a chat that changed engine: its earlier part is searched too ----
    until("the models are there", || pane.pick_listed("kindle-code")).await;
    until("the earlier part", || pane.parts.root.is_visible() && has_text(&page, "Earlier · with") && idle(&app)).await;
    pause(400).await;
    find.begin(&pane);
    find.set_words("clean and oil");
    until("it is in the earlier part", || {
        if says(NONE) {
            fail("nothing was found before the earlier part was read");
        }
        says("1 of ") && !says(SEARCHING) && here().is_some_and(|(l, w)| w == "Clean and oil" && seen(&l))
    })
    .await;
    pause(400).await;
    shot(&app, &dir, "find-earlier").await;
    app.set_size(150);
    pause(800).await;
    if !here().is_some_and(|(l, _)| seen(&l)) {
        fail("the match is not on the page in larger letters");
    }
    shot(&app, &dir, "find-large").await;
    app.set_size(crate::ui::scale::DEFAULT);
    find.close(&pane);
    println!("walk done");
    app.end_session();
    std::process::exit(0);
}
