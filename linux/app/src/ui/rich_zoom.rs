//! A diagram opened large: it starts at the top, at its own size or a little smaller when all of
//! it then fits, and scrolls when it is larger than its place. The buttons, Ctrl and the wheel or + and − make it larger or smaller; it is
//! moved by dragging, by the wheel or with the arrow keys.

use std::cell::{Cell, RefCell};
use std::rc::Rc;

use adw::prelude::*;
use gtk::{accessible, gdk, glib};

const LEAST: f64 = 0.25;
const MOST: f64 = 4.0;
const STEP: f64 = 1.25;
/// What stays free at the right of one that fits, as wide as the grip at the left.
const END: i32 = 16;

thread_local! {
    /// The view that is on the screen now, for [`takes_wheel`].
    static SHOWN: RefCell<glib::WeakRef<gtk::ScrolledWindow>> = RefCell::new(glib::WeakRef::new());
}

/// Whether Ctrl and the wheel belong to the diagram under the pointer, not to the size of the app.
pub fn takes_wheel() -> bool {
    SHOWN.with(|s| s.borrow().upgrade()).is_some_and(|s| s.is_mapped() && s.state_flags().contains(gtk::StateFlags::PRELIGHT))
}

fn next(scale: f64, steps: f64) -> f64 {
    let to = scale * STEP.powf(steps);
    // Its own size is met on the way, whatever it started from.
    let to = if (to - 1.0).abs() < 0.02 { 1.0 } else { to };
    to.clamp(LEAST, MOST)
}

/// How large it starts: whole when that needs no more than a fifth off, else at its own size.
fn first(size: (f64, f64), place: (f64, f64)) -> f64 {
    let whole = (place.0 / size.0).min(place.1 / size.1);
    if (0.8..1.0).contains(&whole) {
        whole
    } else {
        1.0
    }
}

/// Where to scroll to, so that what is `at` from the edge of the place stays there.
fn keeps(value: f64, at: f64, grown: f64) -> f64 {
    ((value + at) * grown - at).max(0.0)
}

struct View {
    scroller: gtk::ScrolledWindow,
    picture: gtk::Picture,
    says: gtk::Button,
    less: gtk::Button,
    more: gtk::Button,
    /// Its own size.
    size: (f64, f64),
    scale: Cell<f64>,
    /// What the person chose. Nothing: it goes with its place.
    chosen: Rc<Cell<Option<f64>>>,
}

impl View {
    fn draw(&self) {
        let z = self.scale.get();
        self.picture.set_size_request((self.size.0 * z).round() as i32, (self.size.1 * z).round() as i32);
        self.says.set_label(&format!("{} %", (z * 100.0).round()).replace(' ', ""));
        self.less.set_sensitive(z > LEAST);
        self.more.set_sensitive(z < MOST);
    }

    /// Makes it larger around a point of the place.
    fn to(&self, scale: f64, at: (f64, f64)) {
        self.chosen.set(Some(scale));
        let grown = scale / self.scale.get();
        if (grown - 1.0).abs() < 1e-6 {
            return;
        }
        self.scale.set(scale);
        self.draw();
        for (a, at, long) in [(self.scroller.hadjustment(), at.0, self.size.0), (self.scroller.vadjustment(), at.1, self.size.1)] {
            let to = keeps(a.value(), at, grown);
            // The new length is known before it is laid out, so nothing jumps in between.
            a.set_upper((long * scale).max(a.page_size()));
            a.set_value(to);
        }
    }

    /// As large as it starts, in a place of this size. Nothing when the person chose a size.
    fn fit(&self) {
        let place = (f64::from(self.scroller.width() - END), f64::from(self.scroller.height()));
        if self.chosen.get().is_none() && place.0 > 1.0 && place.1 > 1.0 {
            self.scale.set(first(self.size, place));
            self.draw();
        }
        self.scroller.set_opacity(1.0);
    }

    fn middle(&self) -> (f64, f64) {
        (f64::from(self.scroller.width()) / 2.0, f64::from(self.scroller.height()) / 2.0)
    }
}

