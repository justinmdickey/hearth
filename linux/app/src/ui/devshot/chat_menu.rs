//! What can be done with a chat (`HEARTH_WALK=chatmenu`): Pin, Rename, and Delete, which asks
//! first and can be undone.

use std::rc::Rc;

use adw::prelude::*;

use super::super::shell::Row;
use super::super::{App, View};
use super::sizes::{ctrl, sized};
use super::{click, exists, fail, find, frames, has_text, idle, last_answer, pause, pressable, save_widget, shot, until};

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

/// A picture of the menu. Without a compositor its surface has no frames of its own, and a menu
/// whose content changed is not laid out again: then there is none.
async fn picture(app: &Rc<App>, menu: &gtk::Popover, dir: &str, name: &str) {
    pause(300).await;
    if !save_widget(app, menu.upcast_ref(), dir, name) && std::env::var("WAYLAND_DISPLAY").is_ok() {
        fail("no picture of the menu");
    }
}

pub(super) async fn walk(app: &Rc<App>, dir: &str) {
    let alone = std::env::var("HEARTH_WALK").is_ok_and(|w| w == "chatmenu");
    let lens = Row::Chat("chat-lens".to_owned());
    let listed = || app.shell.rows().contains(&lens);
    let title = || app.session.borrow().as_ref().and_then(|s| s.chats.iter().find(|c| c.id == "chat-lens").map(|c| c.title.clone())).unwrap_or_default();
    let bar = &app.chat_gone;
    app.shell.root.set_show_sidebar(true);
    pause(400).await;
    // The menu of the row, as a right click opens it.
    let open = || async move {
        let pop = app.row_menu("chat-lens", 120.0, 60.0).unwrap_or_else(|| fail("the chat has no menu"));
        until("its menu is open", || pop.is_mapped()).await;
        pause(250).await;
        pop
    };
    let press = |pop: &gtk::Popover, words: &str| {
        if !click(pop.upcast_ref(), words) {
            fail(&format!("{words} is not in the menu"));
        }
    };

    let menu = open().await;
    picture(app, &menu, dir, "21-chat-menu").await;
    press(&menu, "Pin");
    until("it is pinned, first in the list", || app.session.borrow().as_ref().is_some_and(|s| s.chats.first().is_some_and(|c| c.id == "chat-lens" && c.pinned))).await;
    let menu = open().await;
    if !exists(menu.upcast_ref(), "Unpin") {
        fail("a pinned chat can be unpinned");
    }
    press(&menu, "Unpin");
    until("it is not pinned", || app.session.borrow().as_ref().is_some_and(|s| s.chats.iter().all(|c| !c.pinned))).await;

    let before = title();
    let menu = open().await;
    press(&menu, "Rename");
    let entry = find(menu.upcast_ref(), &|w| w.is::<gtk::Entry>()).and_downcast::<gtk::Entry>().unwrap_or_else(|| fail("the name can be typed"));
    if entry.text() != before || pressable(menu.upcast_ref(), "Save") {
        fail("the name as it is, with nothing to save yet");
    }
    entry.set_text("Which lens");
    pause(300).await;
    picture(app, &menu, dir, "21b-chat-rename").await;
    press(&menu, "Save");
    until("it has its new name", || title() == "Which lens" && has_text(&app.shell.list_widget(), "Which lens")).await;
    pause(500).await;
    app.rename_chat("chat-lens", before.clone());
    until("and the old one", || title() == before).await;

    // One click on Delete asks. A second one at once, and Cancel, delete nothing.
    app.open_chat("chat-lens", true);
    until("the chat is open", || app.shows(&View::Chat) && idle(app) && last_answer(app).is_some()).await;
    app.shell.pane.set_text("half a thought");
    app.shell.root.set_show_sidebar(true);
    let menu = open().await;
    press(&menu, "Delete");
    if !menu.is_mapped() || pressable(menu.upcast_ref(), "Delete") || !has_text(menu.upcast_ref(), "Delete this chat?") || !has_text(menu.upcast_ref(), &before) || !has_text(menu.upcast_ref(), "You can restore it for 30 days.") {
        fail("Delete asks first, in the same place, and does not wake at once");
    }
    until("Delete can be pressed", || pressable(menu.upcast_ref(), "Delete")).await;
    pause(300).await;
    picture(app, &menu, dir, "21c-chat-delete").await;
    press(&menu, "Cancel");
    pause(500).await;
    if !listed() || bar.root.is_visible() {
        fail("one click on Delete deletes nothing");
    }

    // Deleted for good: gone here, with Undo, which brings all of it back.
    let delete = || async {
        let menu = open().await;
        press(&menu, "Delete");
        until("Delete can be pressed", || pressable(menu.upcast_ref(), "Delete")).await;
        press(&menu, "Delete");
        until("it is gone", || !listed() && bar.root.is_visible()).await;
    };
    delete().await;
    until("another chat is open", || app.shows(&View::Chat) && idle(app) && app.session.borrow().as_ref().is_some_and(|s| s.open_id.as_deref().is_some_and(|id| id != "chat-lens"))).await;
    app.shell.close_drawer();
    pause(400).await;
    frames(app, 2).await;
    // Frames are slow here: it does not go by itself while its picture is taken.
    app.chat_gone_serial.set(app.chat_gone_serial.get() + 1);
    bar.root.set_visible(true);
    shot(app, dir, "21d-chat-deleted").await;
    if alone {
        for z in [80, 200, 110] {
            sized(app, z).await;
            pause(200).await;
            if z != 110 {
                shot(app, dir, &format!("21d-chat-deleted-{z}")).await;
            }
        }
    }
    bar.root.set_visible(true);
    bar.undo.emit_clicked();
    until("Undo brings it back, open, with what was typed", || {
        listed() && !bar.root.is_visible() && app.session.borrow().as_ref().is_some_and(|s| s.open_id.as_deref() == Some("chat-lens")) && app.shell.pane.text() == "half a thought" && idle(app) && last_answer(app).is_some()
    })
    .await;
    app.refresh_chats(app.generation()).await;
    if !listed() {
        fail("the server has it again");
    }

    // At once, before the server has answered, by the keyboard.
    app.shell.pane.set_text("");
    app.shell.root.set_show_sidebar(true);
    pause(300).await;
    delete().await;
    ctrl(app, gtk::gdk::Key::z);
    until("Ctrl+Z brings it back too", || listed() && !bar.root.is_visible()).await;
    pause(600).await;
    app.refresh_chats(app.generation()).await;
    if !listed() {
        fail("an early Undo is not lost");
    }

    // Refused: it is still there, and why is said.
    super::questions::tell(app, "keep the next chat").await;
    app.shell.root.set_show_sidebar(true);
    pause(300).await;
    let menu = open().await;
    press(&menu, "Delete");
    until("Delete can be pressed", || pressable(menu.upcast_ref(), "Delete")).await;
    press(&menu, "Delete");
    until("a chat that could not be deleted is back", || listed() && bar.root.is_visible() && bar.text.text().contains("The disk is full") && !bar.undo.is_visible()).await;
    bar.root.set_visible(false);

    // "Deleted chats" in Settings has what was deleted, and brings it back.
    let page = app.settings.root.clone();
    let settings = || async {
        app.open_settings();
        until("Settings is open", || app.settings_open() && pressable(page.upcast_ref(), "Deleted chats")).await;
        click(page.upcast_ref(), "Deleted chats");
    };
    settings().await;
    until("nothing is deleted: that is said", || has_text(page.upcast_ref(), "No deleted chats")).await;
    pause(300).await;
    shot(app, dir, "21f-no-deleted-chats").await;
    app.settings_back();
    if app.settings.page_is("deleted") || !app.settings_open() {
        fail("Back goes to Settings first");
    }
    app.settings_back();
    delete().await;
    settings().await;
    until("the deleted chat is listed", || has_text(page.upcast_ref(), &before) && has_text(page.upcast_ref(), "Deleted today") && pressable(page.upcast_ref(), "Restore")).await;
    pause(300).await;
    for z in if alone { &[80, 200, 110][..] } else { &[110] } {
        sized(app, *z).await;
        pause(200).await;
        shot(app, dir, &if *z == 110 { "21g-deleted-chats".to_owned() } else { format!("21g-deleted-chats-{z}") }).await;
    }
    click(page.upcast_ref(), "Restore");
    until("Restore takes it off the page and puts it in the list", || has_text(page.upcast_ref(), "No deleted chats") && listed() && !bar.root.is_visible()).await;
    app.settings_back();
    pause(300).await;
    shot(app, dir, "21h-settings-data").await;
    app.close_settings();

    // The name over the page opens the same menu; a new chat has none.
    app.open_chat("chat-lens", true);
    until("the chat is open again", || app.shows(&View::Chat) && idle(app)).await;
    app.shell.close_drawer();
    pause(300).await;
    shot(app, dir, "21e-chat-title").await;
    app.shell.pane.title_button.popup();
    until("the name opens the menu", || app.shell.pane.title_button.popover().is_some_and(|p| p.is_mapped() && exists(p.upcast_ref(), "Delete"))).await;
    app.shell.pane.title_button.popdown();
    app.new_chat();
    until("a new chat is open", || app.shell.pane.pick.says().is_some()).await;
    let id = app.session.borrow().as_ref().and_then(|s| s.open_id.clone()).unwrap_or_default();
    if app.chat_menu(&id).is_some() || app.shell.pane.title_button.can_target() {
        fail("an empty chat has no menu");
    }
    app.open_chat("chat-lens", true);
    until("back in the chat", || app.shows(&View::Chat) && idle(app)).await;
}
