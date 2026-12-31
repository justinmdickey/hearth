//! Dev only: `HEARTH_SHOTS=<dir>` walks the app against the pretend server
//! (`HEARTH_DEV_SERVER`, `HEARTH_DEV_TOKEN`), saves a PNG of every step and checks a few
//! things on the way. `HEARTH_WINDOW=WxH` sets the window size. It runs headless (Weston) on
//! the build box and in CI; the pictures are what gets looked at before a change ships.
//!
//! Exit code 0 means every check held; 1 means one did not (the line says which).

mod acts;
mod again;
mod aloud;
mod attach;
mod auto;
mod brain;
mod chat_cards;
mod chat_menu;
mod chosen;
mod commands;
mod connectors;
mod controls;
mod day;
mod dictate;
mod edges;
mod files;
#[path = "devshot/find.rs"]
mod find_walk;
mod first;
mod handoff;
mod inbox;
mod latest;
mod layouts;
mod links;
mod listed;
mod live;
mod long;
mod making;
mod mend;
mod new_chat;
mod own;
mod page;
mod pages;
mod pick;
mod pieces;
mod profiles;
mod project_cards;
mod questions;
mod queue;
mod reminders;
mod rich;
mod side;
mod sizes;
mod stream;
mod switches;
mod tab;
mod usage;

use std::cell::Cell;
use std::rc::Rc;
use std::time::Duration;

use adw::prelude::*;
use gtk::glib;

use hearth_core::chat::{OutState, Source};
use hearth_core::transcript::{Block, Ending};
use hearth_core::update::{this_version, version_text};

use super::App;

/// `HEARTH_WINDOW=420x760`.
pub fn forced_size() -> Option<(i32, i32)> {
    let v = std::env::var("HEARTH_WINDOW").ok()?;
    let (w, h) = v.split_once('x')?;
    Some((w.parse().ok()?, h.parse().ok()?))
}

