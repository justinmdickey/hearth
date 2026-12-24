//! The walk over the panel at the right (`HEARTH_WALK=side`): the line of work in the chat, its
//! steps, pages and a diagram in tabs, and who gets Esc and the keyboard.

use std::cell::RefCell;
use std::sync::Arc;

use hearth_core::chat::ChatView;
use hearth_core::transcript::{Item, ItemRef, Step, StepState};
use hearth_core::work::PAGE;
use serde_json::json;

use super::rich::{all, button};
use super::*;
use crate::ui::panel::{self, Panel};
use crate::ui::{rich_page, Esc};

const PAGE_HTML: &str = "<h2>Bread, by weight</h2><p>Flour <b>500 g</b>, water 350 g, salt 10 g.</p><button id=b onclick=\"n.textContent=+n.textContent+1\">One more loaf</button> <span id=n>1</span>";
const GRAPH: &str = "graph LR\n  A[Weigh] --> B[Knead]\n  B --> C[Rest]\n  C --> D[Bake]";

fn item(key: &str, block: Block) -> ItemRef {
    ItemRef::from(Item { key: key.to_owned(), block, live: false, entry: String::new() })
}

fn said(key: &str, text: &str) -> ItemRef {
    item(key, Block::Text { text: text.to_owned(), ending: Ending::End })
}

fn asked(key: &str, text: &str) -> ItemRef {
    item(key, Block::User { text: text.to_owned(), images: Vec::new(), files: Vec::new() })
}

fn step(n: i64, name: &str, args: serde_json::Value, state: StepState, result: &str) -> ItemRef {
    let from = 1_760_000_000_000 + n * 3000;
    let end = (state != StepState::Running).then_some(from + 1000 + n % 5 * 700);
    item(&format!("step{n}"), Block::Step(Step { call_id: format!("call{n}"), name: name.to_owned(), args, state, result: result.to_owned(), at: (Some(from), end) }))
}

/// `n` steps of one turn: commands, files that change, and two that fail.
fn turn(n: i64, live: bool) -> Vec<ItemRef> {
    let mut out = vec![asked("ask", "Make the recipe box ready for a release")];
    for i in 0..n {
        let state = if live && i == n - 1 { StepState::Running } else { StepState::Done };
        out.push(match i % 6 {
            _ if i == 3 || i == 45 => step(i, "bash", json!({"command": "cargo clippy --workspace -- -D warnings"}), if live && i == n - 1 { state } else { StepState::Failed }, &"error: this `if` has the same blocks\n".repeat(30)),
            0 => step(i, "bash", json!({"command": format!("cd recipe-box\ncargo test --package recipes -- --test-threads 4 part_{i}")}), state, "running 41 tests\n41 passed"),
            1 => step(i, "edit", json!({"path": format!("src/scale_{}.rs", i % 4), "old_string": "let loaves = 1;\nlet flour = 500;", "new_string": "let loaves = 2;\nlet flour = 500;"}), state, "Changed 1 place"),
            2 => step(i, "read", json!({"path": "src/main.rs"}), state, &"fn main() {}\n".repeat(400)),
            4 => step(i, "grep", json!({"pattern": "loaves", "path": "src"}), state, ""),
            _ => step(i, "write", json!({"path": "NOTES.md", "content": "# Notes\n\nThe box scales by loaves."}), state, "ok"),
        });
    }
    out
}

fn show(app: &App, base: &ChatView, items: Vec<ItemRef>, running: bool) {
    let mut v = base.clone();
    v.items = items;
    v.running = running;
    app.shell.pane.show_view(Arc::new(v));
}

fn heads(app: &App) -> Vec<gtk::Button> {
    all::<gtk::Button>(app.shell.pane.page().upcast_ref()).into_iter().filter(|b| b.has_css_class("work-head")).collect()
}

fn rows(panel: &Panel) -> Vec<gtk::Button> {
    all::<gtk::Button>(panel.root.upcast_ref()).into_iter().filter(|b| b.has_css_class("step-row")).collect()
}

/// Where a widget stands on the screen.
fn top(app: &App, w: &impl IsA<gtk::Widget>) -> f32 {
    w.compute_bounds(&app.shell.pane.root).map_or(-1.0, |b| b.y())
}

/// The panel has slid in or out, and the page stands still.
async fn settled(app: &App) {
    pause(450).await;
    until("the page is laid out again", || !app.shell.pane.holds_place()).await;
    frames(app, 3).await;
}

