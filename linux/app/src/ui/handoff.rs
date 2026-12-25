//! The top of a chat that changed engine: the parts it left, folded, and what the next model was
//! given. The parts can be read, nothing in them acts.

use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use std::rc::Rc;

use gtk::glib;
use gtk::prelude::*;
use hearth_core::api::ApiError;
use hearth_core::hub::Hub;
use hearth_core::parts::{Handoff, Parts, BUSY, WAITS};
use hearth_core::transcript::{Block, ItemRef, Transcript};

use super::icons;
use super::projects::{clear, label};
use super::{blocks, group, shell, App};
use crate::rt;

/// So many blocks of an earlier part are built at once.
const BATCH: usize = 80;

type Shown = (Vec<(String, String)>, Option<Handoff>);

pub struct PartsView {
    pub root: gtk::Box,
    folds: gtk::Box,
    card: gtk::Box,
    /// What is known, by chat.
    known: RefCell<HashMap<String, Parts>>,
    /// What stands there now: the sessions with their names, and the handoff.
    shown: RefCell<Shown>,
    /// The person has written in the part the chat runs in now.
    said: Cell<bool>,
    /// The handoff that is open to read after it went.
    open: RefCell<String>,
    /// The chat has more than the part it runs in.
    any: Cell<bool>,
    /// Where an earlier part is read.
    hub: RefCell<Option<Hub>>,
}

fn column(spacing: i32) -> gtk::Box {
    gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(spacing).build()
}

/// A quiet line that opens what it names. The arrow says whether it is open.
fn fold(name: &str) -> (gtk::Button, gtk::Image) {
    let line = gtk::Box::builder().spacing(12).build();
    let words = label(name, &["small", "muted"]);
    words.set_hexpand(true);
    let does = icons::image("chevron");
    does.add_css_class("chevron");
    line.append(&words);
    line.append(&does);
    (gtk::Button::builder().child(&line).css_classes(["row", "fold"]).build(), does)
}

fn arrow(open: bool) -> &'static str {
    if open {
        "chevron-down"
    } else {
        "chevron"
    }
}

impl PartsView {
    pub fn new() -> PartsView {
        let (root, folds, card) = (column(14), column(4), column(8));
        root.append(&folds);
        root.append(&card);
        root.set_visible(false);
        PartsView { root, folds, card, known: RefCell::default(), shown: RefCell::default(), said: Cell::default(), open: RefCell::default(), any: Cell::default(), hub: RefCell::default() }
    }

    /// Whether this chat goes on from an earlier part.
    pub fn any(&self) -> bool {
        self.any.get()
    }

    /// The sessions of the earlier parts, oldest first; `None` while they are not known.
    pub fn earlier(&self, chat: &str) -> Option<Vec<String>> {
        let known = !self.any.get() || self.known.borrow().contains_key(chat);
        known.then(|| self.shown.borrow().0.iter().map(|(session, _)| session.clone()).collect())
    }

    /// What was said in one of them; `None` when it cannot be read.
    pub async fn read(&self, session: &str) -> Option<Vec<ItemRef>> {
        let (hub, session) = (self.hub.borrow().clone()?, session.to_owned());
        rt::net(async move { hub.read(&session).await }).await.map(|entries| Transcript::from_entries(entries).shared_items())
    }

    /// The row `key` of an earlier part, when it is built.
    pub fn row(&self, session: &str, key: &str) -> Option<gtk::Widget> {
        let inside = self.inside(session).filter(|w| w.is_visible())?;
        let mut page = inside.first_child();
        while let Some(p) = page {
            let mut row = p.first_child();
            while let Some(r) = row {
                if r.widget_name() == key {
                    return Some(r);
                }
                row = r.next_sibling();
            }
            page = p.next_sibling();
        }
        None
    }

    /// The box with what was said in an earlier part.
    fn inside(&self, session: &str) -> Option<gtk::Widget> {
        let at = self.shown.borrow().0.iter().position(|(s, _)| s == session)?;
        self.folds.observe_children().item(at as u32).and_downcast::<gtk::Widget>()?.last_child()
    }

    /// One step towards a row that is not built: opens its part, then what came before in it.
    /// False when there is nothing more to open.
    pub fn show_more(&self, session: &str) -> bool {
        let Some(inside) = self.inside(session) else { return false };
        let head = || inside.prev_sibling().and_downcast::<gtk::Button>();
        match inside.first_child() {
            _ if !inside.is_visible() => head().iter().for_each(|b| b.emit_clicked()),
            Some(w) if w.has_css_class("waiting") => {}
            Some(w) => match w.downcast_ref::<gtk::Button>() {
                Some(more) => more.emit_clicked(),
                None => return false,
            },
            None => {}
        }
        true
    }

