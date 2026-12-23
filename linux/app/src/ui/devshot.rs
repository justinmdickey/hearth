//! Dev only: `HEARTH_SHOTS=<dir>` walks the app against the pretend server
//! (`HEARTH_DEV_SERVER`, `HEARTH_DEV_TOKEN`), saves a PNG of every step and checks a few
//! things on the way. `HEARTH_WINDOW=WxH` sets the window size. It runs headless (Broadway) on
//! the build box and in CI; the pictures are what gets looked at before a change ships.
//!
//! Exit code 0 means every check held; 1 means one did not (the line says which).

use std::cell::Cell;
use std::rc::Rc;
use std::time::Duration;

use adw::prelude::*;
use gtk::glib;

use hearth_core::chat::{OutState, Source};
use hearth_core::transcript::{Block, Ending};

use super::App;

/// `HEARTH_WINDOW=420x760`.
pub fn forced_size() -> Option<(i32, i32)> {
    let v = std::env::var("HEARTH_WINDOW").ok()?;
    let (w, h) = v.split_once('x')?;
    Some((w.parse().ok()?, h.parse().ok()?))
}

fn save(app: &App, dir: &str, name: &str) -> bool {
    save_widget(app, app.window.upcast_ref(), dir, name)
}

/// A picture of one widget. A popover is its own surface and is not in the window's picture.
fn save_widget(app: &App, w: &gtk::Widget, dir: &str, name: &str) -> bool {
    let (width, height) = (w.width(), w.height());
    if width <= 0 || height <= 0 {
        eprintln!("shot {name}: nothing laid out yet");
        return false;
    }
    // A widget that still waits for its layout paints nothing, and headless the next frame can
    // be seconds away while words stream in: lay the window out now.
    let window: &gtk::Widget = app.window.upcast_ref();
    // Measured first, as a frame does: a widget that was told to resize and never measured
    // again stays marked, and marks from changes after it no longer reach the window.
    // A frame lays out again while its layout asks for another (a page that follows its end
    // down moves during layout); a widget that still waits for one draws nothing. Do the same.
    let mut node = None;
    for round in 1..=4 {
        let _ = window.measure(gtk::Orientation::Horizontal, -1);
        let _ = window.measure(gtk::Orientation::Vertical, window.width());
        window.allocate(window.width(), window.height(), -1, None);
        let paintable = gtk::WidgetPaintable::new(Some(w));
        let snap = gtk::Snapshot::new();
        paintable.snapshot(&snap, width as f64, height as f64);
        node = snap.to_node();
        if node.is_some() {
            if round > 1 {
                println!("layout: {name} needed {round} rounds");
            }
            break;
        }
    }
    let Some(node) = node else {
        eprintln!("shot {name}: nothing drawn; {}", undrawn(window));
        return false;
    };
    let Some(renderer) = app.window.renderer() else {
        eprintln!("shot {name}: no renderer");
        return false;
    };
    let path = format!("{dir}/{name}.png");
    match renderer.render_texture(&node, None).save_to_png(&path) {
        Ok(()) => {
            println!("shot: {path}");
            true
        }
        Err(e) => {
            eprintln!("shot {name}: {e}");
            false
        }
    }
}

async fn pause(ms: u64) {
    glib::timeout_future(Duration::from_millis(ms)).await;
}

/// Waits until the window has drawn `n` more frames (headless, frames come slowly), at most 6 s.
async fn frames(app: &App, n: u32) {
    let seen = Rc::new(Cell::new(0u32));
    let counter = seen.clone();
    app.window.add_tick_callback(move |_, _| {
        counter.set(counter.get() + 1);
        if counter.get() > n { glib::ControlFlow::Break } else { glib::ControlFlow::Continue }
    });
    for _ in 0..200 {
        if seen.get() > n {
            return;
        }
        pause(30).await;
    }
}

