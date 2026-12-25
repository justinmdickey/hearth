//! A long chat with everything in it: what opening it, going through it and an answer at its end
//! cost (`HEARTH_BENCH=mixed`, against `HEARTH_FAKE_MIXED=500`). Work on the window's thread is
//! what is counted: rows, layout and what is handed to the renderer, not the renderer itself.

use std::cell::{Cell, RefCell};
use std::time::Instant;

use super::*;

pub fn ms(d: Duration) -> f64 {
    d.as_secs_f64() * 1000.0
}

/// Memory of this program, in MB.
pub fn memory() -> u64 {
    let all = std::fs::read_to_string("/proc/self/status").unwrap_or_default();
    all.lines().find_map(|l| l.strip_prefix("VmRSS:")).and_then(|l| l.split_whitespace().next()?.parse::<u64>().ok()).unwrap_or(0) / 1024
}

/// Lays the window out and hands it to the renderer, now.
pub fn frame(app: &App) -> Duration {
    let began = Instant::now();
    let window: &gtk::Widget = app.window.upcast_ref();
    window.allocate(window.width(), window.height(), -1, None);
    let snap = gtk::Snapshot::new();
    gtk::WidgetPaintable::new(Some(window)).snapshot(&snap, window.width() as f64, window.height() as f64);
    let _ = snap.to_node();
    began.elapsed()
}

/// The longest time the window's thread was busy in one go, while `Watch` lives.
pub struct Watch {
    longest: Rc<Cell<Duration>>,
    source: Option<glib::SourceId>,
}

impl Watch {
    pub fn new() -> Watch {
        let longest = Rc::new(Cell::new(Duration::ZERO));
        let (seen, last) = (longest.clone(), Cell::new(Instant::now()));
        let source = glib::timeout_add_local_full(Duration::from_millis(2), glib::Priority::HIGH, move || {
            let took = last.replace(Instant::now()).elapsed();
            seen.set(seen.get().max(took));
            glib::ControlFlow::Continue
        });
        Watch { longest, source: Some(source) }
    }
    pub fn take(&self) -> f64 {
        ms(self.longest.replace(Duration::ZERO))
    }
}

impl Drop for Watch {
    fn drop(&mut self) {
        self.source.take().into_iter().for_each(|s| s.remove());
    }
}

pub async fn bench(app: Rc<App>) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    app.connect_with(server, token).await;
    until("the chat list arrives", || app.session.borrow().as_ref().map(|s| s.chats.len() >= 3).unwrap_or(false)).await;
    until("the first chat opens", || idle(&app)).await;
    app.open_chat("chat-lens", true);
    let pane = app.shell.pane.clone();
    until("a short chat is open", || idle(&app) && pane.current().is_some_and(|v| v.items.len() < 10 && !v.items.is_empty())).await;
    pause(500).await;
    let watch = Watch::new();
    println!("bench memory: {} MB with a short chat", memory());

    // ---- opening ----
    pause(50).await;
    watch.take();
    for time in ["first", "again"] {
        let (began, before) = (Instant::now(), pane.draw_stats.get());
        app.open_chat("chat-long", true);
        let clicked = began.elapsed();
        until("the long chat", || pane.row_counts().0 > 0 && pane.current().is_some_and(|v| v.items.len() > 100)).await;
        let there = began.elapsed();
        let first = frame(&app);
        println!(
            "bench open {time}: {:.0} ms from click to painted ({:.0} ms in the click, {:.0} ms building rows, {:.0} ms the first frame), {} rows of {}",
            ms(there + first),
            ms(clicked),
            ms(pane.draw_stats.get().1 - before.1),
            ms(first),
            pane.row_counts().0,
            pane.row_counts().0 + pane.row_counts().1
        );
        pause(1500).await;
        println!("bench open {time}: busy at most {:.0} ms in one go, {} MB", watch.take(), memory());
        if time == "first" {
            app.open_chat("chat-lens", true);
            until("the short one", || idle(&app) && pane.current().is_some_and(|v| v.items.len() < 10 && !v.items.is_empty())).await;
            pause(500).await;
            watch.take();
        }
    }

    // ---- up through all of it, a wheel's notch at a time ----
    let adj = pane.scroller.vadjustment();
    watch.take();
    let (mut frames, began) = (Vec::new(), Instant::now());
    while began.elapsed() < Duration::from_secs(120) {
        let at = adj.value();
        if at <= 0.0 && pane.row_counts().1 == 0 {
            break;
        }
        adj.set_value((at - 240.0).max(0.0));
        super::frames(&app, 1).await;
        frames.push(watch.take());
    }
    frames.sort_by(f64::total_cmp);
    let at = |q: f64| frames.get(((frames.len() as f64 * q) as usize).min(frames.len().saturating_sub(1))).copied().unwrap_or(0.0);
    println!("bench scroll: {} steps, busy {:.1} ms median, {:.1} ms 95%, {:.1} ms 99%, {:.1} ms longest with the painting, {} rows, {} MB", frames.len(), at(0.5), at(0.95), at(0.99), at(1.0), pane.row_counts().0, memory());

    // ---- answers at its end, with all rows there ----
    pane.to_the_end();
    adj.set_value(adj.upper());
    pause(500).await;
    for words in ["Write me an essay", "Show dashboard"] {
        watch.take();
        let before = pane.draw_stats.get();
        let began = Instant::now();
        say(&app, words);
        until("it runs", || !idle(&app)).await;
        until("it is done", || idle(&app)).await;
        let took = ms(began.elapsed());
        let after = pane.draw_stats.get();
        let n = (after.0 - before.0).max(1);
        println!("bench stream \"{words}\": {took:.0} ms, {n} draws of {:.2} ms, frame {:.1} ms, busy at most {:.0} ms in one go, {} MB", ms(after.1 - before.1) / n as f64, ms(frame(&app)), watch.take(), memory());
    }
    std::process::exit(0);
}

