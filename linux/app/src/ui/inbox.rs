//! The Inbox: the page with the chats that want something, and the calls its buttons make.
//! What is listed, in which words, and what may be done is decided in `hearth_core::inbox`.

use std::cell::{Cell, RefCell};
use std::rc::{Rc, Weak};
use std::time::Instant;

use adw::prelude::*;
use gtk::{glib, pango};
use hearth_core::api::{Api, ChatSummary};
use hearth_core::approval::{more, visible, Hold, GUARD};
use hearth_core::connector;
use hearth_core::inbox::{self, Asked, Entry, Held, Inbox, Kind, Row};
use hearth_core::json::JsonExt;
use hearth_core::link::LinkState;

use super::group;
use super::icons;
use super::projects::{label, pill};
use super::scale::{self, scaled};
use super::{App, View};
use crate::rt;

/// How far local time is ahead of UTC at a moment, in seconds.
pub(super) fn offset_at(ms: i64) -> i64 {
    glib::DateTime::from_unix_local(ms / 1000).map(|t| t.utc_offset().as_seconds()).unwrap_or(0)
}

/// What a row asks: the text that runs, and its buttons.
struct Question {
    asked: Asked,
    text: gtk::Label,
    fade: gtk::Box,
    hint: gtk::Label,
    buttons: gtk::Box,
    allow: gtk::Button,
    always: gtk::Button,
    read: gtk::Button,
    /// How many lines of the text the row does not show. Below 0: not measured yet.
    below: Cell<i32>,
    hold: RefCell<Hold>,
}

/// The answers of a question an agent waits with.
struct Answers {
    buttons: gtk::Box,
    hold: RefCell<Hold>,
}

struct Line {
    /// What the widgets were made for; the words in them can change.
    row: RefCell<Row>,
    root: gtk::Box,
    open: gtk::Button,
    title: gtk::Label,
    second: gtk::Label,
    time: gtk::Label,
    tools: gtk::Box,
    question: Option<Question>,
    answers: Option<Answers>,
}

impl Line {
    fn same_make(&self, row: &Row) -> bool {
        let old = self.row.borrow();
        old.kind == row.kind && old.asked == row.asked && old.question == row.question && old.expired == row.expired && old.chat == row.chat
    }

    fn say(&self, row: Row) {
        self.title.set_label(&row.title);
        self.second.set_label(&row.second);
        self.second.set_visible(!row.second.is_empty());
        self.time.set_label(&row.time);
        self.time.set_visible(!row.time.is_empty());
        self.row.replace(row);
    }
}

pub struct InboxPage {
    pub root: adw::ToolbarView,
    pub menu_button: gtk::Button,
    scroller: gtk::ScrolledWindow,
    list: gtk::Box,
    offline: gtk::Label,
    quiet: gtk::Label,
    retry: gtk::Button,
    ring: gtk::Spinner,
    bar: gtk::Box,
    bar_text: gtk::Label,
    undo: gtk::Button,
    lines: RefCell<Vec<Rc<Line>>>,
    online: Cell<bool>,
    look_queued: Cell<bool>,
    app: RefCell<Weak<App>>,
}

fn tool(icon: &str, name: &str) -> gtk::Button {
    let b = icons::button(icon, name);
    b.set_valign(gtk::Align::Start);
    b.set_margin_top(4);
    b
}

fn one_line(classes: &[&str]) -> gtk::Label {
    let l = gtk::Label::builder().xalign(0.0).ellipsize(pango::EllipsizeMode::End).build();
    classes.iter().for_each(|c| l.add_css_class(c));
    l
}

