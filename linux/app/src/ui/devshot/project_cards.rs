//! The assistant's cards on a project's page (`HEARTH_WALK=cards`, with `HEARTH_FAKE_LIVE=1`): they
//! come by an event, stand between New chat and the chats, and Undo in the chat takes them back.

use hearth_core::layout::{ASK_FOR_CARD, BY_HEARTH, PAGE_AS_BEFORE, PAGE_CHANGED};
use hearth_core::live as words;

use super::live::{by_name, lines, press, says_now, signed};
use super::rich::all;
use super::*;

const GARDEN: &str = "proj-garden";

/// How far down `words` stand on the page.
fn top(root: &gtk::Widget, words: &str) -> f32 {
    let w = find(root, &|w| w.is_mapped() && w.downcast_ref::<gtk::Label>().is_some_and(|l| l.text() == words)).unwrap_or_else(|| fail(&format!("not on the page: {words}")));
    w.compute_bounds(root).map_or(0.0, |b| b.y())
}

/// Whether an Undo is to be seen. A change that is not the newest hides its own.
fn undo(root: &gtk::Widget) -> bool {
    all::<gtk::Button>(root).iter().any(|b| b.is_mapped() && says(b, "Undo"))
}

pub async fn walk(app: Rc<App>, dir: String) {
    let base = pages::open(&app).await;
    drop(base);
    let _ = std::fs::create_dir_all(&dir);
    let page: gtk::Widget = app.shell.project_page.root.clone().upcast();
    app.open_project(GARDEN);
    until("a page without cards says how to ask", || has_text(&page, ASK_FOR_CARD) && has_text(&page, "Beds that overlap paths")).await;
    pause(500).await;
    shot(&app, &dir, "cards-none").await;

    app.open_chat("chat-beds", true);
    until("the chat is there", || idle(&app)).await;
    say(&app, "lay out this page");
    let chat: gtk::Widget = app.shell.pane.page().clone().upcast();
    until("the chat says it, with Undo", || idle(&app) && has_text(&chat, PAGE_CHANGED) && undo(&chat)).await;
    if app.layouts.borrow().shown().is_some() {
        fail("a project's page is not Home");
    }
    pause(300).await;
    shot(&app, &dir, "cards-changed").await;

    app.open_project(GARDEN);
    let want = ["Updated 1 hr ago", "Updated 5 min ago"].map(signed);
    until("the cards are there", || says_now(&page) == want).await;
    pause(600).await;
    let tops = ["New chat", "Row gaps first, then the paths.", "Beds that overlap paths"].map(|w| top(&page, w));
    if !tops.is_sorted() || !has_text(&page, BY_HEARTH) || has_text(&page, ASK_FOR_CARD) || has_text(&page, "Updated at some time") {
        fail(&format!("the cards stand between New chat and the chats: {tops:?}"));
    }
    shot(&app, &dir, "cards-page").await;

    // ---- new values: in place ----
    let first = lines(&page)[0].0.clone();
    first.emit_clicked();
    until("the line offers two things", || exists(first.upcast_ref(), words::REFRESH) && exists(first.upcast_ref(), words::TITLE)).await;
    click(first.upcast_ref(), words::REFRESH);
    until("the new value is there", || says_now(&page)[0] == signed("Updated just now") && has_text(&page, "3 of 18 failed")).await;
    if lines(&page)[0].0 != first {
        fail("the card is the same one");
    }

    // ---- their list ----
    pause(700).await;
    first.emit_clicked();
    until("the line leads to the list", || exists(first.upcast_ref(), words::TITLE)).await;
    click(first.upcast_ref(), words::TITLE);
    let list: gtk::Widget = app.settings.profiles.root.clone().upcast();
    until("the list says whose card it is", || app.settings_open() && has_text(&list, "Garden planner · Project checks · Every 2 hr")).await;
    pause(400).await;
    shot(&app, &dir, "cards-list").await;
    app.settings_back();
    until("Back leads to the page again", || !app.settings_open() && page.is_mapped() && lines(&page).len() == 2).await;

    // ---- archived: at rest ----
    app.archive_project(GARDEN, true);
    until("it is archived", || !page.is_mapped()).await;
    app.open_live();
    until("at rest, and it says so", || app.settings_open() && by_name(&list, "age-wgt_old").is_some_and(|a| has_text(&a, "Archived · Updated just now"))).await;
    press(&list, "live-wgt_old");
    until("its row is open", || by_name(&list, "delete-wgt_old").is_some()).await;
    if by_name(&list, "refresh-wgt_old").is_some() {
        fail("nothing reads a card at rest");
    }
    pause(400).await;
    shot(&app, &dir, "cards-rest").await;
    app.settings_back();
    app.close_settings();
    app.archive_project(GARDEN, false);
    until("it is back", || app.session.borrow().as_ref().is_some_and(|s| s.projects.by_id(GARDEN).is_some())).await;

    // ---- Undo ----
    app.open_chat("chat-beds", true);
    until("Undo is there again", || idle(&app) && has_text(&chat, PAGE_CHANGED) && undo(&chat)).await;
    click(&chat, "Undo");
    until("the page is as it was", || has_text(app.window.upcast_ref(), PAGE_AS_BEFORE) && !undo(&chat)).await;
    app.open_project(GARDEN);
    until("without cards", || has_text(&page, ASK_FOR_CARD) && lines(&page).is_empty()).await;
    println!("walk done");
    app.end_session();
    std::process::exit(0);
}
