//! Words that come in softly: the newest words of an answer fade in from a blur while all the
//! rest of the page is ordinary, still text. The motion's numbers are in
//! [`hearth_core::rich_flow::timing`].

use std::cell::RefCell;

use adw::prelude::*;
use adw::subclass::prelude::*;
use gtk::{glib, graphene, pango};

use super::rich_draw::Lane;
use super::text;
use hearth_core::rich_flow::timing::{BLUR_PX, FADE_MS};

/// Words of the label that are not at full strength yet: from, to (bytes) and since when.
#[derive(Clone, Copy)]
struct Mark {
    from: usize,
    to: usize,
    born: f64,
    blur: bool,
}

mod imp {
    use super::*;

    #[derive(Default)]
    pub struct Soft {
        pub label: RefCell<Option<gtk::Label>>,
        pub(super) marks: RefCell<Vec<Mark>>,
    }

    #[glib::object_subclass]
    impl ObjectSubclass for Soft {
        const NAME: &'static str = "HearthSoft";
        type Type = super::Soft;
        type ParentType = gtk::Widget;

        fn class_init(klass: &mut Self::Class) {
            klass.set_layout_manager_type::<gtk::BinLayout>();
            klass.set_accessible_role(gtk::AccessibleRole::Presentation);
        }
    }

    impl ObjectImpl for Soft {
        fn dispose(&self) {
            if let Some(l) = self.label.take() {
                l.unparent();
            }
        }
    }

    impl WidgetImpl for Soft {
        fn snapshot(&self, snapshot: &gtk::Snapshot) {
            let Some(label) = self.label.borrow().clone() else { return };
            let me = self.obj();
            let marks = self.marks.borrow();
            if marks.is_empty() {
                me.snapshot_child(&label, snapshot);
                return;
            }
            let now = me.frame_clock().map_or(f64::MAX, |c| c.frame_time() as f64 / 1000.0);
            let own = gtk::Snapshot::new();
            me.snapshot_child(&label, &own);
            let Some(node) = own.to_node() else { return };
            let (still, soft) = super::cut_out(&label, &marks);
            // Room for what a letter draws outside its box, and for the label's own frame.
            for r in &still {
                snapshot.push_clip(r);
                snapshot.append_node(&node);
                snapshot.pop();
            }
            for (mark, rects) in marks.iter().zip(&soft) {
                let left = super::left(now - mark.born);
                snapshot.push_opacity(1.0 - left);
                let blur = mark.blur && left > 0.05;
                if blur {
                    snapshot.push_blur(BLUR_PX * left);
                }
                for r in rects {
                    snapshot.push_clip(r);
                    snapshot.append_node(&node);
                    snapshot.pop();
                }
                if blur {
                    snapshot.pop();
                }
                snapshot.pop();
            }
        }
    }
}

glib::wrapper! {
    /// A label whose newest words fade in.
    pub struct Soft(ObjectSubclass<imp::Soft>) @extends gtk::Widget, @implements gtk::Accessible, gtk::Buildable, gtk::ConstraintTarget;
}

/// How much of the way is left after `age` ms: 1 at the start, 0 at the end, easing out.
fn left(age: f64) -> f64 {
    (1.0 - (age / FADE_MS).clamp(0.0, 1.0)).powi(3)
}

/// The label without the words that are marked, and those words, each as rectangles.
fn cut_out(label: &gtk::Label, marks: &[Mark]) -> (Vec<graphene::Rect>, Vec<Vec<graphene::Rect>>) {
    const OUT: f32 = 4096.0;
    let px = |v: i32| v as f32 / pango::SCALE as f32;
    let (ox, oy) = label.layout_offsets();
    let (ox, oy) = (ox as f32, oy as f32);
    let mut soft = vec![Vec::new(); marks.len()];
    let mut still = Vec::new();
    let from = marks.iter().map(|m| m.from).min().unwrap_or(0) as i32;
    let mut iter = label.layout().iter();
    // Where the still part ends that was not written down yet.
    let mut top = -OUT;
    loop {
        if let Some(line) = iter.line_readonly() {
            let (start, end) = (line.start_index(), line.start_index() + line.length());
            if end > from {
                let (y0, y1) = iter.line_yrange();
                let (y0, y1) = (px(y0) + oy, px(y1) + oy);
                let x = px(iter.line_extents().1.x()) + ox;
                let (mut first, mut last) = (f32::MAX, f32::MIN);
                for (m, rects) in marks.iter().zip(&mut soft) {
                    let (a, b) = ((m.from as i32).max(start), (m.to as i32).min(end));
                    if a >= b {
                        continue;
                    }
                    let (a, b) = (px(line.index_to_x(a, false)) + x, px(line.index_to_x(b, false)) + x);
                    let (a, b) = (a.min(b), a.max(b));
                    rects.push(graphene::Rect::new(a, y0, b - a, y1 - y0));
                    (first, last) = (first.min(a), last.max(b));
                }
                if first < last {
                    if y0 > top {
                        still.push(graphene::Rect::new(-OUT, top, 3.0 * OUT, y0 - top));
                    }
                    still.push(graphene::Rect::new(-OUT, y0, first + OUT, y1 - y0));
                    still.push(graphene::Rect::new(last, y0, 2.0 * OUT, y1 - y0));
                    top = y1;
                }
            }
        }
        if !iter.next_line() {
            break;
        }
    }
    still.push(graphene::Rect::new(-OUT, top, 3.0 * OUT, 1.0e6));
    (still, soft)
}