impl InboxPage {
    pub fn new() -> Rc<InboxPage> {
        let menu_button = icons::button("menu", "Chats");
        menu_button.set_visible(false);
        let title = gtk::Label::new(Some("Inbox"));
        title.add_css_class("chat-title");
        let header = adw::HeaderBar::builder().title_widget(&title).build();
        header.pack_start(&menu_button);
        let list = gtk::Box::builder().orientation(gtk::Orientation::Vertical).margin_start(16).margin_end(16).margin_bottom(24).build();
        let page = adw::Clamp::builder().unit(adw::LengthUnit::Px).maximum_size(super::columns::WIDEST).tightening_threshold(super::columns::WIDEST).child(&list).build();
        let scroller = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).vexpand(true).child(&page).build();
        super::rubber::band(&scroller);
        let offline = label("Offline", &["small", "error-text"]);
        offline.set_margin_start(16);
        let quiet = gtk::Label::builder().wrap(true).build();
        quiet.add_css_class("dim");
        let retry = pill("Try again", false);
        retry.set_halign(gtk::Align::Center);
        let ring = gtk::Spinner::builder().spinning(true).halign(gtk::Align::Center).width_request(24).height_request(24).build();
        let middle = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(12).valign(gtk::Align::Center).halign(gtk::Align::Center).build();
        middle.append(&quiet);
        middle.append(&retry);
        middle.append(&ring);
        let over = gtk::Overlay::builder().child(&scroller).vexpand(true).build();
        over.add_overlay(&middle);
        let bar_text = gtk::Label::builder().xalign(0.0).hexpand(true).ellipsize(pango::EllipsizeMode::End).build();
        let undo = gtk::Button::builder().label("Undo").tooltip_text("Ctrl+Z").build();
        undo.add_css_class("stop");
        let bar = gtk::Box::builder().spacing(8).margin_start(16).margin_end(16).margin_top(8).margin_bottom(12).visible(false).build();
        bar.add_css_class("undo-bar");
        bar.append(&bar_text);
        bar.append(&undo);
        let body = gtk::Box::builder().orientation(gtk::Orientation::Vertical).build();
        body.append(&offline);
        body.append(&over);
        body.append(&bar);
        let root = adw::ToolbarView::new();
        root.add_top_bar(&header);
        root.set_content(Some(&body));
        Rc::new(InboxPage { root, menu_button, scroller, list, offline, quiet, retry, ring, bar, bar_text, undo, lines: RefCell::default(), online: Cell::new(false), look_queued: Cell::new(false), app: RefCell::new(Weak::new()) })
    }

    pub fn wire(self: &Rc<Self>, app: &Rc<App>) {
        *self.app.borrow_mut() = Rc::downgrade(app);
        let app2 = app.clone();
        self.menu_button.connect_clicked(move |_| app2.shell.root.set_show_sidebar(true));
        let app2 = app.clone();
        self.retry.connect_clicked(move |_| app2.request_inbox());
        let app2 = app.clone();
        self.undo.connect_clicked(move |_| {
            app2.undo_put_away();
        });
        // The list scrolled, or its room or its height changed: see what is in view now.
        for adj in [self.scroller.vadjustment(), self.scroller.hadjustment()] {
            let me = Rc::downgrade(self);
            adj.connect_changed(move |_| me.upgrade().into_iter().for_each(|me| me.look_soon()));
            let me = Rc::downgrade(self);
            adj.connect_value_changed(move |_| me.upgrade().into_iter().for_each(|me| me.look_soon()));
        }
        // What comes back on screen is new to the eye.
        let me = Rc::downgrade(self);
        self.root.connect_map(move |_| {
            let Some(me) = me.upgrade() else { return };
            for q in me.lines.borrow().iter().filter_map(|l| l.question.as_ref()) {
                q.hold.replace(Hold::new(Instant::now()));
                q.buttons.set_sensitive(false);
            }
            for a in me.lines.borrow().iter().filter_map(|l| l.answers.as_ref()) {
                a.hold.replace(Hold::new(Instant::now()));
                a.buttons.set_sensitive(false);
            }
            me.look_soon();
        });
    }

    fn make(self: &Rc<Self>, app: &Rc<App>, row: &Row) -> Rc<Line> {
        let mark = gtk::Box::builder().valign(gtk::Align::Start).margin_top(6).build();
        mark.add_css_class("dot");
        match row.kind {
            Kind::Approval | Kind::NotSent | Kind::Question | Kind::Reminder | Kind::Unknown => mark.add_css_class("warn"),
            Kind::Failed => mark.add_css_class("bad"),
            Kind::Working => mark.add_css_class("live"),
            Kind::Done => mark.add_css_class("unread"),
            Kind::Snoozed => {
                mark.remove_css_class("dot");
                mark.set_margin_top(2);
                let i = icons::image("clock");
                i.add_css_class("chat-kind");
                mark.append(&i);
            }
        }
        let title = one_line(if matches!(row.kind, Kind::Working | Kind::Snoozed) { &["plain"] } else { &["strong"] });
        title.set_hexpand(true);
        let time = gtk::Label::new(None);
        time.add_css_class("chat-time");
        let second = one_line(&["small", if row.kind == Kind::Failed { "error-text" } else { "dim" }]);
        if matches!(row.kind, Kind::Question | Kind::Reminder) {
            // The whole question or reminder: nothing else says it here.
            second.set_ellipsize(pango::EllipsizeMode::None);
            second.set_wrap(true);
            second.set_wrap_mode(pango::WrapMode::WordChar);
            second.remove_css_class("dim");
        }
        let top = gtk::Box::builder().spacing(8).build();
        top.append(&title);
        top.append(&time);
        let words = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(2).hexpand(true).build();
        words.append(&top);
        words.append(&second);
        let inner = gtk::Box::builder().spacing(12).build();
        inner.append(&mark);
        inner.append(&words);
        let open = gtk::Button::builder().child(&inner).hexpand(true).build();
        open.add_css_class("inbox-row");
        let go = |b: &gtk::Button| {
            let (weak, chat, session) = (Rc::downgrade(app), row.chat.clone(), row.session.clone());
            b.connect_clicked(move |_| {
                if let Some(app) = weak.upgrade() {
                    app.open_chat_in(&chat, Some(session.as_str()).filter(|s| !s.is_empty()), true);
                }
            });
        };
        go(&open);
        let tools = gtk::Box::builder().build();
        if row.kind.can_snooze() {
            tools.append(&self.snooze_button(app, &row.chat));
        }
        if row.kind.can_wake() {
            let wake = tool("clock", "Wake");
            let (weak, chat) = (Rc::downgrade(app), row.chat.clone());
            wake.connect_clicked(move |_| weak.upgrade().into_iter().for_each(|app| app.wake_chat(&chat)));
            tools.append(&wake);
        }
        if row.kind.can_settle() {
            let settle = tool("check", "Settle");
            let (weak, chat) = (Rc::downgrade(app), row.chat.clone());
            settle.connect_clicked(move |_| weak.upgrade().into_iter().for_each(|app| app.put_away(&chat, None)));
            tools.append(&settle);
        }
        let head = gtk::Box::builder().spacing(4).build();
        tools.set_margin_end(8);
        head.append(&open);
        head.append(&tools);
        let root = gtk::Box::builder().orientation(gtk::Orientation::Vertical).overflow(gtk::Overflow::Hidden).build();
        root.add_css_class("inbox-part");
        root.append(&head);
        let below = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(6).margin_start(36).margin_end(16).margin_bottom(14).build();
        let question = row.asked.as_ref().map(|asked| self.question(row, asked, &below, &go));
        let answers = row.question.as_ref().map(|q| self.answers(app, row, q, &below));
        if row.kind == Kind::Unknown {
            let b = pill("Open", false);
            b.set_halign(gtk::Align::Start);
            go(&b);
            below.append(&b);
        }
        if below.first_child().is_some() {
            root.append(&below);
        }
        let line = Rc::new(Line { row: RefCell::new(row.clone()), root, open, title, second, time, tools, question, answers });
        line.say(row.clone());
        line
    }

    fn question(self: &Rc<Self>, row: &Row, asked: &Asked, below: &gtk::Box, go: &dyn Fn(&gtk::Button)) -> Question {
        let text = gtk::Label::builder().label(asked.shown()).xalign(0.0).yalign(0.0).hexpand(true).wrap(true).wrap_mode(pango::WrapMode::Char).build();
        text.add_css_class("mono");
        text.add_css_class("approval-text");
        let frame = gtk::Box::builder().visible(!asked.detail.is_empty()).build();
        frame.add_css_class("approval-box");
        frame.append(&text);
        let (over, fade) = super::blocks::going_on(&frame);
        let hint = label("", &["small", "dim"]);
        let buttons = gtk::Box::builder().spacing(8).margin_top(4).sensitive(false).build();
        let (deny, allow, read) = (pill("Deny", false), pill("Allow", true), pill("Open", false));
        let always = pill(connector::ALWAYS, false);
        for (b, yes, for_good) in [(&deny, false, false), (&allow, true, false), (&always, true, true)] {
            let (me, key) = (Rc::downgrade(self), row.key.clone());
            b.connect_clicked(move |_| me.upgrade().into_iter().for_each(|me| me.pressed(&key, yes, for_good)));
        }
        go(&read);
        for b in [&deny, &always, &allow, &read] {
            buttons.append(b);
        }
        if asked.connector.as_ref().is_some_and(|c| c.destructive) {
            below.append(&label(connector::DELETES, &["warning-text"]));
        }
        below.append(&over);
        below.append(&hint);
        if row.expired {
            below.append(&label("Expired", &["dim"]));
        } else {
            below.append(&buttons);
        }
        let q = Question { asked: asked.clone(), text, fade, hint, buttons, allow, always, read, below: Cell::new(-2), hold: RefCell::new(Hold::new(Instant::now())) };
        q.set_below(-1);
        q
    }

    /// The answers, one under the other, and "Something else": the chat with its message box.
    fn answers(self: &Rc<Self>, app: &Rc<App>, row: &Row, q: &hearth_core::questions::Question, below: &gtk::Box) -> Answers {
        let buttons = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(8).margin_top(4).sensitive(false).build();
        for label in &q.answers {
            let words = gtk::Label::builder().label(visible(label)).wrap(true).wrap_mode(pango::WrapMode::WordChar).justify(gtk::Justification::Center).margin_top(6).margin_bottom(6).build();
            let b = gtk::Button::builder().child(&words).build();
            b.add_css_class("pill");
            b.add_css_class("outline");
            b.update_property(&[gtk::accessible::Property::Label(&visible(label))]);
            let (weak, id, label) = (Rc::downgrade(app), q.id.clone(), label.clone());
            b.connect_clicked(move |_| weak.upgrade().into_iter().for_each(|app| app.answer_question(&id, &label, None)));
            buttons.append(&b);
        }
        let other = gtk::Button::builder().label(hearth_core::questions::ELSE).build();
        other.add_css_class("pill");
        other.add_css_class("outline");
        let (weak, chat, session) = (Rc::downgrade(app), row.chat.clone(), row.session.clone());
        other.connect_clicked(move |_| {
            if let Some(app) = weak.upgrade() {
                app.open_chat_in(&chat, Some(session.as_str()).filter(|s| !s.is_empty()), true);
            }
        });
        buttons.append(&other);
        buttons.set_size_request(220, -1);
        let clamp = adw::Clamp::builder().unit(adw::LengthUnit::Px).maximum_size(420).tightening_threshold(420).child(&buttons).build();
        // At the start of the line, not in its middle, and as wide as the longest answer.
        let line = gtk::Box::builder().build();
        line.append(&clamp);
        below.append(&line);
        Answers { buttons, hold: RefCell::new(Hold::new(Instant::now())) }
    }

    fn snooze_button(self: &Rc<Self>, app: &Rc<App>, chat: &str) -> gtk::MenuButton {
        let b = icons::menu_button("clock", "Snooze");
        b.set_valign(gtk::Align::Start);
        b.set_margin_top(4);
        let (weak, chat) = (Rc::downgrade(app), chat.to_owned());
        // The times are worked out when they are asked for.
        b.set_create_popup_func(move |b| {
            let choices = inbox::snooze_choices(super::shell::clock().0, &offset_at);
            let list = gtk::ListBox::builder().selection_mode(gtk::SelectionMode::None).build();
            super::group::one_stop(&list);
            list.add_css_class("models");
            for c in &choices {
                let line = gtk::Box::builder().spacing(24).width_request(200).build();
                line.append(&gtk::Label::builder().label(c.label).xalign(0.0).hexpand(true).build());
                let at = gtk::Label::new(Some(&c.at));
                at.add_css_class("chat-time");
                line.append(&at);
                list.append(&gtk::ListBoxRow::builder().child(&line).build());
            }
            let pop = gtk::Popover::builder().child(&scaled(&list)).has_arrow(false).build();
            pop.add_css_class("picker");
            let (weak, chat, shown) = (weak.clone(), chat.clone(), pop.downgrade());
            list.connect_row_activated(move |_, row| {
                shown.upgrade().into_iter().for_each(|p| p.popdown());
                let (weak, chat, until) = (weak.clone(), chat.clone(), choices[row.index().max(0) as usize].until);
                // Once the popover is down: its row goes with it.
                glib::idle_add_local_once(move || weak.upgrade().into_iter().for_each(|app| app.put_away(&chat, Some(until))));
            });
            b.set_popover(Some(&pop));
        });
        b
    }

    /// Draws what is known. A row that stays keeps its widgets, and so the keyboard.
    pub fn show(self: &Rc<Self>, app: &Rc<App>, state: &Inbox, entries: Vec<Entry>) {
        let online = !state.offline;
        self.online.set(online);
        self.offline.set_visible(!online && state.list.is_some());
        let trouble = state.list.is_none() && state.asked && !online;
        self.quiet.set_label(if trouble { inbox::OFFLINE } else { "Nothing waiting" });
        self.quiet.set_visible(trouble || (state.list.is_some() && entries.is_empty()));
        self.retry.set_visible(trouble);
        self.ring.set_visible(state.list.is_none() && !trouble);

        let focus = gtk::prelude::GtkWindowExt::focus(&app.window);
        let old = self.lines.borrow().clone();
        let had = focus.and_then(|f| old.iter().position(|l| f.is_ancestor(&l.root)));
        let mut lines = Vec::new();
        let mut widgets: Vec<gtk::Widget> = Vec::new();
        for entry in entries {
            match entry {
                Entry::Head(text) => {
                    let head = label(&text, &["group-title", "inbox-head"]);
                    head.set_margin_top(16);
                    widgets.push(head.upcast());
                }
                Entry::Line(row) => {
                    let line = match old.iter().find(|l| l.row.borrow().key == row.key && l.same_make(&row)) {
                        Some(line) => {
                            line.say(*row);
                            line.clone()
                        }
                        None => self.make(app, &row),
                    };
                    line.tools.set_sensitive(online);
                    widgets.push(line.root.clone().upcast());
                    lines.push(line);
                }
                Entry::More => {
                    let more = gtk::Button::builder().child(&group::value_line("More", "", &gtk::Label::new(None), false)).build();
                    more.add_css_class("inbox-row");
                    more.add_css_class("inbox-part");
                    let app2 = Rc::downgrade(app);
                    more.connect_clicked(move |_| {
                        let Some(app) = app2.upgrade() else { return };
                        app.shell.root.set_show_sidebar(true);
                        app.shell.focus_list();
                    });
                    widgets.push(more.upcast());
                }
            }
        }
        // Each section is a group. Its rows stay in one flat list, so that a row can move from one
        // section to the next and keep its widgets.
        for (i, w) in widgets.iter().enumerate() {
            let ends = widgets.get(i + 1).is_none_or(|next| next.has_css_class("inbox-head"));
            if ends {
                w.add_css_class("ends");
            } else {
                w.remove_css_class("ends");
            }
        }
        let mut child = self.list.first_child();
        while let Some(w) = child {
            child = w.next_sibling();
            if !widgets.contains(&w) {
                self.list.remove(&w);
            }
        }
        let mut before: Option<gtk::Widget> = None;
        for w in widgets {
            if w.parent().is_none() {
                self.list.insert_child_after(&w, before.as_ref());
            } else if w.prev_sibling() != before {
                self.list.reorder_child_after(&w, before.as_ref());
            }
            before = Some(w);
        }
        // The row with the keyboard is gone: the one in its place has it.
        let gone = had.filter(|i| !lines.iter().any(|l| Rc::ptr_eq(l, &old[*i])));
        if let Some(line) = gone.and_then(|i| lines.get(i).or(lines.last())) {
            line.open.grab_focus();
        }
        self.lines.replace(lines);

        let said = state.held.as_ref().map(|h| h.label.as_str()).or(state.note.as_deref());
        self.bar_text.set_label(said.unwrap_or_default());
        self.undo.set_visible(state.held.is_some() || state.allowed.is_some());
        self.bar.set_visible(said.is_some());
        self.look_soon();
    }

    /// Puts the keyboard on the first row.
    pub fn focus(&self) {
        if let Some(line) = self.lines.borrow().first().cloned() {
            line.open.grab_focus();
        }
    }

    /// Once the page is laid out: how much of each question is on screen, and whether its
    /// buttons now lie somewhere else.
    fn look_soon(self: &Rc<Self>) {
        if self.look_queued.replace(true) {
            return;
        }
        let me = Rc::downgrade(self);
        glib::idle_add_local_once(move || {
            let Some(me) = me.upgrade() else { return };
            me.look_queued.set(false);
            me.look();
        });
    }

    fn look(self: &Rc<Self>) {
        if !self.root.is_mapped() {
            return;
        }
        let now = Instant::now();
        let mut asleep = false;
        for line in self.lines.borrow().clone() {
            if let Some(a) = &line.answers {
                if let Some(at) = a.buttons.compute_point(&self.root, &gtk::graphene::Point::new(0.0, 0.0)) {
                    a.hold.borrow_mut().lies_at(at.y() * scale::drawn() as f32, now);
                }
                let awake = a.hold.borrow().takes_presses(now);
                asleep |= !awake;
                a.buttons.set_sensitive(awake && self.online.get() && !line.row.borrow().answering);
            }
            let Some(q) = &line.question else { continue };
            let Some(below) = self.below(q) else {
                asleep = true;
                continue;
            };
            if below != q.below.get() {
                q.set_below(below);
                q.hold.replace(Hold::new(now));
            }
            if let Some(at) = q.buttons.compute_point(&self.root, &gtk::graphene::Point::new(0.0, 0.0)) {
                q.hold.borrow_mut().lies_at(at.y() * scale::drawn() as f32, now);
            }
            let awake = q.hold.borrow().takes_presses(now);
            asleep |= !awake;
            q.buttons.set_sensitive(awake && self.online.get() && !line.row.borrow().answering);
        }
        if asleep {
            let me = Rc::downgrade(self);
            glib::timeout_add_local_once(GUARD + std::time::Duration::from_millis(5), move || me.upgrade().into_iter().for_each(|me| me.look()));
        }
    }

    /// How many lines of the text do not fit on the row, at the width it has now.
    fn below(&self, q: &Question) -> Option<i32> {
        let width = q.text.width();
        if width <= 0 {
            return None;
        }
        let lines = |text: &str, most: Option<i32>| {
            let layout = q.text.create_pango_layout(Some(text));
            layout.set_wrap(pango::WrapMode::Char);
            layout.set_width(width * pango::SCALE);
            if let Some(most) = most {
                layout.set_ellipsize(pango::EllipsizeMode::End);
                layout.set_height(-most);
            }
            layout.line_count()
        };
        let all = lines(&q.asked.shown(), None);
        if all <= inbox::LINES {
            return Some(0);
        }
        let (part, most) = q.asked.part();
        Some((all - lines(&part, Some(most))).max(1))
    }

    /// Deny or Allow of row `key`, or Allow for good.
    fn pressed(self: &Rc<Self>, key: &str, yes: bool, for_good: bool) {
        let line = self.lines.borrow().iter().find(|l| l.row.borrow().key == key).cloned();
        let (Some(line), Some(app)) = (line, self.app.borrow().upgrade()) else { return };
        let Some(q) = &line.question else { return };
        if yes && !inbox::may_allow(&q.asked) {
            return;
        }
        app.answer_inbox(key, &q.asked, yes, for_good);
    }

    /// The rows as drawn (dev walk): the key, and whether a question shows its whole text.
    pub fn drawn(&self) -> Vec<(String, Option<bool>)> {
        self.lines.borrow().iter().map(|l| (l.row.borrow().key.clone(), l.question.as_ref().map(|q| q.below.get() == 0))).collect()
    }

    /// The widgets of one row (dev walk).
    pub fn line(&self, key: &str) -> Option<gtk::Widget> {
        self.lines.borrow().iter().find(|l| l.row.borrow().key == key).map(|l| l.root.clone().upcast())
    }

    /// What the bar at the bottom says (dev walk).
    pub fn said(&self) -> Option<String> {
        self.bar.is_visible().then(|| self.bar_text.label().to_string())
    }
}

