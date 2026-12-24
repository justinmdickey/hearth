//! The two widgets the cards in a reply are made with beside GTK's own: [`Canvas`], which draws
//! charts and rings in the interface's font and colours, and [`Columns`], which sets things side
//! by side in as many equal columns as there is room for.

use std::cell::{Cell, RefCell};

use adw::prelude::*;
use adw::subclass::prelude::*;
use gtk::{gdk, glib, graphene, gsk, pango};

use crate::style::{self, Palette};

/// The colours of the theme in use, for drawing by hand.
#[derive(Clone, Debug)]
pub struct Colors {
    pub text: gdk::RGBA,
    pub text2: gdk::RGBA,
    pub muted: gdk::RGBA,
    pub raised: gdk::RGBA,
    pub hairline: gdk::RGBA,
    pub track: gdk::RGBA,
    pub accent: gdk::RGBA,
    pub info: gdk::RGBA,
    pub success: gdk::RGBA,
    pub warning: gdk::RGBA,
    pub error: gdk::RGBA,
}

fn rgba(hex: &str) -> gdk::RGBA {
    gdk::RGBA::parse(hex).unwrap_or(gdk::RGBA::BLACK)
}

impl Colors {
    fn new(p: &Palette, accent: &str) -> Colors {
        Colors {
            text: rgba(p.text),
            text2: rgba(p.text2),
            muted: rgba(p.muted),
            raised: rgba(p.raised),
            hairline: rgba(p.hairline),
            track: rgba(p.track),
            accent: rgba(accent),
            info: rgba(p.info),
            success: rgba(p.success),
            warning: rgba(p.warning),
            error: rgba(p.error),
        }
    }

    /// The colour of a chart's nth series, as on the phone.
    pub fn series(&self, n: usize) -> gdk::RGBA {
        [self.accent, self.info, self.success, self.warning, self.text2][n % 5]
    }
}

thread_local! {
    static COLORS: RefCell<Colors> = RefCell::new(Colors::new(&style::DARK, style::DARK.accent));
    static DRAWN: RefCell<Vec<glib::WeakRef<Canvas>>> = const { RefCell::new(Vec::new()) };
}

/// The theme or the accent changed: everything drawn by hand is drawn again.
pub fn recolor(dark: bool, accent: &str) {
    let fill = style::ACCENTS.iter().find(|a| a.0 == accent).map_or(style::DARK.accent, |a| a.1);
    COLORS.with(|c| c.replace(Colors::new(style::palette(dark), fill)));
    DRAWN.with(|all| {
        let mut all = all.borrow_mut();
        all.retain(|w| w.upgrade().is_some());
        all.iter().filter_map(|w| w.upgrade()).for_each(|w| w.queue_draw());
    });
}

/// The colours in use now.
pub fn colors() -> Colors {
    COLORS.with(|c| c.borrow().clone())
}

pub fn faded(c: gdk::RGBA, alpha: f32) -> gdk::RGBA {
    gdk::RGBA::new(c.red(), c.green(), c.blue(), c.alpha() * alpha)
}

/// What a drawing function gets: where to draw, how large, and in which colours.
pub struct Pen<'a> {
    pub on: &'a Canvas,
    pub snapshot: &'a gtk::Snapshot,
    pub w: f32,
    pub h: f32,
    pub c: Colors,
}

/// Where a text stands against its x.
#[derive(Clone, Copy, PartialEq)]
pub enum At {
    Left,
    Middle,
    Right,
}

