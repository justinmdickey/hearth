//! Find in chat: the bar in the place of the chat's name, the marks on the words, and the way to
//! the match. What counts as a match, and what a message says, is `hearth_core::find`.

use std::cell::{Cell, RefCell};
use std::collections::{HashMap, HashSet};
use std::ops::Range;
use std::rc::Rc;
use std::sync::Arc;
use std::time::{Duration, Instant};

use adw::prelude::*;
use gtk::{gdk, gio, glib, graphene, pango};

use hearth_core::chat::Source;
use hearth_core::find::{self as core, Found, Line, Older, Query};
use hearth_core::transcript::{Block, ItemRef};

use super::chat_pane::{ChatPane, RowSpec};
use super::icons;
use super::rich_draw::colors;
use super::rich_pick::drawn_words;

/// How strongly the match we are at is coloured, and the others.
const HERE: f32 = 0.5;
const OTHER: f32 = 0.2;
/// The room between a match that was gone to and the top of the page, and its end, where "Jump to
/// latest" stands.
const ABOVE: f32 = 24.0;
const BELOW: f32 = 64.0;
/// While an answer comes in, its words are looked through this often.
const PAUSE: Duration = Duration::from_millis(150);
/// The rest of the chat has to be here after this long.
const WAITS: Duration = Duration::from_secs(10);
/// The frames a match may take to be laid out.
const FRAMES: u32 = 60;

/// The words that are marked in a label; `true` where we are.
type Marks = Vec<(Range<usize>, bool)>;

thread_local! {
    static MARKED: RefCell<Vec<(glib::WeakRef<gtk::Label>, Marks)>> = const { RefCell::new(Vec::new()) };
}

/// What is marked in `l`, to be drawn with whatever else is.
pub fn marks_of(l: &gtk::Label) -> pango::AttrList {
    let list = pango::AttrList::new();
    MARKED.with_borrow(|all| {
        let Some((_, marks)) = all.iter().find(|(w, _)| w.upgrade().as_ref() == Some(l)) else { return };
        let c = colors().accent;
        let part = |v: f32| (v * 65535.0) as u16;
        for (r, here) in marks {
            let mut color = pango::AttrColor::new_background(part(c.red()), part(c.green()), part(c.blue()));
            let mut alpha = pango::AttrInt::new_background_alpha(part(if *here { HERE } else { OTHER }));
            for a in [&mut color as &mut pango::Attribute, &mut alpha] {
                a.set_start_index(r.start as u32);
                a.set_end_index(r.end as u32);
            }
            list.insert(color);
            list.insert(alpha);
        }
    });
    list
}

/// Marks these labels and no others.
fn mark(new: Vec<(gtk::Label, Marks)>) {
    let old = MARKED.take();
    let same = |l: &gtk::Label, marks: &Marks| old.iter().any(|(w, m)| m == marks && w.upgrade().as_ref() == Some(l));
    let mut changed: Vec<gtk::Label> = new.iter().filter(|(l, m)| !same(l, m)).map(|(l, _)| l.clone()).collect();
    changed.extend(old.iter().filter_map(|(w, _)| w.upgrade()).filter(|l| !new.iter().any(|(n, _)| n == l)));
    MARKED.set(new.into_iter().map(|(l, m)| (l.downgrade(), m)).collect());
    changed.iter().for_each(|l| l.set_attributes(Some(&marks_of(l))));
}

/// Something that is searched.
enum Words {
    Item(ItemRef),
    Said(String),
}

/// A row of an earlier part of the chat: its session, and its key in there.
fn part_key(session: &str, key: &str) -> String {
    format!("{session}\n{key}")
}

fn key_of(spec: &RowSpec) -> Option<String> {
    match spec {
        RowSpec::Item(i) => Some(i.key.clone()),
        RowSpec::Out(o) => Some(format!("out {}", o.id)),
        RowSpec::Queued(text) => Some(format!("queued {text}")),
        _ => None,
    }
}

