//! A Claude Code chat that answers with a model of the person's own provider and goes back
//! (`HEARTH_WALK=own`, with `HEARTH_FAKE_OWN=1`).

use hearth_core::own_models::CONNECTORS_OFF;

use super::rich::all;
use super::*;

pub async fn walk(app: Rc<App>, dir: String) {
    pages::open(&app).await;
    let pane = app.shell.pane.clone();
    let page: gtk::Widget = pane.page().clone().upcast();
    let named = |name: &str| all::<gtk::Label>(&page).iter().filter(|l| l.is_mapped() && l.text() == name).count();
    // What the server says it runs on, and not only what was picked.
    let on = |id: &str| idle(&app) && pane.current().and_then(|v| v.model.clone()).is_some_and(|m| m.id == id);
    // Opens the + and closes it again: whether it has connectors, and says they are off.
    let menu = || {
        let menu = pane.open_add().unwrap_or_else(|| fail("the + has no menu"));
        let words: Vec<String> = all::<gtk::Label>(menu.upcast_ref()).iter().map(|l| l.text().to_string()).collect();
        menu.popdown();
        (words.iter().any(|w| w == "Connectors"), words.iter().any(|w| w == CONNECTORS_OFF))
    };

    until("the models are there", || app.features().own_models && pane.pick_listed("kindle-code")).await;
    until("the chat runs on Claude Code", || on("kindle-code") && app.has_connectors()).await;
    say(&app, "Plan a walk");
    until("Claude answered", || idle(&app) && has_text(&page, "“Plan a walk”")).await;
    if menu() != (true, false) || pane.picker_labels().1.is_empty() || named("Kindle Code") != 0 {
        fail("a chat only Claude answers in is as it always was");
    }
    let session = app.session.borrow().as_ref().and_then(|s| s.open_session.clone());

    if !pane.pick_listed("ember-large") {
        fail("the own model is not in the list");
    }
    until("the own model is chosen", || on("ember-large") && pane.own_answers() && pane.picker_labels() == ("Ember Large".to_owned(), String::new())).await;
    pause(300).await;
    if menu() != (true, true) {
        fail("the + does not say that connectors are off");
    }
    let open = pane.open_add().unwrap_or_else(|| fail("the + has no menu"));
    pause(400).await;
    save_widget(&app, open.upcast_ref(), &dir, "own-menu");
    open.popdown();
    if pane.parts.root.is_visible() || app.session.borrow().as_ref().and_then(|s| s.open_session.clone()) != session {
        fail("the chat went to another session");
    }
    say(&app, "And the way back?");
    until("each answer names its model", || idle(&app) && named("Kindle Code") == 1 && named("Ember Large") == 1).await;
    pause(400).await;
    shot(&app, &dir, "own-answers").await;

    if !pane.pick_listed("kindle-code") {
        fail("Claude is not in the list");
    }
    until("Claude has it back", || on("kindle-code") && !pane.own_answers() && !pane.picker_labels().1.is_empty() && menu() == (true, false)).await;
    println!("walk done");
    app.end_session();
    std::process::exit(0);
}
