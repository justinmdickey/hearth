//! The switches of Settings, Notifications (`HEARTH_WALK=switches`): what is off is not said, and
//! only that.

use super::rich::all;
use super::*;
use crate::settings::About;
use crate::ui::View;

pub async fn alone(app: Rc<App>, dir: String) {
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

/// Presses the switch of `about` in Settings, as a click does.
async fn switch(app: &Rc<App>, about: About, on: bool) {
    app.open_settings();
    until("Settings is open", || app.settings_open()).await;
    let nth = About::ALL.iter().position(|(a, _)| *a == about).unwrap_or(0);
    let all: Vec<gtk::Switch> = all::<gtk::Switch>(app.settings.root.upcast_ref()).into_iter().filter(|s| s.is_mapped()).collect();
    if all.len() != 3 || all[nth].is_active() == on {
        fail(&format!("three switches, and this one the other way: {}", all.len()));
    }
    all[nth].activate();
    until("it is kept", || crate::ui::current_settings().wants(about) == on && all[nth].is_active() == on).await;
    app.close_settings();
    until("Settings is closed", || !app.settings_open()).await;
}

pub(super) async fn walk(app: &Rc<App>, dir: &str) {
    let up = |key: &str| app.notes_up().iter().any(|(n, _)| n.key.starts_with(key));
    let calm = || async {
        for (n, _) in app.notes_up() {
            app.take_down(&n.key);
        }
    };
    app.pretend_minute.set(Some(12 * 60));
    app.open_settings();
    until("Settings is open", || app.settings_open()).await;
    shot(app, dir, "10c-notifications").await;
    app.close_settings();

    // An answer, in a window that is not in front.
    app.open_chat("chat-lens", true);
    until("the chat is open", || app.shows(&View::Chat) && idle(app)).await;
    for on in [false, true] {
        switch(app, About::Reply, on).await;
        app.pretend_active.set(Some(false));
        calm().await;
        let words = if on { "said this time" } else { "not said" };
        say(app, words);
        until("it is answered", || idle(app) && last_answer(app).is_some_and(|(t, _, _)| t.contains(words))).await;
        pause(700).await;
        if up("done:") != on {
            fail(&format!("a finished answer is said only when it is wanted: {on}"));
        }
        app.pretend_active.set(Some(true));
    }

    // An approval in another chat.
    for on in [false, true] {
        switch(app, About::Approval, on).await;
        calm().await;
        say(app, "ask in chat-week: ls -la notes");
        until("the other chat asks", || app.session.borrow().as_ref().is_some_and(|s| s.chats.iter().any(|c| c.id == "chat-week" && s.statuses.get(&c.session_id).is_some_and(|w| w == "needs_input")))).await;
        until("this chat's run is over", || idle(app)).await;
        pause(700).await;
        let said = app.notes_up().iter().any(|(n, _)| n.chat == "chat-week" && !n.approval.is_empty());
        if said != on {
            fail(&format!("an approval is said only when it is wanted: {on}"));
        }
        app.open_chat("chat-week", true);
        until("its question can be answered", || pressable(app.shell.root.upcast_ref(), "Deny")).await;
        // The pretend server refuses the first answer.
        until("the question is gone", || idle(app) || (click(app.shell.root.upcast_ref(), "Deny") && false)).await;
        app.open_chat("chat-lens", true);
        until("back in the first chat", || app.shows(&View::Chat) && idle(app)).await;
    }

    // An automation's chat, and a reminder.
    for on in [false, true] {
        switch(app, About::Automation, on).await;
        app.open_chat("chat-week", true);
        until("the automation's chat is open", || app.shows(&View::Chat) && idle(app)).await;
        calm().await;
        let session = app.session.borrow().as_ref().and_then(|s| s.open_session.clone()).unwrap_or_default();
        // Not a "long" one: the pretend server takes half a minute for those in the full walk.
        say(app, "said while another chat is open");
        until("it works", || !idle(app)).await;
        app.open_chat("chat-bike", true);
        until("it ended while another chat is open", || app.session.borrow().as_ref().is_some_and(|s| s.statuses.get(&session).is_some_and(|w| w == "idle"))).await;
        pause(900).await;
        if up(&format!("done:{session}")) != on {
            fail(&format!("an automation's result is said only when it is wanted: {on}"));
        }
    }
    calm().await;
}
