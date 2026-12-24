//! Files: the list, search, sort and kinds, what opens in the app and outside it, a new name,
//! a pin, a delete with Undo, and one the server refuses.

use std::rc::Rc;

use adw::prelude::*;

use super::super::{App, View};
use super::sizes::ctrl;
use super::{click, fail, find, frames, has_text, idle, pause, save_widget, say, shot, until};

pub(super) async fn alone(app: Rc<App>, dir: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    let _ = std::fs::create_dir_all(&dir);
    app.connect.fill(&server, &token);
    app.connect_with(server, token).await;
    until("connected", || app.session.borrow().as_ref().is_some_and(|s| !s.chats.is_empty()) && idle(&app)).await;
    walk(&app, &dir).await;
    println!("walk done");
    app.end_session();
    std::process::exit(0);
}

/// Opens the actions of `name`, takes a picture of them, and presses one.
async fn act(app: &Rc<App>, name: &str, action: &str, picture: Option<(&str, &str)>) -> gtk::Popover {
    let Some(row) = app.shell.files.line(name) else { fail(&format!("no row {name}")) };
    let more = find(&row, &|w| w.is::<gtk::MenuButton>()).and_downcast::<gtk::MenuButton>().unwrap();
    more.popup();
    pause(400).await;
    let Some(pop) = more.popover() else { fail("no actions") };
    if let Some((dir, file)) = picture {
        if !save_widget(app, pop.upcast_ref(), dir, file) {
            fail("no picture of the actions");
        }
    }
    press(&pop, action);
    pop
}

/// Presses a row of a menu.
fn press(pop: &gtk::Popover, action: &str) {
    let row = find(pop.upcast_ref(), &|w| w.has_css_class("menu-row") && has_text(w, action));
    let Some(row) = row.and_downcast::<gtk::Button>() else { fail(&format!("no action {action}")) };
    row.emit_clicked();
}

