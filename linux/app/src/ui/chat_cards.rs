//! Live cards inside an answer (docs/backend/PROTOCOL.md, "Live cards in a chat"). Where an answer
//! has the block of one, the card is drawn with its values of now, in the room that block had: new
//! values are put in place, the room never gets less, and more room is made without a scroll.

use std::cell::{Cell, OnceCell, RefCell};
use std::collections::HashMap;
use std::rc::{Rc, Weak};
use std::time::{Duration, Instant};

use adw::prelude::*;
use adw::subclass::prelude::*;
use gtk::glib;
use hearth_core::api::ApiError;
use hearth_core::chat_cards::{self as rules, Card, Cards, Kept, Made};
use hearth_core::json::JsonExt;
use hearth_core::layout::{FAILED, OFFLINE};
use hearth_core::live::{self as words, Line, State, LOOK_EVERY, LOOK_HOLDS};
use hearth_core::rich_store;
use hearth_core::rich_ui::Ui;
use serde_json::Value;

use super::chat_pane::ChatPane;
use super::rich::{self, column, Ctx};
use super::{attach, inbox, live, rich_layout, rt, scale, shell, App, View};

/// A card made by the assistant that no answer has is not the block of an answer.
const LOOSE: usize = 1000;

mod imp {
    use super::*;

    /// The room of one card. While its width stays it never gets lower.
    #[derive(Default)]
    pub struct Held {
        pub child: OnceCell<gtk::Box>,
        /// The width, the size of the interface, and the height that was given for them.
        pub room: Cell<(i32, f64, i32)>,
        pub(super) what: OnceCell<super::What>,
        /// What was drawn into it: the layout, and the line under it.
        pub drawn: RefCell<Option<Ui>>,
        pub content: RefCell<Option<gtk::Widget>>,
        pub foot: RefCell<Option<gtk::Button>>,
        pub title: OnceCell<gtk::Label>,
    }

    #[glib::object_subclass]
    impl ObjectSubclass for Held {
        const NAME: &'static str = "HearthHeldCard";
        type Type = super::Held;
        type ParentType = gtk::Widget;
    }

    impl ObjectImpl for Held {
        fn constructed(&self) {
            self.parent_constructed();
            let child = column(8);
            child.set_parent(&*self.obj());
            let _ = self.child.set(child);
        }

        fn dispose(&self) {
            self.child.get().iter().for_each(|c| c.unparent());
        }
    }

    impl WidgetImpl for Held {
        fn request_mode(&self) -> gtk::SizeRequestMode {
            gtk::SizeRequestMode::HeightForWidth
        }

        fn measure(&self, orientation: gtk::Orientation, for_size: i32) -> (i32, i32, i32, i32) {
            let Some(child) = self.child.get() else { return (0, 0, -1, -1) };
            let (least, natural, _, _) = child.measure(orientation, for_size);
            let (width, size, held) = self.room.get();
            if orientation == gtk::Orientation::Vertical && for_size == width && size == scale::drawn() {
                return (least.max(held), natural.max(held), -1, -1);
            }
            (least, natural, -1, -1)
        }

        fn size_allocate(&self, width: i32, height: i32, _baseline: i32) {
            self.room.set((width, scale::drawn(), height));
            if let Some(child) = self.child.get() {
                child.allocate(width, height, -1, None);
            }
        }
    }
}

glib::wrapper! {
    pub struct Held(ObjectSubclass<imp::Held>)
        @extends gtk::Widget,
        @implements gtk::Accessible, gtk::Buildable, gtk::ConstraintTarget;
}

/// Which card stands there, and what is drawn when this chat has none with that id.
struct What {
    ctx: Rc<Ctx>,
    pane: Weak<ChatPane>,
    id: String,
    index: usize,
    at: String,
    /// The block as it was written, or the title of a card that is in no answer.
    written: Result<Ui, String>,
}

impl Held {
    fn new(pane: &Rc<ChatPane>, what: What) -> Held {
        let me: Held = glib::Object::new();
        let title = what.written.as_ref().err().cloned();
        let _ = me.imp().what.set(what);
        if let (Some(title), Some(child)) = (title, me.imp().child.get()) {
            let l = rich::words(&title, &["plate-title"]);
            child.append(&l);
            let _ = me.imp().title.set(l);
        }
        me.put(&pane.live);
        pane.live.has(&me);
        me
    }

