//! Text to speech (`HEARTH_WALK=aloud`): the address in Settings, and an answer that is read, by
//! a speaker that plays nothing.

use super::rich::{all, button};
use super::*;
use crate::ui::current_settings;

/// As in the pretend server.
const KEY: &str = "voice-key-for-tests";

pub async fn walk(app: Rc<App>, dir: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    let _ = std::fs::create_dir_all(&dir);
    app.connect.fill(&server, &token);
    app.connect_with(server.clone(), token).await;
    until("connected", || app.session.borrow().as_ref().is_some_and(|s| !s.chats.is_empty()) && idle(&app)).await;
    app.open_chat("chat-week", true);
    until("the chat of the week is open", || idle(&app) && !app.shell.pane.answers().is_empty()).await;
    let pane = app.shell.pane.clone();
    let last = || {
        let a = pane.answers().pop().unwrap_or_else(|| fail("no answer"));
        all::<gtk::Button>(&a).into_iter().find(|b| b.has_css_class("read-aloud")).unwrap_or_else(|| fail("no button to read it aloud"))
    };
    let reading = || all::<gtk::Button>(pane.page().upcast_ref()).into_iter().filter(|b| b.has_css_class("reading")).count();

    last().emit_clicked();
    until("it says what is missing", || pane.status_text() == "Set up text to speech in Settings first.").await;
    if reading() != 0 {
        fail("it reads without a voice");
    }

    // ---- the address ----
    app.open_settings();
    let page = app.settings.aloud.clone();
    let root: gtk::Widget = page.root.clone().upcast();
    let names = |id: &str| find(&root, &|w| w.widget_name() == id).and_downcast::<gtk::Button>().unwrap_or_else(|| fail(&format!("no {id}")));
    let list = |id: &str| find(names(id).upcast_ref(), &|w| w.is::<gtk::Popover>()).unwrap_or_else(|| fail(&format!("no list under {id}")));
    if !has_text(&root, "Not set") || page.connect.is_sensitive() {
        fail("an empty address can be connected");
    }
    // It comes into sight as when one tabs to it.
    page.address.grab_focus();
    page.address.set_text(&server);
    page.key.set_text("wrong");
    page.connect.emit_clicked();
    until("a wrong key is refused", || has_text(&root, "That key was refused.")).await;
    pause(300).await;
    shot(&app, &dir, "aloud-refused").await;
    page.key.set_text(KEY);
    if has_text(&root, "That key was refused.") {
        fail("the old refusal stays");
    }
    page.connect.emit_clicked();
    until("the person chooses the model", || has_text(&root, "Choose") && names("aloud Model").first_child().is_some_and(|c| c.next_sibling().is_some())).await;
    pause(400).await;
    shot(&app, &dir, "aloud-models").await;
    button(&list("aloud Model"), "kokoro").emit_clicked();
    until("it is connected", || has_text(&root, "Connected") && has_text(&root, "Ada")).await;
    if !page.key.text().is_empty() || page.key.placeholder_text().as_deref() != Some("Saved") {
        fail("the key is shown");
    }
    pause(400).await;
    names("aloud Voice").emit_clicked();
    pause(400).await;
    button(&list("aloud Voice"), "Bea").emit_clicked();
    until("the voice is chosen", || has_text(&root, "Bea") && has_text(&root, "Connected")).await;
    pause(400).await;
    shot(&app, &dir, "aloud-settings").await;
    app.close_settings();
    let kept = current_settings().aloud;
    if (kept.model.as_str(), kept.voice.as_str(), kept.keyed) != ("kokoro", "Bea", true) || kept.to_json().to_string().contains(KEY) {
        fail(&format!("kept: {kept:?}"));
    }

    // ---- an answer is read ----
    let b = last();
    b.emit_clicked();
    until("it reads", || reading() == 1).await;
    pause(400).await;
    if b.tooltip_text().as_deref() != Some("Stop reading") {
        fail("the button does not say that it stops");
    }
    shot(&app, &dir, "aloud-reads").await;
    b.emit_clicked();
    if reading() != 0 || b.tooltip_text().as_deref() != Some("Read aloud") {
        fail("a second press does not stop it");
    }
    b.emit_clicked();
    until("it reads to its end", || reading() == 0).await;
    if !pane.status_text().is_empty() {
        fail(&format!("it says {:?}", pane.status_text()));
    }
    println!("check ok: read, stopped, and read to the end");

    // ---- what ends it ----
    b.emit_clicked();
    app.open_chat("chat-shopping", true);
    until("another chat", || pane.chat_id() == "chat-shopping" && idle(&app)).await;
    app.open_chat("chat-week", true);
    until("back", || pane.chat_id() == "chat-week" && idle(&app) && !pane.answers().is_empty()).await;
    if reading() != 0 {
        fail("it went on after its chat was left");
    }
    last().emit_clicked();
    pane.dictate.toggle(&pane);
    if reading() != 0 || !pane.dictate.is_going() {
        fail("dictation hears the voice");
    }
    pane.dictate.stop();
    until("the dictation is over", || !pane.dictate.is_going()).await;
    pane.set_text("");

    // ---- it is taken away ----
    app.open_settings();
    until("it is still connected", || has_text(&root, "kokoro") && has_text(&root, "Saved")).await;
    let remove = button(&root, "Remove…");
    remove.emit_clicked();
    // The question itself: a search from the button would find the button.
    let at = remove.last_child().unwrap();
    until("it asks", || has_text(&at, "Remove this address?") && has_text(&at, "Its key is removed too.")).await;
    if !current_settings().aloud.is_set() {
        fail("one press takes it away");
    }
    pause(300).await;
    save_widget(&app, &at, &dir, "aloud-remove");
    button(&at, "Cancel").emit_clicked();
    until("the question is away", || !has_text(&at, "Remove this address?")).await;
    if !current_settings().aloud.is_set() {
        fail("Cancel took it away");
    }
    remove.emit_clicked();
    let at = remove.last_child().unwrap();
    until("it can be pressed", || has_text(&at, "Remove this address?") && button(&at, "Remove").is_sensitive()).await;
    button(&at, "Remove").emit_clicked();
    until("nothing is set", || has_text(&root, "Not set") && page.address.text().is_empty()).await;
    if current_settings().aloud.is_set() || app.settings.aloud.key.placeholder_text().as_deref() != Some("Optional") {
        fail("the address or its key stayed");
    }
    println!("walk done");
    std::process::exit(0);
}