impl Question {
    fn set_below(&self, below: i32) {
        self.below.set(below);
        let (text, lines) = if below == 0 { (self.asked.shown(), -1) } else { self.asked.part() };
        self.text.set_label(&text);
        self.text.set_lines(lines);
        self.text.set_ellipsize(if below == 0 { pango::EllipsizeMode::None } else { pango::EllipsizeMode::End });
        let may = inbox::may_allow(&self.asked);
        let says = if self.asked.truncated { Some(inbox::PART_HINT.to_owned()) } else { more(below) };
        self.fade.set_visible(below > 0);
        self.hint.set_visible(says.is_some());
        self.hint.set_label(&says.unwrap_or_default());
        self.allow.set_visible(may);
        self.always.set_visible(may && self.asked.connector.as_ref().is_some_and(|c| c.may_always()));
        self.read.set_visible(!may || below > 0);
    }
}

async fn send(api: Api, h: Held) -> Option<String> {
    let done = api.put_away(&h.profile, &h.chat, h.until.map(Some)).await;
    done.err().map(|_| if h.until.is_none() { "Couldn’t settle that" } else { "Couldn’t snooze that" }.to_owned())
}

impl App {
    fn with_inbox<T>(&self, f: impl FnOnce(&mut Inbox) -> T) -> Option<T> {
        self.session.borrow_mut().as_mut().filter(|s| s.features.inbox).map(|s| f(&mut s.inbox))
    }

