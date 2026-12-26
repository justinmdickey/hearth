//! Replies that are answered in place (`HEARTH_WALK=acts`, the pretend server's "Things to answer"
//! chat): an order that is dragged, lists and tables that are changed, questions answered together,
//! values that go with a button, a chart whose series are hidden and a table that is filtered. The
//! second start (`acts-again`) finds what was sent, and what was changed but not sent.

use super::rich::{all, button, card, kept, show};
use super::sizes::out_of_reach;
use super::*;

const NAMES: [&str; 10] = ["order", "packing", "budget", "details", "questions", "chart", "bars", "cities", "ticks", "tune"];

async fn open(app: &Rc<App>, dir: &str) -> impl Fn(&str) -> gtk::Widget {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    app.connect.fill(&server, &token);
    app.connect_with(server, token).await;
    until("the list arrives", || app.session.borrow().as_ref().is_some_and(|s| s.chats.iter().any(|c| c.id == "chat-acts"))).await;
    app.new_chat();
    until("an empty chat", || idle(app) && app.shell.pane.answers().is_empty()).await;
    app.shell.pane.rich.start(kept(dir, app));
    app.open_chat("chat-acts", true);
    until("every reply is drawn", || idle(app) && app.shell.pane.answers().len() >= NAMES.len()).await;
    pause(600).await;
    let answers = app.shell.pane.answers();
    move |name: &str| answers[NAMES.iter().position(|n| *n == name).unwrap()].clone()
}

fn seen(root: &gtk::Widget, words: &str) -> bool {
    all::<gtk::Label>(root).iter().any(|l| l.is_mapped() && l.opacity() > 0.0 && l.text() == words)
}

fn shown(root: &gtk::Widget, words: &str) -> gtk::Button {
    all::<gtk::Button>(root).into_iter().find(|b| b.is_mapped() && b.label().as_deref() == Some(words)).unwrap_or_else(|| fail(&format!("no button {words:?} is shown")))
}

fn fields(root: &gtk::Widget) -> Vec<gtk::Entry> {
    all::<gtk::Entry>(root).into_iter().filter(|e| e.is_mapped()).collect()
}

/// The lines of a list, from the top.
fn lines(root: &gtk::Widget) -> Vec<String> {
    let of = |line: gtk::Widget| all::<gtk::Label>(&line).into_iter().map(|l| l.text().to_string()).nth(1).unwrap_or_default();
    all::<gtk::Box>(root).into_iter().filter(|b| b.has_css_class("sheet-line")).map(|b| of(b.upcast())).collect()
}

fn head(root: &gtk::Widget, at: usize) -> gtk::Button {
    all::<gtk::Button>(root).into_iter().filter(|b| b.has_css_class("sheet-head")).nth(at).unwrap_or_else(|| fail("no such line"))
}

fn said(app: &App) -> Vec<String> {
    let view = app.shell.pane.current();
    let mut all = Vec::new();
    for i in view.iter().flat_map(|v| v.items.iter()) {
        if let Block::User { text, .. } = &i.block {
            all.push(text.clone());
        }
    }
    all
}

/// Presses `b`, and waits until its message is stored and answered.
async fn send(app: &App, b: &gtk::Button, wants: &[&str]) {
    let before = said(app).len();
    if !b.is_sensitive() {
        fail(&format!("{:?} cannot be pressed", b.label()));
    }
    b.emit_clicked();
    until("the answer is sent and replied to", || said(app).len() == before + 1 && idle(app)).await;
    pause(300).await;
    let last = said(app).pop().unwrap_or_default();
    for w in wants {
        if !last.contains(w) {
            fail(&format!("{w:?} is not in what was sent: {last}"));
        }
    }
}

fn want(what: &str, is: bool) {
    if !is {
        fail(what);
    }
    println!("check ok: {what}");
}

