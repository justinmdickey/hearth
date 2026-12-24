//! Dev walk: projects from a repo and from a chat, the project's model, its AGENTS.md with
//! somebody else changing it, and the test build.

use super::*;
use crate::ui::projects::OWN_MODEL;
use crate::ui::View;

/// Only this part (`HEARTH_WALK=making`), for work on it.
pub async fn alone(app: Rc<App>, dir: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    let _ = std::fs::create_dir_all(&dir);
    app.connect.fill(&server, &token);
    app.connect_with(server, token).await;
    until("connected", || app.session.borrow().as_ref().is_some_and(|s| s.projects.list.len() == 8) && idle(&app)).await;
    walk(&app, &dir).await;
    println!("walk done");
    app.end_session();
    std::process::exit(0);
}

pub async fn walk(app: &Rc<App>, dir: &str) {
    let page = &app.shell.project_page;
    let page_root: gtk::Widget = page.root.clone().upcast();
    let named = |name: &str| app.session.borrow().as_ref().and_then(|s| s.projects.list.iter().find(|p| p.name == name).cloned());
    let on_page_of = |name: &str| named(name).is_some_and(|p| app.shows(&View::Project(p.id)));

    // A repo from the list.
    app.show_all_projects(false);
    let all: gtk::Widget = app.shell.all_projects.root.clone().upcast();
    if !click(&all, "Add a repo") {
        fail("the list of projects offers Add a repo");
    }
    let add = &app.shell.add_repo;
    let add_root: gtk::Widget = add.root.clone().upcast();
    until("the repos of both places are listed", || has_text(&add_root, "GitHub and Forgejo") && has_text(&add_root, "weather-wall") && has_text(&add_root, "GitHub · private") && has_text(&add_root, "Already a project here · open it"))
        .await;
    shot(app, dir, "17-add-repo").await;
    add.search.set_text("server-trouble");
    until("a search that failed says so and can be tried again", || has_text(&add_root, "Couldn’t list the repos") && pressable(&add_root, "Try again")).await;
    add.search.set_text(concat!("https://ada:secret", "@github.com/"));
    until("an address that is none is said at once", || has_text(&add_root, hearth_core::new_project::UNREADABLE)).await;
    add.search.set_text("https://github.com/ada/old-letters.git");
    until("a pasted address finds its repo and nothing else", || has_text(&add_root, "old-letters") && !has_text(&add_root, "weather-wall") && !has_text(&add_root, "Looking for repos")).await;
    press_row(&add_root, "old-letters");
    until("it is shown before it is added", || has_text(&add_root, "Add old-letters?") && has_text(&add_root, "is not touched until you ship") && pressable(&add_root, "Add project")).await;
    shot(app, dir, "17b-add-confirm").await;
    click(&add_root, "Add project");
    until("a refused repo says why and can be tried again", || pressable(&add_root, "Try again") && text_of(&add_root, "error-text").is_some_and(|t| !t.is_empty())).await;
    shot(app, dir, "17c-add-refused").await;
    click(&add_root, "Back");
    add.search.set_text("kite");
    until("the search goes on", || has_text(&add_root, "kite-drawings") && !has_text(&add_root, "Looking for repos")).await;
    press_row(&add_root, "kite-drawings");
    until("another one", || pressable(&add_root, "Add project")).await;
    add.name.set_text("Kite pictures");
    click(&add_root, "Add project");
    until("the new project opens while it downloads", || on_page_of("Kite pictures") && has_text(&page_root, "You can leave this page.")).await;
    shot(app, dir, "17d-downloading").await;
    until("a download that failed says why", || has_text(&page_root, "Couldn’t download Kite pictures. The connection to GitHub was lost. Nothing else was touched.") && pressable(&page_root, "Try again") && pressable(&page_root, "Remove"))
        .await;
    shot(app, dir, "17e-download-failed").await;
    click(&page_root, "Try again");
    until("tried again, it arrives", || named("Kite pictures").is_some_and(|p| p.has_files()) && pressable(&page_root, "New chat") && has_text(&page_root, "3 lines")).await;

    // The project's model.
    if page.model_text() != OWN_MODEL {
        fail("a new project has no model of its own");
    }
    page.open_models();
    until("the models are listed", || page.pick_model("Ember Small")).await;
    until("the project has its own model", || page.model_text() == "Ember Small" && named("Kite pictures").is_some_and(|p| p.model.is_some_and(|m| m.id == "ember-small"))).await;
    page.open_models();
    let Some(list) = page.model.popover() else { fail("the model button opens a list") };
    let mut taken = false;
    for _ in 0..10 {
        frames(app, 2).await;
        pause(300).await;
        taken = save_widget(app, list.upcast_ref(), dir, "17f-project-model");
        if taken {
            break;
        }
    }
    if !taken {
        fail("no picture of the project's models");
    }
    page.pick_model(OWN_MODEL);
    until("and gives it back", || page.model_text() == OWN_MODEL && named("Kite pictures").is_some_and(|p| p.model.is_none())).await;

    // A chat becomes a project. The first look at it fails; it can go on without, or again.
    app.open_chat("chat-sourdough", true);
    until("the chat can become a project", || idle(app) && app.shell.pane.make_button.is_visible()).await;
    app.shell.pane.make_button.emit_clicked();
    let make = &app.shell.make_project;
    let make_root: gtk::Widget = make.root.clone().upcast();
    until("a draft that failed is no dead end", || has_text(&make_root, "Couldn’t draft from the chat: No model answered.") && pressable(&make_root, "Create project") && make.name.text() == "Sourdough timings").await;
    shot(app, dir, "18-make-draft-failed").await;
    click(&make_root, "Try the draft again");
    until("the draft names it and writes a first AGENTS.md", || {
        has_text(&make_root, "Weigh in grams")
            && has_text(&make_root, "Folder it will make: Personal / sourdough-timings")
            && has_text(&make_root, "Bring the 3 files this chat made")
            && has_text(&make_root, "the project stays on your server")
    })
    .await;
    make.repo.set_active(true);
    make.files.set_active(true);
    until("the switches say what they do", || has_text(&make_root, "It will be private.") && has_text(&make_root, "Left out because they look like secrets: .env")).await;
    shot(app, dir, "18b-make").await;
    make.name.set_text("Recipe box");
    click(&make_root, "Create project");
    until("a refusal stays on the page, with everything as it was", || has_text(&make_root, "There is already a project with that name") && make.repo.is_active() && pressable(&make_root, "Create project")).await;
    make.name.set_text("Sourdough");
    click(&make_root, "Create project");
    let chat_root: gtk::Widget = app.shell.pane.root.clone().upcast();
    until("the chat is back, in its project, and says what did not work", || {
        app.shows(&View::Chat)
            && !app.shell.pane.make_button.is_visible()
            && has_text(&chat_root, "the GitHub repo was not")
            && app.session.borrow().as_ref().is_some_and(|s| s.chats.iter().any(|c| c.id == "chat-sourdough" && c.project_id.is_some()))
    })
    .await;
    shot(app, dir, "18c-made").await;
    app.open_project(&named("Sourdough").map(|p| p.id).unwrap_or_default());
    until("its page offers the repo again", || has_text(&page_root, "The project was made, the GitHub repo was not.") && pressable(&page_root, "Try again")).await;
    shot(app, dir, "18d-repo-again").await;
    click(&page_root, "Try again");
    until("the repo is there", || named("Sourdough").is_some_and(|p| p.has_repo) && !has_text(&page_root, "the GitHub repo was not")).await;

    // AGENTS.md: a run of the project's chat changes it while the person types.
    app.open_chat("chat-shopping", true);
    until("a chat of the project is open", || idle(app)).await;
    app.open_project("proj-recipes");
    until("the page says how long AGENTS.md is", || has_text(&page_root, "14 lines") && page.agents.is_sensitive()).await;
    page.agents.emit_clicked();
    let agents = &app.shell.agents;
    let agents_root: gtk::Widget = agents.root.clone().upcast();
    let put = |text: &str| agents.text.buffer().set_text(text);
    until("AGENTS.md opens as saved", || agents.edit().text.contains("Amounts are in grams") && exists(&agents_root, "Saved") && !pressable(&agents_root, "Saved")).await;
    shot(app, dir, "19-agents").await;
    put("# Recipe box\n\nMine.\n");
    until("what is typed can be saved or discarded", || pressable(&agents_root, "Save") && pressable(&agents_root, "Discard")).await;
    click(&agents_root, "Discard");
    until("Discard asks first", || has_text(&agents_root, "Discard what you typed?")).await;
    until("Discard it is awake", || pressable(&agents_root, "Discard it")).await;
    click(&agents_root, "Discard it");
    until("the saved text is back", || agents.edit().text.contains("Amounts are in grams")).await;
    put("# Recipe box\n\nMine.\n");
    click(&agents_root, "Save");
    until("it is saved", || exists(&agents_root, "Saved") && !agents.edit().dirty()).await;
    put("# Recipe box\n\nMine, second version.\n");
    say(app, "edit the agents file");
    until("a change from elsewhere overwrites nothing and is said", || has_text(&agents_root, "Nothing has been overwritten.") && !pressable(&agents_root, "Save") && agents.edit().text.contains("second version")).await;
    shot(app, dir, "19b-agents-changed").await;
    click(&agents_root, "Compare");
    until("both versions are shown", || pressable(&agents_root, "Keep mine") && pressable(&agents_root, "Keep the saved one")).await;
    shot(app, dir, "19c-agents-compare").await;
    click(&agents_root, "Keep mine");
    until("mine is saved and the other one set aside", || has_text(&agents_root, "Saved your version. The other one is set aside.") && agents.edit().text.contains("second version") && !agents.edit().dirty()).await;
    click(&agents_root, "See it");
    until("the one set aside can be read", || has_text(&agents_root, "The version that was set aside") && !exists_shown(&agents_root, "Save")).await;
    shot(app, dir, "19d-agents-aside").await;
    click(&agents_root, "Back to the text");
    until("the run is over", || idle(app)).await;

    // A project without one.
    app.open_project("proj-kite");
    until("a project without AGENTS.md offers to write one", || has_text(&page_root, "None yet")).await;
    page.work.show_tab("Checks");
    until("no checks: a sentence, not the server's word for it", || has_text(&page_root, "No checks are set up") && !has_text(&page_root, "not_set_up")).await;
    page.agents.emit_clicked();
    until("it can be drafted or started blank", || pressable(&agents_root, "Draft one from the project") && pressable(&agents_root, "Blank starter")).await;
    shot(app, dir, "19e-agents-none").await;
    click(&agents_root, "Draft one from the project");
    until("a draft is in the box and not saved", || agents.edit().text.contains("Written from what is in the project.") && pressable(&agents_root, "Save") && has_text(&agents_root, "nothing is saved until you press Save")).await;
    click(&agents_root, "Save");
    until("the project has one now", || named("Kite plans").is_some_and(|p| p.agents.is_some())).await;

    // The test build runs a command: it is shown exactly, and runs only after a yes.
    app.open_project("proj-recipes");
    page.work.show_tab("Checks");
    until("the test build's command waits for a yes", || has_text(&page_root, "make test-build") && pressable(&page_root, "Allow this command")).await;
    shot(app, dir, "20-test-build").await;
    click(&page_root, "Allow this command");
    until("a finished test build can be downloaded", || has_text(&page_root, "Test build 1.1.1-test") && pressable(&page_root, "Download") && !exists(&page_root, "Allow this command")).await;
    shot(app, dir, "20b-test-build-ready").await;
    page.work.show_tab("Changes");
    app.open_chat("chat-lens", true);
    until("back on a plain chat", || idle(app)).await;
}

fn exists_shown(root: &gtk::Widget, label: &str) -> bool {
    find(root, &|w| w.is_mapped() && w.downcast_ref::<gtk::Button>().is_some_and(|b| b.label().as_deref() == Some(label))).is_some()
}

/// Presses the row of a list that has these words.
pub fn press_row(root: &gtk::Widget, words: &str) {
    let row = find(root, &|w| w.is::<gtk::ListBoxRow>() && has_text(w, words)).and_downcast::<gtk::ListBoxRow>();
    match row {
        Some(row) => row.emit_by_name::<()>("activate", &[]),
        None => fail(&format!("no row with {words}")),
    }
}
