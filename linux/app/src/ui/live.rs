//! Cards that keep themselves up to date: the line about how fresh one is, telling the server that
//! somebody looks at them, and the list of a profile's. The words are in `hearth_core::live`.
//! Home and a project's page (`project_cards`) show them the same way.

use std::cell::{Cell, RefCell};
use std::collections::{HashMap, HashSet};
use std::rc::Rc;
use std::time::{Duration, Instant};

use adw::prelude::*;
use gtk::glib;
use hearth_core::api::ApiError;
use hearth_core::layout::Section;
use hearth_core::live::{self as rules, Line, State, Widget, LOOK_EVERY, LOOK_HOLDS};
use hearth_core::projects::Tone;

use super::columns::Columns;
use super::group::{plain, Group};
use super::profiles_page::{named, At};
use super::projects::{asleep_at_first, dot, exact, label, pill};
use super::{attach, icons, rt, shell, App};

pub const LINE: &str = "live-line";

/// What the app remembers of its live cards.
#[derive(Default)]
pub struct Lives {
    /// When the server was last told that somebody looks at a project's page (its id) or at Home
    /// (`None`), since the connection came.
    looked: RefCell<HashMap<Option<String>, Instant>>,
    /// The ones being read because the person asked.
    reading: RefCell<HashSet<String>>,
    ticks: Cell<bool>,
}

/// The line under a live card. Pressing it offers to read it now, and the way to its switch.
pub fn line(app: &Rc<App>, id: &str, now: &Line) -> gtk::Button {
    let b = foot(now);
    let (weak, id) = (Rc::downgrade(app), id.to_owned());
    b.connect_clicked(move |b| weak.upgrade().iter().for_each(|app| app.live_menu(b, &id)));
    b
}

/// The same line, without what a press does.
pub fn foot(now: &Line) -> gtk::Button {
    let inside = gtk::Box::builder().spacing(8).build();
    inside.append(&dot(Tone::Act));
    let words = label("", &["small"]);
    inside.append(&words);
    let b = gtk::Button::builder().name(LINE).child(&inside).halign(gtk::Align::Start).css_classes(["live-line"]).build();
    say(&b, now);
    b
}

/// Other words on the same line: nothing around it moves.
pub fn say(line: &gtk::Button, now: &Line) {
    line.child().and_downcast::<gtk::Box>().iter().for_each(|inside| fresh(inside, now));
}

/// A dot when the values may not be true any more, and the words.
fn fresh(at: &gtk::Box, now: &Line) {
    at.first_child().iter().for_each(|d| d.set_visible(now.warns));
    let Some(words) = at.last_child().and_downcast::<gtk::Label>().filter(|w| w.text() != now.words || w.has_css_class("dim") != now.warns) else { return };
    words.set_label(&now.words);
    words.remove_css_class(if now.warns { "muted" } else { "dim" });
    words.add_css_class(if now.warns { "dim" } else { "muted" });
}

impl App {
    pub(super) fn online(&self) -> bool {
        self.session.borrow().as_ref().is_some_and(|s| s.link.state().borrow().is_online())
    }

    /// The line of a live card as it is now. `rests`: nothing reads it, its project is archived.
    pub(super) fn live_line(&self, live: &rules::Live, rests: bool, now: i64, online: bool) -> Line {
        if self.lives.reading.borrow().contains(&live.id) {
            return Line { words: rules::REFRESHING.to_owned(), warns: false };
        }
        if rests {
            live.at_rest(now)
        } else {
            live.line(now, online)
        }
    }

    pub(super) fn is_reading(&self, id: &str) -> bool {
        self.lives.reading.borrow().contains(id)
    }

    pub(super) fn menu_row(self: &Rc<Self>, icon: &'static str, name: &'static str, act: impl Fn(&Rc<App>) + 'static) -> attach::Row {
        let weak = Rc::downgrade(self);
        attach::Row { icon, name, about: "", act: Box::new(move || weak.upgrade().iter().for_each(&act)) }
    }