async fn shot(app: &App, dir: &str, name: &str) {
    // Two frames: one lays out what just changed, the next has it on screen.
    frames(app, 2).await;
    // The picture is what the display painted: taken right after a real frame's own layout
    // and paint. Laying the window out by hand between frames (below) cannot draw a line of
    // text that changed since the last frame, which is every moment of a streaming answer.
    if let Some(clock) = app.window.frame_clock() {
        let done = Rc::new(Cell::new(None::<bool>));
        let (d, window, path) = (done.clone(), app.window.clone(), format!("{dir}/{name}.png"));
        let id = clock.connect_after_paint(move |_| {
            if d.get().is_some() {
                return;
            }
            let w: &gtk::Widget = window.upcast_ref();
            let snap = gtk::Snapshot::new();
            gtk::WidgetPaintable::new(Some(w)).snapshot(&snap, w.width() as f64, w.height() as f64);
            let saved = match (snap.to_node(), window.renderer()) {
                (Some(node), Some(renderer)) => renderer.render_texture(&node, None).save_to_png(&path).is_ok(),
                _ => false,
            };
            d.set(Some(saved));
        });
        app.window.queue_draw();
        for _ in 0..150 {
            if done.get().is_some() {
                break;
            }
            pause(20).await;
        }
        clock.disconnect(id);
        if done.get() == Some(true) {
            println!("shot: {dir}/{name}.png");
            return;
        }
        println!("shot {name}: no painted frame to take ({:?}); laying out by hand", done.get());
    }
    for _ in 0..12 {
        if save(app, dir, name) {
            return;
        }
        app.window.queue_draw();
        pause(200).await;
    }
    fail(&format!("no picture for {name}"));
}

fn fail(what: &str) -> ! {
    eprintln!("check failed: {what}");
    std::process::exit(1);
}

/// Waits until `done` holds, up to 15 s.
async fn until(what: &str, done: impl Fn() -> bool) {
    for _ in 0..300 {
        if done() {
            println!("check ok: {what}");
            return;
        }
        pause(50).await;
    }
    fail(what);
}

fn last_answer(app: &App) -> Option<(String, Ending, bool)> {
    let view = app.shell.pane.current()?;
    view.items.iter().rev().find_map(|i| match &i.block {
        Block::Text { text, ending } => Some((text.clone(), *ending, i.live)),
        _ => None,
    })
}

/// Types into the box and presses Send, the way a person would.
fn say(app: &App, text: &str) {
    app.shell.pane.set_text(text);
    app.shell.pane.send();
}

/// True when the page shows its last line.
fn at_end(app: &App) -> bool {
    let a = app.shell.pane.scroll_position();
    a.0 + a.1 >= a.2 - 2.0
}

fn idle(app: &App) -> bool {
    app.shell.pane.current().map(|v| !v.running && v.source == Source::Server && v.outbox.is_empty() && v.approvals.is_empty()).unwrap_or(false)
}

/// Finds the first button with this label under `root` and clicks it.
/// True when a button with this label can be pressed.
/// Which widgets draw nothing, from the window down: a widget that waits for a layout draws
/// nothing and neither does anything above it, so the last name is where the wait began.
fn undrawn(from: &gtk::Widget) -> String {
    let draws = |w: &gtk::Widget| {
        let snap = gtk::Snapshot::new();
        gtk::WidgetPaintable::new(Some(w)).snapshot(&snap, w.width().max(1) as f64, w.height().max(1) as f64);
        snap.to_node().is_some()
    };
    let mut chain = Vec::new();
    let mut at = from.clone();
    loop {
        chain.push(format!("{}{}", at.type_().name(), at.css_classes().iter().map(|c| format!(".{c}")).collect::<String>()));
        let mut next = None;
        let mut child = at.first_child();
        let mut drawn = 0;
        while let Some(c) = child {
            if c.is_mapped() && c.width() > 0 && c.height() > 0 {
                if draws(&c) {
                    drawn += 1;
                } else if next.is_none() {
                    next = Some(c.clone());
                }
            }
            child = c.next_sibling();
        }
        chain.push(format!("({drawn} children draw)"));
        match next {
            Some(n) => at = n,
            None => break,
        }
    }
    chain.join(" > ")
}

/// Counts the frames the display paints from now on, and how many of them had nothing to
/// draw. Looked at right after each real frame's own layout and paint.
fn frame_probe(app: &App) -> Rc<std::cell::Cell<(u32, u32)>> {
    let count = Rc::new(std::cell::Cell::new((0, 0)));
    let Some(clock) = app.window.frame_clock() else { return count };
    let (c, window) = (count.clone(), app.window.clone());
    clock.connect_after_paint(move |_| {
        let w: &gtk::Widget = window.upcast_ref();
        let paintable = gtk::WidgetPaintable::new(Some(w));
        let snap = gtk::Snapshot::new();
        paintable.snapshot(&snap, w.width() as f64, w.height() as f64);
        let (painted, empty) = c.get();
        c.set((painted + 1, empty + u32::from(snap.to_node().is_none())));
    });
    count
}

