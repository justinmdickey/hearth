//! The walk over files on a message (`HEARTH_WALK=attach`): the menu of the +, files above the
//! words while they go up, stop and are tried again, a chat left meanwhile, the sent message,
//! and a message that comes back.

use std::path::{Path, PathBuf};

use super::rich::{all, button};
use super::*;

pub(super) fn make(dir: &Path, name: &str, size: usize) -> PathBuf {
    let path = dir.join(name);
    let bytes: Vec<u8> = (0..size).map(|i| (i % 251) as u8).collect();
    std::fs::write(&path, bytes).unwrap_or_else(|e| fail(&format!("cannot write {name}: {e}")));
    path
}

/// The files as the box says them: name and line.
pub(super) fn chips(app: &App) -> Vec<(String, String)> {
    let shown = all::<gtk::Box>(app.shell.pane.tray.root.upcast_ref());
    shown.iter().filter(|b| b.has_css_class("file-chip")).map(|b| all::<gtk::Label>(b.upcast_ref())).map(|l| (l[0].text().to_string(), l[1].text().to_string())).collect()
}

/// What a drop does with files: the same call.
pub(super) fn drop_on(app: &App, paths: &[&PathBuf]) {
    let files: Vec<gtk::gio::File> = paths.iter().map(gtk::gio::File::for_path).collect();
    if !app.shell.pane.add_files(&gtk::gdk::FileList::from_array(&files)) {
        fail("the chat takes no files");
    }
}

