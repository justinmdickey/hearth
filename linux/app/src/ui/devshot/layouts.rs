//! Home and the side menu as the assistant laid them out (`HEARTH_WALK=layout`): they come by an
//! event, show in the empty chat only, and the way back is always there.

use gtk::prelude::*;
use hearth_core::layout::{AS_BEFORE, BROKEN, BY_HEARTH, CHANGED, WAS_RESET};

use super::making::press_row;
use super::rich::all;
use super::*;
use crate::ui::shell::Row;
use crate::ui::View;

fn home(app: &App) -> bool {
    app.shell.pane.home.root.is_mapped()
}

/// The words of the side list's rows, from the top.
fn side(app: &App) -> Vec<String> {
    all::<gtk::ListBoxRow>(&app.shell.list_widget()).iter().map(|r| all::<gtk::Label>(r.upcast_ref()).first().map(|l| l.text().to_string()).unwrap_or_default()).collect()
}

/// The place of a row in the side list.
fn at(app: &App, words: &str) -> Option<usize> {
    side(app).iter().position(|r| r.eq_ignore_ascii_case(words))
}

async fn ask(app: &Rc<App>, what: &str) {
    app.open_chat("chat-bike", true);
    until("the chat is open", || app.shows(&View::Chat) && idle(app)).await;
    say(app, &format!("lay out {what}"));
    until("it is answered", || idle(app) && last_answer(app).is_some()).await;
    pause(500).await;
}

async fn new_chat(app: &Rc<App>) {
    app.new_chat();
    until("a new chat is open", || idle(app) && app.shell.pane.is_blank()).await;
    pause(300).await;
}

