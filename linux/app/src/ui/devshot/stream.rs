//! How an answer arrives: pictures of the moving edge (`HEARTH_WALK=stream`) and what a frame
//! costs at 30, 200 and 600 words a second (`HEARTH_BENCH=stream`), against bursts made here.

use std::cell::RefCell;
use std::sync::Arc;
use std::time::Instant;

use gtk::gsk;
use hearth_core::chat::ChatView;
use hearth_core::transcript::{Item, ItemRef};

use super::super::rich_answer::{DRAWS, HARD, STALLED};
use super::super::rich_soft::softs;
use super::rich::all;
use super::*;

const SAMPLE: &str = "## A slow Saturday\n\nStart with the **ridge path**, because the light is best before ten. It climbs for an hour, then runs level along the old wall, and from there you can see the whole valley and *most of the lake*. Bring water; there is none after the gate.\n\n- Leave at 8 AM, park by the mill\n- Lunch at the hut, they take `cash only`\n- Back by [the river road](https://example.com/river), which is slower and worth it\n\nThe times, if you keep a steady pace:\n\n| Stretch | Miles | Hours |\n|---|---|---|\n| Mill to ridge | 3.1 | 1.2 |\n| Ridge to hut | 2.4 | 0.9 |\n| Hut to mill | 4.0 | 1.5 |\n\n```python\nstretches = [3.1, 2.4, 4.0]\ntotal = sum(stretches)\nprint(f\"{total:.1f} miles\")\n```\n\n> Turn back if the cloud sits on the ridge.\n\nThat makes nine and a half miles, and you are home before the shops close.";

/// Uneven bursts: when (ms) and how much of `text` is there.
fn bursts(text: &str, words_per_second: f64) -> Vec<(f64, usize)> {
    let (mut at, mut t, mut seed, mut out) = (0usize, 0.0, 11u32, Vec::new());
    while at < text.len() {
        seed = seed.wrapping_mul(1_103_515_245).wrapping_add(12345);
        let gap = 50.0 + f64::from(seed >> 16 & 0x7f);
        t += gap;
        at = (at + (words_per_second * 6.0 * gap / 1000.0).round().max(1.0) as usize).min(text.len());
        while !text.is_char_boundary(at) {
            at += 1;
        }
        out.push((t, at));
    }
    out
}

/// The view with an answer under it, as the chat would hand it over.
fn view(base: &ChatView, key: &str, text: &str, live: bool) -> Arc<ChatView> {
    let mut v = base.clone();
    v.running = live;
    v.items.push(ItemRef::from(Item { key: key.to_owned(), block: Block::Text { text: text.to_owned(), ending: if live { Ending::Open } else { Ending::End } }, live, entry: String::new() }));
    Arc::new(v)
}

/// Plays `text` into the page at this speed; `seen` after every piece.
async fn play(app: &App, base: &ChatView, key: &str, text: &str, speed: f64) {
    let pane = &app.shell.pane;
    let mut idle = base.clone();
    idle.running = true;
    pane.show_view(Arc::new(idle));
    let began = Instant::now();
    let all = bursts(text, speed);
    let last = all.last().map_or(0.0, |b| b.0);
    for (at, upto) in all {
        let now = began.elapsed().as_secs_f64() * 1000.0;
        if at > now {
            pause((at - now) as u64).await;
        }
        pane.show_view(view(base, key, &text[..upto], at < last));
    }
}

async fn settled(app: &App) {
    for _ in 0..400 {
        if !app.shell.pane.is_flowing() {
            return;
        }
        pause(10).await;
    }
    fail("an answer that ended never settles");
}

fn animations(on: bool) {
    if let Some(s) = gtk::Settings::default() {
        s.set_gtk_enable_animations(on);
    }
}

/// What the answer's labels say, one after the other.
fn said(app: &App) -> Vec<String> {
    let Some(w) = app.shell.pane.answers().pop() else { return Vec::new() };
    all::<gtk::Label>(&w).iter().map(|l| l.text().to_string()).collect()
}

fn moving(app: &App) -> usize {
    app.shell.pane.answers().pop().map_or(0, |w| softs(&w).iter().filter(|s| s.is_moving()).count())
}