fn is_said(i: &ItemRef) -> bool {
    matches!(i.block, Block::User { .. } | Block::Text { .. })
}

fn words(of: &Words) -> Vec<String> {
    match of {
        Words::Said(text) => core::said(text),
        Words::Item(i) => match &i.block {
            Block::User { text, .. } => core::said(text),
            Block::Text { text, .. } => core::words(text),
            _ => Vec::new(),
        },
    }
}

/// What each row says, with the item it was read from: an answer that did not change is not read
/// again.
type Known = HashMap<String, (Option<ItemRef>, Arc<Vec<String>>)>;

pub struct Find {
    /// The chat's name, or the bar.
    pub root: gtk::Stack,
    entry: gtk::Entry,
    said: gtk::Label,
    older: gtk::Button,
    newer: gtk::Button,
    shut: gtk::Button,
    open: Cell<bool>,
    /// We are at a match: the page does not run on to its end.
    holds: Cell<bool>,
    query: RefCell<Query>,
    /// What `found` is for.
    of: RefCell<Query>,
    found: RefCell<Found>,
    known: RefCell<Known>,
    looking: Cell<bool>,
    again: Cell<bool>,
    painting: Cell<bool>,
    /// Counts what was gone to.
    way: Cell<u64>,
    /// The match that is drawn as something other than text, marked as a whole.
    whole: RefCell<Option<gtk::Widget>>,
    /// The earlier parts, by session: `None` for one that could not be read.
    parts: RefCell<HashMap<String, Option<Vec<ItemRef>>>>,
    asked: RefCell<HashSet<String>>,
    online: Cell<bool>,
    since: Cell<Option<Instant>>,
    /// Goes up when the search ends.
    turn: Cell<u64>,
}

impl Find {
    /// `beside`: what stands beside the title, and makes room for the bar.
    pub fn new(title: &impl IsA<gtk::Widget>, beside: [&gtk::Box; 2]) -> Find {
        let entry = gtk::Entry::builder().placeholder_text("Find in chat").width_chars(5).max_width_chars(28).build();
        entry.add_css_class("find-field");
        entry.update_property(&[gtk::accessible::Property::Label("Find in chat")]);
        let said = gtk::Label::builder().hexpand(true).xalign(0.0).width_chars(9).ellipsize(pango::EllipsizeMode::End).single_line_mode(true).css_classes(["small", "dim", "nums"]).build();
        let (older, newer, shut) = (icons::button("chevron-up", "Older match"), icons::button("chevron-down", "Newer match"), icons::button("close", "Close search"));
        for (b, keys) in [(&older, "Older match (Enter)"), (&newer, "Newer match (Shift+Enter)"), (&shut, "Close search (Esc)")] {
            b.set_tooltip_text(Some(keys));
            b.set_valign(gtk::Align::Center);
        }
        let bar = gtk::Box::builder().spacing(2).valign(gtk::Align::Center).build();
        bar.append(&entry);
        said.set_margin_start(4);
        said.set_margin_end(0);
        [said.upcast_ref::<gtk::Widget>(), older.upcast_ref(), newer.upcast_ref(), shut.upcast_ref()].into_iter().for_each(|w| bar.append(w));
        let bar = adw::Clamp::builder().unit(adw::LengthUnit::Px).maximum_size(620).tightening_threshold(620).hexpand(true).child(&bar).build();
        let root = gtk::Stack::builder().hhomogeneous(false).vhomogeneous(true).build();
        root.add_named(title, Some("title"));
        root.add_named(&bar, Some("find"));
        root.set_visible_child_name("title");
        for b in beside {
            let b = b.downgrade();
            root.connect_visible_child_name_notify(move |r| {
                b.upgrade().iter().for_each(|b| b.set_visible(r.visible_child_name().as_deref() == Some("title")));
            });
        }
        Find {
            root,
            entry,
            said,
            older,
            newer,
            shut,
            open: Cell::default(),
            holds: Cell::default(),
            query: RefCell::default(),
            of: RefCell::default(),
            found: RefCell::default(),
            known: RefCell::default(),
            looking: Cell::default(),
            again: Cell::default(),
            painting: Cell::default(),
            way: Cell::default(),
            whole: RefCell::default(),
            parts: RefCell::default(),
            asked: RefCell::default(),
            online: Cell::default(),
            since: Cell::default(),
            turn: Cell::default(),
        }
    }

