//! Auto ship on a project's page: the switch, the question before a yes, and the pause.
//! The words and the rules are in `hearth_core::auto_ship`.

use std::cell::{Cell, RefCell};
use std::rc::{Rc, Weak};

use adw::prelude::*;
use gtk::glib;
use hearth_core::auto_ship::{self, Answer, Ask, ReleaseFiles, Wish};
use hearth_core::projects::Project;

use super::new_project::choice;
use super::projects::{asleep_at_first, clear, label, pill};
use super::App;
use crate::rt;

/// The line about a pause, the question, and whether a call is out.
type Drawn = (Option<String>, Option<Ask>, bool);

pub struct AutoShip {
    pub root: gtk::Box,
    pub switch: gtk::Switch,
    more: gtk::Box,
    /// The project shown, and whether its auto ship is on.
    project: RefCell<String>,
    on: Cell<bool>,
    files: RefCell<Option<ReleaseFiles>>,
    ask: RefCell<Option<Ask>>,
    busy: Cell<bool>,
    /// What `more` was drawn from: news about something else leaves a question alone, with its
    /// focus and its first moment without a press.
    drawn: RefCell<Option<Drawn>>,
    app: RefCell<Weak<App>>,
}

impl AutoShip {
    pub fn new() -> Rc<AutoShip> {
        let switch = gtk::Switch::new();
        let row = choice(&label(auto_ship::TITLE, &[]), &label(auto_ship::NOTE, &["small", "muted"]), &switch);
        row.add_css_class("part");
        let more = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(8).build();
        more.add_css_class("part");
        more.add_css_class("goes-on");
        let root = gtk::Box::builder().orientation(gtk::Orientation::Vertical).visible(false).build();
        root.append(&row);
        root.append(&more);
        switch.update_property(&[gtk::accessible::Property::Label(auto_ship::TITLE), gtk::accessible::Property::Description(auto_ship::NOTE)]);
        let part =
            Rc::new(AutoShip { root, switch, more, project: RefCell::default(), on: Cell::new(false), files: RefCell::default(), ask: RefCell::default(), busy: Cell::new(false), drawn: RefCell::default(), app: RefCell::new(Weak::new()) });
        let me = Rc::downgrade(&part);
        // The switch only says what the person wants. It moves when the server did it.
        part.switch.connect_state_set(move |_, want| {
            let Some(me) = me.upgrade() else { return glib::Propagation::Proceed };
            if want == me.on.get() {
                return glib::Propagation::Proceed;
            }
            let me = me.clone();
            glib::idle_add_local_once(move || me.wanted(want));
            glib::Propagation::Stop
        });
        part
    }

    pub fn bind(&self, app: &Rc<App>) {
        *self.app.borrow_mut() = Rc::downgrade(app);
    }

    fn wanted(self: &Rc<Self>, on: bool) {
        if self.busy.get() || on == self.on.get() {
            return;
        }
        if !on {
            self.ask.replace(None);
            return self.send(Wish::Off);
        }
        let files = self.files.borrow().clone();
        self.ask.replace(files.map(|files| Ask { files, resume: false, changed: false }));
        self.draw(None);
    }

    pub fn show(self: &Rc<Self>, app: &Rc<App>, p: &Project) {
        if *self.project.borrow() != p.id {
            self.project.replace(p.id.clone());
            self.ask.replace(None);
            self.busy.set(false);
            self.drawn.replace(None);
        }
        self.root.set_visible(auto_ship::offered(p, &app.features()));
        self.on.set(p.auto_ship);
        self.files.replace(p.release_files.clone());
        // Answered elsewhere: nothing is left to ask.
        let paused = auto_ship::paused(p);
        self.ask.borrow_mut().take_if(|a| if a.resume { !paused } else { p.auto_ship });
        self.draw(auto_ship::paused_line(p));
    }

    fn draw(self: &Rc<Self>, paused: Option<String>) {
        let busy = self.busy.get();
        if !busy {
            self.switch.set_active(self.on.get());
            self.switch.set_state(self.on.get());
        }
        self.switch.set_sensitive(!busy);
        let now = (paused, self.ask.borrow().clone(), busy);
        if self.drawn.borrow().as_ref() == Some(&now) {
            return;
        }
        clear(&self.more);
        let (paused, ask, _) = &now;
        if let Some(ask) = ask {
            self.more.append(&label(ask.title(), &["strong"]));
            self.more.append(&label(&ask.text(), &["dim"]));
            let row = gtk::Box::builder().spacing(8).build();
            let (yes, no) = (pill(ask.yes(), true), pill("Cancel", false));
            let (me, seen) = (Rc::downgrade(self), ask.files.version.clone());
            yes.connect_clicked(move |_| {
                if let Some(me) = me.upgrade() {
                    me.send(Wish::On(seen.clone()));
                }
            });
            let me = Rc::downgrade(self);
            no.connect_clicked(move |_| {
                if let Some(me) = me.upgrade() {
                    me.ask.replace(None);
                    me.redraw();
                    me.switch.grab_focus();
                }
            });
            row.append(&yes);
            row.append(&no);
            self.more.append(&row);
            if busy {
                row.set_sensitive(false);
            } else {
                asleep_at_first(&yes);
                no.grab_focus();
            }
        } else if let Some(paused) = paused {
            self.more.append(&label(paused, &["accent-text"]));
            let resume = pill("Resume", false);
            resume.set_halign(gtk::Align::Start);
            resume.set_sensitive(!busy);
            // The version on screen, not whatever is newest at the press.
            let (me, seen) = (Rc::downgrade(self), self.files.borrow().as_ref().map(|f| f.version.clone()));
            resume.connect_clicked(move |_| {
                if let (Some(me), Some(seen)) = (me.upgrade(), seen.clone()) {
                    me.send(Wish::On(seen));
                }
            });
            self.more.append(&resume);
        }
        self.more.set_visible(self.more.first_child().is_some());
        self.drawn.replace(Some(now));
    }

    /// Draws the page's project again.
    fn redraw(&self) {
        if let Some(app) = self.app.borrow().upgrade() {
            app.show_chats();
        }
    }

    fn send(self: &Rc<Self>, wish: Wish) {
        let Some(app) = self.app.borrow().upgrade() else { return };
        let Some((api, ..)) = app.place() else { return };
        if self.busy.replace(true) {
            return;
        }
        let id = self.project.borrow().clone();
        app.forget_note(&id);
        app.show_chats();
        let (me, generation) = (self.clone(), app.generation());
        glib::spawn_future_local(async move {
            let (asked, sent) = (id.clone(), wish.clone());
            let done = rt::net(async move { api.set_auto_ship(&asked, &sent).await }).await;
            if app.generation() != generation {
                me.busy.set(false);
                return;
            }
            let here = *me.project.borrow() == id;
            if here {
                me.busy.set(false);
                me.ask.replace(None);
            }
            match done {
                Ok(Answer::Done(p)) => return app.project_news(*p),
                // Nothing was switched. What changed is named, and asked about again.
                Ok(Answer::Changed(files)) if here => {
                    me.ask.replace(Some(Ask { files, resume: me.on.get(), changed: true }));
                }
                Ok(Answer::Changed(_)) => {}
                Err(e) => app.note_project(&id, wish.refused(&e)),
            }
            app.show_chats();
        });
    }
}
