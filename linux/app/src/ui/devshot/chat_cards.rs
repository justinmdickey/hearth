//! Live cards inside an answer (`HEARTH_WALK=livechat`, with `HEARTH_FAKE_LIVE=1`): the values of now
//! stand in the place of the block, and nothing on the page moves when they come, at the end or
//! further up. Then what can be done with one.

use std::cell::RefCell;

use hearth_core::chat_cards as said;
use hearth_core::layout::{AS_BEFORE, PAGE_AS_BEFORE};
use hearth_core::live as words;
use serde_json::{json, Value};

use super::live::{by_name, lines, says_now};
use super::rich::all;
use super::*;

const CHAT: &str = "chat-beds";
const DISK: &str = "wgt_disk";
const WRITTEN: &str = "As of Dec 25, 2026, 2:05 PM";

/// `chat.card` of the server with `n` rows of values, and what is known about them.
fn card(chat: &str, id: &str, title: &str, n: usize, live: Value) -> Value {
    let rows: Vec<Value> = (0..n).map(|i| json!({"type": "stat", "label": format!("Disk {}", i + 1), "value": (40 + n + i).to_string(), "unit": "%"})).collect();
    reading(chat, id, title, json!({"type": "stack", "children": rows}), live)
}

/// `chat.card` with this look and what is known about it.
fn reading(chat: &str, id: &str, title: &str, look: Value, live: Value) -> Value {
    let mut l = json!({"id": id, "state": "ok", "at": crate::ui::shell::clock().0 - 1000, "triedAt": crate::ui::shell::clock().0 - 1000, "error": null, "every": 300});
    live.as_object().into_iter().flatten().for_each(|(k, v)| l[k] = v.clone());
    let ui = json!({"type": "stack", "children": [look, {"type": "text", "text": "Updated at some time"}]});
    json!({"type": "chat.card", "profile": "personal", "chatId": chat, "card": {"id": id, "title": title, "createdAt": 1, "ui": ui, "live": l, "keep": {"home": true, "page": true}}})
}

/// What the server makes of a script's figures: the first reading has no graph yet.
fn disk_look(value: f64, graph: bool) -> Value {
    let mut parts = vec![json!({"type": "meter", "label": "Used", "value": value, "max": 11.6, "unit": " of 11.6 GiB"})];
    if graph {
        parts.push(json!({"type": "chart", "kind": "line", "unit": "GiB", "labels": ["1:45 PM", "2:05 PM", "2:25 PM"], "series": [{"name": "Used", "values": [6.1, 6.2, 6.2]}]}));
    }
    json!({"type": "stack", "children": parts})
}

fn load_look(now: [f64; 3], graph: bool) -> Value {
    let names = ["Load 1", "Load 5", "Load 15"];
    let figures: Vec<Value> = names.iter().zip(now).map(|(n, v)| json!({"type": "stat", "label": n, "value": v})).collect();
    let mut parts = vec![json!({"type": "grid", "children": figures})];
    if graph {
        let lines: Vec<Value> = names.iter().zip([[0.52, 0.75, 0.4], [0.61, 0.64, 0.55], [0.58, 0.59, 0.57]]).map(|(n, v)| json!({"name": n, "values": v})).collect();
        parts.push(json!({"type": "chart", "kind": "line", "labels": ["1:45 PM", "2:05 PM", "2:25 PM"], "series": lines}));
    }
    json!({"type": "stack", "children": parts})
}

fn label(root: &gtk::Widget, words: &str) -> Option<gtk::Label> {
    all::<gtk::Label>(root).into_iter().find(|l| l.is_mapped() && l.text() == words)
}

/// How far down `words` stand in the window of the page.
fn top(app: &App, words: &str) -> f32 {
    let page: gtk::Widget = app.shell.pane.page().clone().upcast();
    let l = label(&page, words).unwrap_or_else(|| fail(&format!("not on the page: {words}")));
    l.compute_point(&app.shell.pane.scroller, &gtk::graphene::Point::new(0.0, 0.0)).map_or(f32::NAN, |p| p.y())
}

