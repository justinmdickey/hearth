//! The very first start (`HEARTH_WALK=first`), without `HEARTH_DEV_SERVER`: the app as it is
//! installed, with its own settings file and the real keyring, both of which `shots.sh` makes new
//! and private. `first-again` is the next start; `first-no-keyring` a system that has none.
//! The server is in `HEARTH_FIRST_SERVER`, a pretend one on this machine.

use std::path::Path;
use std::rc::Rc;

use adw::prelude::*;
use hearth_core::secrets;

use super::super::{rt, App};
use super::{click, fail, has_text, idle, last_answer, pause, pressable, shot, until};
use crate::settings::Settings;

const TYPED: &str = "half a sentence";

fn given(name: &str) -> String {
    std::env::var(name).ok().filter(|v| !v.is_empty()).unwrap_or_else(|| fail(&format!("{name} is not set")))
}

/// Whether a file under `dir` has `words` in it.
fn on_disk(dir: &Path, words: &str) -> bool {
    std::fs::read_dir(dir).into_iter().flatten().flatten().any(|e| {
        let path = e.path();
        if path.is_dir() {
            on_disk(&path, words)
        } else {
            std::fs::read(&path).is_ok_and(|b| b.windows(words.len()).any(|w| w == words.as_bytes()))
        }
    })
}

pub(super) async fn walk(app: Rc<App>, dir: String, which: String) {
    if app.dev.is_some() {
        fail("this walk is of the app without HEARTH_DEV_SERVER");
    }
    let (server, token) = (given("HEARTH_FIRST_SERVER"), given("HEARTH_FIRST_TOKEN"));
    // Only ever a server on this machine: the settings and the keyring it writes to are real ones.
    if !server.starts_with("http://127.0.0.1:") {
        fail("HEARTH_FIRST_SERVER is not on this machine");
    }
    let _ = std::fs::create_dir_all(&dir);
    if which == "first-again" {
        again(&app, &dir, &server).await;
    } else {
        first(&app, &dir, &server, &token, which == "first").await;
    }
    println!("walk done");
    // As the person closes it: what was typed is kept on the way out.
    app.window.close();
}

fn chats_are_there(app: &Rc<App>) -> bool {
    app.session.borrow().as_ref().is_some_and(|s| s.chats.len() >= 3) && idle(app) && last_answer(app).is_some()
}

async fn first(app: &Rc<App>, dir: &str, server: &str, token: &str, keyring: bool) {
    let root: gtk::Widget = app.window.clone().upcast();
    if Settings::load() != Settings::default() || !app.connect.address_text().is_empty() {
        fail("this is not a clean profile");
    }
    until("the first screen asks for the address, with the keyboard in it", || pressable(&root, "Connect") && app.connect.in_address()).await;
    shot(app, dir, if keyring { "first-1-empty" } else { "first-no-keyring-1" }).await;
    // Every way to get it wrong says what is wrong, and stays here.
    let says = |address: &'static str, given: &'static str, words: &'static str| {
        let root = root.clone();
        async move {
            app.connect.fill(address, given);
            click(&root, "Connect");
            until(words, || has_text(&root, words) && pressable(&root, "Connect") && app.session.borrow().is_none()).await;
        }
    };
    if keyring {
        says("", "", "That address does not look right").await;
        says("127.0.0.1:9", "", "Enter the token from your server").await;
        says("http://127.0.0.1:9", "a-token", "Can\u{2019}t reach the server").await;
        app.connect.fill(server, "a-wrong-token");
        click(&root, "Connect");
        until("a wrong token is refused", || has_text(&root, "The server did not accept the token") && pressable(&root, "Connect")).await;
        shot(app, dir, "first-2-refused").await;
    }
    app.connect.fill(server, token);
    click(&root, "Connect");
    if !keyring {
        until("without a keyring it offers this session only", || app.connect.offering_session_only() && app.session.borrow().is_none()).await;
        shot(app, dir, "first-no-keyring-2").await;
        click(&root, "Connect for this session");
    }
    until("the chats are there", || chats_are_there(app)).await;
    shot(app, dir, if keyring { "first-3-connected" } else { "first-no-keyring-3" }).await;
    app.set_accent("Teal");
    app.shell.pane.set_text(TYPED);
    pause(1500).await;
    let saved = Settings::load();
    if saved.server != server || saved.accent != "Teal" {
        fail(&format!("the address and the color are saved: {saved:?}"));
    }
    for place in [dirs::config_dir(), dirs::cache_dir()].into_iter().flatten() {
        if on_disk(&place, token) {
            fail("the token is in a file");
        }
    }
    println!("check ok: the token is in no file of the app's");
}

async fn again(app: &Rc<App>, dir: &str, server: &str) {
    app.resume().await;
    until("the next start connects by itself", || chats_are_there(app)).await;
    until("what was typed is still there, and the color", || app.shell.pane.text() == TYPED && Settings::load().accent == "Teal").await;
    shot(app, dir, "first-4-again").await;
    app.disconnect();
    until("Disconnect goes back to the first screen, with the address", || app.session.borrow().is_none() && app.connect.address_text() == server && !app.connect.in_address()).await;
    for _ in 0..20 {
        let key = server.to_owned();
        if rt::net(async move { secrets::load_token(&key).await }).await == Ok(None) {
            println!("check ok: and the keyring has forgotten the token");
            return;
        }
        pause(200).await;
    }
    fail("the token is still in the keyring");
}
