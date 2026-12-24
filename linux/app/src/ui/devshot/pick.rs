//! Selecting over a whole answer, by the coordinates a mouse would have (a headless screen has
//! none): everything that can be read in every kind of reply can be picked and copied.

use gtk::graphene::Point;

use super::rich::{all, card, show};
use super::*;

/// Where the letter at byte `at` of a label is on the page, a little into it.
pub fn point(app: &App, l: &gtk::Label, at: usize) -> (f64, f64) {
    let end = at >= l.text().len();
    let r = l.layout().index_to_pos(at as i32);
    let px = |v: i32| v as f32 / gtk::pango::SCALE as f32;
    let (ox, oy) = l.layout_offsets();
    let p = Point::new(px(r.x()) + ox as f32 + if end { 3.0 } else { 0.5 }, px(r.y() + r.height() / 2) + oy as f32);
    let p = l.compute_point(app.shell.pane.page(), &p).unwrap_or_else(|| fail("a label is not on the page"));
    (p.x().into(), p.y().into())
}

/// Presses at one letter, drags to another and lets go.
pub fn sweep(app: &App, a: &gtk::Label, from: usize, b: &gtk::Label, to: usize) {
    let picks = &app.shell.pane.picks;
    let ((x0, y0), (x1, y1)) = (point(app, a, from), point(app, b, to));
    picks.press(x0, y0, 1, false);
    // By way of somewhere else: a mouse never goes straight.
    picks.drag((x0 + x1) / 2.0, (y0 + y1) / 2.0 + 9.0);
    if !picks.drag(x1, y1) {
        fail(&format!("a drag that begins on {:?} does not select", a.text()));
    }
    picks.release();
}

fn within(w: &gtk::Widget, what: impl Fn(&gtk::Widget) -> bool) -> bool {
    let mut at = Some(w.clone());
    while let Some(w) = at {
        if what(&w) {
            return true;
        }
        at = w.parent();
    }
    false
}

/// All there is to read in `w`, but for the names of buttons, the values of fields, and signs.
/// (Written out here and not asked of the code that is checked.)
fn readable(w: &gtk::Widget) -> Vec<gtk::Label> {
    let pressed = |w: &gtk::Widget| w.downcast_ref::<gtk::Button>().is_some_and(|b| b.label().is_some()) || ["GtkMenuButton", "GtkSpinButton", "GtkEntry", "GtkCalendar"].contains(&w.type_().name());
    let sign = |l: &gtk::Label| (l.has_css_class("sign") && ["", "+", "−", "✓", "↗", "↓"].contains(&l.text().as_str())) || (l.has_css_class("sign") && l.has_css_class("code-lang")) || l.has_css_class("list-mark");
    let math = |w: &gtk::Widget| w.type_().name() == "HearthWhole";
    all::<gtk::Label>(w).into_iter().filter(|l| l.is_mapped() && !l.text().trim().is_empty() && !sign(l) && !within(l.upcast_ref(), |w| pressed(w) || math(w))).collect()
}

fn plain(s: &str) -> String {
    s.split_whitespace().collect::<Vec<_>>().join(" ")
}

/// Every piece of text of an answer, one by one and all at once.
pub async fn everything(app: &App, name: &str, w: &gtk::Widget) {
    let picks = &app.shell.pane.picks;
    show(app, w);
    frames(app, 2).await;
    let labels = readable(w);
    for l in &labels {
        let words = l.text().to_string();
        sweep(app, l, 0, l, words.len());
        let got = picks.text().unwrap_or_default();
        // A heading that is sorted by has its sign, and a link its address.
        if !plain(&got).starts_with(plain(words.trim_end_matches(" ↑")).split(" (").next().unwrap_or("")) && !l.label().contains("<a ") {
            fail(&format!("{name}: {words:?} cannot be picked, it gives {got:?}"));
        }
    }
    for c in all::<gtk::Widget>(w).iter().filter(|c| c.is_mapped() && c.type_().name() == "HearthCanvas" && c.is_focusable()) {
        let p = c.compute_point(app.shell.pane.page(), &Point::new(20.0, 20.0)).unwrap();
        picks.press(p.x().into(), p.y().into(), 1, false);
        picks.drag(f64::from(p.x()) + 9.0, f64::from(p.y()) + 9.0);
        picks.release();
        if !picks.text().is_some_and(|t| t.contains('\t') && t.lines().count() > 1) {
            fail(&format!("{name}: a chart cannot be picked, it gives {:?}", picks.text()));
        }
    }
    let (Some(first), Some(last)) = (labels.first(), labels.last()) else { return };
    // Both ways round.
    sweep(app, last, last.text().len(), first, 0);
    let back = picks.text();
    sweep(app, first, 0, last, last.text().len());
    let whole = picks.text().unwrap_or_default();
    if back.as_deref() != Some(&whole) {
        fail(&format!("{name}: upwards it is another text: {back:?}"));
    }
    // The addresses of links stand between the words.
    let bare: String = whole.split(" (https://").enumerate().map(|(i, t)| if i == 0 { t } else { t.split_once(')').map_or("", |r| r.1) }).collect();
    let mut rest = plain(&bare);
    for l in &labels {
        let words = plain(l.text().trim_end_matches(" ↑"));
        match rest.find(&words) {
            Some(at) => rest = rest[at + words.len()..].to_owned(),
            None => fail(&format!("{name}: {words:?} is missing or not in its place in {whole:?}")),
        }
    }
    picks.clear();
    frames(app, 2).await;
    for l in &labels {
        let marked = l.layout().attributes().is_some_and(|a| a.attributes().iter().any(|a| a.type_() == gtk::pango::AttrType::Background));
        if marked && !l.label().contains("background") {
            fail(&format!("{name}: {:?} still looks picked", l.text()));
        }
    }
}