pub(super) async fn walk(app: &Rc<App>, dir: &str) {
    let files = &app.shell.files;
    let page: gtk::Widget = files.root.clone().upcast();
    let names = || files.drawn();
    let has = |n: &str| names().iter().any(|x| x == n);
    app.show_files();
    until("the files are listed, the pinned one first", || app.shows(&View::Files) && names().len() == 8 && names()[0] == "beds this year.md").await;
    until("a picture has its small picture", || files.line("bed plan.png").is_some_and(|r| find(&r, &|w| w.is::<gtk::Image>() && w.parent().is_some_and(|p| p.has_css_class("tile"))).is_some())).await;
    frames(app, 2).await;
    shot(app, dir, "17-files").await;

    files.search.set_text("week");
    until("search leaves what matches", || names() == ["The week in the garden, with the weather for each day"]).await;
    files.search.set_text("nothing like it");
    until("or says that nothing does", || names().is_empty() && has_text(&page, "No matches")).await;
    files.search.set_text("");
    until("and all are back", || names().len() == 8).await;
    click(&page, "Pages");
    until("only pages", || names().len() == 2).await;
    click(&page, "All");
    let sort = find(&page, &|w| w.has_css_class("sort")).and_downcast::<gtk::MenuButton>().unwrap();
    sort.popup();
    pause(300).await;
    press(&sort.popover().unwrap(), "Size");
    until("sorted by size, still the pinned one first", || names().get(1).map(String::as_str) == Some("labels.pdf") && names()[0] == "beds this year.md").await;

    // What opens here.
    files.open_named("bed plan.png");
    until("a picture is shown", || find(&page, &|w| w.is::<gtk::Picture>() && w.is_mapped()).is_some()).await;
    frames(app, 2).await;
    shot(app, dir, "17b-file-picture").await;
    if !files.leave_item() {
        fail("no way back from a picture");
    }
    files.open_named("beds this year.md");
    let text = || find(&page, &|w| w.is::<gtk::TextView>() && w.is_mapped()).and_downcast::<gtk::TextView>().map(|v| (v.buffer().text(&v.buffer().start_iter(), &v.buffer().end_iter(), false).to_string(), v.is_editable()));
    until("text is shown and cannot be changed", || text().is_some_and(|(t, e)| t.starts_with("# Beds this year") && !e)).await;
    frames(app, 2).await;
    shot(app, dir, "17c-file-text").await;
    files.open_named("log.txt");
    until("of a long one the start, and it says so", || has_text(&page, "Only the start is shown") && text().is_some_and(|(t, _)| t.len() < 500_000)).await;
    files.open_named("Seed table");
    until("a page says what it is", || has_text(&page, "Open in browser")).await;
    frames(app, 2).await;
    shot(app, dir, "17d-file-page").await;
    click(&page, "Open in browser");
    until("a copy went out", || files.said().as_deref() == Some("Opened Seed table.html")).await;
    let copy = std::fs::read_dir(super::super::files::outside_dir()).into_iter().flatten().flatten().map(|d| d.path().join("Seed table.html")).find(|p| p.exists());
    if !copy.and_then(|p| std::fs::read_to_string(p).ok()).is_some_and(|t| t.starts_with("<!doctype html><meta http-equiv=\"Content-Security-Policy\"")) {
        fail("the copy of a page has no policy");
    }
    app.show_files();
    until("back in the list, on its row", || files.line("Seed table").is_some_and(|r| r.has_focus())).await;

    // A new name and a pin.
    let pop = act(app, "beds.csv", "Rename", Some((dir, "17e-file-actions"))).await;
    frames(app, 2).await;
    save_widget(app, pop.upcast_ref(), dir, "17f-file-rename");
    let name = find(pop.upcast_ref(), &|w| w.is::<gtk::Entry>()).and_downcast::<gtk::Entry>().unwrap();
    if name.selection_bounds() != Some((0, 4)) {
        fail("the name without its end is not selected");
    }
    name.set_text("a/b.csv");
    name.emit_activate();
    until("a name with a slash is not sent", || has_text(pop.upcast_ref(), "A name has no slash")).await;
    name.set_text("all beds.csv");
    name.emit_activate();
    until("it has its new name", || has("all beds.csv") && !has("beds.csv")).await;
    act(app, "all beds.csv", "Pin", None).await;
    until("two are pinned", || names()[..2].contains(&"all beds.csv".to_owned())).await;
    let pop = act(app, "bed plan.png", "Rename", None).await;
    let taken = find(pop.upcast_ref(), &|w| w.is::<gtk::Entry>()).and_downcast::<gtk::Entry>().unwrap();
    taken.set_text("all beds.csv");
    taken.emit_activate();
    until("a name that is taken is refused", || has("bed plan.png") && files.said().as_deref() == Some("That name is taken")).await;

    // Delete waits for Undo; leaving the page sends it.
    act(app, "log.txt", "Delete", None).await;
    until("a deleted file leaves at once, with Undo", || !has("log.txt") && files.said().as_deref() == Some("Deleted log.txt")).await;
    shot(app, dir, "17g-file-undo").await;
    ctrl(app, gtk::gdk::Key::z);
    until("Ctrl+Z brings it back", || has("log.txt") && files.said().is_none()).await;
    act(app, "log.txt", "Delete", None).await;
    app.open_chat("chat-lens", true);
    until("the chat is open", || app.shows(&View::Chat) && idle(app)).await;
    say(app, "refuse a file change");
    until("the server is told", || !idle(app)).await;
    until("the chat is idle", || idle(app)).await;
    app.show_files();
    until("it is gone", || names().len() == 7 && !has("log.txt")).await;
    act(app, "labels.pdf", "Delete", None).await;
    until("one the server refuses comes back, and it says why", || has("labels.pdf") && files.said().as_deref() == Some("The disk is full")).await;
    act(app, "all beds.csv", "Show in chat", None).await;
    until("its chat opens", || app.shows(&View::Chat) && app.session.borrow().as_ref().is_some_and(|s| s.open_id.as_deref() == Some("chat-beds"))).await;
}