impl Pen<'_> {
    pub fn rect(&self, x: f32, y: f32, w: f32, h: f32, radius: f32, color: &gdk::RGBA) {
        let bounds = graphene::Rect::new(x, y, w, h);
        let r = radius.min(w / 2.0).min(h / 2.0).max(0.0);
        self.snapshot.push_rounded_clip(&gsk::RoundedRect::from_rect(bounds, r));
        self.snapshot.append_color(color, &bounds);
        self.snapshot.pop();
    }

    /// Lines, arcs and dots, as vectors: sharp at every size.
    pub fn lines(&self, draw: impl FnOnce(&gtk::cairo::Context)) {
        let cr = self.snapshot.append_cairo(&graphene::Rect::new(0.0, 0.0, self.w, self.h));
        draw(&cr);
    }

    /// One line of text whose middle is at `y`, cut with "…" at `most`.
    #[allow(clippy::too_many_arguments)]
    pub fn text(&self, words: &str, x: f32, y: f32, size: f64, bold: bool, at: At, most: Option<f32>, color: &gdk::RGBA) {
        let l = self.on.words(words, size, bold);
        if let Some(most) = most {
            l.set_width((most.max(8.0) * pango::SCALE as f32) as i32);
            l.set_ellipsize(pango::EllipsizeMode::End);
        }
        let (w, h) = l.pixel_size();
        let x = match at {
            At::Left => x,
            At::Middle => x - w as f32 / 2.0,
            At::Right => x - w as f32,
        };
        self.snapshot.save();
        self.snapshot.translate(&graphene::Point::new(x, y - h as f32 / 2.0));
        self.snapshot.append_layout(&l, color);
        self.snapshot.restore();
    }
}

pub fn set_color(cr: &gtk::cairo::Context, c: &gdk::RGBA) {
    cr.set_source_rgba(c.red().into(), c.green().into(), c.blue().into(), c.alpha().into());
}

type Draw = Box<dyn Fn(&Pen)>;
type Height = Box<dyn Fn(&Canvas, i32) -> i32>;

mod imp {
    use super::*;

    #[derive(Default)]
    pub struct Canvas {
        pub draw: RefCell<Option<Draw>>,
        /// The height for a width.
        pub height: RefCell<Option<Height>>,
        pub least: Cell<(i32, i32)>,
    }

    #[glib::object_subclass]
    impl ObjectSubclass for Canvas {
        const NAME: &'static str = "HearthCanvas";
        type Type = super::Canvas;
        type ParentType = gtk::Widget;
        fn class_init(klass: &mut Self::Class) {
            klass.set_accessible_role(gtk::AccessibleRole::Img);
        }
    }

    impl ObjectImpl for Canvas {}

    impl WidgetImpl for Canvas {
        fn request_mode(&self) -> gtk::SizeRequestMode {
            gtk::SizeRequestMode::HeightForWidth
        }

        fn measure(&self, orientation: gtk::Orientation, for_size: i32) -> (i32, i32, i32, i32) {
            let (least, natural) = self.least.get();
            if orientation == gtk::Orientation::Horizontal {
                return (least, natural.max(least), -1, -1);
            }
            let at = |width: i32| self.height.borrow().as_ref().map_or(0, |f| f(&self.obj(), width));
            if for_size >= 0 {
                let h = at(for_size);
                return (h, h, -1, -1);
            }
            // At no width in particular: a picture is lower where it is narrower.
            let h = at(natural.max(least));
            (h.min(at(least)), h, -1, -1)
        }

        fn snapshot(&self, snapshot: &gtk::Snapshot) {
            let on = self.obj();
            let (w, h) = (on.width() as f32, on.height() as f32);
            if let (Some(draw), true) = (self.draw.borrow().as_ref(), w > 0.0 && h > 0.0) {
                draw(&Pen { on: &on, snapshot, w, h, c: COLORS.with(|c| c.borrow().clone()) });
            }
            if on.has_visible_focus() {
                let c = COLORS.with(|c| c.borrow().accent);
                let edge = gsk::RoundedRect::from_rect(graphene::Rect::new(0.0, 0.0, w, h), 8.0);
                snapshot.append_border(&edge, &[2.0; 4], &[c; 4]);
            }
        }
    }

    #[derive(Default)]
    pub struct Columns {
        /// The narrowest column, and the most columns.
        pub least: Cell<i32>,
        pub most: Cell<i32>,
    }

