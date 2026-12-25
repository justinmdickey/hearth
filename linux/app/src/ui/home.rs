//! Home as the assistant laid it out, in place of the empty page of a new chat. The app's own
//! lists fill it; the cards are words and figures that cannot be pressed.

use std::cell::{Cell, RefCell};
use std::rc::Rc;
use std::time::{Duration, Instant};

use adw::prelude::*;
use gtk::glib;
use hearth_core::inbox::Kind;
use hearth_core::layout::{Action, Section, BY_HEARTH};
use hearth_core::live;
use hearth_core::projects::{Project, Tone};
use hearth_core::rich_ui::Ui;

use super::columns::{Columns, WIDEST};
use super::group::{self, Group};
use super::profiles_page::named;
use super::projects::{dot, label};
use super::{rich, rich_layout, shell, App};

/// A press this soon after things moved was meant for what stood there before.
pub const SETTLE: Duration = Duration::from_millis(400);

#[derive(Clone, Debug, PartialEq)]
pub struct Line {
    pub chat: String,
    pub title: String,
    pub second: String,
    pub value: String,
    pub kind: Option<Kind>,
    /// It is being worked on now.
    pub live: bool,
    pub strong: bool,
}

/// One piece of the page, as drawn: the same again is not drawn anew.
#[derive(Clone, Debug, PartialEq)]
pub enum Piece {
    /// The layout could not be shown.
    Problem(&'static str),
    /// A line in the place of what is not there.
    Hint(&'static str),
    Actions(Vec<Action>),
    Card {
        id: String,
        title: String,
        ui: Box<Ui>,
        /// Which live card it is, and the line about how fresh it is.
        live: Option<(String, live::Line)>,
    },
    Inbox {
        needs: usize,
        rows: Vec<Line>,
        more: bool,
    },
    Projects {
        rows: Vec<(Project, String)>,
        more: bool,
    },
    Chats(Vec<Line>),
}

impl Piece {
    /// The same live card, with other values or another age.
    fn same_card(&self, other: &Piece) -> bool {
        match (self, other) {
            (Piece::Card { id: a, title: s, live: Some(l), .. }, Piece::Card { id: b, title: t, live: Some(m), .. }) => a == b && s == t && l.0 == m.0,
            _ => false,
        }
    }
}

/// Puts what is new on a live card into the widgets that are there: it neither flashes nor jumps.
fn renew(app: &Rc<App>, old: &Piece, new: &Piece, card: &gtk::Widget, nth: usize) {
    let (Piece::Card { ui: was, .. }, Piece::Card { ui, live: Some((_, line)), .. }) = (old, new) else { return };
    if was != ui {
        if let Some((block, parent)) = named(card, BLOCK).and_then(|b| b.parent().map(|p| (b, p))) {
            let now = still(app, ui, nth);
            now.insert_after(&parent, Some(&block));
            block.unparent();
        }
    }
    named(card, super::live::LINE).and_downcast::<gtk::Button>().iter().for_each(|b| super::live::say(b, line));
}

/// What the assistant wrote on a card.
const BLOCK: &str = "card-block";

fn still(app: &Rc<App>, ui: &Ui, nth: usize) -> gtk::Widget {
    let ctx = rich::Ctx::still(&app.shell.pane.rich.still(), "home");
    let inside = rich_layout::layout(&ctx, ui, nth, "home");
    only_words(&inside);
    let block = gtk::Box::builder().name(BLOCK).orientation(gtk::Orientation::Vertical).build();
    block.append(&inside);
    block.upcast()
}

pub struct Home {
    pub root: gtk::ScrolledWindow,
    pieces: Pieces,
}

/// Pieces in one parent: only what is new is drawn, and what stays the same does not move. Home and
/// a project's page draw theirs with it.
pub struct Pieces {
    at: gtk::Widget,
    now: RefCell<Vec<(Piece, gtk::Widget)>>,
    moved: Cell<Option<Instant>>,
}

impl Home {
    pub fn new() -> Home {
        let page = Columns::flowing();
        page.set_valign(gtk::Align::Center);
        page.set_margin_top(20);
        page.set_margin_bottom(20);
        page.set_margin_start(20);
        page.set_margin_end(20);
        let clamp = adw::Clamp::builder().unit(adw::LengthUnit::Px).maximum_size(WIDEST).tightening_threshold(WIDEST).child(&page).build();
        let root = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).vexpand(true).visible(false).child(&clamp).build();
        super::rubber::band(&root);
        Home { root, pieces: Pieces::new(&page) }
    }

    pub fn clear(&self) {
        self.root.set_visible(false);
        self.pieces.clear();
    }

    /// Draws what is not there yet. True when something was drawn.
    fn show(&self, app: &Rc<App>, pieces: Vec<Piece>) -> bool {
        let seen = self.root.is_visible();
        let drawn = self.pieces.show(app, pieces, seen);
        self.root.set_visible(true);
        drawn || !seen
    }
}

impl Pieces {
    pub fn new(at: &impl IsA<gtk::Widget>) -> Pieces {
        Pieces { at: at.clone().upcast(), now: RefCell::default(), moved: Cell::new(None) }
    }