/// True in the walk and the measuring run: nothing may reach a real desktop then.
pub fn headless() -> bool {
    ["HEARTH_SHOTS", "HEARTH_BENCH"].iter().any(|k| std::env::var(k).is_ok_and(|v| !v.is_empty()))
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
        if counter.get() > n {
            glib::ControlFlow::Break
        } else {
            glib::ControlFlow::Continue
        }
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
        let began = std::time::Instant::now();
        let id = clock.connect_after_paint(move |_| {
            if d.get().is_some() {
                return;
            }
            let w: &gtk::Widget = window.upcast_ref();
            let snap = gtk::Snapshot::new();
            gtk::WidgetPaintable::new(Some(w)).snapshot(&snap, w.width() as f64, w.height() as f64);
            let saved = match (snap.to_node(), window.renderer()) {
                (Some(node), Some(renderer)) => {
                    let picture = renderer.render_texture(&node, None);
                    if let Some(alike) = chosen::check(w, &picture) {
                        // Buttons fade in when they are new: look again until that is over.
                        if began.elapsed() < std::time::Duration::from_millis(600) {
                            return window.queue_draw();
                        }
                        let _ = picture.save_to_png(&path);
                        fail(&alike);
                    }
                    picture.save_to_png(&path).is_ok()
                }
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
    app.shell.pane.current().map(|v| !v.running && v.source == Source::Server && v.outbox.is_empty() && v.approvals.is_empty()).unwrap_or(false) && !app.shell.pane.is_flowing()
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

/// True when a label under `root` that is on screen has these words in it.
fn has_text(root: &gtk::Widget, words: &str) -> bool {
    find(root, &|w| w.is_mapped() && w.downcast_ref::<gtk::Label>().is_some_and(|l| l.text().contains(words))).is_some()
}

/// Whether a button says exactly this, also when the words are inside it beside an icon.
fn says(b: &gtk::Button, words: &str) -> bool {
    b.label().as_deref() == Some(words) || b.child().is_some_and(|c| find(&c, &|w| w.downcast_ref::<gtk::Label>().is_some_and(|l| l.text() == words)).is_some())
}

/// True when a button with this label is there, pressable or not.
fn exists(root: &gtk::Widget, label: &str) -> bool {
    find(root, &|w| w.downcast_ref::<gtk::Button>().is_some_and(|b| says(b, label))).is_some()
}

/// The long text of a question was scrolled.
fn text_was_scrolled(root: &gtk::Widget) -> bool {
    let area = find(root, &|w| w.has_css_class("approval-box")).and_then(|w| w.downcast::<gtk::ScrolledWindow>().ok());
    area.is_some_and(|a| a.vadjustment().value() > 0.0)
}

fn pressable(root: &gtk::Widget, label: &str) -> bool {
    if let Some(b) = root.downcast_ref::<gtk::Button>() {
        if says(b, label) && b.is_sensitive() {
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
        if says(b, label) && b.is_sensitive() {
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
    until("the other profile shows its own chats", || app.shell.profile_name() == "Work" && app.session.borrow().as_ref().is_some_and(|s| s.chats.len() == 1 && s.chats[0].profile == "work" && s.open_id.is_some())).await;
    until("its chat opens", || idle(&app) && last_answer(&app).is_some()).await;
    shot(&app, &dir, "04b-profile").await;
    app.switch_profile("personal");
    until("back in the first profile", || app.shell.profile_name() == "Personal" && app.session.borrow().as_ref().is_some_and(|s| s.chats.len() >= 3 && s.open_id == open_before)).await;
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
    until("a failed answer wakes the buttons and says so", || pressable(app.window.upcast_ref(), "Allow") && app.shell.pane.current().is_some_and(|v| v.answers_failed == 1 && v.approvals.len() == 1)).await;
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

    // A long command: its own scroll area, which says how much is below. Allow works at once.
    say(&app, "delete everything old");
    until("the long question is on the page", || app.shell.pane.current().map(|v| v.approvals.len() == 1).unwrap_or(false)).await;
    let root: &gtk::Widget = app.window.upcast_ref();
    if pressable(root, "Deny") || pressable(root, "Allow") {
        fail("a new question takes presses at once");
    }
    println!("check ok: a new question takes no presses at first");
    until("Deny wakes after a moment", || pressable(root, "Deny")).await;
    let below = || text_of(root, "approval-more").filter(|_| find(root, &|w| w.has_css_class("approval-fade")).is_some_and(|f| f.is_visible())).and_then(|t| t.strip_suffix(" more lines")?.parse::<u32>().ok());
    let woke = std::time::Instant::now();
    while !pressable(root, "Allow") {
        if woke.elapsed().as_secs() >= 2 {
            fail("Allow still sleeps 2 s after Deny woke");
        }
        pause(20).await;
    }
    println!("Allow woke {} ms after Deny", woke.elapsed().as_millis());
    // Nothing moves the buttons away once they can be pressed.
    let row_at = || find(root, &|w| w.downcast_ref::<gtk::Button>().is_some_and(|b| says(b, "Allow"))).and_then(|b| b.compute_point(root, &gtk::graphene::Point::new(0.0, 0.0))).map(|p| p.y());
    frames(&app, 3).await;
    let lay = row_at();
    pause(600).await;
    if row_at() != lay || !pressable(root, "Allow") {
        fail(&format!("the buttons moved by themselves: {lay:?} to {:?}", row_at()));
    }
    println!("check ok: the buttons stay where they are");
    if text_was_scrolled(root) {
        fail("the long text was scrolled before Allow woke");
    }
    if !below().is_some_and(|n| (40..60).contains(&n)) {
        fail(&format!("a long text does not say how much is below: {:?}", text_of(root, "approval-more")));
    }
    println!("check ok: Allow works at once beside a long text, which says that it goes on");
    shot(&app, &dir, "07b-approval-long").await;
    let Some(area) = find(root, &|w| w.has_css_class("approval-box")).and_then(|w| w.downcast::<gtk::ScrolledWindow>().ok()) else { fail("no scroll area for the text") };
    let adj = area.vadjustment();
    adj.set_value(adj.upper() - adj.page_size());
    until("at its end nothing is below", || below().is_none() && !find(root, &|w| w.has_css_class("approval-more")).is_some_and(|w| w.is_visible())).await;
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
    })
    .await;
    shot(&app, &dir, "08-approved").await;

    // A refused message comes back into the box, above what was typed since.
    say(&app, "refuse this message");
    app.shell.pane.set_text("typed since");
    until("the refused message is back in the box above the newer words", || app.shell.pane.text() == "refuse this message\ntyped since").await;
    until("and nothing of it stays on the page", || app.shell.pane.current().map(|v| v.outbox.is_empty() && v.notice.is_some()).unwrap_or(false)).await;
    shot(&app, &dir, "09-returned").await;
    // The connection is ended (as by a token the server no longer takes) and made again: what
    // was in the box is still in it.
    let here = app.session.borrow().as_ref().and_then(|s| s.open_id.clone()).unwrap_or_default();
    app.end_session();
    app.show_connect(Some("The server did not accept the token"));
    app.connect.fill(&server, &token);
    app.connect_with(server.clone(), token.clone()).await;
    until("connected again", || idle(&app)).await;
    app.open_chat(&here, true);
    until("what was typed outlives the end of a connection", || app.shell.pane.text() == "refuse this message\ntyped since").await;
    until("that chat is on the page again", || idle(&app) && last_answer(&app).is_some()).await;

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
    until("the other goes out by itself when the server is back", || idle(&app) && app.shell.pane.current().is_some_and(|v| v.items.iter().any(|i| matches!(&i.block, Block::User { text, .. } if text == "and this one goes later")))).await;
    shot(&app, &dir, "09c-caught-up").await;

    // A picture: a large one is shrunk, shown above the text, sent, and drawn in the bubble.
    app.shell.pane.add_picture(|| Ok(super::picture::sample_png(3000, 1500)));
    app.shell.pane.add_picture(|| Err("Only pictures can be attached".to_owned()));
    until("a picked picture waits above the text", || app.shell.pane.pending_pictures() == 1).await;
    app.shell.pane.set_text("What is this?");
    shot(&app, &dir, "09d-picture-picked").await;
    app.shell.pane.send();
    until("the picture went with the message, shrunk to the phone's size", || {
        idle(&app)
            && app.shell.pane.pending_pictures() == 0
            && app.shell.pane.current().is_some_and(|v| {
                v.items.iter().any(|i| matches!(&i.block, Block::User { text, images, .. } if text == "What is this?" && images.len() == 1 && super::picture::size(&images[0]) == Some(hearth_core::pictures::target(3000, 1500))))
            })
    })
    .await;
    until("the server saw it", || last_answer(&app).is_some_and(|(t, _, _)| t.contains("[1 picture]"))).await;
    shot(&app, &dir, "09e-picture-sent").await;

    // Search: Ctrl+K, words typed, the title and the messages that match; Enter opens the first.
    app.toggle_search();
    app.shell.search.set_text("lens");
    until("search finds the title and messages", || app.shell.result_count() >= 2 && app.shell.first_result().is_some_and(|(chat, _)| chat == "chat-lens")).await;
    shot(&app, &dir, "09f-search").await;
    app.shell.search.set_text("no such words anywhere");
    until("nothing found says so", || app.shell.result_count() == 0).await;
    app.shell.search.set_text("lens");
    until("the results come back", || app.shell.result_count() >= 2).await;
    app.shell.search.emit_activate();
    until("Enter opens the first match and the chats return", || !app.shell.searching() && app.shell.heading_count() >= 3 && app.session.borrow().as_ref().is_some_and(|s| s.open_id.as_deref() == Some("chat-lens"))).await;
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

    projects_walk(&app, &dir).await;
    making::walk(&app, &dir).await;
    inbox::walk(&app, &dir).await;
    questions::walk(&app, &dir).await;
    reminders::walk(&app, &dir).await;
    files::walk(&app, &dir).await;
    brain::walk(&app, &dir).await;
    controls::walk(&app, &dir).await;
    new_chat::walk(&app, &dir).await;
    chat_menu::walk(&app, &dir).await;
    notes_walk(&app).await;
    switches::walk(&app, &dir).await;
    update_walk(&app, &dir).await;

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

/// Has the pretend server put out a release: it does so when it takes the message.
async fn release(app: &Rc<App>, words: &str, done: &str) {
    say(app, words);
    until("the pretend server is told", || !idle(app)).await;
    until(done, || idle(app)).await;
}

/// The Update section against the pretend release server. The install is a stand-in that
/// only writes down what it was handed: pkexec and pacman are never run here.
async fn update_walk(app: &Rc<App>, dir: &str) {
    let root: gtk::Widget = app.settings.root.clone().upcast();
    app.open_settings();
    until("Settings ends with Update, which has the version and nothing it cannot do", || {
        app.settings_open() && has_text(&root, &version_text(&this_version())) && pressable(&root, "Check for updates") && !has_text(&root, "Not in this build")
    })
    .await;
    click(&root, "Check for updates");
    until("no newer release: up to date", || app.settings.update_text() == "Up to date").await;
    app.close_settings();

    // The check nobody asked for: not again within six hours; then it finds the version, puts a
    // dot on the Settings button, and downloads nothing.
    release(app, "release 9.8.0 right", "a pretend release is out").await;
    app.quiet_check();
    pause(800).await;
    if app.shell.update_dot_shown() {
        fail("no quiet check within six hours of the last one");
    }
    app.age_update_check(hearth_core::update::RECHECK_AFTER_MS);
    app.quiet_check();
    until("a quiet check puts a dot on Settings", || app.shell.update_dot_shown()).await;
    if app.update_installed().is_some() {
        fail("a quiet check installs nothing");
    }
    // The picture is of a chat at rest (the run that made the pretend release may still be ending).
    pause(1500).await;
    until("the chat is at rest", || idle(app)).await;
    shot(app, dir, "17a-update-dot").await;
    app.open_settings();
    until("Settings offers what the quiet check found", || app.settings.update_text().starts_with("Version 9.8.0 is out") && pressable(&root, "Update to 9.8.0")).await;
    app.close_settings();

    // A release nobody signed is not offered, only said when asked for.
    release(app, "release 9.8.5 unsigned", "an unsigned release is out").await;
    app.open_settings();
    app.check_update();
    until("the newest signed version is offered, not the unsigned one", || pressable(&root, "Update to 9.8.0")).await;
    app.close_settings();

    // A release whose checksum file does not match its package.
    release(app, "release 9.9.0 wrong", "the pretend release is out").await;
    app.open_settings();
    app.check_update();
    until("the newer version is offered", || app.settings.update_text().starts_with("Version 9.9.0 is out") && pressable(&root, "Update to 9.9.0") && pressable(&root, "What changed")).await;
    // The page's least width, with the longest version text beside both buttons.
    println!("least width of settings with an update: {}", app.settings.root.measure(gtk::Orientation::Horizontal, -1).0);
    until("the page fits the narrowest window", || app.settings.root.measure(gtk::Orientation::Horizontal, -1).0 <= super::LEAST.0).await;
    shot(app, dir, "17-update-found").await;
    click(&root, "Update to 9.9.0");
    until("a download that does not match its sha256 is not installed", || app.settings.update_text() == "The download does not match its sha256, so it was deleted. Nothing was installed.").await;
    if app.update_installed().is_some() {
        fail("nothing reached the installer");
    }
    shot(app, dir, "17b-update-refused").await;
    app.close_settings();

    // One that matches.
    release(app, "release 9.9.1 right", "the second pretend release is out").await;
    app.open_settings();
    click(&root, "Check for updates");
    until("the newest version is offered", || pressable(&root, "Update to 9.9.1")).await;
    click(&root, "Update to 9.9.1");
    until("a checked download is handed to the installer", || app.settings.update_text() == "Installed 9.9.1. Restart Hearth to use it." && app.update_installed().is_some_and(|said| said.starts_with("hearth-9.9.1-1-x86_64.pkg.tar.zst ")))
        .await;
    shot(app, dir, "17c-update-installed").await;

    // A build without a key.
    app.set_update(super::update::UpState::NotSetUp);
    until("without a key it says so and leads to the releases", || app.settings.update_text().starts_with("Updates are not set up in this build") && pressable(&root, "Releases") && !pressable(&root, "Check for updates")).await;
    shot(app, dir, "17d-update-not-set-up").await;
    app.close_settings();
}

/// Notifications for questions. Nothing is handed to a desktop here: the walk reads what
/// would be shown and presses the buttons through the same actions the desktop calls.
async fn notes_walk(app: &Rc<App>) {
    use hearth_core::notify;
    let press = |action: &str, note: &notify::Note| {
        if let Some(application) = app.window.application() {
            application.activate_action(action, Some(&notify::target(note).to_variant()));
        }
    };
    let status = |session: &str| app.session.borrow().as_ref().and_then(|s| s.statuses.get(session).cloned()).unwrap_or_default();
    // A headless window is never in front: the walk says it is looked at.
    app.pretend_active.set(Some(true));
    let bike = app.session.borrow().as_ref().and_then(|s| s.chats.iter().find(|c| c.id == "chat-bike").map(|c| c.session_id.clone())).unwrap_or_default();

    // A finished answer. Looked at: nothing. Window not in front: said once, by its first
    // sentence. Inside the profile's quiet hours (10 PM to 7 AM in the pretend data): nothing.
    app.pretend_minute.set(Some(12 * 60));
    // Runs that ended on other pages before this step were said, rightly: start clean.
    app.clear_done_notes();
    // Only the chat on screen is judged here: runs started by earlier steps may end meanwhile
    // in other chats, and those are said, rightly.
    let done = || {
        let here = app.session.borrow().as_ref().and_then(|s| s.open_session.clone()).unwrap_or_default();
        app.notes_up().iter().filter(|(n, _)| n.session == here).map(|(n, _)| n.clone()).filter(|n| n.key.starts_with("done:")).collect::<Vec<_>>()
    };
    say(app, "hello there");
    until("an answer finishes in the chat on screen", || idle(app)).await;
    pause(600).await;
    if !done().is_empty() {
        fail("no finished notice for the chat being looked at");
    }
    app.pretend_active.set(Some(false));
    app.pretend_minute.set(Some(23 * 60));
    say(app, "hello again");
    until("an answer finishes during quiet hours", || idle(app)).await;
    pause(600).await;
    if !done().is_empty() {
        fail("no finished notice inside quiet hours");
    }
    println!("check ok: no finished notice while looking or inside quiet hours");
    app.pretend_minute.set(Some(12 * 60));
    say(app, "hello once more");
    until("a finished answer is said", || idle(app) && !done().is_empty()).await;
    until("a finished answer is said once, with its first sentence, and offers only Open", || {
        idle(app)
            && done().len() == 1
            && done()[0].title == "Hearth"
            && !done()[0].body.is_empty()
            && done()[0].body != "Finished"
            && !done()[0].allow
            && app.notes_up().iter().filter(|(n, _)| n.key.starts_with("done:")).all(|(_, deny)| !deny)
    })
    .await;
    println!("finished notice: {}", done()[0].body);
    let note = done()[0].clone();
    press("note-open", &note);
    until("opening it takes it down", || done().is_empty()).await;
    app.pretend_active.set(Some(true));

    // The chat on screen asks: its card is there, and no notification.
    say(app, "ask in chat-lens: ls -la notes");
    until("the chat on screen shows its question", || app.shell.pane.current().is_some_and(|v| v.approvals.len() == 1)).await;
    pause(600).await;
    if !app.notes_up().is_empty() {
        fail("no notification for the chat being looked at");
    }
    println!("check ok: no notification for the chat being looked at");
    // Its buttons sleep again whenever the page moves them.
    until("the question's buttons are awake", || pressable(app.shell.root.upcast_ref(), "Deny")).await;
    click(app.shell.root.upcast_ref(), "Deny");
    until("answered in the chat", || idle(app)).await;

    // Another chat asks with a whole one-line shell command: Open, Deny and Allow.
    say(app, "ask in chat-week: ls -la notes");
    until("a notification for the other chat, with the command itself", || app.notes_up().iter().any(|(n, deny)| n.chat == "chat-week" && n.allow && *deny && n.body == "ls -la notes" && n.title == "Hearth needs your OK")).await;
    until("this chat's run is over", || idle(app)).await;
    let note = app.notes_up()[0].0.clone();
    press("note-deny", &note);
    until("Deny on the notification answers it and takes it down", || app.notes_up().is_empty() && status(&note.session) == "idle").await;
    if app.session.borrow().as_ref().and_then(|s| s.open_id.clone()).as_deref() != Some("chat-lens") {
        fail("Deny leaves the window where it was");
    }

    // A chat of another profile asks to write a file: Open and Deny only, and Allow does nothing.
    say(app, "ask in chat-work to write notes.txt");
    until("a notification without Allow for what is not a shell command", || app.notes_up().iter().any(|(n, deny)| n.chat == "chat-work" && n.profile == "work" && !n.allow && *deny && n.body == "write a file")).await;
    until("this chat's run is over", || idle(app)).await;
    let note = app.notes_up()[0].0.clone();
    press("note-allow", &note);
    pause(700).await;
    if app.notes_up().len() != 1 || status(&note.session) != "needs_input" {
        fail("Allow is refused for a notification that did not offer it");
    }
    println!("check ok: Allow is refused for a notification that did not offer it");
    // A press with a made-up question changes nothing either.
    let mut forged = note.clone();
    forged.approval = "something-else".to_owned();
    press("note-deny", &forged);
    pause(400).await;
    if app.notes_up().len() != 1 {
        fail("a press that does not match the notification is ignored");
    }
    press("note-open", &note);
    until("Open switches profile and opens that chat on its question", || {
        app.session.borrow().as_ref().is_some_and(|s| s.profile == "work" && s.open_id.as_deref() == Some("chat-work") && s.view == super::View::Chat) && app.shell.pane.current().is_some_and(|v| v.approvals.len() == 1)
    })
    .await;
    until("its buttons wake", || pressable(app.shell.root.upcast_ref(), "Deny")).await;
    click(app.shell.root.upcast_ref(), "Deny");
    until("answered there, and the notification is down", || idle(app) && app.notes_up().is_empty()).await;
    // A notification of the other profile is clicked while this profile's list is on its way:
    // that older answer must not use up the wish, and the chat asked for opens, not the newest.
    app.request_refresh(app.generation.get());
    pause(1).await;
    app.go_to_chat("personal", "chat-bike", &bike);
    until("back in the first profile", || app.session.borrow().as_ref().is_some_and(|s| s.profile == "personal" && s.open_id.is_some()) && idle(app)).await;
    if app.session.borrow().as_ref().and_then(|s| s.open_id.clone()).as_deref() != Some("chat-bike") {
        fail("a clicked notification opened another chat than its own");
    }
    println!("check ok: a clicked notification opens its own chat, whatever answer comes first");
}

/// Projects: the side list, a project's page, changes and a diff, checks, and Ship with its
/// refusals. In the wide run a project's work sits beside its chat.
async fn projects_walk(app: &Rc<App>, dir: &str) {
    use super::shell::Row;
    use super::View;
    let root: gtk::Widget = app.window.clone().upcast();
    let state_of = |id: &str| app.session.borrow().as_ref().and_then(|s| s.projects.by_id(id).map(|p| p.state));
    until("the server's projects are listed", || app.session.borrow().as_ref().is_some_and(|s| s.features.projects && s.projects.list.len() == 8)).await;
    let rows = app.shell.rows();
    let listed = rows.iter().filter(|r| matches!(r, Row::Project(_))).count();
    if listed != 5 || !rows.contains(&Row::AllProjects) || !rows.contains(&Row::NewProject) {
        fail("the side list shows five projects, All projects and New project");
    }
    if rows.contains(&Row::Chat("chat-shopping".to_owned())) || !rows.contains(&Row::Chat("chat-lens".to_owned())) {
        fail("a project's chats are under their project, other chats in the list");
    }
    println!("check ok: five projects in the side list, their chats not among the plain ones");
    // The width that counts is the one inside: the window's at the size of the interface.
    let roomy = app.shell.roomy.get();
    if roomy != (f64::from(app.window.width()) / super::scale::drawn() >= f64::from(super::ROOMY)) {
        fail("a project's work is beside its chat from 920 wide, and only then");
    }
    println!("window: {} wide, work beside the chat: {roomy}", app.window.width());

    // A project's page.
    app.open_project("proj-recipes");
    let page = &app.shell.project_page;
    let page_root: gtk::Widget = page.root.clone().upcast();
    // The tab is called Ship too: the button is looked for where the tab's page is.
    let ship_root: gtk::Widget = page.work.ship_box.clone().upcast();
    until("the project page has its chats and changes", || has_text(&page_root, "Cups to grams") && text_of(&page_root, "changes-total").as_deref() == Some("5 files changed · +50 \u{2212}14") && has_text(&page_root, "Ready to ship")).await;
    if app.shell.rows().iter().filter(|r| matches!(r, Row::Chat(_))).count() == 0 {
        fail("the chats stay in the side list while a project is open");
    }
    shot(app, dir, "11-project").await;
    let columns = page.columns();
    let same_columns = |when: &str| {
        if page.columns() != columns {
            fail(&format!("the columns stay where they are {when}: {:?} became {:?}", columns, page.columns()));
        }
        println!("check ok: the columns stay where they are {when}");
    };
    page.work.open_diff("src/list.rs", "+9 \u{2212}2");
    until("a file's diff shows places, gaps and both sides", || {
        let d = page.work.diff_text();
        d.contains("Lines 4 to 12") && d.contains("3 lines the same") && d.contains("+     pub unit: Unit,") && d.contains("\u{2212}     pub unit: String,")
    })
    .await;
    shot(app, dir, "11b-diff").await;
    page.work.show_tab("Checks");
    until("the checks say what ran and can run again", || has_text(&page_root, "Checks passed · 41 passed") && has_text(&page_root, "cargo test") && pressable(&page_root, "Run checks")).await;
    shot(app, dir, "11c-checks").await;

    // Ship shows the exact plan first, and takes no press for a moment.
    page.work.show_tab("Ship");
    until("Ship is on with changes and passed checks", || pressable(&ship_root, "Ship")).await;
    click(&ship_root, "Ship");
    let mut early = None;
    for _ in 0..300 {
        if exists(&page_root, "Ship 1.1.1") {
            early = Some(pressable(&page_root, "Ship 1.1.1"));
            break;
        }
        pause(20).await;
    }
    match early {
        Some(false) => println!("check ok: a plan that just appeared takes no press yet"),
        Some(true) => println!("note: the plan was first seen after its guard had passed"),
        None => fail("the ship plan appears"),
    }
    until("the plan lists every step with its exact command", || {
        has_text(&page_root, "git tag v1.1.1") && has_text(&page_root, "git push --follow-tags") && has_text(&page_root, "No command: Hearth watches until it ends.") && pressable(&page_root, "Ship 1.1.1")
    })
    .await;
    shot(app, dir, "12-ship-plan").await;
    same_columns("when the ship plan opens");

    // A chat of the project: its work is beside it in a wide window, one line under it otherwise.
    app.open_chat("chat-shopping", true);
    until("the project's chat is open", || idle(app) && app.session.borrow().as_ref().is_some_and(|s| s.view == View::Chat)).await;
    if roomy {
        let side: gtk::Widget = app.shell.chat_work.root.clone().upcast();
        until("the project's work is beside its chat", || app.shell.chat_split.shows_sidebar() && !app.shell.pane.project_bar.is_visible() && text_of(&side, "changes-total").is_some()).await;
        if app.shell.chat_work.ship_tab_shown() {
            fail("shipping is asked for in words: no Ship beside a chat");
        }
        println!("check ok: no Ship beside a chat");
        let least = app.shell.pane.root.measure(gtk::Orientation::Horizontal, -1).0;
        if least > super::ROOMY - 260 - 320 {
            fail(&format!("the chat fits beside the list and the work: it needs {least}"));
        }
        println!("check ok: the chat fits beside the list and the work (it needs {least})");
    } else {
        // Nothing about changes or "Ready to ship" in the chat; the line is for a running ship only.
        // The side list, which a window of middle width shows, does say it.
        let chat: gtk::Widget = app.shell.pane.root.clone().upcast();
        until("a narrow project chat has no line about changes", || !app.shell.pane.project_bar.is_visible() && !app.shell.chat_split.shows_sidebar() && !has_text(&chat, "Ready to ship")).await;
    }
    if !app.shell.rows().contains(&Row::Project("proj-recipes".to_owned())) {
        fail("the project stays in the side list");
    }
    shot(app, dir, "13-project-chat").await;

    // The files change after the plan was made: it ships nothing and says why.
    app.open_project("proj-recipes");
    until("back on the page, the plan is still shown", || pressable(&page_root, "Ship 1.1.1")).await;
    say(app, "change a file in the project");
    until("the run changed a file", || app.session.borrow().as_ref().and_then(|s| s.projects.by_id("proj-recipes").and_then(|p| p.changes.clone())).is_some_and(|c| c.files == 6)).await;
    if !click(&page_root, "Ship 1.1.1") {
        // The page was drawn again with the news; the plan it shows is the one made before.
        until("the old plan can still be pressed", || pressable(&page_root, "Ship 1.1.1")).await;
        click(&page_root, "Ship 1.1.1");
    }
    until("a plan made before the files changed ships nothing", || has_text(&page_root, "This plan is out of date") && has_text(&page_root, "Files changed after the plan was made, so nothing was shipped.")).await;
    if app.session.borrow().as_ref().and_then(|s| s.projects.by_id("proj-recipes").map(|p| p.ship.is_some())) != Some(false) {
        fail("nothing was shipped");
    }
    shot(app, dir, "13b-plan-stale").await;
    click(&page_root, "Make a new plan");
    until("the new plan says the checks must run on these files", || has_text(&page_root, "Can’t ship yet") && has_text(&page_root, "The checks have not passed on these files") && !exists(&page_root, "Ship 1.1.1")).await;
    click(&page_root, "Close");
    until("Ship is off and says why", || exists(&ship_root, "Ship") && !pressable(&ship_root, "Ship") && text_of(&page_root, "ship-off").as_deref() == Some("Ship is off until the checks have run.")).await;
    page.work.show_tab("Checks");
    until("old checks do not count as passed", || has_text(&page_root, "Checks are out of date · files changed since")).await;
    click(&page_root, "Run checks");
    until("the checks run", || has_text(&page_root, "Checks running")).await;
    until("the checks passed on the new files", || has_text(&page_root, "Checks passed · 18 passed") && state_of("proj-recipes") == Some(hearth_core::projects::State::ReadyToShip)).await;

    // Ship for real (the pretend server only waits): steps move, Stop is there, then it is shipped.
    page.work.show_tab("Ship");
    // No answer to a run: it does not say that nothing happened, and asks how things stand.
    page.work.pretend_unclear();
    until("a ship without an answer says it may have started", || has_text(&page_root, "The ship may have started. Look before you ship again.") && !exists(&ship_root, "Ship")).await;
    shot(app, dir, "13c-ship-unclear").await;
    click(&page_root, "Look again");
    until("looking shows that nothing ran, and Ship is back", || pressable(&ship_root, "Ship")).await;
    click(&ship_root, "Ship");
    until("a fresh plan", || pressable(&page_root, "Ship 1.1.1")).await;
    click(&page_root, "Ship 1.1.1");
    until("shipping shows its steps and Stop", || has_text(&page_root, "Shipping 1.1.1") && has_text(&page_root, "Running") && pressable(&page_root, "Stop") && !exists(&ship_root, "Ship")).await;
    // It is "working" now, which sorts under "ready to ship", and it still has the row it had.
    if app.shell.rows().iter().filter(|r| matches!(r, Row::Project(_))).nth(1) != Some(&Row::Project("proj-recipes".to_owned())) {
        fail("the open project keeps its row in the side list");
    }
    println!("check ok: the open project keeps its row in the side list");
    shot(app, dir, "14-shipping").await;
    // In the project's chat: the one line, with Stop, while it ships.
    app.open_chat("chat-shopping", true);
    until("a ship that runs is one line above the message box, with Stop", || app.shell.pane.project_bar.is_visible() && has_text(&root, "Shipping") && pressable(&root, "Stop")).await;
    shot(app, dir, "14a-shipping-line").await;
    app.open_project("proj-recipes");
    until("back on the project's page", || has_text(&page_root, "Shipping 1.1.1") || has_text(&page_root, "Shipped 1.1.1")).await;
    same_columns("while it ships");
    for _ in 0..4 {
        if has_text(&page_root, "Shipped 1.1.1") {
            break;
        }
        pause(7000).await;
    }
    // "Waiting" is looked for in the Ship box only: the Tracker board on the page also has a task waiting on a server.
    until("shipped: every step done, nothing left to ship", || {
        has_text(&page_root, "Shipped 1.1.1") && !has_text(&ship_root, "Waiting") && text_of(&page_root, "ship-off").as_deref() == Some("Nothing to ship yet.") && !pressable(&ship_root, "Ship") && has_text(&root, "Shipped 1.1.1 · Today")
    })
    .await;
    shot(app, dir, "14b-shipped").await;
    auto::walk(app, dir).await;

    // A check command from AGENTS.md runs only after it was accepted as written.
    app.open_project("proj-notes");
    page.work.show_tab("Checks");
    until("a command nobody accepted offers Accept and no Run", || has_text(&page_root, "make test") && pressable(&page_root, "Accept") && !exists(&page_root, "Run checks") && has_text(&page_root, "Trail notes")).await;
    shot(app, dir, "15-accept-checks").await;
    click(&page_root, "Accept");
    until("once accepted it can run", || pressable(&page_root, "Run checks") && !exists(&page_root, "Accept")).await;
    click(&page_root, "Run checks");
    until("the accepted checks passed", || state_of("proj-notes") == Some(hearth_core::projects::State::ReadyToShip) && has_text(&page_root, "Checks passed")).await;
    // It never shipped: Ship asks for a version before it shows a plan.
    page.work.show_tab("Ship");
    until("Ship is on", || pressable(&ship_root, "Ship")).await;
    click(&ship_root, "Ship");
    until("a first ship asks which version", || has_text(&page_root, "Which version is this?") && exists(&page_root, "Show the plan") && !pressable(&page_root, "Show the plan")).await;
    let entry = find(&page_root, &|w| w.is_mapped() && w.is::<gtk::Entry>() && w.has_css_class("field")).and_then(|w| w.downcast::<gtk::Entry>().ok());
    let Some(entry) = entry else { fail("the version box is there") };
    entry.set_text("1.0");
    until("two numbers are not a version", || !pressable(&page_root, "Show the plan")).await;
    entry.set_text("1.0.0");
    until("three numbers are", || pressable(&page_root, "Show the plan")).await;
    shot(app, dir, "15b-version").await;
    click(&page_root, "Show the plan");
    until("the plan is for that version", || has_text(&page_root, "git tag v1.0.0") && exists(&page_root, "Ship 1.0.0")).await;
    click(&page_root, "Cancel");

    // A project without exact ship steps says so and changes nothing.
    app.open_project("proj-guide");
    page.work.show_tab("Ship");
    until("Ship is on for it", || has_text(&page_root, "Field guide") && pressable(&ship_root, "Ship")).await;
    click(&ship_root, "Ship");
    until("no exact steps: no way to ship", || has_text(&page_root, "No safe way to ship yet") && has_text(&page_root, "Nothing was changed.") && !exists(&ship_root, "Ship")).await;
    shot(app, dir, "15c-no-plan").await;
    click(&page_root, "Close");

    // Failed checks say what failed; a project still downloading offers no chat.
    app.open_project("proj-garden");
    page.work.show_tab("Checks");
    until("failed checks list what failed", || has_text(&page_root, "Checks failed · 2 of 18 failed") && has_text(&page_root, "rows keep 30 cm apart") && has_text(&root, "Needs you · checks failed")).await;
    shot(app, dir, "15d-checks-failed").await;
    page.work.show_tab("Ship");
    until("failed checks keep Ship off", || !pressable(&ship_root, "Ship") && text_of(&page_root, "ship-off").as_deref() == Some("Ship stays off until the checks pass.")).await;
    app.open_project("proj-atlas");
    until("a project still downloading has no chats and no Ship", || {
        has_text(&page_root, "Downloading · 40%") && exists(&page_root, "New chat") && !pressable(&page_root, "New chat") && has_text(&page_root, "Chats start once the download finishes.")
    })
    .await;

    // All projects, and a new one.
    app.show_all_projects(true);
    let all_root: gtk::Widget = app.shell.all_projects.root.clone().upcast();
    until("every project is listed", || has_text(&all_root, "Kite plans") && has_text(&all_root, "Budget sheets") && !pressable(&all_root, "Create")).await;
    shot(app, dir, "16-all-projects").await;
    app.new_project("   ");
    until("a project needs a name", || has_text(&all_root, "Give it a name")).await;
    app.shell.all_projects.name.set_text("Recipe box");
    click(&all_root, "Create");
    until("the same name twice is refused in a sentence", || has_text(&all_root, "There is already a project with that name")).await;
    app.shell.all_projects.name.set_text("Bird log");
    click(&all_root, "Create");
    until("the new project opens on its page", || {
        app.session.borrow().as_ref().is_some_and(|s| matches!(&s.view, View::Project(id) if s.projects.by_id(id).is_some_and(|p| p.name == "Bird log")))
            && has_text(&page_root, "New · no changes yet")
            && has_text(&page_root, "No chats yet")
    })
    .await;
    shot(app, dir, "16b-new-project").await;
    click(&page_root, "New chat");
    until("a new chat starts in the project", || {
        app.session.borrow().as_ref().is_some_and(|s| s.view == View::Chat && s.open_id.as_deref().and_then(|id| s.chats.iter().find(|c| c.id == id)).is_some_and(|c| c.project_id.is_some()))
            // A new project is a plain folder: no line about changes above the message box.
            && (if roomy { app.shell.chat_split.shows_sidebar() } else { !app.shell.pane.project_bar.is_visible() })
    })
    .await;
    // Rename, archive, find, restore.
    let bird = app.session.borrow().as_ref().and_then(|s| s.projects.list.iter().find(|p| p.name == "Bird log").map(|p| p.id.clone())).unwrap_or_default();
    let name_of = |id: &str| app.session.borrow().as_ref().and_then(|s| s.projects.by_id(id).map(|p| p.name.clone()));
    app.open_project("proj-site");
    until("a project at work does not offer Archive", || has_text(&page_root, "Club site") && !app.shell.project_page.offers_archive()).await;
    app.open_project(&bird);
    until("its own page offers Archive", || has_text(&page_root, "Bird log") && app.shell.project_page.offers_archive()).await;
    until("a plain folder has Changes and no Ship", || !app.shell.project_page.offers_ship() && has_text(&page_root, "Changes")).await;
    app.open_project("proj-recipes");
    until("a project with checks has Ship", || has_text(&page_root, "Recipe box") && app.shell.project_page.offers_ship()).await;
    app.open_project(&bird);
    until("back on the plain one", || has_text(&page_root, "Bird log") && !app.shell.project_page.offers_ship()).await;
    app.rename_project(&bird, "garden planner");
    until("a name in use is refused in a sentence", || app.shell.project_page.problem_text() == "There is already a project with that name").await;
    app.rename_project(&bird, "Bird journal");
    until("the project is renamed on its page and in the side list", || {
        name_of(&bird).as_deref() == Some("Bird journal") && has_text(&page_root, "Bird journal") && has_text(app.shell.root.upcast_ref(), "Bird journal") && app.shell.project_page.problem_text().is_empty()
    })
    .await;
    app.shell.project_page.press_archive();
    until("an archived project leaves the lists and is listed under Archived with Restore", || {
        app.session.borrow().as_ref().is_some_and(|s| s.view == View::AllProjects && s.projects.by_id(&bird).is_none()) && has_text(&all_root, "Archived") && pressable(&all_root, "Restore")
    })
    .await;
    shot(app, dir, "16c-archived").await;
    // Search lists projects by name first, then chats by title (project chats too), then
    // messages, then archived projects.
    app.toggle_search();
    app.shell.search.set_text("bird");
    until("search finds the archived project", || app.shell.result_rows() == ["archived"]).await;
    app.shell.search.set_text("recipe");
    until("search lists a project by name before its chats", || {
        let rows = app.shell.result_rows();
        rows.first().map(String::as_str) == Some("project:proj-recipes") && rows.iter().any(|r| r.starts_with("chat:"))
    })
    .await;
    let project_chat = app.session.borrow().as_ref().and_then(|s| s.chats.iter().find(|c| c.project_id.is_some() && !c.title.is_empty()).map(|c| (c.id.clone(), c.title.clone())));
    if let Some((id, title)) = project_chat {
        app.shell.search.set_text(&title);
        until("search finds a project's chat by its title", || app.shell.result_rows().contains(&format!("chat:{id}"))).await;
    } else {
        fail("the pretend data has a titled project chat");
    }
    shot(app, dir, "16d-search").await;
    app.end_search();
    app.show_all_projects(false);
    until("the list of projects is back", || pressable(&all_root, "Restore")).await;
    click(&all_root, "Restore");
    until("Restore brings it back", || name_of(&bird).as_deref() == Some("Bird journal") && !has_text(&all_root, "Archived")).await;

    // Back to a plain chat: no project beside or under it.
    app.open_chat("chat-lens", true);
    until("a plain chat has no project line or side", || !app.shell.chat_split.shows_sidebar() && !app.shell.pane.project_bar.is_visible() && idle(app)).await;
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
        if app.shell.pane.current().is_some_and(|v| v.source == Source::Server && v.items.len() >= 500) {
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
    if let Some(which) = std::env::var("HEARTH_BENCH").ok().filter(|v| !v.is_empty()) {
        let app = app.clone();
        glib::spawn_future_local(async move {
            if which == "day" {
                day::bench(app).await;
                return;
            }
            pause(600).await;
            if which == "stream" {
                stream::bench(app).await;
                return;
            }
            if which == "mixed" {
                long::bench(app).await;
                return;
            }
            bench(app).await;
        });
        return true;
    }
    let Ok(dir) = std::env::var("HEARTH_SHOTS") else { return false };
    if dir.is_empty() {
        return false;
    }
    // Pictures are of a settled window, not of a page halfway through sliding in.
    if let Some(settings) = gtk::Settings::default() {
        settings.set_gtk_enable_animations(false);
        // A headless window is never in front: the walk says it is looked at, except where it tests the opposite.
        app.pretend_active.set(Some(true));
    }
    let app = app.clone();
    glib::spawn_future_local(async move {
        pause(600).await;
        match std::env::var("HEARTH_WALK").unwrap_or_default().as_str() {
            which @ ("first" | "first-again" | "first-no-keyring") => first::walk(app, dir, which.to_owned()).await,
            "sizes" => sizes::walk(app, dir).await,
            "rich" => rich::walk(app, dir).await,
            "acts" => acts::walk(app, dir).await,
            "acts-again" => acts::again(app, dir).await,
            "pieces" => pieces::walk(app, dir).await,
            "rich-again" => rich::again(app, dir).await,
            "stream" => stream::walk(app, dir).await,
            "pages" => pages::walk(app, dir).await,
            "pages-unsafe" => pages::unsafe_walk(app, dir).await,
            "diagrams" => pages::diagrams_walk(app, dir).await,
            "making" => making::alone(app, dir).await,
            "again" => again::walk(app, dir).await,
            "attach" => attach::walk(app, dir).await,
            "connectors" => connectors::walk(app, dir).await,
            "aloud" => aloud::walk(app, dir).await,
            "own" => own::walk(app, dir).await,
            "commands" => commands::walk(app, dir).await,
            "usage" => usage::walk(app, dir).await,
            "latest" => latest::walk(app, dir).await,
            "long" => long::walk(app, dir).await,
            "dictate" => dictate::walk(app, dir).await,
            "side" => side::walk(app, dir).await,
            "inbox" => inbox::alone(app, dir).await,
            "find" => find_walk::walk(app, dir).await,
            "handoff" => handoff::walk(app, dir).await,
            "profiles" => profiles::walk(app, dir).await,
            "listed" => listed::walk(app, dir).await,
            "live" => live::walk(app, dir).await,
            "cards" => project_cards::walk(app, dir).await,
            "livechat" => chat_cards::walk(app, dir).await,
            "queue" => queue::walk(app, dir).await,
            "tab" => tab::walk(app, dir).await,
            "mend" => mend::walk(app, dir).await,
            "layout" => layouts::walk(app, dir).await,
            "links" => links::walk(app, dir).await,
            "switches" => switches::alone(app, dir).await,
            "chatmenu" => chat_menu::alone(app, dir).await,
            "newchat" => new_chat::alone(app, dir).await,
            "questions" => questions::alone(app, dir).await,
            "reminders" => reminders::alone(app, dir).await,
            "files" => files::alone(app, dir).await,
            "brain" => brain::alone(app, dir).await,
            "controls" => controls::alone(app, dir).await,
            "project" => page::alone(app, dir).await,
            "" => walk(app, dir).await,
            other => fail(&format!("no walk is named {other}")),
        }
    });
    true
}
