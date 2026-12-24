//! `HEARTH_WALK=profiles`: the pages behind "Profiles", "Providers" and "Server details" in Settings.

use super::super::controls::Part;
use super::*;

fn by_name(root: &gtk::Widget, name: &str) -> Option<gtk::Widget> {
    find(root, &|w| w.widget_name() == name)
}

fn open(root: &gtk::Widget, name: &str) {
    match by_name(root, name).and_downcast::<gtk::Button>() {
        Some(b) => b.emit_clicked(),
        None => fail(&format!("no row {name}")),
    }
}

fn write(root: &gtk::Widget, words: &str) {
    match by_name(root, "typed").and_downcast::<gtk::Entry>() {
        Some(e) => e.set_text(words),
        None => fail("no field to write in"),
    }
}

pub async fn walk(app: Rc<App>, dir: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    let _ = std::fs::create_dir_all(&dir);
    app.connect.fill(&server, &token);
    app.connect_with(server, token).await;
    until("connected", || app.session.borrow().as_ref().is_some_and(|s| !s.chats.is_empty()) && idle(&app)).await;
    let pane = app.shell.pane.clone();
    pane.open_picker();
    pane.model_logins.emit_clicked();
    until("the picker leads to the profile", || app.settings_open() && has_text(app.settings.profiles.root.upcast_ref(), "Models and logins") && !pane.picker_open()).await;
    app.settings_back();
    until("and back leads to Settings", || app.settings.page_is("settings")).await;
    let page = &app.settings.profiles;
    let root: gtk::Widget = page.root.clone().upcast();
    app.settings.profile_rows[0].0.emit_clicked();
    until("the profiles are listed", || has_text(&root, "Personal") && has_text(&root, "Work") && has_text(&root, "Active")).await;
    pause(300).await;
    shot(&app, &dir, "profiles").await;

    open(&root, "new");
    write(&root, "Side work");
    click(&root, "Homelab");
    pause(300).await;
    shot(&app, &dir, "new").await;
    click(&root, "Add");
    until("the new one is listed", || by_name(&root, "side-work").is_some()).await;
    open(&root, "side-work");
    until("its page", || has_text(&root, "Knowledge folders") && has_text(&root, "Example AI")).await;
    open(&root, "delete");
    until("it asks first", || has_text(&root, "Delete Side work?")).await;
    until("and then it can be pressed", || pressable(&root, "Delete")).await;
    click(&root, "Delete");
    until("it is gone, and the list is back", || has_text(&root, "Add profile") && by_name(&root, "side-work").is_none()).await;

    open(&root, "personal");
    until("models and logins", || has_text(&root, "4 models · key ends a1b2") && has_text(&root, "Signed in · one account for every profile") && has_text(&root, "example-person") && has_text(&root, "10 PM to 7 AM")).await;
    pause(300).await;
    shot(&app, &dir, "profile").await;
    open(&root, "instructions");
    let page = &app.shell.agents;
    until("the instructions", || !app.settings_open() && page.edit().text.starts_with("Answer in plain words.")).await;
    page.text.buffer().set_text("Answer in plain words.\nKeep it short.\n");
    until("they can be saved", || pressable(page.root.upcast_ref(), "Save")).await;
    pause(300).await;
    shot(&app, &dir, "instructions").await;
    click(page.root.upcast_ref(), "Save");
    until("they are saved", || has_text(page.root.upcast_ref(), "Saved") || (!page.edit().dirty() && !page.edit().saving)).await;
    page.back.emit_clicked();
    until("back on the profile", || app.settings_open() && has_text(&root, "Knowledge folders")).await;
    let example = by_name(&root, "switch-example").and_downcast::<gtk::Switch>().unwrap_or_else(|| fail("no switch"));
    example.set_active(false);
    until("it says what that does", || has_text(app.window.upcast_ref(), "Example AI is off in Personal. 2 chats were using it.")).await;
    until("and the row says so", || has_text(&root, "Off in Personal")).await;
    by_name(&root, "switch-example").and_downcast::<gtk::Switch>().iter().for_each(|s| s.set_active(true));
    until("on again", || has_text(&root, "4 models · key ends a1b2")).await;
    open(&root, "quiet");
    write(&root, "late");
    click(&root, "Save");
    until("quiet hours that can't be read are said", || has_text(&root, "Write the quiet hours like")).await;
    write(&root, "11 PM to 6:30 AM");
    click(&root, "Save");
    until("the quiet hours are kept", || has_text(&root, "11 PM to 6:30 AM")).await;

    open(&root, "model");
    until("the models to start with", || has_text(&root, "Server default") && has_text(&root, "Ember Small") && !has_text(&root, "Spark Pro")).await;
    pause(300).await;
    shot(&app, &dir, "model").await;
    open(&root, "example|ember-small");
    until("the profile has it", || has_text(&root, "New chats start with") && has_text(&root, "Ember Small") && has_text(&root, "Knowledge folders")).await;
    open(&root, "open-claude-code");
    until("the Claude account", || has_text(&root, "Team plan") && has_text(&root, "62% used") && has_text(&root, "Starts again")).await;
    pause(300).await;
    shot(&app, &dir, "claude").await;
    open(&root, "connectors");
    let controls = app.shell.controls.clone();
    until("the connectors of the profile", || !app.settings_open() && controls.part() == Part::Connectors && idle(&app)).await;
    controls.leave();
    until("back at the account", || app.settings_open() && has_text(&root, "Team plan")).await;
    app.settings_back();
    app.settings_back();
    app.settings_back();
    until("back in Settings", || app.settings.page_is("settings")).await;
    pause(300).await;
    shot(&app, &dir, "settings").await;

    app.settings.profile_rows[1].0.emit_clicked();
    until("the providers", || has_text(&root, "Shed models") && has_text(&root, "No answer")).await;
    open(&root, "add");
    write(&root, "Cellar");
    click(&root, "Add");
    until("an address is needed", || has_text(&root, "Needs a name and an http(s) address")).await;
    pause(300).await;
    shot(&app, &dir, "add").await;
    let fields = || {
        let mut all = Vec::new();
        let mut next = by_name(&root, "typed");
        while let Some(e) = next.and_downcast::<gtk::Entry>() {
            next = e.next_sibling();
            all.push(e);
        }
        all
    };
    let all = fields();
    if all.len() != 3 {
        fail("three fields are needed");
    }
    all[1].set_text("https://cellar.example.com/v1");
    all[2].set_text("bad");
    click(&root, "Add");
    until("a refused key is said, and what was typed stays", || has_text(&root, "Cellar didn’t accept this key.") && all[1].is_mapped() && all[1].text().starts_with("https://cellar")).await;
    all[2].set_text("good");
    click(&root, "Add");
    until("it is in the list", || by_name(&root, "cellar").is_some()).await;
    open(&root, "cellar");
    until("its page", || has_text(&root, "Delete Cellar") && has_text(&root, "API key")).await;
    pause(300).await;
    shot(&app, &dir, "provider").await;
    app.settings_back();
    app.settings_back();
    app.settings.profile_rows[2].0.emit_clicked();
    until("the server's details", || has_text(&root, "0.0.0-fake") && has_text(&root, "1 d 2 h") && has_text(&root, "The shed models did not answer")).await;
    pause(300).await;
    shot(&app, &dir, "server").await;
    app.settings_back();
    until("the settings", || app.settings.profile_rows[3].0.is_mapped()).await;
    app.settings.profile_rows[3].0.grab_focus();
    pause(300).await;
    shot(&app, &dir, "about").await;
    app.settings.profile_rows[3].0.emit_clicked();
    until("the licenses", || has_text(&root, "Licenses") && has_text(&root, "Mermaid") && has_text(&root, "LGPL and BSD · part of your system")).await;
    pause(300).await;
    shot(&app, &dir, "licenses").await;
    let ring = crate::licenses::all().iter().position(|l| l.name == "ring").unwrap_or_default();
    open(&root, &format!("license-{ring}"));
    until("a library's own text", || has_text(&root, "ring") && has_text(&root, "github.com/briansmith/ring") && has_text(&root, "Permission to use, copy, modify")).await;
    pause(300).await;
    shot(&app, &dir, "license").await;
    app.settings_back();
    until("back in the list", || by_name(&root, &format!("license-{ring}")).is_some()).await;
    println!("walk done");
    app.end_session();
    std::process::exit(0);
}
