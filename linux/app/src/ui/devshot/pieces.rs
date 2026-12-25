//! The newer parts of a layout (`HEARTH_WALK=pieces`): a picture of each reply of the pretend
//! server's "Plans and figures" chat, and that what the person sets moves what follows it.

use super::rich::{all, button, card, show};
use super::sizes::out_of_reach;
use super::*;

const NAMES: [&str; 12] = ["workout", "budget", "garden", "tip", "vacuums", "running", "planets", "heatpump", "controls", "fits", "moments", "asked"];

pub async fn walk(app: Rc<App>, dir: String) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    let _ = std::fs::create_dir_all(&dir);
    // Seconds are counted only where things may move.
    let settings = gtk::Settings::default().unwrap();
    settings.set_gtk_enable_animations(true);
    app.connect.fill(&server, &token);
    app.connect_with(server, token).await;
    until("the list arrives", || app.session.borrow().as_ref().is_some_and(|s| s.chats.iter().any(|c| c.id == "chat-pieces"))).await;
    app.open_chat("chat-pieces", true);
    until("every reply is drawn", || idle(&app) && app.shell.pane.answers().len() == NAMES.len()).await;
    pause(600).await;
    let answers = app.shell.pane.answers();
    let of = |name: &str| answers[NAMES.iter().position(|n| *n == name).unwrap()].clone();
    for (name, w) in NAMES.iter().zip(&answers) {
        // Nothing is shown as the code it was written in, and no formula is left standing.
        for raw in ["\"type\"", "{round(", "could not be drawn"] {
            if has_text(w, raw) {
                fail(&format!("{name} shows {raw:?}"));
            }
        }
        // A drawing is as high as its width asks for.
        if all::<gtk::Widget>(w).iter().any(|c| c.type_().name() == "HearthCanvas" && c.is_mapped() && c.width() > 0 && c.height() == 0) {
            fail(&format!("{name} has a drawing without a height"));
        }
        card(&app, &dir, name, w).await;
    }
    let out = out_of_reach(&app);
    if !out.is_empty() {
        fail(&format!("outside the window: {}", out.join("; ")));
    }
    println!("check ok: every reply is drawn inside the window");

    // ---- a tone behind the last column is a color, sides are read by name, piles share one scale ----
    let fits = of("fits");
    for t in ["1.9 kg", "Pitch time", "15 min"] {
        if !has_text(&fits, t) {
            fail(&format!("the tents miss {t:?}"));
        }
    }
    if all::<gtk::Label>(&fits).iter().any(|l| ["good", "warn", "bad"].contains(&l.text().as_str())) {
        fail("a tone is shown as a word");
    }
    if !all::<gtk::Label>(&fits).iter().any(|l| l.text() == "1.9 kg" && l.has_css_class("good-text")) {
        fail("the tone of a row does not color its last cell");
    }
    println!("check ok: extra cells, named sides and piles are read");

    // ---- a figure that counts down, in sight and not ----
    let moments = of("moments");
    if !has_text(&moments, " days") || !has_text(&moments, "2 h 1") || !has_text(&moments, "Ended 5 min ago") {
        fail("the moments are not counted down to");
    }
    let page = moments.ancestor(gtk::ScrolledWindow::static_type()).and_downcast::<gtk::ScrolledWindow>().unwrap_or_else(|| fail("the replies are on no page"));
    let ticking = all::<gtk::Label>(&moments).into_iter().find(|l| l.text().len() == 4 && l.text().contains(':')).unwrap_or_else(|| fail("no clock"));
    let clock = || ticking.text().to_string();
    let bar = page.vadjustment();
    show(&app, ticking.upcast_ref());
    pause(300).await;
    let first = clock();
    until("it counts by itself", || clock() != first).await;
    bar.set_value(0.0);
    pause(1500).await;
    let hidden = clock();
    pause(2200).await;
    if clock() != hidden {
        fail("a figure out of sight still counts");
    }
    show(&app, ticking.upcast_ref());
    until("it is right again when it is back", || clock() != hidden).await;
    settings.set_gtk_enable_animations(false);
    println!("check ok: a figure counts down while it is in sight, and only then");

    // ---- a rate picked: the three figures follow ----
    let tip = of("tip");
    if !has_text(&tip, "$33.98") || !has_text(&tip, "$15.55") {
        fail("the tip does not start at 18%");
    }
    button(&tip, "20").emit_clicked();
    until("the figures follow the rate", || has_text(&tip, "$34.56") && has_text(&tip, "$17.28") && !has_text(&tip, "$33.98")).await;
    card(&app, &dir, "tip-20", &tip).await;
    println!("check ok: a picked value moves its figures");

    // ---- a slider, a switch and a pick together ----
    let run = of("controls");
    if !has_text(&run, "60") || !has_text(&run, "10 km") {
        fail("the run does not start at 10 km and 60 minutes");
    }
    let scale = all::<gtk::Scale>(&run).pop().unwrap_or_else(|| fail("no slider"));
    scale.set_value(20.2);
    until("the distance stops on a whole km", || has_text(&run, "20 km") && has_text(&run, "120")).await;
    let switch = all::<gtk::Switch>(&run).pop().unwrap_or_else(|| fail("no switch"));
    switch.set_active(true);
    until("the hills add a tenth", || has_text(&run, "132") && has_text(&run, "1 L")).await;
    button(&run, "5 min").emit_clicked();
    until("the pace is picked", || has_text(&run, "110")).await;
    println!("check ok: a slider, a switch and a pick move what follows them");

    // ---- a countdown, a tick and what is covered ----
    button(&run, "Start").emit_clicked();
    until("it counts down", || has_text(&run, "1:28") || has_text(&run, "1:27")).await;
    button(&run, "Pause").emit_clicked();
    frames(&app, 2).await;
    if all::<gtk::Button>(&run).iter().any(|b| b.label().as_deref() == Some("Pause")) {
        fail("a paused countdown still offers Pause");
    }
    let ticks = all::<gtk::CheckButton>(&run);
    if ticks.len() != 3 {
        fail(&format!("{} boxes to tick, not 3", ticks.len()));
    }
    ticks[0].set_active(true);
    if has_text(&run, "42.2 km") {
        fail("an answer to recall is shown before it is asked for");
    }
    button(&run, "Show").emit_clicked();
    until("the answer is shown", || has_text(&run, "42.2 km")).await;
    card(&app, &dir, "controls-set", &run).await;
    println!("check ok: a countdown runs and stops, a list is ticked, an answer is uncovered");

    // ---- another chat and back: what was set is still set ----
    app.new_chat();
    until("an empty chat", || idle(&app) && app.shell.pane.answers().is_empty()).await;
    app.open_chat("chat-pieces", true);
    until("the replies again", || idle(&app) && app.shell.pane.answers().len() == NAMES.len()).await;
    pause(400).await;
    let again = app.shell.pane.answers();
    let run = again[8].clone();
    if !has_text(&run, "20 km") || !has_text(&run, "110") || !has_text(&again[3], "$34.56") || !has_text(&run, "42.2 km") {
        fail("what was set is forgotten when the chat is opened again");
    }
    if !all::<gtk::CheckButton>(&run).first().is_some_and(|b| b.is_active()) {
        fail("the tick is forgotten");
    }
    println!("check ok: what was set is kept");
    println!("walk ok: pieces");
    println!("walk done");
    std::process::exit(0);
}
