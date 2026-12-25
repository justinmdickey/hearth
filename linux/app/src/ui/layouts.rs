//! The layout the assistant gives Home and the side menu: reading it, its theme and accent, the
//! way back, and what it hid.

use std::rc::Rc;

use adw::prelude::*;
use gtk::{gio, glib};
use hearth_core::api::ApiError;
use hearth_core::layout::{Change, Part, AS_BEFORE, CHANGED, FAILED, GONE, HIDDEN, OFFLINE, PAGE_CHANGED, WAS_RESET};
use serde_json::Value;

use super::projects::{clear, label};
use super::{group, icons, rt, shell, App};
use crate::settings::Settings;

thread_local! {
    /// The theme and the accent of the layout in use. They are not the person's settings.
    static LOOK: std::cell::RefCell<(Option<String>, Option<String>)> = const { std::cell::RefCell::new((None, None)) };
}

/// The settings with the theme and the accent of the layout in use.
pub fn in_use(settings: &Settings) -> Settings {
    let mut s = settings.clone();
    LOOK.with(|l| {
        let l = l.borrow();
        l.0.iter().for_each(|t| s.theme = t.clone());
        l.1.iter().for_each(|a| s.accent = a.clone());
    });
    s
}

/// What is in use now: only that can be taken back.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct InUse {
    /// The profile and the revision of its layout, if it is not the standard one.
    pub home: Option<(String, i64)>,
    /// The revisions of the projects' pages that were read, without the archived projects'.
    pub pages: Vec<(String, i64)>,
}

/// "Layout changed" or "Project page changed", in the chat it was changed in.
pub fn change_card(change: &Change, now: &InUse) -> (gtk::Widget, gtk::Button) {
    let words = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(2).hexpand(true).valign(gtk::Align::Center).build();
    words.append(&label(if change.project.is_some() { PAGE_CHANGED } else { CHANGED }, &[]));
    if !change.note.is_empty() {
        let note = label(&change.note, &["small", "muted"]);
        note.set_lines(3);
        note.set_ellipsize(gtk::pango::EllipsizeMode::End);
        words.append(&note);
    }
    let undo = gtk::Button::builder().label("Undo").valign(gtk::Align::Center).css_classes(["chip"]).build();
    match &change.project {
        Some(id) => {
            undo.set_action_name(Some("win.page-undo"));
            undo.set_action_target_value(Some(&(id, change.rev, change.previous).to_variant()));
        }
        None => {
            undo.set_action_name(Some("win.layout-undo"));
            undo.set_action_target_value(Some(&(change.rev, change.previous).to_variant()));
        }
    }
    undo.set_visible(can_undo(change, now));
    let line = gtk::Box::builder().spacing(12).css_classes(["setting"]).build();
    line.append(&words);
    line.append(&undo);
    let card = group::plain();
    card.append(&line);
    (card.upcast(), undo)
}

pub fn can_undo(change: &Change, now: &InUse) -> bool {
    if let Some(id) = &change.project {
        return now.pages.iter().any(|(page, rev)| page == id && *rev == change.rev);
    }
    now.home.as_ref().is_some_and(|(profile, rev)| *profile == change.profile && *rev == change.rev)
}

/// A page that opens from Settings: a name, a way back, and a list.
pub struct ListPage {
    pub root: adw::ToolbarView,
    pub back: gtk::Button,
    list: gtk::Box,
}

