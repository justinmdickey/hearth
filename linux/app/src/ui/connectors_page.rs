//! The connectors of the server's Claude account, for one profile: which it uses, and what their
//! tools may do without a question. Two parts of Controls. The rules and words are in
//! `hearth_core::connectors`.

use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use std::rc::Rc;
use std::time::Duration;

use adw::prelude::*;
use gtk::{gio, glib, pango};
use hearth_core::api::{Api, ApiError, Profile};
use hearth_core::cache::Cache;
use hearth_core::connectors::{self as rules, Connector, Fix, Page, State};

use super::brain::scrolled;
use super::columns::{Columns, WIDEST};
use super::controls::Part;
use super::group::{self, Group};
use super::icons;
use super::projects::{clear, label, pill};
use super::scale::scaled;
use super::{App, View};
use crate::rt;

/// What the page was drawn from: the part, whose, the order of the rows, whether those that wait
/// for a sign-in are open, what a check came to, and whether one can go back to the default.
type Drawn = (Part, Vec<(String, String)>, Page, Vec<String>, bool, Option<String>, bool);

pub struct ConnectorsPage {
    root: gtk::ScrolledWindow,
    notes: gtk::Box,
    groups: Columns,
    foot: gtk::Box,
    pages: RefCell<HashMap<String, Page>>,
    /// The profile that is looked at: it need not be the one of the chat.
    at: RefCell<String>,
    /// The order of the first list the server gave, kept until it is asked for again.
    order: RefCell<Vec<String>>,
    waits_open: Cell<bool>,
    said: RefCell<Option<String>>,
    /// The sign-in page of this connector is open in the browser: back here it is checked.
    away: RefCell<Option<(String, String)>>,
    /// A sign-in page to open once this window is in front again.
    link: RefCell<Option<String>>,
    /// The page was opened from a chat, and Back goes there.
    from_chat: Cell<bool>,
    /// Opened from the Claude account in Settings, which Back shows again.
    from_settings: Cell<bool>,
    /// Counts the times a part was opened, to stop looking again for one that was left.
    turn: Cell<u64>,
    drawn: RefCell<Option<Drawn>>,
    /// What would have been opened in the browser (dev walk).
    pub opened: RefCell<Vec<String>>,
}

fn column(spacing: i32) -> gtk::Box {
    gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(spacing).build()
}

/// A line with something at its end.
fn line(name: &str, second: Option<(&str, &str)>, end: Option<&gtk::Widget>) -> gtk::Box {
    let words = column(2);
    words.set_hexpand(true);
    words.set_valign(gtk::Align::Center);
    words.append(&label(name, &[]));
    if let Some((second, class)) = second {
        words.append(&label(second, &["small", class]));
    }
    let b = gtk::Box::builder().spacing(12).css_classes(["setting"]).build();
    b.append(&words);
    if let Some(end) = end {
        end.set_valign(gtk::Align::Center);
        b.append(end);
    }
    b
}

/// A list to pick one of, under `button`.
pub(super) fn choices(button: &gtk::Button, rows: Vec<(gtk::Widget, bool)>, act: impl Fn(usize) + 'static) {
    let list = gtk::Box::builder().orientation(gtk::Orientation::Vertical).width_request(190).build();
    let pop = gtk::Popover::builder().has_arrow(false).position(gtk::PositionType::Bottom).halign(gtk::Align::End).build();
    pop.add_css_class("picker");
    let act = Rc::new(act);
    for (i, (inside, on)) in rows.into_iter().enumerate() {
        let row = gtk::Box::builder().spacing(10).build();
        inside.set_hexpand(true);
        row.append(&inside);
        if on {
            let check = icons::image("check");
            check.add_css_class("accent-text");
            row.append(&check);
        }
        let b = gtk::Button::builder().child(&row).css_classes(["menu-row"]).build();
        b.update_state(&[gtk::accessible::State::Checked(if on { gtk::AccessibleTristate::True } else { gtk::AccessibleTristate::False })]);
        let (pop, act) = (pop.downgrade(), act.clone());
        b.connect_clicked(move |_| {
            pop.upgrade().iter().for_each(|p| p.popdown());
            if !on {
                act(i);
            }
        });
        list.append(&b);
    }
    pop.set_child(Some(&scaled(&list)));
    pop.set_parent(button);
    pop.connect_closed(|pop| {
        let pop = pop.clone();
        glib::idle_add_local_once(move || pop.unparent());
    });
    pop.popup();
}

