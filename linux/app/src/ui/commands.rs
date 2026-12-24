//! "/" in the message box: the list of commands while one types, and what a command does. What
//! runs and what is a message is in `hearth_core::commands`.

use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use std::rc::{Rc, Weak};

use gtk::prelude::*;
use gtk::{gdk, glib, pango};
use hearth_core::api::Api;
use hearth_core::commands::{self, Entry, Invocation, Pick, Run, Sends};

use super::chat_pane::ChatPane;
use super::rich::{column, row, words};
use super::scale::scaled;
use super::{icons, App};
use crate::rt;

pub struct Slash {
    pub popover: gtk::Popover,
    list: gtk::ListBox,
    scroll: gtk::ScrolledWindow,
    app: RefCell<Weak<App>>,
    /// The commands of the open chat, and the last good list of each profile.
    all: RefCell<Vec<Entry>>,
    known: RefCell<HashMap<String, Vec<Entry>>>,
    shown: RefCell<Vec<Entry>>,
    /// The arrows moved in the list: Enter takes the row they are on.
    moved: Cell<bool>,
    /// What stood in the box when Escape put the list away.
    away: RefCell<Option<String>>,
    /// Counts the times the list was asked for: only the newest answer counts.
    asked: Cell<u64>,
}

impl Slash {
    pub fn new() -> Slash {
        let list = gtk::ListBox::builder().selection_mode(gtk::SelectionMode::Browse).can_focus(false).build();
        list.add_css_class("models");
        list.add_css_class("commands");
        list.update_property(&[gtk::accessible::Property::Label("Commands")]);
        let scroll = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).propagate_natural_height(true).max_content_height(208).child(&list).build();
        // The words go on into the box while it is there.
        let popover = gtk::Popover::builder().child(&scaled(&scroll)).has_arrow(false).autohide(false).can_focus(false).position(gtk::PositionType::Top).build();
        popover.add_css_class("picker");
        Slash { popover, list, scroll, app: RefCell::default(), all: RefCell::new(commands::builtin()), known: RefCell::default(), shown: RefCell::default(), moved: Cell::default(), away: RefCell::default(), asked: Cell::default() }
    }

    pub fn wire(&self, app: &Rc<App>, pane: &Rc<ChatPane>, composer: &gtk::Box) {
        self.app.replace(Rc::downgrade(app));
        self.popover.set_parent(composer);
        let weak = Rc::downgrade(pane);
        self.list.connect_row_activated(move |_, r| {
            let Some(pane) = weak.upgrade() else { return };
            let picked = pane.slash.shown.borrow().get(r.index().max(0) as usize).cloned();
            if let Some(e) = picked {
                pane.slash.pick(&pane, &e);
            }
        });
        let weak = Rc::downgrade(pane);
        pane.input.connect_has_focus_notify(move |i| {
            if let Some(pane) = weak.upgrade().filter(|_| !i.has_focus()) {
                pane.slash.popover.popdown();
            }
        });
    }

    /// The open chat, its profile, and where to ask about them.
    pub fn place(&self) -> Option<(Rc<App>, Api, String, String)> {
        let app = self.app.borrow().upgrade()?;
        let (api, id, profile) = app.session.borrow().as_ref().and_then(|s| {
            let id = s.open_id.clone()?;
            let own = s.chats.iter().find(|c| c.id == id).map(|c| c.profile.clone()).filter(|p| !p.is_empty());
            Some((s.api.clone(), id, own.unwrap_or_else(|| s.profile.clone())))
        })?;
        Some((app, api, id, profile))
    }

    /// Reads what the open chat offers. Without an answer the last list of its profile stays.
    pub fn read(&self, pane: &Rc<ChatPane>) {
        let Some((app, api, id, profile)) = self.place() else { return };
        self.all.replace(self.known.borrow().get(&profile).cloned().unwrap_or_else(commands::builtin));
        let turn = self.asked.get() + 1;
        self.asked.set(turn);
        let (pane, generation) = (pane.clone(), app.generation());
        glib::spawn_future_local(async move {
            let (asked, chat) = (profile.clone(), id.clone());
            let Ok(all) = rt::net(async move { api.commands_for_chat(&asked, &chat).await }).await else { return };
            let open = app.session.borrow().as_ref().and_then(|s| s.open_id.clone());
            if app.generation() != generation || open.as_ref() != Some(&id) || pane.slash.asked.get() != turn {
                return;
            }
            pane.slash.known.borrow_mut().insert(profile, all.clone());
            pane.slash.all.replace(all);
            if pane.slash.is_open() {
                pane.slash.typed(&pane);
            }
        });
    }

    pub fn is_open(&self) -> bool {
        self.popover.is_visible()
    }

    /// The names in the list, for the walks.
    pub fn names(&self) -> Vec<String> {
        self.shown.borrow().iter().map(|e| e.name.clone()).collect()
    }

    /// The box holds other words.
    pub fn typed(&self, pane: &Rc<ChatPane>) {
        let text = pane.text();
        if self.away.borrow().as_ref().is_some_and(|a| *a != text) {
            self.away.replace(None);
        }
        let shown: Vec<Entry> = if self.away.borrow().is_some() { Vec::new() } else { commands::suggest(&text, &self.all.borrow()).into_iter().cloned().collect() };
        if shown.is_empty() {
            self.shown.replace(shown);
            return self.popover.popdown();
        }
        // The list can have grown since the chat was opened.
        if !self.is_open() && text == "/" {
            self.read(pane);
        }
        if *self.shown.borrow() != shown {
            while let Some(r) = self.list.first_child() {
                self.list.remove(&r);
            }
            for e in &shown {
                self.list.append(&line(e));
            }
            self.shown.replace(shown);
        }
        self.moved.set(false);
        self.list.select_row(self.list.row_at_index(0).as_ref());
        self.scroll.vadjustment().set_value(0.0);
        if let Some(composer) = self.popover.parent().filter(|c| c.is_mapped()) {
            self.popover.set_width_request(composer.width());
            self.popover.popup();
        }
    }

    /// A key pressed in the box. True when it was for the list.
    pub fn key(&self, pane: &Rc<ChatPane>, key: gdk::Key) -> bool {
        if !self.is_open() {
            return false;
        }
        let at = self.list.selected_row().map_or(0, |r| r.index());
        match key {
            gdk::Key::Down | gdk::Key::Up => {
                let n = self.shown.borrow().len() as i32;
                self.moved.set(true);
                let to = (at + if key == gdk::Key::Down { 1 } else { n - 1 }) % n;
                if let Some(r) = self.list.row_at_index(to) {
                    self.list.select_row(Some(&r));
                    if let Some(b) = r.compute_bounds(&self.list) {
                        self.scroll.vadjustment().clamp_page(b.y().into(), (b.y() + b.height()).into());
                    }
                }
            }
            gdk::Key::Escape => {
                self.away.replace(Some(pane.text()));
                self.popover.popdown();
            }
            // Writes the name out, for the words that follow.
            gdk::Key::Tab => {
                let name = self.shown.borrow().get(at as usize).map(|e| format!("/{} ", e.name));
                name.iter().for_each(|n| pane.set_text(n));
            }
            _ => return false,
        }
        true
    }

    fn pick(&self, pane: &Rc<ChatPane>, e: &Entry) {
        match e.pick() {
            Pick::Fill(text) => pane.set_text(&text),
            Pick::Run(i) => {
                pane.set_text(&if i.command.run == Run::Prompt { i.as_message() } else { String::new() });
                if i.command.run == Run::Prompt {
                    self.popover.popdown();
                    return pane.send();
                }
                self.run(pane, &i);
            }
        }
    }

    /// Send was pressed with `text` in the box. Gives the message that goes out, or nothing when
    /// it was a command (or the start of several).
    pub fn on_send(&self, pane: &Rc<ChatPane>, text: String) -> Option<String> {
        let row = self.is_open().then(|| self.list.selected_row().map(|r| r.index() as usize)).flatten();
        let row = row.and_then(|i| self.shown.borrow().get(i).cloned());
        let sends = commands::sends(&text, &self.all.borrow());
        match (sends, row) {
            // One row stands out: with the arrows on it, or where Send alone could not tell, it
            // is as if it was clicked.
            (sends, Some(e)) if self.moved.get() || sends == Sends::Hold || text.trim() == "/" => {
                self.pick(pane, &e);
                None
            }
            (Sends::Run(i), _) if i.command.run == Run::Prompt => Some(i.as_message()),
            (Sends::Run(i), _) => {
                pane.set_text("");
                self.run(pane, &i);
                None
            }
            (Sends::Hold, _) => None,
            (Sends::Message, _) => Some(text),
        }
    }

    fn run(&self, pane: &Rc<ChatPane>, i: &Invocation) {
        self.popover.popdown();
        pane.clear_notice();
        let Some(app) = self.app.borrow().upgrade() else { return };
        match i.command.run {
            Run::New => app.new_chat(),
            Run::Compact => pane.compact(&i.args),
            Run::Model if !i.args.is_empty() => match pane.model_named(&i.args) {
                Some(m) => app.pick_model(m),
                None => pane.show_notice(&format!("No model called {}", i.args.chars().take(32).collect::<String>())),
            },
            Run::Effort if !i.args.is_empty() => pane.effort_named(&i.args),
            Run::Model | Run::Effort => pane.open_picker(),
            Run::Context => pane.meters.open_context(pane),
            Run::Usage => pane.meters.open_usage(pane),
            Run::Prompt => {}
        }
    }
}

