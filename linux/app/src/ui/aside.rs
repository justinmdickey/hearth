//! Questions on the side of a chat: a tab at the right to ask in and to read the answer, and a
//! line above the message box while an answer waits. What goes out and when is in
//! `hearth_core::side`.

use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use std::rc::Rc;

use gtk::prelude::*;
use gtk::{gdk, glib, pango};
use serde_json::Value;

use hearth_core::api::ApiError;
use hearth_core::side::{Change, Question, Side, State, APART, ASK, CHAT, CUT, FAILED, OPEN};
use hearth_core::transcript::{Block, Ending, Item};

use super::blocks;
use super::chat_pane::ChatPane;
use super::icons;
use super::panel::{self, NewTab};
use super::rich::{column, pill, row, words, Env};
use super::rich_answer::AnswerRow;
use crate::rt;

const TAB: &str = "side";

type OpenChat = Rc<dyn Fn(&str)>;
type Act = Box<dyn Fn(&Rc<ChatPane>)>;
/// The question that is open, all of them, whether something is on its way, and what went wrong.
type Drawn = (Option<Question>, Vec<Question>, bool, Option<String>);

pub struct Aside {
    /// Above the message box: an answer waits, or is on its way.
    pub line: gtk::Button,
    says: gtk::Label,
    chats: RefCell<HashMap<String, Side>>,
    page: gtk::Box,
    pub input: gtk::TextView,
    /// The words are set here, not typed.
    filling: Cell<bool>,
    env: RefCell<Option<Rc<Env>>>,
    /// What is drawn, so that nothing is drawn twice.
    drawn: RefCell<Option<Drawn>>,
    open_chat: RefCell<Option<OpenChat>>,
}

impl Aside {
    pub fn new() -> Aside {
        let says = words("", &["small"]);
        says.set_wrap(false);
        let inside = row(6);
        inside.append(&says);
        inside.append(&icons::image("chevron"));
        let line = gtk::Button::builder().child(&inside).halign(gtk::Align::Start).visible(false).build();
        line.add_css_class("aside-line");
        let input = gtk::TextView::builder().wrap_mode(gtk::WrapMode::WordChar).accepts_tab(false).top_margin(9).bottom_margin(9).left_margin(10).right_margin(10).build();
        input.add_css_class("well");
        input.update_property(&[gtk::accessible::Property::Label("Question")]);
        let page = column(16);
        for set in [gtk::Box::set_margin_start, gtk::Box::set_margin_end, gtk::Box::set_margin_top] {
            set(&page, 16);
        }
        page.set_margin_bottom(24);
        Aside { line, says, chats: RefCell::default(), page, input, filling: Cell::default(), env: RefCell::default(), drawn: RefCell::default(), open_chat: RefCell::default() }
    }

    pub fn wire(&self, pane: &Rc<ChatPane>) {
        let weak = Rc::downgrade(pane);
        self.line.connect_clicked(move |_| {
            let Some(pane) = weak.upgrade() else { return };
            let id = pane.aside.with(&pane, |s| s.waiting().map(|q| q.id.clone()));
            pane.aside.show(&pane, id.as_deref());
        });
        let weak = Rc::downgrade(pane);
        self.input.buffer().connect_changed(move |b| {
            let text = b.text(&b.start_iter(), &b.end_iter(), false);
            // Not when it is this file that sets the words.
            let Some(pane) = weak.upgrade().filter(|p| !p.aside.filling.get()) else { return };
            pane.aside.with(&pane, |s| s.typed(&text));
            pane.aside.draw(&pane);
        });
        let keys = gtk::EventControllerKey::new();
        keys.set_propagation_phase(gtk::PropagationPhase::Capture);
        let weak = Rc::downgrade(pane);
        keys.connect_key_pressed(move |_, key, _, mods| {
            let enter = matches!(key, gdk::Key::Return | gdk::Key::KP_Enter | gdk::Key::ISO_Enter);
            if !enter || mods.contains(gdk::ModifierType::SHIFT_MASK) {
                return glib::Propagation::Proceed;
            }
            weak.upgrade().iter().for_each(|p| p.aside.ask(p));
            glib::Propagation::Stop
        });
        self.input.add_controller(keys);
    }

