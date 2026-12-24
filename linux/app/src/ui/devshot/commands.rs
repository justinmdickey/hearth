//! "/" in the message box (`HEARTH_WALK=commands`): the list, its keys, and what the commands do.

use super::rich::{all, button};
use super::*;
use gtk::gdk;

pub async fn walk(app: Rc<App>, dir: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    let _ = std::fs::create_dir_all(&dir);
    app.connect.fill(&server, &token);
    app.connect_with(server, token).await;
    until("connected", || app.session.borrow().as_ref().is_some_and(|s| !s.chats.is_empty()) && idle(&app)).await;
    app.open_chat("chat-sourdough", true);
    let pane = app.shell.pane.clone();
    let loaded = || idle(&app) && pane.picker_labels().0 == "Ember Large";
    until("the chat is open", loaded).await;
    let names = || pane.slash.names().join(" ");
    let open = || pane.slash.is_open();
    let key = |k: gdk::Key| pane.slash.key(&pane, k);

    // ---- the list ----
    pane.set_text("/");
    until("the commands of this chat", || open() && names() == "model usage context compact new").await;
    pause(300).await;
    save_widget(&app, pane.slash.popover.upcast_ref(), &dir, "commands-list");
    pane.set_text("/co");
    if names() != "context compact" {
        fail(&format!("/co lists {}", names()));
    }
    if !key(gdk::Key::Escape) || open() || key(gdk::Key::Down) {
        fail("Escape does not put the list away");
    }
    // Two commands start so and the list is away: nothing happens, the words stay.
    pane.send();
    if pane.text() != "/co" {
        fail("/co did something");
    }
    pane.set_text("/com");
    until("typing brings it back", || open() && names() == "compact").await;
    key(gdk::Key::Tab);
    if pane.text() != "/compact " || open() {
        fail(&format!("Tab made {:?}", pane.text()));
    }

    // ---- shrinking the chat ----
    pane.set_text("/compact the oven times");
    pane.send();
    until("it says so", || pane.status_text().starts_with("Compacting · ") && pane.text().is_empty()).await;
    let page: gtk::Widget = pane.page().clone().upcast();
    until("the mark", || has_text(&page, "Compacted") && has_text(&page, "48k tokens before") && idle(&app)).await;
    let mark = button(&page, "Compacted");
    mark.emit_clicked();
    if !has_text(&page, "The person bakes on weekends. The dough rises overnight in a cool kitchen.") {
        fail("the summary does not show");
    }
    pause(300).await;
    shot(&app, &dir, "commands-compacted").await;
    pane.set_text("/compact fail");
    pane.send();
    until("why it failed", || pane.status_text() == "The model did not answer").await;

    // ---- model and effort ----
    pane.set_text("/model medium");
    pane.send();
    until("the other model", || pane.picker_labels().0 == "Ember Medium").await;
    pane.set_text("/model nothing");
    pane.send();
    until("no such model", || pane.status_text() == "No model called nothing").await;
    pane.set_text("/mo");
    pane.send();
    until("the picker", || pane.picker_open()).await;
    pane.set_text("/model kindle");
    pane.send();
    until("the other engine", || idle(&app) && pane.picker_labels().0 == "Kindle Code").await;

    // ---- the commands of the other engine ----
    // The list is asked for before the engine has changed, and the pretend server gives that old
    // answer after the new one. It must not come back.
    pane.set_text("/");
    until("its commands", || open() && names().contains("garden-plan") && names().contains("effort")).await;
    pause(1200).await;
    if !open() || !names().contains("garden-plan") {
        fail(&format!("the commands of the engine it left came back: {}", names()));
    }
    (0..9).for_each(|_| {
        key(gdk::Key::Down);
    });
    pause(300).await;
    save_widget(&app, pane.slash.popover.upcast_ref(), &dir, "commands-long");
    pane.send();
    until("Enter took the row the arrows were on", || has_text(&page, "/tidy-notes") && idle(&app)).await;
    pane.set_text("/effort HIGH");
    pane.send();
    until("the other effort", || pane.picker_labels().1 == "High").await;
    pane.set_text("/effort warp");
    pane.send();
    until("which efforts there are", || pane.status_text() == "No effort called warp; try low, medium, high").await;
    pane.set_text("/gar");
    pane.send();
    until("a skill goes out under its name", || has_text(&page, "/garden-plan") && idle(&app)).await;
    pane.set_text("/zz top");
    pane.send();
    until("what is no command is a message", || has_text(&page, "/zz top") && idle(&app)).await;

    // ---- a new chat ----
    pane.set_text("/n");
    if names() != "new notes:sync" {
        fail(&format!("/n lists {}", names()));
    }
    pane.send();
    until("a new chat", || app.session.borrow().as_ref().is_some_and(|s| s.open_id.as_deref() != Some("chat-sourdough")) && idle(&app)).await;
    if !pane.text().is_empty() || all::<gtk::Button>(&page).iter().any(|b| has_text(b.upcast_ref(), "Compacted")) {
        fail("the new chat is not empty");
    }
    pane.set_text("/compact");
    pane.send();
    until("nothing to shrink", || pane.status_text() == "Nothing to compact yet").await;
    println!("walk ok: commands");
    println!("walk done");
    std::process::exit(0);
}