    /// Types into the field (dev walk).
    pub fn set_words(&self, words: &str) {
        self.entry.set_text(words);
    }

    pub fn wire(pane: &Rc<ChatPane>) {
        let me = &pane.find;
        let weak = Rc::downgrade(pane);
        me.entry.connect_changed(move |e| {
            let Some(pane) = weak.upgrade() else { return };
            pane.find.query.replace(Query::new(&e.text()));
            pane.find.say(&pane);
            pane.find.look(&pane);
        });
        // Enter goes on to the match before, as the arrow up does.
        let keys = gtk::EventControllerKey::new();
        keys.set_propagation_phase(gtk::PropagationPhase::Capture);
        let weak = Rc::downgrade(pane);
        keys.connect_key_pressed(move |_, key, _, mods| {
            if !matches!(key, gdk::Key::Return | gdk::Key::KP_Enter | gdk::Key::ISO_Enter) {
                return glib::Propagation::Proceed;
            }
            weak.upgrade().iter().for_each(|p| p.find.next(p, !mods.contains(gdk::ModifierType::SHIFT_MASK)));
            glib::Propagation::Stop
        });
        me.entry.add_controller(keys);
        for (b, up) in [(&me.older, true), (&me.newer, false)] {
            let weak = Rc::downgrade(pane);
            b.connect_clicked(move |_| weak.upgrade().iter().for_each(|p| p.find.next(p, up)));
        }
        let weak = Rc::downgrade(pane);
        me.shut.connect_clicked(move |_| weak.upgrade().iter().for_each(|p| p.find.close(p)));
    }

    pub fn is_open(&self) -> bool {
        self.open.get()
    }

    pub fn has_focus(&self) -> bool {
        let focus = self.root.root().and_then(|r| r.focus());
        self.open.get() && focus.is_some_and(|f| f.is_ancestor(&self.root))
    }

    /// At a match, the page stays there.
    pub fn holds(&self) -> bool {
        self.holds.get()
    }

    /// The person went on to the end of the chat.
    pub fn let_go(&self) {
        self.holds.set(false);
    }

    /// The bar, with the keyboard in its field.
    pub fn begin(&self, pane: &Rc<ChatPane>) {
        if pane.latest().is_none() {
            return;
        }
        if !self.open.replace(true) {
            self.since.set(Some(Instant::now()));
            self.root.set_visible_child_name("find");
            self.say(pane);
            self.look(pane);
            // What did not come by then is said not to have come.
            let (weak, turn) = (Rc::downgrade(pane), self.turn.get());
            glib::timeout_add_local_once(WAITS, move || {
                weak.upgrade().iter().filter(|p| p.find.turn.get() == turn).for_each(|p| p.find.say(p));
            });
        }
        self.entry.grab_focus();
    }

    /// Ends the search; the page stays where it is.
    pub fn close(&self, pane: &Rc<ChatPane>) {
        self.end(pane);
        pane.follow_again();
        pane.focus();
    }

    /// The same for a chat that is left.
    pub fn end(&self, _: &Rc<ChatPane>) {
        if !self.open.replace(false) {
            return;
        }
        self.turn.set(self.turn.get() + 1);
        self.way.set(self.way.get() + 1);
        self.holds.set(false);
        self.root.set_visible_child_name("title");
        self.entry.set_text("");
        self.said.set_label("");
        self.query.take();
        self.of.take();
        self.found.take();
        self.known.take();
        self.parts.take();
        self.asked.take();
        mark(Vec::new());
        self.mark_whole(None);
    }

