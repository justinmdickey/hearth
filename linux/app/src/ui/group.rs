//! How a page shows its sections: a group on a ground of its own with its heading on it, and
//! rows in it that look as if they can be pressed. Every page is built from these.

use adw::prelude::*;

use super::icons;
use super::projects::label;

/// A section: its heading, what belongs at the end of the heading's line, and its parts, one
/// under the other with a line between them.
pub struct Group {
    pub root: gtk::Box,
    head: gtk::Box,
    pub body: gtk::Box,
}

fn column() -> gtk::Box {
    gtk::Box::builder().orientation(gtk::Orientation::Vertical).build()
}

impl Group {
    pub fn new(title: &str) -> Group {
        let name = label(title, &["group-title"]);
        name.set_hexpand(true);
        name.set_valign(gtk::Align::Center);
        let head = gtk::Box::builder().spacing(12).build();
        head.add_css_class("group-head");
        head.append(&name);
        let body = column();
        body.add_css_class("group-body");
        let root = column();
        root.add_css_class("group");
        // The grounds of its rows end at its round corners.
        root.set_overflow(gtk::Overflow::Hidden);
        root.append(&head);
        root.append(&body);
        Group { root, head, body }
    }

    /// Puts `w` at the end of the heading's line.
    pub fn at_end(&self, w: &impl IsA<gtk::Widget>) {
        w.as_ref().set_valign(gtk::Align::Center);
        self.head.append(w);
    }
}

/// A part of a group that is words and buttons, not a row.
pub fn part() -> gtk::Box {
    let b = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(10).build();
    b.add_css_class("part");
    b
}

/// A question or a problem over the groups of a page, on a ground of its own like them.
pub fn standing() -> gtk::Box {
    let b = part();
    b.set_spacing(8);
    b.add_css_class("group");
    b
}

/// Tab stops at one row and then leaves the list; the arrow keys go from row to row. Only for a
/// list whose rows take the focus. Before GTK 4.18 Tab stops at every row.
pub fn one_stop(list: &gtk::ListBox) {
    if list.has_property("tab-behavior") {
        list.set_property("tab-behavior", gtk::ListTabBehavior::Item);
    }
}

/// A list of rows that open something.
pub fn rows() -> gtk::ListBox {
    let list = gtk::ListBox::builder().selection_mode(gtk::SelectionMode::None).build();
    one_stop(&list);
    list.add_css_class("rows");
    list
}

/// A group without a heading, for rows that need none.
pub fn plain() -> gtk::Box {
    let b = column();
    b.add_css_class("group");
    b.set_overflow(gtk::Overflow::Hidden);
    b
}

/// The mark at the end of a row that opens something.
fn chevron(icon: &str) -> gtk::Image {
    let i = icons::image(icon);
    i.add_css_class("chevron");
    i
}

/// `inside`, as a row of [`rows`].
pub fn row(inside: &impl IsA<gtk::Widget>) -> gtk::ListBoxRow {
    let line = gtk::Box::builder().spacing(8).build();
    inside.as_ref().set_hexpand(true);
    line.append(inside);
    line.append(&chevron("chevron"));
    gtk::ListBoxRow::builder().child(&line).build()
}

/// The inside of a row that is a button of its own: a name, a note under it, and its value.
/// `down` is for one that opens a list, not a page. Give the button the class "row".
pub fn value_line(name: &str, note: &str, value: &gtk::Label, down: bool) -> gtk::Box {
    let words = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(2).hexpand(true).valign(gtk::Align::Center).build();
    words.append(&label(name, &[]));
    if !note.is_empty() {
        words.append(&label(note, &["small", "muted"]));
    }
    value.set_ellipsize(gtk::pango::EllipsizeMode::End);
    value.add_css_class("dim");
    let line = gtk::Box::builder().spacing(8).build();
    line.append(&words);
    line.append(value);
    line.append(&chevron(if down { "chevron-down" } else { "chevron" }));
    line
}

/// The same for a value that can be long: it has a line of its own, under the note.
pub fn value_below(name: &str, note: &str, value: &gtk::Label) -> gtk::Box {
    let line = value_line(name, note, value, true);
    line.remove(value);
    value.set_xalign(0.0);
    line.first_child().and_downcast::<gtk::Box>().iter().for_each(|words| words.append(value));
    line
}

/// Every row of the lists in `page`, over its groups.
fn all_rows(page: &impl IsA<gtk::Widget>) -> Vec<gtk::ListBoxRow> {
    fn look(w: &gtk::Widget, found: &mut Vec<gtk::ListBoxRow>) {
        if let Some(row) = w.downcast_ref::<gtk::ListBoxRow>() {
            return found.push(row.clone());
        }
        let mut child = w.first_child();
        while let Some(c) = child {
            look(&c, found);
            child = c.next_sibling();
        }
    }
    let mut found = Vec::new();
    look(page.upcast_ref(), &mut found);
    found
}

/// The place of the row the keyboard is on, to give it back after the page was drawn again.
pub fn focused(page: &impl IsA<gtk::Widget>) -> Option<usize> {
    all_rows(page).iter().position(|r| r.has_focus() || r.focus_child().is_some())
}

/// Puts the keyboard on the row in this place, or on the last one.
pub fn focus(page: &impl IsA<gtk::Widget>, place: usize) {
    let rows = all_rows(page);
    if let Some(row) = rows.get(place.min(rows.len().saturating_sub(1))) {
        row.grab_focus();
    }
}
