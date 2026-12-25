//! The blocks of an answer as widgets: tables, cards, charts, forms, whole layouts. What a block
//! says is read in `hearth_core::rich`; nothing here reads text from the server. What acts is in
//! `rich_act`, what loads something in `rich_media`, a `ui` layout in `rich_layout`.

use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use std::path::PathBuf;
use std::rc::{Rc, Weak};

use adw::prelude::*;
use gtk::{gdk, gio, glib, pango};

use hearth_core::api::Api;
use hearth_core::markdown::{self, MdBlock};
use hearth_core::rich::{Block, Callout, Table};
use hearth_core::rich_blocks::{self as read, Board, BoardRow, BoardStatus, Compare, Diff, DiffKind, Gauge, Source, Timeline, Weather};
use hearth_core::rich_net::{self, Tick, Ticks};
use hearth_core::rich_store::RichStore;
use hearth_core::rich_sub::{SubState, Subagent};
use hearth_core::rich_table;
use hearth_core::rich_tex::{self, Tex};
use hearth_core::rich_ui;

use super::chat_pane::ChatPane;
use super::rich_draw::{Canvas, Columns, Lane, Sideways};
use super::rich_pick::Whole;
use super::{blocks, icons, rich_act, rich_chart, rich_layout, rich_media, rich_page};
use crate::rt;

/// What the blocks of the open chat work with.
pub struct Env {
    pub api: RefCell<Option<Api>>,
    pub session: RefCell<String>,
    pub profile: RefCell<String>,
    /// False on the Work profile: it has no home devices.
    pub devices: Cell<bool>,
    pub store: RefCell<Rc<RichStore>>,
    /// What was opened, sorted or moved in a block, while the app runs.
    memory: RefCell<HashMap<String, String>>,
    ticks: RefCell<Ticks>,
    ticks_asked: Cell<bool>,
    ticks_busy: Cell<bool>,
    tick_watch: RefCell<Vec<Box<dyn Fn() -> bool>>>,
    /// The pictures drawn last, so a row drawn again does not fetch them again.
    pictures: RefCell<Vec<(String, gdk::Texture)>>,
    /// Dev only: files are saved here and links are noted here, not opened.
    pub dev: RefCell<Option<PathBuf>>,
    pub opened: RefCell<Vec<String>>,
}

impl Env {
    pub fn new() -> Rc<Env> {
        Rc::new(Env {
            api: RefCell::default(),
            session: RefCell::default(),
            profile: RefCell::default(),
            devices: Cell::new(false),
            store: RefCell::new(Rc::new(RichStore::open(None, ""))),
            memory: RefCell::default(),
            ticks: RefCell::default(),
            ticks_asked: Cell::default(),
            ticks_busy: Cell::default(),
            tick_watch: RefCell::default(),
            pictures: RefCell::default(),
            dev: RefCell::default(),
            opened: RefCell::default(),
        })
    }

    /// Another server or account: nothing of the last one is kept.
    pub fn start(&self, store: RichStore) {
        self.store.replace(Rc::new(store));
        self.pictures.take();
        self.memory.take();
        self.session.take();
    }

    /// For an older version or an answer on the side: the same pictures, but no devices, and
    /// what is typed or ticked there is not the chat's.
    pub fn still(&self) -> Rc<Env> {
        let env = Env::new();
        env.api.replace(self.api.borrow().clone());
        env.session.replace(self.session.borrow().clone());
        env.profile.replace(self.profile.borrow().clone());
        env.dev.replace(self.dev.borrow().clone());
        env
    }

    pub fn picture(&self, path: &str) -> Option<gdk::Texture> {
        self.pictures.borrow().iter().find(|p| p.0 == path).map(|p| p.1.clone())
    }

    pub fn keep_picture(&self, path: &str, t: &gdk::Texture) {
        let mut all = self.pictures.borrow_mut();
        if all.len() >= 12 {
            all.remove(0);
        }
        all.push((path.to_owned(), t.clone()));
    }

    /// Another chat, or the same one in another session.
    pub fn open(&self, api: Api, session: &str, devices: bool) {
        self.api.replace(Some(api));
        self.devices.set(devices);
        if *self.session.borrow() != session {
            self.session.replace(session.to_owned());
            self.ticks.take();
            self.ticks_asked.set(false);
            self.tick_watch.take();
        }
    }

    pub fn recall(&self, key: &str) -> Option<String> {
        self.memory.borrow().get(key).cloned()
    }

    pub fn remember(&self, key: &str, value: impl Into<String>) {
        self.memory.borrow_mut().insert(key.to_owned(), value.into());
    }

    /// Opens a web or mail address with the person's own program for it.
    pub fn open_link(&self, from: &impl IsA<gtk::Widget>, url: &str) {
        if hearth_core::links::chat_link(url).is_some() {
            let _ = from.activate_action(super::links::OPEN, Some(&url.to_variant()));
            return;
        }
        if !link_allowed(url) {
            return;
        }
        if self.dev.borrow().is_some() {
            return self.opened.borrow_mut().push(url.to_owned());
        }
        let window = from.root().and_downcast::<gtk::Window>();
        gtk::UriLauncher::new(url).launch(window.as_ref(), gio::Cancellable::NONE, |_| {});
    }

    /// Saves bytes among the person's downloads; true when they are there.
    pub async fn keep(&self, name: &str, bytes: Vec<u8>) -> bool {
        let dir = self.dev.borrow().clone().or_else(|| glib::user_special_dir(glib::UserDirectory::Downloads)).unwrap_or_else(glib::home_dir);
        let name = name.to_owned();
        gio::spawn_blocking(move || rich_net::save_beside(&dir, &name, &bytes).is_ok()).await.unwrap_or(false)
    }

    /// Asks for the saved ticks once, and sends what is still queued.
    fn sync_ticks(self: &Rc<Self>) {
        let Some(api) = self.api.borrow().clone() else { return };
        if self.ticks_busy.replace(true) {
            return;
        }
        let (env, session) = (self.clone(), self.session.borrow().clone());
        glib::spawn_future_local(async move {
            loop {
                let next = env.ticks.borrow().next();
                let here = || *env.session.borrow() == session;
                if let Some(t) = next {
                    let (api, s, t2) = (api.clone(), session.clone(), t.clone());
                    let sent = rt::net(async move { api.set_tick(&s, &t2.entry, t2.list, t2.index, t2.checked).await }).await;
                    if !here() || sent.is_err() {
                        break;
                    }
                    env.ticks.borrow_mut().taken(&t);
                } else if !env.ticks_asked.replace(true) {
                    let (api, s) = (api.clone(), session.clone());
                    let read = rt::net(async move { api.ticks(&s).await }).await;
                    if !here() {
                        break;
                    }
                    match read {
                        Ok(marks) => env.ticks.borrow_mut().read(marks),
                        Err(_) => {
                            env.ticks_asked.set(false);
                            break;
                        }
                    }
                    let watch = env.tick_watch.take();
                    let mut alive: Vec<_> = watch.into_iter().filter(|w| w()).collect();
                    env.tick_watch.borrow_mut().append(&mut alive);
                } else {
                    break;
                }
            }
            env.ticks_busy.set(false);
            if *env.session.borrow() != session && !env.tick_watch.borrow().is_empty() {
                env.sync_ticks();
            }
        });
    }
}