/// The first widget under `root` that `want` picks.
fn find(root: &gtk::Widget, want: &dyn Fn(&gtk::Widget) -> bool) -> Option<gtk::Widget> {
    if want(root) {
        return Some(root.clone());
    }
    let mut child = root.first_child();
    while let Some(c) = child {
        if let Some(found) = find(&c, want) {
            return Some(found);
        }
        child = c.next_sibling();
    }
    None
}

/// The text of the first label with this style class.
fn text_of(root: &gtk::Widget, class: &str) -> Option<String> {
    find(root, &|w| w.has_css_class(class) && w.is::<gtk::Label>()).and_then(|w| w.downcast::<gtk::Label>().ok()).map(|l| l.text().to_string())
}

/// True when a button with this label is there, pressable or not.
fn exists(root: &gtk::Widget, label: &str) -> bool {
    find(root, &|w| w.downcast_ref::<gtk::Button>().is_some_and(|b| b.label().as_deref() == Some(label))).is_some()
}

fn pressable(root: &gtk::Widget, label: &str) -> bool {
    if let Some(b) = root.downcast_ref::<gtk::Button>() {
        if b.label().as_deref() == Some(label) && b.is_sensitive() {
            return true;
        }
    }
    let mut child = root.first_child();
    while let Some(c) = child {
        if pressable(&c, label) {
            return true;
        }
        child = c.next_sibling();
    }
    false
}

fn click(root: &gtk::Widget, label: &str) -> bool {
    if let Some(b) = root.downcast_ref::<gtk::Button>() {
        if b.label().as_deref() == Some(label) && b.is_sensitive() {
            b.emit_clicked();
            return true;
        }
    }
    let mut child = root.first_child();
    while let Some(c) = child {
        if click(&c, label) {
            return true;
        }
        child = c.next_sibling();
    }
    false
}

