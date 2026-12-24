//! The steps of a turn's work in the panel at the right: a row for each, which opens in place to
//! all of what ran, what came back and what changed. While the work goes on it follows, unless
//! the person has moved it.

use std::cell::{Cell, RefCell};
use std::collections::HashSet;
use std::rc::{Rc, Weak};

use adw::prelude::*;
use gtk::{accessible, glib};
use hearth_core::approval as rules;
use hearth_core::steps::{self, Part};
use hearth_core::transcript::{Block, ItemRef, StepState};
use hearth_core::work::{Work, WorkState, PAGE};

use super::blocks;
use super::chat_pane::{ChatPane, RowSpec};
use super::group;
use super::icons;
use super::panel::{self, NewTab};
use super::rich::{action, column, words};

/// The panel's tab for steps: there is one, whichever turn it shows.
pub const TAB: &str = "steps";
/// So much of a text is drawn at first. Copy always takes all of it.
const LINES: usize = 200;
const LETTERS: usize = 20_000;

struct Row {
    item: ItemRef,
    widget: gtk::Widget,
    /// What gets the keyboard, for a row that opens.
    head: Option<gtk::Button>,
}

#[derive(Default)]
pub struct StepsView {
    pub root: gtk::Box,
    says: gtk::Label,
    fails: gtk::Button,
    earlier: gtk::Button,
    list: gtk::Box,
    pub scroller: gtk::ScrolledWindow,
    pane: RefCell<Weak<ChatPane>>,
    work: RefCell<Option<Work>>,
    rows: RefCell<Vec<Row>>,
    open: RefCell<HashSet<String>>,
    shown: Cell<usize>,
    /// The newest step is kept in sight.
    follow: Cell<bool>,
    /// The next failed step to jump to.
    fail: Cell<usize>,
}

