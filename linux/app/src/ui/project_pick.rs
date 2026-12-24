//! "No project" over the message box of an empty new chat: the project the chat is in, and the
//! way to change it. The rules are in `hearth_core::new_chat`.
//!
//! The chat is on the server from the start, so another project is another empty chat, opened in
//! its place with the same box. Until it is there nothing is sent, and the chip names the project
//! of the chat that is open: a message never goes where the chip does not say.

use std::cell::{Cell, RefCell};
use std::rc::Rc;

use adw::prelude::*;
use gtk::{glib, pango};
use hearth_core::api::ChatSummary;
use hearth_core::new_chat::{self, Fresh, Go, NO_PROJECT};

use super::rich::COLUMN;
use super::scale::scaled;
use super::{icons, rt, App, Callback, View};

/// What the chip offers: the project the chat is in, and all it could be in (id and name).
#[derive(Clone, Default, PartialEq)]
struct Shown {
    now: Option<String>,
    name: String,
    choices: Vec<(String, String)>,
}

pub struct ProjectPick {
    pub root: adw::Clamp,
    pub button: gtk::MenuButton,
    name: gtk::Label,
    shown: RefCell<Shown>,
    on_pick: Callback<Option<String>>,
    on_used: Callback<String>,
    /// The chat is changing its project: nothing is sent meanwhile.
    pub moving: Cell<bool>,
    /// The chat the box came from last, and the one it went to.
    pub carried: RefCell<(String, String)>,
}

impl ProjectPick {
    pub fn new() -> Rc<ProjectPick> {
        let name = gtk::Label::builder().ellipsize(pango::EllipsizeMode::End).build();
        let line = gtk::Box::builder().spacing(8).build();
        let icon = icons::image("folder");
        icon.set_pixel_size(16);
        line.append(&icon);
        line.append(&name);
        let button = gtk::MenuButton::builder().child(&line).halign(gtk::Align::Start).tooltip_text("Choose a project").direction(gtk::ArrowType::Up).build();
        button.add_css_class("project-chip");
        let row = gtk::Box::builder().margin_start(20).margin_end(20).margin_top(4).margin_bottom(4).build();
        row.append(&button);
        let root = adw::Clamp::builder().unit(adw::LengthUnit::Px).maximum_size(COLUMN + 40).tightening_threshold(COLUMN + 40).child(&row).visible(false).build();
        let me = Rc::new(ProjectPick { root, button, name, shown: RefCell::default(), on_pick: RefCell::default(), on_used: RefCell::default(), moving: Cell::default(), carried: RefCell::default() });
        let weak = Rc::downgrade(&me);
        // Made anew each time: the projects change.
        me.button.set_create_popup_func(move |b| b.set_popover(weak.upgrade().map(|me| me.list()).as_ref()));
        me
    }

    fn list(self: &Rc<Self>) -> gtk::Popover {
        let list = gtk::ListBox::builder().selection_mode(gtk::SelectionMode::None).build();
        super::group::one_stop(&list);
        list.add_css_class("models");
        let shown = self.shown.borrow().clone();
        let rows: Vec<(Option<String>, String)> = std::iter::once((None, NO_PROJECT.to_owned())).chain(shown.choices.into_iter().map(|(id, name)| (Some(id), name))).collect();
        for (id, name) in &rows {
            let line = gtk::Box::builder().spacing(12).build();
            line.append(&gtk::Label::builder().label(name).xalign(0.0).hexpand(true).ellipsize(pango::EllipsizeMode::End).max_width_chars(32).build());
            let on = *id == shown.now;
            if on {
                let check = icons::image("check");
                check.add_css_class("accent-text");
                line.append(&check);
            }
            let row = gtk::ListBoxRow::builder().child(&line).build();
            row.update_state(&[gtk::accessible::State::Selected(Some(on))]);
            list.append(&row);
        }
        let scroller = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).propagate_natural_height(true).propagate_natural_width(true).max_content_height(320).width_request(220).child(&list).build();
        super::rubber::band(&scroller);
        let pop = gtk::Popover::builder().child(&scaled(&scroller)).has_arrow(false).position(gtk::PositionType::Top).halign(gtk::Align::Start).build();
        pop.add_css_class("picker");
        let (weak, closes) = (Rc::downgrade(self), pop.downgrade());
        list.connect_row_activated(move |_, row| {
            closes.upgrade().iter().for_each(|p| p.popdown());
            if let (Some(me), Some((id, _))) = (weak.upgrade(), rows.get(row.index().max(0) as usize)) {
                me.picked(id.clone());
            }
        });
        pop
    }

    fn picked(&self, to: Option<String>) {
        if let Some(f) = self.on_pick.borrow().as_ref() {
            f(to);
        }
    }

    /// Something was sent in `chat`, or came into it: its project stays.
    pub fn used(&self, chat: &str) {
        if self.root.is_visible() {
            self.root.set_visible(false);
            self.button.popdown();
            if let Some(f) = self.on_used.borrow().as_ref() {
                f(chat.to_owned());
            }
        }
    }

    fn show(&self, what: Option<Shown>) {
        self.root.set_visible(what.is_some());
        let Some(what) = what else { return self.button.popdown() };
        if *self.shown.borrow() == what {
            return;
        }
        self.name.set_label(&what.name);
        self.name.set_css_classes(if what.now.is_some() { &[] } else { &["dim"] });
        self.button.update_property(&[gtk::accessible::Property::Label(&format!("Project: {}", what.name))]);
        self.shown.replace(what);
    }

    /// The names it lists, as in the open menu (dev walk).
    pub fn offered(&self) -> Vec<String> {
        self.shown.borrow().choices.iter().map(|c| c.1.clone()).collect()
    }

    /// What it says, when it is there (dev walk).
    pub fn says(&self) -> Option<String> {
        self.root.is_visible().then(|| self.name.text().to_string())
    }
}

