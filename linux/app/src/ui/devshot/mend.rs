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
    until("the line says why", || pane.blocked.on() && has_text(&root, "Example AI is switched off for Personal. Pick another model to carry on.")).await;
    pane.set_text("Go on");
    pane.send();
    until("nothing is sent, and the words stay", || pane.status_text() == "Not sent. Pick another model first." && pane.text() == "Go on").await;
    pause(300).await;
    shot(&app, &dir, "blocked").await;
    click(&root, "Pick a model");
    until("the picker opens", || pane.picker_open()).await;
    let menu = pane.picker_widget().unwrap_or_else(|| fail("no picker"));
    until("its providers have names", || has_text(&menu, "Claude") && has_text(&menu, "Example AI") && !has_text(&menu, "Recent") && !has_text(&menu, "Ember Large")).await;
    until("another one is picked", || pane.pick_listed("ember-medium")).await;
    until("the line is gone", || !pane.blocked.on() && pane.picker_labels().0 == "Ember Medium").await;
    pane.open_picker();
    until("it stands under Recent", || has_text(&menu, "Recent")).await;
    click(&menu, "Read the models again");
    click(&menu, "Make default for Personal");
    until("it is the default now", || has_text(&menu, "Default for Personal ✓")).await;
    pause(300).await;
    if !save_widget(&app, &menu, &dir, "models") {
        fail("no picture of the picker");
    }
    pane.close_picker();
    // Watched, not looked for: a short answer can be over between two looks.
    let lock = find(&menu, &|w| w.downcast_ref::<gtk::Label>().is_some_and(|l| l.text() == hearth_core::parts::BUSY)).unwrap_or_else(|| fail("no words for a locked picker"));
    let refused = Rc::new(std::cell::Cell::new(false));
    let (seen, of) = (refused.clone(), pane.clone());
    lock.connect_visible_notify(move |w| {
        if w.get_visible() && of.is_running() && !of.pick_listed("ember-small") {
            seen.set(true);
        }
    });
    pane.send();
    pane.open_picker();
    until("nothing can be picked while it writes", || refused.get()).await;
    until("and after it everything can", || !pane.is_running() && !has_text(&menu, "You can switch when this run ends.")).await;
    pane.close_picker();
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

    // The same from the archive.
    app.archive_project("proj-garden", true);
    let all_root: gtk::Widget = app.shell.all_projects.root.clone().upcast();
    let away = || app.session.borrow().as_ref().is_some_and(|s| s.projects.by_id("proj-garden").is_none());
    until("an archived one can still be turned back", || away() && pressable(&all_root, "Turn back into chats")).await;
    click(&all_root, "Turn back into chats");
    until("it asks there too", || has_text(&all_root, "The files stay on the server.") && !has_text(&all_root, "goes to the archive")).await;
    pause(300).await;
    app.show_chats();
    until("and still asks after news", || pressable(&all_root, "Turn back")).await;
    pause(300).await;
    shot(&app, &dir, "archived-to-chats").await;
    click(&all_root, "Turn back");
    until("its chats are plain", || app.session.borrow().as_ref().is_some_and(|s| !s.chats.iter().any(|c| c.project_id.as_deref() == Some("proj-garden")))).await;
    until("and nothing is left to turn back", || !pressable(&all_root, "Turn back into chats")).await;
    println!("walk done");
    app.end_session();
    std::process::exit(0);
}