impl ListPage {
    pub fn new(title: &str) -> ListPage {
        let back = icons::button("back", "Back (Esc)");
        let header = adw::HeaderBar::builder().title_widget(&gtk::Label::builder().label(title).css_classes(["title"]).build()).build();
        header.pack_start(&back);
        let list = gtk::Box::builder().orientation(gtk::Orientation::Vertical).margin_top(16).margin_bottom(32).margin_start(16).margin_end(16).spacing(12).build();
        let clamp = adw::Clamp::builder().unit(adw::LengthUnit::Px).maximum_size(super::columns::WIDEST).tightening_threshold(super::columns::WIDEST).child(&list).build();
        let scroller = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).child(&clamp).build();
        super::rubber::band(&scroller);
        let root = adw::ToolbarView::new();
        root.add_top_bar(&header);
        root.set_content(Some(&scroller));
        ListPage { root, back, list }
    }

    fn fill(&self, rows: Vec<(gtk::Widget, Box<dyn Fn()>)>) {
        clear(&self.list);
        if rows.is_empty() {
            return self.list.append(&label("Nothing is hidden", &["dim"]));
        }
        let group = group::plain();
        for (inside, act) in rows {
            let line = gtk::Box::builder().spacing(8).build();
            inside.set_hexpand(true);
            line.append(&inside);
            let end = icons::image("chevron");
            end.add_css_class("chevron");
            line.append(&end);
            let b = gtk::Button::builder().child(&line).css_classes(["row"]).build();
            b.connect_clicked(move |_| act());
            group.append(&b);
        }
        self.list.append(&group);
    }
}

impl App {
    /// Another server: its layouts are kept apart from the others'.
    pub(super) fn open_layouts(self: &Rc<Self>, server: &str) {
        let dir = if self.dev.is_some() { None } else { Some(glib::user_data_dir().join("hearth").join("layout")) };
        self.layouts.replace(hearth_core::layout::Layouts::open(dir, server));
        // The theme it had last, before the server has said anything.
        if self.dev.is_none() {
            self.layouts.borrow_mut().turn(&Settings::load().profile);
        }
        self.draw_look();
    }

    pub(super) fn close_layouts(&self) {
        self.layouts.replace(Default::default());
        self.shell.pane.home.clear();
        self.shell.pane.scroller.set_visible(true);
        self.forget_pages();
        self.forget_chat_cards();
        self.say_in_use();
        self.draw_look();
    }

    /// The profile is known, and whether the server has layouts at all (`None`: it did not say).
    pub(super) fn layouts_of(self: &Rc<Self>, profile: &str, on: Option<bool>) {
        let turned = self.layouts.borrow_mut().turn(profile);
        if on == Some(false) {
            self.layouts.borrow_mut().off();
        }
        if turned || on == Some(false) {
            self.layout_moved();
        }
        if on == Some(true) {
            self.read_layout();
        }
    }

    /// Everything that follows from the layout, drawn again.
    fn layout_moved(self: &Rc<Self>) {
        self.draw_look();
        self.show_chats();
        if self.settings_open() {
            self.draw_layout_rows();
        }
    }

    /// The cards in the chat about a change hear what is in use.
    pub(super) fn say_in_use(&self) {
        let home = {
            let l = self.layouts.borrow();
            l.custom().then(|| (l.profile().to_owned(), l.rev()))
        };
        self.shell.pane.set_layout_now(InUse { home, pages: self.pages_in_use() });
    }

    /// The theme and the accent in use, when they changed.
    fn draw_look(&self) {
        let look = {
            let l = self.layouts.borrow();
            let (theme, accent) = l.look();
            (theme.map(str::to_owned), accent.map(str::to_owned))
        };
        if LOOK.with(|l| *l.borrow() == look) {
            return;
        }
        LOOK.with(|l| l.replace(look));
        super::apply_theme(&super::current_settings());
        if self.settings_open() {
            self.show_settings();
        }
    }

    pub(super) fn layout_pushed(self: &Rc<Self>, frame: &Value) {
        let mine = self.layouts.borrow().available() && self.layouts.borrow_mut().pushed(frame);
        if mine {
            // Undo of a reset would now put away the layout that was made since.
            if self.layouts.borrow().custom() && self.layout_undo.take().is_some() {
                self.chat_gone.root.set_visible(false);
            }
            self.layout_moved();
            self.lives_changed();
        }
    }

