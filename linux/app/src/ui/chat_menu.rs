//! What can be done with a chat: Pin, Rename and Delete, from its row in the side list (right
//! click, "More", or the Menu key) and from its name over the page. Delete asks in the same place
//! first, and Undo stands at the bottom of the window afterwards.

use std::rc::Rc;

use adw::prelude::*;
use gtk::{gdk, glib, pango};
use hearth_core::api::{order_chats, ChatSummary};
use hearth_core::delete_chat::{new_name, Deleted, Next, ASK, HOLD, KEPT};

use super::files::menu_row;
use super::projects::{asleep_at_first, clear, label, pill};
use super::scale::scaled;
use super::{rt, App, View};

/// "Chat deleted", with Undo, or what went wrong.
pub struct UndoBar {
    pub root: gtk::Box,
    pub text: gtk::Label,
    pub undo: gtk::Button,
}

impl UndoBar {
    pub fn new() -> UndoBar {
        let text = gtk::Label::builder().xalign(0.0).hexpand(true).ellipsize(pango::EllipsizeMode::End).build();
        let undo = gtk::Button::builder().label("Undo").tooltip_text("Ctrl+Z").css_classes(["stop"]).build();
        // Over the message box, which stays free.
        let root = gtk::Box::builder().spacing(8).width_request(260).halign(gtk::Align::Center).valign(gtk::Align::End).margin_bottom(168).visible(false).build();
        root.add_css_class("undo-bar");
        root.append(&text);
        root.append(&undo);
        UndoBar { root, text, undo }
    }
}

fn column() -> gtk::Box {
    gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(10).margin_top(10).margin_bottom(10).margin_start(10).margin_end(10).build()
}

pub(super) fn buttons(main: &gtk::Button, other: &gtk::Button) -> gtk::Box {
    let line = gtk::Box::builder().spacing(8).homogeneous(true).build();
    line.append(other);
    line.append(main);
    line
}

/// What a row of the menu does.
type Press = Box<dyn Fn(&Rc<App>)>;

/// Fills `at` with the menu of `chat`. `close` closes what it is in. `open`: it is the menu of the
/// chat on the page, whose words can be searched.
fn fill(app: &Rc<App>, at: &gtk::Box, chat: &ChatSummary, close: &Rc<dyn Fn()>, open: bool) {
    clear(at);
    let inside = gtk::Box::builder().orientation(gtk::Orientation::Vertical).build();
    let on = |b: &gtk::Button, f: Press| {
        let weak = Rc::downgrade(app);
        b.connect_clicked(move |_| weak.upgrade().iter().for_each(&f));
    };
    let pin = menu_row(if chat.pinned { "Unpin" } else { "Pin" }, Some("pin"));
    let (c, done) = (chat.clone(), close.clone());
    on(
        &pin,
        Box::new(move |app| {
            done();
            app.pin_chat(&c.id, !c.pinned);
        }),
    );
    let rename = menu_row("Rename", Some("edit"));
    let (c, done, here) = (chat.clone(), close.clone(), at.downgrade());
    on(&rename, Box::new(move |app| here.upgrade().iter().for_each(|at| ask_name(app, at, &c, &done))));
    let delete = menu_row("Delete", Some("trash"));
    let (c, done, here) = (chat.clone(), close.clone(), at.downgrade());
    on(&delete, Box::new(move |app| here.upgrade().iter().for_each(|at| ask_delete(app, at, &c, &done))));
    if open {
        let find = menu_row("Find in chat", Some("search"));
        find.set_tooltip_text(Some("Ctrl+F"));
        let done = close.clone();
        on(
            &find,
            Box::new(move |app| {
                done();
                // The menu gives the keyboard back when it is gone.
                let pane = app.shell.pane.clone();
                glib::idle_add_local_once(move || pane.find.begin(&pane));
            }),
        );
        inside.append(&find);
    }
    [&pin, &rename, &delete].into_iter().for_each(|b| inside.append(b));
    at.append(&inside);
    pin.grab_focus();
}

