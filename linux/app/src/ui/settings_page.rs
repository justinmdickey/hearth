//! Settings, in this order: the server it talks to, how the app looks, about, and last the
//! app's own update.
//! Plain rows on one page; every control only reports what was picked, `App` does the work.

use std::cell::RefCell;
use std::rc::Rc;

use adw::prelude::*;

use super::App;
use crate::settings::Settings;
use crate::style;

const THEMES: [(&str, &str); 3] = [("system", "System"), ("dark", "Dark"), ("light", "Light")];

pub struct SettingsPage {
    pub root: adw::ToolbarView,
    back: gtk::Button,
    themes: Vec<gtk::Button>,
    swatches: Vec<gtk::Button>,
    server: gtk::Label,
    disconnect: gtk::Button,
    /// What the page shows as picked: theme and accent.
    shown: RefCell<(String, String)>,
}

fn group(title: &str) -> (gtk::Box, gtk::Box) {
    let outer = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(8).build();
    let label = gtk::Label::builder().label(title.to_uppercase()).xalign(0.0).build();
    label.add_css_class("section");
    let card = gtk::Box::builder().orientation(gtk::Orientation::Vertical).build();
    card.add_css_class("card");
    outer.append(&label);
    outer.append(&card);
    (outer, card)
}

fn row(title: &str, end: &impl IsA<gtk::Widget>) -> gtk::Box {
    let line = gtk::Box::builder().spacing(12).build();
    line.add_css_class("setting");
    line.append(&gtk::Label::builder().label(title).xalign(0.0).hexpand(true).build());
    end.set_valign(gtk::Align::Center);
    line.append(end);
    line
}

impl SettingsPage {
    pub fn new() -> SettingsPage {
        let back = gtk::Button::builder().icon_name("go-previous-symbolic").tooltip_text("Back (Esc)").build();
        back.add_css_class("icon");
        let header = adw::HeaderBar::builder().title_widget(&gtk::Label::builder().label("Settings").css_classes(["title"]).build()).build();
        header.pack_start(&back);

        let (look, look_card) = group("Appearance");
        let theme_box = gtk::Box::builder().spacing(6).build();
        let themes: Vec<gtk::Button> = THEMES
            .iter()
            .map(|(_, label)| {
                let b = gtk::Button::with_label(label);
                b.add_css_class("chip");
                theme_box.append(&b);
                b
            })
            .collect();
        look_card.append(&row("Theme", &theme_box));
        let swatch_box = gtk::Box::builder().spacing(8).build();
        let swatches: Vec<gtk::Button> = style::ACCENTS
            .iter()
            .map(|(name, _, _)| {
                let b = gtk::Button::builder().tooltip_text(*name).build();
                b.add_css_class("swatch");
                b.add_css_class(&name.to_lowercase());
                swatch_box.append(&b);
                b
            })
            .collect();
        let accent = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(10).build();
        accent.add_css_class("setting");
        accent.append(&gtk::Label::builder().label("Accent").xalign(0.0).build());
        accent.append(&swatch_box);
        look_card.append(&accent);

        let (srv, srv_card) = group("Server");
        let server = gtk::Label::builder().xalign(0.0).hexpand(true).ellipsize(gtk::pango::EllipsizeMode::Middle).build();
        let disconnect = gtk::Button::with_label("Disconnect");
        disconnect.add_css_class("chip");
        disconnect.set_valign(gtk::Align::Center);
        let line = gtk::Box::builder().spacing(12).build();
        line.add_css_class("setting");
        line.append(&server);
        line.append(&disconnect);
        srv_card.append(&line);

        let (about, about_card) = group("About");
        let version = gtk::Label::new(Some(env!("CARGO_PKG_VERSION")));
        version.add_css_class("dim");
        about_card.append(&row("Version", &version));

        // The app's own update is always the last section.
        let (update, update_card) = group("Update");
        let later = gtk::Label::new(Some("Not in this build yet"));
        later.add_css_class("dim");
        update_card.append(&row("Updates", &later));

        let column = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(24).margin_top(16).margin_bottom(32).margin_start(16).margin_end(16).build();
        column.append(&srv);
        column.append(&look);
        column.append(&about);
        column.append(&update);
        let clamp = adw::Clamp::builder().maximum_size(560).child(&column).build();
        let scroller = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).child(&clamp).build();
        let root = adw::ToolbarView::new();
        root.add_top_bar(&header);
        root.set_content(Some(&scroller));
        SettingsPage { root, back, themes, swatches, server, disconnect, shown: RefCell::new((String::new(), String::new())) }
    }

    /// Marks what is in use.
    pub fn show(&self, settings: &Settings, server: &str) {
        let accent = style::accent_name(&settings.accent);
        for (button, (id, _)) in self.themes.iter().zip(THEMES) {
            set_class(button, "on", id == settings.theme_name());
        }
        for (button, (name, _, _)) in self.swatches.iter().zip(style::ACCENTS) {
            set_class(button, "on", name == accent);
        }
        self.server.set_label(server);
        self.shown.replace((settings.theme_name().to_owned(), accent.to_owned()));
    }

    /// The theme and accent marked as picked.
    pub fn shown(&self) -> (String, String) {
        self.shown.borrow().clone()
    }

    /// The address on the page.
    pub fn server_text(&self) -> String {
        self.server.label().to_string()
    }
}

fn set_class(w: &impl IsA<gtk::Widget>, class: &str, on: bool) {
    if on {
        w.add_css_class(class);
    } else {
        w.remove_css_class(class);
    }
}

pub fn wire(app: &Rc<App>) {
    let page = &app.settings;
    let app2 = app.clone();
    page.back.connect_clicked(move |_| app2.close_settings());
    for (button, (id, _)) in page.themes.iter().zip(THEMES) {
        let app2 = app.clone();
        button.connect_clicked(move |_| app2.set_theme(id));
    }
    for (button, (name, _, _)) in page.swatches.iter().zip(style::ACCENTS) {
        let app2 = app.clone();
        button.connect_clicked(move |_| app2.set_accent(name));
    }
    let app2 = app.clone();
    page.disconnect.connect_clicked(move |_| app2.disconnect());
}