/// Whatever happens to an answer that ends, it is whole and still soon after.
async fn ends_whole(app: &Rc<App>, base: &ChatView) {
    use hearth_core::rich_flow::timing::SETTLED_MS;
    let pane = &app.shell.pane;
    let text = &SAMPLE[..SAMPLE.find("```").expect("code")];
    let mut idle = base.clone();
    idle.running = true;
    pane.show_view(view(base, "whole", text, false));
    let whole = said(app);
    // What goes wrong, and how long before the end the first word came.
    for (what, before) in
        [("nothing", 150), ("another key at the end", 400), ("another row above", 400), ("out of sight", 400), ("no window", 400), ("no frames", 400), ("no frames in the middle of a fade", 400), ("no frames from the start", 0)]
    {
        pane.show_view(Arc::new(idle.clone()));
        let key = format!("ends {what}");
        STALLED.set(what == "no frames from the start");
        pane.show_view(view(base, &key, &text[..120], true));
        pause(before).await;
        match what {
            "out of sight" => app.stack.set_visible_child_name("settings"),
            "no window" => app.window.set_visible(false),
            "no frames" => STALLED.set(true),
            _ => {}
        }
        if what == "no frames in the middle of a fade" {
            pane.show_view(view(base, &key, &text[..300], true));
            pause(60).await;
            STALLED.set(true);
        }
        if STALLED.get() {
            pane.drop_frames();
        }
        let ended = Instant::now();
        match what {
            "another key at the end" => pane.show_view(view(base, "ends otherwise", text, false)),
            "another row above" => {
                let mut b = base.clone();
                b.items.push(ItemRef::from(Item { key: "note above".to_owned(), block: Block::Note("A note".to_owned()), live: false, entry: String::new() }));
                pane.show_view(view(&b, &key, text, false));
            }
            _ => pane.show_view(view(base, &key, text, false)),
        }
        while said(app) != whole || moving(app) > 0 || pane.is_flowing() {
            if ended.elapsed().as_secs_f64() * 1000.0 > SETTLED_MS + 150.0 {
                fail(&format!("{what}: {} ms after the end the answer is not whole and still ({} moving): {:?}", ended.elapsed().as_millis(), moving(app), said(app)));
            }
            pause(10).await;
        }
        println!("check ok: ends whole, {what}: {} ms", ended.elapsed().as_millis());
        STALLED.set(false);
        app.stack.set_visible_child_name("shell");
        app.window.set_visible(true);
        frames(app, 3).await;
    }
}

async fn open(app: &Rc<App>) -> ChatView {
    let Some((server, token)) = app.dev.clone() else { fail("HEARTH_DEV_SERVER is not set") };
    app.connect_with(server, token).await;
    until("the first chat opens", || idle(app)).await;
    app.open_chat("chat-lens", true);
    until("a short chat is open", || idle(app) && app.shell.pane.current().is_some_and(|v| !v.items.is_empty())).await;
    let v = app.shell.pane.current().expect("a chat is open");
    (*v).clone()
}