fn find(root: &gtk::Widget, name: &str) -> Option<gtk::Widget> {
    if root.widget_name() == name {
        return Some(root.clone());
    }
    let mut child = root.first_child();
    while let Some(c) = child {
        if let Some(found) = find(&c, name) {
            return Some(found);
        }
        child = c.next_sibling();
    }
    None
}

impl ConnectorsPage {
    pub fn new() -> Rc<ConnectorsPage> {
        let (notes, groups, foot) = (column(4), Columns::new(1), gtk::Box::builder().spacing(12).build());
        let all = column(12);
        all.append(&notes);
        all.append(&groups);
        all.append(&foot);
        Rc::new(ConnectorsPage {
            root: scrolled(&all, WIDEST),
            notes,
            groups,
            foot,
            pages: RefCell::default(),
            at: RefCell::default(),
            order: RefCell::default(),
            waits_open: Cell::new(false),
            said: RefCell::default(),
            away: RefCell::default(),
            link: RefCell::default(),
            from_chat: Cell::new(false),
            from_settings: Cell::new(false),
            turn: Cell::new(0),
            drawn: RefCell::default(),
            opened: RefCell::default(),
        })
    }

    pub fn wire(self: &Rc<Self>, app: &Rc<App>) {
        let (me, weak) = (Rc::downgrade(self), Rc::downgrade(app));
        app.window.connect_is_active_notify(move |_| {
            if let (Some(me), Some(app)) = (me.upgrade(), weak.upgrade()) {
                me.came_back(&app);
            }
        });
    }

    /// Nothing of the last server or profile stays.
    pub fn forget(&self) {
        self.pages.borrow_mut().clear();
        self.at.take();
        self.order.take();
        self.said.take();
        self.away.take();
        self.link.take();
        self.drawn.take();
        self.turn.set(self.turn.get() + 1);
    }

    /// Whether Back leads to the chat it was opened from.
    pub fn leads_to_chat(&self) -> bool {
        self.from_chat.replace(false)
    }

    /// Opened from the list of Controls: Back leads there.
    pub fn shown_from_list(&self) {
        self.from_chat.set(false);
        self.from_settings.set(false);
    }

    pub fn leads_to_settings(&self) -> bool {
        self.from_settings.replace(false)
    }

    fn page<R>(&self, profile: &str, f: impl FnOnce(&mut Page) -> R) -> R {
        f(self.pages.borrow_mut().entry(profile.to_owned()).or_default())
    }

    /// The page of the profile that is looked at (dev walk).
    pub fn state(&self) -> Page {
        self.pages.borrow().get(&*self.at.borrow()).cloned().unwrap_or_default()
    }

    fn cache(app: &App) -> Option<Cache> {
        if app.dev.is_some() {
            None
        } else {
            Cache::default_location()
        }
    }

    /// A part was opened: ask how things are.
    pub fn opened(self: &Rc<Self>, app: &Rc<App>, part: &Part) {
        self.turn.set(self.turn.get() + 1);
        self.said.take();
        if self.at.borrow().is_empty() {
            self.look_at(app, None);
        }
        self.read(app, part);
    }

    fn look_at(&self, app: &App, profile: Option<String>) {
        let Some((_, own, _)) = app.place() else { return };
        let profile = profile.unwrap_or(own);
        self.order.take();
        self.waits_open.set(false);
        if self.page(&profile, |p| p.list.is_none()) {
            let server = app.session.borrow().as_ref().map(|s| s.server.as_str().to_owned()).unwrap_or_default();
            if let Some(v) = Self::cache(app).and_then(|c| c.load_connectors(&server, &profile)) {
                self.page(&profile, |p| p.saved(&v));
            }
        }
        self.at.replace(profile);
    }

    /// Asks the server again for what is open: when it opens, and when the connection is back.
    pub fn read(self: &Rc<Self>, app: &Rc<App>, part: &Part) {
        match part {
            Part::Connectors => self.load(app, false, 5),
            Part::Connector(id) => {
                let (profile, id) = (self.at.borrow().clone(), id.clone());
                let asked = self.page(&profile, Page::load);
                let of = id.clone();
                self.ask(app, &profile, |api, profile| async move { api.connector(&profile, &id).await }, move |_, _, p, got| p.opened(&of, asked, got));
            }
            _ => {}
        }
    }

