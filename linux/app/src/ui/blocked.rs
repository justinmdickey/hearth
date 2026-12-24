//! The line over the message box while the chat's own model cannot answer, with the way to another.

use std::cell::RefCell;

use gtk::prelude::*;
use hearth_core::api::{chat_blocked, ModelInfo};

pub const NOT_SENT: &str = "Not sent. Pick another model first.";

pub struct Blocked {
    pub root: gtk::Box,
    words: gtk::Label,
    pub pick: gtk::Button,
    /// The profile's name, for the sentence.
    pub profile: RefCell<String>,
}

impl Blocked {
    pub fn new() -> Blocked {
        let words = gtk::Label::builder().xalign(0.0).wrap(true).hexpand(true).build();
        words.set_css_classes(&["small", "muted"]);
        let pick = gtk::Button::builder().label("Pick a model").valign(gtk::Align::Center).css_classes(["chip"]).build();
        let root = gtk::Box::builder().spacing(8).visible(false).build();
        root.append(&words);
        root.append(&pick);
        Blocked { root, words, pick, profile: RefCell::default() }
    }

    pub fn on(&self) -> bool {
        self.root.get_visible()
    }

    pub fn show(&self, model: Option<&ModelInfo>, provider: Option<&str>) {
        let why = model.and_then(|m| chat_blocked(m, provider, &self.profile.borrow()));
        self.root.set_visible(why.is_some());
        self.words.set_label(&why.unwrap_or_default());
    }
}