/// Only web and mail addresses, as on the phone.
pub fn link_allowed(url: &str) -> bool {
    let u = url.to_ascii_lowercase();
    let known = ["https://", "http://", "mailto:"].iter().any(|s| u.starts_with(s) && u.len() > s.len());
    known && url.len() <= 2048 && !url.chars().any(|c| c.is_whitespace() || c.is_control())
}

type Watch = Box<dyn Fn(&Ctx) -> bool>;

/// One answer, as its blocks see it: which message it is, whether it can be answered, and what
/// the person said after it.
pub struct Ctx {
    pane: Weak<ChatPane>,
    pub env: Rc<Env>,
    key: String,
    entry: RefCell<String>,
    live: Cell<bool>,
    later: RefCell<Vec<String>>,
    /// Pressed here; the message is not among the later ones yet.
    pressed: Cell<bool>,
    watch: RefCell<Vec<Watch>>,
}

impl Ctx {
    pub fn new(pane: &Rc<ChatPane>, key: &str) -> Rc<Ctx> {
        Rc::new(Ctx { pane: Rc::downgrade(pane), env: pane.rich.clone(), key: key.to_owned(), entry: RefCell::default(), live: Cell::new(true), later: RefCell::default(), pressed: Cell::default(), watch: RefCell::default() })
    }

    /// Of a message that is only looked at: nothing in it can be pressed.
    pub fn still(env: &Rc<Env>, key: &str) -> Rc<Ctx> {
        Rc::new(Ctx { pane: Weak::new(), env: env.clone(), key: key.to_owned(), entry: RefCell::default(), live: Cell::default(), later: RefCell::default(), pressed: Cell::new(true), watch: RefCell::default() })
    }

    /// The chat it stands in. `None`: it is only looked at.
    pub fn pane(&self) -> Option<Rc<ChatPane>> {
        self.pane.upgrade()
    }

    /// The name of a block in this message, the same on every device once the message is stored.
    pub fn id(&self, index: usize) -> String {
        let entry = self.entry.borrow();
        format!("{}:{index}", if entry.is_empty() { &self.key } else { &*entry })
    }

    /// `text` of this message with the values its live cards show.
    pub fn shown(&self, text: &str) -> String {
        self.pane().map_or_else(|| text.to_owned(), |p| p.live.shown(text))
    }

    pub fn stored(&self) -> bool {
        !self.entry.borrow().is_empty()
    }

    pub fn pressed(&self) -> bool {
        self.pressed.get()
    }

    pub fn live(&self) -> bool {
        self.live.get()
    }

    pub fn later(&self) -> Vec<String> {
        self.later.borrow().clone()
    }

    /// The person may answer: the message is whole and nothing was said after it.
    pub fn open(&self) -> bool {
        !self.live.get() && !self.pressed.get() && self.later.borrow().is_empty()
    }

    /// A button was pressed: its words go out as the person's message, once.
    pub fn send(&self, text: &str) {
        let Some(pane) = self.pane.upgrade().filter(|_| !self.pressed.get() && !self.live.get()) else { return };
        self.pressed.set(true);
        self.tell();
        if !pane.send_words(text) {
            self.pressed.set(false);
            self.tell();
        }
    }

    /// Calls `f` now and whenever any of this changes, for as long as it returns true.
    pub fn watch(&self, f: impl Fn(&Ctx) -> bool + 'static) {
        if f(self) {
            self.watch.borrow_mut().push(Box::new(f));
        }
    }

    pub fn is_watched(&self) -> bool {
        !self.watch.borrow().is_empty()
    }

    pub fn set(&self, entry: &str, live: bool) {
        if *self.entry.borrow() != entry || self.live.get() != live {
            self.entry.replace(entry.to_owned());
            self.live.set(live);
            self.tell();
        }
    }

    /// What the person said after this message, oldest first.
    pub fn set_later(&self, texts: &[String]) {
        if *self.later.borrow() != texts {
            self.later.replace(texts.to_vec());
            if !texts.is_empty() {
                self.pressed.set(false);
            }
            self.tell();
        }
    }

    fn tell(&self) {
        // Taken out while they run: one of them may build a block that watches too.
        let all = self.watch.take();
        let mut alive: Vec<Watch> = all.into_iter().filter(|w| w(self)).collect();
        let mut new = self.watch.borrow_mut();
        alive.append(&mut new);
        *new = alive;
    }
}

// ---- pieces ----

pub fn column(spacing: i32) -> gtk::Box {
    gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(spacing).build()
}

pub fn row(spacing: i32) -> gtk::Box {
    gtk::Box::builder().spacing(spacing).build()
}

pub fn plate(spacing: i32) -> gtk::Box {
    let p = column(spacing);
    p.add_css_class("plate");
    p
}

/// Plain words that wrap.
pub fn words(text: &str, classes: &[&str]) -> gtk::Label {
    let l = gtk::Label::builder().label(text).xalign(0.0).wrap(true).wrap_mode(pango::WrapMode::WordChar).build();
    classes.iter().for_each(|c| l.add_css_class(c));
    l
}

/// Plain words that can be selected.
pub fn text(text: &str, classes: &[&str]) -> gtk::Label {
    let l = words(text, classes);
    super::text::calm(&l);
    l
}

/// Markup whose links say where they go and open only what is allowed.
pub fn marked(env: &Rc<Env>, markup: &str, classes: &[&str]) -> gtk::Label {
    let l = text("", classes);
    l.set_markup(&with_targets(markup));
    super::text::calm(&l);
    guard_links(env, &l);
    l
}

/// Every link of a label goes through [`Env::open_link`].
pub fn guard_links(env: &Rc<Env>, label: &gtk::Label) {
    let env = env.clone();
    label.connect_activate_link(move |l, url| {
        env.open_link(l, url);
        glib::Propagation::Stop
    });
}