    /// What opens a chat that a question became.
    pub fn connect_open_chat(&self, f: impl Fn(&str) + 'static) {
        self.open_chat.replace(Some(Rc::new(f)));
    }

    fn with<T>(&self, pane: &ChatPane, f: impl FnOnce(&mut Side) -> T) -> T {
        f(self.chats.borrow_mut().entry(pane.tray.chat()).or_default())
    }

    /// Whether the + offers it.
    pub fn offers(&self, pane: &ChatPane) -> bool {
        pane.tray.can().side.is_some_and(|c| c.ok)
    }

    /// Opens the page to ask; what stands in the message box becomes the question.
    pub fn begin(&self, pane: &Rc<ChatPane>) {
        let typed = pane.text();
        self.with(pane, |s| s.ask_page(&typed));
        self.present(pane);
        self.type_here();
        self.read(pane);
    }

    fn show(&self, pane: &Rc<ChatPane>, id: Option<&str>) {
        self.with(pane, |s| s.show(id));
        self.present(pane);
    }

    fn type_here(&self) {
        let input = self.input.downgrade();
        glib::timeout_add_local_once(std::time::Duration::from_millis(60), move || {
            input.upgrade().filter(|i| i.is_mapped()).iter().for_each(|i| {
                i.grab_focus();
            })
        });
    }