    pub fn online(&self, pane: &Rc<ChatPane>, on: bool) {
        self.online.set(on);
        if self.open.get() {
            self.look(pane);
            self.say(pane);
        }
    }

    /// To the match before (`up`), or the one after.
    pub fn next(&self, pane: &Rc<ChatPane>, up: bool) {
        if !self.open.get() {
            return self.begin(pane);
        }
        if self.found.borrow().at.is_none() {
            return;
        }
        if up {
            self.found.borrow_mut().up();
        } else {
            self.found.borrow_mut().down();
        }
        self.say(pane);
        self.go(pane);
    }

    /// Whether the whole chat is looked through.
    fn older(&self, pane: &ChatPane) -> Older {
        let late = self.since.get().is_none_or(|t| t.elapsed() >= WAITS);
        let waits = if late { Older::Failed } else { Older::Searching };
        let saved = pane.latest().is_none_or(|v| v.source != Source::Server);
        if saved && self.online.get() {
            return waits;
        }
        let Some(parts) = pane.parts.earlier(&pane.chat_id()) else { return if saved { Older::Failed } else { waits } };
        let read = self.parts.borrow();
        if parts.iter().any(|p| matches!(read.get(p), Some(None))) {
            Older::Failed
        } else if parts.iter().any(|p| !read.contains_key(p)) {
            waits
        } else if saved {
            Older::Saved
        } else {
            Older::Done
        }
    }

    fn say(&self, pane: &Rc<ChatPane>) {
        if !self.open.get() {
            return;
        }
        let any = self.found.borrow().at.is_some();
        self.older.set_sensitive(any);
        self.newer.set_sensitive(any);
        // Nothing is said of words that were not looked for yet.
        let line = if *self.query.borrow() == *self.of.borrow() { core::line(&self.of.borrow(), &self.found.borrow(), self.older(pane)) } else { String::new() };
        if self.said.label() != line {
            self.said.set_label(&line);
            self.said.set_tooltip_text(Some(&line).filter(|l| l.len() > 16).map(|l| l.as_str()));
            if !line.is_empty() {
                self.entry.announce(&line, gtk::AccessibleAnnouncementPriority::Medium);
            }
        }
    }

    /// Reads the earlier parts of the chat, each once.
    fn read_parts(&self, pane: &Rc<ChatPane>) {
        for session in pane.parts.earlier(&pane.chat_id()).unwrap_or_default() {
            if !self.asked.borrow_mut().insert(session.clone()) {
                continue;
            }
            let (weak, turn) = (Rc::downgrade(pane), self.turn.get());
            let Some(pane) = weak.upgrade() else { return };
            glib::spawn_future_local(async move {
                let items = pane.parts.read(&session).await;
                if pane.find.turn.get() != turn {
                    return;
                }
                let items = items.map(|all| all.into_iter().filter(is_said).collect());
                pane.find.parts.borrow_mut().insert(session, items);
                pane.find.look(&pane);
            });
        }
    }