/// The address of each link as its tooltip, and code letter by letter: `->` stays two characters.
pub fn with_targets(markup: &str) -> String {
    let markup = markup.replace("<tt>", "<tt><span font_features=\"liga=0, clig=0, calt=0, dlig=0\">").replace("</tt>", "</span></tt>");
    let mut out = String::new();
    let mut rest = markup.as_str();
    while let Some(at) = rest.find("<a href=\"") {
        let from = at + "<a href=\"".len();
        let Some(end) = rest[from..].find('"') else { break };
        let url = &rest[from..from + end];
        out.push_str(&rest[..from + end + 1]);
        let says = if hearth_core::links::chat_link(url).is_some() { "Open the chat" } else { url };
        out.push_str(&format!(" title=\"{says}\""));
        rest = &rest[from + end + 1..];
    }
    out + rest
}

/// A label on the left and a value on the right; both wrap when there is no room.
pub fn pair(label: &str, value: &str, label_classes: &[&str], value_classes: &[&str]) -> gtk::Box {
    let line = row(16);
    line.add_css_class("c-pair");
    let l = words(label, label_classes);
    l.set_hexpand(true);
    l.set_valign(gtk::Align::Start);
    let v = text(value, value_classes);
    v.set_xalign(1.0);
    v.set_justify(gtk::Justification::Right);
    v.set_halign(gtk::Align::End);
    line.append(&l);
    line.append(&v);
    line
}

pub fn pill(label: &str, primary: bool) -> gtk::Button {
    let b = gtk::Button::builder().label(label).halign(gtk::Align::Start).build();
    b.add_css_class("pill");
    b.add_css_class(if primary { "primary" } else { "outline" });
    b
}

/// A quiet button that reads like a link.
pub fn action(label: &str) -> gtk::Button {
    let b = gtk::Button::builder().label(label).valign(gtk::Align::Center).build();
    b.add_css_class("link");
    b
}

pub fn dot(class: &str) -> gtk::Box {
    let d = gtk::Box::builder().valign(gtk::Align::Center).halign(gtk::Align::Center).build();
    d.add_css_class("lane-dot");
    d.add_css_class(class);
    d
}

/// A header that opens and closes what is under it. The content is made when it is first opened.
pub fn fold(ctx: &Rc<Ctx>, key: &str, title: &str, open: bool, content: impl Fn() -> gtk::Widget + 'static) -> gtk::Widget {
    let out = plate(0);
    out.add_css_class("flush");
    let sign = icons::image("chevron");
    sign.add_css_class("chevron");
    let line = row(12);
    let name = words(title, &[]);
    name.set_hexpand(true);
    line.append(&name);
    line.append(&sign);
    let head = gtk::Button::builder().child(&line).build();
    head.add_css_class("fold");
    head.update_property(&[gtk::accessible::Property::Label(title)]);
    out.append(&head);
    let body = gtk::Box::builder().orientation(gtk::Orientation::Vertical).margin_start(16).margin_end(16).margin_top(4).margin_bottom(16).build();
    out.append(&body);
    let show = {
        let (body, head, sign) = (body.clone(), head.downgrade(), sign.clone());
        move |open: bool| {
            if open && body.first_child().is_none() {
                body.append(&content());
            }
            body.set_visible(open);
            icons::set(&sign, if open { "chevron-down" } else { "chevron" });
            if let Some(head) = head.upgrade() {
                head.update_state(&[gtk::accessible::State::Expanded(Some(open))]);
            }
        }
    };
    let now = ctx.env.recall(key).map_or(open, |v| v == "open");
    show(now);
    let (env, key, is) = (ctx.env.clone(), key.to_owned(), Cell::new(now));
    head.connect_clicked(move |_| {
        is.set(!is.get());
        env.remember(&key, if is.get() { "open" } else { "closed" });
        show(is.get());
    });
    out.upcast()
}

/// "9:30 AM".
pub fn clock((h, m): (u32, u32)) -> String {
    format!("{}:{m:02} {}", if h % 12 == 0 { 12 } else { h % 12 }, if h < 12 { "AM" } else { "PM" })
}

/// "Fri 19" for `2026-12-19`; anything else as it is.
fn day_name(date: &str) -> String {
    let made = read::date(date).and_then(|(y, m, d)| glib::DateTime::from_local(y, m as i32, d as i32, 12, 0, 0.0).ok()).and_then(|t| t.format("%a %-e").ok());
    made.map_or_else(|| date.to_owned(), |s| s.to_string())
}

/// "partly-cloudy" as "Partly cloudy".
pub fn capital(s: &str) -> String {
    let s = s.replace('-', " ");
    let mut c = s.chars();
    c.next().map(|f| f.to_uppercase().collect::<String>() + c.as_str()).unwrap_or_default()
}

// ---- the blocks ----

/// The one column of the chat: everything in it shares its left and right edge.
pub const COLUMN: i32 = 1100;
/// The widest a line of running text gets in it.
const LINE: i32 = 760;

/// `w` as wide as the column.
pub fn in_column(w: &impl IsA<gtk::Widget>) -> gtk::Widget {
    Lane::new(w, COLUMN, COLUMN).upcast()
}

/// Running text: at the column's left edge, in lines that are easy to read.
pub fn in_lines(w: &impl IsA<gtk::Widget>) -> gtk::Widget {
    Lane::new(w, COLUMN, LINE).upcast()
}

/// True for a block that is running text and nothing else.
pub fn is_text(b: &Block) -> bool {
    matches!(b, Block::Md(MdBlock::Para(_) | MdBlock::Heading(..) | MdBlock::List { .. } | MdBlock::Quote(_)))
}

/// A block inside of another one.
pub fn inner_block(ctx: &Rc<Ctx>, b: &Block, at: &str) -> gtk::Widget {
    let w = block(ctx, b, at);
    if is_text(b) {
        in_lines(&w)
    } else {
        w
    }
}