fn line(e: &Entry) -> gtk::ListBoxRow {
    let inside = row(12);
    let name = words(&format!("/{}", e.name), &["command"]);
    name.set_wrap(false);
    inside.append(&name);
    let about = words(&e.description, &["small", "dim"]);
    about.set_wrap(false);
    about.set_ellipsize(pango::EllipsizeMode::End);
    about.set_hexpand(true);
    inside.append(&about);
    if !e.tag().is_empty() {
        let tag = words(e.tag(), &["small", "muted"]);
        tag.set_wrap(false);
        inside.append(&tag);
    }
    let r = gtk::ListBoxRow::builder().child(&inside).can_focus(false).build();
    r.update_property(&[gtk::accessible::Property::Label(&format!("{}, {}", e.name, e.description))]);
    r
}

/// Where the chat was shrunk; a press shows the summary that stands for what was before.
pub fn compacted(summary: &str, before: i64) -> gtk::Widget {
    let line = row(8);
    let says = words("Compacted", &["small", "dim"]);
    says.set_wrap(false);
    line.append(&says);
    if before >= 1000 {
        let was = words(&format!("{}k tokens before", before / 1000), &["small", "muted", "nums"]);
        was.set_wrap(false);
        line.append(&was);
    }
    let all = column(2);
    if summary.is_empty() {
        all.append(&line);
        return all.upcast();
    }
    let arrow = icons::image("chevron");
    line.append(&arrow);
    let head = gtk::Button::builder().child(&line).halign(gtk::Align::Start).build();
    head.add_css_class("work-head");
    head.update_state(&[gtk::accessible::State::Expanded(Some(false))]);
    let text = words(summary, &["dim"]);
    text.set_selectable(true);
    text.set_visible(false);
    all.append(&head);
    all.append(&super::rich::in_lines(&text));
    head.connect_clicked(move |h| {
        let open = !text.is_visible();
        text.set_visible(open);
        icons::set(&arrow, if open { "chevron-down" } else { "chevron" });
        h.update_state(&[gtk::accessible::State::Expanded(Some(open))]);
    });
    all.upcast()
}