/// `dense` is how many of the picture's own pixels make one. `chosen` outlives a new drawing.
pub fn view(name: &str, t: &gdk::Texture, dense: f64, chosen: &Rc<Cell<Option<f64>>>) -> gtk::Widget {
    let picture = gtk::Picture::builder().paintable(t).content_fit(gtk::ContentFit::Fill).halign(gtk::Align::Start).valign(gtk::Align::Start).alternative_text(name).build();
    let scroller = gtk::ScrolledWindow::builder().child(&picture).hexpand(true).vexpand(true).focusable(true).build();
    scroller.update_property(&[accessible::Property::Label(name)]);
    scroller.set_cursor_from_name(Some("grab"));
    let button = |label: &str, tip: &str| {
        let b = gtk::Button::builder().label(label).tooltip_text(tip).build();
        b.update_property(&[accessible::Property::Label(tip)]);
        b
    };
    let (less, says, more) = (button("−", "Smaller"), button("", "Own size"), button("+", "Larger"));
    says.add_css_class("nums");
    let bar = gtk::Box::builder().halign(gtk::Align::End).valign(gtk::Align::End).margin_end(16).margin_bottom(16).overflow(gtk::Overflow::Hidden).build();
    bar.add_css_class("zoom-bar");
    [&less, &says, &more].into_iter().for_each(|b| bar.append(b));
    let size = (f64::from(t.width().max(1)) / dense, f64::from(t.height().max(1)) / dense);
    let v = Rc::new(View { scroller: scroller.clone(), picture, says, less, more, size, scale: Cell::new(chosen.get().unwrap_or(1.0)), chosen: chosen.clone() });
    v.draw();
    // Its place is known only once it is laid out; until then it is not seen at a wrong size.
    v.scroller.set_opacity(0.0);
    for a in [v.scroller.hadjustment(), v.scroller.vadjustment()] {
        let me = Rc::downgrade(&v);
        a.connect_page_size_notify(move |_| {
            let me = me.clone();
            glib::idle_add_local_once(move || me.upgrade().iter().for_each(|v| v.fit()));
        });
    }

    // The buttons hold what they act on weakly: they are a part of it.
    for (b, steps) in [(&v.less, -1.0), (&v.more, 1.0)] {
        let me = Rc::downgrade(&v);
        b.connect_clicked(move |_| me.upgrade().iter().for_each(|v| v.to(next(v.scale.get(), steps), v.middle())));
    }
    let me = Rc::downgrade(&v);
    v.says.connect_clicked(move |_| me.upgrade().iter().for_each(|v| v.to(1.0, v.middle())));

    let pointer = Rc::new(Cell::new((0.0, 0.0)));
    let motion = gtk::EventControllerMotion::new();
    let p = pointer.clone();
    motion.connect_motion(move |_, x, y| p.set((x, y)));
    scroller.add_controller(motion);
    let wheel = gtk::EventControllerScroll::new(gtk::EventControllerScrollFlags::VERTICAL);
    wheel.set_propagation_phase(gtk::PropagationPhase::Capture);
    let me = Rc::downgrade(&v);
    wheel.connect_scroll(move |wheel, _, dy| {
        let (true, Some(v)) = (wheel.current_event_state().contains(gdk::ModifierType::CONTROL_MASK), me.upgrade()) else {
            return glib::Propagation::Proceed;
        };
        let notch = if wheel.unit() == gdk::ScrollUnit::Surface { 40.0 } else { 1.0 };
        v.to(next(v.scale.get(), -dy / notch), pointer.get());
        glib::Propagation::Stop
    });
    scroller.add_controller(wheel);

    let drag = gtk::GestureDrag::new();
    let from = Rc::new(Cell::new((0.0, 0.0)));
    let (me, f) = (Rc::downgrade(&v), from.clone());
    drag.connect_drag_begin(move |_, _, _| {
        if let Some(v) = me.upgrade() {
            f.set((v.scroller.hadjustment().value(), v.scroller.vadjustment().value()));
            v.scroller.set_cursor_from_name(Some("grabbing"));
            v.scroller.grab_focus();
        }
    });
    let me = Rc::downgrade(&v);
    drag.connect_drag_update(move |_, x, y| {
        if let Some(v) = me.upgrade() {
            v.scroller.hadjustment().set_value(from.get().0 - x);
            v.scroller.vadjustment().set_value(from.get().1 - y);
        }
    });
    let me = Rc::downgrade(&v);
    drag.connect_drag_end(move |_, _, _| me.upgrade().iter().for_each(|v| v.scroller.set_cursor_from_name(Some("grab"))));
    scroller.add_controller(drag);

    // With Ctrl these keys are the app's own size.
    let keys = gtk::EventControllerKey::new();
    let me = Rc::downgrade(&v);
    keys.connect_key_pressed(move |_, key, _, held| {
        let Some(v) = me.upgrade().filter(|_| !held.contains(gdk::ModifierType::CONTROL_MASK)) else { return glib::Propagation::Proceed };
        let to = match key {
            gdk::Key::plus | gdk::Key::equal | gdk::Key::KP_Add => next(v.scale.get(), 1.0),
            gdk::Key::minus | gdk::Key::KP_Subtract => next(v.scale.get(), -1.0),
            gdk::Key::_0 | gdk::Key::KP_0 => 1.0,
            _ => return glib::Propagation::Proceed,
        };
        v.to(to, v.middle());
        glib::Propagation::Stop
    });
    scroller.add_controller(keys);
    scroller.connect_map(|s| SHOWN.with(|shown| _ = shown.replace(s.downgrade())));

    let all = gtk::Overlay::builder().child(&scroller).vexpand(true).build();
    all.add_overlay(&bar);
    // It lives as long as what it draws.
    let hold = RefCell::new(Some(v));
    all.connect_destroy(move |_| _ = hold.take());
    all.upcast()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn it_grows_in_steps_between_its_ends_and_meets_its_own_size() {
        assert_eq!(next(1.0, 1.0), 1.25);
        assert_eq!(next(next(1.0, 1.0), -1.0), 1.0);
        assert_eq!(next(3.9, 1.0), MOST);
        assert_eq!(next(0.26, -1.0), LEAST);
        assert_eq!(next(LEAST, -5.0), LEAST);
    }

    #[test]
    fn it_starts_whole_when_little_has_to_go() {
        assert_eq!(first((600.0, 80.0), (500.0, 700.0)), 500.0 / 600.0);
        assert_eq!(first((600.0, 80.0), (480.0, 700.0)), 0.8);
        assert_eq!(first((600.0, 80.0), (470.0, 700.0)), 1.0);
        assert_eq!(first((600.0, 900.0), (580.0, 700.0)), 1.0);
        assert_eq!(first((100.0, 80.0), (500.0, 700.0)), 1.0);
    }

    #[test]
    fn what_is_under_the_pointer_stays_there() {
        // 150 of the drawing is under the pointer; twice as large that is 300, still at 50.
        assert_eq!(keeps(100.0, 50.0, 2.0), 250.0);
        assert_eq!(keeps(250.0, 50.0, 0.5), 100.0);
        assert_eq!(keeps(0.0, 50.0, 0.5), 0.0);
    }
}
