//! Selecting and copying over a whole page. A label can only select within itself, so the page
//! has one owner for what is selected: it knows the pieces of text in reading order, takes the
//! mouse over them, and colours what is picked. What the copied text looks like is decided in
//! `hearth_core::rich_copy`.
//!
//! Every label on the page is a piece, a new card's too, but for the words on buttons and
//! fields and what only decorates (the class `sign`). A class on a box says how the pieces in it
//! belong together: `c-blocks`, `c-pair`, `c-row`, `c-words`, `c-comma`; else a grid gives rows
//! with tabs, a horizontal box words, anything else lines.

use std::cell::{Cell, RefCell};
use std::ops::Range;
use std::rc::{Rc, Weak};
use std::time::Duration;

use adw::prelude::*;
use adw::subclass::prelude::*;
use gtk::{gdk, glib, graphene, pango};

use hearth_core::rich_copy::{self as copy, Gap, Piece, Spot};

use super::icons;
use super::rich_draw::{colors, faded};
use super::scale::scaled;

/// How far a list in a list stands in.
pub const INDENT: i32 = 20;
/// The mouse has to move this far before a press becomes a selection.
const DRAG: f64 = 5.0;
/// How strongly picked text is coloured.
const TINT: f32 = 0.38;

mod imp {
    use super::*;

    #[derive(Default)]
    pub struct Whole {
        pub child: RefCell<Option<gtk::Widget>>,
        pub text: RefCell<String>,
        pub picked: Cell<bool>,
    }

    #[glib::object_subclass]
    impl ObjectSubclass for Whole {
        const NAME: &'static str = "HearthWhole";
        type Type = super::Whole;
        type ParentType = gtk::Widget;
        fn class_init(klass: &mut Self::Class) {
            klass.set_layout_manager_type::<gtk::BinLayout>();
            klass.set_accessible_role(gtk::AccessibleRole::Presentation);
        }
    }

    impl ObjectImpl for Whole {
        fn dispose(&self) {
            if let Some(c) = self.child.take() {
                c.unparent();
            }
        }
    }

    impl WidgetImpl for Whole {
        fn snapshot(&self, snapshot: &gtk::Snapshot) {
            let me = self.obj();
            if self.picked.get() {
                snapshot.append_color(&faded(colors().accent, TINT), &graphene::Rect::new(0.0, 0.0, me.width() as f32, me.height() as f32));
            }
            if let Some(c) = &*self.child.borrow() {
                me.snapshot_child(c, snapshot);
            }
        }
    }
}

glib::wrapper! {
    /// Something drawn that is picked as one: a chart, a formula. It has its own words to copy.
    pub struct Whole(ObjectSubclass<imp::Whole>) @extends gtk::Widget, @implements gtk::Accessible, gtk::Buildable, gtk::ConstraintTarget;
}

impl Whole {
    pub fn new(child: &impl IsA<gtk::Widget>, text: String) -> Whole {
        let me: Whole = glib::Object::new();
        me.set_hexpand(child.hexpands());
        me.set_halign(child.halign());
        me.set_valign(child.valign());
        child.set_parent(&me);
        me.imp().child.replace(Some(child.clone().upcast()));
        me.imp().text.replace(text);
        me
    }
}

/// The words of a drawing that is picked as one.
pub fn drawn_words(w: &gtk::Widget) -> Option<String> {
    w.downcast_ref::<Whole>().map(|w| w.imp().text.borrow().clone())
}

/// One piece of text on the page.
struct Part {
    widget: gtk::Widget,
    /// The mark of a list in front of it, and how deep that list lies.
    mark: Option<(String, usize)>,
}

impl Part {
    fn label(&self) -> Option<&gtk::Label> {
        self.widget.downcast_ref()
    }
    fn len(&self) -> usize {
        self.label().map_or(1, |l| l.text().len())
    }
}

/// Words that are pressed or typed, not read.
fn is_control(w: &gtk::Widget) -> bool {
    w.downcast_ref::<gtk::Button>().is_some_and(|b| b.label().is_some())
        || w.is::<gtk::MenuButton>()
        || w.is::<gtk::Text>()
        || w.is::<gtk::TextView>()
        || w.is::<gtk::SpinButton>()
        || w.is::<gtk::Range>()
        || w.is::<gtk::Switch>()
        || w.is::<gtk::ToggleButton>()
        || w.is::<gtk::Scrollbar>()
        || w.is::<gtk::Native>()
        // A page has a mouse and a selection of its own.
        || w.is::<super::rich_page::Sharp>()
        // A line is moved by it.
        || w.has_css_class("sheet-grip")
}