    /// Reads the layout, and tells the server of a reset it has not heard of. What changed
    /// meanwhile by an event or the person is newer than the answer: it is asked again.
    pub(super) fn read_layout(self: &Rc<Self>) {
        let Some((api, profile, _)) = self.place() else { return };
        let (app, generation) = (self.clone(), self.generation());
        glib::spawn_future_local(async move {
            for _ in 0..5 {
                let turns = app.layouts.borrow().turns();
                let (api1, of) = (api.clone(), profile.clone());
                let Ok((mut rev, mut doc)) = rt::net(async move { api1.layout(&of).await }).await else { return };
                let same = |app: &App| app.generation() == generation && app.layouts.borrow().profile() == profile;
                if !same(&app) {
                    return;
                }
                if app.layouts.borrow().turns() != turns {
                    continue;
                }
                if app.layouts.borrow().owes_reset(rev, doc.is_some()) {
                    let (api2, of) = (api.clone(), profile.clone());
                    let Ok((now, none)) = rt::net(async move { api2.reset_layout(&of).await }).await else { return };
                    if !same(&app) {
                        return;
                    }
                    let taken_back = {
                        let l = app.layouts.borrow();
                        l.turns() != turns && l.custom() && l.rev() == rev
                    };
                    if taken_back {
                        // Undo was pressed while the reset was on its way.
                        let (api3, of) = (api.clone(), profile.clone());
                        let Ok(back) = rt::net(async move { api3.restore_layout(&of, rev).await }).await else { return };
                        if !same(&app) {
                            return;
                        }
                        (rev, doc) = back;
                    } else if app.layouts.borrow().turns() != turns {
                        continue;
                    } else {
                        (rev, doc) = (now, none);
                    }
                }
                app.layouts.borrow_mut().accept(rev, doc.as_ref());
                app.layout_moved();
                return;
            }
        });
    }

    /// Back to the standard layout, at once, with Undo.
    pub fn reset_layout(self: &Rc<Self>) {
        let Some(was) = self.layouts.borrow_mut().reset() else { return };
        self.layout_moved();
        self.say_at_bottom(WAS_RESET, true);
        self.layout_undo.set(Some(was));
        self.read_layout();
    }

    /// The layout `rev` again (0 is the standard one).
    pub(super) fn layout_back(self: &Rc<Self>, rev: i64) {
        if rev != 0 && self.layouts.borrow_mut().take_back(rev) {
            self.layout_moved();
            return self.say_at_bottom(AS_BEFORE, false);
        }
        let Some((api, profile, _)) = self.place() else { return };
        let (app, generation) = (self.clone(), self.generation());
        glib::spawn_future_local(async move {
            let of = profile.clone();
            let done = rt::net(async move { api.restore_layout(&of, rev).await }).await;
            if app.generation() != generation || app.layouts.borrow().profile() != profile {
                return;
            }
            let words = match done {
                Ok((rev, doc)) => {
                    app.layouts.borrow_mut().accept(rev, doc.as_ref());
                    app.layout_moved();
                    AS_BEFORE
                }
                Err(ApiError::Server { status: 409, .. }) => GONE,
                Err(ApiError::Server { .. }) => FAILED,
                Err(_) => OFFLINE,
            };
            app.say_at_bottom(words, false);
        });
    }

    /// The person chose a theme or an accent: the layout's gives way.
    pub(super) fn chose_look(&self, theme: bool, accent: bool) {
        self.layouts.borrow_mut().chose(theme, accent);
        self.draw_look();
    }

    /// The parts the layout hid from the side menu, of those there are.
    fn hidden_parts(&self) -> Vec<Part> {
        let on = self.features().projects;
        let hidden = self.layouts.borrow().shown().and_then(|l| l.menu.as_ref()).map(|m| m.hidden.clone()).unwrap_or_default();
        hidden.into_iter().filter(|p| *p != Part::Projects || on).collect()
    }

    /// The rows of Settings about the layout, and the pages behind them.
    pub(super) fn draw_layout_rows(self: &Rc<Self>) {
        let hidden = self.hidden_parts();
        let (on, custom) = {
            let l = self.layouts.borrow();
            (l.available(), l.custom())
        };
        self.settings.show_layout(on, custom, &hidden.iter().map(|p| p.label()).collect::<Vec<_>>().join(", "));
        if self.settings.page_is("hidden") {
            self.draw_hidden(&hidden);
        }
    }

