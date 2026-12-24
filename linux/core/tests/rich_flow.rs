//! Letting an answer out, against a clock of our own: pace, catch-up, the end, and that nothing
//! on the page ever turns into something else.

use hearth_core::markdown::MdBlock;
use hearth_core::rich::{parse, unmarked, Block};
use hearth_core::rich_flow::{timing::*, Flow, Step};

const FRAME: f64 = 1000.0 / 60.0;

const REPLY: &str = "# A **long** weekend\n\nWe leave on *Friday* at 9 AM, and `cargo build --release` runs on the way. See [the *best* route](https://example.com/a?b=c) first; it costs $40 (or $55).\n\n- Pack the **blue bag** tonight\n- Fill the tank\n  and check the oil\n- [Map](https://example.com)\n\n1. Drive\n2. Rest, `really`\n\n> Bring a coat, she said.\n> It rains.\n\n> [!TIP]\n> Leave **early** and save an hour.\n\n- [ ] Tent\n- [x] Stove and **gas**\n\n| Day | Miles |\n|---|---|\n| Fri | 120 |\n| Sat | 80 |\n\nThen the code:\n\n```rust\nfn main() {\n    let a = 1;\n\n    println!(\"{a} -> {}\", a == 1);\n}\n```\n\n---\n\n$$x^2 + y^2$$\n\n```card\nTotal: $95\nNights: 2\n```\n\nThe area is \\(a \\cdot b\\) and snake_case_words stay, 2 * 3 = 6, and ~~never~~ always.\n\n## The end\n\nThat is **all of it**.";

/// Bursts of uneven size and distance, the same on every run: (when, how much of the text).
fn bursts(text: &str, words_per_second: f64) -> Vec<(f64, usize)> {
    let (mut at, mut t, mut seed) = (0usize, 0.0, 7u32);
    let mut out = Vec::new();
    while at < text.len() {
        seed = seed.wrapping_mul(1_103_515_245).wrapping_add(12345);
        let gap = 40.0 + f64::from(seed >> 16 & 0xff);
        t += gap;
        at = (at + (words_per_second * 6.0 * gap / 1000.0).round().max(1.0) as usize).min(text.len());
        while !text.is_char_boundary(at) {
            at += 1;
        }
        out.push((t, at));
    }
    out
}

struct Seen {
    /// Time and how much was shown after each frame that showed more.
    shown: Vec<(f64, usize)>,
    drawn: Vec<String>,
    late: f64,
    end: f64,
    all: usize,
}

fn play(text: &str, bursts: &[(f64, usize)]) -> Seen {
    let mut flow = Flow::default();
    let mut next = 0;
    let mut seen = Seen { shown: Vec::new(), drawn: Vec::new(), late: 0.0, end: 0.0, all: 0 };
    let last = bursts.last().unwrap().0;
    let mut now = 0.0;
    while !flow.is_out() {
        now += FRAME;
        while next < bursts.len() && bursts[next].0 <= now {
            flow.arrive(&text[..bursts[next].1], bursts[next].0 == last, bursts[next].0);
            next += 1;
        }
        let step = flow.step(now);
        seen.all += usize::from(step == Step::All);
        if step != Step::Nothing {
            seen.shown.push((now, flow.shown()));
            seen.drawn.push(flow.drawn());
        }
        for (t, upto) in &bursts[..next] {
            if flow.shown() < *upto {
                seen.late = seen.late.max(now - t);
                break;
            }
        }
        assert!(now < last + 5000.0, "it never ends; shown {} of {}", flow.shown(), text.len());
    }
    seen.end = now - last;
    seen
}

/// The kind of a block and its words.
fn words(b: &Block) -> (String, String) {
    match b {
        Block::Md(MdBlock::Para(m)) => ("para".into(), unmarked(m)),
        Block::Md(MdBlock::Heading(n, m)) => (format!("h{n}"), unmarked(m)),
        Block::Md(MdBlock::Quote(m)) => ("quote".into(), unmarked(m)),
        Block::Md(MdBlock::Code { lang, text }) => (format!("code {lang}"), text.clone()),
        Block::Md(MdBlock::List { start, items }) => (format!("list {start:?}"), items.iter().map(|i| format!("\u{1}{}", unmarked(i))).collect()),
        Block::Callout(kind, m) => (format!("{kind:?}"), unmarked(m)),
        Block::Checklist { items, .. } => ("checks".into(), items.iter().map(|(m, on)| format!("\u{1}{on}{}", unmarked(m))).collect()),
        other => (format!("{other:?}"), String::new()),
    }
}