fn parts_in(w: &gtk::Widget, mark: &mut Option<(String, usize)>, out: &mut Vec<Part>) {
    if !w.is_mapped() || is_control(w) || w.has_css_class("sign") {
        return;
    }
    if let Some(l) = w.downcast_ref::<gtk::Label>() {
        let text = l.text();
        if l.has_css_class("list-mark") {
            let deep = l.parent().map_or(0, |p| p.margin_start() / INDENT) as usize;
            // "3" in front of a source is its number.
            let number = text.chars().all(|c| c.is_ascii_digit());
            *mark = Some((if number { format!("{text}.") } else { text.to_string() }, deep));
        } else if !text.is_empty() || l.parent().is_some_and(|p| p.is::<gtk::Grid>()) {
            out.push(Part { widget: w.clone(), mark: mark.take() });
        }
        return;
    }
    if w.is::<Whole>() {
        out.push(Part { widget: w.clone(), mark: mark.take() });
        return;
    }
    let mut at = w.first_child();
    while let Some(c) = at {
        parts_in(&c, mark, out);
        at = c.next_sibling();
    }
}

fn parts(w: &gtk::Widget) -> Vec<Part> {
    let mut out = Vec::new();
    parts_in(w, &mut None, &mut out);
    out
}

/// The child of `top` that `w` is in.
fn child_of(top: &gtk::Widget, w: &gtk::Widget) -> Option<gtk::Widget> {
    let mut at = w.clone();
    while let Some(p) = at.parent() {
        if p == *top {
            return Some(at);
        }
        at = p;
    }
    None
}

/// The class of a box in the page that holds earlier rows, and such a box before them.
pub const EARLIER: &str = "earlier-rows";

/// The rows of a page from the top.
fn rows_of(page: &gtk::Widget) -> Vec<gtk::Widget> {
    let (mut out, mut inside) = (Vec::new(), vec![page.first_child()]);
    while let Some(at) = inside.last_mut() {
        let Some(w) = at.take() else {
            inside.pop();
            continue;
        };
        *at = w.next_sibling();
        if w.has_css_class(EARLIER) {
            inside.push(w.first_child());
        } else {
            out.push(w);
        }
    }
    out
}

/// The row of `page` that `w` is in.
fn row_of(page: &gtk::Widget, w: &gtk::Widget) -> Option<gtk::Widget> {
    let mut row = child_of(page, w)?;
    while row.has_css_class(EARLIER) {
        row = child_of(&row, w)?;
    }
    Some(row)
}

/// What stands between two pieces: decided by the box that holds both.
fn gap(a: &gtk::Widget, b: &gtk::Widget) -> Gap {
    let mut top = a.parent();
    while let Some(w) = top.as_ref().filter(|w| !b.is_ancestor(*w)) {
        top = w.parent();
    }
    let Some(top) = top else { return Gap::Block };
    for (class, gap) in [("c-blocks", Gap::Block), ("c-pair", Gap::Pair), ("c-row", Gap::Cell), ("c-words", Gap::Word), ("c-comma", Gap::Comma)] {
        if top.has_css_class(class) {
            return gap;
        }
    }
    if let Some(g) = top.downcast_ref::<gtk::Grid>() {
        let row = |w| child_of(&top, w).map(|c| g.query_child(&c).1);
        return if row(a) == row(b) { Gap::Cell } else { Gap::Line };
    }
    if top.downcast_ref::<gtk::Box>().is_some_and(|b| b.orientation() == gtk::Orientation::Horizontal) || top.is::<adw::WrapBox>() {
        return Gap::Word;
    }
    Gap::Line
}

