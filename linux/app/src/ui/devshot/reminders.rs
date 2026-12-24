//! Reminders (`HEARTH_WALK=reminders`): a notification with a sound, a row in the Inbox, and gone
//! once seen, settled or snoozed.

use std::rc::Rc;

use adw::prelude::*;
use hearth_core::notify;

use super::super::{App, View};
use super::questions::{at_sizes, tell};
use super::sizes::ctrl;
use super::{exists, fail, find, frames, has_text, idle, shot, until};

const CHAT: &str = "chat-reminders";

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

pub(super) async fn walk(app: &Rc<App>, dir: &str) {
    let note = || app.notes_up().into_iter().map(|(n, _)| n).find(|n| n.key == format!("reminder:{CHAT}"));
    let row = || app.shell.inbox.line(CHAT);
    let button = |tip: &str| row().and_then(|r| find(&r, &|w| w.tooltip_text().as_deref() == Some(tip)));
    app.pretend_active.set(Some(true));
    // Quiet hours are no reason to say nothing: the person picked the time.
    app.pretend_minute.set(Some(23 * 60));
    tell(app, "empty the inbox").await;
    let sounds = app.chimes.get();
    tell(app, "remind me").await;
    until("a reminder is said, with its sound", || note().is_some_and(|n| n.title == "Reminder" && n.body == "Call the bank\nand ask about the card") && app.chimes.get() == sounds + 1).await;
    ctrl(app, gtk::gdk::Key::i);
    until("and is a row in the Inbox, whole", || row().is_some_and(|r| has_text(&r, "Call the bank\nand ask about the card")) && button("Settle").is_some() && button("Snooze").is_some()).await;
    frames(app, 2).await;
    shot(app, dir, "16m-inbox-reminder").await;
    at_sizes(app, dir, "16m-inbox-reminder").await;

    // A late one takes the place of the first.
    tell(app, "remind me late").await;
    until("the newer one takes its place, and says when it was due", || note().is_some_and(|n| n.body.starts_with("Was due ") && n.body.ends_with("\nWater the seedlings")) && app.chimes.get() == sounds + 2).await;
    if app.notes_up().iter().filter(|(n, _)| n.chat == CHAT).count() != 1 {
        fail("one notification for one chat");
    }
    ctrl(app, gtk::gdk::Key::i);
    until("in the Inbox too", || row().is_some_and(|r| find(&r, &|w| w.downcast_ref::<gtk::Label>().is_some_and(|l| l.text().starts_with("Was due "))).is_some())).await;
    frames(app, 2).await;
    shot(app, dir, "16n-inbox-reminder-late").await;
    button("Settle").and_downcast::<gtk::Button>().unwrap_or_else(|| fail("no Settle")).emit_clicked();
    // Undo is there for 4 seconds; then the server is told.
    until("settled, and the notification goes", || row().is_none() && note().is_none()).await;

    // Pressed on: the chat opens, and it is seen.
    tell(app, "remind me").await;
    until("another one", || note().is_some() && app.chimes.get() == sounds + 3).await;
    if let Some(a) = app.window.application() {
        a.activate_action("note-open", Some(&notify::target(&note().unwrap()).to_variant()));
    }
    let waits = || app.session.borrow().as_ref().is_some_and(|s| s.chats.iter().any(|c| c.id == CHAT && c.reminder.is_some()));
    until("its chat opens and it is seen", || app.shows(&View::Chat) && has_text(app.shell.pane.root.upcast_ref(), "Reminders") && note().is_none() && !waits() && idle(app)).await;
    ctrl(app, gtk::gdk::Key::i);
    until("nothing waits", || app.shows(&View::Inbox) && row().is_none() && !exists(&app.shell.inbox.root.clone().upcast(), "Call the bank")).await;
    app.pretend_minute.set(Some(12 * 60));
    app.open_chat("chat-lens", true);
    until("the chat is idle", || idle(app)).await;
}
