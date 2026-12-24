//! Controls: the switches, Home Assistant with a wrong and a right token, past approvals, and
//! an automation made, changed, run and removed.

use std::rc::Rc;

use adw::prelude::*;
use hearth_core::controls::Tool;

use super::super::controls::Part;
use super::super::{App, View};
use super::{click, fail, find, frames, has_text, idle, pause, pressable, say, shot, until};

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

pub(super) async fn walk(app: &Rc<App>, dir: &str) {
    let controls = &app.shell.controls;
    let page: gtk::Widget = controls.root.clone().upcast();
    let state = || app.session.borrow().as_ref().map(|s| s.controls.clone()).unwrap_or_default();
    app.show_controls();
    until("the tools and the automations", || app.shows(&View::Controls) && has_text(&page, "Shell and files") && has_text(&page, "Not connected") && has_text(&page, "Week plan") && has_text(&page, "Sunday · 6:00 PM")).await;
    frames(app, 2).await;
    shot(app, dir, "19-controls").await;

    controls.open(app, Part::Tool(Tool::Shell));
    let switch = || find(&page, &|w| w.is::<gtk::Switch>() && w.is_mapped()).and_downcast::<gtk::Switch>();
    until("a tool has its switch", || switch().is_some_and(|s| s.is_active())).await;
    switch().unwrap().set_active(false);
    until("it is off on the server", || !state().allows(Tool::Shell)).await;
    controls.leave();
    until("and the list says so", || has_text(&page, "Off")).await;

    controls.open(app, Part::Home);
    let field = |secret: bool| find(&page, &|w| if secret { w.is::<gtk::PasswordEntry>() } else { w.is::<gtk::Entry>() && w.is_mapped() }).and_dynamic_cast::<gtk::Editable>().unwrap_or_else(|_| fail("no field"));
    until("its address is asked for", || has_text(&page, "Address")).await;
    field(false).set_text("http://home.example.com:8123");
    field(true).set_text("wrong");
    frames(app, 2).await;
    shot(app, dir, "19b-controls-home").await;
    click(&page, "Connect");
    until("a wrong token is refused, and what was typed stays", || controls.said().is_some_and(|s| s.contains("does not accept")) && field(true).text() == "wrong").await;
    field(true).set_text("fake-home-token");
    click(&page, "Connect");
    until("connected, and the token is gone", || controls.part() == Part::Tool(Tool::Home) && has_text(&page, "Connected as Hearth") && find(&page, &|w| w.is::<gtk::PasswordEntry>()).is_none()).await;
    frames(app, 2).await;
    shot(app, dir, "19c-controls-tool").await;
    controls.leave();

    controls.open(app, Part::Approvals);
    until("what was answered", || has_text(&page, "mkdir -p garden/labels") && !has_text(&page, "sort beds.csv > beds-sorted.csv")).await;
    frames(app, 2).await;
    shot(app, dir, "19d-controls-approvals").await;
    controls.leave();

    // A new automation.
    controls.open(app, Part::Automation(String::new()));
    until("a new one", || has_text(&page, "New automation") && controls.plan().is_some()).await;
    controls.type_plan("Water the beds", "half past", "Say which beds are dry and how long to water them.");
    click(&page, "Save");
    until("a time nobody can read is not sent", || has_text(&page, "Write the time like 8:00 AM")).await;
    controls.type_plan("Water the beds", "6:30 pm", "Say which beds are dry and how long to water them.");
    click(&page, "Weekdays");
    click(&page, "Only if something is wrong");
    frames(app, 2).await;
    shot(app, dir, "19e-controls-automation").await;
    click(&page, "Save");
    until("it is in the list, off", || controls.part() == Part::List && has_text(&page, "Weekdays · 6:30 PM") && state().find("water-the-beds").is_some_and(|a| !a.on && a.only_problems)).await;

    controls.open(app, Part::Automation("water-the-beds".into()));
    pause(600).await;
    click(&page, "Run now");
    until("it runs", || controls.said().as_deref() == Some("Started") && state().find("water-the-beds").is_some_and(|a| a.chat.is_some())).await;
    until("and its chat can be opened", || find(&page, &|w| w.is::<gtk::Button>() && w.is_sensitive() && super::says(w.downcast_ref().unwrap(), "Open chat")).is_some()).await;
    click(&page, "Remove");
    until("it asks", || has_text(&page, "Remove Water the beds?")).await;
    pause(600).await;
    frames(app, 2).await;
    shot(app, dir, "19f-controls-remove").await;
    let yes = find(&page, &|w| w.has_css_class("deletes") && w.is_mapped()).and_downcast::<gtk::Button>().unwrap();
    yes.emit_clicked();
    until("it is gone", || controls.part() == Part::List && state().find("water-the-beds").is_none()).await;

    // One with times of its own keeps them.
    controls.open(app, Part::Automation("seed-stock".into()));
    until("its times are said", || has_text(&page, "Day 1 of the month at 7:00 AM")).await;
    controls.leave();

    // A reminder comes once: its words can be changed, its time is only said.
    until("one that had its time says so", || has_text(&page, "Done · Monday, March 2 at 6:00 PM")).await;
    controls.open(app, Part::Automation("call-bank".into()));
    let shown = |words: &str| find(&page, &|w| w.is_mapped() && (w.downcast_ref::<gtk::Label>().is_some_and(|l| l.text() == words) || w.downcast_ref::<gtk::Button>().is_some_and(|b| super::says(b, words)))).is_some();
    until("when it comes, and what it says", || shown("Friday, March 6 at 9:00 AM") && shown("Says") && !shown("Weekdays") && !shown("Tell me") && !shown("What")).await;
    frames(app, 2).await;
    shot(app, dir, "19g-controls-reminder").await;
    controls.type_plan("Call the bank", "", "Call the bank before noon");
    click(&page, "Save");
    until("new words, the same time", || state().find("call-bank").is_some_and(|a| a.prompt.ends_with("before noon") && a.once.is_some() && a.schedule.is_empty())).await;
    if controls.part() != Part::List {
        controls.leave();
    }

    // An approval that waits is said on the row, and listed first on its page.
    app.open_chat("chat-lens", true);
    until("the chat is open", || app.shows(&View::Chat) && idle(app)).await;
    say(app, "delete the old draft");
    let asks = || app.shell.pane.current().is_some_and(|v| !v.approvals.is_empty());
    until("it asks first", asks).await;
    app.show_controls();
    until("Approvals says how many need the person", || has_text(&page, "1 needs you") && !has_text(&page, "waiting")).await;
    controls.open(app, Part::Approvals);
    until("they come first on its page", || has_text(&page, "Needs you") && !has_text(&page, "Waiting")).await;
    frames(app, 2).await;
    shot(app, dir, "19h-controls-needs-you").await;
    controls.leave();
    app.open_chat("chat-lens", true);
    let window: &gtk::Widget = app.window.upcast_ref();
    // The pretend server may fail the first answer.
    for _ in 0..2 {
        if asks() {
            until("Deny wakes", || !asks() || pressable(window, "Deny")).await;
            click(window, "Deny");
            until("it is answered, or can be again", || !asks() || pressable(window, "Deny")).await;
        }
    }
    until("nothing asks any more", || !asks() && idle(app)).await;
}
