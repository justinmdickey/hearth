//! In every picture a walk takes: of tabs, chips and options beside each other, the chosen one is
//! not drawn as the others are. Read from the picture itself, because what a rule says and what
//! wins are two things. And the names in a group are larger than its notes.

use gtk::gdk;

use super::*;

/// How far apart two grounds have to be, in one of the colors (0-255).
const APART: i32 = 10;

/// The color of its ground: near its left edge, past the round corner, halfway down. `None` when
/// something else is there: it is scrolled away or covered.
fn ground(window: &gtk::Widget, w: &gtk::Widget, picture: &[u8], row: usize) -> Option<[i32; 3]> {
    let b = w.compute_bounds(window)?;
    let at = gtk::graphene::Point::new(b.x() + 7.0, b.y() + b.height() / 2.0);
    // Right at the edge of what is scrolled in, half of the color is what is behind it.
    for dy in [-3.0, 0.0, 3.0] {
        let hit = window.pick(at.x() as f64, at.y() as f64 + dy, gtk::PickFlags::INSENSITIVE | gtk::PickFlags::NON_TARGETABLE)?;
        if hit != *w && !hit.is_ancestor(w) {
            return None;
        }
    }
    let i = at.y() as usize * row + at.x() as usize * 4;
    let px = picture.get(i..i + 3)?;
    Some([px[0] as i32, px[1] as i32, px[2] as i32])
}

/// In a group the names are larger than the notes under them. A container with a class of its own
/// (a clamp is "small" in a window under 1600) can shrink a page's text without a trace.
fn sizes(window: &gtk::Widget) {
    let size = |l: &gtk::Label| l.pango_context().font_description().map_or(0, |f| f.size());
    for group in rich::all::<gtk::Box>(window).into_iter().filter(|b| b.is_mapped() && b.has_css_class("group")) {
        let labels: Vec<_> = rich::all::<gtk::Label>(group.upcast_ref()).into_iter().filter(|l| l.is_mapped()).collect();
        let Some(note) = labels.iter().find(|l| l.has_css_class("small")) else { continue };
        let names = labels.iter().filter(|l| l.css_classes().is_empty() && l.parent() == note.parent());
        for name in names {
            if size(name) <= size(note) {
                fail(&format!("\u{201c}{}\u{201d} is written as small as the note \u{201c}{}\u{201d}", name.text(), note.text()));
            }
        }
    }
}

/// What is drawn alike and should not be.
pub fn check(window: &gtk::Widget, picture: &gdk::Texture) -> Option<String> {
    sizes(window);
    // Only read out when there is something to look at.
    let chosen = rich::all::<gtk::Widget>(window).into_iter().filter(|w| w.is_mapped() && w.has_css_class("on"));
    let mut read = None;
    for on in chosen {
        let kind = ["chip", "option", "tab"].into_iter().find(|k| on.has_css_class(k));
        let (Some(kind), Some(parent)) = (kind, on.parent()) else { continue };
        let others = std::iter::successors(parent.first_child(), |w| w.next_sibling()).filter(|w| w.is_mapped() && w.has_css_class(kind) && !w.has_css_class("on"));
        for other in others.take(3) {
            let row = picture.width() as usize * 4;
            let bytes = read.get_or_insert_with(|| {
                let mut all = vec![0u8; row * picture.height() as usize];
                picture.download(&mut all, row);
                all
            });
            let (Some(a), Some(b)) = (ground(window, &on, bytes, row), ground(window, &other, bytes, row)) else { continue };
            if (0..3).all(|i| (a[i] - b[i]).abs() < APART) {
                let name = |w: &gtk::Widget| rich::all::<gtk::Label>(w).first().map(|l| l.text().to_string()).unwrap_or_default();
                return Some(format!("the chosen {kind} \u{201c}{}\u{201d} is drawn like \u{201c}{}\u{201d}: {a:?} and {b:?}", name(&on), name(&other)));
            }
        }
    }
    None
}
