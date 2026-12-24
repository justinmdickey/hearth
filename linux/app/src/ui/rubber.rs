//! A page that gives a little when it is scrolled past its end, and settles back.
//!
//! `rubber::band(&scroller)` once the scroller has its child: that is all a page needs. Only what
//! is drawn moves. The layout, the adjustment and every position asked for stay as they are, and
//! the scroller cuts what it draws, so nothing shows outside of it.

use std::cell::{Cell, RefCell};

use adw::prelude::*;
use adw::subclass::prelude::*;
use gtk::{gdk, glib, graphene};
use hearth_core::spring::{pull_for, stretched, Spring};

/// Pixels per unit of a touchpad, as `GtkScrolledWindow` counts them.
const UNIT: f64 = 2.5;
/// Fingers that say nothing for this long have let go.
const SILENT: std::time::Duration = std::time::Duration::from_millis(500);

mod imp {
    use super::*;

    #[derive(Default)]
    pub struct Rubber {
        pub child: RefCell<Option<gtk::Widget>>,
        pub adj: RefCell<Option<gtk::Adjustment>>,
        /// How far the fingers have pulled past the end: below 0 at the bottom.
        pub pull: Cell<f64>,
        /// How far the page is drawn from its place.
        pub offset: Cell<f64>,
        /// On its way back since this frame time.
        pub spring: Cell<Option<(Spring, i64)>>,
        pub ticking: Cell<bool>,
        /// Fingers went up while the page was moving: it may reach an end with some speed.
        pub flung: Cell<bool>,
        /// The last place, when that was, and the speed there.
        pub last: Cell<(f64, i64, f64)>,
        pub silent: RefCell<Option<glib::SourceId>>,
    }

    #[glib::object_subclass]
    impl ObjectSubclass for Rubber {
        const NAME: &'static str = "HearthRubber";
        type Type = super::Rubber;
        type ParentType = gtk::Widget;
    }

    impl ObjectImpl for Rubber {
        fn dispose(&self) {
            if let Some(s) = self.silent.take() {
                s.remove();
            }
            if let Some(c) = self.child.take() {
                c.unparent();
            }
        }
    }

    impl WidgetImpl for Rubber {
        fn request_mode(&self) -> gtk::SizeRequestMode {
            self.child.borrow().as_ref().map_or(gtk::SizeRequestMode::HeightForWidth, |c| c.request_mode())
        }

        fn measure(&self, orientation: gtk::Orientation, for_size: i32) -> (i32, i32, i32, i32) {
            let (least, natural, _, _) = self.child.borrow().as_ref().map_or((0, 0, -1, -1), |c| c.measure(orientation, for_size));
            (least, natural, -1, -1)
        }

        fn size_allocate(&self, width: i32, height: i32, _baseline: i32) {
            if let Some(c) = &*self.child.borrow() {
                c.allocate(width, height, -1, None);
            }
        }

        fn snapshot(&self, snapshot: &gtk::Snapshot) {
            snapshot.translate(&graphene::Point::new(0.0, self.offset.get() as f32));
            if let Some(c) = &*self.child.borrow() {
                self.obj().snapshot_child(c, snapshot);
            }
        }
    }
}

glib::wrapper! {
    pub struct Rubber(ObjectSubclass<imp::Rubber>) @extends gtk::Widget, @implements gtk::Accessible, gtk::Buildable, gtk::ConstraintTarget;
}

/// Gives the page in `scroller` its spring. The scroller must have its child already.
pub fn band(scroller: &gtk::ScrolledWindow) -> Option<Rubber> {
    let view = scroller.child().and_downcast::<gtk::Viewport>()?;
    let page = view.child()?;
    let me: Rubber = glib::Object::new();
    me.set_vexpand(page.vexpands());
    view.set_child(gtk::Widget::NONE);
    page.set_parent(&me);
    me.imp().child.replace(Some(page));
    view.set_child(Some(&me));
    me.imp().adj.replace(Some(scroller.vadjustment()));

    // On the page, not on the scroller: it hears the fingers just before the scroller does, and
    // only what nothing inside the page has used.
    let fingers = gtk::EventControllerScroll::new(gtk::EventControllerScrollFlags::VERTICAL | gtk::EventControllerScrollFlags::KINETIC);
    let weak = me.downgrade();
    fingers.connect_scroll(move |c, _, dy| match weak.upgrade() {
        // A wheel has steps, not fingers: the page just ends.
        Some(me) if c.unit() == gdk::ScrollUnit::Surface && me.moved(dy * UNIT) => glib::Propagation::Stop,
        _ => glib::Propagation::Proceed,
    });
    let weak = me.downgrade();
    fingers.connect_scroll_begin(move |_| weak.upgrade().into_iter().for_each(|me| me.imp().flung.set(false)));
    let weak = me.downgrade();
    fingers.connect_scroll_end(move |_| weak.upgrade().into_iter().for_each(|me| me.let_go()));
    let weak = me.downgrade();
    fingers.connect_decelerate(move |_, _, speed| weak.upgrade().into_iter().for_each(|me| me.imp().flung.set(speed != 0.0 && me.imp().offset.get() == 0.0)));
    me.add_controller(fingers);
    let weak = me.downgrade();
    scroller.vadjustment().connect_value_changed(move |adj| weak.upgrade().into_iter().for_each(|me| me.passed(adj)));
    Some(me)
}