    #[glib::object_subclass]
    impl ObjectSubclass for Columns {
        const NAME: &'static str = "HearthRichColumns";
        type Type = super::Columns;
        type ParentType = gtk::Widget;
    }

    impl ObjectImpl for Columns {
        fn dispose(&self) {
            while let Some(child) = self.obj().first_child() {
                child.unparent();
            }
        }
    }

    impl Columns {
        fn kids(&self) -> Vec<gtk::Widget> {
            let mut all = Vec::new();
            let mut at = self.obj().first_child();
            while let Some(w) = at {
                at = w.next_sibling();
                all.push(w);
            }
            all
        }

        /// How many stand in each row, and how high the row is.
        fn rows(&self, kids: &[gtk::Widget], width: i32) -> Vec<(usize, i32)> {
            // A child that needs more than its column gets fewer columns, never a cut edge.
            let need = kids.iter().map(|k| k.measure(gtk::Orientation::Horizontal, -1).0).max().unwrap_or(0);
            let mut left = kids;
            let rows = spread(width, self.least.get().max(need), self.most.get(), kids.len());
            rows.into_iter()
                .map(|n| {
                    let (row, rest) = left.split_at(n);
                    left = rest;
                    (n, row.iter().enumerate().map(|(i, k)| k.measure(gtk::Orientation::Vertical, place(width, n, i).1.max(need)).0).max().unwrap_or(0))
                })
                .collect()
        }
    }

    impl WidgetImpl for Columns {
        fn request_mode(&self) -> gtk::SizeRequestMode {
            gtk::SizeRequestMode::HeightForWidth
        }

        fn measure(&self, orientation: gtk::Orientation, for_size: i32) -> (i32, i32, i32, i32) {
            let kids = self.kids();
            let sizes = || kids.iter().map(|k| k.measure(gtk::Orientation::Horizontal, -1));
            let least = sizes().map(|s| s.0).max().unwrap_or(0);
            if orientation == gtk::Orientation::Horizontal {
                let n = self.most.get().min(kids.len() as i32).max(1);
                let natural = sizes().map(|s| s.1).max().unwrap_or(0).max(self.least.get()) * n + GAP * (n - 1);
                return (least, natural.max(least), -1, -1);
            }
            let width = if for_size < 0 { self.measure(gtk::Orientation::Horizontal, -1).1 } else { for_size };
            let rows = self.rows(&kids, width);
            let h = rows.iter().map(|r| r.1).sum::<i32>() + GAP * (rows.len() as i32 - 1).max(0);
            (h, h, -1, -1)
        }

        fn size_allocate(&self, width: i32, _height: i32, _baseline: i32) {
            let kids = self.kids();
            let rows = self.rows(&kids, width);
            let (mut next, mut y) = (kids.iter(), 0);
            let rtl = self.obj().direction() == gtk::TextDirection::Rtl;
            for (count, h) in rows {
                for (i, k) in next.by_ref().take(count).enumerate() {
                    let (x, w) = place(width, count, i);
                    // Only on a page narrower than the child itself.
                    let w = w.max(k.measure(gtk::Orientation::Horizontal, -1).0);
                    let x = if rtl { width - x - w } else { x };
                    k.allocate(w, h, -1, Some(gsk::Transform::new().translate(&graphene::Point::new(x as f32, y as f32))));
                }
                y += h + GAP;
            }
        }
    }

    /// The column of the chat in the middle of the page, or a line of text at its left edge.
    #[derive(Default)]
    pub struct Lane {
        pub child: RefCell<Option<gtk::Widget>>,
        /// The widest the column gets, and the widest what stands in it gets.
        pub column: Cell<i32>,
        pub most: Cell<i32>,
    }

    #[glib::object_subclass]
    impl ObjectSubclass for Lane {
        const NAME: &'static str = "HearthLane";
        type Type = super::Lane;
        type ParentType = gtk::Widget;
    }