pub async fn walk(app: Rc<App>, dir: String) {
    let base = open(&app).await;
    let pane = &app.shell.pane;
    if moving(&app) > 0 || pane.answers().iter().any(|w| !softs(w).is_empty()) {
        fail("an answer that was there comes in like a new one");
    }

    // The finished answer, drawn at once, is what every way of arriving must end as.
    pane.show_view(view(&base, "whole", SAMPLE, false));
    let whole = said(&app);
    let height = |app: &App| app.shell.pane.answers().pop().map_or(0, |w| w.height());
    frames(&app, 3).await;
    let tall = height(&app);

    animations(true);
    frames(&app, 5).await;
    // Every frame of the moving page, as it was painted.
    type Shots = Rc<RefCell<Vec<(f64, gsk::RenderNode)>>>;
    let shots: Shots = Rc::default();
    let clock = app.window.frame_clock().expect("the window has a clock");
    let (keep, window) = (shots.clone(), app.window.clone());
    let id = clock.connect_after_paint(move |c| {
        let snap = gtk::Snapshot::new();
        gtk::WidgetPaintable::new(Some(&window)).snapshot(&snap, window.width() as f64, window.height() as f64);
        if let Some(node) = snap.to_node() {
            keep.borrow_mut().push((c.frame_time() as f64 / 1000.0, node));
        }
    });
    let kept = Rc::new(RefCell::new(None::<gtk::Widget>));
    let first = kept.clone();
    let most = Rc::new(Cell::new(0usize));
    let watch = most.clone();
    let (weak, on) = (Rc::downgrade(&app), Rc::new(Cell::new(true)));
    let go = on.clone();
    app.window.add_tick_callback(move |_, _| {
        if let Some(app) = weak.upgrade() {
            watch.set(watch.get().max(moving(&app)));
            if first.borrow().is_none() && moving(&app) > 0 {
                first.replace(app.shell.pane.answers().pop().and_then(|w| w.first_child()));
            }
        }
        if go.get() {
            glib::ControlFlow::Continue
        } else {
            glib::ControlFlow::Break
        }
    });
    play(&app, &base, "soft", SAMPLE, 30.0).await;
    let ended = Instant::now();
    settled(&app).await;
    println!("check ok: settled {} ms after the end", ended.elapsed().as_millis());
    pause(200).await;
    on.set(false);
    clock.disconnect(id);
    if most.get() == 0 {
        fail("no word came in softly");
    }
    println!("check ok: at most {} labels moved at once", most.get());
    if said(&app) != whole {
        fail(&format!("the answer that arrived is not the finished one: {:?} and {whole:?}", said(&app)));
    }
    if height(&app) != tall {
        fail(&format!("the finished answer has another height: {} and {tall}", height(&app)));
    }
    let now = app.shell.pane.answers().pop().and_then(|w| w.first_child());
    if now.is_none() || now != *kept.borrow() {
        fail("the first line was built again while the rest arrived");
    }
    println!("check ok: the end is the same text in the same place");
    // A picture every 50 ms, for a film (`HEARTH_FILM`) or only a few of them.
    let shots = shots.take();
    let film = std::env::var("HEARTH_FILM").is_ok_and(|v| !v.is_empty());
    let renderer = app.window.renderer().expect("the window has a renderer");
    let start = shots.first().map_or(0.0, |s| s.0);
    let mut next = 0.0;
    let mut n = 0;
    for (t, node) in &shots {
        if t - start >= next {
            if film || (20..30).contains(&n) {
                let _ = renderer.render_texture(node, None).save_to_png(format!("{dir}/film-{n:03}.png"));
            }
            n += 1;
            next = f64::from(n) * 50.0;
        }
    }
    println!("film: {n} pictures of {} frames over {:.0} ms", shots.len(), shots.last().map_or(0.0, |s| s.0) - start);

    // Words picked while more arrive stay picked.
    let text = "The first words stay picked while the others arrive one after the other, evenly.";
    pane.show_view(view(&base, "pick", &text[..30], true));
    pause(700).await;
    let label = pane.answers().pop().and_then(|w| all::<gtk::Label>(&w).into_iter().next());
    let Some(label) = label else { fail("no label to pick in") };
    super::pick::sweep(&app, &label, 4, &label, 9);
    pane.show_view(view(&base, "pick", text, false));
    settled(&app).await;
    if pane.picks.text().as_deref() != Some("first") || label.text() != text {
        fail(&format!("what was picked is lost when more words come: {:?}", pane.picks.text()));
    }
    // Words that are no longer there are not picked any more, nor what now stands in their place.
    pane.show_view(view(&base, "pick", "Other words entirely, and rather more of them than before.", true));
    settled(&app).await;
    pause(150).await;
    if let Some(t) = pane.picks.text() {
        fail(&format!("the picked words are gone and {t:?} is picked"));
    }
    println!("check ok: picked words stay picked");

    // A chat opened in the middle of an answer shows what is there; only what comes later moves.
    pane.show_view(Arc::new(base.clone()));
    app.open_chat("chat-lens", true);
    pane.forget_view();
    pane.show_view(view(&base, "late", &SAMPLE[..200], true));
    if moving(&app) > 0 || !said(&app).iter().any(|s| s.contains("because the light")) {
        fail("an answer that was half there when the chat opened is played back");
    }
    pane.show_view(view(&base, "late", &SAMPLE[..320], true));
    pause(120).await;
    if moving(&app) == 0 {
        fail("what comes after a chat was opened does not come in softly");
    }
    println!("check ok: what was there does not move, what comes does");
    pane.show_view(view(&base, "late", SAMPLE, false));
    settled(&app).await;

    ends_whole(&app, &base).await;

    // With animations off the words are paced and simply appear.
    animations(false);
    let parts = Rc::new(Cell::new((0usize, 0usize)));
    let (p, weak, on) = (parts.clone(), Rc::downgrade(&app), Rc::new(Cell::new(true)));
    let go = on.clone();
    app.window.add_tick_callback(move |_, _| {
        if let Some(app) = weak.upgrade() {
            let len = said(&app).iter().map(String::len).sum::<usize>();
            let (was, steps) = p.get();
            p.set((len, steps + usize::from(len != was)));
            if moving(&app) > 0 {
                fail("something moves with animations off");
            }
        }
        if go.get() {
            glib::ControlFlow::Continue
        } else {
            glib::ControlFlow::Break
        }
    });
    play(&app, &base, "still", &SAMPLE[..400], 60.0).await;
    settled(&app).await;
    on.set(false);
    if parts.get().1 < 25 {
        fail(&format!("with animations off the words came in {} steps only", parts.get().1));
    }
    println!("check ok: with animations off the words are paced and nothing moves");
    println!("walk done");
    std::process::exit(0);
}