impl Rubber {
    /// The fingers moved the page by `dy`. True when that went into the spring and not into
    /// scrolling.
    pub fn moved(&self, dy: f64) -> bool {
        let me = self.imp();
        let Some(adj) = me.adj.borrow().clone() else { return false };
        if !self.settings().is_gtk_enable_animations() || dy == 0.0 {
            return false;
        }
        // Caught on its way back.
        if me.spring.take().is_some() {
            me.pull.set(pull_for(me.offset.get()));
        }
        let pull = me.pull.get();
        let (top, end) = (adj.lower(), (adj.upper() - adj.page_size()).max(adj.lower()));
        if pull != 0.0 {
            // Further out, or back towards the end; past that it scrolls again.
            let now = pull - dy;
            let over = now * pull <= 0.0;
            self.pull_to(if over { 0.0 } else { now });
            return true;
        }
        let to = adj.value() + dy;
        let past = if to < top {
            to - top
        } else if to > end {
            to - end
        } else {
            return false;
        };
        adj.set_value(if past < 0.0 { top } else { end });
        self.pull_to(-past);
        true
    }

    fn pull_to(&self, pull: f64) {
        let me = self.imp();
        me.pull.set(pull);
        self.draw_at(stretched(pull));
        if let Some(s) = me.silent.take() {
            s.remove();
        }
        if pull != 0.0 {
            let weak = self.downgrade();
            me.silent.replace(Some(glib::timeout_add_local_once(SILENT, move || {
                if let Some(me) = weak.upgrade() {
                    me.imp().silent.take();
                    me.let_go();
                }
            })));
        }
    }

    /// The fingers are up.
    pub fn let_go(&self) {
        let me = self.imp();
        if let Some(s) = me.silent.take() {
            s.remove();
        }
        me.pull.set(0.0);
        if me.offset.get() != 0.0 && me.spring.get().is_none() {
            self.start(Spring::back(me.offset.get()));
        }
    }

    /// The page stands somewhere else now. After a fling, its end takes up the speed that is left.
    fn passed(&self, adj: &gtk::Adjustment) {
        let me = self.imp();
        let (value, now) = (adj.value(), glib::monotonic_time());
        let (before, then, speed) = me.last.get();
        let took = (now - then) as f64 / 1e6;
        // Between two frames of one movement.
        let fresh = if (0.001..0.1).contains(&took) { (value - before) / took } else { 0.0 };
        me.last.set((value, now, fresh));
        if !me.flung.get() {
            return;
        }
        let end = (adj.upper() - adj.page_size()).max(adj.lower());
        if value <= adj.lower() || value >= end {
            me.flung.set(false);
            // The last step stops at the end, so it can be shorter than the speed was.
            let speed = if speed.abs() > fresh.abs() { speed } else { fresh };
            self.fling(speed);
        }
    }

    /// The page reached its end with `speed` pixels a second.
    pub fn fling(&self, speed: f64) {
        if self.settings().is_gtk_enable_animations() && speed != 0.0 {
            self.start(Spring::fling(-speed));
        }
    }

    fn start(&self, spring: Spring) {
        let me = self.imp();
        me.spring.set(Some((spring, self.frame_clock().map_or(0, |c| c.frame_time()))));
        if me.ticking.replace(true) {
            return;
        }
        self.add_tick_callback(|me, clock| {
            let imp = me.imp();
            let now = imp.spring.get().and_then(|(s, since)| s.at((clock.frame_time() - since) as f64 / 1e6));
            // Caught by the fingers: they hold it now.
            if imp.spring.get().is_some() {
                me.draw_at(now.unwrap_or(0.0));
            }
            if now.is_none() {
                imp.spring.set(None);
                imp.ticking.set(false);
                return glib::ControlFlow::Break;
            }
            glib::ControlFlow::Continue
        });
    }

    fn draw_at(&self, offset: f64) {
        if self.imp().offset.replace(offset) != offset {
            self.queue_draw();
        }
    }

    /// How far the page is drawn from its place.
    pub fn offset(&self) -> f64 {
        self.imp().offset.get()
    }
}
