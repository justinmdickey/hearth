//! The line above the box about messages that wait for the running step: how many, with "Clear";
//! then "Back in the message box" with "Undo" for as long as the box holds just what came back.

use std::cell::{Cell, RefCell};
use std::rc::Rc;
use std::time::Duration;

use gtk::glib;
use gtk::prelude::*;
use hearth_core::chat::{ChatView, OutState, Returned, Source};
use hearth_core::cleared::{queue_line, Message, LINE};
use hearth_core::draft::Draft;

use super::chat_pane::ChatPane;

/// How long Undo stands there, as on the phone.
const UNDO: Duration = Duration::from_secs(10);

struct Took {
    each: Vec<Message>,
    before: Draft,
    after: Draft,
}

pub struct QueueRow {
    pub root: gtk::Box,
    words: gtk::Label,
    pub button: gtk::Button,
    took: RefCell<Option<Took>>,
    /// Tells one offer from the next, for its ten seconds.
    turn: Cell<u32>,
}

impl QueueRow {
    pub fn new() -> QueueRow {
        let words = gtk::Label::builder().xalign(0.0).hexpand(true).wrap(true).build();
        words.add_css_class("status");
        let button = gtk::Button::with_label("Clear");
        button.add_css_class("quiet");
        let root = gtk::Box::builder().spacing(8).visible(false).build();
        root.add_css_class("status-row");
        root.append(&words);
        root.append(&button);
        QueueRow { root, words, button, took: RefCell::default(), turn: Cell::default() }
    }

    pub fn wire(&self, pane: &Rc<ChatPane>) {
        let weak = Rc::downgrade(pane);
        self.button.connect_clicked(move |_| {
            let Some(pane) = weak.upgrade() else { return };
            if pane.queue_row.took.borrow().is_some() {
                pane.queue_row.undo(&pane);
            } else {
                pane.with_chat(|chat| chat.clear_queue());
            }
        });
    }

    /// Messages came back and are in the box now.
    pub fn came_back(&self, pane: &Rc<ChatPane>, back: &Returned, before: Draft) {
        if back.each.is_empty() {
            return;
        }
        self.took.replace(Some(Took { each: back.each.clone(), before, after: pane.in_box() }));
        let turn = self.turn.get() + 1;
        self.turn.set(turn);
        let weak = Rc::downgrade(pane);
        glib::timeout_add_local_once(UNDO, move || {
            if let Some(pane) = weak.upgrade().filter(|p| p.queue_row.turn.get() == turn) {
                pane.queue_row.forget();
                pane.queue_row.draw(&pane);
            }
        });
    }

    /// Another chat, or the time is up.
    pub fn forget(&self) {
        self.took.replace(None);
    }

    fn undo(&self, pane: &Rc<ChatPane>) {
        if pane.blocked.on() {
            return pane.show_notice(super::blocked::NOT_SENT);
        }
        let Some(took) = self.took.take() else { return };
        // Each goes as it was; the first that cannot go leaves the box alone.
        let mut each = took.each.into_iter();
        let first = each.next();
        let went = first.is_some_and(|m| send(pane, m));
        if !went {
            self.draw(pane);
            return pane.show_notice("The chat is changing its model. Send again in a moment.");
        }
        each.for_each(|m| {
            send(pane, m);
        });
        pane.put_in_box(took.before);
        self.draw(pane);
    }

    pub fn draw(&self, pane: &ChatPane) {
        // The person changed the box: what came back is theirs now.
        let gone = self.took.borrow().as_ref().is_some_and(|t| t.after != pane.in_box());
        if gone {
            self.forget();
        }
        let n = pane.latest().map_or(0, |v| waiting(&v));
        let took = self.took.borrow().is_some();
        self.words.set_label(&if took { LINE.to_owned() } else { queue_line(n) });
        self.button.set_label(if took { "Undo" } else { "Clear" });
        self.root.set_visible(took || n > 0);
    }
}

fn send(pane: &ChatPane, m: Message) -> bool {
    let mut went = false;
    pane.with_chat(|chat| went = chat.send_all(&m.text, m.images, m.files));
    went
}

/// How many messages wait behind the run, from here and from elsewhere.
fn waiting(v: &ChatView) -> usize {
    if v.source != Source::Server {
        return 0;
    }
    v.outbox.iter().filter(|o| o.state == OutState::Waiting).count() + v.queued_elsewhere.len()
}