/// The widget of a block. `at` names its place in the answer, for what is remembered.
pub fn block(ctx: &Rc<Ctx>, b: &Block, at: &str) -> gtk::Widget {
    let env = &ctx.env;
    match b {
        Block::Md(md) => blocks::md_block(env, md),
        Block::Table(t) => table(ctx, t, at, true),
        Block::Checklist { index, items } => checklist(ctx, *index, items, at),
        Block::Callout(kind, markup) => callout(env, *kind, markup),
        Block::Math(tex) => math_block(tex),
        Block::Mermaid(source) => rich_page::diagram(env, source),
        Block::Picture { alt, path } => rich_media::picture(env, alt, path),
        Block::File { name, path } => rich_media::file(env, name, path),
        Block::Chart(c) => rich_chart::chart(c),
        Block::Card(rows) => {
            let p = plate(8);
            rows.iter().for_each(|(k, v)| p.append(&pair(k, v, &["dim"], &["name"])));
            p.upcast()
        }
        Block::Calc(c) => rich_act::calc(ctx, c, at),
        Block::Artifact { title, html, .. } => rich_page::page(env, title, html, at),
        Block::Choices { block, .. } => rich_act::choices(ctx, block),
        Block::Form { index, block } => rich_act::form(ctx, block, *index, 0),
        Block::Map(m) => rich_media::map(env, m),
        Block::Weather(w) => weather(w),
        Block::Audio(a) => rich_media::audio(env, a),
        Block::Device(d) => rich_media::device(env, d),
        Block::Details { summary, body } => {
            let (weak, body, inner) = (ctx.clone(), body.clone(), format!("{at}/d"));
            fold(ctx, &format!("{at}#open"), if summary.is_empty() { "Details" } else { summary }, false, move || {
                let col = column(10);
                col.add_css_class("c-blocks");
                body.iter().enumerate().for_each(|(i, b)| col.append(&inner_block(&weak, b, &format!("{inner}{i}"))));
                col.upcast()
            })
        }
        Block::Diff(d) => diff(d),
        Block::Timeline(t) => timeline(t),
        Block::Compare(c) => compare(c),
        Block::Sources(s) => sources(env, s),
        Block::Steps { index, block } => rich_act::steps(ctx, block, *index),
        Block::Gauge(g) => gauge(g),
        Block::Board(b) => board(ctx, b),
        Block::Ui { index, block } => super::chat_cards::slot(ctx, block, *index, at).unwrap_or_else(|| rich_layout::layout(ctx, block, *index, at)),
        Block::UiFailed(source) => failed(source),
    }
}

/// A layout that cannot be drawn: one line, with its source for the curious.
pub fn failed(source: &str) -> gtk::Widget {
    let p = plate(6);
    p.append(&words("This layout could not be drawn", &["dim"]));
    let why = rich_ui::problem(source);
    if !why.is_empty() {
        p.append(&words(&why, &["small", "muted"]));
    }
    let show = action("Show source");
    show.set_halign(gtk::Align::Start);
    show.add_css_class("lead");
    p.append(&show);
    let src = text(source, &["mono", "muted"]);
    src.set_visible(false);
    p.append(&src);
    show.connect_clicked(move |b| {
        let on = !src.is_visible();
        src.set_visible(on);
        b.set_label(if on { "Hide source" } else { "Show source" });
    });
    p.upcast()
}

/// Rows in the order of one column: by number when all of them are, else by letter.
fn sorted(t: &Table, by: usize, up: bool) -> Vec<usize> {
    let cell = |r: usize| t.rows[r].get(by).map(|c| c.text.trim()).unwrap_or_default();
    let mut order: Vec<usize> = (0..t.rows.len()).collect();
    let numbers = rich_table::numbers(&order.iter().map(|r| cell(*r)).collect::<Vec<_>>());
    order.sort_by(|a, b| {
        let by = match &numbers {
            Some(n) => match (n[*a], n[*b]) {
                (Some(a), Some(b)) => a.total_cmp(&b),
                // What is not there stands last both ways.
                (a, b) => return a.is_none().cmp(&b.is_none()),
            },
            None => cell(*a).to_lowercase().cmp(&cell(*b).to_lowercase()),
        };
        if up {
            by
        } else {
            by.reverse()
        }
    });
    order
}

/// A cell with a quiet bar in the free room before its number, `widest` being the widest one of
/// the column: all begin at the same place. It takes no room of its own, says nothing the number
/// does not, and is left out where it would be too short to compare.
fn barred(cell: &gtk::Label, widest: &str, part: f64) -> gtk::Widget {
    let (label, widest) = (cell.downgrade(), widest.to_owned());
    let bar = Canvas::new(
        "",
        (0, 0),
        |_, _| 0,
        move |pen| {
            let Some(label) = label.upgrade() else { return };
            // 12 and 9 are the padding of a cell.
            let (w, h) = label.create_pango_layout(Some(&widest)).pixel_size();
            let to = pen.w - 24.0 - w as f32;
            let from = (to - 160.0).max(12.0);
            if to - from >= 40.0 {
                pen.rect(from, 9.0 + (h as f32 - 6.0) / 2.0, ((to - from) * part as f32).max(3.0), 6.0, 3.0, &pen.c.track);
            }
        },
    );
    bar.set_accessible_role(gtk::AccessibleRole::Presentation);
    bar.set_can_target(false);
    let over = gtk::Overlay::builder().child(cell).hexpand(true).build();
    over.add_overlay(&bar);
    over.upcast()
}