impl Soft {
    pub fn new(label: &gtk::Label) -> Soft {
        let me: Soft = glib::Object::new();
        me.set_hexpand(label.hexpands());
        label.set_parent(&me);
        me.imp().label.replace(Some(label.clone()));
        me
    }

    pub fn label(&self) -> Option<gtk::Label> {
        self.imp().label.borrow().clone()
    }

    /// The words after byte `from` are new at `born` (ms of the frame clock).
    pub fn mark(&self, from: usize, born: f64, blur: bool) {
        let Some(to) = self.label().map(|l| l.text().len()).filter(|to| *to > from) else { return };
        self.imp().marks.borrow_mut().push(Mark { from, to, born, blur });
        self.queue_draw();
    }

    /// Takes over the words `old` was still bringing in: the same words, drawn anew.
    pub fn take_over(&self, old: &Soft) {
        self.imp().marks.replace(old.imp().marks.take());
    }

    /// A frame at `now`. True while something is still coming in.
    pub fn frame(&self, now: f64) -> bool {
        let mut marks = self.imp().marks.borrow_mut();
        if marks.is_empty() {
            return false;
        }
        let len = self.label().map_or(0, |l| l.text().len());
        marks.retain(|m| now - m.born < FADE_MS && m.to <= len);
        let more = !marks.is_empty();
        drop(marks);
        self.queue_draw();
        more
    }

    /// All of its words are simply there.
    pub fn still(&self) {
        if !self.imp().marks.take().is_empty() {
            self.queue_draw();
        }
    }

    /// Frames are needed.
    pub fn is_moving(&self) -> bool {
        !self.imp().marks.borrow().is_empty()
    }
}

/// Everything there is to read in `w` can come in softly from here on: each of its labels that
/// come word by word gets a [`Soft`] around it. Returns the widget to use instead of `w`.
pub fn soften(w: gtk::Widget) -> gtk::Widget {
    if let Some(l) = w.downcast_ref::<gtk::Label>() {
        return if text::is_calm(l) { Soft::new(l).upcast() } else { w };
    }
    if let Some(s) = w.downcast_ref::<gtk::ScrolledWindow>() {
        // A label in it sits in a viewport.
        let inner = s.child().map(|c| c.downcast_ref::<gtk::Viewport>().and_then(|v| v.child()).unwrap_or(c));
        if let Some(l) = inner.and_downcast::<gtk::Label>() {
            s.set_child(gtk::Widget::NONE);
            if let Some(v) = l.parent().and_downcast::<gtk::Viewport>() {
                v.set_child(gtk::Widget::NONE);
            }
            s.set_child(Some(&Soft::new(&l)));
        }
        return w;
    }
    if let Some(l) = w.downcast_ref::<Lane>() {
        if let Some(c) = l.take_child() {
            l.set_child(&soften(c));
        }
        return w;
    }
    if let Some(b) = w.downcast_ref::<gtk::Box>() {
        let mut at = b.first_child();
        while let Some(child) = at {
            at = child.next_sibling();
            if child.is::<gtk::Label>() {
                let before = child.prev_sibling();
                if child.downcast_ref::<gtk::Label>().is_some_and(text::is_calm) {
                    b.remove(&child);
                    b.insert_child_after(&soften(child), before.as_ref());
                }
            } else {
                soften(child);
            }
        }
    }
    w
}

/// The soft labels in `w`, in reading order.
pub fn softs(w: &impl IsA<gtk::Widget>) -> Vec<Soft> {
    let mut out = Vec::new();
    let mut stack = vec![w.clone().upcast::<gtk::Widget>()];
    while let Some(w) = stack.pop() {
        if let Some(s) = w.downcast_ref::<Soft>() {
            out.push(s.clone());
            continue;
        }
        let mut at = w.last_child();
        while let Some(child) = at {
            at = child.prev_sibling();
            stack.push(child);
        }
    }
    out
}

/// Whether anything may move: GNOME's switch for animations.
pub fn moves() -> bool {
    gtk::Settings::default().is_none_or(|s| s.is_gtk_enable_animations())
}

/// Something new that is not words (a card, a step, the frame of a code block) fades in once.
pub fn arrive(w: &impl IsA<gtk::Widget>) {
    if !moves() {
        return;
    }
    w.add_css_class("arrive");
    let weak = w.upcast_ref::<gtk::Widget>().downgrade();
    // It is over: a page that is hidden and shown again must not play it once more.
    glib::timeout_add_local_once(std::time::Duration::from_millis(FADE_MS as u64 + 100), move || {
        if let Some(w) = weak.upgrade() {
            w.remove_css_class("arrive");
        }
    });
}