fn spread(mut all: Vec<f64>) -> String {
    all.sort_by(f64::total_cmp);
    let at = |p: f64| all.get(((all.len() as f64 - 1.0) * p).round() as usize).copied().unwrap_or(0.0);
    format!("median {:.1}, 95th {:.1}, worst {:.1} ms", at(0.5), at(0.95), at(1.0))
}

pub async fn bench(app: Rc<App>) {
    let base = open(&app).await;
    animations(true);
    let clock = app.window.frame_clock().expect("the window has a clock");
    // A long answer with tables and code, about as many words as each speed needs for 8 seconds.
    for speed in [30.0, 200.0, 600.0] {
        let mut text = String::new();
        while text.len() < (speed * 6.0 * 8.0) as usize {
            text.push_str(SAMPLE);
            text.push_str("\n\n");
        }
        for hard in [true, false] {
            HARD.set(hard);
            DRAWS.take();
            let (began, busy, gaps) = (Rc::new(Cell::new(None::<Instant>)), Rc::new(RefCell::new(Vec::new())), Rc::new(RefCell::new(Vec::new())));
            let b = began.clone();
            let before = clock.connect_before_paint(move |_| b.set(Some(Instant::now())));
            let (b, all, gap, last) = (began.clone(), busy.clone(), gaps.clone(), Cell::new(None::<Instant>));
            let after = clock.connect_after_paint(move |_| {
                if let Some(t) = b.take() {
                    all.borrow_mut().push(t.elapsed().as_secs_f64() * 1000.0);
                    if let Some(l) = last.replace(Some(t)) {
                        gap.borrow_mut().push((t - l).as_secs_f64() * 1000.0);
                    }
                }
            });
            let updating = clock.clone();
            updating.begin_updating();
            play(&app, &base, if hard { "hard" } else { "soft" }, &text, speed).await;
            settled(&app).await;
            updating.end_updating();
            clock.disconnect(before);
            clock.disconnect(after);
            let (n, all, longest) = DRAWS.get();
            let late = gaps.borrow().iter().filter(|g| **g > 25.0).count();
            let count = busy.borrow().len();
            // Which frames were slow says whether it is the start or the work itself.
            let slow: Vec<String> = busy.borrow().iter().enumerate().filter(|(_, t)| **t > 16.0).take(12).map(|(i, t)| format!("{i}:{t:.0}")).collect();
            println!(
                "bench stream {speed:.0} words/s, {}: {} frames, time in a frame {}; between frames {}; {late} frames late; {n} draws of the answer, {:.2} ms each, longest {:.1} ms; slow frames [{}]",
                if hard { "before" } else { "soft" },
                count,
                spread(busy.take()),
                spread(gaps.take()),
                all.as_secs_f64() * 1000.0 / f64::from(n.max(1)),
                longest.as_secs_f64() * 1000.0,
                slow.join(" ")
            );
            pane_clear(&app, &base).await;
        }
    }
    std::process::exit(0);
}

async fn pane_clear(app: &App, base: &ChatView) {
    app.shell.pane.show_view(Arc::new(base.clone()));
    pause(300).await;
}