fn ask_name(app: &Rc<App>, at: &gtk::Box, chat: &ChatSummary, close: &Rc<dyn Fn()>) {
    clear(at);
    let inside = column();
    let name = gtk::Entry::builder().text(&chat.title).max_length(80).width_request(240).build();
    name.add_css_class("field");
    name.update_property(&[gtk::accessible::Property::Label("Name")]);
    let (save, cancel) = (pill("Save", false), pill("Cancel", false));
    save.set_sensitive(false);
    let (button, was) = (save.clone(), chat.title.clone());
    name.connect_changed(move |e| button.set_sensitive(new_name(&e.text(), &was).is_some()));
    let (weak, id, was, done, entry) = (Rc::downgrade(app), chat.id.clone(), chat.title.clone(), close.clone(), name.downgrade());
    let go = Rc::new(move || {
        let (Some(app), Some(entry)) = (weak.upgrade(), entry.upgrade()) else { return };
        if let Some(new) = new_name(&entry.text(), &was) {
            done();
            app.rename_chat(&id, new);
        }
    });
    let enter = go.clone();
    name.connect_activate(move |_| enter());
    save.connect_clicked(move |_| go());
    let done = close.clone();
    cancel.connect_clicked(move |_| done());
    inside.append(&name);
    inside.append(&buttons(&save, &cancel));
    at.append(&inside);
    name.grab_focus();
}

fn ask_delete(app: &Rc<App>, at: &gtk::Box, chat: &ChatSummary, close: &Rc<dyn Fn()>) {
    clear(at);
    let inside = column();
    inside.append(&label(ASK, &["strong"]));
    let name = gtk::Label::builder().label(chat.display_title()).xalign(0.0).ellipsize(pango::EllipsizeMode::End).max_width_chars(30).build();
    inside.append(&name);
    inside.append(&label(KEPT, &["small", "dim"]));
    let (yes, no) = (pill("Delete", false), pill("Cancel", false));
    yes.add_css_class("deletes");
    // A double click on "Delete" in the menu does not land on this one.
    asleep_at_first(&yes);
    let (weak, id, done) = (Rc::downgrade(app), chat.id.clone(), close.clone());
    yes.connect_clicked(move |_| {
        done();
        weak.upgrade().iter().for_each(|app| app.delete_chat(&id));
    });
    let done = close.clone();
    no.connect_clicked(move |_| done());
    inside.append(&buttons(&yes, &no));
    at.append(&inside);
    no.grab_focus();
}

impl App {
    /// The chat as the lists know it, when there is something to do with it: not one that is
    /// still empty.
    fn known_chat(&self, id: &str) -> Option<ChatSummary> {
        let session = self.session.borrow();
        let s = session.as_ref()?;
        if s.fresh.as_ref().is_some_and(|f| f.chat.id == id) {
            return None;
        }
        s.chats.iter().chain(&s.page_chats).find(|c| c.id == id).cloned()
    }

    /// The menu of a chat, or nothing for one that has none.
    pub fn chat_menu(self: &Rc<Self>, id: &str, open: bool) -> Option<gtk::Popover> {
        let chat = self.known_chat(id)?;
        let at = gtk::Box::builder().orientation(gtk::Orientation::Vertical).width_request(180).build();
        let pop = gtk::Popover::builder().child(&scaled(&at)).has_arrow(false).build();
        pop.add_css_class("picker");
        let weak = pop.downgrade();
        let close: Rc<dyn Fn()> = Rc::new(move || weak.upgrade().iter().for_each(|p| p.popdown()));
        fill(self, &at, &chat, &close, open);
        Some(pop)
    }

    pub(super) fn wire_chat_menu(self: &Rc<Self>) {
        let weak = Rc::downgrade(self);
        self.shell.pane.title_button.set_create_popup_func(move |b| {
            let pop = weak.upgrade().and_then(|app| {
                let id = app.session.borrow().as_ref().and_then(|s| s.open_id.clone())?;
                app.chat_menu(&id, true)
            });
            b.set_popover(pop.as_ref());
        });
        let weak = Rc::downgrade(self);
        self.chat_gone.undo.connect_clicked(move |_| {
            weak.upgrade().iter().for_each(|app| _ = app.undo_chat_delete());
        });
    }

    /// Opens the menu of the chat in row `index` of the side list, at `x`, `y` in the list.
    pub(super) fn row_menu(self: &Rc<Self>, id: &str, x: f64, y: f64) -> Option<gtk::Popover> {
        let (list, body) = (self.shell.list_widget(), &self.shell.side_body);
        let pop = self.chat_menu(id, false)?;
        let at = list.compute_point(body, &gtk::graphene::Point::new(x as f32, y as f32))?;
        // Not on the row: the list is drawn anew whenever something happens.
        pop.set_parent(body);
        pop.set_halign(gtk::Align::Start);
        pop.set_pointing_to(Some(&gdk::Rectangle::new(at.x() as i32, at.y() as i32, 1, 1)));
        pop.connect_closed(|p| {
            let p = p.clone();
            glib::idle_add_local_once(move || p.unparent());
        });
        pop.popup();
        Some(pop)
    }