    /// Draws the card as it is known now. What did not change is not touched.
    fn put(&self, here: &Here) {
        let i = self.imp();
        let (Some(what), Some(child)) = (i.what.get(), i.child.get()) else { return };
        let cards = here.cards.borrow();
        let store = what.ctx.env.store.borrow().clone();
        // One that took the app down is not drawn again: the block stands there as it was written.
        let card = cards.all.get(&what.id).filter(|c| !store.is_bad(&rich_store::key(&c.ui)));
        let ui = card.map(|c| &c.ui).or(what.written.as_ref().ok());
        if let (Some(l), Some(title)) = (i.title.get(), card.map(|c| c.title.as_str()).filter(|t| !t.is_empty())) {
            l.set_label(title);
        }
        // Under the work that made it, only one that was forgotten.
        if what.written.is_err() {
            self.set_visible(!card.is_some_and(rules::Card::replaced));
        }
        let gone = ui.is_none() && cards.loaded;
        if i.drawn.borrow().as_ref() != ui || i.content.borrow().is_none() && (ui.is_some() || gone) {
            if let Some(old) = i.content.take() {
                child.remove(&old);
            }
            let now = match ui {
                Some(ui) => Some(rich_layout::layout(&what.ctx, ui, what.index, &what.at)),
                None => gone.then(|| rich::words(rules::GONE, &["small", "muted"]).upcast()),
            };
            now.iter().for_each(|w| child.insert_child_after(w, i.title.get()));
            i.content.replace(now);
            i.drawn.replace(ui.cloned());
        }
        let line = card.and_then(|c| here.line(c));
        let foot = i.foot.borrow().clone();
        match (line, foot) {
            (Some(line), Some(foot)) => live::say(&foot, &line),
            (Some(line), None) => {
                let foot = live::foot(&line);
                let (pane, id) = (what.pane.clone(), what.id.clone());
                foot.connect_clicked(move |b| pane.upgrade().iter().for_each(|p| p.live.pressed(b, &id)));
                child.append(&foot);
                i.foot.replace(Some(foot));
            }
            (None, Some(foot)) => {
                child.remove(&foot);
                i.foot.take();
            }
            (None, None) => {}
        }
    }

    /// Whether drawing it again would change more than the words of its line.
    fn is_other(&self, here: &Here) -> bool {
        let i = self.imp();
        let Some(what) = i.what.get() else { return false };
        let cards = here.cards.borrow();
        let card = cards.all.get(&what.id);
        i.drawn.borrow().as_ref() != card.map(|c| &c.ui).or(what.written.as_ref().ok()) || card.is_some_and(|c| c.live.is_some()) != i.foot.borrow().is_some()
    }
}

/// The block of an answer that is a live card. `None`: an ordinary one, or not in the open chat.
pub fn slot(ctx: &Rc<Ctx>, ui: &Ui, index: usize, at: &str) -> Option<gtk::Widget> {
    let (id, pane) = (rules::id_of(ui)?.to_owned(), ctx.pane()?);
    let what = What { ctx: ctx.clone(), pane: Rc::downgrade(&pane), id, index, at: at.to_owned(), written: Ok(ui.clone()) };
    Some(Held::new(&pane, what).upcast())
}

/// One the assistant made and did not put into its answer, under the work that made it.
pub fn loose(pane: &Rc<ChatPane>, made: &Made, key: &str, entry: &str) -> gtk::Widget {
    let ctx = Ctx::new(pane, key);
    ctx.set(entry, false);
    let title = if made.title.is_empty() { "Live card" } else { &made.title };
    let what = What { at: ctx.id(LOOSE), ctx, pane: Rc::downgrade(pane), id: made.id.clone(), index: LOOSE, written: Err(title.to_owned()) };
    Held::new(pane, what).upcast()
}

/// What a row of the menu does with a card: its chat, and its id.
type Act = Box<dyn Fn(&Rc<App>, &str, &str)>;
type Press = Box<dyn Fn(&gtk::Button, &str)>;

