//! Settings, in this order: the server it talks to, how the app looks, and last the app's own
//! update, which is also where the version is.
//! Plain rows on one page; every control only reports what was picked, `App` does the work.

use std::cell::RefCell;
use std::rc::Rc;

use adw::prelude::*;
use gtk::glib;
use hearth_core::update::{this_version, version_text};

use super::columns::{Columns, WIDEST};
use super::deleted_chats::DeletedPage;
use super::group::{value_line, Group};
use super::icons;
use super::update::UpState;
use super::{scale, App, SizeKey};
use crate::settings::{About, Settings};
use crate::style;

const THEMES: [(&str, &str); 3] = [("system", "System"), ("dark", "Dark"), ("light", "Light")];

pub struct SettingsPage {
    /// The page, and the one that opens from it.
    pub root: gtk::Stack,
    pub deleted: DeletedPage,
    deleted_row: gtk::Button,
    back: gtk::Button,
    themes: Vec<gtk::Button>,
    swatches: Vec<gtk::Button>,
    smaller: gtk::Button,
    larger: gtk::Button,
    size: gtk::Label,
    server: gtk::Label,
    disconnect: gtk::Button,
    notes: Vec<gtk::Switch>,
    update_button: gtk::Button,
    changed_button: gtk::Button,
    update_line: gtk::Label,
    pub speech: Rc<super::speech_page::SpeechPage>,
    /// What the page shows as picked: theme and accent.
    shown: RefCell<(String, String)>,
}

fn group(title: &str) -> (gtk::Box, gtk::Box) {
    let g = Group::new(title);
    (g.root, g.body)
}

fn row(title: &str, end: &impl IsA<gtk::Widget>) -> gtk::Box {
    let line = gtk::Box::builder().spacing(12).build();
    line.add_css_class("setting");
    line.append(&gtk::Label::builder().label(title).xalign(0.0).hexpand(true).wrap(true).build());
    end.set_valign(gtk::Align::Center);
    line.append(end);
    line
}

