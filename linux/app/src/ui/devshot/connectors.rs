//! The connectors of a profile (`HEARTH_WALK=connectors`): from the + of a chat on Claude, a
//! switch, the default for new ones, a sign-in in the browser, permissions, another profile.

use hearth_core::connectors::State;

use super::super::controls::Part;
use super::super::View;
use super::rich::{all, button};
use super::*;

pub async fn walk(app: Rc<App>, dir: String) {
    pages::open(&app).await;
    let pane = app.shell.pane.clone();
    let controls = app.shell.controls.clone();
    let page: gtk::Widget = controls.root.clone().upcast();
    let mine = controls.connectors.clone();
    let switch = |key: &str| {
        let name = format!("switch {key}");
        find(&page, &|w| w.widget_name() == name).and_downcast::<gtk::Switch>().unwrap_or_else(|| fail(&format!("no {name}")))
    };
    let on = |id: &str| mine.state().one(id).is_some_and(|c| c.on);
    let state = |id: &str| mine.state().one(id).map(|c| c.state);
    // The key is id and name.
    let key = |id: &str| mine.state().one(id).map(|c| c.key()).unwrap_or_default();

    // ---- only a chat on Claude has them ----
    until("the server has said what it can do", || app.features().connectors).await;
    let offers = || {
        let menu = pane.open_add().unwrap_or_else(|| fail("the + has no menu"));
        let has = all::<gtk::Label>(menu.upcast_ref()).iter().any(|l| l.text() == "Connectors");
        (menu, has)
    };
    let (menu, has) = offers();
    if has {
        fail("a chat on another model offers connectors");
    }
    menu.popdown();
    pause(300).await;
    if !pane.pick_listed("kindle-code") {
        fail("no model of Claude in the list");
    }
    until("the chat runs on it", || app.has_connectors() && idle(&app)).await;
    pause(300).await;
    let chat = app.session.borrow().as_ref().and_then(|s| s.open_id.clone());
    let (menu, _) = offers();
    pause(300).await;
    button(menu.upcast_ref(), "Connectors").emit_clicked();
    until("the list", || app.shows(&View::Controls) && has_text(&page, "Example Mail") && has_text(&page, "2 need a sign-in") && mine.state().live).await;
    pause(300).await;
    shot(&app, &dir, "connectors-list").await;

    // ---- a switch, and the default for new ones ----
    let notes = key("Example_Notes");
    switch(&notes).set_active(true);
    until("it is on, and the page says from when", || on("Example_Notes") && controls.said().is_some_and(|s| s.contains("next message"))).await;
    switch("new").set_active(true);
    until("new ones start on", || mine.state().new_on() == Some(true) && on("Example_Calendar") && state("Example_Calendar") == Some(State::NeedsSignIn)).await;
    let waits = find(&page, &|w| w.widget_name() == "waits").and_downcast::<gtk::Button>().unwrap_or_else(|| fail("no line of those that wait"));
    waits.grab_focus();
    waits.emit_clicked();
    until("those that wait are open, and the keyboard is still there", || has_text(&page, "Example Calendar") && find(&page, &|w| w.widget_name() == "waits").is_some_and(|w| w.is_focus())).await;
    pause(300).await;
    shot(&app, &dir, "connectors-waits").await;

    // ---- back to the default, and one that is blocked: nothing there that would not help ----
    controls.open(&app, Part::Connector("Example_Notes".into()));
    until("it was set here", || has_text(&page, "Set here") && has_text(&page, "The default is on") && has_text(&page, "Add note")).await;
    pause(300).await;
    shot(&app, &dir, "connector-set-here").await;
    button(&page, hearth_core::connectors::FOLLOW).emit_clicked();
    let follows = |id: &str| mine.state().one(id).and_then(|c| c.follows_default);
    until("it follows the default", || follows("Example_Notes") == Some(true) && on("Example_Notes") && has_text(&page, "Follows the default") && !has_text(&page, "Set here")).await;
    pause(300).await;
    shot(&app, &dir, "connector-follows").await;
    controls.open(&app, Part::Connector("Example_Board".into()));
    until("the one that is blocked", || has_text(&page, "Blocked by your organization") && has_text(&page, hearth_core::connectors::ADMIN)).await;
    if ["sign in", "check"].iter().any(|n| all::<gtk::Button>(&page).iter().any(|b| b.widget_name() == *n)) {
        fail("a blocked one offers what cannot work");
    }
    pause(300).await;
    shot(&app, &dir, "connector-blocked").await;
    switch("one").set_active(false);
    until("it is off, and can't be switched on", || !on("Example_Board") && has_text(&page, "Blocked by your organization") && !switch("one").is_sensitive()).await;
    button(&page, hearth_core::connectors::FOLLOW).emit_clicked();
    until("it is as it was", || follows("Example_Board") == Some(true) && on("Example_Board")).await;

    // ---- a sign-in: the browser opens once, only from the front, and back here it is checked ----
    controls.open(&app, Part::Connector("Example_Calendar".into()));
    until("the one that needs a sign-in", || has_text(&page, "Sign in on claude.ai") && has_text(&page, "Create event")).await;
    pause(300).await;
    shot(&app, &dir, "connector-sign-in").await;
    app.pretend_active.set(Some(false));
    button(&page, "Sign in on claude.ai").emit_clicked();
    until("the server has answered", || !mine.state().is_busy("Example_Calendar")).await;
    pause(300).await;
    if !mine.opened.borrow().is_empty() {
        fail("the browser opens over another program");
    }
    app.pretend_active.set(Some(true));
    mine.came_back(&app);
    if mine.opened.borrow().len() != 1 || !mine.opened.borrow()[0].starts_with("https://claude.ai/") {
        fail(&format!("opened {:?}", mine.opened.borrow()));
    }
    mine.came_back(&app);
    until("back again, it is checked", || state("Example_Calendar") == Some(State::Ready) && has_text(&page, "is ready, with 2 tools")).await;
    mine.came_back(&app);
    if mine.state().is_busy("Example_Calendar") || mine.opened.borrow().len() != 1 {
        fail("it is checked or opened a second time");
    }

    // ---- what its tools may do ----
    controls.open(&app, Part::Connector("Example_Mail".into()));
    until("its tools", || has_text(&page, "Runs by itself") && has_text(&page, "Send message") && has_text(&page, "Always asks")).await;
    if all::<gtk::Button>(&page).iter().any(|b| b.widget_name() == "tool delete_thread") {
        fail("a tool that deletes can be always allowed");
    }
    pause(300).await;
    shot(&app, &dir, "connector-tools").await;
    let tool = find(&page, &|w| w.widget_name() == "tool send_message").and_downcast::<gtk::Button>().unwrap_or_else(|| fail("no choice for a tool"));
    tool.emit_clicked();
    pause(400).await;
    let menu = all::<gtk::Popover>(tool.upcast_ref()).into_iter().next().unwrap_or_else(|| fail("no list to choose from"));
    save_widget(&app, menu.upcast_ref(), &dir, "connector-choice");
    button(menu.upcast_ref(), hearth_core::connectors::ALWAYS).emit_clicked();
    let always = || mine.state().one("Example_Mail").and_then(|c| c.tools.clone()).is_some_and(|t| t.iter().any(|t| t.name == "send_message" && t.always));
    until("it is always allowed", || always() && has_text(&page, hearth_core::connectors::ALWAYS)).await;

    // ---- another profile: its own switches; the chat stays where it is ----
    controls.leave();
    until("the list again", || controls.part() == Part::Connectors && has_text(&page, "New connectors")).await;
    let own = app.session.borrow().as_ref().map(|s| s.profile.clone());
    mine.pick_profile(&app, "work");
    until("the other profile", || has_text(&page, "Use connectors in Work") && mine.state().live && !on("Example_Mail")).await;
    switch("use").set_active(false);
    until("none are used there", || has_text(&page, "Claude connectors are off in this profile.") && !mine.state().used() && !mine.state().loading()).await;
    pause(300).await;
    shot(&app, &dir, "connectors-off").await;
    button(&page, hearth_core::connectors::Fix::TurnOn.label()).emit_clicked();
    until("on again", || mine.state().used() && has_text(&page, "Example Mail")).await;
    if app.session.borrow().as_ref().map(|s| s.profile.clone()) != own {
        fail("looking at another profile changed the chat's");
    }

    // ---- Back goes to the chat it came from; from Controls it goes to Controls ----
    controls.leave();
    until("the chat", || app.shows(&View::Chat) && app.session.borrow().as_ref().and_then(|s| s.open_id.clone()) == chat).await;
    app.show_controls();
    until("Controls, with a line for them", || controls.part() == Part::List && has_text(&page, "Approvals") && has_text(&page, "Connectors")).await;
    pause(300).await;
    shot(&app, &dir, "connectors-in-controls").await;
    controls.open(&app, Part::Connectors);
    until("this profile's again", || on("Example_Notes") && has_text(&page, "Use connectors in Personal")).await;
    controls.leave();
    if !app.shows(&View::Controls) || controls.part() != Part::List {
        fail("Back from a page opened in Controls leaves Controls");
    }
    println!("walk ok: connectors");
    app.end_session();
    std::process::exit(0);
}
