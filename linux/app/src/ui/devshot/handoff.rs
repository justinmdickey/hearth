//! A chat that changes engine (`HEARTH_WALK=handoff`, with `HEARTH_FAKE_PARTS=1`): the earlier
//! part folded over it, and what the next model was given.

use hearth_core::parts::WAITS;

use super::rich::all;
use super::*;

fn press(root: &gtk::Widget, words: &str) {
    let b = all::<gtk::Button>(root).into_iter().find(|b| b.is_mapped() && has_text(b.upcast_ref(), words)).unwrap_or_else(|| fail(&format!("no button {words}")));
    b.emit_clicked();
}

pub async fn walk(app: Rc<App>, dir: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    let _ = std::fs::create_dir_all(&dir);
    app.connect.fill(&server, &token);
    app.connect_with(server, token).await;
    until("connected", || app.session.borrow().as_ref().is_some_and(|s| !s.chats.is_empty()) && idle(&app)).await;
    let pane = app.shell.pane.clone();
    let page: gtk::Widget = pane.page().clone().upcast();
    app.open_chat("chat-bike", true);
    until("the chat is open", || idle(&app) && last_answer(&app).is_some()).await;
    if pane.parts.root.is_visible() {
        fail("a chat that never changed engine has no parts");
    }
    until("the models are there", || pane.pick_listed("kindle-code")).await;
    until("the card waits", || pane.parts.root.is_visible() && has_text(&page, WAITS) && has_text(&page, "Earlier · with") && idle(&app)).await;
    if pane.is_blank() || has_text(&page, "Clean and oil") {
        fail("the earlier part is folded, and the chat is not a new one");
    }
    pause(400).await;
    shot(&app, &dir, "handoff-waits").await;
    press(&page, "Earlier · with");
    until("the earlier part is there", || has_text(&page, "Clean and oil")).await;
    pause(400).await;
    shot(&app, &dir, "handoff-earlier").await;
    press(&page, "Earlier · with");
    say(&app, "Go on from here");
    until("the summary went with the message", || idle(&app) && last_answer(&app).is_some() && !has_text(&page, WAITS) && has_text(&page, "Handed off to")).await;
    pause(400).await;
    shot(&app, &dir, "handoff-sent").await;
    press(&page, "Handed off to");
    until("it opens again to read", || has_text(&page, "starts from a summary")).await;
    pause(300).await;
    shot(&app, &dir, "handoff-open").await;

    // Another chat has none of it, and coming back brings it again.
    app.open_chat("chat-lens", true);
    until("another chat", || idle(&app) && last_answer(&app).is_some() && !pane.parts.root.is_visible()).await;
    app.open_chat("chat-bike", true);
    until("it is there again", || idle(&app) && pane.parts.root.is_visible() && has_text(&page, "Earlier · with") && last_answer(&app).is_some()).await;
    println!("walk done");
    app.end_session();
    std::process::exit(0);
}