async fn walk(app: Rc<App>, dir: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    let _ = std::fs::create_dir_all(&dir);
    let wide = app.window.default_width() >= 720;

    // First connection, empty, then a wrong token.
    shot(&app, &dir, "01-connect").await;
    app.connect.fill(&server, "not-the-token");
    app.connect_with(server.clone(), "not-the-token".to_owned()).await;
    until("a wrong token stays on the connect screen", || app.session.borrow().is_none()).await;
    shot(&app, &dir, "02-connect-refused").await;

    // A system without a keyring: it says why and offers this session only; that connects.
    app.no_keyring.set(true);
    app.connect.fill(&server, &token);
    app.connect_with(server.clone(), token.clone()).await;
    until("without a keyring it offers this session only", || app.connect.offering_session_only() && app.session.borrow().is_none()).await;
    shot(&app, &dir, "02c-no-keyring").await;
    if !click(app.window.upcast_ref(), "Connect for this session") {
        fail("no button to connect for this session");
    }
    until("this session only connects", || app.session.borrow().is_some()).await;
    app.no_keyring.set(false);
    app.disconnect();

    // The right one: the list, and the newest chat opens.
    app.connect.fill(&server, &token);
    app.connect_with(server.clone(), token.clone()).await;
    until("the chat list arrives", || app.session.borrow().as_ref().map(|s| s.chats.len() >= 3).unwrap_or(false)).await;
    until("the list is in day sections", || app.shell.heading_count() >= 3).await;
    until("the newest chat opens from the server", || idle(&app)).await;
    until("its words are on the page", || last_answer(&app).is_some()).await;
    shot(&app, &dir, "03-chat").await;

    // The model and effort: the pills say what the chat runs on, one popover changes both.
    let labels = || app.shell.pane.picker_labels();
    until("the pills name the model and effort", || labels() == ("Ember Large".to_owned(), "Medium".to_owned())).await;
    until("the models of this profile are listed", || app.shell.pane.listed_models() == 5).await;
    app.shell.pane.open_picker();
    shot(&app, &dir, "04-models").await;
    if let Some(popover) = app.shell.pane.picker_widget() {
        pause(400).await;
        if !save_widget(&app, &popover, &dir, "04-models-popover") {
            fail("no picture of the model popover");
        }
    }
    app.shell.pane.search_models("small");
    until("typing narrows the models", || app.shell.pane.listed_models() == 1).await;
    app.shell.pane.search_models("");
    if app.shell.pane.pick_listed("spark-pro") {
        fail("a model this profile cannot use must not be pickable");
    }
    if !click(app.window.upcast_ref(), "High") {
        fail("no High effort chip");
    }
    until("the effort pill follows", || labels().1 == "High").await;
    app.shell.pane.pick_listed("ember-small");
    until("a model that does not think hides effort", || labels() == ("Ember Small".to_owned(), String::new())).await;
    app.shell.pane.pick_listed("ember-large");
    until("back on the first model", || labels().0 == "Ember Large" && !labels().1.is_empty()).await;
    until("the server agrees", || app.shell.pane.current().and_then(|v| v.model.clone()).is_some_and(|m| m.id == "ember-large")).await;

    // Another profile: its own chats, and back.
    let open_before = app.session.borrow().as_ref().and_then(|s| s.open_id.clone());
    app.switch_profile("work");
    until("the other profile shows its own chats", || {
        app.shell.profile_name() == "Work" && app.session.borrow().as_ref().is_some_and(|s| s.chats.len() == 1 && s.chats[0].profile == "work" && s.open_id.is_some())
    })
    .await;
    until("its chat opens", || idle(&app) && last_answer(&app).is_some()).await;
    shot(&app, &dir, "04b-profile").await;
    app.switch_profile("personal");
    until("back in the first profile", || {
        app.shell.profile_name() == "Personal" && app.session.borrow().as_ref().is_some_and(|s| s.chats.len() >= 3 && s.open_id == open_before)
    })
    .await;
    until("its newest chat is open again", || idle(&app) && last_answer(&app).is_some()).await;

    // A new chat; an answer with a table and code streams in.
    app.new_chat();
    until("a new chat opens", || app.shell.pane.current().map(|v| v.items.is_empty() && v.source == Source::Server).unwrap_or(false)).await;
    say(&app, "Show me a table of lenses");
    until("the answer is streaming", || last_answer(&app).map(|(t, _, live)| live && t.len() > 20).unwrap_or(false)).await;
    until("the answer finishes", || idle(&app) && last_answer(&app).map(|(_, e, _)| e == Ending::End).unwrap_or(false)).await;
    shot(&app, &dir, "05-answer").await;
    say(&app, "Now some code");
    until("the code answer finishes", || idle(&app) && last_answer(&app).map(|(t, e, _)| e == Ending::End && t.contains("```")).unwrap_or(false)).await;
    shot(&app, &dir, "05b-code").await;

    // A draft belongs to its chat. A model on another engine moves the chat to a new session:
    // what is typed stays, and the chat goes on there.
    let here = app.session.borrow().as_ref().and_then(|s| s.open_id.clone()).unwrap_or_default();
    let session_before = app.session.borrow().as_ref().and_then(|s| s.open_session.clone());
    app.shell.pane.set_text("half a thought");
    if !app.shell.pane.pick_listed("kindle-code") {
        fail("no model on the other engine in the list");
    }
    until("the chat moves to a new session and keeps what is typed", || {
        let moved = app.session.borrow().as_ref().is_some_and(|s| s.open_id.as_deref() == Some(here.as_str()) && s.open_session.is_some() && s.open_session != session_before);
        moved && labels().0 == "Kindle Code" && app.shell.pane.text() == "half a thought" && app.shell.pane.current().is_some_and(|v| v.source == Source::Server && v.items.len() >= 4)
    })
    .await;
    app.open_chat("chat-lens", true);
    until("another chat has its own empty box", || app.shell.pane.text().is_empty() && app.shell.pane.draft_of(&here) == Some(("half a thought".to_owned(), 0)) && idle(&app) && last_answer(&app).is_some()).await;
    app.open_chat(&here, true);
    until("coming back brings the draft back", || app.shell.pane.text() == "half a thought" && app.shell.pane.draft_of(&here).is_none() && app.shell.pane.current().is_some_and(|v| v.source == Source::Server)).await;
    app.shell.pane.set_text("");
    say(&app, "Still here after the move?");
    until("the moved chat answers", || idle(&app) && last_answer(&app).map(|(t, e, _)| e == Ending::End && t.contains("Still here")).unwrap_or(false)).await;

    // Stop: a long answer is cut short and says so.
    let probe = frame_probe(&app);
    say(&app, "A long one please");
    until("the long answer is streaming", || last_answer(&app).map(|(t, _, live)| live && t.len() > 40).unwrap_or(false)).await;
    until("Stop is offered while it runs", || app.shell.pane.is_running()).await;
    shot(&app, &dir, "06-streaming").await;
    pause(1500).await;
    // What a person would see: every frame the display really painted while the answer came.
    let (painted, empty) = probe.get();
    println!("frames: {painted} painted while streaming, {empty} of them empty");
    if painted == 0 || empty > 0 {
        fail("the window was painted empty while an answer streamed");
    }
    app.shell.pane.stop();
    until("Stop ends the run", || idle(&app) && last_answer(&app).map(|(_, e, _)| e == Ending::Stopped).unwrap_or(false)).await;
    shot(&app, &dir, "06b-stopped").await;

    // A step that asks first.
    say(&app, "delete the old draft");
    until("the question is on the page", || app.shell.pane.current().map(|v| v.approvals.len() == 1).unwrap_or(false)).await;
    frames(&app, 2).await;
    until("the page followed down to the question", || at_end(&app)).await;
    shot(&app, &dir, "07-approval").await;
    // The title is a headline; the command is its own monospace text, and never the title.
    let root: &gtk::Widget = app.window.upcast_ref();
    if text_of(root, "approval-text").as_deref() != Some("rm notes/old-draft.txt") || text_of(root, "approval-title").as_deref() != Some("Run a command") {
        fail("the approval does not show the headline and the exact command apart");
    }
    println!("check ok: headline and exact command are apart");
    // The pretend server fails the first answer: the buttons come back and the second counts.
    until("the buttons wake after a moment", || pressable(app.window.upcast_ref(), "Allow")).await;
    if !click(app.window.upcast_ref(), "Allow") {
        fail("no Allow button to press");
    }
    if pressable(app.window.upcast_ref(), "Allow") {
        fail("the buttons stayed awake after an answer");
    }
    until("a failed answer wakes the buttons and says so", || {
        pressable(app.window.upcast_ref(), "Allow") && app.shell.pane.current().is_some_and(|v| v.answers_failed == 1 && v.approvals.len() == 1)
    })
    .await;
    // Esc: from the list it does nothing to the run; the search closes first.
    app.shell.focus_list();
    if wide && app.escape() != super::Esc::Leave {
        fail("Esc from the list would do something");
    }
    app.toggle_search();
    if app.escape() != super::Esc::EndSearch {
        fail("Esc does not close the search first");
    }
    app.end_search();
    app.shell.close_drawer();
    app.shell.pane.focus();
    if !click(app.window.upcast_ref(), "Allow") {
        fail("no Allow button to press the second time");
    }
    until("Allow lets the run finish", || idle(&app)).await;

    // A long command: its own scroll area, and no Allow until its end has been on screen.
    say(&app, "delete everything old");
    until("the long question is on the page", || app.shell.pane.current().map(|v| v.approvals.len() == 1).unwrap_or(false)).await;
    let root: &gtk::Widget = app.window.upcast_ref();
    if pressable(root, "Deny") || pressable(root, "Allow") {
        fail("a new question takes presses at once");
    }
    println!("check ok: a new question takes no presses at first");
    until("Deny wakes after a moment", || pressable(root, "Deny")).await;
    pause(300).await;
    if !exists(root, "Allow") || pressable(root, "Allow") || text_of(root, "approval-hold").as_deref() != Some("Scroll to the end to allow") {
        fail("Allow is offered before the end of the text was on screen");
    }
    println!("check ok: Allow waits for the end of a long text");
    shot(&app, &dir, "07b-approval-long").await;
    let Some(area) = find(root, &|w| w.has_css_class("approval-box")).and_then(|w| w.downcast::<gtk::ScrolledWindow>().ok()) else { fail("no scroll area for the text") };
    let adj = area.vadjustment();
    adj.set_value(adj.upper() - adj.page_size());
    until("Allow wakes at the end of the text", || pressable(root, "Allow")).await;
    click(root, "Deny");
    until("Deny lets the run finish", || idle(&app)).await;

    // Text the server cut: no Allow at all, and it says why.
    say(&app, "delete the cut one");
    until("the cut question is on the page", || app.shell.pane.current().map(|v| v.approvals.len() == 1).unwrap_or(false)).await;
    until("Deny wakes after a moment", || pressable(root, "Deny")).await;
    if exists(root, "Allow") || text_of(root, "approval-hold").as_deref() != Some("Only part of 12,000 characters is shown, so it can\u{2019}t be allowed") {
        fail("text that is not whole can be allowed");
    }
    println!("check ok: no Allow for text that is not whole");
    shot(&app, &dir, "07c-approval-cut").await;
    click(root, "Deny");
    until("Deny lets the run finish", || idle(&app)).await;

    // An older server, 2,000 characters: the same.
    say(&app, "delete the older one");
    until("the older question is on the page", || app.shell.pane.current().map(|v| v.approvals.len() == 1).unwrap_or(false)).await;
    until("Deny wakes after a moment", || pressable(root, "Deny")).await;
    if exists(root, "Allow") || text_of(root, "approval-hold").as_deref() != Some("Only part is shown, so it can\u{2019}t be allowed") {
        fail("long text from an older server can be allowed");
    }
    println!("check ok: no Allow for long text from an older server");
    click(root, "Deny");
    until("Deny lets the run finish", || idle(&app)).await;

    // Characters that hide or reorder text are written out.
    say(&app, "delete the odd one");
    until("the odd question is on the page", || app.shell.pane.current().map(|v| v.approvals.len() == 1).unwrap_or(false)).await;
    until("Deny wakes after a moment", || pressable(root, "Deny")).await;
    if text_of(root, "approval-text").as_deref() != Some("echo done\u{27e8}U+202E\u{27e9} ;rm -r notes\u{27e8}U+000D\u{27e9}ls\u{27e8}U+200B\u{27e9} notes") {
        fail("hidden characters are not written out");
    }
    println!("check ok: hidden characters are written out");
    shot(&app, &dir, "07d-approval-odd").await;
    click(root, "Deny");
    until("Deny lets the run finish", || idle(&app)).await;
    until("the work stays above the answer that followed it", || {
        let view = app.shell.pane.current();
        let items = view.as_ref().map(|v| v.items.as_slice()).unwrap_or(&[]);
        let n = items.len();
        n >= 2 && matches!(items[n - 2].block, Block::Step(_)) && matches!(items[n - 1].block, Block::Text { .. })
    }).await;
    shot(&app, &dir, "08-approved").await;

    // A refused message comes back into the box, above what was typed since.
    say(&app, "refuse this message");
    app.shell.pane.set_text("typed since");
    until("the refused message is back in the box above the newer words", || app.shell.pane.text() == "refuse this message\ntyped since").await;
    until("and nothing of it stays on the page", || app.shell.pane.current().map(|v| v.outbox.is_empty() && v.notice.is_some()).unwrap_or(false)).await;
    shot(&app, &dir, "09-returned").await;

    // The connection goes while a message is on its way: it waits in the chat, a second one
    // behind it, one is canceled, the other goes out by itself when the server is back.
    app.shell.pane.set_text("");
    let waiting = || app.shell.pane.current().map(|v| v.outbox.iter().filter(|o| o.state == OutState::Offline).count()).unwrap_or(0);
    say(&app, "drop the line now");
    until("a message caught by the drop waits in the chat", || waiting() == 1).await;
    say(&app, "and this one goes later");
    until("a second one waits behind it", || waiting() == 2).await;
    until("the footer says the connection is gone", || !app.shell.state_text().contains("Connected")).await;
    shot(&app, &dir, "09b-waiting").await;
    if !click(app.window.upcast_ref(), "Cancel") {
        fail("no Cancel on a waiting message");
    }
    until("a canceled one leaves the chat and its words return to the box", || waiting() == 1 && app.shell.pane.text() == "drop the line now").await;
    app.shell.pane.set_text("");
    until("the other goes out by itself when the server is back", || {
        idle(&app) && app.shell.pane.current().is_some_and(|v| v.items.iter().any(|i| matches!(&i.block, Block::User { text, .. } if text == "and this one goes later")))
    })
    .await;
    shot(&app, &dir, "09c-caught-up").await;

    // A picture: a large one is shrunk, shown above the text, sent, and drawn in the bubble.
    app.shell.pane.add_picture_bytes(Ok(super::picture::sample_png(3000, 1500)));
    app.shell.pane.add_picture_bytes(Err("Only pictures can be attached".to_owned()));
    until("a picked picture waits above the text", || app.shell.pane.pending_pictures() == 1).await;
    app.shell.pane.set_text("What is this?");
    shot(&app, &dir, "09d-picture-picked").await;
    app.shell.pane.send();
    until("the picture went with the message, shrunk to the phone's size", || {
        idle(&app)
            && app.shell.pane.pending_pictures() == 0
            && app.shell.pane.current().is_some_and(|v| {
                v.items.iter().any(|i| matches!(&i.block, Block::User { text, images } if text == "What is this?" && images.len() == 1 && super::picture::size(&images[0]) == Some(hearth_core::pictures::target(3000, 1500))))
            })
    })
    .await;
    until("the server saw it", || last_answer(&app).is_some_and(|(t, _, _)| t.contains("[1 picture]"))).await;
    shot(&app, &dir, "09e-picture-sent").await;

    // Search: Ctrl+K, words typed, the title and the messages that match; Enter opens the first.
    app.toggle_search();
    app.shell.search.set_text("lens");
    until("search finds the title and messages", || app.shell.result_count() >= 2 && app.shell.first_result().as_deref() == Some("chat-lens")).await;
    shot(&app, &dir, "09f-search").await;
    app.shell.search.set_text("no such words anywhere");
    until("nothing found says so", || app.shell.result_count() == 0).await;
    app.shell.search.set_text("lens");
    until("the results come back", || app.shell.result_count() >= 2).await;
    app.shell.search.emit_activate();
    until("Enter opens the first match and the chats return", || {
        !app.shell.searching() && app.shell.heading_count() >= 3 && app.session.borrow().as_ref().is_some_and(|s| s.open_id.as_deref() == Some("chat-lens"))
    })
    .await;
    until("that chat is on the page", || idle(&app) && last_answer(&app).is_some()).await;

    // Settings: theme and accent change the app at once; Update is the last section.
    let theme = app.settings_theme();
    app.open_settings();
    until("Settings shows the theme, Gold and the server", || app.settings_open() && app.settings.shown() == (theme.clone(), "Gold".to_owned()) && app.settings.server_text().starts_with("http://127.0.0.1")).await;
    shot(&app, &dir, "10-settings").await;
    app.set_accent("Teal");
    app.set_theme(if theme == "light" { "dark" } else { "light" });
    until("another accent and theme are marked", || app.settings.shown().1 == "Teal" && app.settings.shown().0 != theme).await;
    shot(&app, &dir, "10b-settings-teal").await;
    app.set_accent("Gold");
    app.set_theme(&theme);
    app.close_settings();
    until("back on the chats, as before", || !app.settings_open() && app.settings.shown() == (theme.clone(), "Gold".to_owned())).await;

    // The list: in a narrow window it is a drawer.
    if !wide {
        app.shell.root.set_show_sidebar(true);
        pause(500).await;
        shot(&app, &dir, "10-drawer").await;
    }
    println!("walk done");
    app.end_session();
    std::process::exit(0);
}