/// A table: press a heading to sort by it, once more for the other way, once more for as it was.
/// `lengths`: a column of comparable amounts gets quiet bars beside its numbers
/// (`rich_table::bars`). A `ui` block says itself where it wants bars.
pub fn table(ctx: &Rc<Ctx>, t: &Table, at: &str, lengths: bool) -> gtk::Widget {
    let grid = gtk::Grid::new();
    let cols = t.head.len();
    let key = format!("{at}#sort");
    let len = |c: usize| t.rows.iter().filter_map(|r| r.get(c)).chain([&t.head[c]]).map(|x| x.text.chars().count()).max().unwrap_or(0) as i32;
    // A column without a heading holds what a row had too much: most of its cells are empty and say nothing.
    let named: Vec<bool> = t.head.iter().map(|h| !h.text.trim().is_empty()).collect();
    fn said(r: &[hearth_core::rich::Cell]) -> Vec<&str> {
        r.iter().map(|c| c.text.as_str()).collect()
    }
    let bars = lengths.then(|| rich_table::bars(&said(&t.head), &t.rows.iter().map(|r| said(r)).collect::<Vec<_>>())).flatten();
    let widest = bars.as_ref().and_then(|b| t.rows.iter().map(|r| r[b.col].text.as_str()).max_by_key(|t| t.chars().count())).unwrap_or("");
    let cells: Vec<Vec<gtk::Widget>> = t
        .rows
        .iter()
        .enumerate()
        .map(|(n, r)| {
            r.iter()
                .take(cols)
                .enumerate()
                .map(|(c, x)| {
                    // An empty cell gets a dash, or it looks like something is missing.
                    let empty = x.text.trim().is_empty();
                    let l = marked(
                        &ctx.env,
                        if !empty {
                            &x.markup
                        } else if named[c] {
                            "–"
                        } else {
                            ""
                        },
                        if empty { &["cell", "muted"] } else { &["cell"] },
                    );
                    // A long text wraps in its column; a short one is never broken.
                    l.set_width_chars(len(c).clamp(1, 18));
                    l.set_max_width_chars(44);
                    l.set_valign(gtk::Align::Start);
                    if t.right[c] {
                        l.set_xalign(1.0);
                        l.set_justify(gtk::Justification::Right);
                        l.add_css_class("nums");
                    }
                    l.set_hexpand(true);
                    match bars.as_ref().filter(|b| b.col == c).and_then(|b| b.parts[n]) {
                        Some(part) => barred(&l, widest, part),
                        None => l.upcast(),
                    }
                })
                .collect()
        })
        .collect();
    let heads: Vec<(gtk::Button, gtk::Label)> = t
        .head
        .iter()
        .enumerate()
        .map(|(c, h)| {
            let l = words(&h.text, &[]);
            l.set_xalign(if t.right[c] { 1.0 } else { 0.0 });
            l.set_width_chars((h.text.chars().count() as i32 + 2).clamp(1, 18));
            let b = gtk::Button::builder().child(&l).tooltip_text(if named[c] { format!("Sort by {}", h.text) } else { format!("Sort by column {}", c + 1) }).build();
            b.add_css_class("sort");
            grid.attach(&b, c as i32, 0, 1, 1);
            (b, l)
        })
        .collect();
    for r in 0..t.rows.len() {
        let line = gtk::Box::new(gtk::Orientation::Horizontal, 0);
        line.add_css_class("cell-line");
        grid.attach(&line, 0, r as i32 * 2 + 1, cols as i32, 1);
    }
    let t = Rc::new(t.clone());
    let place = {
        let (grid, names, t) = (grid.clone(), heads.iter().map(|h| (h.0.downgrade(), h.1.clone())).collect::<Vec<_>>(), t.clone());
        move |by: Option<(usize, bool)>| {
            let order = by.map_or_else(|| (0..t.rows.len()).collect(), |(c, up)| sorted(&t, c, up));
            for (n, r) in order.iter().enumerate() {
                for (c, l) in cells[*r].iter().enumerate() {
                    if l.parent().is_some() {
                        grid.remove(l);
                    }
                    grid.attach(l, c as i32, n as i32 * 2 + 2, 1, 1);
                }
            }
            for (c, (b, l)) in names.iter().enumerate() {
                let mark = by.filter(|x| x.0 == c).map(|x| if x.1 { " ↑" } else { " ↓" });
                l.set_label(&(t.head[c].text.clone() + mark.unwrap_or("")));
                if let Some(b) = b.upgrade() {
                    if mark.is_some() {
                        b.add_css_class("on");
                    } else {
                        b.remove_css_class("on");
                    }
                }
            }
        }
    };
    let saved = ctx.env.recall(&key).and_then(|v| v.split_once(':').and_then(|(c, up)| Some((c.parse().ok()?, up == "up")))).filter(|(c, _)| *c < cols);
    let now = Rc::new(Cell::new(saved));
    place(saved);
    let place = Rc::new(place);
    for (c, (b, _)) in heads.iter().enumerate() {
        let (now, place, env, key) = (now.clone(), place.clone(), ctx.env.clone(), key.clone());
        b.connect_clicked(move |_| {
            now.set(match now.get() {
                Some((x, true)) if x == c => Some((c, false)),
                Some((x, false)) if x == c => None,
                _ => Some((c, true)),
            });
            env.remember(&key, now.get().map(|(c, up)| format!("{c}:{}", if up { "up" } else { "down" })).unwrap_or_default());
            place(now.get());
        });
    }
    let scroll = Sideways::new(&grid);
    let frame = gtk::Box::builder().orientation(gtk::Orientation::Vertical).overflow(gtk::Overflow::Hidden).build();
    frame.add_css_class("grid-table");
    frame.append(&scroll);
    frame.upcast()
}

fn checklist(ctx: &Rc<Ctx>, index: usize, items: &[(String, bool)], at: &str) -> gtk::Widget {
    let out = column(4);
    let written: Rc<Vec<bool>> = Rc::new(items.iter().map(|i| i.1).collect());
    let mut lines = Vec::new();
    for (markup, _) in items {
        let line = row(12);
        let tick = gtk::ToggleButton::builder().child(&icons::image("check")).valign(gtk::Align::Start).margin_top(1).accessible_role(gtk::AccessibleRole::Checkbox).build();
        tick.add_css_class("tick");
        let label = marked(&ctx.env, markup, &["answer"]);
        label.set_hexpand(true);
        tick.update_property(&[gtk::accessible::Property::Label(&hearth_core::rich::unmarked(markup))]);
        line.append(&tick);
        line.append(&label);
        out.append(&line);
        lines.push((tick.downgrade(), label.downgrade()));
    }
    let show = {
        let (weak, written, key, lines) = (Rc::downgrade(ctx), written.clone(), at.to_owned(), lines.clone());
        move || {
            let Some(ctx) = weak.upgrade() else { return false };
            let entry = ctx.entry.borrow().clone();
            for (i, (tick, label)) in lines.iter().enumerate() {
                let (Some(tick), Some(label)) = (tick.upgrade(), label.upgrade()) else { return false };
                let on = if entry.is_empty() { ctx.env.recall(&format!("{key}#t{i}")).map_or(written[i], |v| v == "1") } else { ctx.env.ticks.borrow().is_on(&entry, index, i, written[i]) };
                tick.set_active(on);
                tick.update_state(&[gtk::accessible::State::Checked(if on { gtk::AccessibleTristate::True } else { gtk::AccessibleTristate::False })]);
                if on {
                    tick.add_css_class("on");
                    label.add_css_class("dim");
                } else {
                    tick.remove_css_class("on");
                    label.remove_css_class("dim");
                }
            }
            true
        }
    };
    let show = Rc::new(show);
    for (i, (tick, _)) in lines.iter().enumerate() {
        let Some(tick) = tick.upgrade() else { continue };
        let (weak, written, key, show) = (Rc::downgrade(ctx), written.clone(), at.to_owned(), show.clone());
        tick.connect_clicked(move |t| {
            let Some(ctx) = weak.upgrade() else { return };
            let (entry, checked) = (ctx.entry.borrow().clone(), t.is_active());
            if entry.is_empty() {
                ctx.env.remember(&format!("{key}#t{i}"), if checked { "1" } else { "0" });
            } else {
                ctx.env.ticks.borrow_mut().set(Tick { entry, list: index, index: i, checked }, &written);
                ctx.env.sync_ticks();
            }
            show();
        });
    }
    let s = show.clone();
    ctx.env.tick_watch.borrow_mut().push(Box::new(move || s()));
    ctx.watch(move |_| show());
    ctx.env.sync_ticks();
    out.upcast()
}

fn callout(env: &Rc<Env>, kind: Callout, markup: &str) -> gtk::Widget {
    let class = match kind {
        Callout::Note => "info",
        Callout::Tip => "success",
        Callout::Important => "important",
        Callout::Warning => "warning",
        Callout::Caution => "error",
    };
    let out = edge(class);
    out.append(&words(kind.label(), &["name"]));
    out.append(&in_lines(&marked(env, markup, &["answer", "dim"])));
    out.upcast()
}

/// A tinted block with an edge in the colour of `class`.
pub fn edge(class: &str) -> gtk::Box {
    let out = column(2);
    out.add_css_class("edge");
    out.add_css_class(class);
    out
}

