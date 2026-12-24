//! Dictation (`HEARTH_WALK=dictate`), with a tone for a microphone: words in the middle of what
//! is written, a chat that is left while it listens, the choice of a model in Settings, a
//! recording that waits, and Send while it listens.

use hearth_core::speech::Choice;

use super::rich::{all, button};
use super::*;

const WHOLE: &str = "Move the lesson to Thursday and book the small room.";

pub async fn walk(app: Rc<App>, dir: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    let _ = std::fs::create_dir_all(&dir);
    app.connect.fill(&server, &token);
    app.connect_with(server, token).await;
    until("connected", || app.session.borrow().as_ref().is_some_and(|s| !s.chats.is_empty()) && idle(&app)).await;
    app.open_chat("chat-week", true);
    until("the chat of the week is open", || idle(&app)).await;
    let pane = app.shell.pane.clone();
    let d = &pane.dictate;
    let b = pane.input.buffer();
    let sent = || pane.current().map(|v| v.outbox.len() + v.items.len()).unwrap_or(0);
    until("there is a microphone", || d.button.is_visible() && d.button.is_sensitive()).await;
    let before = sent();

    // ---- in the middle of what is written ----
    pane.set_text("Plan: today");
    b.place_cursor(&b.iter_at_offset(5));
    d.button.emit_clicked();
    until("words come", || pane.text().starts_with("Plan: Move the lesson to Thursday and") && pane.text().ends_with(" today")).await;
    if pane.input.is_editable() || !d.button.has_css_class("listening") || !d.level.is_visible() || d.level.fraction() < 0.05 {
        fail("the box does not show that it listens");
    }
    if d.said.is_visible() {
        fail(&format!("plain listening needs no words: {}", d.said.label()));
    }
    shot(&app, &dir, "dictate-listens").await;
    d.button.emit_clicked();
    if d.button.is_sensitive() || d.said.label() != "Transcribing" {
        fail("the last words are waited for in silence");
    }
    let spoken = format!("Plan: {WHOLE} today");
    until("the box is free again", || !d.is_going()).await;
    let at = b.cursor_position() as usize;
    if pane.text() != spoken || at != spoken.len() - 6 || !pane.input.is_editable() || d.level.is_visible() {
        fail(&format!("after the stop: {:?}, cursor {at}", pane.text()));
    }
    b.undo();
    if pane.text() != "Plan: today" {
        fail(&format!("one step takes the words out again: {:?}", pane.text()));
    }
    b.redo();
    if pane.text() != spoken || sent() != before {
        fail("dictation sent something, or lost its words");
    }

    // ---- Escape stops it; a second one does not wait ----
    pane.set_text("");
    d.toggle(&pane);
    until("words come", || pane.text().to_lowercase().starts_with("move the lesson")).await;
    if !d.escape(&pane) || !d.is_going() {
        fail("Escape does not only stop it");
    }
    until("the words are kept", || !d.is_going()).await;
    if !pane.text().starts_with("Move the lesson") || d.escape(&pane) {
        fail(&format!("after Escape: {:?}", pane.text()));
    }

    // ---- the chat is left while it listens: the words are where they were said ----
    pane.set_text("");
    d.toggle(&pane);
    until("words come", || pane.text().to_lowercase().starts_with("move the")).await;
    app.open_chat("chat-shopping", true);
    until("another chat", || pane.chat_id() == "chat-shopping" && idle(&app)).await;
    if d.is_going() || !pane.text().is_empty() || !pane.input.is_editable() {
        fail("it went along to the other chat");
    }
    until("its last words followed", || pane.draft_of("chat-week").is_some_and(|(t, _)| t.starts_with("Move the") && t.ends_with('.'))).await;
    app.open_chat("chat-week", true);
    until("back", || pane.chat_id() == "chat-week" && idle(&app)).await;
    if !pane.text().ends_with('.') || pane.text().to_lowercase().matches("move").count() != 1 {
        fail(&format!("back in the chat: {:?}", pane.text()));
    }

    // ---- the model, in Settings ----
    app.open_settings();
    let page: gtk::Widget = app.settings.root.clone().upcast();
    let row = |name: &str| {
        let name = format!("speech {name}");
        find(&page, &|w| w.widget_name() == name).and_downcast::<gtk::Button>().unwrap_or_else(|| fail(&format!("no {name}")))
    };
    let list = |name: &str| {
        let mut child = row(name).first_child();
        while let Some(c) = child {
            if let Some(p) = c.downcast_ref::<gtk::Popover>() {
                return p.clone();
            }
            child = c.next_sibling();
        }
        fail(&format!("no list under {name}"))
    };
    until("the group", || has_text(&page, "Speech to text") && has_text(&page, "Model")).await;
    pause(300).await;
    row("Service").emit_clicked();
    pause(400).await;
    let lines = |p: &gtk::Popover| all::<gtk::Label>(p.upcast_ref()).iter().filter(|l| l.is_mapped()).map(|l| l.text().to_string()).collect::<Vec<_>>();
    let services = lines(&list("Service"));
    if services != ["Hearth", "Example", "Other box", "Show all services"] {
        fail(&format!("the services are {services:?}"));
    }
    button(list("Service").upcast_ref(), "Example").emit_clicked();
    pause(400).await;
    let l = list("Service");
    println!("the models of Example: {:?}", lines(&l));
    shot(&app, &dir, "speech-models").await;
    button(l.upcast_ref(), "Quill Large").emit_clicked();
    until("it is chosen", || has_text(&page, "Quill Large") && has_text(&page, "Example")).await;
    pause(400).await;
    shot(&app, &dir, "speech-settings").await;
    app.close_settings();

    // ---- a model that wants the whole recording, and does not answer ----
    pane.set_text("");
    d.toggle(&pane);
    until("it says when the words come", || d.said.label() == "Listening, words come after you stop" && d.said.is_visible() && d.level.fraction() > 0.0).await;
    pause(900).await;
    shot(&app, &dir, "dictate-records").await;
    d.stop();
    until("the recording is kept", || d.waits().is_some()).await;
    if d.waits().as_deref() != Some("Example is busy. Try again in a minute. Your recording is kept.") || !pane.status_text().is_empty() {
        fail(&format!("it says {:?} and {:?}", d.waits(), pane.status_text()));
    }
    pause(300).await;
    shot(&app, &dir, "dictate-kept").await;
    app.open_chat("chat-shopping", true);
    until("another chat", || pane.chat_id() == "chat-shopping" && idle(&app)).await;
    if d.waits().is_some() {
        fail("the recording shows in another chat");
    }
    app.open_chat("chat-week", true);
    until("it waits in its chat", || d.waits().is_some() && idle(&app)).await;

    // ---- Delete asks first, and Cancel keeps it ----
    d.delete.emit_clicked();
    // The question itself: a search from the button would find the button.
    let at = d.delete.last_child().unwrap();
    if d.waits().is_none() || button(&at, "Delete").is_sensitive() {
        fail("one press deletes it, or two in a row");
    }
    until("it asks", || has_text(&at, "Delete this recording?") && has_text(&at, "You can’t undo this.")).await;
    pause(300).await;
    save_widget(&app, &at, &dir, "dictate-delete");
    button(&at, "Cancel").emit_clicked();
    until("the question is away", || !has_text(&at, "Delete this recording?")).await;
    if d.waits().is_none() {
        fail("Cancel deleted it");
    }

    // ---- the box goes to another chat, as when a project is chosen: all of it goes along ----
    pane.carry_box_to("chat-shopping");
    app.open_chat("chat-shopping", true);
    until("the recording went along with the box", || pane.chat_id() == "chat-shopping" && d.waits().is_some() && idle(&app)).await;
    pane.set_text("Also:");
    d.again.emit_clicked();
    until("its words come after what is written", || pane.text() == "Also: Remind Kim about the blue folder." && d.waits().is_none()).await;

    let profile = app.session.borrow().as_ref().map(|s| s.profile.clone()).unwrap_or_default();
    app.set_speech(&profile, &Choice::Default);
    pane.set_text("");
    d.toggle(&pane);
    until("words come", || pane.text().to_lowercase().starts_with("move the")).await;
    pane.carry_box_to("chat-week");
    app.open_chat("chat-week", true);
    until("the last words went along too", || pane.chat_id() == "chat-week" && idle(&app) && pane.text().starts_with("Move the") && pane.text().ends_with('.')).await;
    if pane.draft_of("chat-shopping").is_some_and(|(t, _)| !t.is_empty()) {
        fail("words stay behind in the chat the box left");
    }

    // ---- a model that is gone ----
    app.set_speech(&profile, &Choice::Model { id: "gone".into(), label: "Old Quill".into(), provider: "Example".into(), live: true });
    pane.set_text("");
    d.toggle(&pane);
    until("the server's own takes over, and that is said", || pane.status_text() == "Old Quill is gone. Dictation uses Hearth’s default." && pane.text().contains("Thursday and")).await;
    if app.speech_choice(&profile) != Choice::Default {
        fail("the gone model is still chosen");
    }

    // ---- Send while it listens: every word goes ----
    let was = sent();
    pane.send();
    until("it is sent whole", || pane.text().is_empty() && sent() > was && has_text(pane.page().upcast_ref(), WHOLE)).await;
    until("the answer is there", || idle(&app)).await;
    let _ = std::fs::remove_dir(std::env::temp_dir().join(format!("hearth-recordings-{}", std::process::id())));
    println!("walk done");
    std::process::exit(0);
}