pub async fn walk(app: Rc<App>, dir: String) {
    let _ = std::fs::create_dir_all(&dir);
    let of = open(&app, &dir).await;
    for name in NAMES {
        let w = of(name);
        if has_text(&w, "\"type\"") || has_text(&w, "could not be drawn") {
            fail(&format!("{name} is shown as its code"));
        }
        card(&app, &dir, name, &w).await;
    }
    let out = out_of_reach(&app);
    if !out.is_empty() {
        fail(&format!("outside the window: {}", out.join("; ")));
    }
    let start = said(&app).len();

    // ---- values go with a button, while nothing was said after it ----
    let tune = of("tune");
    show(&app, &tune);
    frames(&app, 3).await;
    want("the button names the value", exists(&tune, "Plan 8 km"));
    all::<gtk::Scale>(&tune)[0].set_value(12.0);
    button(&tune, "Steady").emit_clicked();
    all::<gtk::Switch>(&tune)[0].set_active(true);
    want("and follows it", exists(&tune, "Plan 12 km"));
    card(&app, &dir, "tune-set", &tune).await;
    send(&app, &shown(&tune, "Plan 12 km"), &["Plan a run of 12 km at a pace that is Steady, hills: yes", "/set"]).await;

    // ---- an order: pulled by its grip, and moved with the buttons ----
    let order = of("order");
    show(&app, &order);
    frames(&app, 3).await;
    let first = lines(&order);
    let grip = all::<gtk::Box>(&order).into_iter().find(|b| b.has_css_class("sheet-grip")).unwrap_or_else(|| fail("no grip"));
    let drag = grip.observe_controllers().iter::<glib::Object>().flatten().find_map(|c| c.downcast::<gtk::GestureDrag>().ok()).unwrap_or_else(|| fail("the grip cannot be pulled"));
    let (own, next) = heights(&order);
    drag.emit_by_name::<()>("drag-begin", &[&20.0, &20.0]);
    drag.emit_by_name::<()>("drag-update", &[&0.0, &(next * 0.3)]);
    want("a short pull moves nothing", lines(&order) == first);
    drag.emit_by_name::<()>("drag-update", &[&0.0, &(own + next * 0.6 - 20.0)]);
    want("a line that is pulled over the next changes places with it", lines(&order)[..2] == [first[1].clone(), first[0].clone()]);
    frames(&app, 3).await;
    card(&app, &dir, "order-pulled", &order).await;
    drag.emit_by_name::<()>("drag-end", &[&0.0, &0.0]);
    head(&order, 4).emit_clicked();
    frames(&app, 2).await;
    want("the last line cannot go down", !shown(&order, "Move down").is_sensitive());
    shown(&order, "Move up").emit_clicked();
    want("a button moves a line too", lines(&order)[3] == first[4] && said(&app).len() == start + 1);
    card(&app, &dir, "order-open", &order).await;
    let high = order.height();
    send(&app, &shown(&order, "Send order"), &["Order of Saturday:\n1. Fix the back gate\n2. Farmers market", "\"hearth\":\"form\"", "\"was\":[2,1,3,5,4]"]).await;
    want("the order says that it was sent, and keeps it", seen(&order, "Sent") && lines(&order)[0] == "Fix the back gate");
    want("nothing else in the reply grew", order.height() <= high);
    card(&app, &dir, "order-sent", &order).await;

    // ---- a list: one changed, one removed and brought back, one added ----
    let packing = of("packing");
    show(&app, &packing);
    frames(&app, 3).await;
    want("without a change there is nothing to send", !shown(&packing, "Send changes").is_sensitive());
    let add = fields(&packing).pop().unwrap_or_else(|| fail("nothing can be added"));
    add.set_text("Matches");
    want("a line that is typed can be sent", shown(&packing, "Send changes").is_sensitive());
    add.set_text("");
    want("and not once it is gone again", !shown(&packing, "Send changes").is_sensitive());
    head(&packing, 1).emit_clicked();
    frames(&app, 2).await;
    let field = fields(&packing)[0].clone();
    field.set_text("Warm sleeping bag");
    card(&app, &dir, "packing-open", &packing).await;
    field.emit_activate();
    head(&packing, 4).emit_clicked();
    frames(&app, 2).await;
    shown(&packing, "Remove").emit_clicked();
    frames(&app, 2).await;
    want("what was removed can come back", lines(&packing).len() == 4 && has_text(&packing, "Removed Headlamp"));
    card(&app, &dir, "packing-removed", &packing).await;
    all::<gtk::Button>(&packing).into_iter().find(|b| b.is_mapped() && says(b, "Undo")).unwrap_or_else(|| fail("no Undo")).emit_clicked();
    frames(&app, 2).await;
    want("Undo brings it back", lines(&packing).len() == 5 && lines(&packing)[1] == "Warm sleeping bag");
    let add = fields(&packing).pop().unwrap_or_else(|| fail("nothing can be added"));
    add.set_text("First aid kit");
    add.emit_activate();
    want("a line is added, and the field is empty again", lines(&packing).len() == 6 && add.text().is_empty());
    card(&app, &dir, "packing-changed", &packing).await;

    // ---- a budget: the sum follows, all changes go at once ----
    let budget = of("budget");
    show(&app, &budget);
    frames(&app, 3).await;
    let plan = fields(&budget);
    want("only the column that may change has fields", plan.len() == 4);
    plan[1].set_text("600");
    want("the sum follows while it is typed", has_text(&budget, "$2,360"));
    plan[3].set_text("180");
    frames(&app, 2).await;
    card(&app, &dir, "budget-changed", &budget).await;
    send(&app, &shown(&budget, "Send changes"), &["Changes to Monthly budget:", "- Groceries, Plan: $550 → $600", "- Eating out, Plan: $200 → $180", "- Total, Plan: $2,340"]).await;
    want("the budget shows what was sent", seen(&budget, "$600") && fields(&budget).is_empty());
    card(&app, &dir, "budget-sent", &budget).await;

    let details = of("details");
    show(&app, &details);
    frames(&app, 3).await;
    fields(&details)[2].set_text("8:15 PM");
    shown(&details, "Reset").emit_clicked();
    frames(&app, 2).await;
    want("Reset puts back what was proposed", fields(&details)[2].text() == "7:30 PM" && !shown(&details, "Send changes").is_sensitive());
    fields(&details)[3].set_text("6");
    frames(&app, 2).await;
    card(&app, &dir, "details-changed", &details).await;

    // ---- questions: a press only picks ----
    let ask = of("questions");
    show(&app, &ask);
    frames(&app, 3).await;
    let now = said(&app).len();
    want("no answer, nothing to send", !shown(&ask, "Send").is_sensitive() && has_text(&ask, "0 of 3 answered"));
    for o in ["September", "Hiking", "Swimming"] {
        button(&ask, o).emit_clicked();
    }
    want("a press picks and sends nothing", said(&app).len() == now && has_text(&ask, "2 of 3 answered"));
    button(&ask, "June").emit_clicked();
    card(&app, &dir, "questions-picked", &ask).await;
    send(&app, &shown(&ask, "Send"), &["- When do you want to go? June", "Hiking, Swimming"]).await;
    want("the questions say that they were sent", seen(&ask, "Sent"));
    card(&app, &dir, "questions-sent", &ask).await;

    // ---- a series is hidden, never all of them ----
    let chart = of("chart");
    show(&app, &chart);
    frames(&app, 3).await;
    let series: Vec<gtk::Button> = all::<gtk::Button>(&chart).into_iter().filter(|b| b.has_css_class("series")).collect();
    want("every series is in the legend", series.len() == 3);
    series[0].emit_clicked();
    frames(&app, 3).await;
    want("a pressed one is gone from the chart", series[0].has_css_class("gone"));
    card(&app, &dir, "chart-hidden", &chart).await;
    let bars = of("bars");
    all::<gtk::Button>(&bars).into_iter().find(|b| b.has_css_class("series")).unwrap().emit_clicked();
    card(&app, &dir, "bars-hidden", &bars).await;

    // ---- a long table is filtered and sorted; looking for words brings a hidden row back ----
    let cities = of("cities");
    show(&app, &cities);
    frames(&app, 3).await;
    let filter = fields(&cities)[0].clone();
    want("the filter counts the rows", has_text(&cities, "14 rows"));
    filter.set_text("japan");
    frames(&app, 3).await;
    want("only the rows with the word are left", has_text(&cities, "2 of 14") && seen(&cities, "Kyoto") && !seen(&cities, "Lima"));
    card(&app, &dir, "cities-filtered", &cities).await;
    filter.set_text("nowhere");
    frames(&app, 3).await;
    want("no row has it", has_text(&cities, "No row has that"));
    filter.set_text("");
    all::<gtk::Button>(&cities).into_iter().filter(|b| b.has_css_class("sort")).nth(2).unwrap().emit_clicked();
    frames(&app, 3).await;
    card(&app, &dir, "cities-sorted", &cities).await;
    filter.set_text("japan");
    want("the search of a chat finds a filtered row", super::super::find::open_to(&cities, 3, &|| seen(&cities, "Lima")));

    // ---- what is ticked and uncovered is only kept ----
    let ticks = of("ticks");
    all::<gtk::CheckButton>(&ticks)[1].set_active(true);
    button(&ticks, "Show").emit_clicked();

    want("four answers were sent, each by a press", said(&app).len() == start + 4);
    let out = out_of_reach(&app);
    want("nothing is outside the window", out.is_empty());
    // What is typed is written down a moment later.
    pause(700).await;
    println!("walk done");
    std::process::exit(0);
}

