//! The phone app's line icons, and a profile's round picture. The shapes are those of `HIcons` in
//! the Android app (`ui/components/Icons.kt`), path by path; a test holds the two lists together.
//!
//! `icons::image("folder")` is an icon in the color of the text around it, 20 px, or what
//! `-gtk-icon-size` says; `icons::button("back", "Back")` is a round button with its name;
//! `icons::set(&image, "chevron")` gives an image another one. They are drawn, not loaded, so
//! they are sharp at every size of the interface.

use std::cell::Cell;

use adw::prelude::*;
use adw::subclass::prelude::*;
use gtk::{gdk, glib, graphene, gsk};

use hearth_core::api::Profile;

/// Name, width of the line, the lines, the filled parts. On a ground of 24 by 24.
#[rustfmt::skip]
const ICONS: &[(&str, f32, &[&str], &[&str])] = &[
    ("back", 1.75, &["M15 5l-7 7 7 7"], &[]),
    ("more", 1.75, &[], &["M12 3.8a1.4 1.4 0 1 0 0 2.8 1.4 1.4 0 0 0 0-2.8z", "M12 10.6a1.4 1.4 0 1 0 0 2.8 1.4 1.4 0 0 0 0-2.8z", "M12 17.4a1.4 1.4 0 1 0 0 2.8 1.4 1.4 0 0 0 0-2.8z"]),
    ("search", 1.75, &["M11 5a6 6 0 1 0 0 12 6 6 0 0 0 0-12z", "M16 16l4.5 4.5"], &[]),
    ("arch", 1.75, &["M5 20v-8a7 7 0 0 1 14 0v8"], &["M12 14.2a2 2 0 1 0 0 4 2 2 0 0 0 0-4z"]),
    ("chat", 1.75, &["M4 5h16v11H9l-5 4z"], &[]),
    ("pulse", 2.0, &["M3 12h4l2.5-6 4 12 2.5-6h5"], &[]),
    ("gear", 1.75, &["M12 9a3 3 0 1 0 0 6 3 3 0 0 0 0-6z", "M12 3v3M12 18v3M3 12h3M18 12h3M5.6 5.6l2.1 2.1M16.3 16.3l2.1 2.1M5.6 18.4l2.1-2.1M16.3 7.7l2.1-2.1"], &[]),
    ("plus", 1.75, &["M12 5v14", "M5 12h14"], &[]),
    ("mic", 1.75, &["M12 3.5a3 3 0 0 1 3 3V12a3 3 0 0 1-6 0V6.5a3 3 0 0 1 3-3z", "M6 11a6 6 0 0 0 12 0", "M12 17v3.5"], &[]),
    ("wave", 1.75, &["M4 10v4", "M8 6.5v11", "M12 3.5v17", "M16 7.5v9", "M20 10v4"], &[]),
    ("send", 2.2, &["M12 19V6", "M6 11.5l6-6 6 6"], &[]),
    ("stop", 1.75, &[], &["M8 7h8a1 1 0 0 1 1 1v8a1 1 0 0 1-1 1H8a1 1 0 0 1-1-1V8a1 1 0 0 1 1-1z"]),
    ("close", 1.75, &["M6 6l12 12", "M18 6L6 18"], &[]),
    ("chevron", 1.75, &["M9 5l7 7-7 7"], &[]),
    ("chevron-down", 1.75, &["M5 9l7 7 7-7"], &[]),
    ("chevron-up", 1.75, &["M5 15l7-7 7 7"], &[]),
    ("check", 2.2, &["M5 12.5l4.5 4.5L19 7.5"], &[]),
    ("trash", 1.75, &["M5 7h14", "M10 7V5h4v2", "M7 7l1 12h8l1-12"], &[]),
    ("edit", 1.75, &["M16.5 3.5a2.1 2.1 0 0 1 3 3L7 19l-4 1 1-4z"], &[]),
    ("globe", 1.75, &["M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18z", "M3 12h18", "M12 3c3 3 3 15 0 18", "M12 3c-3 3-3 15 0 18"], &[]),
    ("tool", 1.75, &["M14.5 6.5a4 4 0 0 0-5 5L4 17l3 3 5.5-5.5a4 4 0 0 0 5-5l-2.5 2.5-2.5-.5-.5-2.5z"], &[]),
    ("thought", 1.75, &["M7 17a4 4 0 0 1 .5-8 5 5 0 0 1 9.5 1.5A3.5 3.5 0 0 1 16.5 17z"], &[]),
    ("doc", 1.75, &["M7 3.5h7l4 4V20a.5.5 0 0 1-.5.5h-10.5a.5.5 0 0 1-.5-.5V4a.5.5 0 0 1 .5-.5z", "M14 3.5V8h4"], &[]),
    ("minus", 1.75, &["M5 12h14"], &[]),
    ("copy", 1.75, &["M9 9h10a1 1 0 0 1 1 1v10a1 1 0 0 1-1 1H9a1 1 0 0 1-1-1V10a1 1 0 0 1 1-1z", "M5 15V5a1 1 0 0 1 1-1h10"], &[]),
    ("expand", 1.75, &["M4 9V4h5", "M20 9V4h-5", "M4 15v5h5", "M20 15v5h-5"], &[]),
    ("wrap", 1.75, &["M4 7h16", "M4 12h12a3 3 0 0 1 0 6h-4", "M14 16l-2 2 2 2", "M4 17h4"], &[]),
    ("download", 1.75, &["M12 4v11", "M7 11l5 5 5-5", "M5 20h14"], &[]),
    ("pin", 1.75, &["M9 4h6l-1 6 3 3H7l3-3z", "M12 13v7"], &[]),
    ("share", 1.75, &["M12 15V4", "M7.5 8.5L12 4l4.5 4.5", "M5 13v6a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1v-6"], &[]),
    ("sort", 1.75, &["M4 7h16", "M7 12h10", "M10 17h4"], &[]),
    ("clock", 1.75, &["M12 4a8 8 0 1 0 0 16 8 8 0 0 0 0-16z", "M12 8v4.5l3 1.5"], &[]),
    ("artifacts", 1.75, &["M5 4.5h14a1 1 0 0 1 1 1v13a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1v-13a1 1 0 0 1 1-1z", "M4 9h16"], &[]),
    ("inbox", 1.75, &["M4 13l2.5-8h11L20 13v5.5a.5.5 0 0 1-.5.5h-15a.5.5 0 0 1-.5-.5z", "M4 13h4.5a3.5 3.5 0 0 0 7 0H20"], &[]),
    ("grip", 1.75, &["M5 9h14", "M5 15h14"], &[]),
    ("menu", 1.75, &["M4 7h16", "M4 12h16", "M4 17h10"], &[]),
    ("new-chat", 1.75, &["M12 5H6a2 2 0 0 0-2 2v11a2 2 0 0 0 2 2h11a2 2 0 0 0 2-2v-6", "M17.5 3.5a2.1 2.1 0 0 1 3 3L12 15l-4 1 1-4z"], &[]),
    ("retry", 1.75, &["M4 12a8 8 0 1 0 2.5-5.8", "M4 4v4h4"], &[]),
    ("speak", 1.75, &["M4 9.5v5h3.5l4.5 4v-13l-4.5 4z", "M15.5 9a4 4 0 0 1 0 6", "M18 6.5a8 8 0 0 1 0 11"], &[]),
    ("shield", 1.75, &["M12 3l7 3v5c0 4.5-3 8.5-7 10-4-1.5-7-5.5-7-10V6z"], &[]),
    ("book", 1.75, &["M5 4.5h10a3 3 0 0 1 3 3V20H8a3 3 0 0 1-3-3z", "M5 17a3 3 0 0 1 3-3h10"], &[]),
    ("file", 1.75, &["M7 3.5h7l4 4V20a.5.5 0 0 1-.5.5h-10.5a.5.5 0 0 1-.5-.5V4a.5.5 0 0 1 .5-.5z", "M14 3.5V8h4", "M9 13h6", "M9 16.5h6"], &[]),
    ("cloud", 1.75, &["M7 18a4 4 0 0 1-.5-8 5.5 5.5 0 0 1 10.6 1.5A3.3 3.3 0 0 1 17 18z"], &[]),
    ("server", 1.75, &["M5 4.5h14a1 1 0 0 1 1 1v5a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1v-5a1 1 0 0 1 1-1z", "M5 12.5h14a1 1 0 0 1 1 1v5a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1v-5a1 1 0 0 1 1-1z", "M8 8h.01", "M8 16h.01"], &[]),
    ("home", 1.75, &["M4 11l8-7 8 7", "M6 10v9a1 1 0 0 0 1 1h10a1 1 0 0 0 1-1v-9"], &[]),
    ("folder", 1.75, &["M3.5 7.5a2 2 0 0 1 2-2h3.6l2 2.2h7.4a2 2 0 0 1 2 2v7.8a2 2 0 0 1-2 2h-13a2 2 0 0 1-2-2z"], &[]),
    ("lock", 1.75, &["M6 11h12v8.5H6z", "M8.5 11V8a3.5 3.5 0 0 1 7 0v3"], &[]),
    ("branch", 1.75, &["M7 4.5v15", "M17 4.5v3a4 4 0 0 1-4 4H7", "M7 4.6a1.2 1.2 0 1 0 0-.1", "M17 4.6a1.2 1.2 0 1 0 0-.1", "M7 19.6a1.2 1.2 0 1 0 0-.1"], &[]),
    ("briefcase", 1.75, &["M4 8h16v11H4z", "M9 8V5h6v3", "M4 13h16"], &[]),
    ("image", 1.75, &["M5 5h14a1 1 0 0 1 1 1v12a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1V6a1 1 0 0 1 1-1z", "M4 16l5-5 4 4 2-2 5 5"], &[]),
];