    fn live_menu(self: &Rc<Self>, at: &gtk::Button, id: &str) {
        if !self.features().widgets {
            return;
        }
        let id = id.to_owned();
        let off = |cards: &[Section]| cards.iter().any(|s| matches!(s, Section::Card { live: Some(l), .. } if l.id == id && l.state == State::Off));
        let off = match self.page_shown() {
            Some(p) => off(&self.page_cards(&p.id)),
            None => self.layouts.borrow().shown().is_some_and(|l| off(&l.sections)),
        };
        let mut rows = Vec::new();
        if !off {
            rows.push(self.menu_row("retry", rules::REFRESH, move |app| app.refresh_live(&id)));
        }
        rows.push(self.menu_row("gear", rules::TITLE, |app| app.open_live()));
        attach::menu(at, rows);
    }

    /// Reads one now. The new values come with the layout.
    pub(super) fn refresh_live(self: &Rc<Self>, id: &str) {
        let Some((api, profile, _)) = self.place() else { return };
        if !self.lives.reading.borrow_mut().insert(id.to_owned()) {
            return;
        }
        self.draw_lives();
        let (app, generation, id) = (self.clone(), self.generation(), id.to_owned());
        glib::spawn_future_local(async move {
            let of = id.clone();
            let got = rt::net(async move { api.refresh_widget(&profile, &of).await }).await;
            app.lives.reading.borrow_mut().remove(&id);
            if app.generation() != generation {
                return;
            }
            app.draw_lives();
            if let Err(e) = &got {
                app.say_at_bottom(&rules::refused(e), false);
            }
            // The event about it comes only while somebody looks at the card.
            if !matches!(got, Err(ApiError::Unreachable)) {
                app.read_layout();
                app.page_shown().iter().for_each(|p| app.read_page(&p.id));
                app.reread_chat_cards();
                app.lives_changed();
            }
        });
    }

    /// Wherever live cards are drawn now: their lines again.
    fn draw_lives(self: &Rc<Self>) {
        self.draw_home();
        self.draw_page();
        self.draw_chat_cards();
        self.say_ages();
    }

    /// The connection came or went.
    pub(super) fn lives_link(self: &Rc<Self>) {
        if !self.online() {
            self.lives.looked.borrow_mut().clear();
        }
        self.pages_link();
        self.chat_cards_link();
        if self.shell.pane.home.root.is_visible() {
            self.draw_home();
        }
        self.say_ages();
    }

    /// Tells the server that somebody looks at Home or a project's page, once a minute and only while
    /// it is on screen.
    pub(super) fn look(self: &Rc<Self>) {
        if self.window.is_suspended() || !self.features().widgets || !self.online() {
            return;
        }
        let live = |cards: &[Section]| cards.iter().any(|s| matches!(s, Section::Card { live: Some(_), .. }));
        let at = match self.page_shown() {
            Some(p) if live(&self.page_cards(&p.id)) => Some(p.id),
            None if self.shell.pane.home.root.is_mapped() && self.layouts.borrow().shown().is_some_and(|l| live(&l.sections)) => None,
            _ => return,
        };
        let since = self.lives.looked.borrow().get(&at).map(Instant::elapsed);
        // Asked every half minute, by timers that are never exact.
        if since.is_some_and(|s| s + Duration::from_secs(5) < LOOK_EVERY) {
            return;
        }
        let Some((api, profile, _)) = self.place() else { return };
        self.lives.looked.borrow_mut().insert(at.clone(), Instant::now());
        let (app, of) = (self.clone(), at.clone());
        glib::spawn_future_local(async move {
            let project = of.clone();
            let told = rt::net(async move {
                match project {
                    Some(id) => api.look_at_page(&id).await,
                    None => api.look(&profile).await,
                }
            });
            if let Err(ApiError::Unreachable) = told.await {
                app.lives.looked.borrow_mut().remove(&of);
            }
        });
        // While nobody looked the server read on and sent no event.
        if since.is_none_or(|s| s >= LOOK_HOLDS) {
            match at {
                // The first time, opening the page has read it.
                Some(id) => since.iter().for_each(|_| self.read_page(&id)),
                None => self.read_layout(),
            }
        }
    }

