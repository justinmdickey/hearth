//! The walk over everything a reply can draw (`HEARTH_WALK=rich`): a picture of each reply of
//! the pretend server's "Cards and charts" chat, and what presses, forms and devices do.

use super::sizes::out_of_reach;
use super::*;
use crate::style;

const NAMES: [&str; 20] = ["card", "table", "bars", "line", "choices", "form", "weather", "map", "timeline", "steps", "diff", "pictures", "audio", "device", "calc", "layout", "words", "dashboard", "board", "broken"];

/// A picture of one answer, however tall, on the page's own background.
async fn card(app: &App, dir: &str, name: &str, w: &gtk::Widget) {
    // Only what has been laid out can be drawn: look at it first.
    show(app, w);
    frames(app, 3).await;
    for _ in 0..12 {
        let snap = gtk::Snapshot::new();
        let (width, height) = (w.width() as f32, w.height() as f32);
        let bg = style::palette(adw::StyleManager::default().is_dark()).bg;
        snap.append_color(&gtk::gdk::RGBA::parse(bg).unwrap(), &gtk::graphene::Rect::new(0.0, 0.0, width + 32.0, height + 32.0));
        snap.translate(&gtk::graphene::Point::new(16.0, 16.0));
        gtk::WidgetPaintable::new(Some(w)).snapshot(&snap, width.into(), height.into());
        if let (Some(node), Some(renderer), true) = (snap.to_node(), app.window.renderer(), width > 0.0) {
            if renderer.render_texture(&node, None).save_to_png(format!("{dir}/{name}.png")).is_ok() {
                println!("shot: {dir}/{name}.png");
                return;
            }
        }
        frames(app, 1).await;
    }
    fail(&format!("no picture for {name}"));
}

/// Scrolls the page to an answer.
fn show(app: &App, w: &gtk::Widget) {
    let page = w.ancestor(gtk::Viewport::static_type()).and_then(|v| v.first_child());
    if let Some(b) = page.and_then(|p| w.compute_bounds(&p)) {
        app.shell.pane.scroll_to(f64::from(b.y()) - 40.0);
    }
}

/// The words of the person's newest message, as they were sent.
fn last_said(app: &App) -> String {
    let view = app.shell.pane.current();
    let said = view.iter().flat_map(|v| v.items.iter().rev()).find_map(|i| match &i.block {
        Block::User { text, .. } => Some(text.clone()),
        _ => None,
    });
    said.unwrap_or_default()
}

/// How many messages the person has in the open chat.
fn said_count(app: &App) -> usize {
    app.shell.pane.current().map_or(0, |v| v.items.iter().filter(|i| matches!(i.block, Block::User { .. })).count() + v.outbox.len())
}

fn all<T: IsA<gtk::Widget>>(root: &gtk::Widget) -> Vec<T> {
    fn look<T: IsA<gtk::Widget>>(w: &gtk::Widget, found: &mut Vec<T>) {
        if let Some(t) = w.downcast_ref::<T>() {
            found.push(t.clone());
        }
        let mut child = w.first_child();
        while let Some(c) = child {
            look(&c, found);
            child = c.next_sibling();
        }
    }
    let mut found = Vec::new();
    look(root, &mut found);
    found
}

/// A button by the name a screen reader hears, or by the words in it.
fn button(root: &gtk::Widget, words: &str) -> gtk::Button {
    let has = |b: &gtk::Button| b.label().as_deref() == Some(words) || all::<gtk::Label>(b.upcast_ref()).iter().any(|l| l.text() == words) || b.tooltip_text().as_deref() == Some(words);
    all::<gtk::Button>(root).into_iter().find(has).unwrap_or_else(|| fail(&format!("no button \"{words}\"")))
}

/// What cards remember, on disk: against the pretend server it is otherwise kept in memory only.
fn kept(dir: &str, app: &App) -> hearth_core::rich_store::RichStore {
    let server = app.dev.as_ref().map(|d| d.0.clone()).unwrap_or_default();
    hearth_core::rich_store::RichStore::open(Some(std::path::Path::new(dir).join("kept")), &server)
}

async fn ask(app: &App, name: &str) -> gtk::Widget {
    let before = app.shell.pane.answers().len();
    say(app, &format!("Show {name}"));
    until(&format!("{name} is written"), || idle(app) && app.shell.pane.answers().len() > before && last_answer(app).is_some_and(|a| a.1 == Ending::End)).await;
    frames(app, 2).await;
    app.shell.pane.answers().pop().unwrap()
}

fn newest(app: &App) -> gtk::Widget {
    app.shell.pane.answers().pop().unwrap_or_else(|| fail("no answer on the page"))
}