#[test]
fn what_is_on_the_page_only_ever_grows() {
    for speed in [10.0, 30.0, 200.0] {
        let seen = play(REPLY, &bursts(REPLY, speed));
        let mut before: Vec<(String, String)> = Vec::new();
        for drawn in &seen.drawn {
            let now: Vec<_> = parse(drawn).iter().map(words).collect();
            assert!(now.len() >= before.len(), "a block went away: {before:?} then {now:?}");
            for (i, (kind, text)) in before.iter().enumerate() {
                assert_eq!(*kind, now[i].0, "at {speed} words a second a block turned into another");
                assert!(now[i].1.starts_with(text), "at {speed} words a second {text:?} turned into {:?}", now[i].1);
                assert!(i + 1 == before.len() || now[i].1 == *text, "a block above the end changed: {text:?} to {:?}", now[i].1);
            }
            before = now;
        }
        assert_eq!(seen.drawn.last().unwrap(), REPLY, "the end is the server's text");
    }
}

#[test]
fn a_block_that_cannot_be_half_drawn_comes_whole() {
    let seen = play(REPLY, &bursts(REPLY, 30.0));
    let tables: Vec<usize> = seen.drawn.iter().flat_map(|d| parse(d)).filter_map(|b| if let Block::Table(t) = b { Some(t.rows.len()) } else { None }).collect();
    assert!(!tables.is_empty() && tables.iter().all(|n| *n == 2), "{tables:?}");
    for d in &seen.drawn {
        assert!(!parse(d).iter().any(|b| matches!(b, Block::Md(MdBlock::Code { lang, .. }) if lang == "card")), "a card began as code");
    }
}

#[test]
fn bursts_come_out_evenly_and_never_late() {
    let plain = "word and more of it, ".repeat(400);
    for speed in [30.0, 200.0, 600.0] {
        let arrivals = bursts(&plain, speed);
        let seen = play(&plain, &arrivals);
        assert!(seen.late <= 400.0, "{speed}: {} ms behind", seen.late);
        assert_eq!(seen.all, 0, "{speed}: nothing was thrown on the page");
        // Once going, no frame brings much more than its share.
        let share = speed * 6.0 * FRAME / 1000.0;
        let most = seen.shown.windows(2).skip(20).map(|w| w[1].1 - w[0].1).max().unwrap() as f64;
        assert!(most <= share * 3.0 + 12.0, "{speed}: {most} letters in one frame, the share is {share:.0}");
        let still = seen.shown.windows(2).skip(20).map(|w| w[1].0 - w[0].0).fold(0.0, f64::max);
        assert!(still <= 150.0, "{speed}: nothing for {still} ms in the middle");
    }
}

#[test]
fn the_rest_is_out_soon_after_the_end() {
    for speed in [30.0, 200.0, 600.0] {
        let seen = play(REPLY, &bursts(REPLY, speed));
        assert!(seen.end <= END_MS + 2.0 * FRAME, "{speed}: {} ms after the end", seen.end);
    }
}

#[test]
fn a_big_backlog_is_there_at_once() {
    let long = "Words upon words. ".repeat(200);
    let mut f = Flow::default();
    f.arrive("Hello ", false, 0.0);
    f.step(0.0);
    f.arrive(&format!("Hello {long}"), false, 100.0);
    assert_eq!(f.step(110.0), Step::All);
    assert_eq!(f.shown(), long.len() + 6);
}

#[test]
fn a_window_that_was_away_plays_nothing_back() {
    let mut f = Flow::default();
    f.arrive("One two three ", false, 0.0);
    f.step(16.0);
    f.arrive("One two three four five six seven ", false, 40.0);
    assert_eq!(f.step(16.0 + AWAY_MS + 100.0), Step::All);
    assert_eq!(f.drawn(), "One two three four five six seven");
}

#[test]
fn an_answer_that_was_there_does_not_move() {
    let mut f = Flow::opened(REPLY, true, 0.0);
    assert_eq!(f.step(0.0), Step::All);
    assert!(f.is_out() && !f.is_moving());
    assert_eq!(f.drawn(), REPLY);
    // What comes after that does.
    let mut f = Flow::opened("Already here. ", false, 0.0);
    assert_eq!(f.step(0.0), Step::All);
    f.arrive("Already here. And more. ", false, 50.0);
    let steps: Vec<Step> = (1..40).map(|i| f.step(50.0 + f64::from(i) * FRAME)).collect();
    assert!(steps.contains(&Step::Words) && !steps.contains(&Step::All));
}