    pub(super) fn wire_lives(self: &Rc<Self>) {
        let later = |app: &Rc<App>| {
            let weak = Rc::downgrade(app);
            move || {
                let weak = weak.clone();
                glib::idle_add_local_once(move || weak.upgrade().iter().for_each(|app| app.look()));
            }
        };
        let look = later(self);
        self.shell.pane.home.root.connect_map(move |_| look());
        let look = later(self);
        self.window.connect_suspended_notify(move |_| look());
    }

    // ---- the list of a profile's

    /// The list, from a card: Back leads there again.
    pub(super) fn open_live(self: &Rc<Self>) {
        let Some((_, profile, _)) = self.place() else { return };
        self.open_settings();
        self.settings.profiles.start_from_chat();
        self.open_profiles(At::Live(profile));
    }

    /// Something about them may be new: the list is read again if it is open.
    pub(super) fn lives_changed(self: &Rc<Self>) {
        if self.live_page().is_some() {
            self.read_profiles();
        }
    }

    /// The profile whose list is on screen.
    fn live_page(&self) -> Option<String> {
        match self.settings.profiles.at() {
            Some(At::Live(id)) if self.settings_open() && self.settings.page_is("profiles") => Some(id),
            _ => None,
        }
    }

    /// The ages on the open list go on, without drawing it again.
    fn say_ages(self: &Rc<Self>) {
        let Some(profile) = self.live_page() else { return };
        let (now, online) = (shell::clock().0, self.online());
        for w in self.settings.profiles.lives(&profile).unwrap_or_default() {
            if let Some(l) = named(self.settings.profiles.root.upcast_ref(), &format!("age-{}", w.live.id)).and_downcast::<gtk::Box>() {
                fresh(&l, &self.live_line(&w.live, w.rests, now, online));
            }
        }
    }

    fn tick_ages(self: &Rc<Self>) {
        if self.lives.ticks.replace(true) {
            return;
        }
        let weak = Rc::downgrade(self);
        glib::timeout_add_seconds_local(30, move || {
            let Some(app) = weak.upgrade() else { return glib::ControlFlow::Break };
            app.say_ages();
            let on = app.live_page().is_some();
            app.lives.ticks.set(on);
            if on {
                glib::ControlFlow::Continue
            } else {
                glib::ControlFlow::Break
            }
        });
    }

    pub(super) fn draw_live(self: &Rc<Self>, groups: &Columns, profile: &str) -> String {
        match self.settings.profiles.lives(profile) {
            None if self.settings.profiles.has_problem() => {
                let again = pill("Try again", false);
                again.set_halign(gtk::Align::Start);
                let app = Rc::downgrade(self);
                again.connect_clicked(move |_| app.upgrade().iter().for_each(|app| app.try_profiles_again()));
                groups.append(&again);
            }
            None => groups.append(&label("Loading", &["dim"])),
            Some(all) if all.is_empty() => {
                let g = plain();
                let b = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(2).css_classes(["setting"]).build();
                b.append(&label(rules::NONE, &[]));
                b.append(&label(rules::ASK_FOR_ONE, &["small", "muted"]));
                g.append(&b);
                groups.append(&g);
            }
            Some(all) => {
                let (used, rest): (Vec<Widget>, Vec<Widget>) = all.into_iter().partition(|w| w.placed);
                if !used.is_empty() {
                    let g = plain();
                    used.iter().for_each(|w| g.append(&self.live_row(profile, w)));
                    groups.append(&g);
                }
                if !rest.is_empty() {
                    let g = Group::new(rules::NOT_SHOWN);
                    rest.iter().for_each(|w| g.body.append(&self.live_row(profile, w)));
                    groups.append(&g.root);
                }
                self.tick_ages();
            }
        }
        rules::TITLE.to_owned()
    }

