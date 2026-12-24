//! Changing one of one's own messages where it stands, sending it again, and the versions before
//! it in the panel at the right. What goes out and when is in `hearth_core::again`.

use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use std::rc::Rc;

use gtk::prelude::*;
use gtk::{gdk, glib};

use hearth_core::again::{Again, Next, Open, CHANGE, CHANGE_SEND, RETRY, STAYS};
use hearth_core::chat::Source;
use hearth_core::transcript::{Block, ItemRef};

use super::blocks;
use super::chat_pane::ChatPane;
use super::icons;
use super::panel::{self, NewTab};
use super::rich::{column, pill, row, words};
use crate::rt;

const FOCUS_LATER: std::time::Duration = std::time::Duration::from_millis(30);

/// One of the person's messages on the page.
struct Mine {
    item: ItemRef,
    holder: glib::WeakRef<gtk::Box>,
    tools: glib::WeakRef<gtk::Box>,
}

/// What is being changed, in every chat that was open.
#[derive(Default)]
pub struct Redo {
    chats: RefCell<HashMap<String, Again>>,
    rows: RefCell<Vec<Mine>>,
}

impl Redo {
    fn with<T>(&self, pane: &ChatPane, f: impl FnOnce(&mut Again) -> T) -> T {
        f(self.chats.borrow_mut().entry(pane.tray.chat()).or_default())
    }

    fn open(&self, pane: &ChatPane) -> Option<Open> {
        self.with(pane, |a| a.open().cloned())
    }

    fn may(&self, pane: &ChatPane, entry: &str) -> bool {
        pane.current().is_some_and(|v| v.versions.may(entry, &pane.tray.can(), v.source == Source::Server, v.running))
    }

    /// One of the person's messages, with what can be done with it.
    pub fn message(&self, pane: &Rc<ChatPane>, item: &ItemRef) -> gtk::Widget {
        let holder = row(0);
        holder.set_halign(gtk::Align::End);
        holder.add_css_class("mine");
        self.rows.borrow_mut().retain(|m| m.holder.upgrade().is_some());
        self.fill(pane, &holder, item);
        holder.upcast()
    }

    fn fill(&self, pane: &Rc<ChatPane>, holder: &gtk::Box, item: &ItemRef) {
        while let Some(c) = holder.first_child() {
            holder.remove(&c);
        }
        let open = self.open(pane).filter(|o| o.message == item.entry && !item.entry.is_empty());
        let shown = open.as_ref().filter(|o| o.ask.is_some());
        holder.set_halign(if shown.is_some_and(|o| o.change) { gtk::Align::Fill } else { gtk::Align::End });
        let tools = row(0);
        if let Some(o) = shown.filter(|o| o.change) {
            holder.append(&editor(pane, o));
        } else {
            tools.set_width_request(blocks::BESIDE);
            tools.set_valign(gtk::Align::Start);
            tools.set_margin_top(6);
            tools.add_css_class("mine-tools");
            tools.add_css_class("sign");
            for (icon, name, change) in [("edit", CHANGE, true), ("retry", RETRY, false)] {
                let b = icons::button(icon, name);
                let (pane, entry) = (Rc::downgrade(pane), item.entry.clone());
                b.connect_clicked(move |_| pane.upgrade().iter().for_each(|p| p.redo.begin(p, &entry, change)));
                tools.append(&b);
            }
            holder.append(&tools);
            let all = column(6);
            all.append(&blocks::said(&pane.rich, item, self.version(pane, &item.entry)));
            if let Some(o) = shown {
                all.append(&question(pane, o));
            }
            holder.append(&all);
        }
        let mut rows = self.rows.borrow_mut();
        rows.retain(|m| m.holder.upgrade().is_some_and(|h| h != *holder));
        rows.push(Mine { item: item.clone(), holder: holder.downgrade(), tools: tools.downgrade() });
        drop(rows);
        self.mark(pane);
    }

