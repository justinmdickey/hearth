//! What a day with the app costs (`HEARTH_BENCH=day`, against `HEARTH_FAKE_MIXED=300`,
//! `HEARTH_FAKE_MANY=10` and `HEARTH_FAKE_DELAY=40`): from the start of the program to the first
//! chat list, opening a long chat, typing and scrolling in it, and memory after ten chats.

use std::cell::RefCell;
use std::time::Instant;

use super::long::{frame, memory, ms, Watch};
use super::*;

/// How long this program has been running, in ms, by the system's count (10 ms steps).
fn since_start() -> f64 {
    let up = || std::fs::read_to_string("/proc/uptime").ok()?.split_whitespace().next()?.parse::<f64>().ok();
    let began = || {
        let stat = std::fs::read_to_string("/proc/self/stat").ok()?;
        // The name can hold spaces: count from its closing bracket. Field 22 of all is the start.
        stat.rsplit_once(')')?.1.split_whitespace().nth(19)?.parse::<f64>().ok()
    };
    (up().unwrap_or(0.0) - began().unwrap_or(0.0) / 100.0) * 1000.0
}

/// Median, 95 percent and longest.
fn spread(mut all: Vec<f64>) -> String {
    all.sort_by(f64::total_cmp);
    let at = |q: f64| all.get(((all.len() as f64 * q) as usize).min(all.len().saturating_sub(1))).copied().unwrap_or(0.0);
    format!("{} times, {:.1} ms median, {:.1} ms 95%, {:.1} ms longest", all.len(), at(0.5), at(0.95), at(1.0))
}

/// What the window's own frames cost: up to the end of the layout, and with the painting (by the
/// processor, so the second number is far above what a graphics card takes).
struct Frames {
    laid: Rc<RefCell<Vec<f64>>>,
    whole: Rc<RefCell<Vec<f64>>>,
}

impl Frames {
    fn of(app: &App) -> Frames {
        let clock = app.window.frame_clock().unwrap_or_else(|| fail("no frame clock"));
        let f = Frames { laid: Rc::default(), whole: Rc::default() };
        let began = Rc::new(Cell::new(Instant::now()));
        let b = began.clone();
        clock.connect_before_paint(move |_| b.set(Instant::now()));
        let (b, laid) = (began.clone(), f.laid.clone());
        clock.connect_layout(move |_| laid.borrow_mut().push(ms(b.get().elapsed())));
        let whole = f.whole.clone();
        clock.connect_after_paint(move |_| whole.borrow_mut().push(ms(began.get().elapsed())));
        f
    }
    fn take(&self) -> String {
        format!("layout {}; with the painting {}", spread(self.laid.take()), spread(self.whole.take()))
    }
}

pub async fn bench(app: Rc<App>) {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    let window = since_start();
    let began = Instant::now();
    app.connect_with(server, token).await;
    let connected = ms(began.elapsed());
    while app.session.borrow().as_ref().is_none_or(|s| s.chats.len() < 3) {
        pause(2).await;
    }
    let listed = ms(began.elapsed());
    let painted = ms(frame(&app));
    println!("bench start: {window:.0} ms to the window, {connected:.0} ms to be let in, {:.0} ms more to the first list, {painted:.0} ms to paint it", listed - connected);

    let pane = app.shell.pane.clone();
    app.open_chat("chat-lens", true);
    until("a short chat is open", || idle(&app) && pane.current().is_some_and(|v| v.items.len() < 10 && !v.items.is_empty())).await;
    pause(800).await;
    let watch = Watch::new();
    println!("bench memory: {} MB with a short chat", memory());

    // ---- ten long chats, one after another, and again ----
    for time in ["first", "again"] {
        let (mut shown, mut busy) = (Vec::new(), Vec::new());
        for n in 0..10 {
            let id = format!("chat-many-{n}");
            watch.take();
            let began = Instant::now();
            app.open_chat(&id, true);
            while !(app.session.borrow().as_ref().is_some_and(|s| s.open_id.as_deref() == Some(id.as_str())) && pane.row_counts().0 > 0 && pane.current().is_some_and(|v| v.items.len() > 100)) {
                pause(1).await;
                if began.elapsed() > Duration::from_secs(20) {
                    fail("a long chat did not open");
                }
            }
            let there = ms(began.elapsed());
            shown.push(there + ms(frame(&app)));
            pause(400).await;
            busy.push(watch.take());
            if time == "first" && (n == 0 || n == 4) {
                println!("bench memory: {} MB after {} long chats", memory(), n + 1);
            }
        }
        println!("bench open {time}: click to painted {}; busy in one go {}", spread(shown), spread(busy));
        println!("bench memory: {} MB after ten long chats, {time}", memory());
    }

    // ---- typing ----
    let buffer = pane.input.buffer();
    let of = Frames::of(&app);
    let mut key = Vec::new();
    for c in "The quick brown fox looks at the clock and wonders how long a letter takes. ".repeat(3).chars() {
        let began = Instant::now();
        buffer.insert_at_cursor(&c.to_string());
        key.push(ms(began.elapsed()));
        super::frames(&app, 1).await;
    }
    println!("bench typing: the letter {}; {}", spread(key), of.take());
    if pane.text().len() < 200 {
        fail("the letters did not arrive");
    }
    pane.set_text("");
    pause(300).await;

    // ---- up through the chat, a wheel's notch at a time ----
    let adj = pane.scroller.vadjustment();
    of.take();
    for _ in 0..250 {
        adj.set_value((adj.value() - 120.0).max(0.0));
        super::frames(&app, 1).await;
    }
    println!("bench scroll: {}, {} rows, {} MB", of.take(), pane.row_counts().0, memory());
    std::process::exit(0);
}