fn find(name: &str) -> Option<usize> {
    ICONS.iter().position(|i| i.0 == name)
}

mod imp {
    use super::*;

    #[derive(Default)]
    pub struct Icon {
        pub at: Cell<usize>,
    }

    #[glib::object_subclass]
    impl ObjectSubclass for Icon {
        const NAME: &'static str = "HearthIcon";
        type Type = super::Icon;
        type Interfaces = (gdk::Paintable, gtk::SymbolicPaintable);
    }

    impl ObjectImpl for Icon {}

    impl PaintableImpl for Icon {
        fn intrinsic_aspect_ratio(&self) -> f64 {
            1.0
        }

        fn snapshot(&self, snapshot: &gdk::Snapshot, width: f64, height: f64) {
            self.snapshot_symbolic(snapshot, width, height, &[gdk::RGBA::BLACK]);
        }
    }

    impl SymbolicPaintableImpl for Icon {
        fn snapshot_symbolic(&self, snapshot: &gdk::Snapshot, width: f64, height: f64, colors: &[gdk::RGBA]) {
            let Some(snapshot) = snapshot.downcast_ref::<gtk::Snapshot>() else { return };
            let color = colors.first().copied().unwrap_or(gdk::RGBA::BLACK);
            let (_, line, lines, filled) = ICONS[self.at.get()];
            let side = width.min(height) as f32;
            snapshot.save();
            snapshot.translate(&graphene::Point::new((width as f32 - side) / 2.0, (height as f32 - side) / 2.0));
            snapshot.scale(side / 24.0, side / 24.0);
            let stroke = gsk::Stroke::new(line);
            stroke.set_line_cap(gsk::LineCap::Round);
            stroke.set_line_join(gsk::LineJoin::Round);
            for path in lines.iter().filter_map(|p| gsk::Path::parse(p).ok()) {
                snapshot.append_stroke(&path, &stroke, &color);
            }
            for path in filled.iter().filter_map(|p| gsk::Path::parse(p).ok()) {
                snapshot.append_fill(&path, gsk::FillRule::Winding, &color);
            }
            snapshot.restore();
        }
    }
}