/// A button on the page by its words.
fn pressable(w: &gtk::Widget, words: &str) -> gtk::Button {
    let has = |b: &gtk::Button| b.label().as_deref() == Some(words) || all::<gtk::Label>(b.upcast_ref()).iter().any(|l| l.text() == words);
    all::<gtk::Button>(w).into_iter().find(has).unwrap_or_else(|| fail(&format!("no button \"{words}\"")))
}

const GUIDE: &str =
    "early bus.\n\nTip\nBook the bunk by the window, see the hut's page (https://example.com/hut).\n\nWhat to bring\nLess than you think:\n\n- Food for two days\n  - Bread and cheese\n  - Coffee\n- A warm layer\n\nThe last bus";

pub async fn walk(app: &Rc<App>, dir: &str, names: &[&str], answers: &[gtk::Widget]) {
    let picks = &app.shell.pane.picks;
    let of = |name: &str| answers[names.iter().position(|n| *n == name).unwrap()].clone();
    for (name, w) in names.iter().zip(answers) {
        everything(app, name, w).await;
    }
    println!("check ok: everything that can be read can be picked, in {} replies", names.len());

    // From a paragraph through a callout and a section into the text below.
    let guide = of("guide");
    let fold = pressable(&guide, "What to bring");
    fold.emit_clicked();
    frames(app, 3).await;
    show(app, &guide);
    frames(app, 3).await;
    let labels = readable(&guide);
    let find = |start: &str| labels.iter().find(|l| l.text().starts_with(start)).unwrap_or_else(|| fail(&format!("no text {start:?}")));
    let (top, end) = (find("The hut opens"), find("The last bus"));
    let across = || {
        sweep(app, top, top.text().find("early bus").unwrap(), end, "The last bus".len());
        if picks.text().as_deref() != Some(GUIDE) {
            fail(&format!("over a whole answer it is {:?}", picks.text()));
        }
    };
    across();
    let primary = app.window.primary_clipboard().read_text_future().await.ok().flatten();
    if primary.as_deref() != Some(GUIDE) {
        println!("note: the middle button would paste {primary:?}");
    }
    shot(app, dir, "window-picked").await;
    card(app, dir, "guide-picked", &guide).await;
    println!("check ok: one selection from a paragraph through a callout and a section");

    // The section closes under it: its text is no longer in it, and the ends stay.
    fold.emit_clicked();
    frames(app, 3).await;
    if picks.text().is_none_or(|t| t.contains("Coffee") || !t.contains("What to bring\n\nThe last bus")) {
        fail(&format!("with the section closed it is {:?}", picks.text()));
    }
    fold.emit_clicked();
    frames(app, 3).await;
    // An end inside it goes with it.
    let coffee = find("Coffee").clone();
    sweep(app, top, 0, &coffee, 3);
    fold.emit_clicked();
    pause(200).await;
    if let Some(t) = picks.text() {
        fail(&format!("an end is gone and {t:?} is still picked"));
    }
    fold.emit_clicked();
    frames(app, 3).await;

    // Words, paragraphs, longer with Shift.
    let (x, y) = point(app, top, top.text().find("path").unwrap() + 2);
    picks.press(x, y, 2, false);
    picks.release();
    let word = picks.text();
    let (x2, y2) = point(app, end, "The last".len());
    picks.press(x2, y2, 1, true);
    picks.release();
    let longer = picks.text().unwrap_or_default();
    picks.press(x, y, 3, false);
    picks.release();
    if word.as_deref() != Some("path") || !longer.starts_with("path to it") || !longer.ends_with("The last") || picks.text().as_deref() != Some(top.text().as_str()) {
        fail(&format!("two presses give {word:?}, Shift {longer:?}, three {:?}", picks.text()));
    }
    println!("check ok: words, paragraphs, and longer with Shift");

    // On into the next message, whatever is between.
    let after = readable(&of("card"));
    let table = readable(&of("table"));
    sweep(app, &after[0], 0, &table[0], table[0].text().len());
    let both = picks.text().unwrap_or_default();
    if !both.starts_with("Your booking:\n\nHotel: Harbour House\n") || !both.ends_with("Show table\n\nCity") {
        fail(&format!("over two messages it is {both:?}"));
    }
    let table = of("table");
    let cells = readable(&table);
    sweep(app, &cells[0], 0, cells.iter().find(|l| l.text() == "Porto").unwrap(), 5);
    if picks.text().as_deref() != Some("City\tDays\tCost\tNotes\nLisbon\t4\t$620\tWalk the old town early, before the trams fill up\nPorto") {
        fail(&format!("a table is copied as {:?}", picks.text()));
    }
    println!("check ok: on into the next message, and a table with tabs");

    // A press without a drag stays a press, and a button is never the start of a selection.
    let head = fold.first_child().and_then(|b| b.first_child()).and_downcast::<gtk::Label>().unwrap();
    let (x, y) = point(app, &head, 1);
    if picks.press(x, y, 1, false) || picks.drag(x + 2.0, y + 1.0) || picks.press(x, y, 2, false) {
        fail("a press on the head of a section is taken away from it");
    }
    if !picks.drag(x + 30.0, y) {
        fail("a drag on the head of a section does not select");
    }
    picks.release();
    show(app, &of("layout"));
    frames(app, 3).await;
    let pill = pressable(&of("layout"), "Bake it");
    let p = pill.compute_point(app.shell.pane.page(), &Point::new(12.0, 12.0)).unwrap();
    if picks.press(p.x().into(), p.y().into(), 1, false) || picks.drag(f64::from(p.x()) + 40.0, f64::from(p.y()) - 60.0) {
        fail("a drag that begins on a button selects");
    }
    picks.release();
    println!("check ok: buttons and sections are still pressed");

    // Every size.
    for size in [80, 150, 200] {
        app.set_size(size);
        frames(app, 4).await;
        until("the page is laid out for its size", || !app.shell.pane.holds_place()).await;
        // The rows on the way there get their height as they come near.
        show(app, &guide);
        frames(app, 3).await;
        show(app, &guide);
        frames(app, 3).await;
        across();
        if size == 200 {
            until("the size is no longer shown", || !app.size_note.is_mapped() || app.size_note.opacity() == 0.0).await;
            shot(app, dir, "window-picked-200").await;
        }
        for name in ["table", "layout", "diff", "weather"] {
            everything(app, &format!("{name} at {size}%"), &of(name)).await;
        }
    }
    app.set_size(crate::ui::scale::DEFAULT);
    frames(app, 4).await;
    until("the page is laid out again", || !app.shell.pane.holds_place()).await;
    until("the size is no longer shown", || !app.size_note.is_mapped() || app.size_note.opacity() == 0.0).await;
    println!("check ok: the same at 80, 150 and 200%");

    // Copy answer: the button at its end and the menu; what is folded is in it.
    fold.emit_clicked();
    show(app, &guide);
    frames(app, 3).await;
    let copy = all::<gtk::Button>(&guide).into_iter().rfind(|b| b.has_css_class("copy-answer") && b.is_sensitive()).unwrap_or_else(|| fail("no button to copy an answer"));
    // As it looks with the mouse over the answer.
    guide.set_state_flags(gtk::StateFlags::PRELIGHT, false);
    show(app, &guide);
    pause(250).await;
    shot(app, dir, "window-copy-answer").await;
    guide.unset_state_flags(gtk::StateFlags::PRELIGHT);
    copy.emit_clicked();
    let whole = app.window.clipboard().read_text_future().await.ok().flatten().unwrap_or_default();
    if !whole.starts_with("The hut opens in **May**") || !whole.contains("Tip\nBook the bunk") || !whole.contains("What to bring\nLess than you think:\n\n- Food for two days\n  - Bread and cheese") || !whole.ends_with("a little before.") {
        fail(&format!("Copy answer gives {whole:?}"));
    }
    across_closed(app, top, end);
    let (x, y) = point(app, top, 3);
    let menu = picks.open_menu(x, y).unwrap_or_else(|| fail("no menu"));
    until("the menu is open", || menu.is_mapped()).await;
    let items: Vec<String> = all::<gtk::Label>(menu.upcast_ref()).iter().map(|l| l.text().to_string()).collect();
    if items != ["Copy", "Copy answer"] {
        fail(&format!("the menu offers {items:?}"));
    }
    frames(app, 3).await;
    let snap = gtk::Snapshot::new();
    gtk::WidgetPaintable::new(Some(&menu)).snapshot(&snap, menu.width().into(), menu.height().into());
    if let (Some(node), Some(renderer)) = (snap.to_node(), app.window.renderer()) {
        let _ = renderer.render_texture(&node, None).save_to_png(format!("{dir}/copy-menu.png"));
    }
    pressable(menu.upcast_ref(), "Copy answer").emit_clicked();
    if app.window.clipboard().read_text_future().await.ok().flatten().as_deref() != Some(&whole) {
        fail("the menu copies something else than the button");
    }
    picks.clear();
    frames(app, 2).await;
    fold.emit_clicked();
    frames(app, 2).await;
    println!("check ok: the whole answer, by its button and by the menu");
}

fn across_closed(app: &App, top: &gtk::Label, end: &gtk::Label) {
    sweep(app, top, 0, end, 8);
    if app.shell.pane.picks.text().is_none_or(|t| t.contains("Coffee")) {
        fail("what is folded is in a selection");
    }
}