/// How high the first two lines of a list are.
fn heights(root: &gtk::Widget) -> (f64, f64) {
    let rows: Vec<gtk::Box> = all::<gtk::Box>(root).into_iter().filter(|b| b.has_css_class("sheet-line")).collect();
    (rows[0].height().into(), rows[1].height().into())
}

pub async fn again(app: Rc<App>, dir: String) {
    let of = open(&app, &dir).await;
    let order = of("order");
    want("the order that was sent is there after a new start", seen(&order, "Sent") && lines(&order)[0] == "Fix the back gate");
    let packing = of("packing");
    want("so is what was changed and not sent", lines(&packing).len() == 6 && lines(&packing)[1] == "Warm sleeping bag" && shown(&packing, "Send changes").is_sensitive());
    want("the budget as it was sent", seen(&of("budget"), "$600"));
    want("a field that was typed in", fields(&of("details"))[3].text() == "6");
    let ask = of("questions");
    want("the answers", seen(&ask, "Sent") && all::<gtk::Button>(&ask).iter().filter(|b| b.has_css_class("on")).count() == 3);
    want("the values", exists(&of("tune"), "Plan 12 km"));
    let ticks = of("ticks");
    let on: Vec<bool> = all::<gtk::CheckButton>(&ticks).iter().map(|b| b.is_active()).collect();
    want("a tick and an uncovered answer", on == [false, true, false] && seen(&ticks, "42.2 km"));
    for name in ["order", "packing", "questions", "ticks", "tune"] {
        card(&app, &dir, &format!("again-{name}"), &of(name)).await;
    }
    // Sent from the second start: the message names the same list.
    // A line that was typed and not added yet goes along.
    fields(&packing).pop().unwrap_or_else(|| fail("nothing can be added")).set_text("Matches");
    send(&app, &shown(&packing, "Send changes"), &["Changes to Packing list:", "- Sleeping bag → Warm sleeping bag", "- Added: First aid kit", "- Added: Matches"]).await;
    want("and it can be sent now", seen(&packing, "Sent"));

    // ---- one that arrives now: it can be used once it is there ----
    let many = app.shell.pane.answers().len();
    say(&app, "Show details");
    until("a new reply", || idle(&app) && app.shell.pane.answers().len() == many + 1).await;
    pause(300).await;
    let new = app.shell.pane.answers().pop().unwrap();
    show(&app, &new);
    frames(&app, 3).await;
    fields(&new)[0].set_text("Kim Doe");
    send(&app, &shown(&new, "Send changes"), &["Changes to Reservation:", "- Name: Sam Rivera → Kim Doe"]).await;
    want("a reply that just arrived is answered", seen(&new, "Kim Doe") && seen(&new, "Sent"));
    want("the same card of an earlier reply keeps its own", fields(&of("details"))[3].text() == "6");
    println!("walk done");
    std::process::exit(0);
}
