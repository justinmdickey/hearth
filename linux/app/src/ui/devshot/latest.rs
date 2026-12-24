//! Reading back while an answer comes, and the way to its end again (`HEARTH_WALK=latest`).

use super::rich::{all, button};
use super::*;

const WORDS: &str = "Jump to latest";

pub async fn walk(app: Rc<App>, dir: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    let _ = std::fs::create_dir_all(&dir);
    app.connect.fill(&server, &token);
    app.connect_with(server, token).await;
    until("connected", || app.session.borrow().as_ref().is_some_and(|s| !s.chats.is_empty()) && idle(&app)).await;
    app.open_chat("chat-sourdough", true);
    let pane = app.shell.pane.clone();
    let root: gtk::Widget = pane.root.clone().upcast();
    let adj = pane.scroller.vadjustment();
    let left = || adj.upper() - adj.page_size() - adj.value();
    let shown = || all::<gtk::Button>(&root).iter().any(|b| b.is_mapped() && b.label().as_deref() == Some(WORDS));
    until("the chat", || idle(&app) && pane.latest().is_some_and(|v| !v.items.is_empty())).await;
    for _ in 0..3 {
        pane.set_text("Give me the long version");
        pane.send();
        until("it runs", || !idle(&app)).await;
        until("it is done", || idle(&app)).await;
    }
    pause(400).await;
    if shown() || left() > 48.0 {
        fail("the end is shown, and so is the way to it");
    }

    // ---- reading back while an answer comes: the page stays, and the button is there ----
    pane.set_text("Give me the long version");
    pane.send();
    until("it runs again", || !idle(&app)).await;
    pause(300).await;
    adj.set_value((adj.value() - 400.0).max(0.0));
    until("the button", shown).await;
    let at = adj.value();
    shot(&app, &dir, "latest").await;
    until("the answer is there", || idle(&app)).await;
    pause(400).await;
    if (adj.value() - at).abs() > 1.0 || !shown() {
        fail(&format!("the page went from {at} to {} under the reader", adj.value()));
    }

    // ---- one press: the end, no button, and the box has the keyboard ----
    button(&root, WORDS).emit_clicked();
    until("the end", || left() < 2.0 && !shown()).await;
    if pane.root.root().and_then(|r| r.focus()).as_ref() != Some(pane.input.upcast_ref()) {
        fail("the keyboard is not in the box");
    }
    // It follows again.
    pane.set_text("Give me the long version");
    pane.send();
    until("one more", || !idle(&app)).await;
    until("one more is done", || idle(&app)).await;
    pause(600).await;
    if shown() || left() > 48.0 {
        fail("the page no longer follows");
    }

    // ---- scrolled down by hand: the button goes by itself ----
    adj.set_value((adj.value() - 400.0).max(0.0));
    until("the button again", shown).await;
    adj.set_value(adj.upper());
    until("it went by itself", || !shown()).await;
    // Another chat starts at its end.
    adj.set_value((adj.value() - 400.0).max(0.0));
    until("the button once more", shown).await;
    app.open_chat("chat-lens", true);
    until("another chat has none", || idle(&app) && !shown()).await;
    println!("walk ok: latest");
    println!("walk done");
    std::process::exit(0);
}