/// The words of part of a piece, with the address of a link in it.
fn words_of(p: &Part, range: Range<usize>) -> String {
    let Some(l) = p.label() else { return p.widget.downcast_ref::<Whole>().map(|w| w.imp().text.borrow().clone()).unwrap_or_default() };
    let text = l.text();
    let mut links = if l.uses_markup() { copy::links(&l.label()) } else { Vec::new() };
    // A source: all of the line is the link.
    let line = l.ancestor(gtk::Button::static_type()).filter(|b| b.has_css_class("fold-line") && l.has_css_class("goes"));
    links.extend(line.and_then(|b| b.tooltip_text()).filter(|t| t.starts_with("http")).map(|t| (0..text.len(), t.to_string())));
    let out = copy::taken(&text, &links, range);
    let sorted = l.parent().is_some_and(|p| p.has_css_class("sort"));
    match out.strip_suffix(" ↑").or_else(|| out.strip_suffix(" ↓")) {
        Some(name) if sorted => name.to_owned(),
        // An empty line of a diff has a space to stand on.
        _ if out == " " => String::new(),
        _ => out,
    }
}

/// One end of the selection. It holds as long as the text up to it stays the same.
#[derive(Clone)]
struct End {
    widget: glib::WeakRef<gtk::Widget>,
    at: usize,
    before: String,
}

impl End {
    fn new(p: &Part, at: usize) -> End {
        let before = p.label().map(|l| l.text()[..copy::floor(&l.text(), at)].to_owned()).unwrap_or_default();
        End { widget: p.widget.downgrade(), at, before }
    }
    fn spot(&self, all: &[Part]) -> Option<Spot> {
        let w = self.widget.upgrade()?;
        let piece = all.iter().position(|p| p.widget == w)?;
        let same = all[piece].label().is_none_or(|l| l.text().starts_with(&self.before));
        same.then_some(Spot { piece, at: self.at })
    }
}

#[derive(Clone, Copy, PartialEq)]
enum Unit {
    Letter,
    Word,
    Paragraph,
}

/// Where the selection began and where it goes to, each as the unit that was taken there.
struct Selection {
    from: (End, End),
    to: (End, End),
}

/// A press that may become a selection.
struct Press {
    from: (End, End),
    unit: Unit,
    x: f64,
    y: f64,
    moving: bool,
}