    /// Ctrl+I, or the row on top of the chats.
    pub fn show_inbox(self: &Rc<Self>) {
        if !self.features().inbox {
            return;
        }
        self.end_search();
        self.set_view(View::Inbox);
        self.show_chats();
        self.shell.close_drawer();
        self.shell.inbox.focus();
        self.request_inbox();
    }

    /// Draws the page, when it is on screen, and again when a time on it is due.
    pub(super) fn draw_inbox(self: &Rc<Self>) {
        let (state, entries) = {
            let session = self.session.borrow();
            let Some(s) = session.as_ref().filter(|s| s.view == View::Inbox) else { return };
            let now = super::shell::clock().0;
            (s.inbox.clone(), s.inbox.entries(s.inbox.rows(&s.not_sent, now, &offset_at)))
        };
        let counting = entries.iter().any(|e| matches!(e, Entry::Line(r) if r.kind == Kind::Approval));
        self.shell.inbox.show(self, &state, entries);
        if !self.inbox_ticks.replace(true) {
            let weak = Rc::downgrade(self);
            glib::timeout_add_local_once(std::time::Duration::from_secs(if counting { 1 } else { 30 }), move || {
                if let Some(app) = weak.upgrade() {
                    app.inbox_ticks.set(false);
                    app.draw_inbox();
                }
            });
        }
    }