fn math_block(tex: &[Tex]) -> gtk::Widget {
    let line = formula(tex, false);
    line.set_halign(gtk::Align::Center);
    line.set_margin_top(4);
    line.set_margin_bottom(4);
    let out = gtk::Box::builder().accessible_role(gtk::AccessibleRole::Img).build();
    out.update_property(&[gtk::accessible::Property::Label(&rich_tex::line(tex))]);
    line.set_hexpand(true);
    out.append(&line);
    Sideways::new(&Whole::new(&out, rich_tex::line(tex))).upcast()
}

/// A formula as boxes: a fraction is one part over another, a root has a roof.
fn formula(tex: &[Tex], small: bool) -> gtk::Box {
    let out = gtk::Box::builder().valign(gtk::Align::Center).build();
    let letters = |markup: &str| {
        let l = gtk::Label::builder().use_markup(true).label(markup).build();
        l.add_css_class("math");
        if small {
            l.add_css_class("half");
        }
        l
    };
    for t in tex {
        match t {
            Tex::Atom { text, upright } => {
                let text = markdown::escape(text);
                out.append(&letters(&if *upright { text } else { format!("<i>{text}</i>") }));
            }
            Tex::Space(em) => {
                let gap = gtk::Box::builder().width_request((em * if small { 15.0 } else { 20.0 }) as i32).build();
                out.append(&gap);
            }
            Tex::Frac(top, under) => {
                let col = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(2).valign(gtk::Align::Center).margin_start(3).margin_end(3).build();
                let bar = gtk::Box::new(gtk::Orientation::Horizontal, 0);
                bar.add_css_class("math-bar");
                let (a, b) = (formula(top, small), formula(under, small));
                a.set_halign(gtk::Align::Center);
                b.set_halign(gtk::Align::Center);
                col.append(&a);
                col.append(&bar);
                col.append(&b);
                out.append(&col);
            }
            Tex::Root(body, index) => {
                if let Some(index) = index {
                    let i = formula(index, true);
                    i.set_valign(gtk::Align::Start);
                    out.append(&i);
                }
                out.append(&letters("√"));
                let col = gtk::Box::builder().orientation(gtk::Orientation::Vertical).valign(gtk::Align::Center).build();
                let roof = gtk::Box::new(gtk::Orientation::Horizontal, 0);
                roof.add_css_class("math-bar");
                col.append(&roof);
                col.append(&formula(body, small));
                out.append(&col);
            }
            Tex::Script { base, sup, sub } => {
                out.append(&formula(base, small));
                let col = gtk::Box::builder().orientation(gtk::Orientation::Vertical).valign(gtk::Align::Fill).build();
                let up = sup.as_ref().map(|s| formula(s, true));
                let down = sub.as_ref().map(|s| formula(s, true));
                // One alone still stands high or low.
                let blank = || letters(" ").upcast::<gtk::Widget>();
                col.append(&up.map_or_else(blank, |b| b.upcast()));
                col.append(&down.map_or_else(blank, |b| b.upcast()));
                out.append(&col);
            }
        }
    }
    out
}

pub fn diff(d: &Diff) -> gtk::Widget {
    let count = |k: DiffKind| d.lines.iter().filter(|l| l.0 == k).count();
    let head = row(8);
    let name = words(d.title.as_deref().unwrap_or("Diff"), &["code-lang"]);
    name.set_hexpand(true);
    head.append(&name);
    head.append(&words(&format!("+{}", count(DiffKind::Add)), &["small", "good-text"]));
    head.append(&words(&format!("−{}", count(DiffKind::Del)), &["small", "error-text"]));
    head.set_margin_start(14);
    head.set_margin_end(14);
    let lines = column(0);
    for (kind, line) in &d.lines {
        let l = gtk::Label::builder().label(if line.is_empty() { " " } else { line }).xalign(0.0).build();
        super::text::calm(&l);
        l.add_css_class("mono");
        l.add_css_class("diff-line");
        match kind {
            DiffKind::Add => l.add_css_class("diff-add"),
            DiffKind::Del => l.add_css_class("diff-del"),
            DiffKind::Hunk | DiffKind::Header => l.add_css_class("muted"),
            DiffKind::Context => {}
        }
        lines.append(&l);
    }
    let scroll = Sideways::new(&lines);
    let out = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(8).overflow(gtk::Overflow::Hidden).build();
    out.set_css_classes(&["code", "diff-box"]);
    out.append(&head);
    out.append(&scroll);
    out.upcast()
}

pub fn timeline(t: &Timeline) -> gtk::Widget {
    let p = plate(0);
    if let Some(title) = &t.title {
        let l = words(title, &["plate-title"]);
        l.set_margin_bottom(12);
        p.append(&l);
    }
    let last = t.events.len().saturating_sub(1);
    for (i, e) in t.events.iter().enumerate() {
        let line = row(14);
        let rail = gtk::Overlay::builder().width_request(10).build();
        let track = gtk::Box::builder().halign(gtk::Align::Center).build();
        track.add_css_class("rail");
        track.set_margin_top(if i == 0 { 8 } else { 0 });
        track.set_visible(last > 0);
        if i == last {
            track.set_valign(gtk::Align::Start);
            track.set_height_request(8);
        }
        rail.set_child(Some(&track));
        let d = gtk::Box::builder().halign(gtk::Align::Center).valign(gtk::Align::Start).margin_top(4).build();
        d.add_css_class("rail-dot");
        rail.add_overlay(&d);
        line.append(&rail);
        let col = column(2);
        col.set_hexpand(true);
        col.set_margin_bottom(if i == last { 0 } else { 16 });
        col.append(&words(&e.when, &["small", "muted"]));
        col.append(&text(&e.title, &["name"]));
        if let Some(d) = &e.detail {
            col.append(&text(d, &["dim"]));
        }
        line.append(&col);
        p.append(&line);
    }
    p.upcast()
}

