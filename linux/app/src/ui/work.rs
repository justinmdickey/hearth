//! A run of work steps as one quiet line that opens to its rows. What runs right now stays under
//! the line while it is closed; questions are rows of their own and never in here.

use std::cell::{Cell, RefCell};
use std::rc::{Rc, Weak};

use gtk::prelude::*;
use gtk::{accessible, glib};
use hearth_core::approval as rules;
use hearth_core::steps;
use hearth_core::transcript::{ItemRef, Step, StepState};
use hearth_core::work::{Work, PAGE};

use super::blocks;
use super::chat_pane::{ChatPane, RowSpec};
use super::rich::{column, words};
use super::text;

/// So much of a command is drawn at first.
const LINES: usize = 12;
const LETTERS: usize = 1200;

pub struct WorkRow {
    pub root: gtk::Widget,
    pane: Weak<ChatPane>,
    work: RefCell<Work>,
    open: Cell<bool>,
    shown: Cell<usize>,
    head: gtk::Button,
    arrow: gtk::Image,
    label: gtk::Label,
    steps: gtk::Label,
    errors: gtk::Label,
    earlier: gtk::Button,
    body: gtk::Box,
    drawn: RefCell<Vec<(ItemRef, gtk::Widget)>>,
}

impl WorkRow {
    pub fn new(pane: &Rc<ChatPane>, work: &Work) -> Rc<WorkRow> {
        let arrow = gtk::Image::from_icon_name("pan-end-symbolic");
        let (label, steps, errors) = (words("", &["small", "dim"]), words("", &["small", "muted"]), words("", &["small", "error-text"]));
        let line = gtk::Box::builder().spacing(8).build();
        line.append(&arrow);
        line.append(&label);
        line.append(&steps);
        line.append(&errors);
        let head = gtk::Button::builder().child(&line).halign(gtk::Align::Start).build();
        head.add_css_class("work-head");
        let earlier = gtk::Button::builder().halign(gtk::Align::Start).visible(false).build();
        earlier.add_css_class("quiet");
        let body = column(10);
        body.add_css_class("work-body");
        let all = column(2);
        all.append(&head);
        all.append(&earlier);
        all.append(&body);
        let row = Rc::new(WorkRow {
            root: super::rich::in_column(&all),
            pane: Rc::downgrade(pane),
            work: RefCell::new(work.clone()),
            open: Cell::new(pane.work_open(&work.key)),
            shown: Cell::new(PAGE),
            head,
            arrow,
            label,
            steps,
            errors,
            earlier,
            body,
            drawn: RefCell::default(),
        });
        let me = Rc::downgrade(&row);
        row.head.connect_clicked(move |_| {
            let Some(row) = me.upgrade() else { return };
            let open = !row.open.get();
            row.open.set(open);
            if let Some(pane) = row.pane.upgrade() {
                pane.set_work_open(&row.work.borrow().key, open);
            }
            row.draw();
        });
        let me = Rc::downgrade(&row);
        row.earlier.connect_clicked(move |_| {
            let Some(row) = me.upgrade() else { return };
            row.shown.set(row.shown.get() + PAGE);
            row.draw();
            if !row.earlier.is_visible() {
                row.head.grab_focus();
            }
        });
        row.draw();
        row
    }

    /// The same work with more, or other, steps: rows that did not change keep their widgets.
    pub fn update(&self, work: &Work) {
        self.work.replace(work.clone());
        self.draw();
    }

    fn draw(&self) {
        let work = self.work.borrow();
        let open = self.open.get();
        self.arrow.set_icon_name(Some(if open { "pan-down-symbolic" } else { "pan-end-symbolic" }));
        self.label.set_label(work.label());
        self.steps.set_label(&work.steps());
        self.errors.set_label(&work.errors().unwrap_or_default());
        self.errors.set_visible(work.errors().is_some());
        self.head.update_property(&[accessible::Property::Label(&work.line())]);
        self.head.update_state(&[accessible::State::Expanded(Some(open))]);
        let (items, hidden) = work.drawn(open, self.shown.get());
        self.earlier.set_visible(hidden > 0);
        self.earlier.set_label(&format!("Show earlier steps · {hidden} more"));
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
                // A step that was not there, in work that is going on.
                if was > 0 && drawn.len() >= was {
                    super::rich_soft::arrive(&w);
                }
                drawn.push((i, w));
            }
        }
        self.body.set_visible(!drawn.is_empty());
    }
}

/// One step: what it did, and for a command exactly what ran.
pub fn step(step: &Step) -> gtk::Widget {
    let out = column(2);
    let line = words(&steps::step_line(step), &["step"]);
    if step.state == StepState::Failed {
        line.add_css_class("error-text");
    }
    out.append(&line);
    if let Some(command) = steps::step_command(step) {
        let whole = rules::visible(command);
        let start = first_part(&whole);
        let l = words(start.as_deref().unwrap_or(&whole), &["mono", "muted"]);
        l.set_wrap_mode(gtk::pango::WrapMode::WordChar);
        text::calm(&l);
        out.append(&l);
        if start.is_some() {
            let more = gtk::Button::builder().label("Show all").halign(gtk::Align::Start).build();
            more.add_css_class("quiet");
            more.connect_clicked(glib::clone!(
                #[weak]
                l,
                move |b| {
                    l.set_label(&whole);
                    b.set_visible(false);
                }
            ));
            out.append(&more);
        }
    }
    out.upcast()
}

/// The start of a very long command, or nothing when it is drawn whole.
fn first_part(whole: &str) -> Option<String> {
    let mut start: String = whole.split_inclusive('\n').take(LINES).collect();
    if start.chars().count() > LETTERS {
        start = start.chars().take(LETTERS).collect();
    }
    (start.len() < whole.len()).then(|| format!("{}\n…", start.trim_end()))
}

#[cfg(test)]
mod tests {
    #[test]
    fn a_command_is_whole_or_says_that_it_goes_on() {
        assert_eq!(super::first_part("ls\ntest a == b\n"), None);
        let long = "echo a\n".repeat(13);
        assert!(super::first_part(&long).unwrap().ends_with("echo a\n…"));
        assert_eq!(super::first_part(&"é".repeat(1201)).unwrap().chars().count(), 1202);
    }
}