impl App {
    pub(super) fn wire_project_pick(self: &Rc<Self>) {
        let pick = &self.shell.pane.pick;
        let weak = Rc::downgrade(self);
        pick.on_pick.replace(Some(Box::new(move |to| weak.upgrade().into_iter().for_each(|app| app.pick_project(to.clone())))));
        let weak = Rc::downgrade(self);
        pick.on_used.replace(Some(Box::new(move |chat| {
            // It is said while a page is drawn: a moment later nobody holds the session.
            let weak = weak.clone();
            glib::idle_add_local_once(move || {
                let Some(app) = weak.upgrade() else { return };
                let mut session = app.session.borrow_mut();
                if let Some(s) = session.as_mut() {
                    s.fresh.take_if(|f| f.chat.id == chat);
                }
            });
        })));
    }

    /// The chip, for the open chat: only over one that was made here and has nothing in it.
    pub(super) fn draw_pick(&self) {
        let shown = self.session.borrow().as_ref().and_then(|s| {
            let fresh = s.fresh.as_ref().filter(|f| s.features.projects && s.open_id.as_deref() == Some(f.chat.id.as_str()))?;
            let choices: Vec<_> = new_chat::choices(&s.projects.list, fresh.from.as_deref()).into_iter().map(|p| (p.id.clone(), p.name.clone())).collect();
            let now = fresh.project().map(str::to_owned);
            let name = match &now {
                Some(id) => s.projects.by_id(id).map(|p| p.name.clone()).unwrap_or_else(|| "Project".to_owned()),
                None => NO_PROJECT.to_owned(),
            };
            (now.is_some() || !choices.is_empty()).then_some(Shown { now, name, choices })
        });
        self.shell.pane.pick.show(shown);
    }

    /// The project the person is in: its page, or that of the open chat.
    fn came_from(&self) -> Option<String> {
        let session = self.session.borrow();
        let s = session.as_ref()?;
        match &s.view {
            View::Project(id) | View::Agents(id) => Some(id.clone()),
            _ => {
                let open = s.open_id.as_deref()?;
                s.chats.iter().find(|c| c.id == open)?.project_id.clone()
            }
        }
    }

    /// New chat: a plain one, wherever it is asked for.
    pub fn new_chat(self: &Rc<Self>) {
        let from = self.came_from();
        let go = {
            let session = self.session.borrow();
            let Some(s) = session.as_ref().filter(|s| !s.profile.is_empty()) else { return };
            new_chat::plain(s.fresh.as_ref(), s.open_id.as_deref(), super::shell::clock().0)
        };
        if from.is_some() {
            if let Some(f) = self.session.borrow_mut().as_mut().and_then(|s| s.fresh.as_mut()) {
                f.from = from.clone();
            }
        }
        match go {
            Go::Open(id) => self.open_new(&id),
            Go::Leave => {
                let id = self.session.borrow().as_ref().and_then(|s| s.open_id.clone()).unwrap_or_default();
                self.open_new(&id);
                self.pick_project(None);
            }
            Go::Make => self.make_chat(None, from),
        }
    }

    /// New chat on a project's page: in that project.
    pub fn new_project_chat(self: &Rc<Self>, project: &str) {
        let go = self.session.borrow().as_ref().map(|s| new_chat::in_project(s.fresh.as_ref(), project, super::shell::clock().0));
        match go {
            Some(Go::Open(id)) => self.open_new(&id),
            Some(_) => self.make_chat(Some(project.to_owned()), Some(project.to_owned())),
            None => {}
        }
    }