    impl ObjectImpl for Lane {
        fn dispose(&self) {
            if let Some(c) = self.child.take() {
                c.unparent();
            }
        }
    }

    impl Lane {
        /// Where the child starts on a page this wide, and how wide it is.
        fn at(&self, child: &gtk::Widget, page: i32) -> (i32, i32) {
            let (start, w) = super::lane(page, self.column.get(), self.most.get());
            (start, w.max(child.measure(gtk::Orientation::Horizontal, -1).0))
        }
    }

    impl WidgetImpl for Lane {
        fn request_mode(&self) -> gtk::SizeRequestMode {
            gtk::SizeRequestMode::HeightForWidth
        }

        fn measure(&self, orientation: gtk::Orientation, for_size: i32) -> (i32, i32, i32, i32) {
            let Some(child) = self.child.borrow().clone() else { return (0, 0, -1, -1) };
            if orientation == gtk::Orientation::Horizontal {
                let (least, natural, _, _) = child.measure(orientation, -1);
                return (least, natural.min(self.most.get()).max(least), -1, -1);
            }
            let for_size = if for_size >= 0 { self.at(&child, for_size).1 } else { for_size };
            let (least, natural, _, _) = child.measure(orientation, for_size);
            (least, natural, -1, -1)
        }

        fn size_allocate(&self, width: i32, height: i32, _baseline: i32) {
            if let Some(c) = &*self.child.borrow() {
                let (start, w) = self.at(c, width);
                let x = if self.obj().direction() == gtk::TextDirection::Rtl { width - start - w } else { start };
                c.allocate(w, height, -1, Some(gsk::Transform::new().translate(&graphene::Point::new(x as f32, 0.0))));
            }
        }
    }

    /// Something that scrolls sideways when it is wider than its room, and is exactly as high
    /// as it is at that width. (A `ScrolledWindow` alone asks for the height its content would
    /// have at its narrowest.)
    #[derive(Default)]
    pub struct Sideways {
        pub scroll: RefCell<Option<(gtk::ScrolledWindow, gtk::Widget)>>,
    }

    #[glib::object_subclass]
    impl ObjectSubclass for Sideways {
        const NAME: &'static str = "HearthSideways";
        type Type = super::Sideways;
        type ParentType = gtk::Widget;
    }

    impl ObjectImpl for Sideways {
        fn dispose(&self) {
            if let Some((s, _)) = self.scroll.take() {
                s.unparent();
            }
        }
    }

    impl WidgetImpl for Sideways {
        fn request_mode(&self) -> gtk::SizeRequestMode {
            gtk::SizeRequestMode::HeightForWidth
        }

        fn measure(&self, orientation: gtk::Orientation, for_size: i32) -> (i32, i32, i32, i32) {
            let Some((scroll, child)) = self.scroll.borrow().clone() else { return (0, 0, -1, -1) };
            let (least, natural, _, _) = child.measure(gtk::Orientation::Horizontal, -1);
            let scroll_least = scroll.measure(orientation, -1).0;
            if orientation == gtk::Orientation::Horizontal {
                return (scroll_least, natural.max(scroll_least), -1, -1);
            }
            let width = if for_size < 0 { natural } else { for_size.max(least) };
            let h = child.measure(gtk::Orientation::Vertical, width).1.max(scroll_least);
            (h, h, -1, -1)
        }

        fn size_allocate(&self, width: i32, height: i32, _baseline: i32) {
            if let Some((s, _)) = &*self.scroll.borrow() {
                s.allocate(width, height, -1, None);
            }
        }
    }
}

const GAP: i32 = 8;

/// Where something no wider than `most` starts and how wide it is, in a column no wider than
/// `column` in the middle of a page.
fn lane(page: i32, column: i32, most: i32) -> (i32, i32) {
    let room = page.min(column);
    ((page - room) / 2, room.min(most))
}

