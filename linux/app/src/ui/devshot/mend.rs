//! `HEARTH_WALK=mend`, with `HEARTH_FAKE_OFF=ember-large`: a chat whose model is switched off, "Fix the
//! checks", and a project turned back into chats.

use super::*;
use crate::ui::View;

pub async fn walk(app: Rc<App>, dir: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    let _ = std::fs::create_dir_all(&dir);
    app.connect.fill(&server, &token);
    app.connect_with(server, token).await;
    until("connected", || app.session.borrow().as_ref().is_some_and(|s| !s.chats.is_empty()) && idle(&app)).await;
    let pane = app.shell.pane.clone();
    let root: gtk::Widget = app.shell.root.clone().upcast();
    app.open_chat("chat-bike", true);
    until("the line says why", || pane.blocked.on() && has_text(&root, "is switched off for Personal. Pick another model to carry on.")).await;
    pane.set_text("Go on");
    pane.send();
    until("nothing is sent, and the words stay", || pane.status_text() == "Not sent. Pick another model first." && pane.text() == "Go on").await;
    pause(300).await;
    shot(&app, &dir, "blocked").await;
    click(&root, "Pick a model");
    until("the picker opens", || pane.picker_open()).await;
    until("another one is picked", || pane.pick_listed("ember-medium")).await;
    until("the line is gone", || !pane.blocked.on() && pane.picker_labels().0 == "Ember Medium").await;
    pane.send();
    until("it goes on", || pane.text().is_empty() && idle(&app) && last_answer(&app).is_some_and(|(t, _, _)| t.contains("Go on"))).await;

    let page = &app.shell.project_page;
    let page_root: gtk::Widget = page.root.clone().upcast();
    app.open_project("proj-garden");
    page.work.show_tab("Checks");
    until("the checks can be fixed", || pressable(&page_root, "Fix the checks") && has_text(&page_root, "Sends what failed to")).await;
    pause(300).await;
    shot(&app, &dir, "fix-checks").await;
    click(&page_root, "Fix the checks");
    until("a chat of the project got what failed", || app.shows(&View::Chat) && has_text(pane.page().upcast_ref(), "The checks failed: ") && has_text(pane.page().upcast_ref(), "Find the cause and fix it.")).await;
    until("and it works on it", || idle(&app) && last_answer(&app).is_some()).await;
    app.open_project("proj-recipes");
    until("its page", || app.session.borrow().as_ref().is_some_and(|s| s.view == View::Project("proj-recipes".to_owned()))).await;
    let menu = page.open_menu();
    pause(300).await;
    click(&menu, "Turn back into chats");
    until("it asks first", || has_text(&menu, "The files stay on the server. The project goes to the archive.")).await;
    if pressable(&menu, "Turn back") {
        fail("the button sleeps at first");
    }
    until("and then it can be pressed", || pressable(&menu, "Turn back")).await;
    if !save_widget(&app, &menu, &dir, "to-chats") {
        fail("no picture of the menu");
    }
    click(&menu, "Turn back");
    until("the project is in the archive and its chats are plain", || {
        app.session.borrow().as_ref().is_some_and(|s| s.view == View::AllProjects && s.projects.by_id("proj-recipes").is_none() && !s.chats.iter().any(|c| c.project_id.as_deref() == Some("proj-recipes")))
            && has_text(app.window.upcast_ref(), "moved to Chats")
    })
    .await;
    pause(300).await;
    shot(&app, &dir, "to-chats-done").await;
    println!("walk done");
    app.end_session();
    std::process::exit(0);
}
