//! Links to older chats and what a search found (`HEARTH_WALK=links`): the chat opens at that
//! message, wherever it stands. The pretend server has the long chat (`HEARTH_FAKE_LONG=300`).

use hearth_core::{links, work::Row};

use super::rich::{all, button};
use super::*;
use crate::ui::panel;

/// Presses a link as the text it stands in does.
fn follow(app: &App, url: &str) {
    let _ = app.shell.pane.page().activate_action(super::super::links::OPEN, Some(&url.to_variant()));
}

fn open(app: &App) -> String {
    app.session.borrow().as_ref().and_then(|s| s.open_id.clone()).unwrap_or_default()
}

/// Where the row that is marked stands, from the top of the page's window.
fn marked(app: &App) -> Option<f32> {
    let row = find(app.shell.pane.page().upcast_ref(), &|w| w.has_css_class("found"))?;
    row.compute_point(&app.shell.pane.scroller, &gtk::graphene::Point::zero()).map(|p| p.y())
}

async fn lands(app: &App, chat: &str, words: &str) {
    until(&format!("{chat} is open at the message"), || open(app) == chat && idle(app) && marked(app).is_some_and(|y| (0.0..200.0).contains(&y))).await;
    if !has_text(app.shell.pane.page().upcast_ref(), words) {
        fail(&format!("{words} is not on the page"));
    }
}

pub async fn walk(app: Rc<App>, dir: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    let _ = std::fs::create_dir_all(&dir);
    app.connect.fill(&server, &token);
    app.connect_with(server, token).await;
    until("connected", || app.session.borrow().as_ref().is_some_and(|s| !s.chats.is_empty()) && idle(&app)).await;
    let pane = app.shell.pane.clone();
    let page: gtk::Widget = pane.page().clone().upcast();
    let window: gtk::Widget = app.window.clone().upcast();

    // ---- an answer names older chats ----
    app.open_chat("chat-bike", true);
    until("the chat is open", || open(&app) == "chat-bike" && idle(&app)).await;
    say(&app, "Which old chats say how long it takes?");
    until("the answer names them", || idle(&app) && has_text(&page, "the long one")).await;
    pause(300).await;
    shot(&app, &dir, "links-answer").await;
    let label = all::<gtk::Label>(&page).into_iter().find(|l| l.text().contains("the long one")).unwrap_or_else(|| fail("no answer"));
    if label.label().matches("<a href=\"hearth://chat/").count() != 4 || label.label().contains("title=\"hearth") {
        fail(&format!("four links, without the address: {}", label.label()));
    }

    // Far up in a long chat: rows that were not built.
    label.emit_by_name::<bool>("activate-link", &[&"hearth://chat/chat-long/chat-long-e42"]);
    lands(&app, "chat-long", "Answer 41").await;
    pause(300).await;
    if at_end(&app) {
        fail(&format!("the page went to its end: {:?}, {:?}", pane.scroll_position(), marked(&app)));
    }
    shot(&app, &dir, "links-landed").await;
    pause(2200).await;
    if marked(&app).is_some() {
        fail("the mark stays");
    }
    // The page is the person's again, and an answer does not pull it down.
    let was = pane.scroller.vadjustment().value();
    pane.scroll_to(was + 300.0);
    pause(500).await;
    if (pane.scroller.vadjustment().value() - was).abs() < 100.0 {
        fail("the page does not let go");
    }
    // The last message cannot stand at the top; and in the chat that is open already.
    follow(&app, "hearth://chat/chat-long/chat-long-e300");
    until("the last one is marked, at the end", || marked(&app).is_some() && at_end(&app)).await;
    follow(&app, "hearth://chat/chat-long/chat-long-e1");
    lands(&app, "chat-long", "Question 0").await;

    // Without a message, and with one that is not there: as always, at the end.
    for url in ["hearth://chat/chat-bike", "hearth://chat/chat-long/nothing"] {
        follow(&app, url);
        let chat = links::chat_link(url).map(|l| l.chat).unwrap_or_default();
        until("it is open at its end", || open(&app) == chat && idle(&app) && at_end(&app)).await;
        pause(300).await;
        if marked(&app).is_some() {
            fail("nothing is meant, and something is marked");
        }
    }

    // Gone, and in another profile: a line, and nothing opens.
    for (url, says) in [("hearth://chat/chat-none/x", links::GONE), ("hearth://chat/chat-work/chat-work-e2", links::ELSEWHERE)] {
        follow(&app, url);
        until(says, || has_text(&window, says)).await;
        shot(&app, &dir, if says == links::GONE { "links-gone" } else { "links-elsewhere" }).await;
        if open(&app) != "chat-long" {
            fail("another chat was opened");
        }
    }

    // ---- among the steps ----
    app.open_chat("chat-week", true);
    until("the chat of the week is open", || open(&app) == "chat-week" && idle(&app)).await;
    say(&app, "Look after the garden");
    until("it worked", || idle(&app) && last_answer(&app).is_some_and(|(t, _, _)| t.contains("Look after"))).await;
    let step = pane.current().and_then(|v| {
        let rows = hearth_core::work::rows(&v.items, hearth_core::work::Now::default());
        rows.iter().find_map(|r| if let Row::Work(w) = r { w.items.last().map(|i| i.entry.clone()) } else { None })
    });
    let Some(step) = step.filter(|s| !s.is_empty()) else { fail("no step has an entry") };
    follow(&app, &format!("hearth://chat/chat-week/{step}"));
    let side = panel::get().unwrap_or_else(|| fail("no panel"));
    until("the steps are open", || side.shown().as_deref() == Some("steps")).await;
    pause(400).await;
    shot(&app, &dir, "links-step").await;
    side.close_all();

    // ---- in an older version ----
    until("it can go again", || button(&page, "Try again").is_sensitive()).await;
    button(&page, "Try again").emit_clicked();
    until("there are two versions", || (idle(&app) && has_text(&page, "2 of 2")) || has_text(&page, "Try again?")).await;
    if has_text(&page, "Try again?") {
        all::<gtk::Button>(&page).into_iter().filter(|b| b.is_mapped() && b.label().as_deref() == Some("Try again")).for_each(|b| b.emit_clicked());
        until("there are two versions", || idle(&app) && has_text(&page, "2 of 2")).await;
    }
    follow(&app, "hearth://chat/chat-week/chat-week-e2");
    until("the version before is beside it", || side.shown().as_deref() == Some("older") && has_text(&window, "1 of 2")).await;
    pause(400).await;
    shot(&app, &dir, "links-older").await;
    side.close_all();

    // ---- a message that a search found ----
    app.toggle_search();
    app.shell.search.set_text("Answer 101");
    until("it is found", || app.shell.result_count() == 1).await;
    app.shell.search.emit_activate();
    lands(&app, "chat-long", "Answer 101").await;
    shot(&app, &dir, "links-search").await;
    println!("walk done");
    app.end_session();
    std::process::exit(0);
}