    /// Reads the list. One that is old is asked of Claude, and while something is still on its
    /// way on the server it is looked at again, `more` times at most.
    fn load(self: &Rc<Self>, app: &Rc<App>, refresh: bool, more: u32) {
        let (profile, turn) = (self.at.borrow().clone(), self.turn.get());
        let asked = self.page(&profile, Page::load);
        let of = profile.clone();
        self.ask(
            app,
            &profile,
            move |api, profile| async move { api.connectors(&profile, refresh).await },
            move |me, app, p, got| {
                p.loaded(asked, got);
                p.use_settled();
                let Some(l) = p.list.as_ref().filter(|_| p.live) else { return };
                if refresh || me.order.borrow().is_empty() {
                    me.order.replace(l.connectors.iter().map(Connector::key).collect());
                }
                let (old, moves) = (!refresh && l.old(super::shell::clock().0), l.moves());
                if (!old && !moves) || more == 0 {
                    return;
                }
                let (me, app) = (Rc::downgrade(me), Rc::downgrade(app));
                glib::timeout_add_local_once(Duration::from_millis(if old { 0 } else { 4000 }), move || {
                    let (Some(me), Some(app)) = (me.upgrade(), app.upgrade()) else { return };
                    if me.turn.get() == turn && *me.at.borrow() == of {
                        me.load(&app, old, more - 1);
                    }
                });
            },
        );
    }

    /// Asks the server about `profile`, hands its answer to that profile's page, keeps the copy
    /// and draws. Drawing waits a moment: a switch is not taken away while it is being pressed.
    fn ask<T: Send + 'static, F: std::future::Future<Output = Result<T, ApiError>> + Send + 'static>(
        self: &Rc<Self>,
        app: &Rc<App>,
        profile: &str,
        call: impl FnOnce(Api, String) -> F + Send + 'static,
        done: impl FnOnce(&Rc<Self>, &Rc<App>, &mut Page, Result<T, ApiError>) + 'static,
    ) {
        let Some((api, ..)) = app.place() else { return };
        self.draw_soon(app);
        let (me, app, generation, profile) = (self.clone(), app.clone(), app.generation(), profile.to_owned());
        glib::spawn_future_local(async move {
            let of = profile.clone();
            let got = rt::net(async move { call(api, of).await }).await;
            if app.generation() != generation {
                return;
            }
            // Out of the map meanwhile, so that `done` may ask again.
            let mut page = me.pages.borrow_mut().remove(&profile).unwrap_or_default();
            done(&me, &app, &mut page, got);
            let (copy, server) = (page.to_json().filter(|_| page.live), app.session.borrow().as_ref().map(|s| s.server.as_str().to_owned()));
            me.pages.borrow_mut().insert(profile.clone(), page);
            me.draw_soon(&app);
            if let (Some(cache), Some(copy), Some(server)) = (Self::cache(&app), copy, server) {
                let _ = gio::spawn_blocking(move || cache.save_connectors(&server, &profile, &copy)).await;
            }
        });
    }

    fn draw_soon(self: &Rc<Self>, app: &Rc<App>) {
        let app = Rc::downgrade(app);
        glib::idle_add_local_once(move || {
            if let Some(app) = app.upgrade() {
                app.draw_controls();
            }
        });
    }

    // ---- what the person changes

    fn switch(self: &Rc<Self>, app: &Rc<App>, id: &str, on: bool) {
        self.said.take();
        let (profile, id) = (self.at.borrow().clone(), id.to_owned());
        if !self.page(&profile, |p| p.switch(&id, on)) {
            return;
        }
        let of = id.clone();
        self.ask(
            app,
            &profile,
            move |api, profile| async move { api.set_connector(&profile, &id, on).await },
            move |_, app, p, got| {
                if p.switched(&of, got) {
                    app.controls_say(rules::NEXT_MESSAGE);
                }
            },
        );
    }

    fn follow(self: &Rc<Self>, app: &Rc<App>, id: &str) {
        self.said.take();
        let (profile, id) = (self.at.borrow().clone(), id.to_owned());
        if !self.page(&profile, |p| p.follow(&id)) {
            return;
        }
        let of = id.clone();
        self.ask(
            app,
            &profile,
            move |api, profile| async move { api.follow_default(&profile, &id).await },
            move |_, app, p, got| {
                if p.switched(&of, got) {
                    app.controls_say(rules::NEXT_MESSAGE);
                }
            },
        );
    }