pub async fn walk(app: Rc<App>, dir: String) {
    let base = pages::open(&app).await;
    let panel = panel::get().unwrap_or_else(|| fail("there is no panel"));
    let pane = app.shell.pane.clone();
    let narrow = app.shell.root.is_collapsed();

    // ---- while it runs ----
    show(&app, &base, turn(7, true), true);
    until("the line says what happens now", || has_text(pane.page().upcast_ref(), "Running tests · step 7")).await;
    if has_text(pane.page().upcast_ref(), "cargo test") {
        fail("steps stand in the chat");
    }
    shot(&app, &dir, "side-line-live").await;
    heads(&app)[0].emit_clicked();
    settled(&app).await;
    if panel.shown().as_deref() != Some("steps") || rows(&panel).len() != 7 || !has_text(panel.root.upcast_ref(), "1 failed") {
        fail(&format!("the panel shows {:?} with {} steps", panel.shown(), rows(&panel).len()));
    }
    if !panel.has_focus() {
        fail("the panel opens without the keyboard");
    }
    let over = app.shell.chat_split.is_collapsed();
    if over == app.shell.wide.get() {
        fail("the panel lies over the chat where there is room, or beside it where there is none");
    }
    let (chat, side) = (pane.root.width(), panel.root.width());
    println!("panel: {side} wide, over the chat: {over}, the chat {chat}");
    if !over && chat < 320 || narrow && side < app.window.width() * 9 / 10 / 2 {
        fail("the widths of chat and panel do not work");
    }
    shot(&app, &dir, "side-steps-live").await;

    // It follows, and a row that changed does not take the keyboard or the place away.
    show(&app, &base, turn(30, true), true);
    settled(&app).await;
    let a = pane.steps.scroller.vadjustment();
    let at_end = |a: &gtk::Adjustment| a.upper() - a.page_size() - a.value() < 2.0;
    if a.upper() <= a.page_size() || !at_end(&a) {
        fail("the steps do not follow what runs");
    }
    a.set_value(100.0);
    show(&app, &base, turn(33, true), true);
    settled(&app).await;
    if (a.value() - 100.0).abs() > 1.0 {
        fail("the steps follow although the person has moved them");
    }
    // Esc in the panel closes it and leaves the run alone; in the chat it stops the run.
    if app.escape() != Esc::ClosePanel {
        fail(&format!("in the panel Esc does {:?}", app.escape()));
    }
    if !over {
        pane.focus();
        if app.escape() != Esc::Stop {
            fail(&format!("in the chat beside it Esc does {:?}", app.escape()));
        }
    }
    println!("check ok: steps that run");

    // What was said between steps turns out to be a note: the two lines become one, and the
    // panel goes with it.
    let part = |n: usize, more: &[ItemRef]| [&turn(8, true)[..n], &[item("note", Block::Text { text: "Now the notes.".into(), ending: Ending::Open })], more].concat();
    panel.close_all();
    show(&app, &base, part(5, &turn(8, true)[5..]), true);
    until("the turn is counted on", || heads(&app).len() == 2 && has_text(pane.page().upcast_ref(), "step 8")).await;
    heads(&app)[1].emit_clicked();
    settled(&app).await;
    let few = rows(&panel).len();
    let mut both = part(5, &turn(8, true)[5..]);
    both.push(said("now", "And the rest."));
    show(&app, &base, both, true);
    settled(&app).await;
    if few != 4 || heads(&app).len() != 1 || rows(&panel).len() != 8 || !heads(&app)[0].has_css_class("on") {
        fail(&format!("two lines become one and the panel has {few}, then {} steps", rows(&panel).len()));
    }

    // ---- when it is done ----
    let mut items = turn(47, false);
    items.push(said("end", &format!("The box is ready.\n\n{}", "It scales every recipe by loaves, and the tests say so. ".repeat(40))));
    items.push(asked("ask2", "And the notes?"));
    items.push(item("late", Block::Step(Step { call_id: "late".into(), name: "read".into(), args: json!({"path": "NOTES.md"}), state: StepState::Done, result: "# Notes".into(), at: (None, None) })));
    items.push(said("end2", &format!("They are there.\n\n```artifact Bread\n{PAGE_HTML}\n```\n\n```mermaid\n{GRAPH}\n```\n\n{}", "A few words after it. ".repeat(200))));
    show(&app, &base, items.clone(), false);
    settled(&app).await;
    let root: gtk::Widget = panel.root.clone().upcast();
    if rows(&panel).len() != PAGE || !has_text(&root, "Show earlier steps · 7 more") || !has_text(&root, "2 failed") {
        fail(&format!("{} steps are drawn", rows(&panel).len()));
    }
    // A failure among those not drawn.
    button(&root, "2 failed").emit_clicked();
    settled(&app).await;
    let first = rows(&panel);
    if first.len() != 47 || !has_text(&root, "has the same blocks") || !first[3].is_focus() {
        fail(&format!("the failed step is not opened: {} steps, open {}, with the keyboard {}", first.len(), has_text(&root, "has the same blocks"), first.iter().position(|f| f.is_focus()).map_or(-1, |n| n as i32)));
    }
    let view = &pane.steps.scroller;
    let y = first[3].compute_bounds(view).map_or(-1.0, |b| b.y());
    if !(-1.0..60.0).contains(&y) {
        fail(&format!("the failed step stands at {y}"));
    }
    shot(&app, &dir, "side-steps-failed").await;
    rows(&panel)[1].emit_clicked();
    a.set_value(0.0);
    settled(&app).await;
    if !has_text(&root, "+let loaves = 2;") || !has_text(&root, "src/scale_1.rs") || !exists(&root, "Copy") {
        fail("a changed file does not open to its change");
    }
    rows(&panel)[2].emit_clicked();
    if !exists(&root, "Show all") {
        fail("a long output is drawn whole");
    }
    shot(&app, &dir, "side-steps-open").await;
    println!("check ok: steps that are done");

    // Another line: the panel stays and shows that one. The same line: it closes.
    let two = heads(&app);
    two[1].emit_clicked();
    frames(&app, 3).await;
    if !panel.is_open() || rows(&panel).len() != 1 || !two[1].has_css_class("on") || two[0].has_css_class("on") {
        fail("another turn's line does not show its own steps");
    }
    two[1].emit_clicked();
    settled(&app).await;
    if panel.is_open() || app.shell.chat_split.shows_sidebar() || two[1].has_css_class("on") {
        fail("the same line does not close the panel");
    }
    pane.toggle_newest_steps();
    settled(&app).await;
    if !two[1].has_css_class("on") {
        fail("the shortcut does not open the newest steps");
    }
    panel.close_all();
    settled(&app).await;

    // ---- the reading place ----
    let mark = all::<gtk::Label>(pane.page().upcast_ref()).into_iter().find(|l| l.text().starts_with("They are there")).unwrap_or_else(|| fail("no second answer"));
    if let Some(b) = mark.compute_bounds(pane.page()) {
        pane.scroll_to(f64::from(b.y()) - 4.0);
    }
    frames(&app, 3).await;
    let before = top(&app, &mark);
    for (what, open) in [("opens", true), ("closes", false)] {
        if open {
            pane.steps.open(&hearth_core::work::rows(&turn(9, false), Default::default()).into_iter().find_map(|r| if let hearth_core::work::Row::Work(w) = r { Some(w) } else { None }).unwrap());
        } else {
            panel.close_all();
        }
        settled(&app).await;
        let now = top(&app, &mark);
        if (now - before).abs() > 3.0 {
            fail(&format!("the panel {what} and what was read moves from {before} to {now}"));
        }
    }
    println!("check ok: the reading place");

    // ---- pages and a diagram ----
    let chat: gtk::Widget = pane.page().clone().upcast();
    super::rich::show(&app, mark.upcast_ref());
    until("the page runs", || rich_page::running() == 1).await;
    pause(600).await;
    let page = rich_page::pages().into_iter().next().unwrap();
    heads(&app)[0].emit_clicked();
    settled(&app).await;
    button(&chat, "Open").emit_clicked();
    until("it is a tab", || panel.titles() == ["Steps", "Bread"] && page.is_large() && page.is_running() && exists(&chat, "Shown")).await;
    settled(&app).await;
    if rich_page::running() != 1 {
        fail("the page runs twice");
    }
    if heads(&app)[0].has_css_class("on") {
        fail("the line of work says that its steps are shown behind another tab");
    }
    shot(&app, &dir, "side-page").await;
    if let Some(b) = all::<gtk::Button>(&chat).into_iter().find(|b| b.has_css_class("picture-open")) {
        b.emit_clicked();
    } else {
        until("the diagram is drawn", || all::<gtk::Button>(&chat).iter().any(|b| b.has_css_class("picture-open"))).await;
        all::<gtk::Button>(&chat).into_iter().find(|b| b.has_css_class("picture-open")).unwrap().emit_clicked();
    }
    until("the diagram is a tab", || panel.titles() == ["Steps", "Bread", "Diagram"] && all::<gtk::Picture>(&root).iter().any(|p| p.is_mapped() && p.paintable().is_some())).await;
    settled(&app).await;
    shot(&app, &dir, "side-diagram").await;
    // At its own size at first, at the top, and larger on request.
    let place = all::<gtk::Picture>(&root).into_iter().find(|p| p.is_mapped() && p.alternative_text().as_deref() == Some("Diagram")).unwrap();
    let (wide, top) = (place.width_request(), place.compute_bounds(&root).unwrap().y());
    let whole = place.width_request() <= place.parent().map_or(0, |p| p.width());
    let zoom = all::<gtk::Button>(&root).into_iter().filter(|b| b.is_mapped()).find_map(|b| b.label().filter(|l| l.ends_with('%'))).unwrap_or_default();
    let percent: u32 = zoom.trim_end_matches('%').parse().unwrap_or(0);
    println!("the diagram starts at {zoom}, whole: {whole}, {} in {}", place.width_request(), place.parent().map_or(0, |p| p.width()));
    if !(percent == 100 || (80..100).contains(&percent) && whole) || top > 200.0 {
        fail(&format!("the diagram starts {top} below the panel's top"));
    }
    button(&root, "+").emit_clicked();
    button(&root, "+").emit_clicked();
    until("the diagram is larger", || !has_text(&root, &zoom) && f64::from(place.width()) > 1.5 * f64::from(wide)).await;
    settled(&app).await;
    shot(&app, &dir, "side-diagram-larger").await;
    let now = all::<gtk::Button>(&root).into_iter().filter(|b| b.is_mapped()).find(|b| b.label().is_some_and(|l| l.ends_with('%'))).unwrap();
    now.emit_clicked();
    until("and its own size", || now.label().as_deref() == Some("100%")).await;
    // Its card brings a page back in front, and then back into the chat.
    button(&chat, "Shown").emit_clicked();
    frames(&app, 3).await;
    if panel.titles().len() != 3 || !page.is_large() || !has_text(&root, "Bread") {
        fail("Shown does not bring the page to the front");
    }
    button(&chat, "Shown").emit_clicked();
    until("the page is back in the chat", || panel.titles() == ["Steps", "Diagram"] && !page.is_large() && exists(&chat, "Open")).await;

    // At most six, and the one not looked at for the longest goes.
    let gone = Rc::new(RefCell::new(Vec::new()));
    for i in 0..5 {
        let g = gone.clone();
        panel.open(panel::NewTab { key: format!("t{i}"), title: format!("File {i}"), child: gtk::Label::new(Some("Text")).upcast(), closed: Box::new(move || g.borrow_mut().push(i)) });
    }
    if panel.titles() != ["Diagram", "File 0", "File 1", "File 2", "File 3", "File 4"] && panel.titles() != ["Steps", "File 0", "File 1", "File 2", "File 3", "File 4"] {
        fail(&format!("the tabs are {:?}", panel.titles()));
    }
    frames(&app, 3).await;
    shot(&app, &dir, "side-tabs").await;
    panel.close_shown();
    if gone.borrow().as_slice() != [4] || panel.shown().as_deref() != Some("t3") {
        fail("closing a tab does not show the one beside it");
    }
    // Pulled wider and narrower, and remembered.
    if app.shell.wide.get() {
        panel.pull(560.0, true);
        settled(&app).await;
        let wide = panel.root.width();
        panel.pull(100.0, true);
        settled(&app).await;
        let small = panel.root.width();
        if wide <= side || (small - 320).abs() > 2 || super::super::current_settings().panel != 320 {
            fail(&format!("pulled wide it is {wide}, narrow {small}"));
        }
        panel.pull(480.0, true);
    }
    // Another chat has nothing to do with it.
    pane.set_chat(None, "Another", "chat-other");
    if panel.is_open() || gone.borrow().len() != 5 {
        fail("the panel stays when the chat goes");
    }
    println!("check ok: tabs");
    println!("walk ok: the panel");
    std::process::exit(0);
}