    fn present(&self, pane: &Rc<ChatPane>) {
        let Some(panel) = panel::get() else { return };
        self.draw(pane);
        if panel.has(TAB) {
            return panel.show(TAB);
        }
        if let Some(old) = self.page.parent() {
            old.downcast_ref::<gtk::Viewport>().iter().for_each(|v| v.set_child(None::<&gtk::Widget>));
        }
        let scroller = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).vexpand(true).child(&self.page).build();
        // The chat it belongs to: when another opens, the tab goes after the switch.
        let (weak, chat) = (Rc::downgrade(pane), pane.tray.chat());
        let closed = move || {
            let Some(pane) = weak.upgrade() else { return };
            pane.aside.chats.borrow_mut().entry(chat.clone()).or_default().close();
            pane.aside.draw(&pane);
        };
        panel.open(NewTab { key: TAB.to_owned(), title: ASK.to_owned(), child: scroller.upcast(), closed: Box::new(closed) });
    }

    /// Another chat, or the connection is back: the list as the server has it.
    pub fn read(&self, pane: &Rc<ChatPane>) {
        self.draw(pane);
        let Some((api, profile, chat)) = pane.tray.place_of() else { return };
        self.with(pane, |s| s.reading());
        let weak = Rc::downgrade(pane);
        glib::spawn_future_local(async move {
            let at = chat.clone();
            let all = rt::net(async move { api.sides(&at, &profile).await }).await;
            let (Some(pane), Ok(all)) = (weak.upgrade(), all) else { return };
            pane.aside.chats.borrow_mut().entry(chat).or_default().read(all);
            pane.aside.draw(&pane);
        });
    }

    /// `side.changed`.
    pub fn pushed(&self, pane: &Rc<ChatPane>, frame: &Value) {
        let Some((api, profile, chat)) = pane.tray.place_of() else { return };
        match self.with(pane, |s| s.changed(frame, &chat, &profile)) {
            None => {}
            Some(Change::Gone(id)) => {
                self.with(pane, |s| s.drop(&id));
                self.draw(pane);
            }
            Some(Change::Read(id)) => {
                let weak = Rc::downgrade(pane);
                glib::spawn_future_local(async move {
                    let q = rt::net(async move { api.side_question(&id, &profile).await }).await;
                    let (Some(pane), Ok(q)) = (weak.upgrade(), q) else { return };
                    pane.aside.chats.borrow_mut().entry(chat).or_default().keep(q);
                    pane.aside.draw(&pane);
                });
            }
        }
    }

    pub fn ask(&self, pane: &Rc<ChatPane>) {
        let Some((api, profile, chat)) = pane.tray.place_of() else { return };
        let Some((text, id)) = self.with(pane, |s| s.ask()) else { return };
        self.draw(pane);
        let weak = Rc::downgrade(pane);
        glib::spawn_future_local(async move {
            let (at, said) = (chat.clone(), text.clone());
            let went = rt::net(async move { api.ask_side(&at, &profile, &said, &id).await }).await;
            let Some(pane) = weak.upgrade() else { return };
            {
                let mut chats = pane.aside.chats.borrow_mut();
                let s = chats.entry(chat.clone()).or_default();
                match went {
                    Ok(q) => {
                        // The words leave the message box too, if they still stand there.
                        if pane.tray.chat() == chat && pane.text().trim() == text {
                            pane.set_text("");
                        }
                        s.asked(&text, q)
                    }
                    Err(e) => s.not_asked(&text, &e),
                }
            }
            pane.aside.draw(&pane);
        });
    }

    fn discard(&self, pane: &Rc<ChatPane>, id: &str) {
        let Some((api, profile, chat)) = pane.tray.place_of() else { return };
        if !self.with(pane, |s| s.act()) {
            return;
        }
        self.draw(pane);
        let (weak, id) = (Rc::downgrade(pane), id.to_owned());
        glib::spawn_future_local(async move {
            let one = id.clone();
            let went = rt::net(async move { api.discard_side(&one, &profile).await }).await;
            let Some(pane) = weak.upgrade() else { return };
            // One that is gone already is what was wanted.
            let gone = matches!(went, Ok(()) | Err(ApiError::Server { status: 404, .. }));
            let left = {
                let mut chats = pane.aside.chats.borrow_mut();
                let s = chats.entry(chat.clone()).or_default();
                s.acted(went.as_ref().err().filter(|_| !gone));
                if gone {
                    s.drop(&id);
                }
                gone && s.list.is_empty()
            };
            pane.aside.draw(&pane);
            if left && pane.tray.chat() == chat {
                panel::get().iter().for_each(|p| p.close(TAB));
            }
        });
    }

    /// Makes it a chat of its own, or opens the one it became.
    fn to_chat(&self, pane: &Rc<ChatPane>, q: &Question) {
        let go = self.open_chat.borrow().clone();
        if let Some(chat) = &q.became {
            return go.iter().for_each(|go| go(chat));
        }
        let Some((api, profile, chat)) = pane.tray.place_of() else { return };
        if !self.with(pane, |s| s.act()) {
            return;
        }
        self.draw(pane);
        let (weak, id) = (Rc::downgrade(pane), q.id.clone());
        glib::spawn_future_local(async move {
            let one = id.clone();
            let went = rt::net(async move { api.side_to_chat(&one, &profile).await }).await;
            let Some(pane) = weak.upgrade() else { return };
            {
                let mut chats = pane.aside.chats.borrow_mut();
                let s = chats.entry(chat.clone()).or_default();
                s.acted(went.as_ref().err());
                went.iter().for_each(|new| s.became(&id, new));
            }
            pane.aside.draw(&pane);
            if let (Ok(new), true) = (went, pane.tray.chat() == chat) {
                go.iter().for_each(|go| go(&new));
            }
        });
    }

    /// The line and the tab as they are now.
    pub fn draw(&self, pane: &Rc<ChatPane>) {
        let side = self.with(pane, |s| s.clone());
        let line = side.waiting().map(|q| q.line());
        self.line.set_visible(line.is_some());
        line.iter().for_each(|l| self.says.set_label(l));
        if !side.open {
            self.drawn.take();
            self.env.take();
            return;
        }
        let now = (side.one().cloned(), side.list.clone(), side.sending, side.problem.clone());
        if self.drawn.borrow().as_ref() == Some(&now) {
            // Only the words changed: the button follows them.
            if let Some(b) = self.input.next_sibling().and_then(|w| w.last_child()) {
                b.set_sensitive(side.may_ask());
            }
            return;
        }
        let new = self.drawn.borrow().as_ref().is_none_or(|d| d.0 != now.0);
        self.drawn.replace(Some(now));
        let typing = self.input.is_focus();
        while let Some(c) = self.page.first_child() {
            self.page.remove(&c);
        }
        let env = self.env.borrow_mut().get_or_insert_with(|| pane.rich.still()).clone();
        match side.one() {
            Some(q) => self.answer(pane, &env, &side, q),
            None => self.question(pane, &side),
        }
        if typing && self.input.parent().is_some() {
            self.input.grab_focus();
        }
        if new {
            let up = self.page.ancestor(gtk::ScrolledWindow::static_type()).and_downcast::<gtk::ScrolledWindow>();
            up.iter().for_each(|s| s.vadjustment().set_value(0.0));
        }
    }

    fn problem(&self, side: &Side) {
        side.problem.iter().for_each(|p| self.page.append(&words(p, &["small", "error-text"])));
    }

    fn question(&self, pane: &Rc<ChatPane>, side: &Side) {
        self.page.append(&words(APART, &["small", "dim"]));
        let b = self.input.buffer();
        if b.text(&b.start_iter(), &b.end_iter(), false) != side.text {
            self.filling.set(true);
            b.set_text(&side.text);
            self.filling.set(false);
        }
        self.input.set_editable(!side.sending);
        self.input.set_height_request(76);
        self.page.append(&self.input);
        let line = row(0);
        line.set_halign(gtk::Align::End);
        let go = pill("Ask", true);
        go.set_sensitive(side.may_ask());
        let weak = Rc::downgrade(pane);
        go.connect_clicked(move |_| weak.upgrade().iter().for_each(|p| p.aside.ask(p)));
        line.append(&go);
        self.page.append(&line);
        self.problem(side);
        let list = column(2);
        list.add_css_class("aside-list");
        for q in &side.list {
            let inside = column(2);
            let name = gtk::Label::builder().label(&q.question).xalign(0.0).ellipsize(pango::EllipsizeMode::End).build();
            inside.append(&name);
            match q.state {
                State::Running => inside.append(&words("Answering\u{2026}", &["small", "dim"])),
                State::Failed => inside.append(&words(FAILED, &["small", "dim"])),
                State::Done => {}
            }
            let b = gtk::Button::builder().child(&inside).build();
            b.add_css_class("menu-row");
            let (weak, id) = (Rc::downgrade(pane), q.id.clone());
            b.connect_clicked(move |_| weak.upgrade().iter().for_each(|p| p.aside.show(p, Some(&id))));
            list.append(&b);
        }
        if !side.list.is_empty() {
            self.page.append(&list);
        }
    }

    fn answer(&self, pane: &Rc<ChatPane>, env: &Rc<Env>, side: &Side, q: &Question) {
        let head = row(8);
        let apart = words(APART, &["small", "dim"]);
        apart.set_hexpand(true);
        head.append(&apart);
        let more = icons::button("plus", "Ask something else");
        let weak = Rc::downgrade(pane);
        more.connect_clicked(move |_| {
            weak.upgrade().iter().for_each(|p| {
                p.aside.show(p, None);
                p.aside.type_here();
            })
        });
        head.append(&more);
        self.page.append(&head);
        let item = |key: &str, block| Item { key: format!("side:{}:{key}", q.id), block, live: false, entry: format!("side:{}", q.id) };
        let asked = item("u", Block::User { text: q.question.clone(), images: Vec::new(), files: Vec::new() });
        self.page.append(&blocks::said(env, &asked, None));
        match q.state {
            State::Running => self.page.append(&words("Answering\u{2026}", &["dim"])),
            State::Failed => self.page.append(&words(q.error.as_deref().unwrap_or(FAILED), &["error-text"])),
            State::Done => {
                self.page.append(&AnswerRow::still(env, &item("a", Block::Text { text: q.answer.clone(), ending: Ending::End }), &[]).root);
                if q.cut {
                    self.page.append(&words(CUT, &["small", "dim"]));
                }
            }
        }
        self.problem(side);
        let acts = row(8);
        let add = |name: &str, primary: bool, act: Act| {
            let b = pill(name, primary);
            b.set_sensitive(!side.sending);
            let weak = Rc::downgrade(pane);
            b.connect_clicked(move |_| weak.upgrade().iter().for_each(&act));
            acts.append(&b);
        };
        if q.state == State::Done {
            let one = q.clone();
            add(if q.became.is_some() { OPEN } else { CHAT }, true, Box::new(move |p| p.aside.to_chat(p, &one)));
        }
        let id = q.id.clone();
        add("Discard", false, Box::new(move |p| p.aside.discard(p, &id)));
        self.page.append(&acts);
    }
}