    /// The connection came or went. Without one nothing on the page can be done.
    pub(super) fn inbox_link(self: &Rc<Self>, state: &LinkState) {
        let off = matches!(state, LinkState::Offline);
        self.with_inbox(|b| {
            if off || (!state.is_online() && b.list.is_some()) {
                b.read_failed();
            }
        });
        self.draw_inbox();
    }

    /// `inbox.changed`, or a chat of this profile changed: a burst of them is one look.
    pub(super) fn inbox_pushed(self: &Rc<Self>, frame: &serde_json::Value) {
        let before = self.with_inbox(|b| b.others.clone());
        if self.with_inbox(|b| b.changed(frame)) == Some(true) {
            self.request_inbox();
        } else if self.with_inbox(|b| b.others.clone()) != before {
            self.mark_profiles();
        }
    }

    pub(super) fn inbox_news(self: &Rc<Self>, frame: &serde_json::Value) {
        let Some(chat) = frame.val_at("chat").and_then(ChatSummary::from_json) else { return };
        let here = self.with_inbox(|b| {
            b.news(&chat);
            b.profile == chat.profile
        });
        if here == Some(true) {
            self.request_inbox();
        }
    }

    pub(super) fn request_inbox(self: &Rc<Self>) {
        if !self.features().inbox || self.inbox_queued.replace(true) {
            return;
        }
        let (weak, generation) = (Rc::downgrade(self), self.generation());
        glib::timeout_add_local_once(std::time::Duration::from_millis(120), move || {
            let Some(app) = weak.upgrade() else { return };
            app.inbox_queued.set(false);
            glib::spawn_future_local(async move { app.read_inbox(generation).await });
        });
    }