    /// Looks through the chat as it is now, beside the window's own work. Called for every change.
    pub fn look(&self, pane: &Rc<ChatPane>) {
        if !self.open.get() {
            return;
        }
        if self.looking.replace(true) {
            self.again.set(true);
            return;
        }
        self.read_parts(pane);
        let query = self.query.borrow().clone();
        let mut all: Vec<(String, Words)> = Vec::new();
        if !query.is_blank() {
            let parts = self.parts.borrow();
            for session in pane.parts.earlier(&pane.chat_id()).unwrap_or_default() {
                let items = parts.get(&session).cloned().flatten().unwrap_or_default();
                all.extend(items.into_iter().map(|i| (part_key(&session, &i.key), Words::Item(i))));
            }
            for spec in pane.all_rows() {
                let Some(key) = key_of(&spec) else { continue };
                match spec {
                    RowSpec::Item(i) if is_said(&i) => all.push((key, Words::Item(i))),
                    RowSpec::Out(o) => all.push((key, Words::Said(o.text))),
                    RowSpec::Queued(text) => all.push((key, Words::Said(text))),
                    _ => {}
                }
            }
        }
        let fresh = query != *self.of.borrow();
        let was = if fresh { Found::default() } else { self.found.borrow().clone() };
        let (before, turn, weak) = (self.known.borrow().clone(), self.turn.get(), Rc::downgrade(pane));
        glib::spawn_future_local(async move {
            let (q, from) = (query.clone(), was.clone());
            let done = gio::spawn_blocking(move || {
                let mut known = Known::with_capacity(all.len());
                let mut lines = Vec::with_capacity(all.len());
                for (key, of) in all {
                    let item = if let Words::Item(i) = &of { Some(i.clone()) } else { None };
                    let same = before.get(&key).filter(|(i, _)| i.is_some() && *i == item).map(|(_, w)| w.clone());
                    let pieces = same.unwrap_or_else(|| Arc::new(words(&of)));
                    lines.push(Line { key: key.clone(), pieces: pieces.to_vec() });
                    known.insert(key, (item, pieces));
                }
                (core::search(&lines, &q, &from), known)
            })
            .await;
            let Some(pane) = weak.upgrade() else { return };
            let me = &pane.find;
            me.looking.set(false);
            let again = me.again.replace(false);
            if let (Ok((found, known)), true) = (done, me.turn.get() == turn) {
                // Stepped on meanwhile: the place of now counts, so it is looked at once more.
                if !fresh && *me.found.borrow() != was {
                    return me.look(&pane);
                }
                me.arrived(&pane, query, found, known, fresh || was.at.is_none());
            }
            if again {
                let weak = Rc::downgrade(&pane);
                let wait = if *me.query.borrow() == *me.of.borrow() { PAUSE } else { Duration::ZERO };
                glib::timeout_add_local_once(wait, move || weak.upgrade().iter().for_each(|p| p.find.look(p)));
            }
        });
    }

    fn arrived(&self, pane: &Rc<ChatPane>, query: Query, found: Found, known: Known, goes: bool) {
        let any = found.at.is_some();
        self.of.replace(query);
        self.found.replace(found);
        self.known.replace(known);
        self.say(pane);
        if any && goes {
            return self.go(pane);
        }
        if !any && self.holds.replace(false) {
            self.way.set(self.way.get() + 1);
            pane.follow_again();
        }
        if self.holds.get() {
            pane.stay();
        }
        self.paint(pane);
    }

    // ---- the marks ----

    fn mark_whole(&self, new: Option<gtk::Widget>) {
        let mut whole = self.whole.borrow_mut();
        if *whole != new {
            whole.iter().for_each(|w| w.remove_css_class("found"));
            new.iter().for_each(|w| w.add_css_class("found"));
            *whole = new;
        }
    }

    pub fn paint_soon(&self, pane: &Rc<ChatPane>) {
        self.paint_in(pane, Duration::from_millis(30));
    }

    fn paint_in(&self, pane: &Rc<ChatPane>, wait: Duration) {
        if self.open.get() && !self.painting.replace(true) {
            let weak = Rc::downgrade(pane);
            glib::timeout_add_local_once(wait, move || {
                weak.upgrade().iter().for_each(|p| {
                    p.find.painting.set(false);
                    p.find.paint(p);
                });
            });
        }
    }

