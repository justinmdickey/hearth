//! An answer on the page. One that was there is simply drawn; one that is arriving is let out
//! word by word by a [`Flow`] on the frame clock, and its newest words come in softly.

use std::cell::{Cell, RefCell};
use std::rc::Rc;
use std::time::{Duration, Instant};

use adw::prelude::*;
use gtk::glib;

use hearth_core::markdown::MdBlock;
use hearth_core::rich as read;
use hearth_core::rich_copy;
use hearth_core::rich_flow::timing::SETTLED_MS;
use hearth_core::rich_flow::{Flow, Step};
use hearth_core::speed::LastRun;
use hearth_core::transcript::{Block, Ending, Item};

use super::chat_pane::ChatPane;
use super::rich::{self, column, Ctx, Env};
use super::rich_draw::Lane;
use super::rich_pick::copy_button;
use super::rich_soft::{self, Soft};
use super::text::calm;
use super::{aloud, blocks};

/// The page is looked after this often when no frame comes (a window that is not in sight).
const UNSEEN: Duration = Duration::from_millis(100);

thread_local! {
    /// Draws what arrives at once, as before words were let out (measurements only).
    pub static HARD: Cell<bool> = const { Cell::new(false) };
    /// No frame and no timer brings an answer in (the walk: what is left then is the last resort).
    pub static STALLED: Cell<bool> = const { Cell::new(false) };
    /// How often and how long answers were drawn, and the longest (measurements only).
    pub static DRAWS: Cell<(u32, Duration, Duration)> = const { Cell::new((0, Duration::ZERO, Duration::ZERO)) };
}

fn clock() -> f64 {
    glib::monotonic_time() as f64 / 1000.0
}

pub struct AnswerRow {
    pub root: gtk::Box,
    pub ctx: Rc<Ctx>,
    inner: Rc<RefCell<Inner>>,
}

struct Inner {
    root: gtk::Box,
    ctx: Rc<Ctx>,
    /// Lets the words out while the answer arrives. An answer that was complete has none.
    flow: Option<Flow>,
    /// All that has arrived, for Copy.
    arrived: Rc<RefCell<String>>,
    live: bool,
    ending: Ending,
    blocks: Vec<read::Block>,
    widgets: Vec<gtk::Widget>,
    /// The words that are coming in.
    moving: Vec<Soft>,
    note: Option<gtk::Widget>,
    /// Copies all of it, reads it aloud; seen under the mouse once the answer is whole.
    tools: gtk::Box,
    /// The model that wrote it, where Claude and own models take turns.
    author: gtk::Label,
    /// What the run did that ended with this answer.
    run: gtk::Label,
    ticking: bool,
    /// Counts the times frames were asked for: what an earlier time started ends by itself.
    turn: u64,
    /// Its end is known, and that it will be whole is seen to.
    ends: bool,
    last: Instant,
}

impl AnswerRow {
    /// `new` is an answer that began while its chat was open: it comes in from its first word.
    pub fn new(pane: &Rc<ChatPane>, item: &Item, new: bool) -> AnswerRow {
        AnswerRow::with(Ctx::new(pane, &item.key), item, new, true)
    }

    /// One to read only.
    pub fn still(env: &Rc<Env>, item: &Item, later: &[String]) -> AnswerRow {
        let ctx = Ctx::still(env, &item.key);
        if !later.is_empty() {
            ctx.set_later(later);
        }
        AnswerRow::with(ctx, item, false, false)
    }

    fn with(ctx: Rc<Ctx>, item: &Item, new: bool, reads: bool) -> AnswerRow {
        let root = column(10);
        let Block::Text { text, .. } = &item.block else { unreachable!("an answer is text") };
        let flow = match (HARD.get(), new, item.live) {
            (true, ..) | (_, false, false) => None,
            (_, true, _) => Some(Flow::default()),
            (_, false, true) => Some(Flow::opened(text, false, clock())),
        };
        root.add_css_class("answer-row");
        root.add_css_class("c-blocks");
        let arrived: Rc<RefCell<String>> = Rc::default();
        let all = arrived.clone();
        let tools = gtk::Box::builder().spacing(4).halign(gtk::Align::Start).css_classes(["copy-line"]).build();
        let run = rich::words("", &["run-line", "small", "muted", "nums"]);
        run.set_visible(false);
        let author = rich::words("", &["run-line", "small", "muted"]);
        author.set_visible(false);
        tools.append(&author);
        tools.append(&run);
        let whose = ctx.clone();
        tools.append(&copy_button(move || rich_copy::answer(&whose.shown(&all.borrow()))));
        if reads {
            let (all, whose) = (arrived.clone(), ctx.clone());
            tools.append(&aloud::button(&item.key, move || whose.shown(&all.borrow())));
        }
        root.append(&rich::in_column(&tools));
        let inner = Inner {
            root: root.clone(),
            ctx: ctx.clone(),
            flow,
            arrived,
            live: false,
            ending: Ending::Open,
            blocks: Vec::new(),
            widgets: Vec::new(),
            moving: Vec::new(),
            note: None,
            tools,
            author,
            run,
            ticking: false,
            turn: 0,
            ends: false,
            last: Instant::now(),
        };
        let row = AnswerRow { root, ctx, inner: Rc::new(RefCell::new(inner)) };
        row.update(item);
        row
    }