/// What the open chat draws its live cards from.
#[derive(Default)]
pub struct Here {
    cards: RefCell<Cards>,
    /// The words for one that is being read now, and whether there is a connection.
    reading: RefCell<Vec<String>>,
    online: Cell<bool>,
    slots: RefCell<Vec<glib::WeakRef<Held>>>,
    on_slot: RefCell<Option<Box<dyn Fn()>>>,
    on_press: RefCell<Option<Press>>,
}

impl Here {
    fn line(&self, card: &Card) -> Option<Line> {
        if self.reading.borrow().contains(&card.id) {
            return Some(Line { words: words::REFRESHING.to_owned(), warns: false });
        }
        card.line(shell::clock().0, self.online.get())
    }

    fn has(&self, slot: &Held) {
        self.slots.borrow_mut().push(slot.downgrade());
        self.on_slot.borrow().iter().for_each(|f| f());
    }

    fn pressed(&self, at: &gtk::Button, id: &str) {
        self.on_press.borrow().iter().for_each(|f| f(at, id));
    }

    fn slots(&self) -> Vec<Held> {
        let mut all = self.slots.borrow_mut();
        all.retain(|s| s.upgrade().is_some());
        all.iter().filter_map(|s| s.upgrade()).filter(|s| s.root().is_some()).collect()
    }

    /// `text` of an answer with the values that are shown.
    pub fn shown(&self, text: &str) -> String {
        rules::shown(text, &self.cards.borrow().all, &|at| inbox::offset_at(at))
    }
}

impl ChatPane {
    /// Draws the live cards of the page again: in place, and nobody sees the page move.
    fn draw_live(self: &Rc<Self>) {
        for slot in self.live.slots() {
            // What the person has selected stays until they let go of it.
            if !slot.is_other(&self.live) || !self.picks.touches(slot.upcast_ref()) {
                self.swap_in(slot.upcast_ref(), || slot.put(&self.live));
            }
        }
    }
}

/// A card that is being kept somewhere.
struct Keeping {
    profile: String,
    page: bool,
    project: Option<String>,
    /// A person has to say yes first.
    asks: bool,
    /// How it ended, heard before the answer to the call.
    early: Option<Value>,
}

/// What Undo takes back: a revision of Home, or of a project's page.
struct Back {
    profile: String,
    project: Option<String>,
    rev: i64,
    previous: i64,
}

/// What the app knows of the live cards in chats.
#[derive(Default)]
pub struct ChatCards {
    known: RefCell<HashMap<String, Cards>>,
    /// Counts what the server said by itself: an answer asked for before is old.
    turns: RefCell<HashMap<String, u64>>,
    /// When the server was last told that somebody looks at a chat, since the connection came.
    looked: RefCell<HashMap<String, Instant>>,
    keeping: RefCell<HashMap<(String, String, bool), Keeping>>,
    undo: RefCell<Option<Back>>,
    due: Cell<bool>,
    ticks: Cell<bool>,
}

impl ChatCards {
    fn turn(&self, chat: &str) -> u64 {
        self.turns.borrow().get(chat).copied().unwrap_or(0)
    }
}

impl App {
    fn open_chat_id(&self) -> Option<String> {
        self.session.borrow().as_ref().filter(|s| s.view == View::Chat).and_then(|s| s.open_id.clone())
    }

    /// The open chat, while a person can see its live cards: it is on screen, nothing covers it,
    /// and it has some.
    pub(super) fn cards_shown(&self) -> Option<String> {
        let pane = &self.shell.pane;
        let covered = self.shell.chat_split.is_collapsed() && self.shell.chat_split.shows_sidebar();
        if !self.features().chat_cards || self.window.is_suspended() || covered || !pane.scroller.is_mapped() || pane.live.slots().is_empty() {
            return None;
        }
        self.open_chat_id()
    }

    /// The page hears what is known of its live cards. Before its rows are made, or they would be
    /// drawn as they were written first.
    pub(super) fn fill_chat_cards(&self) {
        let here = &self.shell.pane.live;
        let chat = self.session.borrow().as_ref().and_then(|s| s.open_id.clone());
        let now = chat.filter(|_| self.features().chat_cards).and_then(|c| self.chat_cards.known.borrow().get(&c).cloned()).unwrap_or_default();
        here.reading.replace(now.all.keys().filter(|id| self.is_reading(id)).cloned().collect());
        here.cards.replace(now);
        here.online.set(self.online());
    }

