//! The groups of a page, one under the other where it is narrow and in two columns where there is
//! room. The children stay where they are in the page's order, so the keyboard goes through
//! them the same way in both.

use adw::prelude::*;
use adw::subclass::prelude::*;
use gtk::glib;

/// Between two groups, and between the columns.
const GAP: i32 = 16;
/// As wide as one column has to be before there are two.
const COLUMN: i32 = 400;
/// The widest the two get together. Beyond it a name and its switch are too far apart.
pub const WIDEST: i32 = 1600;

/// The width of each of two columns in `width`, if there is room for them.
fn halves(width: i32) -> Option<i32> {
    (width >= 2 * COLUMN + GAP).then_some((width - GAP) / 2)
}

mod imp {
    use super::*;
    use std::cell::Cell;

    #[derive(Default)]
    pub struct Columns {
        /// How many children the left column gets, and how many the two together. What comes after
        /// those lies under both, as wide as both.
        pub left: Cell<usize>,
        pub beside: Cell<usize>,
    }

    #[glib::object_subclass]
    impl ObjectSubclass for Columns {
        const NAME: &'static str = "HearthColumns";
        type Type = super::Columns;
        type ParentType = gtk::Widget;
    }

    impl ObjectImpl for Columns {
        fn dispose(&self) {
            while let Some(c) = self.obj().first_child() {
                c.unparent();
            }
        }
    }

    impl Columns {
        /// Each child that shows, with its place: x, y, width, height.
        pub fn places(&self, width: i32) -> Vec<(gtk::Widget, [i32; 4])> {
            let two = halves(width);
            let mut one = two.unwrap_or(width);
            let (mut x, mut y, mut places) = (0, 0, Vec::new());
            let mut child = self.obj().first_child();
            let mut nth = 0;
            while let Some(c) = child {
                if two.is_some() && nth == self.left.get() {
                    (x, y) = (one + GAP, 0);
                }
                if two.is_some() && nth == self.beside.get() {
                    (x, one) = (0, width);
                    y = places.iter().map(|(_, [_, y, _, high]): &(gtk::Widget, [i32; 4])| y + high + GAP).max().unwrap_or(0);
                }
                if c.should_layout() {
                    let high = c.measure(gtk::Orientation::Vertical, one).1;
                    places.push((c.clone(), [x, y, one, high]));
                    y += high + GAP;
                }
                nth += 1;
                child = c.next_sibling();
            }
            places
        }
    }

    impl WidgetImpl for Columns {
        fn request_mode(&self) -> gtk::SizeRequestMode {
            gtk::SizeRequestMode::HeightForWidth
        }

        fn measure(&self, orientation: gtk::Orientation, for_size: i32) -> (i32, i32, i32, i32) {
            let (mut least, mut natural) = (0, 0);
            let mut child = self.obj().first_child();
            while let Some(c) = child {
                if c.should_layout() {
                    let (a, b, ..) = c.measure(gtk::Orientation::Horizontal, -1);
                    (least, natural) = (least.max(a), natural.max(b));
                }
                child = c.next_sibling();
            }
            if orientation == gtk::Orientation::Horizontal {
                return (least, natural.max(WIDEST), -1, -1);
            }
            let width = if for_size < 0 { natural } else { for_size };
            let high = self.places(width.max(least)).iter().map(|(_, p)| p[1] + p[3]).max().unwrap_or(0);
            (high, high, -1, -1)
        }

        fn size_allocate(&self, width: i32, _height: i32, _baseline: i32) {
            for (c, [x, y, w, h]) in self.places(width) {
                c.size_allocate(&gtk::Allocation::new(x, y, w, h), -1);
            }
        }
    }
}

glib::wrapper! {
    pub struct Columns(ObjectSubclass<imp::Columns>) @extends gtk::Widget, @implements gtk::Accessible, gtk::Buildable, gtk::ConstraintTarget;
}

impl Columns {
    /// Two columns, with the first `left` children in the left one.
    pub fn new(left: usize) -> Columns {
        let me: Columns = glib::Object::new();
        me.imp().left.set(left);
        me.imp().beside.set(usize::MAX);
        me
    }

    /// Only the first `beside` children are in the columns; the others lie under both.
    pub fn below(self, beside: usize) -> Columns {
        self.imp().beside.set(beside);
        self
    }

    pub fn clear(&self) {
        while let Some(c) = self.first_child() {
            c.unparent();
        }
    }

    pub fn append(&self, child: &impl IsA<gtk::Widget>) {
        child.as_ref().set_parent(self);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn two_columns_only_with_room_for_both() {
        assert_eq!((halves(360), halves(815)), (None, None));
        assert_eq!((halves(816), halves(1400)), (Some(400), Some(692)));
    }
}
