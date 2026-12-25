//! Cards that keep themselves up to date (`HEARTH_WALK=live`, with `HEARTH_FAKE_LIVE=1`): new values
//! come in place, the line says how fresh they are, and their list is one press away.

use hearth_core::layout::{Section, CHANGED};
use hearth_core::live as words;

use super::rich::all;
use super::*;

pub fn by_name(root: &gtk::Widget, name: &str) -> Option<gtk::Widget> {
    find(root, &|w| w.widget_name() == name)
}

pub fn press(root: &gtk::Widget, name: &str) {
    match by_name(root, name).and_downcast::<gtk::Button>() {
        Some(b) => b.emit_clicked(),
        None => fail(&format!("no button {name}")),
    }
}

/// The lines under the live cards, from the top: the words, and whether the dot is there.
pub fn lines(root: &gtk::Widget) -> Vec<(gtk::Button, String, bool)> {
    let of = |b: gtk::Button| {
        let text = all::<gtk::Label>(b.upcast_ref()).first().map(|l| l.text().to_string()).unwrap_or_default();
        let dot = find(b.upcast_ref(), &|w| w.has_css_class("dot") && w.is_visible()).is_some();
        (b, text, dot)
    };
    all::<gtk::Button>(root).into_iter().filter(|b| b.widget_name() == "live-line").map(of).collect()
}

pub fn says_now(root: &gtk::Widget) -> Vec<String> {
    lines(root).into_iter().map(|l| l.1).collect()
}

/// The one line under a card: how fresh it is, and who wrote it.
pub fn signed(age: &str) -> String {
    words::Line { words: age.to_owned(), warns: false }.signed().words
}

/// The number on the first card, as the layout has it.
fn used(app: &App) -> String {
    app.layouts.borrow().shown().and_then(|l| l.sections.first().map(|s| if let Section::Card { ui, .. } = s { format!("{:?}", ui.root) } else { String::new() })).unwrap_or_default()
}