    /// Changes a chat in the lists here.
    fn with_known(&self, id: &str, f: impl Fn(&mut ChatSummary)) {
        if let Some(s) = self.session.borrow_mut().as_mut() {
            s.chats.iter_mut().chain(s.page_chats.iter_mut()).filter(|c| c.id == id).for_each(f);
            order_chats(&mut s.chats);
        }
    }

    fn change_chat(self: &Rc<Self>, id: &str, what: &'static str, body: serde_json::Value, new: impl Fn(&mut ChatSummary), old: impl Fn(&mut ChatSummary) + 'static) {
        let Some(api) = self.session.borrow().as_ref().map(|s| s.api.clone()) else { return };
        self.with_known(id, new);
        self.show_chats();
        let (app, generation, id) = (self.clone(), self.generation(), id.to_owned());
        glib::spawn_future_local(async move {
            let chat = id.clone();
            let done = rt::net(async move { api.change_chat(&chat, body).await }).await;
            if let (Err(e), true) = (done, app.generation() == generation) {
                app.with_known(&id, old);
                app.show_chats();
                app.say_at_bottom(&e.while_at(what), false);
            }
        });
    }

    pub fn pin_chat(self: &Rc<Self>, id: &str, pinned: bool) {
        self.change_chat(id, if pinned { "Couldn’t pin it" } else { "Couldn’t unpin it" }, serde_json::json!({ "pinned": pinned }), move |c| c.pinned = pinned, move |c| c.pinned = !pinned);
    }

    pub fn rename_chat(self: &Rc<Self>, id: &str, name: String) {
        let Some(was) = self.known_chat(id).map(|c| c.title) else { return };
        let new = name.clone();
        self.change_chat(id, "Couldn’t rename", serde_json::json!({ "title": name }), move |c| c.title = new.clone(), move |c| c.title = was.clone());
    }

    /// Deletes a chat: only from the second step of its menu.
    pub(super) fn delete_chat(self: &Rc<Self>, id: &str) {
        let Some(chat) = self.known_chat(id) else { return };
        let (api, open, nr) = {
            let mut session = self.session.borrow_mut();
            let Some(s) = session.as_mut() else { return };
            let open = s.open_id.as_deref() == Some(id);
            let nr = s.left.delete(id);
            s.deleted = Some(Deleted::new(chat.clone(), nr, [&mut s.chats, &mut s.page_chats]));
            s.left_to = None;
            (s.api.clone(), open, nr)
        };
        if open {
            self.leave_deleted(&chat);
            if let Some(s) = self.session.borrow_mut().as_mut() {
                s.left_to = Some((s.view.clone(), s.open_id.clone()));
            }
        }
        self.show_chats();
        self.say_at_bottom("Chat deleted", true);
        let (app, generation, id) = (self.clone(), self.generation(), id.to_owned());
        glib::spawn_future_local(async move {
            let asked = id.clone();
            let done = rt::net(async move { api.delete_chat(&asked).await }).await;
            if app.generation() != generation {
                return;
            }
            if let Some(s) = app.session.borrow_mut().as_mut().filter(|s| s.deleted.as_ref().is_none_or(|d| d.nr == nr || d.chat.id != id)) {
                match &done {
                    Ok(_) => s.left.deleted(&id),
                    Err(_) => s.left.back(&id),
                }
            }
            app.after_delete(chat, nr, |d| d.answer(done.is_ok()), done.as_ref().err().map(|e| e.while_at("Couldn’t delete")));
        });
    }

    /// The open chat is gone: its project's page, or the newest chat, or a new one.
    fn leave_deleted(self: &Rc<Self>, chat: &ChatSummary) {
        let (view_is_chat, project, next) = {
            let mut session = self.session.borrow_mut();
            let Some(s) = session.as_mut() else { return };
            s.open_id = None;
            s.open_session = None;
            let project = chat.project_id.clone().filter(|p| s.features.projects && s.projects.by_id(p).is_some());
            let next = s.chats.iter().filter(|c| c.project_id.is_none() || !s.features.projects).max_by_key(|c| c.updated_at).map(|c| c.id.clone());
            (s.view == View::Chat, project, next)
        };
        self.shell.pane.set_chat(None, "", "");
        match (project, next) {
            _ if !view_is_chat => {}
            (Some(p), _) => self.open_project(&p),
            (None, Some(id)) => self.open_chat(&id, true),
            (None, None) => self.new_chat(),
        }
    }

