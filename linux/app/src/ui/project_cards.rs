//! The assistant's cards on a project's page (docs/backend/PROTOCOL.md, "Cards on a project's page"):
//! reading them, following their changes, and the way back. They are drawn as Home draws its own.
//! An archived project has no page here, so its cards are only at rest in the list of live cards.

use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use std::rc::Rc;

use adw::prelude::*;
use gtk::{gio, glib};
use hearth_core::api::ApiError;
use hearth_core::json::JsonExt;
use hearth_core::layout::{Page, Section, ASK_FOR_CARD, FAILED, OFFLINE, PAGE_AS_BEFORE, PAGE_GONE};
use hearth_core::projects::Project;
use serde_json::Value;

use super::home::Piece;
use super::{rt, shell, App, View};

/// What the app knows of the projects' pages.
#[derive(Default)]
pub struct Pages {
    /// By project. One that nobody opened is not here, and its changes are no news.
    known: RefCell<HashMap<String, Page>>,
    /// Counts what the server said by itself: an answer asked for before is old.
    turns: RefCell<HashMap<String, u64>>,
    /// The project whose page is on screen and was read for that.
    open: RefCell<Option<String>>,
    online: Cell<bool>,
    ticks: Cell<bool>,
}

impl Pages {
    fn turn(&self, project: &str) -> u64 {
        self.turns.borrow().get(project).copied().unwrap_or(0)
    }
}

impl App {
    fn project_of(&self, id: &str) -> Option<Project> {
        self.session.borrow().as_ref().and_then(|s| s.projects.by_id(id).cloned())
    }

    /// The project whose page is on screen.
    pub(super) fn page_shown(&self) -> Option<Project> {
        if !self.shell.project_page.root.is_mapped() {
            return None;
        }
        let id = match self.session.borrow().as_ref().map(|s| s.view.clone()) {
            Some(View::Project(id)) => id,
            _ => return None,
        };
        self.project_of(&id)
    }

    pub(super) fn page_cards(&self, project: &str) -> Vec<Section> {
        self.pages.known.borrow().get(project).map(|p| p.cards.clone()).unwrap_or_default()
    }

    /// The pages whose newest change can be taken back: an archived project's cannot.
    pub(super) fn pages_in_use(&self) -> Vec<(String, i64)> {
        let known = self.pages.known.borrow();
        let mut all: Vec<_> = known.iter().filter(|(id, _)| self.project_of(id).is_some()).map(|(id, p)| (id.clone(), p.rev)).collect();
        all.sort();
        all
    }

    /// The revision of a project's page, if it was read.
    pub(super) fn page_rev(&self, project: &str) -> Option<i64> {
        self.pages.known.borrow().get(project).map(|p| p.rev)
    }

    pub(super) fn forget_pages(&self) {
        self.pages.known.borrow_mut().clear();
        self.pages.open.take();
    }

    /// The cards of `p` on its page.
    pub(super) fn draw_page_of(self: &Rc<Self>, p: &Project) {
        let page = &self.shell.project_page;
        if !self.features().project_cards {
            return page.show_cards(self, Vec::new());
        }
        if page.root.is_mapped() && self.pages.open.borrow().as_ref() != Some(&p.id) {
            self.pages.open.replace(Some(p.id.clone()));
            self.read_page(&p.id);
        }
        let pieces = match self.pages.known.borrow().get(&p.id) {
            Some(known) if known.cards.is_empty() => p.can_new_chat().then_some(Piece::Hint(ASK_FOR_CARD)).into_iter().collect(),
            Some(known) => known.cards.iter().filter_map(|c| self.card_piece(c, shell::clock().0)).collect(),
            None => Vec::new(),
        };
        page.show_cards(self, pieces);
        self.look();
        self.tick_page();
    }

    /// The cards of the page on screen again, if one is.
    pub(super) fn draw_page(self: &Rc<Self>) {
        self.page_shown().iter().for_each(|p| self.draw_page_of(p));
    }

    /// The ages go on, and the server hears that somebody still looks.
    fn tick_page(self: &Rc<Self>) {
        if self.pages.ticks.replace(true) {
            return;
        }
        let weak = Rc::downgrade(self);
        glib::timeout_add_seconds_local_once(30, move || {
            weak.upgrade().iter().for_each(|app| {
                app.pages.ticks.set(false);
                app.draw_page();
            });
        });
    }

    fn pages_moved(self: &Rc<Self>) {
        self.draw_page();
        self.say_in_use();
    }