    /// "2 of 2" under a message that was changed: the ones before it are a press away.
    fn version(&self, pane: &Rc<ChatPane>, entry: &str) -> Option<gtk::Widget> {
        let number = pane.latest_versions().number(entry)?;
        let b = gtk::Button::with_label(&format!("{number} of {number}"));
        b.set_tooltip_text(Some("Older version"));
        b.update_property(&[gtk::accessible::Property::Label(&format!("Version {number} of {number}. Older version"))]);
        for c in ["quiet", "version", "sign", "nums"] {
            b.add_css_class(c);
        }
        let (pane, entry) = (Rc::downgrade(pane), entry.to_owned());
        b.connect_clicked(move |_| pane.upgrade().iter().for_each(|p| older(p, &entry, None)));
        Some(b.upcast())
    }

    fn refill(&self, pane: &Rc<ChatPane>, message: &str) {
        let one = self.rows.borrow().iter().find(|m| m.item.entry == message).and_then(|m| Some((m.holder.upgrade()?, m.item.clone())));
        if let Some((holder, item)) = one {
            self.fill(pane, &holder, &item);
        }
    }

    /// The buttons are there only while they can do something. After each change of the chat.
    pub fn mark(&self, pane: &ChatPane) {
        for m in self.rows.borrow().iter() {
            let Some(tools) = m.tools.upgrade() else { continue };
            let may = self.may(pane, &m.item.entry);
            if tools.is_sensitive() != may {
                tools.set_sensitive(may);
            }
        }
    }

    /// The chat was drawn: what was sent and never answered may stand in it now.
    pub fn drawn(&self, pane: &Rc<ChatPane>) {
        let was = self.open(pane).map(|o| o.message);
        if self.with(pane, |a| a.arrived(&pane.latest_versions())) {
            was.iter().for_each(|m| self.refill(pane, m));
        }
        self.mark(pane);
    }

    /// What the menu of a message offers besides copying it.
    pub fn offers(&self, pane: &ChatPane, entry: &str) -> Vec<(&'static str, bool)> {
        if self.may(pane, entry) {
            vec![(CHANGE, true), (RETRY, false)]
        } else {
            Vec::new()
        }
    }

    /// Opens a message to change it, or sends it again.
    pub fn begin(&self, pane: &Rc<ChatPane>, message: &str, change: bool) {
        if !self.may(pane, message) {
            return;
        }
        let Some((api, profile, chat)) = pane.tray.place_of() else { return };
        let other = self.open(pane);
        if other.as_ref().is_some_and(|o| o.sending) {
            return;
        }
        self.with(pane, |a| a.close());
        other.iter().for_each(|o| self.refill(pane, &o.message));
        self.with(pane, |a| a.begin(message, change));
        let (pane, message) = (Rc::downgrade(pane), message.to_owned());
        glib::spawn_future_local(async move {
            let (at, m) = (chat.clone(), message.clone());
            let ask = rt::net(async move { api.again_ask(&at, &profile, &m).await }).await;
            let Some(pane) = pane.upgrade() else { return };
            let next = pane.redo.chats.borrow_mut().entry(chat.clone()).or_default().heard(&message, ask);
            pane.redo.follow(&pane, &chat, &message, next);
        });
    }

    fn follow(&self, pane: &Rc<ChatPane>, chat: &str, message: &str, next: Next) {
        if pane.tray.chat() != chat {
            return;
        }
        match next {
            Next::Nothing => {}
            Next::Show => self.refill(pane, message),
            Next::Send => self.go(pane),
            Next::Say(why) => {
                self.refill(pane, message);
                pane.show_notice(&why);
            }
        }
    }

    pub fn typed(&self, pane: &ChatPane, text: &str) -> bool {
        self.with(pane, |a| {
            a.typed(text);
            a.may_send()
        })
    }