    fn draw_hidden(self: &Rc<Self>, hidden: &[Part]) {
        let mut rows: Vec<(gtk::Widget, Box<dyn Fn()>)> = Vec::new();
        for part in hidden.iter().copied() {
            let line = gtk::Box::builder().spacing(10).build();
            let icon = match part {
                Part::Files => Some("file"),
                Part::Brain => Some("book"),
                Part::Controls => Some("shield"),
                Part::Projects | Part::Chats => None,
            };
            match icon {
                Some(icon) => line.append(&icons::in_column(Some(icon))),
                None if part == Part::Projects => line.append(&icons::folder_tile(false)),
                None => line.append(&icons::in_column(Some("chat"))),
            }
            line.append(&label(part.label(), &[]));
            let weak = Rc::downgrade(self);
            rows.push((line.upcast(), Box::new(move || weak.upgrade().iter().for_each(|app| app.open_hidden(part)))));
        }
        self.settings.hidden.fill(rows);
    }

    /// "Hidden in the menu" was pressed.
    pub fn show_hidden(self: &Rc<Self>) {
        self.draw_hidden(&self.hidden_parts());
        self.settings.show_page("hidden");
        self.settings.hidden.back.grab_focus();
    }

    fn open_hidden(self: &Rc<Self>, part: Part) {
        if part == Part::Chats {
            self.draw_hidden_chats();
            self.settings.show_page("hidden-chats");
            self.settings.hidden_chats.back.grab_focus();
            return;
        }
        self.close_settings();
        match part {
            Part::Files => self.show_files(),
            Part::Brain => self.show_brain(),
            Part::Projects => self.show_all_projects(false),
            _ => self.show_controls(),
        }
    }

    fn draw_hidden_chats(self: &Rc<Self>) {
        let chats: Vec<(String, String, i64)> = {
            let session = self.session.borrow();
            let Some(s) = session.as_ref() else { return };
            let mut all: Vec<_> = s.chats.iter().filter(|c| !s.features.projects || c.project_id.is_none()).collect();
            all.sort_by_key(|c| std::cmp::Reverse(c.updated_at));
            all.iter().map(|c| (c.id.clone(), c.display_title(), c.updated_at)).collect()
        };
        let (now, offset) = shell::clock();
        let mut rows: Vec<(gtk::Widget, Box<dyn Fn()>)> = Vec::new();
        for (id, title, at) in chats {
            let line = gtk::Box::builder().spacing(8).build();
            line.append(&gtk::Label::builder().label(&title).xalign(0.0).hexpand(true).ellipsize(gtk::pango::EllipsizeMode::End).build());
            line.append(&gtk::Label::builder().label(hearth_core::chat_list::when_label(at, now, offset)).css_classes(["small", "muted"]).build());
            let weak = Rc::downgrade(self);
            rows.push((
                line.upcast(),
                Box::new(move || {
                    weak.upgrade().iter().for_each(|app| {
                        app.close_settings();
                        app.open_chat(&id, true);
                    })
                }),
            ));
        }
        self.settings.hidden_chats.fill(rows);
    }

    /// Undo on the "Layout changed" card.
    pub(super) fn wire_layouts(self: &Rc<Self>) {
        let undo = gio::SimpleAction::new("layout-undo", Some(&<(i64, i64)>::static_variant_type()));
        let weak = Rc::downgrade(self);
        undo.connect_activate(move |_, at| {
            let (Some(app), Some((rev, previous))) = (weak.upgrade(), at.and_then(|v| v.get::<(i64, i64)>())) else { return };
            // Another layout since: this one is not the one to take back.
            if app.layouts.borrow().custom() && app.layouts.borrow().rev() == rev {
                app.layout_back(previous);
            }
        });
        self.window.add_action(&undo);
        let weak = Rc::downgrade(self);
        self.shell.pane.connect_blank(move |()| weak.upgrade().iter().for_each(|app| app.draw_home()));
        let page = &self.settings;
        let app = self.clone();
        page.hidden_row.connect_clicked(move |_| app.show_hidden());
        let app = self.clone();
        page.reset_button.connect_clicked(move |_| app.reset_layout());
        for b in [&page.hidden.back, &page.hidden_chats.back] {
            let app = self.clone();
            b.connect_clicked(move |_| app.settings_back());
        }
        page.hidden_row.update_property(&[gtk::accessible::Property::Label(HIDDEN)]);
    }
}