glib::wrapper! {
    pub struct Icon(ObjectSubclass<imp::Icon>) @implements gdk::Paintable, gtk::SymbolicPaintable;
}

/// An icon beside words that say the same: it has no name of its own.
pub fn image(name: &str) -> gtk::Image {
    let i = gtk::Image::builder().accessible_role(gtk::AccessibleRole::Presentation).build();
    i.add_css_class("line-icon");
    set(&i, name);
    i
}

/// Another icon in an image that is there.
pub fn set(image: &gtk::Image, name: &str) {
    let icon: Icon = glib::Object::new();
    debug_assert!(find(name).is_some(), "no icon {name}");
    icon.imp().at.set(find(name).unwrap_or(0));
    image.set_paintable(Some(&icon));
}

/// A round button that is only an icon: `tip` is its name.
pub fn button(name: &str, tip: &str) -> gtk::Button {
    let b = gtk::Button::builder().child(&image(name)).tooltip_text(tip).build();
    b.add_css_class("icon");
    b.update_property(&[gtk::accessible::Property::Label(tip)]);
    b
}

/// The same for one that opens a menu.
pub fn menu_button(name: &str, tip: &str) -> gtk::MenuButton {
    let b = gtk::MenuButton::builder().child(&image(name)).tooltip_text(tip).build();
    b.add_css_class("icon");
    b.update_property(&[gtk::accessible::Property::Label(tip)]);
    b
}