    pub fn set_run(&self, run: Option<LastRun>) {
        self.inner.borrow_mut().set_run(run);
    }

    pub fn set_author(&self, name: Option<String>) {
        let me = self.inner.borrow();
        let name = name.unwrap_or_default();
        if me.author.label() != name {
            me.author.set_label(&name);
            me.author.set_visible(!name.is_empty());
        }
    }

    pub fn update(&self, item: &Item) {
        let Block::Text { text, ending } = &item.block else { return };
        self.ctx.set(&item.entry, *ending == Ending::Open);
        let mut me = self.inner.borrow_mut();
        let first = me.widgets.is_empty();
        let same = *me.arrived.borrow() == *text && me.live == item.live && !first;
        (me.live, me.ending) = (item.live, *ending);
        me.arrived.replace(text.clone());
        let now = clock();
        match me.flow.as_mut() {
            None if same => {}
            None => {
                let shown = if item.live { read::visible(text) } else { text };
                me.draw(shown, None);
            }
            Some(flow) => {
                flow.arrive(text, !item.live, now);
                // What was there before the chat was opened is there on the first frame.
                if first {
                    me.step(now);
                }
            }
        }
        me.end();
        // Frames bring the rest in. Should they stay away, the answer is whole all the same.
        let ends = !item.live && me.is_moving();
        let known = std::mem::replace(&mut me.ends, ends);
        drop(me);
        self.run();
        if ends && !known {
            let weak = Rc::downgrade(&self.inner);
            glib::timeout_add_local_once(Duration::from_millis(SETTLED_MS as u64), move || {
                if let Some(me) = weak.upgrade() {
                    me.borrow_mut().settle();
                }
            });
        }
    }

    /// All of the answer that can be read, as it is copied.
    pub fn copied(&self) -> String {
        let me = self.inner.borrow();
        let all = me.arrived.borrow();
        if me.live {
            return rich_copy::answer(read::visible(&all));
        }
        rich_copy::answer(&self.ctx.shown(&all))
    }

    /// Words are still on their way in (dev walk).
    pub fn is_moving(&self) -> bool {
        self.inner.borrow().is_moving()
    }

    /// The widget of its block number `n`.
    pub fn block(&self, n: usize) -> Option<gtk::Widget> {
        self.inner.borrow().widgets.get(n).cloned()
    }

    /// Its frames end here, whatever is still to come in (dev walk).
    pub fn drop_frames(&self) {
        self.inner.borrow_mut().turn += 1;
    }

    /// Asks for frames while there is something to let out or to bring in.
    fn run(&self) {
        {
            let mut me = self.inner.borrow_mut();
            if me.ticking || !me.is_moving() || STALLED.get() {
                return;
            }
            me.ticking = true;
            me.turn += 1;
            me.last = Instant::now();
        }
        let turn = self.inner.borrow().turn;
        let weak = Rc::downgrade(&self.inner);
        self.root.add_tick_callback(move |_, clock| {
            let Some(me) = weak.upgrade() else { return glib::ControlFlow::Break };
            if me.borrow().turn != turn {
                return glib::ControlFlow::Break;
            }
            let on = me.borrow_mut().frame(clock.frame_time() as f64 / 1000.0);
            if on {
                glib::ControlFlow::Continue
            } else {
                glib::ControlFlow::Break
            }
        });
        // No frames come to a window that is not in sight; the words go on all the same.
        let weak = Rc::downgrade(&self.inner);
        glib::timeout_add_local(UNSEEN, move || {
            let Some(me) = weak.upgrade() else { return glib::ControlFlow::Break };
            let mut me = me.borrow_mut();
            if me.turn != turn {
                return glib::ControlFlow::Break;
            }
            if me.ticking && me.last.elapsed() >= UNSEEN {
                me.step(clock());
                me.end();
            }
            if me.ticking {
                glib::ControlFlow::Continue
            } else {
                glib::ControlFlow::Break
            }
        });
    }
}

impl Inner {
    fn is_moving(&self) -> bool {
        !self.moving.is_empty() || self.flow.as_ref().is_some_and(Flow::is_moving)
    }