    fn set_new(self: &Rc<Self>, app: &Rc<App>, on: bool) {
        let profile = self.at.borrow().clone();
        let Some(asked) = self.page(&profile, |p| p.set_new(on)) else { return };
        self.ask(
            app,
            &profile,
            move |api, profile| async move { api.set_new_connectors(&profile, on).await },
            move |_, app, p, got| {
                if p.new_set(asked, got) {
                    app.controls_say(rules::NEXT_MESSAGE);
                }
            },
        );
    }

    fn set_used(self: &Rc<Self>, app: &Rc<App>, on: bool) {
        let profile = self.at.borrow().clone();
        if !self.page(&profile, |p| p.set_used(on)) {
            return;
        }
        self.ask(
            app,
            &profile,
            move |api, profile| async move { api.use_connectors(&profile, on).await },
            |me, app, p, got| {
                if p.used_set(got) {
                    let (me, app) = (me.clone(), app.clone());
                    glib::idle_add_local_once(move || me.load(&app, false, 5));
                }
            },
        );
    }

    fn sign_in(self: &Rc<Self>, app: &Rc<App>, id: &str) {
        self.said.take();
        let (profile, id) = (self.at.borrow().clone(), id.to_owned());
        if !self.page(&profile, |p| p.begin(&id)) {
            return;
        }
        let (of, whose) = (id.clone(), profile.clone());
        self.ask(
            app,
            &profile,
            move |api, profile| async move { api.sign_in_connector(&profile, &id).await },
            move |me, app, p, got| {
                if let Some(url) = p.sign_in(&of, got) {
                    me.away.replace(Some((whose, of)));
                    me.link.replace(Some(url));
                    // The answer can take a while: no browser over another program the person
                    // went to meanwhile.
                    me.open_link(app);
                }
            },
        );
    }

    fn in_front(app: &App) -> bool {
        app.pretend_active.get().unwrap_or_else(|| app.window.is_active())
    }

    fn open_link(self: &Rc<Self>, app: &Rc<App>) -> bool {
        if !Self::in_front(app) {
            return false;
        }
        let Some(url) = self.link.take() else { return false };
        if app.dev.is_some() {
            self.opened.borrow_mut().push(url);
            return true;
        }
        let (me, weak) = (self.clone(), Rc::downgrade(app));
        gtk::UriLauncher::new(&url).launch(Some(&app.window), gio::Cancellable::NONE, move |done| {
            if let (Err(_), Some(app)) = (done, weak.upgrade()) {
                me.away.take();
                app.controls_say(rules::NO_BROWSER);
            }
        });
        true
    }

    /// The window is in front again: a sign-in page that waited opens, or the one that was open
    /// has done its work and the connector is checked, once.
    pub fn came_back(self: &Rc<Self>, app: &Rc<App>) {
        if !Self::in_front(app) || self.open_link(app) {
            return;
        }
        if let Some((profile, id)) = self.away.take() {
            self.check(app, &profile, &id);
        }
    }

    fn check(self: &Rc<Self>, app: &Rc<App>, profile: &str, id: &str) {
        self.said.take();
        if !self.page(profile, |p| p.begin(id)) {
            return;
        }
        let (of, id, whose) = (id.to_owned(), id.to_owned(), profile.to_owned());
        self.ask(
            app,
            profile,
            move |api, profile| async move { api.check_connector(&profile, &id).await },
            move |me, app, p, got| {
                let said = p.checked(&of, got);
                if *me.at.borrow() == whose && app.shell.controls.part() == Part::Connector(of) {
                    me.said.replace(said);
                }
            },
        );
    }

    fn always(self: &Rc<Self>, app: &Rc<App>, id: &str, tool: &str, allow: bool) {
        self.said.take();
        let (profile, id, tool) = (self.at.borrow().clone(), id.to_owned(), tool.to_owned());
        if !self.page(&profile, |p| p.begin(&id)) {
            return;
        }
        let of = id.clone();
        self.ask(app, &profile, move |api, profile| async move { api.set_tool_always(&profile, &id, &tool, allow).await }, move |_, _, p, got| p.always_set(&of, got));
    }