    /// Reads the list. An answer that comes after one asked for later is dropped.
    pub(super) async fn read_inbox(self: &Rc<Self>, generation: u64) {
        if self.generation() != generation || !self.features().inbox {
            return;
        }
        let Some((api, profile, _)) = self.place() else { return };
        let number = self.inbox_asked.get() + 1;
        self.inbox_asked.set(number);
        let asked = profile.clone();
        let got = rt::net(async move { api.inbox(&asked).await }).await;
        if self.generation() != generation || !self.shows_profile(&profile) || number < self.inbox_drawn.get() {
            return;
        }
        self.inbox_drawn.set(number);
        let now = super::shell::clock().0;
        if let Some(s) = self.session.borrow_mut().as_mut() {
            match got {
                Ok(list) => {
                    s.inbox.read(list, now);
                    s.inbox.questions(&s.questions);
                }
                Err(_) => s.inbox.read_failed(),
            }
            let waiting = s.hub.not_sent();
            s.not_sent = s.chats.iter().filter(|c| waiting.contains(&c.id)).map(|c| (c.id.clone(), c.display_title())).collect();
        }
        self.show_chats();
    }

    /// Asks once whether another profile needs the person; pushes say it from then on.
    pub(super) fn ask_other_inboxes(self: &Rc<Self>) {
        let Some((api, others)) = self.session.borrow().as_ref().filter(|s| s.features.inbox).map(|s| (s.api.clone(), s.profiles.iter().map(|p| p.id.clone()).filter(|p| *p != s.profile).collect::<Vec<_>>())) else { return };
        let (app, generation) = (self.clone(), self.generation());
        glib::spawn_future_local(async move {
            for other in others {
                let (api, asked) = (api.clone(), other.clone());
                let got = rt::net(async move { api.inbox(&asked).await }).await;
                if app.generation() != generation {
                    return;
                }
                if let Ok(list) = got {
                    app.with_inbox(|b| b.other_needs(&other, list.counts));
                }
            }
            app.mark_profiles();
        });
    }