    /// Sends what is open.
    pub fn go(&self, pane: &Rc<ChatPane>) {
        let Some((api, profile, chat)) = pane.tray.place_of() else { return };
        let Some(request) = self.with(pane, |a| a.send()) else { return };
        let message = request.message.clone();
        self.refill(pane, &message);
        let weak = Rc::downgrade(pane);
        glib::spawn_future_local(async move {
            let at = chat.clone();
            let went = rt::net(async move { api.again(&at, &profile, &request).await }).await;
            let Some(pane) = weak.upgrade() else { return };
            let next = {
                let mut chats = pane.redo.chats.borrow_mut();
                let a = chats.entry(chat.clone()).or_default();
                match &went {
                    Ok(()) => {
                        a.sent(&message);
                        Next::Show
                    }
                    Err(e) => a.failed(&message, e),
                }
            };
            if went.is_ok() && pane.tray.chat() == chat {
                pane.to_the_end();
            }
            pane.redo.follow(&pane, &chat, &message, next);
        });
    }

    /// Lets go of what is open: for good, or (`keep`) with its words for the next time.
    pub fn leave(&self, pane: &Rc<ChatPane>, keep: bool) -> bool {
        let Some(open) = self.open(pane).filter(|o| !o.sending) else { return false };
        self.with(pane, |a| if keep { a.close() } else { a.cancel() });
        self.refill(pane, &open.message);
        pane.focus();
        true
    }

    /// Esc in the words that are being changed. They are kept for the next time.
    pub fn escape(&self, pane: &Rc<ChatPane>) -> bool {
        let focus = pane.page().root().and_then(|r| r.focus());
        let inside = focus.is_some_and(|f| {
            let mut at = Some(f);
            while let Some(w) = at {
                if w.has_css_class("changing") {
                    return true;
                }
                at = w.parent();
            }
            false
        });
        inside && self.leave(pane, true)
    }
}

fn pressed(b: &gtk::Button, pane: &Rc<ChatPane>, act: fn(&Redo, &Rc<ChatPane>)) {
    let pane = Rc::downgrade(pane);
    b.connect_clicked(move |_| pane.upgrade().iter().for_each(|p| act(&p.redo, p)));
}

/// Cancel and the button that goes, with a line about what went wrong above them.
fn ending(pane: &Rc<ChatPane>, o: &Open, go: &str) -> (gtk::Box, gtk::Button) {
    let out = column(10);
    let (changed, problem) = (o.ask.as_ref().is_some_and(|a| a.changed), o.problem.as_deref());
    changed.then(|| words(STAYS, &["small", "dim"])).iter().for_each(|w| out.append(w));
    problem.map(|p| words(p, &["small", "error-text"])).iter().for_each(|w| out.append(w));
    let (cancel, send) = (pill("Cancel", false), pill(go, true));
    cancel.set_sensitive(!o.sending);
    send.set_sensitive(!o.sending);
    pressed(&cancel, pane, |r, p| {
        r.leave(p, false);
    });
    pressed(&send, pane, |r, p| r.go(p));
    let line = row(8);
    line.set_halign(gtk::Align::End);
    line.append(&cancel);
    line.append(&send);
    out.append(&line);
    (out, send)
}