    // ---- drawing

    /// Puts the page into `into` and draws it if something changed. Returns its title.
    pub fn show(self: &Rc<Self>, app: &Rc<App>, part: &Part, into: &gtk::Box) -> String {
        if self.root.parent().as_ref() != Some(into.upcast_ref()) {
            clear(into);
            into.append(&self.root);
            self.drawn.take();
        }
        let page = self.state();
        let profiles = app.session.borrow().as_ref().map(|s| s.profiles.clone()).unwrap_or_default();
        let title = match part {
            Part::Connector(id) => page.one(id).map_or("Connector".to_owned(), Connector::title),
            _ => "Connectors".to_owned(),
        };
        let of = (part.clone(), profiles.iter().map(|p| (p.id.clone(), p.name.clone())).collect(), page, self.order.borrow().clone(), self.waits_open.get(), self.said.borrow().clone(), app.features().connector_default);
        if self.drawn.borrow().as_ref() == Some(&of) {
            return title;
        }
        let same = self.drawn.borrow().as_ref().is_some_and(|d| d.0 == *part);
        // The keyboard stays on what it is on.
        let on = gtk::prelude::RootExt::focus(&app.window).filter(|w| w.is_ancestor(&self.root)).map(|w| w.widget_name());
        clear(&self.notes);
        self.groups.clear();
        clear(&self.foot);
        let name = profiles.iter().find(|p| p.id == *self.at.borrow()).map_or("this profile".to_owned(), |p| p.name.clone());
        match part {
            Part::Connector(id) => self.draw_one(app, &of.2, id, &name),
            _ => self.draw_list(app, &of.2, &profiles, &name),
        }
        self.drawn.replace(Some(of));
        if !same {
            self.root.vadjustment().set_value(0.0);
        }
        if let Some(w) = on.and_then(|n| find(self.root.upcast_ref(), &n)) {
            w.grab_focus();
        }
        title
    }

    fn note(&self, text: &str, class: &str) {
        self.notes.append(&label(text, &[class]));
    }

    /// What is wrong or old. Offline says so once.
    fn draw_notes(&self, p: &Page) {
        if p.offline {
            self.note(rules::OFFLINE, "dim");
        } else if let Some(problem) = &p.problem {
            self.note(problem, "warning-text");
        }
    }

