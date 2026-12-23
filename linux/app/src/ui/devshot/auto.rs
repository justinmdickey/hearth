//! Auto ship on the open project's page: the question, a change while it is open, the pause.

use std::rc::Rc;

use adw::prelude::*;

use super::super::App;
use super::{click, has_text, pressable, say, shot, until};

pub(super) async fn walk(app: &Rc<App>, dir: &str) {
    let page: gtk::Widget = app.shell.project_page.root.clone().upcast();
    let auto = &app.shell.project_page.auto;
    let held = || app.session.borrow().as_ref().and_then(|s| s.projects.by_id("proj-recipes").cloned()).unwrap_or_default();
    until("auto ship is offered, and off", || auto.root.is_mapped() && !auto.switch.is_active()).await;
    let first = held().release_files;
    auto.switch.emit_activate();
    until("auto ship asks first, and the switch waits", || has_text(&page, "Turn on auto ship?") && !auto.switch.is_active() && !held().auto_ship).await;
    until("Cancel has the keyboard", || gtk::prelude::GtkWindowExt::focus(&app.window).and_downcast::<gtk::Button>().is_some_and(|b| b.label().as_deref() == Some("Cancel"))).await;
    shot(app, dir, "14c-auto-ship-question").await;
    click(&page, "Cancel");
    until("Cancel leaves it off", || !has_text(&page, "Turn on auto ship?") && !held().auto_ship).await;
    auto.switch.emit_activate();
    until("it asks again", || pressable(&page, "Turn on")).await;
    // A release file changes while the question is open. The yes is to what was seen: it does not count.
    say(app, "change the workflow");
    until("a release file changed", || held().release_files != first).await;
    click(&page, "Turn on");
    until("a yes to old files switches nothing and names the change", || has_text(&page, "release.yml changed since you looked.") && !held().auto_ship).await;
    shot(app, dir, "14d-auto-ship-changed").await;
    until("it can be answered", || pressable(&page, "Turn on")).await;
    click(&page, "Turn on");
    until("auto ship is on", || held().auto_ship && auto.switch.is_active() && auto.switch.is_sensitive() && !has_text(&page, "Turn on auto ship?")).await;
    say(app, "change the workflow");
    until("a changed release file pauses it", || has_text(&page, "Auto ship is paused: .github/workflows/release.yml changed") && has_text(&page, "Auto ship paused") && pressable(&page, "Resume")).await;
    shot(app, dir, "14e-auto-ship-paused").await;
    click(&page, "Resume");
    until("Resume goes on", || held().auto_ship && !has_text(&page, "Auto ship is paused") && auto.switch.is_sensitive()).await;
    auto.switch.emit_activate();
    until("off needs no question", || !held().auto_ship && !auto.switch.is_active() && auto.switch.is_sensitive()).await;
}
