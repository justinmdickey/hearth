//! The walk over a message that is changed or tried again, its older versions, and questions on
//! the side (`HEARTH_WALK=again`).

use super::rich::{all, button};
use super::*;
use crate::ui::panel;

fn said(app: &App) -> Vec<String> {
    let items = app.shell.pane.current().map(|v| v.items.clone()).unwrap_or_default();
    items.iter().filter_map(|i| if let hearth_core::transcript::Block::User { text, .. } = &i.block { Some(text.clone()) } else { None }).collect()
}

/// The words that are being changed.
fn words_of(app: &App) -> Option<gtk::TextView> {
    let page = app.shell.pane.page().clone();
    all::<gtk::TextView>(page.upcast_ref()).into_iter().find(|t| t.is_mapped() && t.is_editable())
}

/// The pointer over a message, as far as its look goes.
fn over(app: &App, nth: usize) {
    let page = app.shell.pane.page().clone();
    let mine: Vec<gtk::Box> = all::<gtk::Box>(page.upcast_ref()).into_iter().filter(|b| b.has_css_class("mine")).collect();
    mine[nth].set_state_flags(gtk::StateFlags::PRELIGHT, false);
}

pub async fn walk(app: Rc<App>, dir: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    let _ = std::fs::create_dir_all(&dir);
    app.connect.fill(&server, &token);
    app.connect_with(server, token).await;
    until("connected", || app.session.borrow().as_ref().is_some_and(|s| !s.chats.is_empty()) && idle(&app)).await;
    app.open_chat("chat-week", true);
    until("the chat of the week is open", || idle(&app)).await;
    let pane = app.shell.pane.clone();
    let page: gtk::Widget = pane.page().clone().upcast();
    let wide = app.window.width() >= 1000;

    // ---- change a message ----
    until("the server has said what can be done", || button(&page, "Change message").is_sensitive()).await;
    let first = said(&app)[0].clone();
    pane.scroll_to(0.0);
    over(&app, 0);
    shot(&app, &dir, "again-hover").await;
    button(&page, "Change message").emit_clicked();
    until("its words can be changed", || words_of(&app).is_some()).await;
    let input = words_of(&app).unwrap_or_else(|| fail("no words"));
    let b = input.buffer();
    if b.text(&b.start_iter(), &b.end_iter(), false) != first {
        fail("other words are in the box");
    }
    until("the keyboard is in them", || input.is_focus()).await;
    b.set_text("Plan only Monday and Tuesday, and keep both evenings free.");
    if !pane.redo.escape(&pane) || words_of(&app).is_some() {
        fail("Esc does not put them away");
    }
    button(&page, "Change message").emit_clicked();
    until("they are kept", || words_of(&app).is_some_and(|t| t.buffer().char_count() > 50)).await;
    pause(200).await;
    shot(&app, &dir, "again-change").await;
    button(&page, "Change and send").emit_clicked();
    until("the new version is answered", || idle(&app) && said(&app) == ["Plan only Monday and Tuesday, and keep both evenings free."] && has_text(&page, "2 of 2")).await;
    pause(400).await;
    shot(&app, &dir, "again-changed").await;

    // ---- and as it is ----
    until("it can go again", || button(&page, "Try again").is_sensitive()).await;
    button(&page, "Try again").emit_clicked();
    until("the third version is answered", || idle(&app) && has_text(&page, "3 of 3")).await;
    button(&page, "3 of 3").emit_clicked();
    let panel = panel::get().unwrap_or_else(|| fail("no panel"));
    let side: gtk::Widget = app.window.clone().upcast();
    until("the version before is beside it", || panel.shown().as_deref() == Some("older") && has_text(&side, "2 of 3")).await;
    button(&side, "Older").emit_clicked();
    until("and the first", || has_text(&side, "1 of 3") && has_text(&side, &first)).await;
    pause(500).await;
    shot(&app, &dir, "again-older").await;
    panel.close_all();

    // ---- where something may have changed it asks ----
    pane.set_text("Look after the garden");
    pane.send();
    until("a tool was used that changes things", || idle(&app) && said(&app).len() == 2).await;
    until("it can go back", || button(&page, "Try again").is_sensitive()).await;
    // The second message: the first is not the one that watered the beds.
    let tries: Vec<gtk::Button> = all::<gtk::Button>(&page).into_iter().filter(|b| b.tooltip_text().as_deref() == Some("Try again")).collect();
    tries[1].emit_clicked();
    until("it asks first", || has_text(&page, "Try again?") && has_text(&page, "stay as they are")).await;
    pane.scroll_to(0.0);
    pause(300).await;
    shot(&app, &dir, "again-ask").await;
    button(&page, "Cancel").emit_clicked();
    until("nothing happened", || !has_text(&page, "Try again?") && said(&app).len() == 2).await;

    // ---- on the side ----
    until("this chat is open", || idle(&app)).await;
    pane.set_text("Which day is free?");
    until("the server has said so", || pane.aside.offers(&pane)).await;
    let menu = pane.open_add().unwrap_or_else(|| fail("the + has no menu"));
    pause(400).await;
    if !save_widget(&app, menu.upcast_ref(), &dir, "add-menu") {
        fail("no picture of the menu");
    }
    button(menu.upcast_ref(), "Ask on the side").emit_clicked();
    until("the tab to ask is open", || panel.shown().as_deref() == Some("side") && pane.aside.input.is_mapped()).await;
    pause(400).await;
    shot(&app, &dir, "side-ask").await;
    let before = said(&app);
    button(&side, "Ask").emit_clicked();
    until("the answer is there", || has_text(&side, "It stays out of the chat.")).await;
    if !pane.text().is_empty() || said(&app) != before {
        fail("the question went into the chat, or its words stayed in the box");
    }
    pause(400).await;
    shot(&app, &dir, "side-answer").await;
    button(&side, "Ask something else").emit_clicked();
    until("the first is in the list", || pane.aside.input.is_mapped() && has_text(&side, "Which day is free?")).await;
    pane.aside.input.buffer().set_text("Is this a long one?");
    button(&side, "Ask").emit_clicked();
    until("it is on its way", || has_text(&side, "Answering\u{2026}")).await;
    panel.close_all();
    until("an answer waits above the box", || pane.aside.line.is_visible() && has_text(pane.aside.line.upcast_ref(), "Answered on the side")).await;
    pause(400).await;
    shot(&app, &dir, "side-waits").await;
    pane.aside.line.emit_clicked();
    until("it opens", || has_text(&side, "The answer stopped at its length limit.") && !pane.aside.line.is_visible()).await;
    button(&side, "Discard").emit_clicked();
    until("it is gone", || pane.aside.input.is_mapped() && !has_text(&side, "Is this a long one?")).await;
    pause(300).await;
    shot(&app, &dir, "side-list").await;
    button(&side, "Which day is free?").emit_clicked();
    until("the first opens again", || has_text(&side, "It stays out of the chat.")).await;
    button(&side, "Make it a chat").emit_clicked();
    until("the chat it became is open", || pane.tray.chat() == "chat-side_1" && idle(&app)).await;
    println!("walk ok: again and on the side ({})", if wide { "wide" } else { "narrow" });
    std::process::exit(0);
}