pub async fn walk(app: Rc<App>, dir: String) {
    let base = pages::open(&app).await;
    drop(base);
    let _ = std::fs::create_dir_all(&dir);
    say(&app, "lay out live cards");
    let page: gtk::Widget = app.shell.pane.page().clone().upcast();
    until("the layout came", || idle(&app) && has_text(&page, CHANGED)).await;
    app.new_chat();
    let home = app.shell.pane.home.root.clone();
    let root: gtk::Widget = home.clone().upcast();
    until("Home is there", || home.is_mapped() && idle(&app)).await;
    pause(600).await;
    let want = ["Updated 5 min ago", "Updated 2 hr ago · The device did not answer", "Updated 2 min ago", "Switched off"].map(signed);
    if says_now(&root) != want || lines(&root).iter().map(|l| l.2).ne([false, true, false, false]) {
        fail(&format!("the lines under the cards: {:?}", says_now(&root)));
    }
    if has_text(&root, "Updated at some time") {
        fail("the server's own line is for apps that do not know live cards");
    }
    shot(&app, &dir, "live-home").await;
    let bar = home.vadjustment();
    bar.set_value(bar.upper());
    pause(200).await;
    shot(&app, &dir, "live-home-end").await;

    // ---- new values: in place, and nothing else happens ----
    bar.set_value(bar.upper().min(60.0));
    let own_color = || app.layouts.borrow().look().1.is_none();
    if own_color() {
        fail("the layout has a color");
    }
    app.set_accent("Blue");
    pause(700).await;
    let (first, at, before) = (lines(&root)[0].0.clone(), bar.value(), used(&app));
    first.grab_focus();
    first.emit_clicked();
    until("the line offers two things", || exists(first.upcast_ref(), words::REFRESH) && exists(first.upcast_ref(), words::TITLE)).await;
    pause(300).await;
    let menu = find(first.upcast_ref(), &|w| w.is::<gtk::Popover>()).unwrap_or_else(|| fail("no menu"));
    save_widget(&app, &menu, &dir, "live-menu");
    click(first.upcast_ref(), words::REFRESH);
    until("the new value is there", || says_now(&root)[0] == signed("Updated just now") && used(&app) != before).await;
    pause(300).await;
    if lines(&root)[0].0 != first || (bar.value() - at).abs() > 0.5 {
        fail("the card is the same one, and the page stands where it stood");
    }
    if !own_color() || exists(app.window.upcast_ref(), "Undo") && app.chat_gone.root.is_visible() {
        fail("new values are no new layout: the person's color stays, and there is no Undo");
    }
    app.set_accent("Teal");

    // ---- their list ----
    first.emit_clicked();
    until("the line leads to the list", || exists(first.upcast_ref(), words::TITLE)).await;
    click(first.upcast_ref(), words::TITLE);
    let list: gtk::Widget = app.settings.profiles.root.clone().upcast();
    until("the list", || app.settings_open() && has_text(&list, "A device, sensor.shed_warmth · Every 15 min") && has_text(&list, words::NOT_SHOWN)).await;
    pause(400).await;
    shot(&app, &dir, "live-list").await;
    if has_text(&list, "df --output") {
        fail("a script is shown on request");
    }
    press(&list, "live-wgt_disk");
    until("its script, exactly", || has_text(&list, "df --output=pcent / | tail -1 | tr -dc 0-9)\necho")).await;
    pause(300).await;
    shot(&app, &dir, "live-script").await;
    press(&list, "delete-wgt_disk");
    until("it asks first", || has_text(&list, words::DELETE) && !pressable(&list, "Delete")).await;
    until("and then it can be pressed", || pressable(&list, "Delete")).await;
    shot(&app, &dir, "live-delete").await;
    click(&list, "Cancel");
    until("nothing happened", || !has_text(&list, words::DELETE)).await;
    let switch = by_name(&list, "switch-wgt_mail").and_downcast::<gtk::Switch>().unwrap_or_else(|| fail("no switch"));
    switch.set_active(true);
    until("it is on again", || by_name(&list, "age-wgt_mail").is_some_and(|a| has_text(&a, "Updated just now"))).await;
    press(&list, "live-wgt_graph");
    until("the graph's row is open", || by_name(&list, "delete-wgt_graph").is_some()).await;
    press(&list, "delete-wgt_graph");
    until("it can be deleted", || pressable(&list, "Delete")).await;
    click(&list, "Delete");
    until("it is gone from the list", || by_name(&list, "live-wgt_graph").is_none()).await;
    app.settings_back();
    until("Back leads to Home again", || !app.settings_open() && home.is_mapped()).await;
    until("a card without its widget says so", || has_text(&root, "no longer kept") && lines(&root).len() == 3).await;
    bar.set_value(0.0);
    pause(900).await;
    shot(&app, &dir, "live-removed").await;

    // ---- from Settings ----
    app.open_settings();
    until("Settings is open", || app.settings_open()).await;
    app.settings.profile_rows[0].0.emit_clicked();
    until("the profiles", || by_name(&list, "personal").is_some()).await;
    press(&list, "personal");
    until("the profile has the row", || by_name(&list, "live").is_some()).await;
    pause(300).await;
    shot(&app, &dir, "live-row").await;
    press(&list, "live");
    until("the list again", || by_name(&list, "live-wgt_disk").is_some()).await;
    app.settings_back();
    until("Back leads to the profile", || by_name(&list, "live").is_some()).await;
    app.close_settings();

    app.refresh_live("wgt_mail");
    until("too soon after the last time", || has_text(app.window.upcast_ref(), "read a moment ago")).await;
    app.chat_gone.root.set_visible(false);

    // ---- no connection: the age is honest ----
    app.session.borrow().as_ref().iter().for_each(|s| s.link.shutdown());
    until("the line says it", || says_now(&root).first().is_some_and(|l| l.starts_with("Not connected · Updated")) && lines(&root)[0].2).await;
    pause(300).await;
    shot(&app, &dir, "live-offline").await;
    println!("walk done");
    app.end_session();
    std::process::exit(0);
}