    /// Marks the matches on the page and a little above and below it.
    fn paint(&self, pane: &Rc<ChatPane>) {
        if !self.open.get() {
            return;
        }
        let (query, found) = (self.of.borrow(), self.found.borrow());
        let keys: HashSet<&str> = found.matches.iter().map(|m| m.key.as_str()).collect();
        let current = found.current();
        let mut marks: Vec<(gtk::Label, Marks)> = Vec::new();
        let known = self.known.borrow();
        for (key, row) in self.rows(pane) {
            // Where we go is marked on the way there.
            if !keys.contains(key.as_str()) || !(near(pane, &row) || current.is_some_and(|m| m.key == key)) {
                continue;
            }
            let Some((_, pieces)) = known.get(&key) else { continue };
            let labels = labels(&row);
            let here = current.filter(|m| m.key == key).and_then(|m| {
                let drawn: Vec<String> = labels.iter().map(|l| l.text().into()).collect();
                core::locate(pieces, m, &query, &drawn)
            });
            for (i, l) in labels.into_iter().enumerate() {
                let text = l.text();
                let all = query.ranges(&text);
                if !all.is_empty() && core::says(pieces, &text) {
                    let at = here.as_ref().filter(|(n, _)| *n == i).map(|(_, r)| r);
                    marks.push((l, all.into_iter().map(|r| (r.clone(), Some(&r) == at)).collect()));
                }
            }
        }
        mark(marks);
        // The letters of an answer come in after its words.
        if pane.is_flowing() {
            self.paint_in(pane, PAUSE);
        }
    }

    /// The rows that are built, of the earlier parts too, by their keys here.
    fn rows(&self, pane: &Rc<ChatPane>) -> Vec<(String, gtk::Widget)> {
        let mut all: Vec<(String, gtk::Widget)> = Vec::new();
        for (session, items) in self.parts.borrow().iter() {
            all.extend(items.iter().flatten().filter_map(|i| Some((part_key(session, &i.key), pane.parts.row(session, &i.key)?))));
        }
        all.extend(pane.built_rows().into_iter().filter_map(|(spec, holder)| Some((key_of(&spec)?, holder.upcast()))));
        all
    }

    // ---- the way to the match ----

    fn go(&self, pane: &Rc<ChatPane>) {
        let Some(m) = self.found.borrow().current().cloned() else { return };
        self.holds.set(true);
        pane.stay();
        let way = self.way.get() + 1;
        self.way.set(way);
        self.mark_whole(None);
        if let Some(at) = pane.all_rows().iter().position(|s| key_of(s).as_deref() == Some(m.key.as_str())) {
            pane.build_row(at);
        }
        // Rows and folds are laid out in the frames that follow.
        let (weak, left, opened) = (Rc::downgrade(pane), Cell::new(FRAMES), Cell::new(false));
        pane.root.add_tick_callback(move |_, _| {
            let Some(pane) = weak.upgrade().filter(|p| p.find.way.get() == way) else { return glib::ControlFlow::Break };
            if pane.find.reach(&pane, &m, &opened) || left.get() == 0 {
                pane.find.paint(&pane);
                pane.stay();
                return glib::ControlFlow::Break;
            }
            left.set(left.get() - 1);
            glib::ControlFlow::Continue
        });
        self.paint(pane);
    }