/// `change`, and in every frame after it `mark` stands where it stood.
async fn still(app: &Rc<App>, what: &str, mark: &'static str, change: impl FnOnce()) {
    pause(500).await;
    let was = top(app, mark);
    let seen: Rc<RefCell<Vec<f32>>> = Rc::default();
    let (weak, all) = (Rc::downgrade(app), seen.clone());
    let tick = app.shell.pane.scroller.add_tick_callback(move |_, _| {
        weak.upgrade().iter().for_each(|app| all.borrow_mut().push(top(app, mark)));
        glib::ControlFlow::Continue
    });
    frames(app, 2).await;
    change();
    frames(app, 30).await;
    tick.remove();
    let seen = seen.borrow();
    println!("{what}: {} frames, at {was}", seen.len());
    if seen.len() < 20 || seen.iter().any(|y| (y - was).abs() > 0.5) {
        fail(&format!("{what}: \"{mark}\" stood at {was}, then at {seen:?}"));
    }
}

/// The words of the only card's line.
fn line(app: &App) -> String {
    says_now(app.shell.pane.page().upcast_ref()).join(" | ")
}

async fn menu(app: &App, name: &str) {
    let foot = lines(app.shell.pane.page().upcast_ref()).first().map(|l| l.0.clone()).unwrap_or_else(|| fail("no line under a card"));
    foot.emit_clicked();
    until("the line offers what can be done", || exists(foot.upcast_ref(), words::TITLE)).await;
    if !name.is_empty() {
        click(foot.upcast_ref(), name);
        until("the menu is closed", || !exists(foot.upcast_ref(), words::TITLE)).await;
    }
}

fn save_menu(app: &App, foot: &gtk::Button, dir: &str, name: &str) {
    let menu = find(foot.upcast_ref(), &|w| w.is::<gtk::Popover>()).unwrap_or_else(|| fail("no menu"));
    save_widget(app, &menu, dir, name);
}

fn bar(app: &App) -> &gtk::Widget {
    app.chat_gone.root.upcast_ref()
}