/// The nth of `n` things that fill a row this wide: where it starts, and its width.
fn place(width: i32, n: usize, i: usize) -> (i32, i32) {
    let edge = |i: usize| (i64::from(width + GAP) * i as i64 / n.max(1) as i64) as i32;
    (edge(i), edge(i + 1) - edge(i) - GAP)
}

/// How many of `count` things stand in each row: as few rows as there is room for, and as even
/// as they get.
fn spread(width: i32, least: i32, most: i32, count: usize) -> Vec<usize> {
    let fit = ((width + GAP) / (least.max(1) + GAP)).clamp(1, most.max(1)) as usize;
    let rows = count.div_ceil(fit);
    (0..rows).map(|r| count / rows + usize::from(r < count % rows)).collect()
}

glib::wrapper! {
    pub struct Canvas(ObjectSubclass<imp::Canvas>) @extends gtk::Widget, @implements gtk::Accessible, gtk::Buildable, gtk::ConstraintTarget;
}

impl Canvas {
    /// `least` and `natural` width; `height` for a width; `draw` draws it. `name` is what a
    /// screen reader says for it.
    pub fn new(name: &str, (least, natural): (i32, i32), height: impl Fn(&Canvas, i32) -> i32 + 'static, draw: impl Fn(&Pen) + 'static) -> Canvas {
        let c: Canvas = glib::Object::new();
        c.imp().least.set((least, natural));
        c.imp().height.replace(Some(Box::new(height)));
        c.imp().draw.replace(Some(Box::new(draw)));
        c.update_property(&[gtk::accessible::Property::Label(name)]);
        DRAWN.with(|all| {
            let mut all = all.borrow_mut();
            if all.len() > 64 {
                all.retain(|w| w.upgrade().is_some());
            }
            all.push(c.downgrade());
        });
        c
    }

    /// `text` in the interface's font at `size` pixels.
    pub fn words(&self, text: &str, size: f64, bold: bool) -> pango::Layout {
        let l = self.create_pango_layout(Some(text));
        let mut font = self.pango_context().font_description().unwrap_or_default();
        font.set_absolute_size(size * f64::from(pango::SCALE));
        font.set_weight(if bold { pango::Weight::Semibold } else { pango::Weight::Normal });
        l.set_font_description(Some(&font));
        l.set_single_paragraph_mode(true);
        l
    }

    pub fn width_of(&self, text: &str, size: f64) -> f32 {
        self.words(text, size, false).pixel_size().0 as f32
    }
}

glib::wrapper! {
    pub struct Columns(ObjectSubclass<imp::Columns>) @extends gtk::Widget, @implements gtk::Accessible, gtk::Buildable, gtk::ConstraintTarget;
}

impl Columns {
    /// Up to `most` equal columns, none narrower than `least`.
    pub fn new(least: i32, most: i32) -> Columns {
        let c: Columns = glib::Object::new();
        c.imp().least.set(least);
        c.imp().most.set(most);
        c
    }

    pub fn append(&self, child: &impl IsA<gtk::Widget>) {
        child.set_parent(self);
    }
}

glib::wrapper! {
    pub struct Sideways(ObjectSubclass<imp::Sideways>) @extends gtk::Widget, @implements gtk::Accessible, gtk::Buildable, gtk::ConstraintTarget;
}

impl Sideways {
    pub fn new(child: &impl IsA<gtk::Widget>) -> Sideways {
        let w: Sideways = glib::Object::new();
        // External, not Never: up and down there is nothing to scroll, and the height is not asked for.
        let scroll = gtk::ScrolledWindow::builder().vscrollbar_policy(gtk::PolicyType::External).child(child).build();
        scroll.set_parent(&w);
        w.imp().scroll.replace(Some((scroll, child.clone().upcast())));
        w
    }
}

glib::wrapper! {
    pub struct Lane(ObjectSubclass<imp::Lane>) @extends gtk::Widget, @implements gtk::Accessible, gtk::Buildable, gtk::ConstraintTarget;
}