    /// True once the match is in view.
    fn reach(&self, pane: &Rc<ChatPane>, m: &core::Match, opened: &Cell<bool>) -> bool {
        let row = match m.key.split_once('\n') {
            Some((session, key)) => match pane.parts.row(session, key) {
                Some(row) => Some(row),
                None => {
                    self.reach_part(pane, session);
                    return false;
                }
            },
            None => pane.built_rows().into_iter().find(|(s, _)| key_of(s).as_deref() == Some(m.key.as_str())).map(|(_, h)| h.upcast()),
        };
        let (Some(row), Some(pieces)) = (row, self.known.borrow().get(&m.key).map(|(_, w)| w.clone())) else { return false };
        if row.width() == 0 {
            return false;
        }
        let place = || {
            let labels = labels(&row);
            let drawn: Vec<String> = labels.iter().map(|l| l.text().into()).collect();
            core::locate(&pieces, m, &self.of.borrow(), &drawn).map(|(i, r)| (labels[i].clone(), r))
        };
        let mut at = place();
        if at.is_none() && !opened.replace(true) {
            // It may stand in something that is closed. What is opened for it stays open.
            let typing = self.has_focus();
            open_to(&row, 3, &|| place().is_some());
            // Steps take the keyboard when they are pressed.
            if typing && !self.has_focus() {
                self.entry.grab_focus_without_selecting();
            }
            at = place();
        }
        match at {
            Some((label, r)) => {
                if label.width() == 0 {
                    return false;
                }
                let line = label.layout().index_to_pos(r.start as i32);
                let (dx, dy) = label.layout_offsets();
                let unit = pango::SCALE as f32;
                let area = graphene::Rect::new(dx as f32 + line.x() as f32 / unit, dy as f32 + line.y() as f32 / unit, 1.0, line.height() as f32 / unit);
                bring(pane, label.upcast_ref(), &area);
            }
            None => {
                let piece = pieces.get(m.piece).cloned().unwrap_or_default();
                let answer = match self.known.borrow().get(&m.key) {
                    Some((Some(i), _)) => match &i.block {
                        Block::Text { text, .. } => core::block_of(text, m.piece),
                        _ => None,
                    },
                    _ => None,
                };
                let block = answer.and_then(|n| pane.block_at(row.downcast_ref()?, n)).unwrap_or_else(|| row.clone());
                let whole = all_of(&block, &|w| drawn_words(w).is_some_and(|t| t.contains(&piece))).into_iter().next().unwrap_or(block);
                bring(pane, &whole, &graphene::Rect::new(0.0, 0.0, 1.0, whole.height().min(120) as f32));
                self.mark_whole(Some(whole));
            }
        }
        true
    }

    /// The earlier part opens, then what came before in it.
    fn reach_part(&self, pane: &Rc<ChatPane>, session: &str) {
        pane.parts.show_more(session);
    }
}

/// Whether some of `row` is on the page, or nearly.
fn near(pane: &ChatPane, row: &gtk::Widget) -> bool {
    let h = pane.scroller.height() as f32;
    row.compute_bounds(&pane.scroller).is_some_and(|b| b.y() < 2.0 * h && b.y() + b.height() > -h)
}

/// Scrolls until `area` of `w` is in view, clear of the edges. What is in view already stays.
fn bring(pane: &Rc<ChatPane>, w: &gtk::Widget, area: &graphene::Rect) {
    // A wide table or a long piece of code scrolls by itself.
    let mut at = w.parent();
    while let Some(p) = at.filter(|p| p != pane.scroller.upcast_ref::<gtk::Widget>()) {
        if let (Some(s), Some(b)) = (p.downcast_ref::<gtk::ScrolledWindow>(), w.compute_point(&p, &graphene::Point::new(area.x(), area.y()))) {
            let (h, v) = (s.hadjustment(), s.vadjustment());
            let (x, y) = (h.value() + f64::from(b.x()), v.value() + f64::from(b.y()));
            h.clamp_page(x - 24.0, x + 96.0);
            v.clamp_page(y - 24.0, y + f64::from(area.height()) + 24.0);
        }
        at = p.parent();
    }
    let Some(top) = w.compute_point(&pane.scroller, &graphene::Point::new(0.0, area.y())).map(|p| p.y()) else { return };
    let page = pane.scroller.height() as f32;
    let at = if top >= ABOVE && top + area.height() <= page - BELOW { top } else { (page * 0.35).min(page - BELOW - area.height()).max(ABOVE) };
    pane.bring(w, area.y() / w.height().max(1) as f32, at);
}

/// What `want` is true for in `w`, in reading order; not what is in one that was taken.
fn all_of(w: &gtk::Widget, want: &dyn Fn(&gtk::Widget) -> bool) -> Vec<gtk::Widget> {
    if !w.is_mapped() || w.is::<gtk::Native>() {
        return Vec::new();
    }
    if want(w) {
        return vec![w.clone()];
    }
    let (mut out, mut at) = (Vec::new(), w.first_child());
    while let Some(c) = at {
        out.extend(all_of(&c, want));
        at = c.next_sibling();
    }
    out
}