    pub fn clear(&self) {
        self.any.set(false);
        self.said.set(false);
        self.shown.take();
        self.root.set_visible(false);
        clear(&self.folds);
        clear(&self.card);
    }

    /// The conversation as it is now: the summary goes with the person's first message.
    pub fn heard(&self, items: &[ItemRef]) {
        if self.any.get() && !self.said.get() && items.iter().any(|i| matches!(i.block, Block::User { .. })) {
            self.said.set(true);
            self.draw_card();
        }
    }

    fn draw_card(&self) {
        clear(&self.card);
        let shown = self.shown.borrow();
        self.card.set_visible(shown.1.is_some());
        let Some(h) = &shown.1 else { return };
        let words = h.card(self.said.get(), &shell::short_time(h.at));
        self.card.append(&label(&words.line, &["note"]));
        let page = column(6);
        page.add_css_class("setting");
        page.append(&label(&words.title, &["group-title"]));
        page.append(&label(&words.first, &[]));
        for (sign, class, list) in [("✓", "good-text", &h.carried), ("–", "muted", &h.not_carried)] {
            for item in list {
                let line = gtk::Box::builder().spacing(8).build();
                let mark = label(sign, &[class]);
                mark.set_valign(gtk::Align::Start);
                mark.set_width_chars(2);
                line.append(&mark);
                let words = label(item, if class == "muted" { &["dim"] } else { &[] });
                words.set_hexpand(true);
                line.append(&words);
                page.append(&line);
            }
        }
        let card = group::plain();
        card.append(&page);
        if words.waits {
            page.append(&label(WAITS, &["small", "muted"]));
        } else {
            let (button, does) = fold(&words.folded);
            let open = *self.open.borrow() == h.id;
            card.set_visible(open);
            icons::set(&does, arrow(open));
            let (card, id) = (card.downgrade(), h.id.clone());
            button.connect_clicked(move |b| {
                let Some(card) = card.upgrade() else { return };
                let open = !card.is_visible();
                let _ = b.activate_action("win.handoff-open", Some(&(if open { id.as_str() } else { "" }).to_variant()));
                card.set_visible(open);
                icons::set(&does, arrow(open));
            });
            self.card.append(&button);
        }
        self.card.append(&card);
    }
}

/// The blocks of an earlier part, the newest first ones built; a button brings those before.
fn read_only(app: &Rc<App>, inside: &gtk::Box, items: Rc<Vec<ItemRef>>, end: usize) {
    let from = end.saturating_sub(BATCH);
    inside.prepend(&blocks::still(&app.shell.pane.rich.still(), &items[from..end]));
    if from == 0 {
        return;
    }
    let more = gtk::Button::builder().label("Show earlier").halign(gtk::Align::Center).css_classes(["chip"]).build();
    let (weak, below) = (Rc::downgrade(app), inside.downgrade());
    more.connect_clicked(move |b| {
        let (Some(app), Some(inside)) = (weak.upgrade(), below.upgrade()) else { return };
        app.shell.pane.hold_place();
        inside.remove(b);
        read_only(&app, &inside, items.clone(), from);
    });
    inside.prepend(&more);
}

/// Why the model could not be changed.
pub fn refused(e: &ApiError) -> String {
    match e {
        ApiError::Unreachable => "Couldn’t switch: no connection. The chat is as it was.".to_owned(),
        ApiError::Server { code, .. } if code == "busy" => BUSY.to_owned(),
        ApiError::Server { message, .. } if !message.trim().is_empty() => message.clone(),
        ApiError::Unauthorized => e.plain(),
        _ => "Couldn’t switch the model. The chat is as it was.".to_owned(),
    }
}