/// What holds the numbers above (`HEARTH_WALK=long`): few rows at once, and nothing under the
/// reader's eyes moves when earlier ones come.
pub async fn walk(app: Rc<App>, _dir: String) {
    const AT_ONCE: usize = 40;
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    app.connect.fill(&server, &token);
    app.connect_with(server, token).await;
    until("connected", || app.session.borrow().as_ref().is_some_and(|s| !s.chats.is_empty())).await;
    app.open_chat("chat-long", true);
    let pane = app.shell.pane.clone();
    let adj = pane.scroller.vadjustment();
    until("the long chat", || idle(&app) && pane.row_counts().1 > 0 && adj.upper() > adj.page_size()).await;
    pause(500).await;
    let (first, hidden) = pane.row_counts();
    if first > AT_ONCE || hidden == 0 {
        fail(&format!("{first} rows were built to show the last ones"));
    }
    if adj.upper() - adj.page_size() - adj.value() > 1.0 {
        fail("it does not open at its end");
    }

    let clock = app.window.frame_clock().unwrap();
    let mut most = 0;
    // Batches come one by one with a rest between them, right after each other while the page is
    // still settling from the last one, and two in one go.
    for (round, (rest, batches)) in [(40, 1), (0, 1), (0, 1), (40, 1), (0, 1), (40, 2), (0, 2), (0, 1)].into_iter().enumerate() {
        super::frames(&app, rest).await;
        let built = pane.row_counts().0;
        let row = pane.answers().remove(0);
        let place = {
            let (row, scroller) = (row.clone(), pane.scroller.clone());
            move || row.compute_point(&scroller, &gtk::graphene::Point::new(0.0, 0.0)).map_or(f32::NAN, |p| p.y())
        };
        // Where the topmost answer has to be painted from now on. Not where the first frame has
        // it: the earlier rows are often there before that frame, with the jump they made. And
        // reckoned right after a frame: only then the place of a row and the value belong together.
        let (right, seen) = (Rc::new(Cell::new(f32::NAN)), Rc::new(RefCell::new(Vec::<f32>::new())));
        let (want, painted, moving, sheet) = (right.clone(), seen.clone(), adj.clone(), pane.clone());
        let id = clock.connect_after_paint(move |_| {
            if !want.get().is_nan() {
                painted.borrow_mut().push(place());
                return;
            }
            let was = moving.value();
            want.set(place() + was as f32);
            moving.set_value(300.0);
            want.set(want.get() - moving.value() as f32);
            (1..batches).for_each(|_| sheet.show_earlier());
        });
        pane.scroller.queue_draw();
        until("earlier rows", || pane.row_counts().0 > built).await;
        super::frames(&app, 8).await;
        clock.disconnect(id);
        most = most.max((pane.row_counts().0 - built) / batches);
        let (seen, right) = (seen.borrow(), right.get());
        let moved = seen.iter().fold(0.0f32, |m, y| m.max((y - right).abs()));
        println!("round {round}: {} rows, {} frames, moved {moved}", pane.row_counts().0, seen.len());
        if seen.len() < 4 || moved > 1.0 || seen.iter().any(|y| y.is_nan()) {
            fail(&format!("what is read jumped by {moved} when earlier rows came (round {round}): {seen:?} and not {right}"));
        }
    }
    if most > AT_ONCE {
        fail(&format!("{most} rows were built in one go"));
    }
    // ---- a selection from one batch of rows into another is one text, in order ----
    let answers = pane.answers();
    let words = |a: &gtk::Widget| super::rich::all::<gtk::Label>(a).into_iter().find(|l| l.is_mapped() && l.text().starts_with("Answer ")).unwrap_or_else(|| fail("an answer without words"));
    let first = answers.iter().position(|a| has_text(a, ", as a list:")).unwrap_or_else(|| fail("no list"));
    let (a, b) = (words(&answers[first]), words(&answers[first + 8]));
    super::pick::sweep(&app, &a, 0, &b, b.text().len());
    let text = pane.picks.text().unwrap_or_default();
    let turns: Vec<usize> = text.match_indices("Question ").filter_map(|(i, w)| text[i + w.len()..].split(':').next()?.parse().ok()).collect();
    if !text.starts_with(a.text().as_str()) || turns.len() != 8 || turns.windows(2).any(|w| w[1] != w[0] + 1) {
        fail(&format!("the selection over earlier rows is not one text in order: {turns:?} {:?}", text.chars().take(120).collect::<String>()));
    }
    pane.picks.clear();

    println!("walk ok: long");
    println!("walk done");
    std::process::exit(0);
}