pub async fn walk(app: Rc<App>, dir: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    let _ = std::fs::create_dir_all(&dir);
    app.connect.fill(&server, &token);
    app.connect_with(server, token).await;
    until("connected", || app.session.borrow().as_ref().is_some_and(|s| !s.chats.is_empty()) && idle(&app)).await;
    app.open_chat("chat-week", true);
    until("the chat of the week is open", || idle(&app)).await;
    let pane = app.shell.pane.clone();
    let env = pane.rich.clone();
    let saved = Path::new(&dir).join("saved");
    let _ = std::fs::create_dir_all(&saved);
    env.dev.replace(Some(saved.clone()));
    let from = Path::new(&dir).join("files");
    let _ = std::fs::create_dir_all(from.join("Photos"));
    let map = make(&from, "Trail map.pdf", 2_500_000);
    let costs = make(&from, "Costs of the autumn walk, all of them.csv", 18_400);
    let slow = make(&from, "slow film.mov", 2_900_000);
    let stuck = make(&from, "stuck notes.txt", 900);
    let big = make(&from, "Big.zip", 3_200_000);
    let photo = from.join("Hut.png");
    let _ = std::fs::write(&photo, crate::ui::picture::sample_png(900, 600));

    // ---- the menu ----
    until("the server has said that it takes files", || pane.tray.offers()).await;
    let menu = pane.open_add().unwrap_or_else(|| fail("the + has no menu"));
    pause(300).await;
    let rows: Vec<String> = all::<gtk::Label>(menu.upcast_ref()).iter().map(|l| l.text().to_string()).collect();
    println!("the + offers {rows:?}");
    if rows.first().map(String::as_str) != Some("Photo") || !rows.iter().any(|r| r == "File") {
        fail("Photo and File are not in the menu");
    }
    shot(&app, &dir, "attach-menu").await;
    menu.popdown();
    pause(300).await;

    // ---- what cannot come ----
    drop_on(&app, &[&from.join("Photos")]);
    until("a folder says so", || pane.status_text().contains("Photos is a folder")).await;
    drop_on(&app, &[&big]);
    until("the limit is told", || pane.status_text().contains("Big.zip is 3.2 MB. The limit is 3.0 MB.")).await;

    // ---- up they go: a picture as a picture, the rest as files ----
    drop_on(&app, &[&photo, &map, &costs, &slow]);
    until("the files stand in the box", || chips(&app).len() == 3 && pane.pending_pictures() == 1).await;
    pane.set_text("What does the walk cost?");
    until("small ones are there", || chips(&app)[1].1 == "18 KB" && chips(&app)[0].1 == "2.5 MB").await;
    if !chips(&app)[2].1.starts_with("2.9 MB \u{b7} ") {
        fail(&format!("the slow one says {:?}", chips(&app)[2]));
    }
    shot(&app, &dir, "attach-going").await;
    pane.send();
    until("nothing goes without its files", || pane.status_text() == "Still uploading slow film.mov").await;
    if pane.text() != "What does the walk cost?" || pane.current().is_some_and(|v| !v.outbox.is_empty()) {
        fail("the message left");
    }
    drop_on(&app, &[&stuck]);
    until("a fourth is one too many", || pane.status_text() == "Up to 3 files on a message").await;

    // ---- another chat, and back ----
    app.open_chat("chat-lens", true);
    until("another chat has none of them", || idle(&app) && chips(&app).is_empty()).await;
    pause(3300).await;
    app.open_chat("chat-week", true);
    until("the slow one arrived meanwhile", || chips(&app).len() == 3 && chips(&app)[2].1 == "2.9 MB").await;
    button(pane.tray.root.upcast_ref(), "Remove slow film.mov").emit_clicked();
    drop_on(&app, &[&stuck]);
    until("one that stops says so", || chips(&app).len() == 3 && chips(&app)[2] == ("stuck notes.txt".to_owned(), "Upload stopped".to_owned())).await;
    shot(&app, &dir, "attach-stopped").await;
    pane.send();
    until("the message waits for it", || pane.status_text().starts_with("stuck notes.txt didn\u{2019}t upload.")).await;
    button(pane.tray.root.upcast_ref(), "Try stuck notes.txt again").emit_clicked();
    until("it goes at the second try", || pane.tray.holds_up().is_none()).await;

    // ---- on the message ----
    pane.send();
    until("the message is answered", || idle(&app) && chips(&app).is_empty() && pane.pending_pictures() == 0).await;
    let page = pane.page().clone();
    until("its files stand on it", || all::<gtk::Button>(page.upcast_ref()).iter().any(|b| b.tooltip_text().as_deref() == Some("Open Trail map.pdf"))).await;
    pause(300).await;
    shot(&app, &dir, "attach-sent").await;
    button(page.upcast_ref(), "Save Trail map.pdf").emit_clicked();
    let copy = saved.join("Trail map.pdf");
    until("it is saved", || std::fs::metadata(&copy).is_ok_and(|m| m.len() == 2_500_000) && has_text(page.upcast_ref(), "Saved to Downloads")).await;
    let opened = env.opened.borrow().len();
    button(page.upcast_ref(), "Open stuck notes.txt").emit_clicked();
    until("another program gets a copy", || env.opened.borrow().len() == opened + 1).await;
    let there = env.opened.borrow().last().cloned().unwrap_or_default();
    if !there.ends_with("/stuck notes.txt") || std::fs::read(&there).ok() != std::fs::read(&stuck).ok() {
        fail(&format!("what is opened is {there}"));
    }

    // ---- one that comes back ----
    drop_on(&app, &[&costs]);
    until("a file alone can go", || chips(&app).len() == 1 && pane.tray.holds_up().is_none()).await;
    pane.set_text("refuse this message");
    pane.send();
    until("the message comes back with its file", || pane.text() == "refuse this message" && chips(&app).len() == 1 && pane.tray.holds_up().is_none()).await;
    pane.set_text("");
    pane.send();
    until("the file goes without words", || idle(&app) && chips(&app).is_empty() && all::<gtk::Button>(page.upcast_ref()).iter().filter(|b| b.tooltip_text().is_some_and(|t| t.starts_with("Open Costs"))).count() == 2).await;
    pause(300).await;
    shot(&app, &dir, "attach-alone").await;
    println!("walk ok: files on a message");
    std::process::exit(0);
}
