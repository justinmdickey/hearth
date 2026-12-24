//! The place of the rows in a list that has none: loading, none, or that it could not be loaded,
//! with "Try again".

use super::projects::{label, pill};
use gtk::prelude::*;
use hearth_core::listed::Listed;

/// On a page.
pub fn no_rows(now: Listed, none: &str, failed: &str, again: impl Fn() + 'static) -> gtk::Box {
    let part = super::group::part();
    part.append(&label(now.line(none, failed), &["dim"]));
    if now == Listed::Failed {
        let b = pill("Try again", false);
        b.set_halign(gtk::Align::Start);
        b.connect_clicked(move |_| again());
        part.append(&b);
    }
    part
}

/// In the side list: one quiet line. `again` is the action of "Try again".
pub fn side_row(now: Listed, none: &str, failed: &str, again: &str) -> gtk::ListBoxRow {
    let line = gtk::Box::builder().spacing(8).build();
    let words = label(now.line(none, failed), &["small", "muted"]);
    words.set_hexpand(true);
    line.append(&words);
    if now == Listed::Failed {
        let b = gtk::Button::builder().label("Try again").valign(gtk::Align::Center).action_name(again).css_classes(["quiet"]).build();
        line.append(&b);
    }
    gtk::ListBoxRow::builder().child(&line).selectable(false).activatable(false).can_focus(now == Listed::Failed).build()
}
