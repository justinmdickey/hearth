//! Brain: the three lists, search, one edited, one that changed somewhere else, a new one, a
//! memory forgotten and brought back, a refused change, and a skill switched off.

use std::rc::Rc;

use adw::prelude::*;
use hearth_core::brain::Kind;

use super::super::{App, View};
use super::sizes::ctrl;
use super::{click, fail, find, frames, has_text, idle, pause, say, shot, until};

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

/// Something typed in a chat makes the pretend server do something, then Brain is open again.
async fn server(app: &Rc<App>, what: &str) {
    app.open_chat("chat-lens", true);
    until("the chat is open", || app.shows(&View::Chat) && idle(app)).await;
    say(app, what);
    until("the server is told", || !idle(app)).await;
    until("the chat is idle", || idle(app)).await;
}

pub(super) async fn walk(app: &Rc<App>, dir: &str) {
    let brain = &app.shell.brain;
    let page: gtk::Widget = brain.root.clone().upcast();
    let ids = || brain.drawn().iter().map(|i| i.id.clone()).collect::<Vec<_>>();
    let has = |id: &str| ids().iter().any(|x| x == id);
    let open = |kind: Kind, id: &str| {
        let item = brain.drawn().into_iter().find(|i| i.id == id).unwrap_or_else(|| fail(&format!("no {id}")));
        brain.open_item(app, kind, &item);
    };
    app.show_brain();
    until("the memories stand by type", || app.shows(&View::Brain) && ids() == ["metric", "short", "garden", "oven", "starter"]).await;
    frames(app, 2).await;
    shot(app, dir, "18-brain").await;
    brain.search.set_text("SOURDOUGH");
    until("search leaves what matches", || ids() == ["starter"]).await;
    brain.search.set_text("no such thing");
    until("or says that nothing does", || ids().is_empty() && has_text(&page, "No results")).await;
    brain.search.set_text("");
    until("and all are back", || ids().len() == 5).await;

    // Forgetting one, and Undo.
    open(Kind::Memory, "oven");
    until("a memory is open", || has_text(&page, "Memory") && brain.edit().is_some_and(|e| e.now.id == "oven")).await;
    brain.remove.emit_clicked();
    until("it is gone, with Undo", || !has("oven") && brain.said().as_deref() == Some("Forgot")).await;
    pause(300).await;
    ctrl(app, gtk::gdk::Key::z);
    until("Ctrl+Z brings it back", || has("oven") && brain.said().is_none()).await;

    // A note, edited while somebody else saves another text.
    click_tab(&page, "Knowledge");
    until("the notes", || ids() == ["tools", "routes"]).await;
    shot(app, dir, "18b-brain-notes").await;
    open(Kind::Knowledge, "tools");
    until("its text is there", || brain.edit().is_some_and(|e| e.now.text.starts_with("# Shed")) && !brain.save.is_sensitive()).await;
    pause(300).await;
    brain.text.buffer().set_text("# Shed\n\n- Left wall: spade, rake, hoe\n- Right wall: ladder\n");
    until("it can be saved", || brain.save.is_sensitive()).await;
    frames(app, 2).await;
    shot(app, dir, "18c-brain-note").await;
    if brain.text.height() > 300 {
        fail(&format!("five lines of text are {} px high", brain.text.height()));
    }
    server(app, "move the tools").await;
    app.show_brain();
    until("the list says that it is not saved", || brain.line("tools").is_some_and(|r| has_text(&r, "Not saved"))).await;
    open(Kind::Knowledge, "tools");
    until("nothing is overwritten: both texts are there", || has_text(&page, "Keep mine") && brain.edit().is_some_and(|e| e.now.text.contains("ladder")) && !brain.save.is_sensitive()).await;
    frames(app, 2).await;
    shot(app, dir, "18d-brain-two").await;
    click(&page, "Keep mine");
    until("mine is saved, and the list is back", || brain.edit().is_none() && has("tools") && brain.drawn().iter().any(|i| i.text.contains("ladder"))).await;

    // Removing a note asks first.
    open(Kind::Knowledge, "routes");
    brain.remove.emit_clicked();
    until("it asks", || has_text(&page, "Remove Bike routes?") && has_text(&page, "Keep it")).await;
    frames(app, 2).await;
    shot(app, dir, "18e-brain-remove").await;
    click(&page, "Keep it");
    until("and it stays", || !has_text(&page, "Remove Bike routes?") && brain.edit().is_some()).await;
    if !brain.leave() || !has("routes") {
        fail("the note is not there");
    }

    // A new skill: without a name it is not sent.
    click_tab(&page, "Skills");
    until("the skills", || ids() == ["labels", "bread"]).await;
    shot(app, dir, "18f-brain-skills").await;
    brain.add.emit_clicked();
    until("a new one", || has_text(&page, "New skill")).await;
    brain.about.set_text("Sorts seeds by the month they are sown");
    brain.save.emit_clicked();
    until("it needs a name", || has_text(&page, "Give it a name")).await;
    brain.name.set_text("Seed sorter");
    brain.save.emit_clicked();
    until("it is in the list", || ids() == ["labels", "bread", "seed-sorter"]).await;

    // A switch the server refuses goes back.
    let switch = |id: &str| brain.line(id).and_then(|r| find(&r, &|w| w.is::<gtk::Switch>())).and_downcast::<gtk::Switch>();
    switch("labels").unwrap().set_active(false);
    until("a skill is off", || brain.drawn().iter().any(|i| i.id == "labels" && !i.on)).await;
    server(app, "refuse a brain change").await;
    app.show_brain();
    until("the skills again", || ids().len() == 3).await;
    switch("bread").unwrap().set_active(true);
    until("a refused switch goes back, and it says why", || brain.said().is_some() && switch("bread").is_some_and(|s| !s.is_active())).await;
    click_tab(&page, "Memory");
}

/// Presses one of the tabs, which carry a number too.
fn click_tab(page: &gtk::Widget, name: &str) {
    let tab = find(page, &|w| w.has_css_class("chip") && has_text(w, name));
    let Some(tab) = tab.and_downcast::<gtk::Button>() else { fail(&format!("no tab {name}")) };
    tab.emit_clicked();
}