    /// One of them with its switch. Pressed, it opens: its script, and what can be done with it.
    fn live_row(self: &Rc<Self>, profile: &str, w: &Widget) -> gtk::Box {
        let page = &self.settings.profiles;
        let id = &w.live.id;
        let open = page.live_open(id);
        let words = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(2).hexpand(true).valign(gtk::Align::Center).build();
        words.append(&label(w.name(), &[]));
        words.append(&label(&w.about(), &["small", "muted"]));
        let age = gtk::Box::builder().name(format!("age-{id}")).spacing(8).build();
        age.append(&dot(Tone::Act));
        let said = label("", &["small"]);
        said.set_hexpand(true);
        age.append(&said);
        fresh(&age, &self.live_line(&w.live, w.rests, shell::clock().0, self.online()));
        words.append(&age);
        let inside = gtk::Box::builder().spacing(8).build();
        inside.append(&words);
        let mark = icons::image(if open { "chevron-down" } else { "chevron" });
        mark.add_css_class("chevron");
        inside.append(&mark);
        let press = gtk::Button::builder().name(format!("live-{id}")).child(&inside).hexpand(true).css_classes(["row"]).build();
        press.update_state(&[gtk::accessible::State::Expanded(Some(open))]);
        let (app, of) = (Rc::downgrade(self), id.clone());
        press.connect_clicked(move |_| {
            app.upgrade().iter().for_each(|app| {
                app.settings.profiles.turn_live(&of);
                app.draw_profiles();
            });
        });
        let s = super::controls::named_switch(&format!("Keep {} up to date", w.name()), w.on);
        s.set_widget_name(&format!("switch-{id}"));
        s.set_valign(gtk::Align::Center);
        s.set_margin_end(12);
        let (app, of, whose) = (Rc::downgrade(self), id.clone(), profile.to_owned());
        s.connect_active_notify(move |s| {
            let (on, of, whose) = (s.is_active(), of.clone(), whose.clone());
            if let Some(app) = app.upgrade() {
                app.change_server(move |api| async move { api.switch_widget(&whose, &of, on).await }, |app, ()| app.read_layout());
            }
        });
        let line = gtk::Box::builder().spacing(4).css_classes(["with-switch"]).build();
        line.append(&press);
        line.append(&s);
        let all = gtk::Box::builder().orientation(gtk::Orientation::Vertical).css_classes(["live-row"]).build();
        all.append(&line);
        if open {
            all.append(&self.live_details(profile, w));
        }
        all
    }

    fn live_details(self: &Rc<Self>, profile: &str, w: &Widget) -> gtk::Box {
        let part = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(10).css_classes(["part", "goes-on"]).build();
        let id = w.live.id.clone();
        if self.settings.profiles.edits(&format!("delete-{id}")) {
            part.append(&label(rules::DELETE, &["strong"]));
            part.append(&label(rules::DELETE_NOTE, &["small", "dim"]));
            let yes = gtk::Button::builder().name("delete-yes").label("Delete").css_classes(["pill", "destructive-action"]).build();
            // A double click on the button that asks does not land on this one.
            asleep_at_first(&yes);
            let (app, whose) = (Rc::downgrade(self), profile.to_owned());
            yes.connect_clicked(move |_| {
                let (whose, id) = (whose.clone(), id.clone());
                if let Some(app) = app.upgrade() {
                    app.change_server(move |api| async move { api.delete_widget(&whose, &id).await }, |app, ()| app.read_layout());
                }
            });
            let ends = gtk::Box::builder().spacing(8).build();
            ends.append(&yes);
            ends.append(&self.cancel());
            part.append(&ends);
            return part;
        }
        if let Some(script) = &w.script {
            part.append(&label(rules::SCRIPT, &["small", "dim"]));
            part.append(&exact(script));
        }
        let ends = gtk::Box::builder().spacing(8).build();
        if w.on && !w.rests {
            let now = pill(rules::REFRESH, false);
            now.set_widget_name(&format!("refresh-{id}"));
            let (app, of) = (Rc::downgrade(self), id.clone());
            now.connect_clicked(move |_| app.upgrade().iter().for_each(|app| app.refresh_live(&of)));
            ends.append(&now);
        }
        let gone = pill("Delete…", false);
        gone.set_widget_name(&format!("delete-{id}"));
        gone.add_css_class("deletes");
        gone.connect_clicked(self.edits_on(&format!("delete-{id}")));
        ends.append(&gone);
        part.append(&ends);
        part
    }
}