impl SettingsPage {
    pub fn new() -> SettingsPage {
        let back = icons::button("back", "Back (Esc)");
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
        let size_box = gtk::Box::builder().spacing(6).build();
        let smaller = gtk::Button::builder().label("\u{2212}").tooltip_text("Smaller (Ctrl+\u{2212})").build();
        let larger = gtk::Button::builder().label("+").tooltip_text("Larger (Ctrl++)").build();
        let size = gtk::Label::builder().width_chars(5).tooltip_text("Ctrl+0 for the default").build();
        smaller.add_css_class("chip");
        larger.add_css_class("chip");
        size_box.append(&smaller);
        size_box.append(&size);
        size_box.append(&larger);
        look_card.append(&row("Size", &size_box));
        let swatch_box = gtk::Box::builder().spacing(5).build();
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

        let (told, told_card) = group("Notifications");
        let notes: Vec<gtk::Switch> = About::ALL
            .iter()
            .map(|(_, name)| {
                let s = super::controls::named_switch(name, true);
                told_card.append(&row(name, &s));
                s
            })
            .collect();

        let (data, data_card) = group("Data");
        let deleted_row = gtk::Button::builder().child(&value_line("Deleted chats", "", &gtk::Label::new(None), false)).css_classes(["row"]).build();
        data_card.append(&deleted_row);

        // The app's own update is always the last section, and the version is in it.
        let (update, update_card) = group("Update");
        let update_button = gtk::Button::with_label("Check for updates");
        update_button.add_css_class("chip");
        let changed_button = gtk::Button::builder().label("What changed").visible(false).build();
        changed_button.add_css_class("chip");
        changed_button.set_valign(gtk::Align::Center);
        update_card.append(&row(&version_text(&this_version()), &update_button));
        // One button in each line: two beside the version are too wide for a narrow window.
        let update_line = gtk::Label::builder().xalign(0.0).hexpand(true).wrap(true).build();
        update_line.add_css_class("dim");
        let news = gtk::Box::builder().spacing(12).visible(false).build();
        news.add_css_class("setting");
        news.append(&update_line);
        news.append(&changed_button);
        update_line.connect_label_notify(glib::clone!(
            #[weak]
            news,
            move |line| news.set_visible(!line.label().is_empty())
        ));
        update_card.append(&news);

        // Server, Speech and Data beside Appearance and Notifications, and Update always last, under both.
        let column = Columns::new(3).below(5);
        column.set_margin_top(16);
        column.set_margin_bottom(32);
        column.set_margin_start(16);
        column.set_margin_end(16);
        column.append(&srv);
        let speech = Rc::new(super::speech_page::SpeechPage::new());
        column.append(&speech.root);
        column.append(&data);
        column.append(&look);
        column.append(&told);
        column.append(&update);
        let clamp = adw::Clamp::builder().unit(adw::LengthUnit::Px).maximum_size(WIDEST).tightening_threshold(WIDEST).child(&column).build();
        let scroller = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).child(&clamp).build();
        super::rubber::band(&scroller);
        let page = adw::ToolbarView::new();
        page.add_top_bar(&header);
        page.set_content(Some(&scroller));
        let deleted = DeletedPage::new();
        let root = gtk::Stack::builder().hhomogeneous(false).vhomogeneous(false).build();
        root.add_named(&page, Some("settings"));
        root.add_named(&deleted.root, Some("deleted"));
        SettingsPage { root, deleted, deleted_row, back, themes, swatches, smaller, larger, size, server, disconnect, notes, update_button, changed_button, update_line, speech, shown: RefCell::new((String::new(), String::new())) }
    }

    /// Goes to "Deleted chats", or back from there.
    pub fn show_deleted(&self, open: bool) {
        self.root.set_visible_child_name(if open { "deleted" } else { "settings" });
    }

    /// The keyboard goes back to the row it came from.
    pub fn focus_deleted(&self) {
        self.deleted_row.grab_focus();
    }

    pub fn deleted_open(&self) -> bool {
        self.root.visible_child_name().as_deref() == Some("deleted")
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
        let size = scale::size(settings.size);
        self.size.set_label(&format!("{size}%"));
        self.smaller.set_sensitive(size > *scale::SIZES.start());
        self.larger.set_sensitive(size < *scale::SIZES.end());
        self.server.set_label(server);
        for (switch, (about, _)) in self.notes.iter().zip(About::ALL) {
            switch.set_active(settings.wants(about));
        }
        self.shown.replace((settings.theme_name().to_owned(), accent.to_owned()));
    }

    /// The theme and accent marked as picked.
    pub fn shown(&self) -> (String, String) {
        self.shown.borrow().clone()
    }

    /// Draws where the update stands: one line, and the one thing to press.
    pub fn set_update(&self, state: &UpState) {
        let (line, button, changed) = match state {
            UpState::NotSetUp => ("Updates are not set up in this build. New versions are on the releases page.".to_owned(), None, true),
            UpState::Idle => (String::new(), Some("Check for updates".to_owned()), false),
            UpState::Checking => ("Checking".to_owned(), None, false),
            UpState::UpToDate => ("Up to date".to_owned(), Some("Check for updates".to_owned()), false),
            UpState::Found { release, can_install } => {
                let line =
                    if *can_install { format!("Version {} is out. Installing asks for your password.", release.version) } else { format!("Version {} is out. {}", release.version, hearth_core::update::UpdateError::NoInstaller.plain()) };
                (line, can_install.then(|| format!("Update to {}", release.version)), true)
            }
            UpState::Working(what) => (what.clone(), None, false),
            UpState::Installed(version) => (format!("Installed {version}. Restart Hearth to use it."), None, false),
            UpState::Failed(why) => (why.clone(), Some("Check for updates".to_owned()), false),
        };
        self.update_line.set_label(&line);
        set_class(&self.update_line, "error-text", matches!(state, UpState::Failed(_)));
        set_class(&self.update_line, "dim", !matches!(state, UpState::Failed(_)));
        self.update_button.set_visible(button.is_some());
        if let Some(label) = button {
            self.update_button.set_label(&label);
        }
        self.changed_button.set_visible(changed);
        self.changed_button.set_label(if matches!(state, UpState::NotSetUp) { "Releases" } else { "What changed" });
    }

    /// The size on the page (dev walk).
    pub fn size_text(&self) -> String {
        self.size.label().to_string()
    }

    /// The update line as shown (dev walk).
    pub fn update_text(&self) -> String {
        self.update_line.label().to_string()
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
    let app2 = app.clone();
    page.deleted_row.connect_clicked(move |_| app2.open_deleted());
    let app2 = app.clone();
    page.deleted.back.connect_clicked(move |_| app2.settings_back());
    for (button, (id, _)) in page.themes.iter().zip(THEMES) {
        let app2 = app.clone();
        button.connect_clicked(move |_| app2.set_theme(id));
    }
    for (button, (name, _, _)) in page.swatches.iter().zip(style::ACCENTS) {
        let app2 = app.clone();
        button.connect_clicked(move |_| app2.set_accent(name));
    }
    for (button, to) in [(&page.smaller, SizeKey::Smaller), (&page.larger, SizeKey::Larger)] {
        let app2 = app.clone();
        button.connect_clicked(move |_| app2.change_size(to));
    }
    for (switch, (about, _)) in page.notes.iter().zip(About::ALL) {
        let app2 = app.clone();
        switch.connect_active_notify(move |s| {
            if super::current_settings().wants(about) != s.is_active() {
                app2.change_settings(|all| all.want(about, s.is_active()));
            }
        });
    }
    let app2 = app.clone();
    page.disconnect.connect_clicked(move |_| app2.disconnect());
    let app2 = app.clone();
    page.update_button.connect_clicked(move |_| app2.update_pressed());
    let app2 = app.clone();
    page.changed_button.connect_clicked(move |_| app2.open_release_page());
}