    fn act(self: &Rc<Self>, app: &Rc<App>, f: impl Fn(&Rc<Self>, &Rc<App>) + 'static) -> impl Fn() + 'static {
        let (me, app) = (Rc::downgrade(self), Rc::downgrade(app));
        move || {
            if let (Some(me), Some(app)) = (me.upgrade(), app.upgrade()) {
                f(&me, &app);
            }
        }
    }

    fn switch_of(self: &Rc<Self>, app: &Rc<App>, key: &str, name: &str, on: bool, live: bool, f: impl Fn(&Rc<Self>, &Rc<App>, bool) + 'static) -> gtk::Switch {
        let s = gtk::Switch::builder().active(on).sensitive(live).valign(gtk::Align::Center).build();
        s.set_widget_name(&format!("switch {key}"));
        s.update_property(&[gtk::accessible::Property::Label(name)]);
        let (me, app) = (Rc::downgrade(self), Rc::downgrade(app));
        s.connect_state_set(move |_, to| {
            if let (Some(me), Some(app)) = (me.upgrade(), app.upgrade()) {
                f(&me, &app, to);
            }
            glib::Propagation::Proceed
        });
        s
    }

    fn draw_list(self: &Rc<Self>, app: &Rc<App>, p: &Page, profiles: &[Profile], name: &str) {
        let there = p.list.as_ref().is_some_and(|l| l.available);
        let own = group::plain();
        let inside = column(0);
        inside.add_css_class("group-body");
        own.append(&inside);
        if profiles.len() > 1 {
            inside.append(&self.whose(app, profiles));
        }
        if there {
            let words = format!("Use connectors in {name}");
            let s = self.switch_of(app, "use", &words, p.used(), p.live, |me, app, on| me.set_used(app, on));
            inside.append(&line(&words, None, Some(s.upcast_ref())));
            if let Some(on) = p.new_on() {
                let s = self.switch_of(app, "new", "New connectors", on, p.live, |me, app, on| me.set_new(app, on));
                inside.append(&line("New connectors", Some((rules::NEW_SAYS, "dim")), Some(s.upcast_ref())));
            }
        }
        if inside.first_child().is_some() {
            self.groups.append(&own);
        }
        let Some(list) = &p.list else {
            if p.loading() {
                let b = gtk::Box::builder().spacing(12).css_classes(["part"]).build();
                b.append(&gtk::Spinner::builder().spinning(true).build());
                b.append(&label("Asking Claude…", &["dim"]));
                self.groups.append(&b);
            } else {
                self.empty(app, p.problem.as_deref().unwrap_or("Nothing loaded yet"), Fix::Retry, true);
            }
            return;
        };
        self.draw_notes(p);
        if list.connectors.is_empty() {
            let (words, fix) = list.empty();
            return self.empty(app, &words, fix, !p.loading() && (p.live || fix == Fix::Retry));
        }
        if let Some(m) = &list.message {
            self.note(m, "dim");
        }
        let (waits, rest): (Vec<_>, Vec<_>) = rules::placed(list.connectors.clone(), &self.order.borrow()).into_iter().partition(Connector::waits);
        if !rest.is_empty() {
            let g = group::plain();
            g.append(&self.rows(app, p, &rest, name));
            self.groups.append(&g);
        }
        if !waits.is_empty() {
            let (g, open) = (group::plain(), self.waits_open.get());
            let l = gtk::Box::builder().spacing(8).build();
            let words = label(&rules::waiting(waits.len()), &[]);
            words.set_hexpand(true);
            l.append(&words);
            let mark = icons::image(if open { "chevron-down" } else { "chevron" });
            mark.add_css_class("chevron");
            l.append(&mark);
            let fold = gtk::Button::builder().child(&l).css_classes(["row"]).build();
            fold.set_widget_name("waits");
            fold.update_state(&[gtk::accessible::State::Expanded(Some(open))]);
            let act = self.act(app, |me, app| {
                me.waits_open.set(!me.waits_open.get());
                me.draw_soon(app);
            });
            fold.connect_clicked(move |_| act());
            g.append(&fold);
            if open {
                g.append(&self.rows(app, p, &waits, name));
            }
            self.groups.append(&g);
        }
        let foot = label(rules::FOOT, &["small", "muted"]);
        foot.set_hexpand(true);
        self.foot.append(&foot);
        let again = pill("Refresh", false);
        again.set_widget_name("refresh");
        again.set_valign(gtk::Align::Center);
        again.set_sensitive(!p.loading());
        let act = self.act(app, |me, app| me.load(app, true, 5));
        again.connect_clicked(move |_| act());
        self.foot.append(&again);
    }

    /// Whose connectors these are; it opens a list of the profiles.
    fn whose(self: &Rc<Self>, app: &Rc<App>, profiles: &[Profile]) -> gtk::Button {
        let at = self.at.borrow().clone();
        let inside = |p: &Profile| {
            let b = gtk::Box::builder().spacing(12).build();
            b.append(&icons::avatar(p, 28));
            b.append(&gtk::Label::builder().label(&p.name).xalign(0.0).hexpand(true).ellipsize(pango::EllipsizeMode::End).build());
            b
        };
        let shown = profiles.iter().find(|p| p.id == at).map(&inside).unwrap_or_default();
        let mark = icons::image("chevron-down");
        mark.add_css_class("chevron");
        shown.append(&mark);
        let b = gtk::Button::builder().child(&shown).css_classes(["row"]).tooltip_text("Choose another profile").build();
        b.set_widget_name("whose");
        let name = profiles.iter().find(|p| p.id == at).map_or("", |p| p.name.as_str());
        b.update_property(&[gtk::accessible::Property::Label(&format!("Profile: {name}"))]);
        let (me, app, profiles) = (Rc::downgrade(self), Rc::downgrade(app), profiles.to_vec());
        b.connect_clicked(move |b| {
            let rows = profiles.iter().map(|p| (inside(p).upcast(), p.id == at)).collect();
            let (me, app, ids) = (me.clone(), app.clone(), profiles.iter().map(|p| p.id.clone()).collect::<Vec<_>>());
            choices(b, rows, move |i| {
                if let (Some(me), Some(app)) = (me.upgrade(), app.upgrade()) {
                    me.pick_profile(&app, &ids[i]);
                }
            });
        });
        b
    }

    /// Looks at another profile's connectors. The profile you chat in stays.
    pub fn pick_profile(self: &Rc<Self>, app: &Rc<App>, id: &str) {
        self.look_at(app, Some(id.to_owned()));
        self.opened(app, &Part::Connectors);
        self.draw_soon(app);
    }

    fn rows(self: &Rc<Self>, app: &Rc<App>, p: &Page, l: &[Connector], profile: &str) -> gtk::ListBox {
        let list = group::rows();
        for c in l {
            let (on, name) = (p.is_on(c), c.title());
            let (state, needs) = c.row(on);
            let words = column(2);
            words.set_hexpand(true);
            words.set_valign(gtk::Align::Center);
            words.append(&label(&name, &[]));
            words.append(&label(&state, &["small", if needs { "warning-text" } else { "dim" }]));
            let b = gtk::Box::builder().spacing(12).build();
            b.append(&words);
            let id = c.id.clone();
            let live = p.live && !p.is_moving(&c.id) && c.may_switch(on);
            b.append(&self.switch_of(app, &c.key(), &format!("Use {name} in {profile}"), on, live, move |me, app, on| me.switch(app, &id, on)));
            let row = group::row(&b);
            row.set_widget_name(&c.key());
            row.update_property(&[gtk::accessible::Property::Label(&format!("{name}. {state}. Opens details."))]);
            list.append(&row);
        }
        let (app, ids) = (Rc::downgrade(app), l.iter().map(|c| c.id.clone()).collect::<Vec<_>>());
        list.connect_row_activated(move |_, row| {
            if let (Some(app), Some(id)) = (app.upgrade(), ids.get(row.index().max(0) as usize)) {
                app.shell.controls.open(&app, Part::Connector(id.clone()));
            }
        });
        list
    }

    fn empty(self: &Rc<Self>, app: &Rc<App>, words: &str, fix: Fix, live: bool) {
        let g = group::plain();
        let part = group::part();
        part.append(&label(words, &[]));
        let b = pill(fix.label(), false);
        b.set_widget_name("fix");
        b.set_halign(gtk::Align::Start);
        b.set_sensitive(live);
        let act = self.act(app, move |me, app| match fix {
            Fix::TurnOn => me.set_used(app, true),
            Fix::Retry => me.load(app, true, 5),
        });
        b.connect_clicked(move |_| act());
        part.append(&b);
        g.append(&part);
        self.groups.append(&g);
    }

    fn draw_one(self: &Rc<Self>, app: &Rc<App>, p: &Page, id: &str, profile: &str) {
        let Some(c) = p.one(id) else {
            if p.loading() {
                self.note("Loading…", "dim");
            } else {
                self.note(p.problem.as_deref().unwrap_or("This connector is no longer on the list."), "warning-text");
            }
            return;
        };
        self.draw_notes(p);
        if let Some(said) = self.said.borrow().as_ref().filter(|_| p.problem.is_none()) {
            self.note(said, if c.state == State::Ready { "good-text" } else { "dim" });
        }
        let (on, busy) = (p.is_on(c), p.is_busy(id));
        let g = group::plain();
        let inside = column(0);
        inside.add_css_class("group-body");
        g.append(&inside);
        let words = format!("Use in {profile}");
        let of = id.to_owned();
        let s = self.switch_of(app, "one", &words, on, p.live && !p.is_moving(id) && c.may_switch(on), move |me, app, on| me.switch(app, &of, on));
        inside.append(&line(&words, c.whose().map(|w| (w, "dim")), Some(s.upcast_ref())));
        if on || c.is_blocked() {
            let (state, needs) = c.line(on);
            let part = group::part();
            part.append(&label(state, &[if needs { "warning-text" } else { "dim" }]));
            if let Some(m) = c.why() {
                part.append(&label(m, &["small", "dim"]));
            }
            if busy {
                part.append(&label("One moment…", &["dim"]));
            } else if p.live && !c.is_blocked() && (c.can_sign_in || c.can_check()) {
                let buttons = super::new_project::buttons();
                if c.can_sign_in {
                    let (b, of) = (pill("Sign in on claude.ai", true), id.to_owned());
                    b.set_widget_name("sign in");
                    let act = self.act(app, move |me, app| me.sign_in(app, &of));
                    b.connect_clicked(move |_| act());
                    buttons.append(&b);
                }
                if c.can_check() {
                    let (b, of) = (pill("Check again", false), id.to_owned());
                    b.set_widget_name("check");
                    let act = self.act(app, move |me, app| {
                        let profile = me.at.borrow().clone();
                        me.check(app, &profile, &of)
                    });
                    b.connect_clicked(move |_| act());
                    buttons.append(&b);
                }
                part.append(&buttons);
            }
            inside.append(&part);
        }
        if app.features().connector_default && c.follows_default == Some(false) && p.live && !p.is_moving(id) {
            let (b, of) = (pill(rules::FOLLOW, false), id.to_owned());
            b.set_widget_name("follow");
            let act = self.act(app, move |me, app| me.follow(app, &of));
            b.connect_clicked(move |_| act());
            inside.append(&line(&p.new_on().map(rules::default_is).unwrap_or_default(), None, Some(b.upcast_ref())));
        }
        self.groups.append(&g);
        // Nothing its tools may do counts while it is blocked.
        if c.is_blocked() {
            return;
        }
        if c.tools.is_none() {
            if p.loading() {
                self.groups.append(&label("Loading…", &["dim"]));
            }
            return;
        }
        let (asks, runs) = c.groups();
        if !asks.is_empty() {
            let g = Group::new("Permissions");
            for t in asks {
                let (words, now) = (c.tool_line(t), if t.always { rules::ALWAYS } else { rules::ASK });
                if t.chooses() && p.live && !busy {
                    let value = gtk::Label::new(Some(now));
                    let b = gtk::Button::builder().child(&group::value_line(&words, "", &value, true)).css_classes(["row"]).build();
                    b.set_widget_name(&format!("tool {}", t.name));
                    b.update_property(&[gtk::accessible::Property::Label(&format!("{words}: {now}"))]);
                    let (me, app, id, tool, always) = (Rc::downgrade(self), Rc::downgrade(app), id.to_owned(), t.name.clone(), t.always);
                    b.connect_clicked(move |b| {
                        let rows = [(rules::ASK, !always), (rules::ALWAYS, always)].map(|(n, on)| (label(n, &[]).upcast(), on)).to_vec();
                        let (me, app, id, tool) = (me.clone(), app.clone(), id.clone(), tool.clone());
                        choices(b, rows, move |i| {
                            if let (Some(me), Some(app)) = (me.upgrade(), app.upgrade()) {
                                me.always(&app, &id, &tool, i == 1);
                            }
                        });
                    });
                    g.body.append(&b);
                } else {
                    let second = t.destructive.then_some((rules::ALWAYS_ASKS, "dim"));
                    let value = label(if t.chooses() { now } else { "" }, &["dim"]);
                    g.body.append(&line(&words, second, Some(value.upcast_ref())));
                }
            }
            let part = group::part();
            part.append(&label(&format!("For {profile} in Hearth only"), &["small", "muted"]));
            g.body.append(&part);
            self.groups.append(&g.root);
        }
        if !runs.is_empty() {
            let g = Group::new("Runs by itself");
            runs.iter().for_each(|t| g.body.append(&line(&c.tool_line(t), None, None)));
            self.groups.append(&g.root);
        }
    }
}

impl App {
    /// The connectors of this profile, from the + of a chat: Back goes to the chat again.
    pub(super) fn show_connectors(self: &Rc<Self>) {
        if !self.features().connectors || self.session.borrow().is_none() {
            return;
        }
        self.end_search();
        self.set_view(View::Controls);
        self.shell.close_drawer();
        let page = &self.shell.controls;
        page.connectors.forget();
        page.open(self, Part::Connectors);
        page.connectors.from_chat.set(true);
        self.show_chats();
    }

    /// The connectors of a profile, from its Claude account in Settings: Back goes there again.
    pub(super) fn connectors_of(self: &Rc<Self>, profile: &str) {
        self.show_connectors();
        let page = &self.shell.controls.connectors;
        page.from_chat.set(false);
        page.from_settings.set(true);
        page.pick_profile(self, profile);
        self.close_settings();
    }

    /// Whether the open chat runs on Claude Code, whose chats alone have connectors.
    pub(super) fn has_connectors(&self) -> bool {
        self.features().connectors && self.shell.pane.on_claude()
    }
}