pub async fn walk(app: Rc<App>, dir: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    let _ = std::fs::create_dir_all(&dir);
    app.connect.fill(&server, &token);
    app.connect_with(server, token).await;
    until("connected", || app.session.borrow().as_ref().is_some_and(|s| !s.chats.is_empty()) && idle(&app)).await;
    let window: gtk::Widget = app.window.clone().upcast();
    let page: gtk::Widget = app.shell.pane.page().clone().upcast();
    let settings: gtk::Widget = app.settings.root.clone().upcast();
    let own = app.settings_theme();
    let shown = |w: &str| find(&page, &|l| l.is_mapped() && l.downcast_ref::<gtk::Label>().is_some_and(|l| l.text() == w)).is_some();
    let undo = || all::<gtk::Button>(&page).into_iter().filter(|b| b.is_mapped() && says(b, "Undo")).count();

    // ---- nothing is laid out: as always ----
    let standard = side(&app);
    new_chat(&app).await;
    if home(&app) {
        fail("a standard new chat is empty");
    }

    // ---- the assistant lays out Home, the menu and the colors ----
    ask(&app, "my home").await;
    until("the chat says so, with Undo", || shown(CHANGED) && undo() == 1).await;
    if app.settings_theme() != "dark" || home(&app) {
        fail("the layout's theme is in use, and a chat with words has no Home");
    }
    shot(&app, &dir, "layout-changed").await;
    let (files, projects) = (at(&app, "Files"), at(&app, "Projects"));
    if at(&app, "Inbox") != Some(0) || files.is_none() || files > projects || at(&app, "Controls") > projects || at(&app, "Brain").is_some() || at(&app, "Bike service checklist").is_some() {
        fail(&format!("Inbox, Files, Controls, then Projects, without Brain and the chats: {:?}", side(&app)));
    }
    new_chat(&app).await;
    until("Home is there", || home(&app)).await;
    pause(500).await;
    shot(&app, &dir, "layout-home").await;
    let root: gtk::Widget = app.shell.pane.home.root.clone().upcast();
    for words in [BY_HEARTH, "Plants", "This week", "Fern", "Nothing you know"] {
        if has_text(&root, words) == (words == "Nothing you know") {
            fail(&format!("on Home: {words}"));
        }
    }
    if exists(&root, "Water now") || exists(&root, "Open the board") {
        fail("a card's button, or the shortcut of an app that is not here");
    }
    let linked = all::<gtk::Label>(&root).into_iter().any(|l| l.label().contains("<a "));
    if linked || !has_text(&root, "the notes") {
        fail("an address on a card is only words");
    }
    let bar = app.shell.pane.home.root.vadjustment();
    bar.set_value(bar.upper());
    pause(200).await;
    shot(&app, &dir, "layout-home-end").await;
    bar.set_value(0.0);

    // ---- a shortcut fills the box, and sends nothing ----
    click(&root, "Plan my day");
    if app.shell.pane.text() != "Plan my day with what is in my calendar." || !home(&app) {
        fail(&format!("the words are in the box: {:?}", app.shell.pane.text()));
    }
    click(&root, "Water the plants");
    if app.shell.pane.text() != "Which plants need water today?" {
        fail("another shortcut takes the first one's place");
    }
    app.shell.pane.set_text("Mine");
    click(&root, "Water the plants");
    if app.shell.pane.text() != "Mine\nWhich plants need water today?" {
        fail("what was typed stays");
    }
    app.shell.pane.set_text("");

    // ---- its rows open things ----
    press_row(&root, "All projects");
    until("the projects are open", || app.shows(&View::AllProjects)).await;
    app.new_chat();
    until("Home is there again", || home(&app)).await;
    pause(500).await;
    press_row(&root, "Bike service checklist");
    until("the chat is open", || !home(&app) && idle(&app)).await;

    // ---- a person's own accent stays, and what is hidden is in Settings ----
    app.open_settings();
    until("Settings is open", || app.settings_open()).await;
    let chosen = app.settings.shown();
    if chosen != ("dark".to_owned(), "Teal".to_owned()) {
        fail(&format!("Settings shows what is in use: {chosen:?}"));
    }
    app.set_accent("Blue");
    if app.settings.shown().1 != "Blue" {
        fail("the person's choice wins");
    }
    app.set_accent("Teal");
    pause(200).await;
    shot(&app, &dir, "layout-settings").await;
    if !has_text(&settings, "Brain, Chats") && !has_text(&settings, "Chats, Brain") {
        fail("Settings names what is hidden");
    }
    app.settings.hidden_row.emit_clicked();
    until("what is hidden is listed", || app.settings.page_is("hidden")).await;
    pause(300).await;
    shot(&app, &dir, "layout-hidden").await;
    click(&settings, "Chats");
    until("the chats are listed", || app.settings.page_is("hidden-chats")).await;
    pause(300).await;
    shot(&app, &dir, "layout-hidden-chats").await;
    app.settings_back();
    click(&settings, "Brain");
    until("Brain is open", || !app.settings_open() && app.shows(&View::Brain)).await;

    // ---- back to the standard one, and Undo ----
    app.open_settings();
    until("Settings is open", || app.settings_open()).await;
    app.settings.reset_button.emit_clicked();
    until("it is standard again", || has_text(&window, WAS_RESET) && has_text(&settings, "In use now") && !app.settings.reset_button.is_sensitive()).await;
    if app.settings_theme() != own || app.settings.hidden_row.is_visible() || side(&app).len() < standard.len() {
        fail("the person's theme and the whole menu are back");
    }
    pause(800).await;
    shot(&app, &dir, "layout-reset").await;
    app.undo_chat_delete();
    until("Undo brings it back", || has_text(&window, AS_BEFORE) && app.settings.reset_button.is_sensitive() && app.settings_theme() == "dark").await;
    app.close_settings();

    // ---- another one while Home is open: a press meant for what stood there does nothing ----
    new_chat(&app).await;
    until("Home is there", || home(&app)).await;
    ask(&app, "only chats").await;
    until("light and purple", || app.settings_theme() == "light" && at(&app, "Brain").is_some()).await;
    until("only the newest can be undone", || shown(CHANGED) && undo() == 1).await;
    new_chat(&app).await;
    until("the short Home", || home(&app) && !has_text(&root, "Plants")).await;
    pause(500).await;
    shot(&app, &dir, "layout-light").await;
    app.open_chat("chat-bike", true);
    until("the chat is open", || idle(&app) && undo() == 1).await;
    pause(300).await;
    all::<gtk::Button>(&page).iter().filter(|b| b.is_mapped() && says(b, "Undo")).for_each(|b| b.emit_clicked());
    // The first card is the layout in use again, so Undo is on that one now.
    until("the one before is back", || has_text(&window, AS_BEFORE) && app.settings_theme() == "dark" && undo() == 1).await;

    // ---- one that this version cannot draw ----
    ask(&app, "nothing you know").await;
    new_chat(&app).await;
    until("Home stays, and says so", || home(&app) && has_text(&root, "The newest home") && exists(&root, "Plan my day")).await;
    pause(500).await;
    shot(&app, &dir, "layout-newest-broken").await;
    click(&root, "Reset");
    until("the standard empty chat", || !home(&app) && app.shell.pane.scroller.is_mapped()).await;
    pause(800).await;
    ask(&app, "nothing you know").await;
    if has_text(&window, WAS_RESET) && app.chat_gone.root.is_visible() {
        fail("a newer layout ends the offer to undo the reset");
    }
    new_chat(&app).await;
    until("the last good one is shown", || home(&app)).await;
    println!("after a reset: {}", if has_text(&root, BROKEN) { "standard" } else { "the one before" });
    pause(500).await;
    shot(&app, &dir, "layout-broken").await;

    // ---- too long, too full and too deep: what fits is shown ----
    ask(&app, "too much").await;
    new_chat(&app).await;
    until("a home with too much in it is cut, not refused", || home(&app) && has_text(&root, "The first line of a long card.") && has_text(&root, "Bed 1") && has_text(&root, "Row 1")).await;
    for no in ["At the bottom", "Bed 30", "Row 61", "The fifth card", BROKEN] {
        if has_text(&root, no) {
            fail(&format!("over the limit and still there: {no}"));
        }
    }
    pause(500).await;
    shot(&app, &dir, "layout-too-much").await;

    // ---- the chats first: no page is lost under them ----
    ask(&app, "the menu").await;
    until("Controls, then the chats, then Projects", || at(&app, "Controls") == Some(1) && at(&app, "Files").is_none() && at(&app, "Projects") > Some(3)).await;
    pause(500).await;
    shot(&app, &dir, "layout-menu").await;
    app.show_controls();
    until("its page is marked", || app.shell.marked() == Some(Row::Controls)).await;
    new_chat(&app).await;
    if home(&app) {
        fail("a layout of the menu alone leaves Home as it is");
    }
    println!("walk done");
    app.end_session();
    std::process::exit(0);
}
