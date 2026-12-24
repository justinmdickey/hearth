//! The question before something goes that nothing brings back: in a small popover at the button,
//! as the one before a chat is deleted. What can be undone is not asked about.

use std::cell::Cell;
use std::rc::Rc;

use adw::prelude::*;
use gtk::{glib, pango};

use super::chat_menu::buttons;
use super::projects::{asleep_at_first, label, pill};
use super::scale::scaled;

const NO_UNDO: &str = "You can’t undo this.";

pub struct Ask {
    pub question: &'static str,
    /// What it is about.
    pub name: Option<String>,
    pub note: &'static str,
    pub verb: &'static str,
}

impl Ask {
    pub fn recording(count: usize) -> Ask {
        let many = count > 1;
        Ask { question: if many { "Delete these recordings?" } else { "Delete this recording?" }, name: many.then(|| format!("{count} recordings")), note: NO_UNDO, verb: "Delete" }
    }

    pub fn speech(address: &str, keyed: bool) -> Ask {
        Ask { question: "Remove this address?", name: Some(address.to_owned()), note: if keyed { "Its key is removed too." } else { "You can add it again." }, verb: "Remove" }
    }
}

/// Asks at `button`; `yes` runs once, and only when the person says so.
pub fn ask(button: &gtk::Button, what: Ask, yes: impl Fn() + 'static) -> gtk::Popover {
    let inside = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(10).width_request(220).margin_top(10).margin_bottom(10).margin_start(10).margin_end(10).build();
    inside.append(&label(what.question, &["strong"]));
    if let Some(name) = &what.name {
        inside.append(&gtk::Label::builder().label(name).xalign(0.0).ellipsize(pango::EllipsizeMode::End).max_width_chars(30).build());
    }
    inside.append(&label(what.note, &["small", "dim"]));
    let (go, no) = (pill(what.verb, false), pill("Cancel", false));
    go.add_css_class("deletes");
    // A double click on the button that asks does not land on this one.
    asleep_at_first(&go);
    inside.append(&buttons(&go, &no));
    let pop = gtk::Popover::builder().child(&scaled(&inside)).has_arrow(false).build();
    pop.add_css_class("picker");
    pop.set_parent(button);
    // Gone with its answer, or when the button is.
    pop.connect_closed(|p| {
        let p = p.clone();
        glib::idle_add_local_once(move || {
            if p.parent().is_some() {
                p.unparent();
            }
        });
    });
    let (weak, said) = (pop.downgrade(), Rc::new(Cell::new(false)));
    go.connect_clicked(move |_| {
        if !said.replace(true) {
            weak.upgrade().iter().for_each(|p| p.popdown());
            yes();
        }
    });
    let weak = pop.downgrade();
    no.connect_clicked(move |_| weak.upgrade().iter().for_each(|p| p.popdown()));
    pop.popup();
    no.grab_focus();
    pop
}
