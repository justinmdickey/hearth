//! The text of a diff. The ground of a line that came or went reaches from edge to edge, however
//! the line wraps: a paragraph's own background in a text view ends where the widest line known
//! at that moment did.

use std::cell::Cell;

use gtk::prelude::*;
use gtk::subclass::prelude::*;
use gtk::{gdk, glib, graphene};

/// The tags of the lines that came and went.
pub const ADD: &str = "add";
pub const DEL: &str = "del";

mod imp {
    use super::*;

    #[derive(Default)]
    pub struct DiffView {
        pub grounds: Cell<Option<(gdk::RGBA, gdk::RGBA)>>,
    }

    #[glib::object_subclass]
    impl ObjectSubclass for DiffView {
        const NAME: &'static str = "HearthDiff";
        type Type = super::DiffView;
        type ParentType = gtk::TextView;
    }

    impl ObjectImpl for DiffView {}
    impl WidgetImpl for DiffView {}

    impl TextViewImpl for DiffView {
        fn snapshot_layer(&self, layer: gtk::TextViewLayer, snapshot: gtk::Snapshot) {
            let (gtk::TextViewLayer::BelowText, Some((add, del))) = (layer, self.grounds.get()) else { return };
            let me = self.obj();
            let (buffer, seen) = (me.buffer(), me.visible_rect());
            let tags = buffer.tag_table();
            let (Some(added), Some(gone)) = (tags.lookup(ADD), tags.lookup(DEL)) else { return };
            let mut line = me.line_at_y(seen.y()).0;
            loop {
                let (y, height) = me.line_yrange(&line);
                if y > seen.y() + seen.height() {
                    break;
                }
                let ground = if line.has_tag(&added) { Some(add) } else { line.has_tag(&gone).then_some(del) };
                if let Some(c) = ground {
                    snapshot.append_color(&c, &graphene::Rect::new(seen.x() as f32, y as f32, me.width() as f32, height as f32));
                }
                if !line.forward_line() {
                    break;
                }
            }
        }
    }
}

glib::wrapper! {
    pub struct DiffView(ObjectSubclass<imp::DiffView>) @extends gtk::TextView, gtk::Widget, @implements gtk::Accessible, gtk::Buildable, gtk::ConstraintTarget, gtk::Scrollable, gtk::AccessibleText;
}

impl DiffView {
    pub fn new() -> DiffView {
        glib::Object::builder()
            .property("editable", false)
            .property("cursor-visible", false)
            .property("wrap-mode", gtk::WrapMode::WordChar)
            .property("indent", -32)
            .property("left-margin", 12)
            .property("right-margin", 12)
            .property("top-margin", 8)
            .property("bottom-margin", 8)
            .build()
    }

    /// The colors under the lines that came and went.
    pub fn set_grounds(&self, add: gdk::RGBA, del: gdk::RGBA) {
        self.imp().grounds.set(Some((add, del)));
        self.queue_draw();
    }
}
