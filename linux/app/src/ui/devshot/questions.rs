//! Questions an agent waits with (`HEARTH_WALK=questions`): their notifications, their rows in the
//! Inbox, their card in the chat, and what is said when an answer is refused or comes too late.

use std::rc::Rc;

use adw::prelude::*;
use hearth_core::notify::{self, Note};

use super::super::{App, View};
use super::sizes::{ctrl, sized};
use super::{click, exists, fail, find, frames, has_text, idle, last_answer, pause, pressable, say, shot, until};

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

/// Says `words` to the pretend server, in a chat that nothing else happens in.
pub(super) async fn tell(app: &Rc<App>, words: &'static str) {
    app.open_chat("chat-lens", true);
    until("the chat is open", || app.shows(&View::Chat) && idle(app)).await;
    say(app, words);
    until("the pretend server is told", || idle(app) && last_answer(app).is_some_and(|(t, _, _)| t.contains(words))).await;
}

/// The same page at the smallest and the largest size, when this walk runs alone.
pub(super) async fn at_sizes(app: &Rc<App>, dir: &str, name: &str) {
    if !std::env::var("HEARTH_WALK").is_ok_and(|w| ["questions", "reminders"].contains(&w.as_str())) {
        return;
    }
    for z in [80, 200, 110] {
        sized(app, z).await;
        pause(300).await;
        if z != 110 {
            shot(app, dir, &format!("{name}-{z}")).await;
        }
    }
    pause(500).await;
}

pub(super) async fn walk(app: &Rc<App>, dir: &str) {
    let note = |chat: &str| app.notes_up().into_iter().map(|(n, _)| n).find(|n| n.chat == chat && n.key.starts_with("question:"));
    let press = |n: &Note, label: &str| {
        if let Some(a) = app.window.application() {
            a.activate_action("note-answer", Some(&notify::target_with(n, label).to_variant()));
        }
    };
    let row = |chat: &str| app.shell.inbox.line(chat).filter(|r| find(r, &|w| w.has_css_class("pill")).is_some());
    let tell = |words: &'static str| tell(app, words);
    app.pretend_active.set(Some(true));
    tell("empty the inbox").await;
    tell("questions come").await;

    // One tap on the notification, also for a chat of another profile.
    until("each question is said once", || ["chat-shopping", "chat-bike", "chat-work"].iter().all(|c| note(c).is_some())).await;
    let (seeds, round, work) = (note("chat-shopping").unwrap(), note("chat-bike").unwrap(), note("chat-work").unwrap());
    if (seeds.answers.len(), seeds.open, round.answers.len(), round.open) != (3, false, 2, true) || !round.body.contains("• Not at all") || seeds.body.contains('•') {
        fail("three answers are buttons; of four there are two, Open, and all of them in the text");
    }
    press(&work, "Another answer");
    if note("chat-work").is_none() {
        fail("only the answers it offers count");
    }
    press(&work, "Today");
    let waits = |id: &str| app.session.borrow().as_ref().is_some_and(|s| s.questions.get(id).is_some());
    until("an answer from a notification is taken, and it goes", || note("chat-work").is_none() && !waits(&work.approval)).await;

    ctrl(app, gtk::gdk::Key::i);
    until("the Inbox has a row for each question, with its answers", || row("chat-shopping").is_some_and(|r| pressable(&r, "Leave it empty") && exists(&r, "Something else")) && row("chat-bike").is_some_and(|r| pressable(&r, "Not at all")))
        .await;
    if find(&row("chat-shopping").unwrap(), &|w| w.tooltip_text().as_deref() == Some("Settle")).is_some() || find(&row("chat-shopping").unwrap(), &|w| w.tooltip_text().as_deref() == Some("Snooze")).is_none() {
        fail("a question can be snoozed and not settled");
    }
    frames(app, 2).await;
    shot(app, dir, "16i-inbox-questions").await;
    at_sizes(app, dir, "16i-inbox-questions").await;

    // Somebody else was first: said with what was chosen, and gone here too.
    tell("somebody is first").await;
    ctrl(app, gtk::gdk::Key::i);
    until("its answers wake", || row("chat-shopping").is_some_and(|r| pressable(&r, "Beans"))).await;
    click(&row("chat-shopping").unwrap(), "Beans");
    until("a late answer says what was chosen", || app.shell.inbox.said().is_some_and(|s| s.contains("already answered. Answer: Peas"))).await;
    until("the row and the notification are gone", || row("chat-shopping").is_none() && note("chat-shopping").is_none()).await;

    // Refused: it still waits, in the chat with the reason.
    tell("refuse an answer").await;
    ctrl(app, gtk::gdk::Key::i);
    until("its answers wake", || row("chat-bike").is_some_and(|r| pressable(&r, "Something else"))).await;
    click(&row("chat-bike").unwrap(), "Something else");
    let pane: &gtk::Widget = app.shell.pane.root.upcast_ref();
    let card = || find(pane, &|w| w.has_css_class("asks"));
    until("Something else opens the chat, ready to type in", || app.shows(&View::Chat) && card().is_some_and(|c| pressable(&c, "To 5 grams")) && app.shell.pane.has_focus()).await;
    if !find(&card().unwrap(), &|w| w.has_css_class("outline")).is_some_and(|w| has_text(&w, "Something else")) {
        fail("Something else is a button like the answers");
    }
    frames(app, 3).await;
    shot(app, dir, "16j-question").await;
    click(&card().unwrap(), "To 5 grams");
    until("a refused answer says why, and can be given again", || card().is_some_and(|c| has_text(&c, "The project is being shipped") && pressable(&c, "To 5 grams"))).await;
    frames(app, 2).await;
    shot(app, dir, "16k-question-refused").await;
    at_sizes(app, dir, "16k-question-refused").await;
    click(&card().unwrap(), "To 5 grams");
    until("a taken answer goes into the chat", || card().is_none() && idle(app) && has_text(pane, "To 5 grams")).await;
    until("and its notification goes", || note("chat-bike").is_none()).await;

    // Settled elsewhere while the card is on screen, and an answer in one's own words.
    tell("questions come").await;
    tell("somebody is first").await;
    app.open_chat("chat-shopping", true);
    until("the chat is there, and nothing of the answer given in the Inbox", || idle(app) && !has_text(pane, "already answered")).await;
    until("the card is there", || card().is_some_and(|c| pressable(&c, "Beans"))).await;
    click(&card().unwrap(), "Beans");
    until("a late answer has nothing to press any more", || card().is_none() && has_text(pane, "This question was already answered. Answer: Peas")).await;
    frames(app, 2).await;
    shot(app, dir, "16l-question-over").await;
    app.open_chat("chat-bike", true);
    until("another question", || card().is_some()).await;
    app.open_chat("chat-shopping", true);
    until("it is said until the chat is left", || idle(app) && !has_text(pane, "already answered")).await;
    app.open_chat("chat-bike", true);
    until("the question is still there", || card().is_some() && idle(app)).await;
    say(app, "By weight, please");
    until("a message is an answer too", || card().is_none() && idle(app) && note("chat-bike").is_none()).await;
    let last = note("chat-work").unwrap_or_else(|| fail("the other profile asks again"));
    press(&last, "Tomorrow");
    until("nothing asks any more", || note("chat-work").is_none() && !waits(&last.approval)).await;
    app.open_chat("chat-lens", true);
    until("the chat is idle", || idle(app)).await;
}