    fn open_new(self: &Rc<Self>, id: &str) {
        self.open_chat(id, true);
        self.draw_pick();
        self.shell.pane.focus();
    }

    fn make_chat(self: &Rc<Self>, project: Option<String>, from: Option<String>) {
        let Some((api, profile)) = self.session.borrow().as_ref().map(|s| (s.api.clone(), s.profile.clone())) else { return };
        // Pressed twice: one chat.
        if self.making_chat.replace(true) {
            return;
        }
        let (app, generation) = (self.clone(), self.generation());
        glib::spawn_future_local(async move {
            let asked = profile.clone();
            let made = rt::net(async move { api.create_chat(&profile, project.as_deref(), None, None).await }).await;
            app.making_chat.set(false);
            if app.generation() != generation {
                return;
            }
            match made {
                Ok(chat) => {
                    // The profile was switched while the chat was being made: it is not shown here.
                    if app.takes(&asked, &chat) {
                        let id = chat.id.clone();
                        app.hold_fresh(Fresh::new(chat, from, super::shell::clock().0));
                        app.open_new(&id);
                    }
                }
                Err(e) => app.shell.pane.show_notice(&e.while_at("Couldn’t start the chat")),
            }
        });
    }

    fn takes(&self, asked: &str, chat: &ChatSummary) -> bool {
        self.session.borrow().as_ref().is_some_and(|s| s.profile == asked && (chat.profile.is_empty() || chat.profile == asked))
    }

    fn hold_fresh(&self, fresh: Fresh) {
        if let Some(s) = self.session.borrow_mut().as_mut() {
            s.list_new(&fresh.chat);
            s.fresh = Some(fresh);
        }
    }

    /// The open new chat goes into another project, or out of one, with what is in its box.
    fn pick_project(self: &Rc<Self>, to: Option<String>) {
        let pane = &self.shell.pane;
        let asked = self.session.borrow().as_ref().and_then(|s| {
            let fresh = s.fresh.as_ref().filter(|f| s.open_id.as_deref() == Some(f.chat.id.as_str()) && f.project() != to.as_deref())?;
            Some((s.api.clone(), s.profile.clone(), fresh.clone()))
        });
        let Some((api, profile, mut old)) = asked else { return };
        if let Some(why) = pane.cannot_move() {
            return pane.show_notice(why);
        }
        if pane.pick.moving.replace(true) {
            return;
        }
        if let Some(view) = pane.current() {
            old.shows_effort(&view.effort);
        }
        let (app, generation) = (self.clone(), self.generation());
        glib::spawn_future_local(async move {
            let (own, picked, api2) = (profile.clone(), old.clone(), api.clone());
            let made = rt::net(async move {
                let (model, effort) = picked.picked();
                api2.create_chat(&own, to.as_deref(), model, effort).await
            })
            .await;
            let pane = &app.shell.pane;
            pane.pick.moving.set(false);
            if app.generation() != generation {
                return;
            }
            let chat = match made {
                Ok(chat) => chat,
                Err(e) => return pane.show_notice(&e.plain()),
            };
            // Meanwhile another chat or page was opened, or something came into this one.
            let still = app.takes(&profile, &chat) && app.session.borrow().as_ref().is_some_and(|s| s.view == View::Chat && s.open_id.as_deref() == Some(old.chat.id.as_str()) && s.fresh.as_ref().is_some_and(|f| f.chat.id == old.chat.id));
            let unused = if still {
                let id = chat.id.clone();
                if let Some(s) = app.session.borrow_mut().as_mut() {
                    s.chats.retain(|c| c.id != old.chat.id);
                }
                app.hold_fresh(old.follow(chat, super::shell::clock().0));
                pane.carry_box_to(&id);
                app.open_new(&id);
                old.chat
            } else {
                chat
            };
            // A plain one is in no list and goes by itself after a day. A project's page would show it.
            if unused.project_id.is_some() {
                rt::net(async move { api.drop_empty_chat(&unused.id).await.ok() }).await;
            }
        });
    }
}

impl super::Session {
    /// A chat that was just made, first after the pinned ones. The server lists it only once
    /// something was said in it.
    pub(super) fn list_new(&mut self, chat: &ChatSummary) {
        if !self.chats.iter().any(|c| c.id == chat.id) {
            let at = self.chats.iter().take_while(|c| c.pinned).count();
            self.chats.insert(at, chat.clone());
        }
    }

    /// The list was read again: the new chat stays in it.
    pub(super) fn keep_fresh(&mut self) {
        if let Some(f) = self.fresh.as_ref().filter(|f| f.chat.profile.is_empty() || f.chat.profile == self.profile).map(|f| f.chat.clone()) {
            self.list_new(&f);
        }
    }
}
