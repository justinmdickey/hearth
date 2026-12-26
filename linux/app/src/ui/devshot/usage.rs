//! How full a chat is, what its last run did and what the plan has left (`HEARTH_WALK=usage`).

use super::rich::button;
use super::*;
use crate::ui::usage::{CONTEXT, USAGE};

pub async fn walk(app: Rc<App>, dir: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    let _ = std::fs::create_dir_all(&dir);
    app.connect.fill(&server, &token);
    app.connect_with(server, token).await;
    until("connected", || app.session.borrow().as_ref().is_some_and(|s| !s.chats.is_empty()) && idle(&app)).await;
    app.open_chat("chat-sourdough", true);
    let pane = app.shell.pane.clone();
    let page: gtk::Widget = pane.page().clone().upcast();
    let meters = &pane.meters;
    let tip = || meters.ring.tooltip_text().unwrap_or_default().to_string();
    until("the ring knows", || idle(&app) && tip().ends_with(" of 262,144 tokens used")).await;
    let before = tip();
    if has_text(&page, "tok/s") || meters.limit.is_visible() {
        fail("a chat that did nothing yet says what it did");
    }

    // ---- what a run did ----
    pane.set_text("Slowly, the long version");
    pane.send();
    until("it runs", || !idle(&app)).await;
    let line = pane.root.clone().upcast::<gtk::Widget>();
    until("the speed while it writes", || has_text(&line, " s · ~")).await;
    pause(2500).await;
    if !has_text(&line, "Working · ") || !has_text(&line, " s · ~") || has_text(&page, "tok/s") {
        fail("the speed of a run that goes on stands in its line, and nowhere else");
    }
    shot(&app, &dir, "usage-live").await;
    until("its speed", || idle(&app) && has_text(&page, "tok/s")).await;
    if tip() == before {
        fail("the ring did not move on");
    }
    pause(600).await;
    shot(&app, &dir, "usage-run").await;

    // ---- the plan warns ----
    pane.set_text("Near the limit");
    pane.send();
    until("the warning", || idle(&app) && meters.limit.is_visible() && has_text(meters.limit.upcast_ref(), "Weekly limit 92% · resets ")).await;
    // The speed stands under the last answer only.
    let shown = super::rich::all::<gtk::Label>(&page).iter().filter(|l| l.is_mapped() && l.text().contains("tok/s")).count();
    if shown > 1 {
        fail(&format!("{shown} answers say what a run did"));
    }

    // ---- the context page ----
    let panel = crate::ui::panel::get().unwrap();
    pane.set_text("/context");
    pane.send();
    until("the context page", || panel.shown().as_deref() == Some(CONTEXT)).await;
    let root: gtk::Widget = panel.root.clone().upcast();
    until("what fills it", || has_text(&root, "System 9.4K") && has_text(&root, "auto-compacts at 70%") && has_text(&root, "Last compacted") && has_text(&root, "Never")).await;
    pause(500).await;
    shot(&app, &dir, "usage-context").await;
    button(&root, "Model").emit_clicked();
    until("the picker", || pane.picker_open() && panel.is_open() == app.shell.wide.get()).await;
    pane.pick_listed("ember-large");
    until("the picker is away", || !pane.picker_open()).await;
    meters.open_context(&pane);
    until("the page again", || has_text(&root, "Compact now")).await;
    button(&root, "Compact now").emit_clicked();
    until("the page follows", || has_text(&root, "Compacting")).await;
    shot(&app, &dir, "usage-compacting").await;
    until("it was shrunk", || idle(&app) && has_text(&root, "Last compacted") && !has_text(&root, "Never") && has_text(&root, "Not known yet")).await;
    // The ring puts the page away again.
    meters.ring.emit_clicked();
    until("the page is away", || !panel.is_open()).await;

    // ---- the usage page ----
    meters.limit.emit_clicked();
    until("the usage page", || panel.shown().as_deref() == Some(USAGE) && has_text(&root, "Plan limits") && has_text(&root, "$0.42") && has_text(&root, "Weekly (7 d) · resets Mon 6:00 AM")).await;
    pause(500).await;
    shot(&app, &dir, "usage-panel").await;
    panel.close(USAGE);

    // ---- an automation wrote in the chat: its name once, and not its prompt ----
    let labels = || super::rich::all::<gtk::Label>(&page).into_iter().filter(|l| l.is_mapped() && l.text() == "AUTOMATION · MORNING CHECK").count();
    pane.set_text("While I am out");
    pane.send();
    until("what it wrote", || idle(&app) && labels() == 1 && has_text(&page, "Rain from 2 PM") && has_text(&page, "Cover the seedlings")).await;
    if has_text(&page, "Look at the garden forecast") {
        fail("the automation's prompt looks like the person's words");
    }
    pause(500).await;
    shot(&app, &dir, "automation").await;
    app.open_chat("chat-week", true);
    until("another chat, without its pages", || idle(&app) && !panel.is_open() && !meters.limit.is_visible()).await;
    println!("walk ok: usage");
    println!("walk done");
    std::process::exit(0);
}
