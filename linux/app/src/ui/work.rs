//! A run of work steps as one quiet line: what happens now, then what was done. A press opens its
//! steps in the panel at the right. Subagents at work keep their cards under the line, and
//! questions are rows of their own and never in here.

use std::cell::RefCell;
use std::rc::{Rc, Weak};

use gtk::accessible;
use gtk::prelude::*;
use hearth_core::transcript::ItemRef;
use hearth_core::work::Work;

use super::blocks;
use super::chat_pane::{ChatPane, RowSpec};
use super::icons;
use super::rich::{column, words};

pub struct WorkRow {
    pub root: gtk::Widget,
    pane: Weak<ChatPane>,
    work: RefCell<Work>,
    head: gtk::Button,
    label: gtk::Label,
    took: gtk::Label,
    errors: gtk::Label,
    body: gtk::Box,
    drawn: RefCell<Vec<(ItemRef, gtk::Widget)>>,
}

impl WorkRow {
    pub fn new(pane: &Rc<ChatPane>, work: &Work) -> Rc<WorkRow> {
        let arrow = icons::image("chevron");
        let (label, took, errors) = (words("", &["small", "dim"]), words("", &["small", "muted", "nums"]), words("", &["small", "error-text"]));
        took.set_wrap(false);
        errors.set_wrap(false);
        let line = gtk::Box::builder().spacing(8).build();
        line.append(&label);
        line.append(&took);
        line.append(&errors);
        line.append(&arrow);
        let head = gtk::Button::builder().child(&line).halign(gtk::Align::Start).build();
        head.add_css_class("work-head");
        let body = column(10);
        body.add_css_class("work-body");
        let all = column(2);
        all.append(&head);
        all.append(&body);
        let row = Rc::new(WorkRow { root: super::rich::in_column(&all), pane: Rc::downgrade(pane), work: RefCell::new(work.clone()), head, label, took, errors, body, drawn: RefCell::default() });
        let me = Rc::downgrade(&row);
        row.head.connect_clicked(move |_| {
            let Some(row) = me.upgrade() else { return };
            if let Some(pane) = row.pane.upgrade() {
                pane.toggle_steps(&row.work());
            }
        });
        row.draw();
        row
    }

    /// The same work with more, or other, steps.
    pub fn update(&self, work: &Work) {
        self.work.replace(work.clone());
        self.draw();
        if let Some(pane) = self.pane.upgrade() {
            pane.steps.update(work);
        }
    }

    pub fn work(&self) -> Work {
        self.work.borrow().clone()
    }

    /// Says whether its steps are in the panel.
    pub fn mark(&self) {
        let open = self.pane.upgrade().is_some_and(|p| p.steps.shows(&self.work.borrow().key));
        self.head.update_state(&[accessible::State::Expanded(Some(open))]);
        if open {
            self.head.add_css_class("on");
        } else {
            self.head.remove_css_class("on");
        }
    }

    fn draw(&self) {
        let work = self.work.borrow();
        self.label.set_label(&work.says());
        for (l, says) in [(&self.took, work.took()), (&self.errors, work.errors())] {
            l.set_visible(says.is_some());
            l.set_label(&says.unwrap_or_default());
        }
        self.head.update_property(&[accessible::Property::Label(&format!("{}. Steps", work.line()))]);
        self.mark();
        let items = work.going();
        let mut drawn = self.drawn.borrow_mut();
        let was = drawn.len();
        let same = drawn.iter().zip(&items).take_while(|((old, _), new)| old == *new).count();
        for (_, w) in drawn.drain(same..) {
            self.body.remove(&w);
        }
        if let Some(pane) = self.pane.upgrade() {
            for i in items.into_iter().skip(same) {
                let w = blocks::build(&pane, &RowSpec::Item(i.clone()), false).0;
                self.body.append(&w);
                // One that was not there, in work that is going on.
                if was > 0 && drawn.len() >= was {
                    super::rich_soft::arrive(&w);
                }
                drawn.push((i, w));
            }
        }
        self.body.set_visible(!drawn.is_empty());
    }
}