    /// `page.changed` of the server.
    pub(super) fn page_pushed(self: &Rc<Self>, frame: &Value) {
        let Some(id) = frame.str_at("projectId") else { return };
        *self.pages.turns.borrow_mut().entry(id.to_owned()).or_default() += 1;
        let known = self.pages.known.borrow_mut().get_mut(id).map(|p| *p = Page::from_json(frame)).is_some();
        if known {
            self.pages_moved();
        }
        self.lives_changed();
    }

    /// Reads the page. What could not be read stays as it was.
    pub(super) fn read_page(self: &Rc<Self>, project: &str) {
        let Some((api, ..)) = self.place().filter(|_| self.features().project_cards) else { return };
        let (app, generation, id) = (self.clone(), self.generation(), project.to_owned());
        glib::spawn_future_local(async move {
            for _ in 0..3 {
                let turn = app.pages.turn(&id);
                let (api, of) = (api.clone(), id.clone());
                let got = rt::net(async move { api.page(&of).await }).await;
                if app.generation() != generation {
                    return;
                }
                if app.pages.turn(&id) != turn {
                    continue;
                }
                match got {
                    Ok(page) => app.pages.known.borrow_mut().insert(id.clone(), page),
                    // The project is gone, or the server has no such cards any more.
                    Err(ApiError::Server { status: 404, .. }) => app.pages.known.borrow_mut().remove(&id),
                    Err(_) => return,
                };
                return app.pages_moved();
            }
        });
    }

    /// The connection came or went. What changed without it is read: the page on screen, and those
    /// that the chat on screen changed. The others are read when they are opened.
    pub(super) fn pages_link(self: &Rc<Self>) {
        let online = self.online();
        if self.pages.online.replace(online) != online && online {
            let mut again = self.shell.pane.changed_pages();
            again.extend(self.page_shown().map(|p| p.id));
            again.sort();
            again.dedup();
            self.pages.known.borrow_mut().retain(|id, _| again.contains(id));
            again.iter().for_each(|id| self.read_page(id));
        }
        self.draw_page();
    }

    /// The page as it was in `rev` (0 is the one without cards).
    pub(super) fn page_back(self: &Rc<Self>, project: String, rev: i64) {
        let Some((api, ..)) = self.place() else { return };
        let (app, generation) = (self.clone(), self.generation());
        glib::spawn_future_local(async move {
            let turn = app.pages.turn(&project);
            let of = project.clone();
            let done = rt::net(async move { api.restore_page(&of, rev).await }).await;
            if app.generation() != generation {
                return;
            }
            let words = match done {
                Ok(page) => {
                    if app.pages.turn(&project) == turn {
                        app.pages.known.borrow_mut().insert(project, page);
                        app.pages_moved();
                    }
                    PAGE_AS_BEFORE.to_owned()
                }
                Err(ApiError::Server { status: 409, message, .. }) if message.ends_with("is archived.") => message.trim_end_matches('.').to_owned(),
                Err(ApiError::Server { status: 409, .. }) => PAGE_GONE.to_owned(),
                Err(ApiError::Server { .. }) => FAILED.to_owned(),
                Err(_) => OFFLINE.to_owned(),
            };
            app.say_at_bottom(&words, false);
        });
    }

    pub(super) fn wire_pages(self: &Rc<Self>) {
        let undo = gio::SimpleAction::new("page-undo", Some(&<(String, i64, i64)>::static_variant_type()));
        let weak = Rc::downgrade(self);
        undo.connect_activate(move |_, at| {
            let (Some(app), Some((project, rev, previous))) = (weak.upgrade(), at.and_then(|v| v.get::<(String, i64, i64)>())) else { return };
            // Another page since: this one is not the one to take back.
            if app.pages_in_use().contains(&(project.clone(), rev)) {
                app.page_back(project, previous);
            }
        });
        self.window.add_action(&undo);
        let weak = Rc::downgrade(self);
        self.shell.pane.connect_page_change(move |project| {
            let weak = weak.clone();
            glib::idle_add_local_once(move || weak.upgrade().iter().filter(|app| !app.pages.known.borrow().contains_key(&project)).for_each(|app| app.read_page(&project)));
        });
        let root = &self.shell.project_page.root;
        let weak = Rc::downgrade(self);
        root.connect_map(move |_| {
            let weak = weak.clone();
            glib::idle_add_local_once(move || weak.upgrade().iter().for_each(|app| app.draw_page()));
        });
        let weak = Rc::downgrade(self);
        // Opened again, it is read again.
        root.connect_unmap(move |_| weak.upgrade().iter().for_each(|app| drop(app.pages.open.take())));
    }
}