impl StepsView {
    pub fn new() -> Rc<StepsView> {
        let says = words("", &["small", "dim"]);
        says.set_hexpand(true);
        let fails = action("");
        fails.add_css_class("error-text");
        let top = gtk::Box::builder().spacing(12).margin_start(16).margin_end(16).margin_bottom(8).build();
        top.append(&says);
        top.append(&fails);
        let earlier = action("");
        earlier.set_halign(gtk::Align::Start);
        let list = group::plain();
        let all = column(4);
        all.set_margin_start(16);
        all.set_margin_end(16);
        all.set_margin_bottom(16);
        all.append(&earlier);
        all.append(&list);
        let scroller = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).vexpand(true).child(&all).build();
        super::rubber::band(&scroller);
        // It takes the keyboard as a whole: a row that got it would be scrolled to.
        let root = gtk::Box::builder().orientation(gtk::Orientation::Vertical).focusable(true).accessible_role(gtk::AccessibleRole::Group).build();
        root.update_property(&[accessible::Property::Label("Steps")]);
        root.add_css_class("steps");
        root.append(&top);
        root.append(&scroller);
        let view = Rc::new(StepsView { root, says, fails, earlier, list, scroller, shown: Cell::new(PAGE), follow: Cell::new(true), ..StepsView::default() });
        let a = view.scroller.vadjustment();
        let me = Rc::downgrade(&view);
        a.connect_changed(move |a| {
            if me.upgrade().is_some_and(|v| v.follow.get()) {
                a.set_value(a.upper() - a.page_size());
            }
        });
        let me = Rc::downgrade(&view);
        a.connect_value_changed(move |a| {
            if let Some(v) = me.upgrade() {
                v.follow.set(v.is_live() && a.upper() - a.page_size() - a.value() < 24.0);
            }
        });
        let me = Rc::downgrade(&view);
        view.fails.connect_clicked(move |_| me.upgrade().iter().for_each(|v| v.next_failure()));
        let me = Rc::downgrade(&view);
        view.earlier.connect_clicked(move |_| {
            if let Some(v) = me.upgrade() {
                v.shown.set(v.shown.get() + PAGE);
                v.keep_from_end(|v| v.draw(true));
            }
        });
        view
    }

    pub fn wire(&self, pane: &Rc<ChatPane>) {
        self.pane.replace(Rc::downgrade(pane));
    }

    fn is_live(&self) -> bool {
        self.work.borrow().as_ref().is_some_and(|w| w.state == WorkState::Live)
    }

    /// The panel shows the steps of this work.
    pub fn shows(&self, key: &str) -> bool {
        self.work.borrow().as_ref().is_some_and(|w| w.key == key) && panel::get().is_some_and(|p| p.shown().as_deref() == Some(TAB))
    }

    /// Opens the panel with this work.
    pub fn open(self: &Rc<Self>, work: &Work) {
        let Some(panel) = panel::get() else { return };
        let other = self.work.borrow().as_ref().is_none_or(|w| w.key != work.key);
        self.work.replace(Some(work.clone()));
        if other {
            self.open.borrow_mut().clear();
            self.shown.set(PAGE);
            self.fail.set(0);
            self.scroller.vadjustment().set_value(0.0);
            self.follow.set(self.is_live());
        }
        self.draw(other);
        let me = Rc::downgrade(self);
        let closed = move || {
            if let Some(v) = me.upgrade() {
                v.work.replace(None);
                v.clear();
            }
        };
        panel.open(NewTab { key: TAB.to_owned(), title: "Steps".to_owned(), child: self.root.clone().upcast(), closed: Box::new(closed) });
    }

    /// The chat was drawn again with this work in it. The work that is shown went on, or became
    /// a part of the line above it, when what stood between them turned out to be a note.
    pub fn update<'a>(self: &Rc<Self>, all: impl Iterator<Item = &'a Work>) {
        let Some(old) = self.work.borrow().clone() else { return };
        let first = old.items.first().map(|i| i.key.as_str());
        let Some(new) = all.into_iter().find(|w| w.items.iter().any(|i| Some(i.key.as_str()) == first)) else { return };
        if *new == old {
            return;
        }
        let same = new.key == old.key;
        self.work.replace(Some(new.clone()));
        if same || self.follow.get() {
            self.draw(!same);
        } else {
            self.shown.set(self.shown.get() + new.items.len().saturating_sub(old.items.len()));
            self.keep_from_end(|v| v.draw(true));
        }
    }

    fn clear(&self) {
        for r in self.rows.borrow_mut().drain(..) {
            self.list.remove(&r.widget);
        }
    }

    /// Rows that did not change keep their widgets; one that did takes the place it had.
    fn draw(self: &Rc<Self>, afresh: bool) {
        let Some(work) = self.work.borrow().clone() else { return };
        self.says.set_label(&[Some(work.says()), work.took()].into_iter().flatten().collect::<Vec<_>>().join(" · ").replace(" min ", "\u{a0}min\u{a0}"));
        let failed = work.failures().len();
        self.fails.set_visible(failed > 0);
        self.fails.set_label(&format!("{failed} failed"));
        self.fails.update_property(&[accessible::Property::Label(&format!("{failed} failed. Go to the next one"))]);
        let hidden = work.items.len().saturating_sub(self.shown.get());
        self.earlier.set_visible(hidden > 0);
        self.earlier.set_label(&format!("Show earlier steps · {hidden} more"));
        if afresh {
            self.clear();
        }
        // More steps came: the first of those drawn leave for the button above.
        let first = work.items.get(hidden).map(|i| i.key.clone());
        while self.rows.borrow().first().is_some_and(|r| Some(&r.item.key) != first.as_ref()) {
            let r = self.rows.borrow_mut().remove(0);
            self.list.remove(&r.widget);
        }
        let Some(pane) = self.pane.borrow().upgrade() else { return };
        let items = &work.items[hidden..];
        for (n, item) in items.iter().enumerate() {
            let known = self.rows.borrow().get(n).map(|r| r.item == *item);
            if known == Some(true) {
                continue;
            }
            let old = (known == Some(false)).then(|| self.rows.borrow_mut().remove(n));
            let had = old.as_ref().and_then(|r| r.head.as_ref()).is_some_and(|h| h.is_focus());
            let row = self.row(&pane, item);
            let before = n.checked_sub(1).map(|n| self.rows.borrow()[n].widget.clone());
            self.list.insert_child_after(&row.widget, before.as_ref());
            if let Some(h) = row.head.as_ref().filter(|_| had) {
                h.grab_focus();
            }
            if let Some(old) = old {
                self.list.remove(&old.widget);
            } else if !afresh {
                super::rich_soft::arrive(&row.widget);
            }
            self.rows.borrow_mut().insert(n, row);
        }
        for r in self.rows.borrow_mut().drain(items.len()..) {
            self.list.remove(&r.widget);
        }
    }

    fn row(self: &Rc<Self>, pane: &Rc<ChatPane>, item: &ItemRef) -> Row {
        let Block::Step(step) = &item.block else {
            let widget = blocks::build(pane, &RowSpec::Item(item.clone()), false).0;
            widget.add_css_class("step-note");
            return Row { item: item.clone(), widget, head: None };
        };
        let (title, about) = steps::titled(step);
        let title = words(&title, &["step"]);
        title.set_hexpand(true);
        let meta = words(&steps::took(step).unwrap_or_default(), &["small", "muted", "nums"]);
        meta.set_wrap(false);
        let arrow = icons::image("chevron");
        arrow.add_css_class("chevron");
        let line = gtk::Box::builder().spacing(8).build();
        line.append(&title);
        line.append(&meta);
        line.append(&arrow);
        let inside = column(1);
        inside.append(&line);
        if let Some(about) = about {
            let l = words(&about, &["mono", "small", "muted"]);
            l.set_wrap(false);
            l.set_ellipsize(gtk::pango::EllipsizeMode::End);
            inside.append(&l);
        }
        let head = gtk::Button::builder().child(&inside).build();
        head.add_css_class("row");
        head.add_css_class("step-row");
        match step.state {
            StepState::Failed => title.add_css_class("error-text"),
            StepState::Running => title.add_css_class("accent-text"),
            StepState::Done => {}
        }
        let body = column(8);
        body.add_css_class("step-body");
        let widget = column(0);
        widget.append(&head);
        widget.append(&body);
        let draw = {
            let (step, body, arrow, head) = (step.clone(), body.downgrade(), arrow.downgrade(), head.downgrade());
            move |open: bool| {
                let (Some(body), Some(arrow), Some(head)) = (body.upgrade(), arrow.upgrade(), head.upgrade()) else { return };
                if open && body.first_child().is_none() {
                    let parts = steps::parts(&step);
                    parts.iter().for_each(|p| body.append(&part(p)));
                    if !parts.iter().any(|p| matches!(p, Part::Output(_))) {
                        body.append(&words(if step.state == StepState::Running { "No output yet" } else { "No output" }, &["small", "muted"]));
                    }
                }
                body.set_visible(open);
                icons::set(&arrow, if open { "chevron-down" } else { "chevron" });
                head.update_state(&[accessible::State::Expanded(Some(open))]);
            }
        };
        draw(self.open.borrow().contains(&item.key));
        let (me, key) = (Rc::downgrade(self), item.key.clone());
        head.connect_clicked(move |_| {
            let Some(v) = me.upgrade() else { return };
            let was = v.open.borrow_mut().remove(&key);
            if !was {
                v.open.borrow_mut().insert(key.clone());
            }
            // It opens below the line that was pressed, which stays where it is.
            v.follow.set(false);
            draw(!was);
        });
        Row { item: item.clone(), widget: widget.upcast(), head: Some(head) }
    }

    /// Goes to the next failed step and opens it.
    fn next_failure(self: &Rc<Self>) {
        let Some(work) = self.work.borrow().clone() else { return };
        let failed = work.failures();
        if failed.is_empty() {
            return;
        }
        let key = failed[self.fail.get() % failed.len()].key.clone();
        self.fail.set(self.fail.get() + 1);
        if !self.rows.borrow().iter().any(|r| r.item.key == key) {
            self.shown.set(work.items.len());
            self.draw(true);
        }
        self.follow.set(false);
        let found = self.rows.borrow().iter().find(|r| r.item.key == key).map(|r| (r.head.clone(), r.widget.clone()));
        let Some((head, widget)) = found else { return };
        if let Some(h) = head.as_ref().filter(|_| !self.open.borrow().contains(&key)) {
            h.emit_clicked();
        }
        let (list, a) = (self.list.clone(), self.scroller.vadjustment());
        self.once_laid_out(move || {
            head.iter().for_each(|h| _ = h.grab_focus());
            if let Some(b) = widget.compute_bounds(&list) {
                a.set_value(f64::from(b.y()));
            }
        });
    }

    /// Keeps what is seen in its place while something is put above it.
    fn keep_from_end(self: &Rc<Self>, f: impl Fn(&Rc<Self>)) {
        let a = self.scroller.vadjustment();
        let from_end = a.upper() - a.value();
        self.follow.set(false);
        f(self);
        self.once_laid_out(move || a.set_value(a.upper() - from_end));
    }

    fn once_laid_out(&self, f: impl Fn() + 'static) {
        let frames = Cell::new(0);
        self.root.add_tick_callback(move |_, _| {
            frames.set(frames.get() + 1);
            if frames.get() < 3 {
                return glib::ControlFlow::Continue;
            }
            f();
            glib::ControlFlow::Break
        });
    }
}

