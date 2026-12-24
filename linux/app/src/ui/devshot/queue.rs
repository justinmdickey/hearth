//! `HEARTH_WALK=queue`: messages that wait for the running step, "Clear", and "Undo".

use super::*;

pub async fn walk(app: Rc<App>, dir: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    let _ = std::fs::create_dir_all(&dir);
    app.connect.fill(&server, &token);
    app.connect_with(server, token).await;
    until("connected", || app.session.borrow().as_ref().is_some_and(|s| !s.chats.is_empty()) && idle(&app)).await;
    app.open_chat("chat-week", true);
    let pane = app.shell.pane.clone();
    let row: gtk::Widget = pane.queue_row.root.clone().upcast();
    until("the chat", || idle(&app) && pane.latest().is_some_and(|v| !v.items.is_empty())).await;
    let say = |words: &str| {
        pane.set_text(words);
        pane.send();
    };
    let shown = |words: &str| pane.queue_row.root.is_mapped() && has_text(&row, words);

    say("Take a while over a long answer");
    until("it runs", || !idle(&app)).await;
    until("how long, and what", || has_text(pane.root.upcast_ref(), "Working · 6 min · Running a command · 1 subagent")).await;
    if pane.queue_row.root.is_visible() {
        fail("a line about waiting messages, and none waits");
    }
    say("Leave Tuesday free");
    until("one waits", || shown("1 message waiting for the next step")).await;
    say("And put the errands on Friday");
    until("two wait", || shown("2 messages waiting for the next step")).await;
    shot(&app, &dir, "waiting").await;

    // ---- they come back above what was being typed, and Undo puts everything as it was ----
    pane.set_text("Also");
    click(&row, "Clear");
    until("they are back", || shown("Back in the message box")).await;
    let back = "Leave Tuesday free\n\nAnd put the errands on Friday\nAlso";
    if pane.text() != back {
        fail(&format!("the box holds {:?}", pane.text()));
    }
    shot(&app, &dir, "back").await;
    click(&row, "Undo");
    until("they wait again", || shown("2 messages waiting for the next step")).await;
    if pane.text() != "Also" {
        fail(&format!("after Undo the box holds {:?}", pane.text()));
    }

    // ---- a word typed after Clear: the box is the person's, no Undo ----
    click(&row, "Clear");
    until("they are back again", || shown("Back in the message box")).await;
    pane.set_text("Something else");
    until("no Undo any more", || !pane.queue_row.root.is_visible()).await;

    // ---- the offer goes by itself, and with the chat ----
    say("One more thing");
    until("one waits again", || shown("1 message waiting for the next step")).await;
    click(&row, "Clear");
    until("it is back", || shown("Back in the message box")).await;
    app.open_chat("chat-sourdough", true);
    until("another chat has no such line", || !pane.queue_row.root.is_visible()).await;
    println!("walk ok: queue");
    println!("walk done");
    std::process::exit(0);
}