    pub(super) fn draw_chat_cards(self: &Rc<Self>) {
        self.fill_chat_cards();
        self.shell.pane.draw_live();
        self.look_at_chat();
        if self.chat_cards.ticks.get() || self.cards_shown().is_none() {
            return;
        }
        // The ages go on, and the server hears that somebody still looks.
        self.chat_cards.ticks.set(true);
        let weak = Rc::downgrade(self);
        glib::timeout_add_seconds_local_once(30, move || {
            weak.upgrade().iter().for_each(|app| {
                app.chat_cards.ticks.set(false);
                app.draw_chat_cards();
            });
        });
    }

    /// The same right after what goes on now, once.
    fn draw_chat_cards_soon(self: &Rc<Self>) {
        if self.chat_cards.due.replace(true) {
            return;
        }
        let weak = Rc::downgrade(self);
        glib::idle_add_local_once(move || {
            weak.upgrade().iter().for_each(|app| {
                app.chat_cards.due.set(false);
                app.draw_chat_cards();
            });
        });
    }

    /// Says that somebody looks, once a minute. While nobody looked the server sent no event, so
    /// then the cards are read again, which says it too.
    fn look_at_chat(self: &Rc<Self>) {
        let Some(chat) = self.cards_shown().filter(|_| self.online()) else { return };
        let since = self.chat_cards.looked.borrow().get(&chat).map(Instant::elapsed);
        // Asked every half minute, by timers that are never exact.
        if since.is_some_and(|s| s + Duration::from_secs(5) < LOOK_EVERY) {
            return;
        }
        self.chat_cards.looked.borrow_mut().insert(chat.clone(), Instant::now());
        let loaded = self.chat_cards.known.borrow().get(&chat).is_some_and(|c| c.loaded);
        if !loaded || since.is_none_or(|s| s >= LOOK_HOLDS) {
            return self.read_chat_cards(&chat);
        }
        let Some((api, ..)) = self.place() else { return };
        let app = self.clone();
        glib::spawn_future_local(async move {
            let of = chat.clone();
            if let Err(ApiError::Unreachable) = rt::net(async move { api.look_at_chat(&of).await }).await {
                app.chat_cards.looked.borrow_mut().remove(&chat);
            }
        });
    }

    /// Reads the live cards of `chat`. What could not be read stays as it was.
    fn read_chat_cards(self: &Rc<Self>, chat: &str) {
        let Some((api, ..)) = self.place().filter(|_| self.features().chat_cards) else { return };
        let (app, generation, chat) = (self.clone(), self.generation(), chat.to_owned());
        glib::spawn_future_local(async move {
            for _ in 0..3 {
                let turn = app.chat_cards.turn(&chat);
                let (api, of) = (api.clone(), chat.clone());
                let got = rt::net(async move { api.chat_cards(&of).await }).await;
                if app.generation() != generation {
                    return;
                }
                if app.chat_cards.turn(&chat) != turn {
                    continue;
                }
                match got {
                    Ok(cards) => app.chat_cards.known.borrow_mut().insert(chat, cards),
                    // The chat is gone, or the server has no such cards any more.
                    Err(ApiError::Server { status: 404, .. }) => app.chat_cards.known.borrow_mut().remove(&chat),
                    Err(_) => break,
                };
                return app.draw_chat_cards();
            }
            // The next look tries again.
            app.chat_cards.looked.borrow_mut().remove(&chat);
        });
    }

    /// After something was done to one of them: the event about it comes only while somebody looks.
    pub(super) fn reread_chat_cards(self: &Rc<Self>) {
        self.cards_shown().iter().for_each(|chat| self.read_chat_cards(chat));
    }

    /// `chat.card` of the server.
    pub(super) fn chat_card_pushed(self: &Rc<Self>, frame: &Value) {
        let Some(chat) = frame.str_at("chatId") else { return };
        *self.chat_cards.turns.borrow_mut().entry(chat.to_owned()).or_default() += 1;
        self.chat_cards.known.borrow_mut().entry(chat.to_owned()).or_default().pushed(frame);
        if self.open_chat_id().as_deref() == Some(chat) {
            self.draw_chat_cards();
        }
        self.lives_changed();
    }