fn compare(c: &Compare) -> gtk::Widget {
    let p = plate(8);
    if let Some(t) = &c.title {
        p.append(&words(t, &["plate-title"]));
    }
    let grid = gtk::Grid::builder().column_homogeneous(true).column_spacing(16).build();
    // The place above the names of the rows.
    grid.attach(&words("", &[]), 0, 0, 2, 1);
    for (i, side) in c.sides.iter().enumerate() {
        let picked = c.pick == Some(i);
        let col = column(0);
        col.add_css_class("c-words");
        col.set_margin_bottom(8);
        col.append(&words(side, if picked { &["name", "accent-text"] } else { &["name"] }));
        if picked {
            col.append(&words("Pick", &["small", "accent-text"]));
        }
        grid.attach(&col, 2 + 3 * i as i32, 0, 3, 1);
    }
    for (r, [label, a, b]) in c.rows.iter().enumerate() {
        let y = r as i32 * 2 + 1;
        let line = gtk::Box::new(gtk::Orientation::Horizontal, 0);
        line.add_css_class("cell-line");
        grid.attach(&line, 0, y, 8, 1);
        let put = |l: gtk::Label, x: i32, w: i32| {
            l.set_margin_top(9);
            l.set_margin_bottom(9);
            l.set_valign(gtk::Align::Start);
            grid.attach(&l, x, y + 1, w, 1);
        };
        put(words(label, &["small", "muted"]), 0, 2);
        put(text(a, if c.pick == Some(0) { &["accent-text"] } else { &[] }), 2, 3);
        put(text(b, if c.pick == Some(1) { &["accent-text"] } else { &[] }), 5, 3);
    }
    p.append(&grid);
    p.upcast()
}

/// The site of a web address, without `www.`.
pub fn site(url: &str) -> &str {
    let rest = url.split_once("://").map_or(url, |r| r.1);
    let host = rest.split(['/', '?', '#']).next().unwrap_or(rest);
    let host = host.rsplit_once('@').map_or(host, |h| h.1);
    host.strip_prefix("www.").unwrap_or(host)
}

pub fn sources(env: &Rc<Env>, all: &[Source]) -> gtk::Widget {
    let p = plate(2);
    p.append(&words("Sources", &["small", "dim"]));
    for (i, s) in all.iter().enumerate() {
        let line = row(10);
        let n = words(&format!("{}", i + 1), &["small", "muted", "nums", "list-mark"]);
        n.set_width_chars(2);
        n.set_valign(gtk::Align::Start);
        n.set_margin_top(2);
        line.append(&n);
        let col = column(0);
        col.set_hexpand(true);
        col.append(&words(&s.title, &["goes"]));
        // Where it goes is always said, a note comes beside it.
        let place = if s.is_file() { s.target.rsplit('/').next().unwrap_or("") } else { site(&s.target) };
        let under = words(&s.note.as_ref().map_or_else(|| place.to_owned(), |n| format!("{n} · {place}")), &["small", "muted"]);
        col.append(&under);
        line.append(&col);
        let sign = words(if s.is_file() { "↓" } else { "↗" }, &["dim", "sign"]);
        sign.set_valign(gtk::Align::Center);
        line.append(&sign);
        let b = gtk::Button::builder().child(&line).build();
        b.add_css_class("fold-line");
        b.update_property(&[gtk::accessible::Property::Label(&format!("{}, {place}", s.title))]);
        if s.is_file() {
            let path = read::safe_path(&s.target).unwrap_or_default().to_owned();
            rich_media::saves(env, &b, &path, place, Some(&under));
        } else {
            b.set_tooltip_text(Some(&s.target));
            let (env, url) = (env.clone(), s.target.clone());
            b.connect_clicked(move |b| env.open_link(b, &url));
        }
        p.append(&b);
    }
    p.upcast()
}

fn gauge(g: &Gauge) -> gtk::Widget {
    let p = plate(8);
    if let Some(t) = &g.title {
        p.append(&words(t, &["plate-title"]));
    }
    let (value, over) = (format!("{}{}", read::plain(g.value), g.unit), g.over());
    p.append(&pair(&g.label, &value, &["name"], &["dim", "nums"]));
    p.append(&rich_chart::bar(&format!("{} {value}", g.label), g.fill(), g.mark(), move |pen| if over { pen.c.error } else { pen.c.accent }));
    let ends = pair(&read::plain(g.min), &read::plain(g.max), &["small", "muted"], &["small", "muted"]);
    ends.remove_css_class("c-pair");
    p.append(&ends);
    if let Some(t) = g.threshold {
        let line = format!("{} {}{}", if over { "Over the limit of" } else { "Limit" }, read::plain(t), g.unit);
        p.append(&words(&line, if over { &["small", "error-text"] } else { &["small", "muted"] }));
    }
    if let Some(n) = &g.note {
        p.append(&words(n, &["small", "dim"]));
    }
    p.upcast()
}

pub fn weather(w: &Weather) -> gtk::Widget {
    let deg = |v: f64| format!("{}°", read::plain(v));
    let p = plate(14);
    p.append(&words(&w.place, &["plate-title"]));
    if let Some(n) = &w.now {
        let line = row(14);
        line.append(&words(&deg(n.temp), &["big", "nums"]));
        let col = column(2);
        col.set_valign(gtk::Align::Center);
        col.set_hexpand(true);
        col.append(&words(&capital(&n.cond), &[]));
        let wind = if w.metric { "km/h" } else { "mph" };
        let bits: Vec<String> = [n.feels.map(|v| format!("Feels {}", deg(v))), n.wind.map(|v| format!("Wind {} {wind}", read::plain(v))), n.humidity.map(|v| format!("Humidity {}%", read::plain(v)))].into_iter().flatten().collect();
        if !bits.is_empty() {
            col.append(&words(&bits.join(" · "), &["small", "dim"]));
        }
        line.append(&col);
        p.append(&line);
    }
    if !w.hours.is_empty() {
        let hours = Columns::new(62, 12);
        let rain = w.hours.iter().any(|h| h.rain.is_some());
        for (i, h) in w.hours.iter().enumerate() {
            let col = column(2);
            col.add_css_class("hour");
            col.add_css_class("c-row");
            let time = h.time.rsplit('T').next().unwrap_or(&h.time);
            let time = read::time(time.get(..5).unwrap_or(time)).map_or_else(|| time.to_owned(), |(h, m)| clock((h, m)).replace(":00 ", " "));
            let all = [(time, if i == 0 { "small" } else { "dim" }), (deg(h.temp), "name"), (h.rain.map(|r| format!("{}%", read::plain(r))).unwrap_or_default(), "info-text")];
            if i == 0 {
                col.add_css_class("now");
            }
            for (n, (t, class)) in all.iter().enumerate().filter(|(n, _)| *n < 2 || rain) {
                let l = words(t, &[class, "nums"]);
                l.set_xalign(0.5);
                if n != 1 {
                    l.add_css_class("small");
                }
                col.append(&l);
            }
            col.set_tooltip_text(Some(&capital(&h.cond)));
            hours.append(&col);
        }
        p.append(&hours);
    }
    if !w.days.is_empty() {
        let grid = gtk::Grid::builder().column_spacing(16).row_spacing(8).build();
        for (r, d) in w.days.iter().enumerate() {
            let r = r as i32;
            let cond = words(&capital(&d.cond), &["dim"]);
            cond.set_hexpand(true);
            grid.attach(&words(&day_name(&d.date), &[]), 0, r, 1, 1);
            grid.attach(&cond, 1, r, 1, 1);
            if let Some(a) = d.amount {
                grid.attach(&words(&format!("{} {}", read::plain(a), if w.metric { "mm" } else { "in" }), &["small", "info-text"]), 2, r, 1, 1);
            }
            for (x, v, class) in [(3, d.min, "dim"), (4, d.max, "name")] {
                let l = words(&deg(v), &["nums", class]);
                l.set_xalign(1.0);
                grid.attach(&l, x, r, 1, 1);
            }
        }
        p.append(&grid);
    }
    p.upcast()
}