pub async fn walk(app: Rc<App>, dir: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    let _ = std::fs::create_dir_all(&dir);
    let _ = std::fs::remove_dir_all(format!("{dir}/kept"));
    let saved = std::path::PathBuf::from(&dir).join("saved");
    let _ = std::fs::create_dir_all(&saved);
    let env = app.shell.pane.rich.clone();
    env.dev.replace(Some(saved.clone()));
    app.shell.pane.set_window(100);
    app.connect.fill(&server, &token);
    app.connect_with(server, token).await;
    until("the list arrives", || app.session.borrow().as_ref().is_some_and(|s| s.chats.iter().any(|c| c.id == "chat-rich"))).await;
    app.new_chat();
    until("an empty chat", || idle(&app) && app.shell.pane.answers().is_empty()).await;
    env.start(kept(&dir, &app));
    app.open_chat("chat-rich", true);
    until("every reply is drawn", || idle(&app) && app.shell.pane.answers().len() == NAMES.len()).await;
    let answers = app.shell.pane.answers();
    let of = |name: &str| answers[NAMES.iter().position(|n| *n == name).unwrap()].clone();
    until("the devices are read", || has_text(&of("device"), "Desk lamp") && has_text(&of("device"), "View only (safety)")).await;
    until("the picture is there", || find(&of("pictures"), &|w| w.has_css_class("picture-open") && w.height() > 100).is_some() && has_text(&of("pictures"), "Not there")).await;
    for (name, w) in NAMES.iter().zip(&answers) {
        card(&app, &dir, name, w).await;
    }
    if !has_text(&of("words"), "7 garden plans on the shelf") || has_text(&of("words"), "\"type\"") {
        fail("a layout on one line that starts with words is shown as code");
    }
    let wrong = |at: &str| {
        let out = out_of_reach(&app);
        if !out.is_empty() {
            fail(&format!("{at}: outside the window: {}", out.join("; ")));
        }
        println!("check ok: {at}: everything is inside the window");
    };
    wrong("100%");
    let root: &gtk::Widget = app.window.upcast_ref();

    // Reading: sort, hover by keys, open what is folded, links.
    let table = of("table");
    button(&table, "Days").emit_clicked();
    frames(&app, 2).await;
    card(&app, &dir, "table-sorted", &table).await;
    if !has_text(&table, "Days ↑") {
        fail("the table does not say how it is sorted");
    }
    let chart = of("line");
    let canvas = find(&chart, &|w| w.type_().name() == "HearthCanvas" && w.is_focusable()).unwrap_or_else(|| fail("no chart"));
    let keys = canvas.observe_controllers();
    for c in (0..keys.n_items()).filter_map(|i| keys.item(i)).filter_map(|c| c.downcast::<gtk::EventControllerKey>().ok()) {
        use gtk::glib::translate::IntoGlib;
        for _ in 0..3 {
            c.emit_by_name::<bool>("key-pressed", &[&gtk::gdk::Key::Right.into_glib(), &0u32, &gtk::gdk::ModifierType::empty()]);
        }
    }
    card(&app, &dir, "line-picked", &chart).await;
    let more = of("steps");
    button(&more, "How it works").emit_clicked();
    button(&more, "Next").emit_clicked();
    frames(&app, 2).await;
    card(&app, &dir, "steps-open", &more).await;
    if !has_text(&more, "Step 2 of 3") || !has_text(&more, "sand") {
        fail("steps and details do not open");
    }
    button(&of("diff"), "Field guide to birds").emit_clicked();
    button(&of("map"), "Open in Maps").emit_clicked();
    let opened = env.opened.borrow().clone();
    if opened.first().map(String::as_str) != Some("https://example.com/birds") || !opened.get(1).is_some_and(|u| u.starts_with("https://www.google.com/maps/")) {
        fail(&format!("the wrong pages open: {opened:?}"));
    }
    println!("check ok: links go through one door");
    button(&of("pictures"), "Save walk.txt").emit_clicked();
    until("a file is saved and says so", || has_text(&of("pictures"), "Saved to Downloads") && saved.join("walk.txt").is_file()).await;
    // The sound: headless there may be nothing to play it with, and then it says so.
    let sound = of("audio");
    all::<gtk::Button>(&sound)[0].emit_clicked();
    until("the sound plays or says why not", || has_text(&sound, "/ 0:02") || has_text(&sound, "play")).await;
    card(&app, &dir, "audio-pressed", &sound).await;

    // A list that is ticked stays ticked, on the server.
    let ticks = all::<gtk::ToggleButton>(&of("card"));
    ticks[1].emit_clicked();
    frames(&app, 3).await;

    // Devices: one press is one call, and the card shows what the server says after it.
    let devices = of("device");
    all::<gtk::Switch>(&devices)[0].set_active(false);
    until("the lamp is off", || has_text(&devices, "Off")).await;
    all::<gtk::Scale>(&devices)[0].set_value(35.0);
    all::<gtk::Switch>(&devices)[0].set_active(true);
    until("the lamp is on", || has_text(&devices, "On, ")).await;
    all::<gtk::Scale>(&devices)[0].set_value(33.0);
    until("the slider goes in steps, once it rests", || has_text(&devices, "On, 35%")).await;
    all::<gtk::Button>(&devices).into_iter().filter(|b| b.label().as_deref() == Some("+")).for_each(|b| b.emit_clicked());
    until("the heating is up", || has_text(&devices, "Heating to 21°")).await;
    card(&app, &dir, "device-acted", &devices).await;

    // Larger: everything still fits, or scrolls inside itself.
    app.set_size(150);
    frames(&app, 4).await;
    for name in ["table", "bars", "form", "weather", "layout", "dashboard", "board"] {
        card(&app, &dir, &format!("{name}-150"), &of(name)).await;
    }
    wrong("150%");
    app.set_size(crate::ui::scale::DEFAULT);
    frames(&app, 3).await;
    until("the size is no longer shown", || !app.size_note.is_mapped() || app.size_note.opacity() == 0.0).await;
    for name in ["dashboard", "bars", "device", "form"] {
        // Twice: rows above get their height once they have been near.
        for _ in 0..2 {
            show(&app, &of(name));
            frames(&app, 2).await;
        }
        shot(&app, &dir, &format!("window-{name}")).await;
    }

    // Answering, in a chat of its own.
    app.new_chat();
    until("a new chat opens", || idle(&app) && app.shell.pane.answers().is_empty()).await;
    let q = ask(&app, "choices").await;
    let n = said_count(&app);
    let ridge = button(&q, "Ridge walk");
    ridge.emit_clicked();
    ridge.emit_clicked();
    button(&q, "Lake loop").emit_clicked();
    until("the choice is sent once", || idle(&app) && last_said(&app) == "Ridge walk" && said_count(&app) == n + 1).await;
    if ridge.is_sensitive() || !ridge.has_css_class("on") || !button(&q, "Lake loop").has_css_class("off") {
        fail("an answered question does not look answered");
    }
    card(&app, &dir, "choices-answered", &q).await;

    let f = ask(&app, "form").await;
    let submit = button(&f, "Plan it");
    until("the form can be filled in once it is stored", || all::<gtk::Entry>(&f)[0].is_sensitive()).await;
    if button(&f, "Plan it").is_sensitive() {
        fail("a form without its required field can be sent");
    }
    all::<gtk::Entry>(&f)[0].set_text("Lake \"weekend\"");
    button(&f, "Fast").emit_clicked();
    button(&f, "Guide").emit_clicked();
    button(&f, "Breakfast").emit_clicked();
    all::<gtk::Switch>(&f)[0].set_active(true);
    // What is typed is still there after another chat.
    let here = app.session.borrow().as_ref().and_then(|s| s.open_id.clone()).unwrap_or_default();
    let _ = std::fs::write(format!("{dir}/kept/chat"), &here);
    let again = |id: String| {
        let app = app.clone();
        async move {
            app.open_chat("chat-rich", true);
            until("another chat", || idle(&app) && app.shell.pane.answers().len() == NAMES.len()).await;
            app.open_chat(&id, true);
            until("and back", || idle(&app) && app.shell.pane.answers().len() < NAMES.len() && !app.shell.pane.answers().is_empty()).await;
            frames(&app, 3).await;
        }
    };
    drop(submit);
    again(here.clone()).await;
    let f = newest(&app);
    if all::<gtk::Entry>(&f)[0].text() != "Lake \"weekend\"" || !button(&f, "Fast").has_css_class("on") {
        fail("what was typed in a form is lost");
    }
    println!("check ok: a half filled form is kept");
    card(&app, &dir, "form-filled", &f).await;
    let n = said_count(&app);
    let submit = button(&f, "Plan it");
    submit.emit_clicked();
    submit.emit_clicked();
    until("the form is sent once", || idle(&app) && last_said(&app).starts_with("Trip details submitted:") && said_count(&app) == n + 1).await;
    let said = last_said(&app);
    if !said.contains("\"name\":\"Lake \\\"weekend\\\"\"") || !said.contains("\"extras\":[\"Breakfast\",\"Guide\"]") || !said.contains("\"pets\":true") {
        fail(&format!("the form says something else: {said}"));
    }
    let answered = |f: &gtk::Widget| has_text(f, "Sent") && !all::<gtk::Entry>(f)[0].is_sensitive() && all::<gtk::Entry>(f)[0].text() == "Lake \"weekend\"";
    until("the form shows what was sent", || answered(&f)).await;
    if has_text(root, "\"hearth\"") {
        fail("the answer's data is shown as text");
    }
    again(here.clone()).await;
    let count = app.shell.pane.answers().len();
    let f = app.shell.pane.answers()[count - 2].clone();
    if !answered(&f) || all::<gtk::Button>(&f).iter().any(|b| b.label().as_deref() == Some("Plan it")) {
        fail("an answered form can be sent again after the chat is opened again");
    }
    println!("check ok: an answered form stays answered");
    shot(&app, &dir, "window-form-sent").await;

    let l = ask(&app, "layout").await;
    let n = said_count(&app);
    until("the layout's question can be answered", || button(&l, "Large").is_sensitive()).await;
    if button(&l, "Send").is_sensitive() {
        fail("nothing is picked and it can be sent");
    }
    button(&l, "Large").emit_clicked();
    button(&l, "Small").emit_clicked();
    button(&l, "Large").emit_clicked();
    button(&l, "Costs").emit_clicked();
    button(&l, "More").emit_clicked();
    frames(&app, 2).await;
    if !has_text(&l, "a loaf") || !has_text(&l, "Hidden until opened") {
        fail("a tab or a section does not open");
    }
    card(&app, &dir, "layout-open", &l).await;
    button(&l, "Send").emit_clicked();
    button(&l, "Bake it").emit_clicked();
    until("the layout's answer is sent once", || idle(&app) && last_said(&app).starts_with("Small\n") && last_said(&app).contains("\"choice\":[1]") && said_count(&app) == n + 1).await;
    if button(&l, "Bake it").is_sensitive() || !button(&l, "Small").has_css_class("on") || button(&l, "Send").is_visible() {
        fail("an answered layout does not look answered");
    }
    let b = ask(&app, "board").await;
    button(&b, "Ship it").emit_clicked();
    until("a ready item sends its own words", || idle(&app) && last_said(&app) == "Ship Recipe box 1.4.0").await;

    // Subagents.
    say(&app, "Ask three helpers");
    until("the subagents are cards", || idle(&app) && has_text(root, "Measuring the second bed") && has_text(root, "Failed · 0:41") && has_text(root, "2:14")).await;
    button(root, "Show result").emit_clicked();
    shot(&app, &dir, "window-subagents").await;
    if !has_text(root, "Four beds") {
        fail("a subagent's result does not open");
    }
    button(root, "Retry").emit_clicked();
    until("Retry asks for the same again", || idle(&app) && last_said(&app) == "Check the links").await;

    // The Work profile has no house.
    app.open_chat("chat-rich", true);
    until("the ticked list comes back ticked", || idle(&app) && app.shell.pane.answers().first().is_some_and(|a| all::<gtk::ToggleButton>(a).get(1).is_some_and(|t| t.has_css_class("on")))).await;
    env.devices.set(false);
    let devices = app.shell.pane.answers()[NAMES.iter().position(|n| *n == "device").unwrap()].clone();
    button(&devices, "Refresh").emit_clicked();
    until("no devices for the Work profile", || has_text(&devices, "Devices aren't available")).await;
    card(&app, &dir, "device-none", &devices).await;
    println!("the walk is done");
    std::process::exit(0);
}