/// The message at a place of the page: what the menu says for it and its whole text.
/// Something a message can be told to do.
pub type Act = (&'static str, Box<dyn Fn()>);
pub type Acts = Box<dyn Fn(&gtk::Widget) -> Vec<Act>>;
pub type Message = Box<dyn Fn(&gtk::Widget) -> Option<(&'static str, String)>>;

type Painted = Vec<(glib::WeakRef<gtk::Widget>, Range<usize>)>;

pub struct Picks {
    page: gtk::Box,
    scroller: gtk::ScrolledWindow,
    message: Message,
    acts: Acts,
    selection: RefCell<Option<Selection>>,
    press: RefCell<Option<Press>>,
    painted: RefCell<Painted>,
    /// The message that was pressed last: Ctrl A means it.
    last: RefCell<Option<glib::WeakRef<gtk::Widget>>>,
    /// The pointer over the scrolled page while it is dragged past an edge.
    pointer: Cell<(f64, f64)>,
    scrolling: Cell<bool>,
    watching: Cell<bool>,
    menu: RefCell<Option<gtk::Popover>>,
}

impl Picks {
    pub fn new(page: &gtk::Box, scroller: &gtk::ScrolledWindow, message: Message, acts: Acts) -> Rc<Picks> {
        page.add_css_class("c-blocks");
        let me = Rc::new(Picks {
            page: page.clone(),
            scroller: scroller.clone(),
            message,
            acts,
            selection: RefCell::default(),
            press: RefCell::default(),
            painted: RefCell::default(),
            last: RefCell::default(),
            pointer: Cell::default(),
            scrolling: Cell::default(),
            watching: Cell::default(),
            menu: RefCell::default(),
        });
        me.listen();
        me
    }

    fn listen(self: &Rc<Self>) {
        let click = gtk::GestureClick::builder().button(gdk::BUTTON_PRIMARY).propagation_phase(gtk::PropagationPhase::Capture).build();
        let me = Rc::downgrade(self);
        click.connect_pressed(move |g, n, x, y| {
            let Some(me) = me.upgrade() else { return };
            let shift = g.current_event_state().contains(gdk::ModifierType::SHIFT_MASK);
            if me.press(x, y, n, shift) {
                g.set_state(gtk::EventSequenceState::Claimed);
            }
        });
        let drag = gtk::GestureDrag::builder().button(gdk::BUTTON_PRIMARY).propagation_phase(gtk::PropagationPhase::Capture).build();
        let me = Rc::downgrade(self);
        drag.connect_drag_update(move |g, dx, dy| {
            let (Some(me), Some((x, y))) = (me.upgrade(), g.start_point()) else { return };
            if me.drag(x + dx, y + dy) {
                g.set_state(gtk::EventSequenceState::Claimed);
            }
        });
        let me = Rc::downgrade(self);
        drag.connect_drag_end(move |_, _, _| me.upgrade().iter().for_each(|me| me.release()));
        let me = Rc::downgrade(self);
        drag.connect_cancel(move |_, _| me.upgrade().iter().for_each(|me| me.release()));
        self.page.add_controller(click.clone());
        self.page.add_controller(drag.clone());
        drag.group_with(&click);

        let menu = gtk::GestureClick::builder().button(gdk::BUTTON_SECONDARY).propagation_phase(gtk::PropagationPhase::Capture).build();
        let me = Rc::downgrade(self);
        menu.connect_pressed(move |g, _, x, y| {
            if me.upgrade().is_some_and(|me| me.open_menu(x, y).is_some()) {
                g.set_state(gtk::EventSequenceState::Claimed);
            }
        });
        self.page.add_controller(menu);

        let over = gtk::EventControllerMotion::new();
        let me = Rc::downgrade(self);
        over.connect_motion(move |_, x, y| {
            let Some(me) = me.upgrade() else { return };
            // Over text that is a button too it stays the arrow: a press there is a press.
            let on = me.pick(x, y);
            let text = on.as_ref().is_some_and(|w| w.is::<gtk::Label>() && w.ancestor(gtk::Button::static_type()).is_none());
            me.page.set_cursor_from_name(if text { Some("text") } else { None });
        });
        self.page.add_controller(over);
    }

    fn pick(&self, x: f64, y: f64) -> Option<gtk::Widget> {
        self.page.pick(x, y, gtk::PickFlags::INSENSITIVE)
    }

    /// The row of the page at a height, or the nearest one.
    fn row(&self, y: f64) -> Option<gtk::Widget> {
        let mut best = None::<(f64, gtk::Widget)>;
        for w in rows_of(self.page.upcast_ref()) {
            let Some(b) = w.compute_bounds(&self.page).filter(|_| w.is_mapped()) else { continue };
            let away = outside(y, b.y(), b.height());
            if best.as_ref().is_none_or(|(d, _)| away < *d) {
                best = Some((away, w));
            }
        }
        best.map(|b| b.1)
    }

    /// The place in the text at a point of the page, or the nearest one.
    fn place(&self, x: f64, y: f64) -> Option<(Part, usize)> {
        let all = parts(&self.row(y)?);
        let mut on = self.pick(x, y);
        while let Some(w) = on {
            if let Some(i) = all.iter().position(|p| p.widget == w) {
                return all.into_iter().nth(i).map(|p| self.offset(p, x, y));
            }
            on = w.parent().filter(|w| *w != self.page);
        }
        let near = all.into_iter().filter_map(|p| {
            let b = p.widget.compute_bounds(&self.page)?;
            Some(((outside(y, b.y(), b.height()), outside(x, b.x(), b.width())), p))
        });
        let (_, p) = near.min_by(|(a, _), (b, _)| a.0.total_cmp(&b.0).then(a.1.total_cmp(&b.1)))?;
        Some(self.offset(p, x, y))
    }

    fn offset(&self, p: Part, x: f64, y: f64) -> (Part, usize) {
        let Some(l) = p.label() else { return (p, 0) };
        let len = l.text().len();
        let at = self.page.compute_point(l, &graphene::Point::new(x as f32, y as f32)).map_or(0, |at| {
            if at.y() < 0.0 {
                return 0;
            }
            if at.y() > l.height() as f32 {
                return len;
            }
            let (ox, oy) = l.layout_offsets();
            let units = |v: f32, o: i32| ((v - o as f32) * pango::SCALE as f32) as i32;
            let (_, index, trailing) = l.layout().xy_to_index(units(at.x(), ox), units(at.y(), oy));
            let index = index.max(0) as usize;
            index + l.text()[copy::floor(&l.text(), index)..].chars().take(trailing.max(0) as usize).map(char::len_utf8).sum::<usize>()
        });
        (p, at.min(len))
    }

    /// The unit of text at a point, as its two ends.
    fn ends(&self, x: f64, y: f64, unit: Unit) -> Option<(End, End)> {
        let (p, at) = self.place(x, y)?;
        let range = match (p.label(), unit) {
            // What is drawn is picked whole.
            (None, _) => 0..1,
            (Some(_), Unit::Letter) => at..at,
            (Some(l), Unit::Word) => copy::word_at(&l.text(), at),
            (Some(l), Unit::Paragraph) if l.has_css_class("mono") => copy::line_at(&l.text(), at),
            (Some(l), Unit::Paragraph) => 0..l.text().len(),
        };
        Some((End::new(&p, range.start), End::new(&p, range.end)))
    }

    /// The nth press in a row at a point of the page. True when it is ours alone: a word or a
    /// paragraph was taken, or the selection was drawn longer.
    pub fn press(self: &Rc<Self>, x: f64, y: f64, n: i32, shift: bool) -> bool {
        self.press.take();
        let mut on = self.pick(x, y);
        let mut button = false;
        while let Some(w) = on.filter(|w| *w != self.page) {
            if is_control(&w) {
                self.clear();
                self.last.take();
                return false;
            }
            button |= w.is::<gtk::Button>();
            on = w.parent();
        }
        self.last.replace(self.row(y).map(|w| w.downgrade()));
        if shift && self.selection.borrow().is_some() {
            if let Some(to) = self.ends(x, y, Unit::Letter) {
                let from = self.selection.borrow().as_ref().map(|s| s.from.clone());
                self.press.replace(from.clone().map(|from| Press { from, unit: Unit::Letter, x, y, moving: true }));
                self.set(from.map(|from| Selection { from, to }));
                return true;
            }
        }
        self.clear();
        let unit = match n {
            // Two quick presses on a button are two presses.
            _ if button => Unit::Letter,
            2 => Unit::Word,
            n if n >= 3 => Unit::Paragraph,
            _ => Unit::Letter,
        };
        let Some(from) = self.ends(x, y, unit) else { return false };
        let whole = unit != Unit::Letter;
        self.press.replace(Some(Press { from: from.clone(), unit, x, y, moving: whole }));
        if whole {
            self.set(Some(Selection { from: from.clone(), to: from }));
        }
        whole
    }

    /// The mouse moved with its button held. True once this is a selection.
    pub fn drag(self: &Rc<Self>, x: f64, y: f64) -> bool {
        let Some((from, unit)) = self.press.borrow_mut().as_mut().and_then(|p| {
            p.moving |= (x - p.x).hypot(y - p.y) >= DRAG;
            p.moving.then(|| (p.from.clone(), p.unit))
        }) else {
            return false;
        };
        if let Some(to) = self.ends(x, y, unit) {
            self.set(Some(Selection { from, to }));
        }
        if let Some(p) = self.page.compute_point(&self.scroller, &graphene::Point::new(x as f32, y as f32)) {
            self.pointer.set((p.x().into(), p.y().into()));
            self.scroll();
        }
        true
    }

    /// The button was let go: what is picked can be pasted with the middle button.
    pub fn release(&self) {
        if self.press.take().is_some_and(|p| p.moving) {
            if let Some(text) = self.text() {
                self.page.primary_clipboard().set_text(&text);
            }
        }
    }

    /// How far the page moves in a frame while the pointer is past its edge.
    fn pull(&self) -> f64 {
        let (y, h) = (self.pointer.get().1, f64::from(self.scroller.height()));
        let past = if y < 12.0 { y - 12.0 } else { (y - h + 12.0).max(0.0) };
        (past * 0.25).clamp(-40.0, 40.0)
    }

    fn scroll(self: &Rc<Self>) {
        if self.pull() == 0.0 || self.scrolling.replace(true) {
            return;
        }
        let me = Rc::downgrade(self);
        self.scroller.add_tick_callback(move |_, _| {
            let Some(me) = me.upgrade() else { return glib::ControlFlow::Break };
            if me.press.borrow().is_none() || me.pull() == 0.0 {
                me.scrolling.set(false);
                return glib::ControlFlow::Break;
            }
            let a = me.scroller.vadjustment();
            a.set_value(a.value() + me.pull());
            let (x, y) = me.pointer.get();
            if let Some(p) = me.scroller.compute_point(&me.page, &graphene::Point::new(x as f32, y as f32)) {
                me.drag(p.x().into(), p.y().into());
            }
            glib::ControlFlow::Continue
        });
    }

    fn set(self: &Rc<Self>, s: Option<Selection>) {
        self.selection.replace(s);
        self.refresh();
        if self.selection.borrow().is_some() && !self.watching.replace(true) {
            // The page may change under it: more words come, a section closes.
            let me: Weak<Picks> = Rc::downgrade(self);
            glib::timeout_add_local(Duration::from_millis(100), move || {
                let Some(me) = me.upgrade() else { return glib::ControlFlow::Break };
                me.refresh();
                if me.selection.borrow().is_some() {
                    return glib::ControlFlow::Continue;
                }
                me.watching.set(false);
                glib::ControlFlow::Break
            });
        }
    }

    /// Whether something in `w` is picked.
    pub fn touches(&self, w: &gtk::Widget) -> bool {
        self.covered().is_some_and(|all| all.iter().any(|(p, _)| p.widget.is_ancestor(w)))
    }

    /// The pieces that are picked, and which part of each. Nothing when an end is gone.
    fn covered(&self) -> Option<Vec<(Part, Range<usize>)>> {
        let s = self.selection.borrow();
        let s = s.as_ref()?;
        // Only the rows from one end to the other are looked through.
        let row = |e: &End| e.widget.upgrade().and_then(|w| row_of(self.page.upcast_ref(), &w));
        let ends = [&s.from.0, &s.from.1, &s.to.0, &s.to.1];
        let (a, b) = (row(ends[0])?, row(ends[2])?);
        let (mut all, mut open, mut mark) = (Vec::new(), false, None);
        for w in rows_of(self.page.upcast_ref()) {
            let edge = w == a || w == b;
            if edge || open {
                parts_in(&w, &mut mark, &mut all);
            }
            if edge && (open || a == b) {
                break;
            }
            open |= edge;
        }
        let spots: Vec<Spot> = ends.iter().map(|e| e.spot(&all)).collect::<Option<_>>()?;
        let lens: Vec<usize> = all.iter().map(Part::len).collect();
        let picked = copy::cover(&lens, *spots.iter().min()?, *spots.iter().max()?);
        let mut all: Vec<Option<Part>> = all.into_iter().map(Some).collect();
        Some(picked.into_iter().filter_map(|(i, r)| Some((all[i].take()?, r))).collect())
    }

    /// Colours what is picked now, and lets go of a selection whose text is gone.
    pub fn refresh(&self) {
        let covered = self.covered();
        if covered.is_none() {
            self.selection.take();
        }
        let now: Painted = covered.into_iter().flatten().map(|(p, r)| (p.widget.downgrade(), r)).collect();
        let before = self.painted.replace(now.clone());
        for (w, r) in before.iter().filter(|b| !now.contains(b)) {
            if let Some(w) = w.upgrade().filter(|w| !now.iter().any(|n| n.0.upgrade().as_ref() == Some(w))) {
                paint(&w, None, r);
            }
        }
        for (w, r) in now.iter().filter(|n| !before.contains(n)) {
            w.upgrade().iter().for_each(|w| paint(w, Some(()), r));
        }
    }

    /// Ends the selection. True when there was one.
    pub fn clear(&self) -> bool {
        let had = self.selection.take().is_some();
        self.refresh();
        had
    }

    /// Forgets which message was pressed last.
    pub fn leave(&self) {
        self.last.take();
    }

    /// The text that is picked, as it is copied.
    pub fn text(&self) -> Option<String> {
        let covered = self.covered()?;
        let mut pieces: Vec<Piece> = Vec::new();
        for (i, (p, r)) in covered.iter().enumerate() {
            let gap = if i > 0 { gap(&covered[i - 1].0.widget, &p.widget) } else { Gap::Line };
            pieces.push(Piece { text: words_of(p, r.clone()), mark: p.mark.clone(), from_start: r.start == 0, gap });
        }
        (!pieces.is_empty()).then(|| copy::join(&pieces))
    }

    /// Takes all of the message that was pressed last. False when that was none.
    pub fn all(self: &Rc<Self>) -> bool {
        let Some(row) = self.last.borrow().as_ref().and_then(|w| w.upgrade()).filter(|w| w.is_mapped()) else { return false };
        let all = parts(&row);
        let (Some(a), Some(b)) = (all.first(), all.last()) else { return false };
        let (a, b) = (End::new(a, 0), End::new(b, b.len()));
        self.set(Some(Selection { from: (a.clone(), a), to: (b.clone(), b) }));
        true
    }

    /// The menu of a right press: what it offers there, or nothing.
    pub fn open_menu(self: &Rc<Self>, x: f64, y: f64) -> Option<gtk::Popover> {
        let row = self.row(y)?;
        let list = gtk::Box::builder().orientation(gtk::Orientation::Vertical).build();
        let menu = gtk::Popover::builder().child(&scaled(&list)).has_arrow(false).halign(gtk::Align::Start).build();
        menu.add_css_class("copy-menu");
        let add = |name: &str, text: String| {
            let b = gtk::Button::builder().child(&gtk::Label::builder().label(name).xalign(0.0).build()).build();
            b.add_css_class("quiet");
            let pop = menu.downgrade();
            b.connect_clicked(move |b| {
                b.clipboard().set_text(&text);
                pop.upgrade().iter().for_each(|p| p.popdown());
            });
            list.append(&b);
        };
        self.text().into_iter().for_each(|t| add("Copy", t));
        if let Some(link) = self.pick(x, y).and_downcast::<gtk::Label>().and_then(|l| l.current_uri()) {
            add("Copy link", link.to_string());
        }
        (self.message)(&row).into_iter().for_each(|(name, t)| add(name, t));
        for (name, act) in (self.acts)(&row) {
            let b = gtk::Button::builder().child(&gtk::Label::builder().label(name).xalign(0.0).build()).build();
            b.add_css_class("quiet");
            let pop = menu.downgrade();
            b.connect_clicked(move |_| {
                pop.upgrade().iter().for_each(|p| p.popdown());
                act();
            });
            list.append(&b);
        }
        list.first_child()?;
        if let Some(old) = self.menu.take() {
            old.unparent();
        }
        let at = self.page.compute_point(&self.scroller, &graphene::Point::new(x as f32, y as f32))?;
        menu.set_parent(&self.scroller);
        menu.set_pointing_to(Some(&gdk::Rectangle::new(at.x() as i32, at.y() as i32, 1, 1)));
        menu.popup();
        self.menu.replace(Some(menu.clone()));
        Some(menu)
    }
}

impl Drop for Picks {
    fn drop(&mut self) {
        self.menu.take().iter().for_each(|m| m.unparent());
    }
}

/// How far `v` is from a stretch.
fn outside(v: f64, from: f32, len: f32) -> f64 {
    (f64::from(from) - v).max(v - f64::from(from + len)).max(0.0)
}

fn paint(w: &gtk::Widget, on: Option<()>, r: &Range<usize>) {
    if let Some(whole) = w.downcast_ref::<Whole>() {
        whole.imp().picked.set(on.is_some());
        whole.queue_draw();
    }
    let Some(l) = w.downcast_ref::<gtk::Label>() else { return };
    // What a search marked stays marked.
    let list = super::find::marks_of(l);
    if on.is_some() {
        let c = colors().accent;
        let part = |v: f32| (v * 65535.0) as u16;
        let mut color = pango::AttrColor::new_background(part(c.red()), part(c.green()), part(c.blue()));
        let mut alpha = pango::AttrInt::new_background_alpha(part(TINT));
        for a in [&mut color as &mut pango::Attribute, &mut alpha] {
            a.set_start_index(r.start as u32);
            a.set_end_index(r.end as u32);
        }
        list.insert(color);
        list.insert(alpha);
    }
    l.set_attributes(Some(&list));
}

/// The quiet button at the end of an answer that copies all of it.
pub fn copy_button(text: impl Fn() -> String + 'static) -> gtk::Button {
    let sign = icons::image("copy");
    let b = gtk::Button::builder().child(&sign).tooltip_text("Copy answer").halign(gtk::Align::Start).build();
    b.add_css_class("copy-answer");
    b.add_css_class("answer-tool");
    b.update_property(&[gtk::accessible::Property::Label("Copy answer")]);
    b.connect_clicked(move |b| {
        b.clipboard().set_text(&text());
        icons::set(&sign, "check");
        let sign = sign.downgrade();
        glib::timeout_add_local_once(Duration::from_millis(1500), move || sign.upgrade().iter().for_each(|i| icons::set(i, "copy")));
    });
    b
}