    /// Undo, by the button or Ctrl+Z. False when there is nothing to undo.
    pub fn undo_chat_delete(self: &Rc<Self>) -> bool {
        if !self.chat_gone.root.is_visible() || !self.chat_gone.undo.is_visible() {
            return false;
        }
        if self.unkeep() {
            return true;
        }
        if let Some(rev) = self.layout_undo.take() {
            self.chat_gone.root.set_visible(false);
            self.layout_back(rev);
            return true;
        }
        let Some((chat, nr)) = self.session.borrow().as_ref().and_then(|s| s.deleted.as_ref().map(|d| (d.chat.clone(), d.nr))) else { return false };
        self.chat_gone.root.set_visible(false);
        self.after_delete(chat, nr, Deleted::undo, None);
        true
    }

    /// One step of a delete, and what follows from it. `chat` is the one it is about: another one
    /// may have been deleted since, or the same one again.
    fn after_delete(self: &Rc<Self>, chat: ChatSummary, nr: u64, step: impl FnOnce(&mut Deleted) -> Next, problem: Option<String>) {
        let next = {
            let mut session = self.session.borrow_mut();
            let Some(s) = session.as_mut() else { return };
            match s.deleted.as_mut().filter(|d| d.nr == nr) {
                Some(d) => {
                    let next = step(d);
                    if next != Next::Nothing && chat.profile == s.profile {
                        d.put_back(&mut s.chats);
                    }
                    next
                }
                None if problem.is_some() => Next::Back,
                None => Next::Nothing,
            }
        };
        match next {
            Next::Nothing => return,
            Next::Back => {
                self.say_at_bottom(&format!("The chat is not deleted. {}", problem.unwrap_or_default()), false);
                self.show_chats();
                self.request_refresh(self.generation());
                return;
            }
            Next::Restore => {}
        }
        let Some(api) = self.session.borrow().as_ref().map(|s| s.api.clone()) else { return };
        let (app, generation) = (self.clone(), self.generation());
        self.show_chats();
        glib::spawn_future_local(async move {
            let id = chat.id.clone();
            let done = rt::net(async move { api.restore_chat(&id).await }).await;
            if app.generation() != generation {
                return;
            }
            match done {
                // Only now: a deleted chat cannot be opened.
                Ok(()) => {
                    let open = {
                        let mut session = app.session.borrow_mut();
                        let Some(s) = session.as_mut() else { return };
                        let last = s.deleted.as_ref().is_some_and(|d| d.nr == nr);
                        // The same chat was deleted again meanwhile: it stays away.
                        if last || s.deleted.as_ref().is_none_or(|d| d.chat.id != chat.id) {
                            s.left.back(&chat.id);
                        }
                        last && chat.profile == s.profile && s.still_left()
                    };
                    if open {
                        app.open_chat(&chat.id, true);
                    }
                    app.request_refresh(generation);
                }
                Err(e) => {
                    app.say_at_bottom(&format!("The chat could not be brought back. {}", e.plain()), false);
                    app.request_refresh(generation);
                }
            }
        });
    }

    /// Takes the line at the bottom away early, unless something can still be undone there.
    pub(super) fn hush(&self) {
        let bar = &self.chat_gone;
        if !bar.undo.is_visible() {
            bar.root.set_visible(false);
        }
    }

    /// A line at the bottom of the window for a moment.
    pub(super) fn say_at_bottom(self: &Rc<Self>, text: &str, undo: bool) {
        let bar = &self.chat_gone;
        self.layout_undo.set(None);
        self.drop_kept_undo();
        bar.text.set_label(text);
        bar.undo.set_visible(undo);
        bar.root.set_visible(true);
        let serial = self.chat_gone_serial.get() + 1;
        self.chat_gone_serial.set(serial);
        let weak = Rc::downgrade(self);
        glib::timeout_add_local_once(HOLD, move || {
            if let Some(app) = weak.upgrade().filter(|a| a.chat_gone_serial.get() == serial) {
                app.chat_gone.root.set_visible(false);
            }
        });
    }
}

impl super::Session {
    /// The person is still on what took the place of the open chat that was deleted.
    fn still_left(&self) -> bool {
        let fresh = || self.open_id.is_none() || self.open_id == self.fresh.as_ref().map(|f| f.chat.id.clone());
        self.left_to.as_ref().is_some_and(|(view, id)| *view == self.view && if id.is_some() || *view != View::Chat { *id == self.open_id } else { fresh() })
    }
}