    /// Settles a chat (`None`) or snoozes it. It leaves the list now; the call goes when Undo has gone.
    pub fn put_away(self: &Rc<Self>, chat: &str, until: Option<i64>) {
        let label = inbox::held_label(until, super::shell::clock().0, &offset_at);
        let Some(before) = self.with_inbox(|b| b.put(chat, until, label)).flatten() else { return };
        if let Some(h) = before {
            self.send_held(h);
        }
        self.show_chats();
        let serial = self.held_serial.get() + 1;
        self.held_serial.set(serial);
        let weak = Rc::downgrade(self);
        glib::timeout_add_local_once(inbox::HOLD, move || {
            if let Some(app) = weak.upgrade().filter(|a| a.held_serial.get() == serial) {
                app.flush_inbox();
            }
        });
    }

    /// "Always allowed: send", with Undo for as long as a settle has it.
    fn say_always(self: &Rc<Self>, tool: connector::Ask) {
        self.flush_inbox();
        let said = tool.always_said();
        self.with_inbox(|b| (b.note, b.allowed) = (Some(said.clone()), Some(tool.clone())));
        self.draw_inbox();
        let weak = Rc::downgrade(self);
        glib::timeout_add_local_once(inbox::HOLD, move || {
            let Some(app) = weak.upgrade() else { return };
            app.with_inbox(|b| {
                if b.allowed.as_ref() == Some(&tool) {
                    b.allowed = None;
                    b.note.take_if(|n| *n == said);
                }
            });
            app.draw_inbox();
        });
    }

    /// The tool asks again. The question that was answered stays answered.
    fn undo_always(self: &Rc<Self>, tool: connector::Ask) {
        self.with_inbox(|b| b.note = None);
        self.draw_inbox();
        let Some((api, profile, _)) = self.place() else { return };
        let (app, generation) = (self.clone(), self.generation());
        glib::spawn_future_local(async move {
            let done = rt::net(async move { api.set_always(&profile, &tool, false).await }).await;
            if app.generation() == generation && done.is_err() {
                app.inbox_says(Some(connector::STILL_ALWAYS.to_owned()));
            }
        });
    }

    /// Undo: puts the row back, or lets a tool ask again. True when there was something.
    pub fn undo_put_away(self: &Rc<Self>) -> bool {
        let tool = if self.shows(&View::Inbox) { self.with_inbox(|b| b.allowed.take()).flatten() } else { None };
        if let Some(tool) = tool {
            self.undo_always(tool);
            return true;
        }
        let was = self.shows(&View::Inbox) && self.with_inbox(|b| b.held.is_some()) == Some(true);
        if was {
            self.with_inbox(|b| b.undo());
            self.show_chats();
            self.shell.inbox.focus();
        }
        was
    }

    /// The wait is over, or the page is left: what is held goes to the server.
    pub(super) fn flush_inbox(self: &Rc<Self>) {
        if let Some(h) = self.with_inbox(|b| b.take()).flatten() {
            self.send_held(h);
            self.draw_inbox();
        }
    }