    pub fn clear(&self) {
        self.now.take().into_iter().for_each(|(_, w)| w.unparent());
        self.moved.set(None);
    }

    /// Whether a press counts: not right after the page changed under it.
    pub fn settled(&self) -> bool {
        self.moved.get().is_none_or(|at| at.elapsed() >= SETTLE)
    }

    /// Draws what is not there yet. `seen`: it was on screen, so what moves now moves under the
    /// pointer. True when something was drawn.
    pub fn show(&self, app: &Rc<App>, pieces: Vec<Piece>, seen: bool) -> bool {
        let was = self.now.take();
        if was.iter().map(|p| &p.0).eq(pieces.iter()) {
            self.now.replace(was);
            return false;
        }
        // New values in a card that stands where it stood move nothing.
        let stays = was.len() == pieces.len() && was.iter().zip(&pieces).all(|(w, p)| w.0 == *p || w.0.same_card(p));
        if seen && !stays {
            self.moved.set(Some(Instant::now()));
        }
        let mut old = was.into_iter();
        let mut now = Vec::new();
        for (i, piece) in pieces.into_iter().enumerate() {
            let before = old.next();
            if let Some((p, w)) = before.as_ref().filter(|b| b.0 == piece) {
                now.push((p.clone(), w.clone()));
                continue;
            }
            if let Some((p, w)) = before.as_ref().filter(|b| b.0.same_card(&piece)) {
                renew(app, p, &piece, w, i);
                now.push((piece, w.clone()));
                continue;
            }
            let w = build(app, &piece, i);
            match before {
                Some((_, b)) => {
                    // The keyboard stays on the row it was on.
                    let row = group::focused(&b);
                    w.insert_after(&self.at, Some(&b));
                    b.unparent();
                    row.iter().for_each(|r| group::focus(&w, *r));
                }
                None => w.insert_before(&self.at, None::<&gtk::Widget>),
            }
            now.push((piece, w));
        }
        old.for_each(|(_, w)| w.unparent());
        self.now.replace(now);
        true
    }
}

/// Does `act` on a press, unless the page has just changed.
fn on_press(app: &Rc<App>, act: impl Fn(&Rc<App>) + 'static) -> impl Fn() + 'static {
    let weak = Rc::downgrade(app);
    move || weak.upgrade().iter().filter(|a| a.shell.pane.home.pieces.settled()).for_each(&act)
}

type Act = Box<dyn Fn()>;

/// A section of rows, each with what it does.
fn section(title: &str, rows: Vec<(gtk::Widget, Act)>, empty: Option<&str>) -> gtk::Widget {
    let g = Group::new(title);
    if let Some(words) = empty {
        let part = group::part();
        part.append(&label(words, &["dim"]));
        g.body.append(&part);
    }
    if !rows.is_empty() {
        let list = group::rows();
        list.update_property(&[gtk::accessible::Property::Label(title)]);
        let acts: Vec<Act> = rows
            .into_iter()
            .map(|(inside, act)| {
                list.append(&group::row(&inside));
                act
            })
            .collect();
        list.connect_row_activated(move |_, row| acts.get(row.index().max(0) as usize).iter().for_each(|act| act()));
        g.body.append(&list);
    }
    g.root.upcast()
}

fn quiet(text: &str) -> gtk::Widget {
    label(text, &["dim"]).upcast()
}

fn line(l: &Line) -> gtk::Widget {
    let title = gtk::Label::builder().label(&l.title).xalign(0.0).hexpand(true).ellipsize(gtk::pango::EllipsizeMode::End).build();
    if l.strong {
        title.add_css_class("strong");
    }
    let top = gtk::Box::builder().spacing(8).build();
    let tone = l.kind.map(|k| match k {
        Kind::Failed => Tone::Bad,
        Kind::Working => Tone::Live,
        Kind::Done | Kind::Snoozed => Tone::Quiet,
        _ => Tone::Act,
    });
    tone.iter().for_each(|t| {
        let d = dot(*t);
        if l.kind == Some(Kind::Done) {
            d.add_css_class("unread");
        }
        top.append(&d);
    });
    top.append(&title);
    if !l.value.is_empty() {
        top.append(&gtk::Label::builder().label(&l.value).css_classes(["small", if l.live { "accent-text" } else { "muted" }]).build());
    }
    if l.second.is_empty() {
        return top.upcast();
    }
    let all = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(1).build();
    all.append(&top);
    let second = gtk::Label::builder().label(&l.second).xalign(0.0).margin_start(16).ellipsize(gtk::pango::EllipsizeMode::End).build();
    second.add_css_class("small");
    second.add_css_class(if l.kind == Some(Kind::Failed) { "error-text" } else { "muted" });
    all.append(&second);
    all.upcast()
}

fn opens(app: &Rc<App>, l: &Line) -> (gtk::Widget, Act) {
    let id = l.chat.clone();
    (line(l), Box::new(on_press(app, move |app| app.open_chat(&id, true))))
}

fn build(app: &Rc<App>, piece: &Piece, nth: usize) -> gtk::Widget {
    match piece {
        Piece::Problem(words) => {
            let all = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(12).css_classes(["whole"]).build();
            all.append(&gtk::Label::builder().label(*words).wrap(true).justify(gtk::Justification::Center).css_classes(["dim"]).build());
            let reset = gtk::Button::builder().label("Reset").halign(gtk::Align::Center).css_classes(["pill", "outline"]).build();
            let act = on_press(app, |app| app.reset_layout());
            reset.connect_clicked(move |_| act());
            all.append(&reset);
            all.upcast()
        }
        Piece::Hint(words) => label(words, &["muted"]).upcast(),
        Piece::Actions(all) => {
            let flow = adw::WrapBox::builder().child_spacing(8).line_spacing(8).align(0.5).css_classes(["whole"]).build();
            let prompts: Rc<Vec<String>> = Rc::new(all.iter().map(|a| a.prompt.clone()).collect());
            for a in all {
                let b = gtk::Button::builder().label(&a.label).tooltip_text(&a.prompt).css_classes(["chip"]).build();
                let (prompt, prompts) = (a.prompt.clone(), prompts.clone());
                let act = on_press(app, move |app| app.shell.pane.offer(&prompt, &prompts));
                b.connect_clicked(move |_| act());
                flow.append(&b);
            }
            flow.upcast()
        }
        Piece::Card { title, ui, live, .. } => {
            let all = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(10).css_classes(["part"]).build();
            if !title.is_empty() {
                all.append(&label(title, &["group-title"]));
            }
            all.append(&still(app, ui, nth));
            if let Some((id, line)) = live {
                all.append(&super::live::line(app, id, line));
            } else {
                all.append(&label(BY_HEARTH, &["small", "muted"]));
            }
            let g = group::plain();
            g.append(&all);
            g.upcast()
        }
        Piece::Inbox { needs, rows, more } => {
            let mut all: Vec<_> = rows.iter().map(|l| opens(app, l)).collect();
            if *more {
                all.push((quiet("Open Inbox"), Box::new(on_press(app, |app| app.show_inbox()))));
            }
            let title = if *needs > 0 { format!("Inbox \u{b7} {needs}") } else { "Inbox".to_owned() };
            section(&title, all, rows.is_empty().then_some("Nothing needs you"))
        }
        Piece::Projects { rows, more } => {
            let (now, offset) = shell::clock();
            let mut all: Vec<(gtk::Widget, Act)> = Vec::new();
            for (p, _) in rows {
                let id = p.id.clone();
                all.push((super::projects::project_row(p, now, offset).upcast(), Box::new(on_press(app, move |app| app.open_project(&id)))));
            }
            if *more {
                all.push((quiet("All projects"), Box::new(on_press(app, |app| app.show_all_projects(false)))));
            }
            section("Projects", all, None)
        }
        Piece::Chats(rows) => section("Recent chats", rows.iter().map(|l| opens(app, l)).collect(), None),
    }
}

/// Nothing in `w` takes the pointer or the keyboard, and an address in it is only words.
fn only_words(w: &gtk::Widget) {
    w.set_can_target(false);
    w.set_can_focus(false);
    if let Some(l) = w.downcast_ref::<gtk::Label>() {
        l.set_selectable(false);
        if l.uses_markup() && l.label().contains("<a ") {
            l.set_markup(&without_links(&l.label()));
        }
    }
    let mut child = w.first_child();
    while let Some(c) = child {
        only_words(&c);
        child = c.next_sibling();
    }
}

fn without_links(markup: &str) -> String {
    let mut out = String::new();
    let mut rest = markup;
    while let Some(at) = rest.find("<a ") {
        out.push_str(&rest[..at]);
        rest = rest[at..].find('>').map_or("", |end| &rest[at + end + 1..]);
    }
    out.push_str(rest);
    out.replace("</a>", "")
}

impl App {
    /// Draws Home where it belongs: in an empty chat of no project, with a layout to show.
    /// A chat that is empty on the server says so, a little later: a chat just opened is empty for
    /// a moment too. A new one made here says nothing, it waits for the first message.
    fn say_no_messages(self: &Rc<Self>) {
        let empty = |app: &App| {
            let new = app.session.borrow().as_ref().is_some_and(|s| s.fresh.as_ref().is_some_and(|f| Some(&f.chat.id) == s.open_id.as_ref()));
            app.shell.pane.is_blank() && !new
        };
        if !empty(self) {
            return self.shell.pane.no_messages.set_visible(false);
        }
        let weak = Rc::downgrade(self);
        glib::timeout_add_local_once(Duration::from_millis(600), move || {
            weak.upgrade().iter().for_each(|app| app.shell.pane.no_messages.set_visible(empty(app)));
        });
    }

    pub(super) fn draw_home(self: &Rc<Self>) {
        let pane = &self.shell.pane;
        let pieces = if pane.is_blank() { self.home_pieces() } else { Vec::new() };
        if pieces.is_empty() {
            self.say_no_messages();
            if pane.home.root.is_visible() {
                pane.home.clear();
                pane.scroller.set_visible(true);
                self.layouts.borrow_mut().drawn();
            }
            return;
        }
        // Written down first: a layout that takes the app down is not drawn at the next start.
        self.layouts.borrow().drawing();
        if pane.home.show(self, pieces) {
            let (weak, seen) = (Rc::downgrade(self), Cell::new(0));
            pane.home.root.add_tick_callback(move |_, _| {
                seen.set(seen.get() + 1);
                if seen.get() < 3 {
                    return glib::ControlFlow::Continue;
                }
                weak.upgrade().iter().for_each(|app| app.layouts.borrow_mut().drawn());
                glib::ControlFlow::Break
            });
        }
        pane.scroller.set_visible(false);
        self.look();
        if !self.home_ticks.replace(true) {
            let weak = Rc::downgrade(self);
            glib::timeout_add_local_once(Duration::from_secs(30), move || {
                weak.upgrade().iter().for_each(|app| {
                    app.home_ticks.set(false);
                    app.draw_home();
                });
            });
        }
    }

    /// A card as it is drawn, on Home or on a project's page.
    pub(super) fn card_piece(&self, card: &Section, now: i64) -> Option<Piece> {
        let Section::Card { id, title, ui, live } = card else { return None };
        let live = live.as_ref().map(|l| (l.id.clone(), self.live_line(l, false, now, self.online()).signed()));
        Some(Piece::Card { id: id.clone(), title: title.clone(), ui: ui.clone(), live })
    }

    fn home_pieces(&self) -> Vec<Piece> {
        let layouts = self.layouts.borrow();
        let session = self.session.borrow();
        let Some(s) = session.as_ref() else { return Vec::new() };
        let open = s.open_id.as_deref().and_then(|id| s.chats.iter().find(|c| c.id == id));
        if layouts.profile() != s.profile || open.is_none_or(|c| c.project_id.is_some() || c.kind != "chat") {
            return Vec::new();
        }
        let (now, offset) = shell::clock();
        let mut out: Vec<Piece> = layouts.problem().map(Piece::Problem).into_iter().collect();
        for section in layouts.shown().map(|l| l.sections.as_slice()).unwrap_or_default() {
            match section {
                Section::Actions(all) => out.push(Piece::Actions(all.clone())),
                Section::Card { .. } => out.extend(self.card_piece(section, now)),
                Section::Inbox(n) if s.features.inbox => {
                    let mut rows = s.inbox.rows(&s.not_sent, now, &super::inbox::offset_at);
                    rows.retain(|r| r.kind != Kind::Snoozed);
                    let more = rows.len() > *n;
                    let line = |r: hearth_core::inbox::Row| Line { live: false, strong: !matches!(r.kind, Kind::Working | Kind::Done), kind: Some(r.kind), chat: r.chat, title: r.title, second: r.second, value: r.time };
                    out.push(Piece::Inbox { needs: s.inbox.needs_you(&s.not_sent), rows: rows.into_iter().take(*n).map(line).collect(), more });
                }
                Section::Projects(n) if s.features.projects && !s.projects.list.is_empty() => {
                    let rows = s.projects.list.iter().take(*n).map(|p| (p.clone(), hearth_core::projects::state_line(p, now, offset).0)).collect();
                    out.push(Piece::Projects { rows, more: s.projects.list.len() > *n });
                }
                Section::Chats(n) => {
                    let mut chats: Vec<_> = s.chats.iter().filter(|c| c.project_id.is_none() && c.kind == "chat" && Some(c.id.as_str()) != s.open_id.as_deref()).collect();
                    chats.sort_by_key(|c| std::cmp::Reverse(c.updated_at));
                    let line = |c: &&hearth_core::api::ChatSummary| {
                        use hearth_core::chat_list::{mark_of, when_label, Mark};
                        let mark = mark_of(c, &s.statuses);
                        let live = mark == Mark::Working;
                        let value = if live { "Working".to_owned() } else { when_label(c.updated_at, now, offset) };
                        Line { chat: c.id.clone(), title: c.display_title(), second: String::new(), value, kind: None, live, strong: !matches!(mark, Mark::Working | Mark::None) }
                    };
                    let rows: Vec<Line> = chats.iter().take(*n).map(line).collect();
                    if !rows.is_empty() {
                        out.push(Piece::Chats(rows));
                    }
                }
                _ => {}
            }
        }
        out
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn an_address_on_a_card_is_only_words() {
        assert_eq!(super::without_links("See <a href=\"https://example.com\" title=\"x\">the <b>page</b></a>."), "See the <b>page</b>.");
        assert_eq!(super::without_links("a <a href="), "a ");
    }
}