    /// The connection came or went.
    pub(super) fn chat_cards_link(self: &Rc<Self>) {
        if !self.online() {
            self.chat_cards.looked.borrow_mut().clear();
        }
        self.draw_chat_cards();
    }

    /// Another server: nothing of the last one's counts.
    pub(super) fn forget_chat_cards(&self) {
        self.chat_cards.known.borrow_mut().clear();
        self.chat_cards.looked.borrow_mut().clear();
        self.chat_cards.keeping.borrow_mut().clear();
        self.chat_cards.undo.take();
    }

    // ---- what can be done with one

    fn chat_card_menu(self: &Rc<Self>, at: &gtk::Button, id: &str) {
        let Some(chat) = self.open_chat_id() else { return };
        let Some(card) = self.chat_cards.known.borrow().get(&chat).and_then(|c| c.all.get(id).cloned()) else { return };
        let Some(live) = &card.live else { return };
        let (off, rests) = (live.state == State::Off, live.rests());
        let mut rows = Vec::new();
        let mut row = |icon, name, act: Act| {
            let (chat, id) = (chat.clone(), id.to_owned());
            rows.push(self.menu_row(icon, name, move |app| act(app, &chat, &id)));
        };
        if off {
            row("retry", rules::SWITCH_ON, Box::new(|app, chat, id| app.switch_chat_card(chat, id, true)));
        } else if !rests {
            row("retry", words::REFRESH, Box::new(|app, _, id| app.refresh_live(id)));
        }
        if card.home && !rests {
            row("home", rules::KEEP_HOME, Box::new(|app, chat, id| app.keep_chat_card(chat, id, false)));
        }
        if card.page && !rests {
            row("pin", rules::KEEP_PAGE, Box::new(|app, chat, id| app.keep_chat_card(chat, id, true)));
        }
        if !off && !rests {
            row("stop", rules::SWITCH_OFF, Box::new(|app, chat, id| app.switch_chat_card(chat, id, false)));
        }
        row("gear", words::TITLE, Box::new(|app, _, _| app.open_live()));
        attach::menu_with(at, live.why(), rows);
    }

    fn switch_chat_card(self: &Rc<Self>, chat: &str, id: &str, on: bool) {
        let Some((api, profile, _)) = self.place() else { return };
        let (app, generation, chat, id) = (self.clone(), self.generation(), chat.to_owned(), id.to_owned());
        glib::spawn_future_local(async move {
            let got = rt::net(async move { api.switch_widget(&profile, &id, on).await }).await;
            if app.generation() != generation {
                return;
            }
            if let Err(e) = &got {
                app.say_at_bottom(&words::refused(e), false);
            }
            if !matches!(got, Err(ApiError::Unreachable)) {
                app.read_chat_cards(&chat);
                app.lives_changed();
            }
        });
    }

    /// A copy of it on Home, or on the page of the chat's project. The one in the chat stays.
    fn keep_chat_card(self: &Rc<Self>, chat: &str, id: &str, page: bool) {
        let Some((api, profile, _)) = self.place() else { return };
        let project = self.session.borrow().as_ref().and_then(|s| s.chats.iter().chain(s.fresh.iter().map(|f| &f.chat)).find(|c| c.id == chat).and_then(|c| c.project_id.clone()));
        let key = (chat.to_owned(), id.to_owned(), page);
        let mine = |asks| Keeping { profile: profile.clone(), page, project: project.clone().filter(|_| page), asks, early: None };
        // One that waits for an answer still waits: this is only a second press.
        let had = self.chat_cards.keeping.borrow().contains_key(&key);
        if !had {
            self.chat_cards.keeping.borrow_mut().insert(key.clone(), mine(false));
        }
        let (app, generation, back) = (self.clone(), self.generation(), mine(true));
        glib::spawn_future_local(async move {
            let (chat, id, _) = key.clone();
            let got = rt::net(async move { api.keep_card(&chat, &id, page).await }).await;
            if app.generation() != generation {
                return;
            }
            let all = &app.chat_cards.keeping;
            match got {
                Ok(Kept::Asking) => {
                    let early = {
                        let mut all = all.borrow_mut();
                        let k = all.entry(key.clone()).or_insert(back);
                        k.asks = true;
                        k.early.take()
                    };
                    match early {
                        Some(frame) => app.chat_kept_pushed(&frame),
                        // At the end the question comes in sight, and words would lie over its buttons.
                        None if app.shell.pane.follows() => app.hush(),
                        None => app.say_at_bottom(rules::ASKING, false),
                    }
                }
                Ok(Kept::There(revs, project)) => {
                    all.borrow_mut().remove(&key);
                    app.say_kept(back, revs, project);
                }
                Err(e) => {
                    if !had {
                        all.borrow_mut().remove(&key);
                    }
                    let says = match &e {
                        ApiError::Server { status: 409, message, .. } if !message.is_empty() => message.trim_end_matches('.').to_owned(),
                        ApiError::Server { .. } => rules::NOT_KEPT.to_owned(),
                        _ => OFFLINE.to_owned(),
                    };
                    app.say_at_bottom(&says, false);
                }
            }
        });
    }