impl Lane {
    /// `child`, up to `most` wide, at the left edge of a column up to `column` wide.
    pub fn new(child: &impl IsA<gtk::Widget>, column: i32, most: i32) -> Lane {
        let w: Lane = glib::Object::new();
        w.imp().column.set(column);
        w.imp().most.set(most);
        w.set_child(child);
        w
    }

    pub fn child(&self) -> Option<gtk::Widget> {
        self.imp().child.borrow().clone()
    }

    pub fn set_child(&self, child: &impl IsA<gtk::Widget>) {
        if let Some(old) = self.imp().child.take() {
            old.unparent();
        }
        child.set_parent(self);
        self.imp().child.replace(Some(child.clone().upcast()));
    }

    /// Takes the child out, to put it into something else.
    pub fn take_child(&self) -> Option<gtk::Widget> {
        let child = self.imp().child.take();
        child.iter().for_each(|c| c.unparent());
        child
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn everything_starts_at_the_left_edge_of_the_one_column() {
        assert_eq!((lane(380, 1100, 1100), lane(380, 1100, 760)), ((0, 380), (0, 380)));
        assert_eq!((lane(1000, 1100, 1100), lane(1000, 1100, 760)), ((0, 1000), (0, 760)));
        assert_eq!((lane(1500, 1100, 1100), lane(1500, 1100, 760)), ((200, 1100), (200, 760)));
    }

    #[test]
    fn rows_fill_the_room_and_are_even() {
        assert_eq!(spread(320, 160, 4, 4), [1, 1, 1, 1]);
        assert_eq!(spread(328, 160, 4, 4), [2, 2]);
        assert_eq!(spread(700, 160, 4, 4), [4]);
        assert_eq!(spread(700, 160, 4, 5), [3, 2], "not 4 and 1");
        assert_eq!(spread(1100, 220, 4, 6), [3, 3], "not 4 and 2");
        assert_eq!(spread(1100, 220, 4, 7), [4, 3]);
        assert_eq!(spread(1100, 220, 4, 9), [3, 3, 3], "not 4, 4 and 1");
        assert_eq!(spread(1100, 220, 4, 10), [4, 3, 3]);
        assert_eq!(spread(500, 160, 4, 4), [2, 2], "not 3 and 1");
        assert_eq!(spread(2000, 160, 4, 2), [2], "no empty columns");
        assert_eq!(spread(10, 160, 4, 0), [0; 0]);
    }

    #[test]
    fn the_last_in_a_row_ends_with_the_row() {
        for (width, n) in [(328, 2), (701, 3), (1100, 7), (999, 12)] {
            let (x, w) = place(width, n, n - 1);
            assert_eq!(x + w, width);
            assert!((1..n).all(|i| place(width, n, i - 1).0 + place(width, n, i - 1).1 + GAP == place(width, n, i).0));
        }
    }

    /// Two of our types under one name end the app when the second is made.
    #[test]
    fn every_type_has_a_name_of_its_own() {
        fn look(dir: &std::path::Path, names: &mut Vec<(String, String)>) {
            for path in std::fs::read_dir(dir).unwrap().map(|f| f.unwrap().path()) {
                if path.is_dir() {
                    look(&path, names);
                } else if path.extension().is_some_and(|e| e == "rs") {
                    let text = std::fs::read_to_string(&path).unwrap();
                    let ours = text.lines().map(str::trim).filter(|l| l.starts_with("const NAME: ")).filter_map(|l| l.split('"').nth(1));
                    names.extend(ours.map(|n| (n.to_owned(), path.display().to_string())));
                }
            }
        }
        let mut names = Vec::new();
        look(std::path::Path::new(concat!(env!("CARGO_MANIFEST_DIR"), "/src")), &mut names);
        assert!(names.len() > 5, "{names:?}");
        names.sort();
        let twice: Vec<_> = names.windows(2).filter(|w| w[0].0 == w[1].0).collect();
        assert!(twice.is_empty(), "{twice:?}");
    }
}