/// Starts the walk when `HEARTH_SHOTS` is set. True when it did.
/// `HEARTH_BENCH=1`: opens the long chat of the pretend server (`HEARTH_FAKE_LONG`), lets a
/// long answer stream in, and prints how long the page took. Numbers, no checks.
async fn bench(app: Rc<App>) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    app.connect_with(server, token).await;
    until("the chat list arrives", || app.session.borrow().as_ref().map(|s| s.chats.len() >= 3).unwrap_or(false)).await;
    until("the first chat opens", || idle(&app)).await;
    // The long chat is the newest and opened by itself: measure opening it from another one.
    app.open_chat("chat-lens", true);
    until("a short chat is open", || idle(&app) && app.shell.pane.current().is_some_and(|v| v.items.len() < 10 && !v.items.is_empty())).await;
    frames(&app, 2).await;
    let ms = |d: Duration| d.as_secs_f64() * 1000.0;
    let stats = |app: &App| app.shell.pane.draw_stats.get();
    if let Some(rows) = std::env::var("HEARTH_BENCH_WINDOW").ok().and_then(|v| v.parse().ok()) {
        app.shell.pane.set_window(rows);
    }
    // Lays the window out and paints it into memory, now: what a frame costs, without waiting
    // for one (headless, frames are a second apart).
    let frame = |app: &App| {
        let began = std::time::Instant::now();
        let window: &gtk::Widget = app.window.upcast_ref();
        window.allocate(window.width(), window.height(), -1, None);
        let snap = gtk::Snapshot::new();
        gtk::WidgetPaintable::new(Some(window)).snapshot(&snap, window.width() as f64, window.height() as f64);
        let _ = snap.to_node();
        began.elapsed()
    };

    let before = stats(&app);
    let began = std::time::Instant::now();
    app.open_chat("chat-long", true);
    for _ in 0..6000 {
        if app.shell.pane.current().is_some_and(|v| v.source == Source::Server && v.items.len() >= 1000) {
            break;
        }
        pause(5).await;
    }
    let entries = app.shell.pane.current().map(|v| v.items.len()).unwrap_or(0);
    let first_frame = frame(&app);
    let opened = began.elapsed();
    let after = stats(&app);
    println!(
        "bench open: {entries} blocks, {} rows built, {:.0} ms from click to painted ({:.0} ms building rows, {:.0} ms for the first layout and paint)",
        app.shell.pane.row_counts().0,
        ms(opened),
        ms(after.1 - before.1),
        ms(first_frame)
    );
    frames(&app, 2).await;

    // Reaching the top brings earlier rows, and the view stays on the lines it was on.
    let (built, hidden) = app.shell.pane.row_counts();
    println!("bench rows: {built} built, {hidden} not yet");
    if hidden > 0 {
        let top_key = app.shell.pane.top_row_key();
        app.shell.pane.scroll_to(0.0);
        until("earlier rows come at the top", || app.shell.pane.row_counts().0 > built).await;
        frames(&app, 3).await;
        let (value, _, _) = app.shell.pane.scroll_position();
        if value < 200.0 {
            fail("the view jumped to the new top when earlier rows came");
        }
        if app.shell.pane.top_row_key() == top_key {
            fail("no earlier row was put on top");
        }
        let (a, _, c) = app.shell.pane.scroll_position();
        app.shell.pane.scroll_to(c);
        until("back at the end", || at_end(&app)).await;
        println!("bench earlier: {} built after reaching the top (view at {:.0} of {:.0})", app.shell.pane.row_counts().0, a, c);
    }

    let before = stats(&app);
    let began = std::time::Instant::now();
    say(&app, "Write me an essay");
    let mut longest_stall = Duration::ZERO;
    let mut last = std::time::Instant::now();
    for _ in 0..60000 {
        // A pause of 5 ms that comes back late means the window was busy that long.
        longest_stall = longest_stall.max(last.elapsed());
        last = std::time::Instant::now();
        if began.elapsed() > Duration::from_millis(500) && idle(&app) && last_answer(&app).is_some_and(|(t, e, _)| e == Ending::End && t.contains("Part 60")) {
            break;
        }
        pause(5).await;
    }
    let streamed = began.elapsed();
    let last_frame = frame(&app);
    println!("bench frame: {:.0} ms to lay out and paint the finished answer", ms(last_frame));
    frames(&app, 2).await;
    let after = stats(&app);
    let n = after.0 - before.0;
    println!(
        "bench stream: {:.0} ms for the answer, {} draws taking {:.0} ms ({:.2} ms each, longest {:.0} ms), longest stall {:.0} ms",
        ms(streamed),
        n,
        ms(after.1 - before.1),
        ms(after.1 - before.1) / n.max(1) as f64,
        ms(after.2),
        ms(longest_stall)
    );
    std::process::exit(0);
}

pub fn start(app: &Rc<App>) -> bool {
    if std::env::var("HEARTH_BENCH").is_ok_and(|v| !v.is_empty()) {
        let app = app.clone();
        glib::spawn_future_local(async move {
            pause(600).await;
            bench(app).await;
        });
        return true;
    }
    let Ok(dir) = std::env::var("HEARTH_SHOTS") else { return false };
    if dir.is_empty() {
        return false;
    }
    let app = app.clone();
    glib::spawn_future_local(async move {
        pause(600).await;
        walk(app, dir).await;
    });
    true
}
