//! The size of the interface. Everything in the window is laid out at 100% and drawn bigger or
//! smaller as one picture: text, icons, spacing, controls. [`Scaler`] does that for its one
//! child; the window has one, and so has every popover, which is a surface of its own.
//!
//! The size drawn is the person's ([`SIZES`], in percent) times the desktop's own text scaling.
//! A child that would not fit its window at that size is drawn as large as does fit, so no
//! control ends up outside the window.

use std::cell::{Cell, RefCell};

use adw::prelude::*;
use adw::subclass::prelude::*;
use gtk::{glib, gsk};

/// The sizes to pick from, in percent, in steps of 10.
pub const SIZES: std::ops::RangeInclusive<u32> = 80..=200;
/// Without a choice. A little over 100: at 100 the small text is smaller than in other apps.
pub const DEFAULT: u32 = 110;
const STEP: u32 = 10;

/// A saved or asked-for size as one of the steps; 0 or nonsense gives the default.
pub fn size(percent: u32) -> u32 {
    if percent == 0 || percent > 1000 {
        return DEFAULT;
    }
    ((percent + STEP / 2) / STEP * STEP).clamp(*SIZES.start(), *SIZES.end())
}

/// One step up or down from `percent`, staying within [`SIZES`].
pub fn step(percent: u32, up: bool) -> u32 {
    let now = size(percent);
    size(if up { now + STEP } else { now - STEP })
}

/// The desktop's text scaling as a factor, from GTK's font resolution (1024ths of a dot per
/// inch, 96 is 1.0; not set gives -1).
pub fn text_scaling(xft_dpi: i32) -> f64 {
    if xft_dpi <= 0 {
        1.0
    } else {
        (f64::from(xft_dpi) / 1024.0 / 96.0).clamp(0.5, 3.0)
    }
}

/// How large a child is drawn: `wanted`, or less when its least width or height does not fit.
/// `least_height` gives the least height for a width.
fn fitting(wanted: f64, width: i32, height: i32, least_width: i32, least_height: impl Fn(i32) -> i32) -> f64 {
    let mut z = wanted;
    if least_width > 0 {
        z = z.min(f64::from(width) / f64::from(least_width));
    }
    let least = least_height(inner(width, z));
    if least > 0 {
        z = z.min(f64::from(height) / f64::from(least));
    }
    z.max(0.1)
}

/// A length outside the scaler as one inside it; rounded up, so that no gap is left at the edge.
fn inner(outer: i32, z: f64) -> i32 {
    (f64::from(outer) / z - 0.001).ceil() as i32
}

/// A length inside the scaler as one outside it.
fn outer(inner: i32, z: f64) -> i32 {
    (f64::from(inner) * z - 0.001).ceil() as i32
}

thread_local! {
    /// The factor asked for: the person's size times the desktop's text scaling.
    static WANTED: Cell<f64> = const { Cell::new(DEFAULT as f64 / 100.0) };
    /// The factor the window is drawn with; popovers are never larger than it.
    static WINDOW: Cell<f64> = const { Cell::new(DEFAULT as f64 / 100.0) };
    static ALL: RefCell<Vec<glib::WeakRef<Scaler>>> = const { RefCell::new(Vec::new()) };
}

/// The factor asked for.
pub fn factor() -> f64 {
    WANTED.with(Cell::get)
}

/// The factor the window is drawn with: less than [`factor`] when the window is too small for it.
pub fn drawn() -> f64 {
    WINDOW.with(Cell::get)
}

/// Draws everything at `percent` times the desktop's text scaling from now on.
pub fn set(percent: u32) {
    // The pictures of the walk are the same on every machine.
    let text = gtk::Settings::default().filter(|_| !super::devshot::headless()).map_or(1.0, |s| text_scaling(s.gtk_xft_dpi()));
    let z = f64::from(size(percent)) / 100.0 * text;
    WANTED.with(|w| w.set(z));
    WINDOW.with(|w| w.set(z));
    ALL.with(|all| {
        all.borrow_mut().retain(|s| s.upgrade().is_some());
        for s in all.borrow().iter().filter_map(|s| s.upgrade()) {
            s.queue_resize();
        }
    });
}

mod imp {
    use super::*;

    #[derive(Default)]
    pub struct Scaler {
        pub child: RefCell<Option<gtk::Widget>>,
        /// The window's own: it says how large popovers may be.
        pub window: Cell<bool>,
    }

    #[glib::object_subclass]
    impl ObjectSubclass for Scaler {
        const NAME: &'static str = "HearthScaler";
        type Type = super::Scaler;
        type ParentType = gtk::Widget;
    }