/// After `walk`, in a new process with the same folders and server: what was answered still
/// looks answered, with what was sent.
pub async fn again(app: Rc<App>, dir: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    app.shell.pane.set_window(100);
    app.connect.fill(&server, &token);
    app.connect_with(server, token).await;
    let id = std::fs::read_to_string(format!("{dir}/kept/chat")).unwrap_or_else(|_| fail("the first walk has not run"));
    until("the list arrives", || app.session.borrow().as_ref().is_some_and(|s| s.chats.iter().any(|c| c.id == id))).await;
    app.new_chat();
    until("an empty chat", || idle(&app) && app.shell.pane.answers().is_empty()).await;
    app.shell.pane.rich.start(kept(&dir, &app));
    app.open_chat(&id, true);
    until("the answered chat opens", || idle(&app) && app.shell.pane.answers().len() >= 8).await;
    frames(&app, 3).await;
    let root: &gtk::Widget = app.window.upcast_ref();
    let on = |words: &str| button(root, words).has_css_class("on") && !button(root, words).is_sensitive();
    if !on("Ridge walk") || !on("Small") || !on("Fast") || !on("Breakfast") || on("Bikes") {
        fail("an answer is forgotten after a restart");
    }
    let form = app.shell.pane.answers().into_iter().find(|a| !all::<gtk::Entry>(a).is_empty()).unwrap_or_else(|| fail("no form"));
    let name = all::<gtk::Entry>(&form)[0].clone();
    if name.text() != "Lake \"weekend\"" || name.is_sensitive() || !has_text(&form, "Sent") || exists(&form, "Plan it") {
        fail("a sent form is forgotten after a restart");
    }
    card(&app, &dir, "form-after-restart", &form).await;
    println!("check ok: answers are still there after a restart");
    std::process::exit(0);
}
