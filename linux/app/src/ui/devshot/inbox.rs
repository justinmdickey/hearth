//! The Inbox: its rows, answering in them, settle with Undo, snooze, wake, another profile's
//! dot, what ran out, and nothing left.

use std::rc::Rc;

use adw::prelude::*;

use super::super::{App, View};
use super::sizes::ctrl;
use super::{click, fail, find, frames, has_text, idle, making, pause, pressable, save_widget, say, shot, text_of, until};

/// A button with this label is on screen.
fn seen(root: &gtk::Widget, label: &str) -> bool {
    find(root, &|w| w.is_mapped() && w.downcast_ref::<gtk::Button>().is_some_and(|b| b.label().as_deref() == Some(label))).is_some()
}

/// Presses the button named `name` in the row `key`.
fn tool(app: &App, key: &str, name: &str) {
    let Some(row) = app.shell.inbox.line(key) else { fail(&format!("no row {key}")) };
    let Some(b) = find(&row, &|w| w.is::<gtk::Button>() && w.tooltip_text().as_deref() == Some(name)) else { fail(&format!("no {name} in {key}")) };
    b.downcast::<gtk::Button>().unwrap().emit_clicked();
}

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
    app.open_chat("chat-lens", true);
    until("a chat is open", || idle(app)).await;
    say(app, "fill the inbox");
    until("the pretend server is told", || !idle(app)).await;
    let list: gtk::Widget = app.shell.list_widget();
    let count = || text_of(&list, "count");
    until("the list counts what needs the person", || idle(app) && count().as_deref() == Some("4")).await;
    until("another profile that needs the person has a dot", || app.shell.profile_dot_shown()).await;

    ctrl(app, gtk::gdk::Key::i);
    let page: gtk::Widget = app.shell.inbox.root.clone().upcast();
    let row = |key: &str| app.shell.inbox.line(key);
    let whole = |id: &str| app.shell.inbox.drawn().into_iter().find(|(k, _)| k.ends_with(id)).and_then(|r| r.1);
    until("Ctrl+I opens the Inbox", || app.shows(&View::Inbox) && app.shell.inbox.drawn().len() >= 7).await;
    until("a short text is all there, a long one is not", || whole("inb-1") == Some(false) && whole("inb-2") == Some(true)).await;
    // Three lines of the command are left; in a narrow window one of them can take two.
    let said = row("chat-beds:inb-1").map(|r| (seen(&r, "Open"), seen(&r, "Allow"), (0..60).find(|n| has_text(&r, &format!("{n} more lines")))));
    let wide = app.window.width() >= 720;
    if !matches!(said, Some((true, true, Some(n))) if n == 3 || (!wide && (3..=6).contains(&n))) {
        fail(&format!("a long text has no Allow, no Open, or does not say that it goes on: {said:?}"));
    }
    until("Allow of a long text wakes too", || row("chat-beds:inb-1").is_some_and(|r| pressable(&r, "Allow"))).await;
    until("its buttons wake", || row("chat-beds:inb-2").is_some_and(|r| pressable(&r, "Allow"))).await;
    shot(app, dir, "16-inbox").await;

    let gone = |key: &str| !app.shell.inbox.drawn().iter().any(|(k, _)| k == key);
    click(&row("chat-beds:inb-2").unwrap(), "Allow");
    until("an answered question leaves", || gone("chat-beds:inb-2") && count().as_deref() == Some("3")).await;
    // The rows moved up under the pointer: they sleep a moment first.
    until("the next one wakes", || row("chat-units:inb-3").is_some_and(|r| pressable(&r, "Deny"))).await;
    click(&row("chat-units:inb-3").unwrap(), "Deny");
    until("so does a denied one", || gone("chat-units:inb-3") && count().as_deref() == Some("2")).await;

    // A tool of a connector: allowed for good. The server refuses once, and then nothing is answered.
    say(app, "a connector asks");
    let mail = "chat-units:inb-5";
    until("a connector's question can be allowed for good", || row(mail).is_some_and(|r| seen(&r, "Always allow") && has_text(&r, "Example Mail: send message"))).await;
    until("one that deletes cannot, and says so", || row("chat-units:inb-6").is_some_and(|r| !seen(&r, "Always allow") && has_text(&r, "This can delete or overwrite things"))).await;
    until("its buttons wake", || row(mail).is_some_and(|r| pressable(&r, "Always allow"))).await;
    shot(app, dir, "16f-inbox-connector").await;
    click(&row(mail).unwrap(), "Always allow");
    until("a refused one is not answered", || app.shell.inbox.said().is_some_and(|s| s.starts_with("Not always allowed")) && !gone(mail)).await;
    until("it can be pressed again", || row(mail).is_some_and(|r| pressable(&r, "Always allow"))).await;
    click(&row(mail).unwrap(), "Always allow");
    until("then it is, with Undo", || gone(mail) && app.shell.inbox.said().as_deref() == Some("Always allowed: send message")).await;
    ctrl(app, gtk::gdk::Key::z);
    until("Undo takes it back and leaves the answer", || app.shell.inbox.said().is_none() && gone(mail)).await;
    until("the last one wakes", || row("chat-units:inb-6").is_some_and(|r| pressable(&r, "Deny"))).await;
    click(&row("chat-units:inb-6").unwrap(), "Deny");
    until("and is denied", || gone("chat-units:inb-6") && count().as_deref() == Some("2")).await;

    // Settle waits for Undo, and is sent when the page is left.
    row("chat-week").and_then(|r| find(&r, &|w| w.has_css_class("inbox-row"))).unwrap().grab_focus();
    tool(app, "chat-week", "Settle");
    until("a settled chat leaves at once, with Undo", || gone("chat-week") && app.shell.inbox.said().as_deref() == Some("Settled")).await;
    until("the keyboard is on the next row", || gtk::prelude::GtkWindowExt::focus(&app.window).is_some_and(|f| f.has_css_class("inbox-row"))).await;
    shot(app, dir, "16b-inbox-undo").await;
    ctrl(app, gtk::gdk::Key::z);
    until("Ctrl+Z brings it back", || !gone("chat-week") && app.shell.inbox.said().is_none()).await;
    tool(app, "chat-week", "Settle");
    app.open_chat("chat-lens", true);
    until("the chat is open again", || app.shows(&View::Chat) && idle(app)).await;
    until("leaving the page settled it", || count().as_deref() == Some("1") && app.session.borrow().as_ref().is_some_and(|s| s.inbox.held.is_none() && s.chats.iter().any(|c| c.id == "chat-week" && c.inbox.is_none()))).await;
    ctrl(app, gtk::gdk::Key::i);
    until("it stays away", || app.shows(&View::Inbox) && gone("chat-week")).await;

    let snooze = row("chat-sourdough").and_then(|r| find(&r, &|w| w.is::<gtk::MenuButton>())).and_downcast::<gtk::MenuButton>().unwrap();
    snooze.popup();
    pause(400).await;
    let Some(pop) = snooze.popover() else { fail("no choices for Snooze") };
    if !save_widget(app, pop.upcast_ref(), dir, "16c-snooze") {
        fail("no picture of the choices");
    }
    making::press_row(pop.upcast_ref(), "Tomorrow");
    until("a snoozed chat says until when", || app.shell.inbox.said().is_some_and(|s| s.starts_with("Snoozed until")) && has_text(&page, "Snoozed")).await;
    until("and is sent after the wait", || app.shell.inbox.said().is_none()).await;
    until("it is listed as snoozed", || row("chat-sourdough").is_some_and(|r| find(&r, &|w| w.tooltip_text().as_deref() == Some("Wake")).is_some())).await;
    tool(app, "chat-bike", "Wake");
    until("a woken chat leaves", || gone("chat-bike")).await;

    say(app, "the inbox runs out");
    until("a question past its time has no buttons", || row("chat-beds:inb-1").is_some_and(|r| has_text(&r, "Expired") && !seen(&r, "Deny"))).await;
    shot(app, dir, "16d-inbox-expired").await;
    until("the chat is idle", || idle(app)).await;
    say(app, "empty the inbox");
    until("nothing is left", || app.shell.inbox.drawn().is_empty() && has_text(&page, "Nothing waiting") && count().is_none() && !app.shell.profile_dot_shown()).await;
    frames(app, 2).await;
    shot(app, dir, "16e-inbox-empty").await;

    // Opening a chat with news reads it: it leaves Done, here and on the phone.
    app.open_chat("chat-lens", true);
    until("the chat is idle", || idle(app)).await;

    // The same question in its chat: refused once, then allowed for good, with Undo.
    say(app, "a connector asks");
    app.open_chat("chat-units", true);
    let page: &gtk::Widget = app.shell.pane.root.upcast_ref();
    until("the chat asks for a connector's tool by name", || has_text(page, "Example Mail: send message") && has_text(page, "This can delete or overwrite things")).await;
    let ask = || find(page, &|w| w.has_css_class("approval") && has_text(w, "Example Mail: send message"));
    let other = find(page, &|w| w.has_css_class("approval") && has_text(w, "Example Mail: delete message")).unwrap_or_else(|| fail("no second question"));
    if seen(&other, "Always allow") {
        fail("a tool that deletes can be allowed for good");
    }
    until("Always allow wakes in the chat", || ask().is_some_and(|a| pressable(&a, "Always allow"))).await;
    frames(app, 3).await;
    shot(app, dir, "16g-chat-connector").await;
    click(&ask().unwrap(), "Always allow");
    until("a refused one is not answered in the chat", || has_text(page, "Not always allowed, and not answered. Try again.") && ask().is_some_and(|a| pressable(&a, "Always allow"))).await;
    click(&ask().unwrap(), "Always allow");
    // This chat's first answer is refused as well: the question stays, and nothing says "Always".
    until("an answer that failed can be given again", || has_text(page, "Your answer did not go through") && ask().is_some_and(|a| pressable(&a, "Always allow"))).await;
    click(page, "OK");
    click(&ask().unwrap(), "Always allow");
    until("then it is, with Undo, and the question goes", || has_text(page, "Always allowed: send message") && seen(page, "Undo") && ask().is_none()).await;
    shot(app, dir, "16h-chat-always").await;
    click(page, "Undo");
    until("Undo takes the line away", || !has_text(page, "Always allowed: send message") && !seen(page, "Undo")).await;
}