#[test]
fn a_changed_text_is_shown_as_it_is() {
    let mut f = Flow::opened("The first try. ", false, 0.0);
    f.step(0.0);
    f.arrive("Another text altogether.", true, 10.0);
    assert_eq!(f.step(20.0), Step::All);
    assert_eq!(f.drawn(), "Another text altogether.");
}

#[test]
fn a_word_is_shown_when_it_is_whole_or_when_it_was_waited_for() {
    let mut f = Flow::default();
    f.arrive("Good mor", false, 0.0);
    for i in 0..22 {
        f.step(f64::from(i) * FRAME);
    }
    assert_eq!(f.drawn(), "Good");
    for i in 22..40 {
        f.step(f64::from(i) * FRAME);
    }
    assert_eq!(f.drawn(), "Good mor");
}

#[test]
fn a_mark_that_never_closes_is_a_letter() {
    let text = "Note* that 5 *6 is thirty\nand **more** follows.";
    let seen = play(text, &bursts(text, 1000.0));
    assert_eq!(seen.drawn.last().unwrap(), text);
    let mut f = Flow::opened("a **bold wor", false, 0.0);
    f.step(0.0);
    f.step(WORD_WAIT_MS + 1.0);
    f.step(WORD_WAIT_MS + 20.0);
    assert_eq!(f.drawn(), "a **bold wor**");
}

#[test]
fn any_place_to_cut_is_safe() {
    let odd = ["```", "~~~\n", "$$", "| a |\n|--", "[", "[a](", "![x](files/", "> ", "> [!", "- ", "- [", "é**ü", "``\n``", "\\", "\\(", "$x", "*", "#", "1.", "\n\n\n", "   ", "```ui\n{", "```rust\n", "a | b\n---|---\n1 | 2"];
    for text in odd {
        for done in [false, true] {
            let mut f = Flow::default();
            f.arrive(text, done, 0.0);
            for i in 0..90 {
                f.step(f64::from(i) * FRAME);
                let _ = f.drawn();
            }
            assert_eq!(f.is_out(), done, "{text:?}");
            if done {
                assert_eq!(f.drawn(), text);
            }
        }
    }
}

/// Whatever an answer is made of and wherever it stands when it ends, frames that go on have all
/// of it out in `END_MS`, and without any frame `finish` has.
#[test]
fn an_answer_that_ends_anywhere_is_whole_in_time() {
    use hearth_core::rich_flow::timing::{END_MS, WORD_WAIT_MS};
    const TEXT: &str = "## A *slow* day\n\nStart with **the ridge\n- [ ] one `cash\n- a [link](https://example.com\n\n| a | b |\n|---|---|\n| 1 | 2\n\n```python\nx = [1,\n```\n$$\na + b\n$$\n```ui\n{\"type\":\"stat\"\n```\n> [!note] Turn \\(x\n~~~\nlast ü";
    for (cut, _) in TEXT.char_indices().chain([(TEXT.len(), ' ')]) {
        // It ends as it stands, or with more; soon after the first word, or long after.
        for (end, wait) in [(cut, 0.0), (cut, 150.0), (cut, WORD_WAIT_MS + 50.0), (TEXT.len(), 150.0)] {
            let mut f = Flow::default();
            f.arrive(&TEXT[..cut], false, 0.0);
            let mut now = 0.0;
            while now < wait {
                now += 16.0;
                f.step(now);
            }
            f.arrive(&TEXT[..end], true, now);
            let mut still = f;
            let ended = now;
            while now < ended + END_MS + 32.0 {
                now += 16.0;
                still.step(now);
            }
            assert!(still.is_out() && !still.is_moving(), "cut at {cut}, ended at {end} after {wait} ms: {:?}", still.drawn());
            assert_eq!(still.drawn(), TEXT[..end]);
            assert!(!still.finish(), "nothing is left to finish");

            let mut f = Flow::default();
            f.arrive(&TEXT[..cut], false, 0.0);
            f.step(16.0);
            assert!(!f.finish(), "it has not ended");
            f.arrive(&TEXT[..end], true, 32.0);
            f.finish();
            assert!(f.is_out() && !f.is_moving() && f.drawn() == TEXT[..end], "cut at {cut}");
        }
    }
}
