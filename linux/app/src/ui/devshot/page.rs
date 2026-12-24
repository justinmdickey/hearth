//! The project page alone (`HEARTH_WALK=project`): its groups and its work, for a look at them
//! in any window and theme.

use gtk::gdk;

use super::super::shell::Row;
use super::super::View;
use super::*;

pub(super) async fn alone(app: Rc<App>, dir: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    let _ = std::fs::create_dir_all(&dir);
    app.connect.fill(&server, &token);
    app.connect_with(server, token).await;
    until("connected", || app.session.borrow().as_ref().is_some_and(|s| !s.chats.is_empty()) && idle(&app)).await;
    let page = &app.shell.project_page;
    let root: gtk::Widget = page.root.clone().upcast();
    shot(&app, &dir, "side").await;
    app.shell.profile_button.popup();
    shot(&app, &dir, "profiles").await;
    app.shell.profile_button.popdown();
    // A click in the side list opens the page, which leads with New chat; the project is marked.
    let recipes = Row::Project("proj-recipes".to_owned());
    if !app.shell.press_row(&recipes) {
        fail("the project is in the side list");
    }
    until("the project is open", || text_of(&root, "changes-total").is_some() && has_text(&root, "Cups to grams")).await;
    frames(&app, 2).await;
    let top = |words: &str| {
        let w = find(&root, &|w| w.is_mapped() && w.downcast_ref::<gtk::Label>().is_some_and(|l| l.text() == words)).unwrap_or_else(|| fail(&format!("{words} is not on the page")));
        w.compute_point(&root, &gtk::graphene::Point::zero()).map(|p| p.y()).unwrap_or(-1.0)
    };
    if !(top("New chat") < top("Chats") && top("Chats") < top("Settings")) || app.shell.marked().as_ref() != Some(&recipes) {
        fail(&format!("New chat, Chats, and the rest under them, with the project marked in the list: {:?} {} {} {}", app.shell.marked(), top("New chat"), top("Chats"), top("Settings")));
    }
    // Into one of its chats, and back by the button and by the keyboard.
    let back = app.shell.pane.back_button.clone();
    for by_key in [false, true] {
        app.open_chat("chat-shopping", true);
        until("its chat is open", || app.shows(&View::Chat) && idle(&app) && back.is_visible()).await;
        if app.shell.marked().as_ref() != Some(&recipes) || back.tooltip_text().as_deref() != Some("Back to Recipe box") {
            fail("in its chat the project stays marked, and the way back says where to");
        }
        if by_key {
            sizes::press(&app, gdk::Key::Left, gdk::ModifierType::ALT_MASK);
        } else {
            shot(&app, &dir, "project-chat").await;
            back.emit_clicked();
        }
        until("back on the page", || app.shows(&View::Project("proj-recipes".to_owned()))).await;
    }
    // From All projects, as from the list.
    app.show_all_projects(false);
    let all: gtk::Widget = app.shell.all_projects.root.clone().upcast();
    let row = |words: &str| find(&all, &|w| w.is::<gtk::ListBoxRow>() && has_text(w, words));
    until("all projects are listed", || row("Garden planner").is_some()).await;
    row("Garden planner").iter().for_each(|r| _ = r.activate());
    until("a row there opens the page too", || app.shows(&View::Project("proj-garden".to_owned())) && app.shell.marked() == Some(Row::Project("proj-garden".to_owned()))).await;
    app.open_chat("chat-week", true);
    until("a plain chat has no way back", || app.shows(&View::Chat) && idle(&app) && !back.is_visible()).await;
    app.open_project("proj-recipes");
    until("the project is open again", || text_of(&root, "changes-total").is_some() && has_text(&root, "Cups to grams")).await;
    shot(&app, &dir, "project").await;
    for tab in ["Checks", "Ship"] {
        page.work.show_tab(tab);
        shot(&app, &dir, &format!("project-{}", tab.to_lowercase())).await;
    }
    page.work.open_diff("src/list.rs", "+9 \u{2212}2");
    until("the diff is open", || page.work.diff_text().contains("Lines 4 to 12")).await;
    shot(&app, &dir, "project-diff").await;
    // ---- from one file to the next, and what the list was compared with ----
    let beside = |tip: &'static str| find(&root, &|w| w.is::<gtk::Button>() && w.is_mapped() && w.tooltip_text().as_deref() == Some(tip)).and_downcast::<gtk::Button>();
    while let Some(b) = beside("Previous file") {
        b.emit_clicked();
        pause(50).await;
    }
    for n in 1..=5 {
        until("the place among the files", || has_text(&root, &format!("{n} of 5")) && beside("Previous file").is_some() == (n > 1) && beside("Next file").is_some() == (n < 5)).await;
        if let Some(b) = beside("Next file") {
            b.emit_clicked();
        }
    }
    page.work.show_tab("Changes");
    until("what it was compared with", || has_text(&root, "Compared with the main copy · ") && has_text(&root, "A second working copy · recipe-box-scale")).await;
    shot(&app, &dir, "project-compared").await;
    page.work.show_tab("Changes");
    // ---- a deleted file and a very large change open folded ----
    app.open_project("proj-site");
    until("its files", || has_text(&root, "old-news.md") && has_text(&root, "members.json")).await;
    for (path, title, button) in [("pages/old-news.md", "Deleted", "Show what was removed"), ("data/members.json", "A very large change", "Show the changes")] {
        page.work.open_diff(path, "");
        until("it is folded", || has_text(&root, title) && page.work.diff_text().is_empty()).await;
        shot(&app, &dir, &format!("project-{}", title.to_lowercase().replace(' ', "-"))).await;
        click(&root, button);
        until("and opens", || !has_text(&root, title) && page.work.diff_text().contains("old line 60")).await;
    }
    app.open_project("proj-kite");
    until("a small project is open", || has_text(&root, "Kite plans")).await;
    shot(&app, &dir, "project-small").await;
    app.show_all_projects(false);
    shot(&app, &dir, "all-projects").await;
    app.open_add_repo();
    pause(600).await;
    shot(&app, &dir, "add-repo").await;
    app.show_inbox();
    pause(600).await;
    shot(&app, &dir, "inbox").await;
    app.show_files();
    until("the files", || has_text(app.shell.files.root.upcast_ref(), "Seed table")).await;
    shot(&app, &dir, "files").await;
    app.show_brain();
    until("the memories", || has_text(app.shell.brain.root.upcast_ref(), "Preferences")).await;
    shot(&app, &dir, "brain").await;
    app.show_controls();
    until("the automations", || has_text(app.shell.controls.root.upcast_ref(), "Week plan") && has_text(app.shell.controls.root.upcast_ref(), "Not connected")).await;
    shot(&app, &dir, "controls").await;
    app.open_settings();
    shot(&app, &dir, "settings").await;
    // The whole width: two columns where there is room for two, with Update under both.
    let root: gtk::Widget = app.settings.root.clone().upcast();
    let at = |words: &str| {
        find(&root, &|w| w.has_css_class("group-title") && w.downcast_ref::<gtk::Label>().is_some_and(|l| l.label() == words)).and_then(|w| w.compute_point(&root, &gtk::graphene::Point::zero())).unwrap_or_else(|| fail("a group is missing"))
    };
    let (server, look, update) = (at("Server"), at("Appearance"), at("Update"));
    let beside = look.x() > server.x() + 300.0;
    if beside != (root.width() >= 848) || !(beside || look.y() > server.y()) || update.y() <= look.y().max(server.y()) || update.x() != server.x() {
        fail("the settings are not in their columns");
    }
    println!("check ok: the settings are in their columns");
    println!("walk done");
    app.end_session();
    std::process::exit(0);
}