    impl ObjectImpl for Scaler {
        fn dispose(&self) {
            if let Some(child) = self.child.take() {
                child.unparent();
            }
        }
    }

    impl Scaler {
        fn wanted(&self) -> f64 {
            if self.window.get() {
                factor()
            } else {
                factor().min(drawn())
            }
        }
    }

    impl WidgetImpl for Scaler {
        fn request_mode(&self) -> gtk::SizeRequestMode {
            self.child.borrow().as_ref().map_or(gtk::SizeRequestMode::ConstantSize, |c| c.request_mode())
        }

        fn measure(&self, orientation: gtk::Orientation, for_size: i32) -> (i32, i32, i32, i32) {
            let child = self.child.borrow();
            let Some(child) = child.as_ref() else { return (0, 0, -1, -1) };
            let z = self.wanted();
            // Never less than the child's own least in the other direction.
            let across = if for_size < 0 {
                -1
            } else {
                let other = if orientation == gtk::Orientation::Horizontal { gtk::Orientation::Vertical } else { gtk::Orientation::Horizontal };
                inner(for_size, z).max(child.measure(other, -1).0)
            };
            let (least, natural, _, _) = child.measure(orientation, across);
            // It can be drawn smaller when it has to be.
            let small = z.min(f64::from(*SIZES.start()) / 100.0);
            (outer(least, small), outer(natural, z), -1, -1)
        }

        fn size_allocate(&self, width: i32, height: i32, _baseline: i32) {
            let child = self.child.borrow();
            let Some(child) = child.as_ref() else { return };
            let least_width = child.measure(gtk::Orientation::Horizontal, -1).0;
            let z = fitting(self.wanted(), width, height, least_width, |w| child.measure(gtk::Orientation::Vertical, w.max(least_width)).0);
            if self.window.get() {
                WINDOW.with(|w| w.set(z));
            }
            let w = inner(width, z).max(least_width);
            let h = inner(height, z).max(child.measure(gtk::Orientation::Vertical, w).0);
            child.allocate(w, h, -1, Some(gsk::Transform::new().scale(z as f32, z as f32)));
        }
    }
}

glib::wrapper! {
    pub struct Scaler(ObjectSubclass<imp::Scaler>) @extends gtk::Widget, @implements gtk::Accessible, gtk::Buildable, gtk::ConstraintTarget;
}

/// `child`, drawn at the size of the interface. For everything that is a surface of its own: the
/// child of a popover or of a second window. What is inside the window is scaled already.
pub fn scaled(child: &impl IsA<gtk::Widget>) -> Scaler {
    let s: Scaler = glib::Object::new();
    s.set_overflow(gtk::Overflow::Hidden);
    child.set_parent(&s);
    s.imp().child.replace(Some(child.clone().upcast()));
    ALL.with(|all| all.borrow_mut().push(s.downgrade()));
    s
}

/// The window's content.
pub fn scaled_window(child: &impl IsA<gtk::Widget>) -> Scaler {
    let s = scaled(child);
    s.imp().window.set(true);
    s
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sizes_are_steps_of_ten_from_80_to_200() {
        assert_eq!([0, 5000, 1, 80, 84, 85, 110, 200, 201, 990].map(size), [110, 110, 80, 80, 80, 90, 110, 200, 200, 200]);
        assert_eq!((step(110, true), step(110, false)), (120, 100));
        assert_eq!((step(200, true), step(80, false), step(0, true)), (200, 80, 120));
        let mut at = 80;
        let mut steps = 0;
        while at < 200 {
            at = step(at, true);
            steps += 1;
        }
        assert_eq!(steps, 12);
    }

    #[test]
    fn the_desktops_text_scaling_counts() {
        assert_eq!([-1, 0, 96 * 1024, 144 * 1024].map(text_scaling), [1.0, 1.0, 1.0, 1.5]);
        assert!((text_scaling(117_964) - 1.2).abs() < 0.001);
    }

    #[test]
    fn what_does_not_fit_is_drawn_as_large_as_fits() {
        // Room for everything: as asked.
        assert_eq!(fitting(2.0, 1600, 1200, 360, |_| 480), 2.0);
        // 420 wide holds 360 at 1.17, not at 2.
        assert!((fitting(2.0, 420, 1200, 360, |_| 480) - 420.0 / 360.0).abs() < 1e-9);
        // The height counts too.
        assert_eq!(fitting(2.0, 1600, 720, 360, |_| 480), 1.5);
        assert_eq!((inner(420, 420.0 / 360.0), outer(360, 420.0 / 360.0)), (360, 420));
        assert_eq!((inner(1000, 1.1), outer(910, 1.1)), (910, 1001));
    }
}