/// One part of an opened step, with Copy.
fn part(p: &Part) -> gtk::Widget {
    match p {
        Part::Command(t) => text("Command", t),
        Part::Output(t) => text("Output", t),
        Part::Asked(t) => text("Asked", t),
        Part::Written(t) => text("Written", t),
        Part::Change(d) => {
            let whole = d.lines.iter().map(|l| l.1.as_str()).collect::<Vec<_>>().join("\n");
            let copy = action("Copy");
            copy.set_halign(gtk::Align::End);
            copy.connect_clicked(move |b| {
                b.clipboard().set_text(&whole);
                b.set_label("Copied");
            });
            let out = column(4);
            out.append(&super::rich::diff(d));
            out.append(&copy);
            out.upcast()
        }
    }
}

fn text(name: &str, all: &str) -> gtk::Widget {
    // Nothing that is hidden in a command stays hidden.
    let block = |shown: &str| {
        let owned = all.to_owned();
        blocks::code_block_of(name, &rules::visible(shown), move || owned.clone())
    };
    let Some(start) = first_part(all) else { return block(all) };
    let (first, whole) = (block(start), all.to_owned());
    let out = column(4);
    out.append(&first);
    let more = action("Show all");
    more.set_halign(gtk::Align::Start);
    let (name, out_, first_) = (name.to_owned(), out.downgrade(), first.downgrade());
    more.connect_clicked(move |b| {
        let (Some(out), Some(first)) = (out_.upgrade(), first_.upgrade()) else { return };
        let owned = whole.clone();
        out.remove(&first);
        out.prepend(&blocks::code_block_of(&name, &rules::visible(&whole), move || owned.clone()));
        b.set_visible(false);
    });
    out.append(&more);
    out.upcast()
}

/// The start of a very long text, or nothing when it is drawn whole.
fn first_part(all: &str) -> Option<&str> {
    let lines = all.split_inclusive('\n').take(LINES).map(str::len).sum::<usize>();
    let letters = all.char_indices().nth(LETTERS).map_or(all.len(), |(at, _)| at);
    let end = lines.min(letters);
    (end < all.len()).then(|| all[..end].trim_end())
}

#[cfg(test)]
mod tests {
    #[test]
    fn a_text_is_whole_or_says_that_it_goes_on() {
        assert_eq!(super::first_part("ls\ntest a == b\n"), None);
        assert_eq!(super::first_part(&"a\n".repeat(201)).unwrap().lines().count(), 200);
        assert_eq!(super::first_part(&"é".repeat(20_001)).unwrap().chars().count(), 20_000);
    }
}