pub async fn walk(app: Rc<App>, dir: String) {
    let base = pages::open(&app).await;
    drop(base);
    let _ = std::fs::create_dir_all(&dir);
    app.open_chat(CHAT, true);
    until("the chat is there", || idle(&app)).await;
    let page: gtk::Widget = app.shell.pane.page().clone().upcast();
    if app.cards_shown().is_some() {
        fail("a chat without a live card asks for none");
    }

    // Enough of a chat that the page is full: in a short one a card grows into the empty room under it.
    for i in 1..=5 {
        say(&app, &format!("Tell me more, {i}"));
        until("it answers", || idle(&app)).await;
    }

    // ---- the values of now, in the place of the block ----
    say(&app, "show a live card");
    until("the card has its values of now", || idle(&app) && line(&app) == "Updated 5 min ago" && has_text(&page, "41")).await;
    if has_text(&page, WRITTEN) || has_text(&page, "Updated at some time") || has_text(&page, "35") {
        fail("what was written then is still there");
    }
    pause(600).await;
    shot(&app, &dir, "chatcard-now").await;
    let copied = app.shell.pane.live.shown(&last_answer(&app).unwrap().0);
    if copied.contains(DISK) || copied.contains(WRITTEN) || !copied.contains("41") || !copied.contains("As of ") {
        fail(&format!("what is copied: {copied}"));
    }

    // ---- at the end: what stands under it does not move, and smaller values move nothing ----
    let push = |f: Value| {
        let app = app.clone();
        move || app.chat_card_pushed(&f)
    };
    let (over, under) = ("Here it is.", "It stays up to date here.");
    let disk = |n, live| card(CHAT, DISK, "Disk", n, live);
    still(&app, "the first reading", under, push(reading(CHAT, DISK, "Disk", disk_look(6.1, false), json!({})))).await;
    if !has_text(&page, "6.1 of 11.6 GiB") {
        fail("the unit of a meter keeps its space");
    }
    shot(&app, &dir, "chatcard-reading-1").await;
    let room = app.shell.pane.scroller.vadjustment();
    let before = room.upper();
    still(&app, "the graph comes with a later reading, at the end", under, push(reading(CHAT, DISK, "Disk", disk_look(6.2, true), json!({})))).await;
    if room.upper() <= before + 40.0 || !at_end(&app) || !has_text(&page, "6.2 of 11.6 GiB") {
        fail("the graph has its room, and the page is at its end");
    }
    shot(&app, &dir, "chatcard-reading-3").await;
    still(&app, "a higher card at the end", under, push(disk(8, json!({})))).await;
    still(&app, "a smaller one", over, push(disk(1, json!({})))).await;
    still(&app, "it failed", over, push(disk(1, json!({"state": "stale", "error": "The command failed (exit 3)."})))).await;
    still(&app, "it was deleted", over, push(disk(1, json!({"state": "removed"})))).await;
    if !has_text(&page, WRITTEN) || !lines(&page).is_empty() {
        fail("a deleted card is the block as it was written");
    }
    still(&app, "it is back", under, push(disk(1, json!({})))).await;
    if !at_end(&app) {
        fail("the page is at its end still");
    }

    // ---- reading back ----
    app.open_chat("chat-week", true);
    until("another chat", || idle(&app)).await;
    say(&app, "show a live graph");
    until("its card is there", || idle(&app) && line(&app) == "Updated 2 min ago").await;
    for i in 1..=6 {
        say(&app, &format!("Tell me more, {i}"));
        until("it answers", || idle(&app)).await;
    }
    let graph = |n| card("chat-week", "wgt_graph", "Disk today", n, json!({}));
    let to = |mark: &str, y: f32| app.shell.pane.scroll_to(app.shell.pane.scroll_position().0 + f64::from(top(&app, mark) - y));
    pause(600).await;
    to(over, 60.0);
    let load = |now, graph| reading("chat-week", "wgt_graph", "Load", load_look(now, graph), json!({}));
    still(&app, "figures first, while reading back", over, push(load([0.52, 0.61, 0.58], false))).await;
    shot(&app, &dir, "chatcard-load-1").await;
    still(&app, "then the graph, while reading back", over, push(load([0.4, 0.55, 0.57], true))).await;
    shot(&app, &dir, "chatcard-load-3").await;
    still(&app, "a higher card while reading back", over, push(graph(9))).await;
    to(under, 200.0);
    still(&app, "one with its top over the edge", under, push(graph(14))).await;
    pause(300).await;
    // What is selected in it stays, until it is let go.
    let figure = label(&page, "54").unwrap_or_else(|| fail("no figure"));
    to("54", 200.0);
    pause(300).await;
    pick::sweep(&app, &figure, 0, &figure, 2);
    if app.shell.pane.picks.text().as_deref() != Some("54") {
        fail(&format!("picked: {:?}", app.shell.pane.picks.text()));
    }
    app.chat_card_pushed(&graph(2));
    pause(200).await;
    if label(&page, "54").as_ref() != Some(&figure) {
        fail("the selected words are gone");
    }
    app.shell.pane.picks.clear();
    app.draw_chat_cards();
    until("then the new values come", || label(&page, "54").is_none()).await;

    // ---- opened again: at once with what is known ----
    app.open_chat(CHAT, true);
    if has_text(&page, WRITTEN) {
        fail("what was written then is not drawn first");
    }
    until("the chat is there again", || idle(&app) && line(&app) == "Updated just now").await;

    // ---- its states ----
    let gone_by = |min: i64| json!(crate::ui::shell::clock().0 - min * 60_000 - 5000);
    for (name, live, says) in [
        ("old", json!({"state": "stale", "at": gone_by(3 * 1440), "error": "It is being read again now."}), format!("Updated 3 days ago · {}", words::REFRESHING)),
        ("failed", json!({"state": "stale", "at": gone_by(5), "error": "The command failed (exit 3)."}), "Updated 5 min ago · The command failed (exit 3)".to_owned()),
        ("archived", json!({"state": "stale", "at": gone_by(5), "error": "This project is archived."}), "Archived · Updated 5 min ago".to_owned()),
        ("retired", json!({"state": "off", "at": gone_by(5), "error": "Newer live cards took its place. Switch it on to go on."}), "Switched off · Newer live cards took its place".to_owned()),
    ] {
        app.chat_card_pushed(&disk(2, live));
        if line(&app) != says {
            fail(&format!("{name}: {:?}", line(&app)));
        }
        pause(300).await;
        shot(&app, &dir, &format!("chatcard-{name}")).await;
    }
    menu(&app, "").await;
    let foot = lines(&page)[0].0.clone();
    if !exists(foot.upcast_ref(), said::SWITCH_ON) || exists(foot.upcast_ref(), words::REFRESH) || !has_text(foot.upcast_ref(), "Newer live cards took its place. Switch it on to go on.") {
        fail("a retired card says why, and can be switched on");
    }
    pause(400).await;
    save_menu(&app, &foot, &dir, "chatcard-menu-off");
    click(foot.upcast_ref(), said::SWITCH_ON);
    until("it is read again", || line(&app) == "Updated 5 min ago" || line(&app) == "Updated just now").await;

    // ---- the menu, and what is kept ----
    menu(&app, words::REFRESH).await;
    until("the new value is there", || line(&app) == "Updated just now" && has_text(&page, "42")).await;
    menu(&app, "").await;
    pause(400).await;
    save_menu(&app, &lines(&page)[0].0, &dir, "chatcard-menu");
    click(lines(&page)[0].0.upcast_ref(), said::KEEP_HOME);
    until("it is on Home, with Undo", || has_text(bar(&app), said::KEPT_HOME) && pressable(bar(&app), "Undo")).await;
    shot(&app, &dir, "chatcard-kept").await;
    click(bar(&app), "Undo");
    until("Home is as it was", || has_text(bar(&app), AS_BEFORE)).await;
    menu(&app, said::KEEP_PAGE).await;
    until("it asks first", || has_text(&page, "Keep a live card")).await;
    pause(700).await;
    shot(&app, &dir, "chatcard-asks").await;
    if bar(&app).is_visible() {
        fail("no words lie over the buttons of a question that is in sight");
    }
    until("Allow is awake", || pressable(&page, "Allow")).await;
    // The pretend server refuses the first answer it gets.
    click(&page, "Allow");
    until("the answer did not go through", || app.shell.pane.current().is_some_and(|v| v.answers_failed > 0) && pressable(&page, "Allow")).await;
    click(&page, "Allow");
    until("it is on the page, with Undo", || has_text(bar(&app), said::KEPT_PAGE) && pressable(bar(&app), "Undo")).await;
    click(bar(&app), "Undo");
    until("the page is as it was", || has_text(bar(&app), PAGE_AS_BEFORE)).await;
    menu(&app, said::SWITCH_OFF).await;
    until("it is off", || line(&app) == "Switched off").await;
    // What another app of the person kept is no news here.
    app.chat_kept_pushed(&json!({"chatId": CHAT, "card": DISK, "place": "home", "ok": false, "message": "Not here."}));
    if has_text(bar(&app), "Not here") {
        fail("nobody asked for that here");
    }

    // ---- only while it is on screen ----
    if app.cards_shown().as_deref() != Some(CHAT) {
        fail("somebody looks at this chat");
    }
    app.open_live();
    let list: gtk::Widget = app.settings.profiles.root.clone().upcast();
    until("the list says whose card it is", || app.settings_open() && by_name(&list, "age-wgt_disk").is_some()).await;
    pause(400).await;
    if app.cards_shown().is_some() {
        fail("nobody looks at a chat behind Settings");
    }
    shot(&app, &dir, "chatcard-list").await;
    app.settings_back();
    app.close_settings();
    app.open_project("proj-garden");
    until("a project's page", || app.shell.project_page.root.is_mapped()).await;
    if app.cards_shown().is_some() {
        fail("nobody looks at a chat behind a page");
    }

    // ---- one that the answer forgot ----
    app.open_chat("chat-week", true);
    until("a chat", || idle(&app)).await;
    say(&app, "make a live card");
    until("it stands under the work, once", || idle(&app) && has_text(&page, "Checks") && line(&app).contains("1 hr ago")).await;
    pause(500).await;
    if top(&app, "Checks") > top(&app, "Done. The card is in this chat.") || all::<gtk::Label>(&page).iter().filter(|l| l.is_mapped() && l.text() == "Checks" && l.has_css_class("plate-title")).count() != 1 {
        fail("once, and over the answer");
    }
    shot(&app, &dir, "chatcard-loose").await;
    // The server says that it was made again: then it was not forgotten.
    let look = || json!({"type": "stat", "label": "Open", "value": 3});
    app.chat_card_pushed(&reading("chat-week", "wgt_old", "Checks", look(), json!({"state": "off", "reason": "replaced", "error": "Newer live cards took its place. Switch it on to go on."})));
    until("it is gone", || label(&page, "Checks").is_none()).await;
    app.chat_card_pushed(&reading("chat-week", "wgt_old", "Checks", look(), json!({})));
    until("a person switched it on again", || label(&page, "Checks").is_some()).await;
    println!("walk done");
    app.end_session();
    std::process::exit(0);
}
