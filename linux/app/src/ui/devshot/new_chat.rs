//! New chats and the project over their box (`HEARTH_WALK=newchat`): always plain, the project
//! the person came from first, the box goes along, and a message only goes where the chip says.

use std::rc::Rc;

use adw::prelude::*;

use super::super::{App, View};
use super::attach::{chips, drop_on, make};
use super::rich::all;
use super::sizes::{ctrl, out_of_reach, sized};
use super::{fail, find, frames, idle, last_answer, pause, save_widget, say, shot, until};

pub(super) async fn alone(app: Rc<App>, dir: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    let _ = std::fs::create_dir_all(&dir);
    app.connect.fill(&server, &token);
    app.connect_with(server, token).await;
    until("connected", || app.session.borrow().as_ref().is_some_and(|s| !s.chats.is_empty() && !s.projects.list.is_empty()) && idle(&app)).await;
    walk(&app, &dir).await;
    println!("walk done");
    app.end_session();
    std::process::exit(0);
}

pub(super) async fn walk(app: &Rc<App>, dir: &str) {
    let pane = app.shell.pane.clone();
    let chip = || app.shell.pane.pick.says();
    let open = || app.session.borrow().as_ref().and_then(|s| s.open_id.clone()).unwrap_or_default();
    let project_of = |id: &str| app.session.borrow().as_ref().and_then(|s| s.chats.iter().find(|c| c.id == id)?.project_id.clone());
    let ready = || idle(app) && app.shell.pane.current().is_some_and(|v| v.source == hearth_core::chat::Source::Server);
    let in_chat = |name: &'static str| async move { until(&format!("the chip says {name}"), || chip().as_deref() == Some(name) && ready() && !app.shell.pane.pick.moving.get()).await };

    super::questions::tell(app, "refuse a chat").await;

    // From a project's page: Ctrl+N is a plain chat, and that project is the first to choose.
    app.open_project("proj-garden");
    until("the project's page is open", || app.shows(&View::Project("proj-garden".into()))).await;
    ctrl(app, gtk::gdk::Key::n);
    in_chat("No project").await;
    let first = open();
    if project_of(&first).is_some() || !pane.has_focus() {
        fail("a new chat is plain, with the cursor in its box");
    }
    let garden = app.session.borrow().as_ref().and_then(|s| s.projects.by_id("proj-garden").map(|p| p.name.clone())).unwrap_or_default();
    let offered = pane.pick.offered();
    if offered.first() != Some(&garden) || offered.iter().any(|n| n == "Star atlas") || offered.len() < 3 {
        fail(&format!("the one you came from is first, and only those a chat can start in: {offered:?}"));
    }
    frames(app, 2).await;
    shot(app, dir, "20-new-chat").await;
    ctrl(app, gtk::gdk::Key::n);
    pause(600).await;
    if open() != first {
        fail("an empty new chat is used again");
    }

    // The menu, by the keyboard.
    pane.pick.button.popup();
    let menu = || app.shell.pane.pick.button.popover().filter(|p| p.is_mapped());
    until("the menu is open", || menu().is_some()).await;
    pause(300).await;
    menu().iter().for_each(|m| _ = save_widget(app, m.upcast_ref(), dir, "20b-new-chat-menu"));
    let list = menu().and_then(|m| find(m.upcast_ref(), &|w| w.is::<gtk::ListBox>())).and_downcast::<gtk::ListBox>().unwrap_or_else(|| fail("the menu has no list"));
    if list.row_at_index(0).is_none_or(|r| all::<gtk::Label>(r.upcast_ref())[0].text() != "No project" || all::<gtk::Image>(r.upcast_ref()).is_empty()) {
        fail("No project is first, with the check mark");
    }
    pane.set_text("What grows");
    list.row_at_index(1).iter().for_each(|r| {
        r.grab_focus();
        r.activate();
    });

    until("a refusal is said, and all is as it was", || pane.status_text().contains("This project is archived") && !pane.pick.moving.get()).await;
    if open() != first || chip().as_deref() != Some("No project") || pane.text() != "What grows" {
        fail("a refused change changes nothing");
    }
    let from = std::path::Path::new(dir).join("files");
    let _ = std::fs::create_dir_all(&from);
    drop_on(app, &[&make(&from, "Beds.csv", 900)]);
    until("a file is in the box", || chips(app).len() == 1 && pane.cannot_move().is_none()).await;
    pane.pick.button.popup();
    until("the menu is open again", || menu().is_some()).await;
    let list = menu().and_then(|m| find(m.upcast_ref(), &|w| w.is::<gtk::ListBox>())).and_downcast::<gtk::ListBox>().unwrap_or_else(|| fail("the menu has no list"));
    list.row_at_index(1).iter().for_each(|r| _ = r.activate());

    // Typed on while the other chat is made; sending waits for it.
    until("the project is being changed", || pane.pick.moving.get()).await;
    pane.set_text("What grows in the shade?");
    pane.send();
    if pane.text() != "What grows in the shade?" || !pane.status_text().contains("changing its project") {
        fail("nothing is sent while the project changes");
    }
    until("the chip says the project", || chip().as_ref() == Some(&garden) && ready()).await;
    let second = open();
    if second == first || project_of(&second).as_deref() != Some("proj-garden") || pane.text() != "What grows in the shade?" || chips(app).len() != 1 || !pane.has_focus() {
        fail("the box goes along into the project");
    }
    frames(app, 2).await;
    shot(app, dir, "20c-new-chat-in-project").await;
    if std::env::var("HEARTH_WALK").is_ok_and(|w| w == "newchat") {
        for z in [80, 200, 110] {
            sized(app, z).await;
            pause(300).await;
            let lost = out_of_reach(app);
            if !lost.is_empty() {
                fail(&format!("at {z}%: {lost:?}"));
            }
            if z != 110 {
                shot(app, dir, &format!("20c-new-chat-in-project-{z}")).await;
            }
        }
    }

    // A model picked by hand goes along, and the first project is still the one it came from.
    if !pane.pick_listed("ember-small") {
        fail("the model is not in the list");
    }
    until("the model is changed", || pane.shown_model().is_some_and(|m| m.id == "ember-small") && pane.cannot_move().is_none()).await;
    if pane.pick.offered().first() != Some(&garden) {
        fail("the order stays");
    }
    // New chat is the way out: plain again, nothing lost.
    ctrl(app, gtk::gdk::Key::n);
    in_chat("No project").await;
    if project_of(&open()).is_some() || pane.text() != "What grows in the shade?" || pane.shown_model().is_none_or(|m| m.id != "ember-small") {
        fail("the way out keeps the box and the model");
    }

    // The list is read again: the empty chat stays. A look at another chat, and back.
    let plain = open();
    app.refresh_chats(app.generation()).await;
    pause(500).await;
    app.open_chat("chat-lens", true);
    until("another chat has no chip", || chip().is_none() && ready()).await;
    ctrl(app, gtk::gdk::Key::n);
    in_chat("No project").await;
    if open() != plain || pane.text() != "What grows in the shade?" {
        fail("the empty one is there with its box");
    }

    // Sent: it is a chat without a project for good, and the next one is a new one.
    say(app, "Show me a table of lenses");
    if chip().is_some() {
        fail("the chip goes when the message goes");
    }
    until("the answer is there", || idle(app) && last_answer(app).is_some()).await;
    if project_of(&plain).is_some() || !chips(app).is_empty() {
        fail("a chat landed in a project the chip did not say");
    }
    app.new_project_chat("proj-garden");
    until("a project's own new chat is in it", || chip().as_ref() == Some(&garden) && ready()).await;
    if open() == plain || open() == second {
        fail("a chat that was used, or left, is not taken again");
    }

    // Another profile starts without one.
    app.switch_profile("work");
    until("the other profile is open", || app.shell.profile_name() == "Work" && ready()).await;
    if chip().is_some() {
        fail("the chip is of a new chat only");
    }
    app.switch_profile("personal");
    until("back again", || app.shell.profile_name() == "Personal" && ready()).await;
}