    fn frame(&mut self, now: f64) -> bool {
        self.step(now);
        self.moving.retain(|s| s.frame(now));
        self.end();
        self.last = Instant::now();
        self.ticking = self.is_moving();
        self.ticking
    }

    /// The answer has ended a while ago: all of it is there and nothing moves.
    fn settle(&mut self) {
        // It went on after all.
        if self.live || !std::mem::take(&mut self.ends) || !self.is_moving() {
            return;
        }
        if self.flow.as_mut().is_some_and(Flow::finish) {
            let text = self.arrived.borrow().clone();
            self.draw(&text, Some(None));
        }
        self.moving.drain(..).for_each(|s| s.still());
        self.widgets.iter().flat_map(rich_soft::softs).for_each(|s| s.still());
        self.turn += 1;
        self.ticking = false;
        self.end();
    }

    /// Lets out what is due at `now`.
    fn step(&mut self, now: f64) {
        let Some(flow) = self.flow.as_mut() else { return };
        match flow.step(now) {
            Step::Nothing => {}
            step => {
                let text = flow.drawn();
                self.draw(&text, Some((step == Step::Words && rich_soft::moves()).then_some(now)));
            }
        }
    }

    /// What the last run did, under the answer it ended with.
    fn set_run(&mut self, run: Option<LastRun>) {
        let says = run.map(|r| r.line()).unwrap_or_default();
        if self.run.label() != says {
            self.run.set_label(&says);
            self.run.set_visible(!says.is_empty());
        }
    }

    /// Below the answer, once all of it is there: that it did not end as it should.
    fn end(&mut self) {
        if let Some(note) = self.note.take() {
            self.root.remove(&note);
        }
        let whole = !self.live && self.flow.as_ref().is_none_or(Flow::is_out);
        self.tools.parent().iter().for_each(|w| w.set_visible(!self.widgets.is_empty()));
        self.tools.set_sensitive(whole);
        if !whole {
            return;
        }
        let words = match self.ending {
            Ending::Stopped => "Stopped",
            Ending::Failed => "Did not finish",
            Ending::Open | Ending::End => return,
        };
        let note = rich::in_lines(&blocks::plain_label(words, "note"));
        self.root.insert_child_after(&note, self.widgets.last());
        self.note = Some(note);
    }

    /// Draws `text`. Blocks that did not change are not touched, and one that grew keeps its
    /// widgets. `soft` is for an answer that is let out: what is new comes in at that time, or
    /// is simply there.
    fn draw(&mut self, text: &str, soft: Option<Option<f64>>) {
        let began = Instant::now();
        let born = soft.flatten();
        let blocks = read::parse(text);
        let same = self.blocks.iter().zip(&blocks).take_while(|(a, b)| a == b).count();
        let mut from = same;
        if let (Some(old), Some(new)) = (self.blocks.get(same).cloned(), blocks.get(same)) {
            if self.grow(&old, new, &self.widgets[same].clone(), born) {
                from = same + 1;
            }
        }
        let mut old: Vec<gtk::Widget> = self.widgets.drain(from..).collect();
        for (i, block) in blocks.iter().enumerate().skip(from) {
            let mut w = self.build(block, i);
            if soft.is_some() {
                w = rich_soft::soften(w);
            }
            let new = !old.first().is_some_and(|_| i == from && self.blocks.get(i).is_some_and(|b| std::mem::discriminant(b) == std::mem::discriminant(block)));
            if let Some(born) = born {
                self.bring_in(block, &w, if new { None } else { old.first() }, born);
            }
            let w = if rich::is_text(block) { rich::in_lines(&w) } else { rich::in_column(&w) };
            // Above a note that is still there.
            self.root.insert_child_after(&w, self.widgets.last());
            self.widgets.push(w);
        }
        for w in old.drain(..) {
            self.root.remove(&w);
        }
        self.blocks = blocks;
        let took = began.elapsed();
        let (n, all, longest) = DRAWS.get();
        DRAWS.set((n + 1, all + took, longest.max(took)));
    }

    fn build(&self, block: &read::Block, i: usize) -> gtk::Widget {
        let read::Block::Md(MdBlock::Code { lang, text }) = block else { return rich::block(&self.ctx, block, &self.ctx.id(i)) };
        let (arrived, shown) = (self.arrived.clone(), text.clone());
        blocks::code_block_of(lang, text, move || match read::parse(&arrived.borrow()).into_iter().nth(i) {
            Some(read::Block::Md(MdBlock::Code { text, .. })) => text,
            _ => shown.clone(),
        })
    }