    /// The same when the session ends or the window closes, which waits for it a moment.
    pub(super) fn flush_inbox_last(&self, wait: bool) {
        let api = self.session.borrow().as_ref().map(|s| s.api.clone());
        let (Some(api), Some(h)) = (api, self.with_inbox(|b| b.take()).flatten()) else { return };
        let sent = rt::handle().spawn(send(api, h));
        if wait {
            let _ = rt::handle().block_on(async { tokio::time::timeout(std::time::Duration::from_millis(1500), sent).await });
        }
    }

    fn send_held(self: &Rc<Self>, h: Held) {
        let Some(api) = self.session.borrow().as_ref().map(|s| s.api.clone()) else { return };
        let (app, generation) = (self.clone(), self.generation());
        glib::spawn_future_local(async move {
            let sent = h.clone();
            let problem = rt::net(async move { send(api, sent).await }).await;
            // The row comes back only when the list, read again, still has it.
            app.read_inbox(generation).await;
            if app.generation() == generation {
                app.with_inbox(|b| b.sent(&h, None));
                app.inbox_says(problem);
            }
        });
    }

    pub fn wake_chat(self: &Rc<Self>, chat: &str) {
        let Some((api, profile, _)) = self.place() else { return };
        let (app, generation, chat) = (self.clone(), self.generation(), chat.to_owned());
        glib::spawn_future_local(async move {
            let done = rt::net(async move { api.put_away(&profile, &chat, Some(None)).await }).await;
            app.read_inbox(generation).await;
            if app.generation() == generation {
                app.inbox_says(done.err().map(|_| "Couldn’t wake that".to_owned()));
            }
        });
    }

    /// One short line about something that did not work, for a moment.
    pub(super) fn inbox_says(self: &Rc<Self>, what: Option<String>) {
        if let Some(what) = what {
            if !self.shows(&View::Inbox) {
                self.shell.pane.show_notice(&what);
            } else {
                self.with_inbox(|b| (b.note, b.allowed) = (Some(what.clone()), None));
                let weak = Rc::downgrade(self);
                glib::timeout_add_local_once(std::time::Duration::from_millis(2200), move || {
                    let Some(app) = weak.upgrade() else { return };
                    app.with_inbox(|b| b.note.take_if(|n| *n == what));
                    app.draw_inbox();
                });
            }
        }
        self.show_chats();
    }

    /// Answers the approval of row `key`, as it was `seen`. `for_good`: the server is told first
    /// that this tool may always run; when it refuses, nothing is answered.
    pub fn answer_inbox(self: &Rc<Self>, key: &str, seen: &Asked, allow: bool, for_good: bool) {
        let tool = seen.connector.clone().filter(|c| for_good && c.may_always());
        if for_good && tool.is_none() {
            return;
        }
        let now = super::shell::clock().0;
        let id = self.with_inbox(|b| b.answer(key, seen, now)).flatten();
        self.draw_inbox();
        let (Some(id), Some((api, profile, _))) = (id, self.place()) else { return };
        let (app, generation, key) = (self.clone(), self.generation(), key.to_owned());
        glib::spawn_future_local(async move {
            if let Some(tool) = tool {
                let (api, asked, at) = (api.clone(), tool.clone(), profile.clone());
                let told = rt::net(async move { api.set_always(&at, &asked, true).await }).await;
                if app.generation() != generation {
                    return;
                }
                if told.is_err() {
                    app.with_inbox(|b| b.answered(&key, Err(connector::NOT_ALWAYS.to_owned())));
                    return app.inbox_says(Some(connector::NOT_ALWAYS.to_owned()));
                }
                app.say_always(tool);
            }
            let done = rt::net(async move { api.answer_approval(&id, allow).await }).await;
            if app.generation() != generation {
                return;
            }
            let problem = done.as_ref().err().map(|e| e.plain());
            app.with_inbox(|b| b.answered(&key, done.map_err(|e| e.plain())));
            app.inbox_says(problem);
            app.request_inbox();
        });
    }

    /// The open chat is being looked at: it is not unread any more, here and on the phone.
    pub(super) fn read_open(self: &Rc<Self>) {
        let open = self.session.borrow().as_ref().and_then(|s| {
            let chat = s.chats.iter().find(|c| s.open_id.as_deref() == Some(c.id.as_str()) && (c.unread || c.reminder.is_some()))?;
            Some((s.api.clone(), chat.id.clone(), chat.session_id.clone()))
        });
        let Some((api, id, _)) = open.filter(|(_, _, session)| self.looking_at(session)) else { return };
        if let Some(chat) = self.session.borrow_mut().as_mut().and_then(|s| s.chats.iter_mut().find(|c| c.id == id)) {
            (chat.unread, chat.reminder) = (false, None);
        }
        self.show_chats();
        rt::handle().spawn(async move { api.mark_read(&id).await });
    }
}