pub fn board(ctx: &Rc<Ctx>, b: &Board) -> gtk::Widget {
    let p = plate(14);
    if let Some(t) = &b.title {
        p.append(&words(t, &["plate-title"]));
    }
    let lanes = Columns::new(190, 3);
    for (status, name, class) in [(BoardStatus::Deployed, "Deployed", "deployed"), (BoardStatus::Ready, "Ready — not deployed", "ready"), (BoardStatus::Next, "Next", "next")] {
        let rows: Vec<&BoardRow> = b.rows.iter().filter(|r| r.status == status).collect();
        let lane = column(12);
        lane.set_margin_bottom(6);
        let head = row(8);
        head.append(&dot(class));
        head.append(&words(name, &["small", "dim"]));
        head.append(&words(&rows.len().to_string(), &["small", "muted"]));
        lane.append(&head);
        for r in rows {
            let col = column(2);
            col.append(&words(&r.title, &["name"]));
            if let Some(d) = &r.detail {
                col.append(&words(d, &["dim"]));
            }
            if let Some(v) = &r.version {
                col.append(&words(&format!("v{v}"), &["small", "muted"]));
            }
            if let Some(send) = &r.send {
                let ship = pill("Ship it", true);
                ship.set_margin_top(6);
                ship.set_tooltip_text(Some(send));
                ship.update_property(&[gtk::accessible::Property::Label(&format!("Ship it: {}", r.title))]);
                rich_act::sends(ctx, &ship, send);
                col.append(&ship);
            }
            lane.append(&col);
        }
        lanes.append(&lane);
    }
    p.append(&lanes);
    if let Some(f) = &b.footer {
        p.append(&words(f, &["small", "muted"]));
    }
    p.upcast()
}

// ---- a subagent ----

/// A subagent at work: what it does, how long, its last step, and what came of it. `retry`
/// asks for the same again.
pub fn subagent(s: &Subagent, retry: impl Fn() -> bool + 'static) -> gtk::Widget {
    let p = plate(8);
    let head = row(8);
    let dot = dot(match s.state {
        SubState::Queued => "next",
        SubState::Running => "ready",
        SubState::Done => "deployed",
        SubState::Failed => "failed",
    });
    let name = words(&s.description, &[]);
    name.set_wrap(false);
    name.set_ellipsize(pango::EllipsizeMode::End);
    name.set_hexpand(true);
    name.set_tooltip_text(Some(&s.description));
    head.append(&dot);
    head.append(&name);
    head.append(&words(&s.meta(), &["small", "muted", "nums"]));
    p.append(&head);
    let under = column(4);
    under.set_margin_start(16);
    match s.state {
        SubState::Running => s.step.iter().for_each(|t| under.append(&words(t, &["dim"]))),
        SubState::Done => {
            if let Some(result) = &s.result {
                let show = action("Show result");
                show.set_halign(gtk::Align::Start);
                show.add_css_class("lead");
                let said = text(result, &["small", "dim"]);
                said.set_visible(false);
                let weak = said.downgrade();
                show.connect_clicked(move |b| {
                    let Some(l) = weak.upgrade() else { return };
                    l.set_visible(!l.is_visible());
                    b.set_label(if l.is_visible() { "Hide result" } else { "Show result" });
                });
                under.append(&show);
                under.append(&said);
            }
        }
        SubState::Failed => {
            under.append(&words(s.error.as_deref().unwrap_or("The subagent failed."), &["error-text"]));
            let again = action("Retry");
            again.set_halign(gtk::Align::Start);
            again.add_css_class("lead");
            again.connect_clicked(move |b| {
                b.set_sensitive(!retry());
            });
            under.append(&again);
        }
        SubState::Queued => {}
    }
    if under.first_child().is_some() {
        p.append(&under);
    }
    p.upcast()
}

#[cfg(test)]
mod tests {
    use super::*;
    use hearth_core::rich::Cell as Td;

    #[test]
    fn a_link_says_where_it_goes_and_opens_only_the_web_and_mail() {
        assert_eq!(
            with_targets("a <a href=\"https://x.example/?a=1&amp;b\">b</a> <a href=\"mailto:a@example.com\">c</a>"),
            "a <a href=\"https://x.example/?a=1&amp;b\" title=\"https://x.example/?a=1&amp;b\">b</a> <a href=\"mailto:a@example.com\" title=\"mailto:a@example.com\">c</a>"
        );
        assert_eq!(with_targets("no links"), "no links");
        assert_eq!(with_targets("<tt>a -&gt; b</tt>"), "<tt><span font_features=\"liga=0, clig=0, calt=0, dlig=0\">a -&gt; b</span></tt>");
        assert!(["https://example.com", "HTTP://example.com/a", "mailto:a@example.com"].iter().all(|u| link_allowed(u)));
        let long = format!("https://example.com/{}", "a".repeat(2048));
        for bad in ["file:///etc/passwd", "javascript:alert(1)", "https://", "https://a b", "ssh://x", "", "geo:1,2", "https://a\nb", &long] {
            assert!(!link_allowed(bad), "{bad}");
        }
        assert_eq!((site("https://www.example.com/a?b"), site("http://user@example.com#x")), ("example.com", "example.com"));
    }

    #[test]
    fn a_table_sorts_numbers_as_numbers() {
        let col = |v: &[&str]| Table { head: vec![Td::plain("h")], rows: v.iter().map(|c| vec![Td::plain(c)]).collect(), right: vec![false] };
        assert_eq!(sorted(&col(&["$10", "9", "1,000"]), 0, true), vec![1, 0, 2]);
        assert_eq!(sorted(&col(&["b", "A", "10"]), 0, true), vec![2, 1, 0]);
        assert_eq!(sorted(&col(&["b", "A", "10"]), 0, false), vec![0, 1, 2]);
        assert_eq!(sorted(&col(&["x"]), 3, true), vec![0], "a short row does no harm");
    }

    #[test]
    fn times_and_words() {
        assert_eq!([clock((0, 5)), clock((12, 0)), clock((9, 30)), clock((23, 59))], ["12:05 AM", "12:00 PM", "9:30 AM", "11:59 PM"]);
        assert_eq!(capital("partly-cloudy"), "Partly cloudy");
        assert_eq!(day_name("soon"), "soon");
    }
}