    /// `chat.kept` of the server: how it ended after a question. It goes to every app of the
    /// person; only the one that asked says it.
    pub(super) fn chat_kept_pushed(self: &Rc<Self>, frame: &Value) {
        let of = |k: &str| frame.str_at(k).unwrap_or("").to_owned();
        let key = (of("chatId"), of("card"), of("place") == "page");
        let k = {
            let mut all = self.chat_cards.keeping.borrow_mut();
            let Some(k) = all.get_mut(&key) else { return };
            if !k.asks {
                k.early = Some(frame.clone());
                return;
            }
            all.remove(&key)
        };
        let Some(k) = k else { return };
        if frame.bool_at("ok") == Some(true) {
            return self.say_kept(k, frame.i64_at("rev").zip(frame.i64_at("previous")), frame.str_at("projectId").map(str::to_owned));
        }
        let why = of("message");
        self.say_at_bottom(if why.is_empty() { rules::NOT_KEPT } else { why.trim_end_matches('.') }, false);
    }

    fn say_kept(self: &Rc<Self>, k: Keeping, revs: Option<(i64, i64)>, project: Option<String>) {
        // The server knows whose page it is; an older one leaves it to where the chat was when it was asked.
        let project = project.or(k.project).filter(|_| k.page);
        // Without its project the page cannot be told from another one.
        let revs = revs.filter(|_| !k.page || project.is_some());
        self.say_at_bottom(if k.page { rules::KEPT_PAGE } else { rules::KEPT_HOME }, revs.is_some());
        self.chat_cards.undo.replace(revs.map(|(rev, previous)| Back { profile: k.profile, project, rev, previous }));
    }

    /// Another line stands at the bottom: its Undo is not this one.
    pub(super) fn drop_kept_undo(&self) {
        self.chat_cards.undo.take();
    }

    /// Undo of a card that was kept. False when the line is about something else.
    pub(super) fn unkeep(self: &Rc<Self>) -> bool {
        let Some(back) = self.chat_cards.undo.take() else { return false };
        self.chat_gone.root.set_visible(false);
        let now = match &back.project {
            Some(p) => self.page_rev(p),
            None if self.layouts.borrow().profile() != back.profile => {
                self.say_at_bottom(FAILED, false);
                return true;
            }
            None => Some(self.layouts.borrow().rev()),
        };
        if now.is_some_and(|rev| rev > back.rev) {
            self.say_at_bottom(rules::CHANGED_SINCE, false);
        } else if let Some(project) = back.project {
            self.page_back(project, back.previous);
        } else {
            self.layout_back(back.previous);
        }
        true
    }

    pub(super) fn wire_chat_cards(self: &Rc<Self>) {
        let soon = || {
            let weak = Rc::downgrade(self);
            move || weak.upgrade().iter().for_each(|app| app.draw_chat_cards_soon())
        };
        let here = &self.shell.pane.live;
        here.on_slot.replace(Some(Box::new(soon())));
        let weak = Rc::downgrade(self);
        here.on_press.replace(Some(Box::new(move |b, id| weak.upgrade().iter().for_each(|app| app.chat_card_menu(b, id)))));
        let look = soon();
        self.shell.pane.scroller.connect_map(move |_| look());
        let look = soon();
        self.window.connect_suspended_notify(move |_| look());
        let look = soon();
        self.shell.chat_split.connect_show_sidebar_notify(move |_| look());
    }
}