/// The message as words to change, where it stood.
fn editor(pane: &Rc<ChatPane>, o: &Open) -> gtk::Widget {
    let input = gtk::TextView::builder().wrap_mode(gtk::WrapMode::WordChar).accepts_tab(false).editable(!o.sending).hexpand(true).build();
    input.update_property(&[gtk::accessible::Property::Label(CHANGE)]);
    input.buffer().set_text(&o.text);
    let scroller = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).propagate_natural_height(true).max_content_height(320).child(&input).build();
    let (end, send) = ending(pane, o, CHANGE_SEND);
    let out = column(12);
    out.set_hexpand(true);
    out.add_css_class("changing");
    out.append(&scroller);
    out.append(&end);
    let may = pane.redo.typed(pane, &o.text);
    send.set_sensitive(may);
    let weak = Rc::downgrade(pane);
    input.buffer().connect_changed(move |b| {
        let text = b.text(&b.start_iter(), &b.end_iter(), false);
        if let Some(pane) = weak.upgrade() {
            send.set_sensitive(pane.redo.typed(&pane, &text));
        }
    });
    let keys = gtk::EventControllerKey::new();
    keys.set_propagation_phase(gtk::PropagationPhase::Capture);
    let weak = Rc::downgrade(pane);
    keys.connect_key_pressed(move |_, key, _, mods| {
        let enter = matches!(key, gdk::Key::Return | gdk::Key::KP_Enter | gdk::Key::ISO_Enter);
        if !enter || mods.contains(gdk::ModifierType::SHIFT_MASK) {
            return glib::Propagation::Proceed;
        }
        weak.upgrade().iter().for_each(|p| p.redo.go(p));
        glib::Propagation::Stop
    });
    input.add_controller(keys);
    let weak = input.downgrade();
    glib::timeout_add_local_once(FOCUS_LATER, move || {
        weak.upgrade().filter(|i| i.is_mapped()).iter().for_each(|i| {
            // It asked for its height before it had a width.
            i.queue_resize();
            i.grab_focus();
        })
    });
    out.upcast()
}

/// "Try again?" under the message, only where a tool changed something.
fn question(pane: &Rc<ChatPane>, o: &Open) -> gtk::Widget {
    let out = column(8);
    out.add_css_class("changing");
    out.append(&words("Try again?", &["strong"]));
    out.append(&ending(pane, o, RETRY).0);
    out.upcast()
}

/// The versions of a message before the one in the chat, in the panel at the right: the last of
/// them, or the one that is asked for.
pub(super) fn older(pane: &Rc<ChatPane>, entry: &str, which: Option<usize>) {
    let all = pane.latest_versions().older(entry);
    let (Some(panel), false) = (panel::get(), all.is_empty()) else { return };
    let total = all.len() + 1;
    let (back, on) = (icons::button("back", "Older"), icons::button("chevron", "Newer"));
    let says = words("", &["small", "dim", "nums"]);
    says.set_wrap(false);
    let head = row(4);
    head.add_css_class("versions-head");
    [back.upcast_ref::<gtk::Widget>(), says.upcast_ref(), on.upcast_ref()].into_iter().for_each(|w| head.append(w));
    let page = gtk::Box::builder().margin_start(16).margin_end(16).margin_top(4).margin_bottom(24).build();
    let scroller = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).vexpand(true).child(&page).build();
    let root = column(0);
    root.append(&head);
    root.append(&scroller);
    let env = pane.rich.still();
    let at = Rc::new(Cell::new(which.unwrap_or(all.len() - 1).min(all.len() - 1)));
    let show = {
        let (at, back, on) = (at.clone(), back.downgrade(), on.downgrade());
        Rc::new(move || {
            let n = at.get();
            page.first_child().iter().for_each(|c| page.remove(c));
            page.append(&blocks::still(&env, &all[n]));
            says.set_label(&format!("{} of {total}", n + 1));
            back.upgrade().iter().for_each(|b| b.set_sensitive(n > 0));
            on.upgrade().iter().for_each(|b| b.set_sensitive(n + 1 < all.len()));
        })
    };
    show();
    for (b, by) in [(&back, -1), (&on, 1)] {
        let (at, show) = (at.clone(), show.clone());
        b.connect_clicked(move |_| {
            at.set(at.get().saturating_add_signed(by));
            show();
        });
    }
    // One of these at a time: another message takes its place.
    panel.close("older");
    panel.open(NewTab { key: "older".to_owned(), title: "Older version".to_owned(), child: root.upcast(), closed: Box::new(|| {}) });
}

/// The entry of a message the person sent.
pub fn entry_of(item: &ItemRef) -> Option<&str> {
    matches!(item.block, Block::User { .. }).then_some(item.entry.as_str()).filter(|e| !e.is_empty())
}