    /// A block that was not there, or one like `old` that says more.
    fn bring_in(&mut self, block: &read::Block, w: &gtk::Widget, old: Option<&gtk::Widget>, born: f64) {
        use read::Block as B;
        let before = old.map(rich_soft::softs).unwrap_or_default();
        let blur = match block {
            B::Md(MdBlock::Code { .. }) => false,
            B::Md(MdBlock::Rule | MdBlock::Table { .. }) => return rich_soft::arrive(w),
            B::Md(_) | B::Callout(..) | B::Checklist { .. } => true,
            // A card, a chart, a page: whole, once.
            _ => {
                return if old.is_none() {
                    rich_soft::arrive(w)
                }
            }
        };
        match block {
            B::Md(MdBlock::Code { .. }) | B::Callout(..) if old.is_none() => rich_soft::arrive(w),
            B::Md(MdBlock::List { .. }) if old.is_none() => bullets(w),
            _ => {}
        }
        for (i, s) in rich_soft::softs(w).into_iter().enumerate() {
            let mut from = 0;
            if let Some(b) = before.get(i) {
                from = b.label().map_or(0, |l| l.text().len());
                s.take_over(b);
            }
            s.mark(from, born, blur);
            self.keep(s);
        }
    }

    fn keep(&mut self, s: Soft) {
        if s.is_moving() && !self.moving.contains(&s) {
            self.moving.push(s);
        }
    }

    /// Puts the new words into the widgets that are there. False when they have to be built.
    fn grow(&mut self, old: &read::Block, new: &read::Block, w: &gtk::Widget, born: Option<f64>) -> bool {
        use read::Block::Md;
        let Some(inner) = w.downcast_ref::<Lane>().and_then(|c| c.child()) else { return false };
        match (old, new) {
            (Md(MdBlock::Para(_)), Md(MdBlock::Para(m))) | (Md(MdBlock::Quote(_)), Md(MdBlock::Quote(m))) => self.put(&inner, m, born),
            (Md(MdBlock::Heading(a, _)), Md(MdBlock::Heading(b, m))) if a == b => self.put(&inner, m, born),
            (Md(MdBlock::Code { lang: a, .. }), Md(MdBlock::Code { lang: b, text })) if a == b => {
                let softs = rich_soft::softs(&inner);
                let [s] = softs.as_slice() else { return false };
                let Some(l) = s.label() else { return false };
                let from = l.text().len();
                l.set_label(text);
                if let Some(born) = born {
                    s.mark(from, born, false);
                    self.keep(s.clone());
                }
                true
            }
            (Md(MdBlock::List { start: a, items: before }), Md(MdBlock::List { start: b, items })) if a == b && items.len() >= before.len() && items[..before.len() - 1] == before[..before.len() - 1] => {
                let Some(list) = inner.downcast_ref::<gtk::Box>() else { return false };
                let n = before.len();
                if items[n - 1] != before[n - 1] {
                    let Some(line) = list.last_child().and_then(|l| l.last_child()) else { return false };
                    if !self.put(&line, &items[n - 1], born) {
                        return false;
                    }
                }
                if items.len() > n {
                    let more = MdBlock::List { start: a.map(|s| s + n as u64), items: items[n..].to_vec() };
                    let mut more = rich::block(&self.ctx, &Md(more), "");
                    if inner.last_child().and_then(|l| l.last_child()).is_some_and(|l| l.is::<Soft>()) {
                        more = rich_soft::soften(more);
                    }
                    if let Some(born) = born {
                        bullets(&more);
                        for s in rich_soft::softs(&more) {
                            s.mark(0, born, true);
                            self.keep(s);
                        }
                    }
                    while let Some(line) = more.first_child() {
                        more.downcast_ref::<gtk::Box>().expect("a list is a box").remove(&line);
                        list.append(&line);
                    }
                }
                true
            }
            _ => false,
        }
    }

    /// New markup for a label that says more now.
    fn put(&mut self, w: &gtk::Widget, markup: &str, born: Option<f64>) -> bool {
        let soft = w.downcast_ref::<Soft>();
        let Some(l) = soft.and_then(Soft::label).or_else(|| w.downcast_ref::<gtk::Label>().cloned()) else { return false };
        let from = l.text().len();
        l.set_markup(&rich::with_targets(markup.trim_start_matches('\t')));
        calm(&l);
        if let (Some(s), Some(born)) = (soft, born) {
            s.mark(from, born, true);
            self.keep(s.clone());
        }
        true
    }
}

/// The marks in front of the lines of a list.
fn bullets(list: &gtk::Widget) {
    let mut at = list.first_child();
    while let Some(line) = at {
        if let Some(mark) = line.first_child() {
            rich_soft::arrive(&mark);
        }
        at = line.next_sibling();
    }
}