/// An icon at the front of a text field.
pub fn in_front(entry: &gtk::Entry, name: &str) {
    let icon: Icon = glib::Object::new();
    icon.imp().at.set(find(name).unwrap_or(0));
    entry.set_icon_from_paintable(gtk::EntryIconPosition::Primary, Some(&icon));
    entry.set_icon_activatable(gtk::EntryIconPosition::Primary, false);
}

/// The magnifying glass of a search field is the phone's too.
pub fn search(entry: &gtk::SearchEntry) {
    if let Some(i) = entry.first_child().and_downcast::<gtk::Image>() {
        i.add_css_class("line-icon");
        set(&i, "search");
    }
}

/// The width of what stands in front of a row in the side list, so that the words line up.
pub const COLUMN: i32 = 28;

/// `inside` in the middle of the column of icons, or the column left empty.
pub fn in_column(name: Option<&str>) -> gtk::Box {
    let b = gtk::Box::builder().width_request(COLUMN).valign(gtk::Align::Center).build();
    if let Some(name) = name {
        let i = image(name);
        i.add_css_class("side-icon");
        i.set_hexpand(true);
        i.set_halign(gtk::Align::Center);
        b.append(&i);
        b.set_hexpand(false);
    }
    b
}

/// The square mark of a project; `new` is the one for a project that is still to be made.
pub fn folder_tile(new: bool) -> gtk::Box {
    let b = in_column(Some(if new { "plus" } else { "folder" }));
    b.set_height_request(COLUMN);
    b.add_css_class(if new { "new-tile" } else { "folder-tile" });
    b
}

/// A profile's round picture: its icon or its first letter, on its color.
pub fn avatar(profile: &Profile, side: i32) -> gtk::Box {
    let b = gtk::Box::builder().width_request(side).height_request(side).valign(gtk::Align::Center).halign(gtk::Align::Center).accessible_role(gtk::AccessibleRole::Presentation).build();
    b.add_css_class("avatar");
    let settings = super::current_settings();
    let color = settings.profile_accent(&profile.id).or_else(|| profile.accent());
    b.add_css_class(&color.map_or("own".to_owned(), str::to_lowercase));
    let inside: gtk::Widget = match profile.icon.as_str() {
        name @ ("home" | "briefcase" | "server") => {
            let i = image(name);
            i.set_pixel_size(side * 3 / 5);
            i.upcast()
        }
        _ => gtk::Label::new(Some(&profile.name.trim().chars().next().map_or("?".to_owned(), |c| c.to_uppercase().collect()))).upcast(),
    };
    inside.set_hexpand(true);
    inside.set_halign(gtk::Align::Center);
    b.append(&inside);
    b.set_hexpand(false);
    b
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_icon_can_be_drawn() {
        for (name, line, lines, filled) in ICONS {
            assert!(*line > 1.0 && !(lines.is_empty() && filled.is_empty()), "{name}");
            for p in lines.iter().chain(*filled) {
                assert!(gsk::Path::parse(p).is_ok_and(|p| !p.is_empty()), "{name}: {p}");
            }
        }
    }

    /// Every icon of the phone is here with the same paths. (One that is here and not there is
    /// newer than this branch's copy of the phone's list.)
    #[test]
    fn they_are_the_phones() {
        let phone = concat!(env!("CARGO_MANIFEST_DIR"), "/../../app/src/main/java/dev/dickey/hearth/ui/components/Icons.kt");
        // The build machine gets only the Linux folder; GitHub has both.
        let Ok(phone) = std::fs::read_to_string(phone) else { return };
        let lines: Vec<&str> = phone.lines().filter(|l| l.contains("= line(\"")).collect();
        assert!(lines.len() > 40, "the phone's list was read");
        for line in lines {
            let mut parts = line.split('"').skip(1).step_by(2);
            let name = parts.next().unwrap_or("");
            let (_, width, strokes, filled) = ICONS[find(name).unwrap_or_else(|| panic!("{name} is not here"))];
            assert_eq!(parts.collect::<Vec<_>>(), strokes.iter().chain(filled).copied().collect::<Vec<_>>(), "{name}");
            let theirs = line.split_once("stroke = ").map_or(1.75, |(_, w)| w.split('f').next().unwrap_or("").parse().unwrap_or(0.0));
            assert_eq!(width, theirs, "the line of {name}");
        }
    }
}