impl App {
    /// The open chat's earlier parts and its handoff: what is known at once, then what the
    /// server says. `switches`: how often it changed engine.
    pub(super) fn read_parts(self: &Rc<Self>, chat: &str, session: &str, switches: i64) {
        let view = &self.shell.pane.parts;
        view.any.set(switches > 0 || view.known.borrow().contains_key(chat));
        view.hub.replace(self.session.borrow().as_ref().map(|s| s.hub.clone()));
        self.draw_parts(chat, session);
        if switches == 0 && session == chat {
            return;
        }
        let Some(api) = self.session.borrow().as_ref().map(|s| s.api.clone()) else { return };
        let (app, chat, session, generation) = (self.clone(), chat.to_owned(), session.to_owned(), self.generation());
        glib::spawn_future_local(async move {
            let id = chat.clone();
            let read = rt::net(async move { api.chat_parts(&id).await }).await;
            if app.generation() != generation {
                return;
            }
            let Ok(read) = read else { return };
            // Most chats never changed engine: nothing is kept for them.
            if read.sessions.len() > 1 || !read.handoffs.is_empty() {
                app.shell.pane.parts.known.borrow_mut().entry(chat.clone()).or_default().read(read);
            }
            let here = app.session.borrow().as_ref().is_some_and(|s| s.open_id.as_deref() == Some(chat.as_str()) && s.open_session.as_deref() == Some(session.as_str()));
            if here {
                app.draw_parts(&chat, &session);
            }
        });
    }

    /// The server just answered a switch to another engine.
    pub(super) fn handed_off(&self, chat: &str, h: Handoff) {
        self.shell.pane.parts.known.borrow_mut().entry(chat.to_owned()).or_default().switched(h);
    }

    fn draw_parts(self: &Rc<Self>, chat: &str, session: &str) {
        let pane = &self.shell.pane;
        let view = &pane.parts;
        let now = match view.known.borrow().get(chat) {
            Some(p) => (p.earlier(session).into_iter().map(|s| (s.clone(), p.title(&s))).collect::<Vec<_>>(), p.current(session).cloned()),
            None => return,
        };
        view.any.set(!now.0.is_empty() || now.1.is_some());
        let before = view.shown.replace(now.clone());
        if before.0 != now.0 {
            clear(&view.folds);
            for (session, name) in &now.0 {
                view.folds.append(&self.part(session, name));
            }
        }
        if before.1 != now.1 {
            view.draw_card();
        }
        view.root.set_visible(view.any.get());
        pane.note_blank();
    }

    /// One earlier part: its line, and what was said in it when it is opened.
    fn part(self: &Rc<Self>, session: &str, name: &str) -> gtk::Box {
        let out = column(8);
        let (button, does) = fold(name);
        let inside = column(14);
        inside.add_css_class("earlier");
        inside.set_visible(false);
        out.append(&button);
        out.append(&inside);
        let (weak, session, reading) = (Rc::downgrade(self), session.to_owned(), Rc::new(Cell::new(false)));
        button.connect_clicked(move |_| {
            let Some(app) = weak.upgrade() else { return };
            app.shell.pane.hold_place();
            if inside.is_visible() {
                inside.set_visible(false);
                return icons::set(&does, arrow(false));
            }
            inside.set_visible(true);
            icons::set(&does, arrow(true));
            if inside.first_child().is_some_and(|c| !c.has_css_class("waiting")) || reading.replace(true) {
                return;
            }
            clear(&inside);
            let waiting = label("Loading", &["small", "muted", "waiting"]);
            inside.append(&waiting);
            let Some(hub) = app.session.borrow().as_ref().map(|s| s.hub.clone()) else { return reading.set(false) };
            let (session, inside, reading) = (session.clone(), inside.clone(), reading.clone());
            glib::spawn_future_local(async move {
                let entries = rt::net(async move { hub.read(&session).await }).await;
                reading.set(false);
                match entries {
                    Some(entries) => {
                        app.shell.pane.hold_place();
                        clear(&inside);
                        let items = Transcript::from_entries(entries).shared_items();
                        let end = items.len();
                        read_only(&app, &inside, Rc::new(items), end);
                    }
                    // Pressed again, it is tried again.
                    None => waiting.set_label("Couldn’t be loaded. Close and open it to try again."),
                }
            });
        });
        out
    }

    pub(super) fn wire_handoff(self: &Rc<Self>) {
        let open = gtk::gio::SimpleAction::new("handoff-open", Some(glib::VariantTy::STRING));
        let weak = Rc::downgrade(self);
        open.connect_activate(move |_, id| {
            let (Some(app), Some(id)) = (weak.upgrade(), id.and_then(|v| v.str())) else { return };
            app.shell.pane.hold_place();
            app.shell.pane.parts.open.replace(id.to_owned());
        });
        self.window.add_action(&open);
    }
}