/// The texts of a row that are on the page.
fn labels(w: &gtk::Widget) -> Vec<gtk::Label> {
    all_of(w, &|w| w.is::<gtk::Label>()).into_iter().filter_map(|w| w.downcast().ok()).filter(|l: &gtk::Label| !l.text().is_empty()).collect()
}

/// Opens folds, tabs and steps in `w` until `there`. What did not help is closed again.
pub(super) fn open_to(w: &gtk::Widget, deep: u32, there: &dyn Fn() -> bool) -> bool {
    if deep == 0 {
        return false;
    }
    let buttons = |class: &str| -> Vec<gtk::Button> { all_of(w, &|b| b.is::<gtk::Button>() && b.has_css_class(class)).into_iter().filter_map(|b| b.downcast().ok()).collect() };
    for head in buttons("fold") {
        let Some(body) = head.next_sibling().filter(|b| !b.is_visible()) else { continue };
        head.emit_clicked();
        if there() || open_to(&body, deep - 1, there) {
            return true;
        }
        head.emit_clicked();
    }
    for tab in buttons("tab") {
        let group = tab.parent().map(|p| p.observe_children().iter::<glib::Object>().flatten().filter_map(|o| o.downcast::<gtk::Button>().ok()).collect::<Vec<_>>()).unwrap_or_default();
        let Some(was) = group.iter().find(|b| b.has_css_class("on")).filter(|b| **b != tab).cloned() else { continue };
        tab.emit_clicked();
        if there() || tab.ancestor(gtk::Box::static_type()).is_some_and(|b| open_to_new(&b, deep - 1, there)) {
            return true;
        }
        was.emit_clicked();
    }
    // Rows that a filter took away are back without its words.
    for field in all_of(w, &|e| e.is::<gtk::Entry>() && e.has_css_class("filter")).into_iter().filter_map(|e| e.downcast::<gtk::Entry>().ok()) {
        let typed = field.text();
        if typed.is_empty() {
            continue;
        }
        field.set_text("");
        if there() {
            return true;
        }
        field.set_text(&typed);
    }
    steps_to(w, there)
}

/// Steps that are read one at a time: goes to the one that is looked for, else back to where it was.
fn steps_to(w: &gtk::Widget, there: &dyn Fn() -> bool) -> bool {
    let holders: Vec<gtk::Widget> = all_of(w, &|w| w.is::<gtk::ProgressBar>()).iter().filter_map(|b| b.parent()).collect();
    for holder in holders {
        let press = |words: &str| {
            let b = all_of(&holder, &|b| b.downcast_ref::<gtk::Button>().is_some_and(|b| b.label().as_deref() == Some(words))).into_iter().next().and_downcast::<gtk::Button>();
            b.iter().for_each(|b| b.emit_clicked());
            b.is_some()
        };
        let mut back = 0;
        while press("Back") {
            back += 1;
        }
        let mut on = 0;
        while !there() && press("Next") {
            on += 1;
        }
        if there() {
            return true;
        }
        for _ in back..on {
            press("Back");
        }
    }
    false
}

/// Folds only: tabs in the page of a tab would be tried without end.
fn open_to_new(w: &gtk::Widget, deep: u32, there: &dyn Fn() -> bool) -> bool {
    if deep == 0 {
        return false;
    }
    for head in all_of(w, &|b| b.is::<gtk::Button>() && b.has_css_class("fold")) {
        let (Some(head), true) = (head.downcast_ref::<gtk::Button>(), head.next_sibling().is_some_and(|b| !b.is_visible())) else { continue };
        head.emit_clicked();
        if there() {
            return true;
        }
        head.emit_clicked();
    }
    false
}
