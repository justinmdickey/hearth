//! One column: the message box, the person's bubbles and every kind of block have the same left
//! and right edge, and nothing in a reply is wider.

use super::*;

fn span(w: &gtk::Widget, root: &gtk::Widget) -> Option<(f32, f32)> {
    w.compute_bounds(root).filter(|b| b.width() > 0.0).map(|b| (b.x(), b.x() + b.width()))
}

fn say(w: &gtk::Widget) -> String {
    format!("{} {:?}", w.type_().name(), w.css_classes().iter().map(|c| c.as_str()).collect::<Vec<_>>().join("."))
}

/// Running text ends where its lines end; the copy sign is small.
fn may_end_early(w: &gtk::Widget) -> bool {
    let text = find(w, &|w| w.is::<gtk::Label>()).is_some() && find(w, &|w| w.is::<gtk::Button>() || w.has_css_class("plate") || w.has_css_class("edge") || w.has_css_class("code") || w.is::<gtk::Grid>()).is_none();
    text || w.has_css_class("copy-line") || w.is::<gtk::Button>()
}

/// Whatever is in `w`, unless it scrolls inside itself, ends inside the column; the last thing
/// in each row of a grid ends with the grid.
fn inside(w: &gtk::Widget, root: &gtk::Widget, edge: (f32, f32), wrong: &mut Vec<String>) {
    if w.is::<gtk::ScrolledWindow>() || w.is::<gtk::Popover>() || !w.is_mapped() {
        return;
    }
    if let Some((l, r)) = span(w, root) {
        if l < edge.0 - 1.5 || r > edge.1 + 1.5 {
            wrong.push(format!("{} goes from {l:.0} to {r:.0}", say(w)));
            return;
        }
    }
    let kids: Vec<gtk::Widget> = std::iter::successors(w.first_child(), |c| c.next_sibling()).collect();
    if w.type_().name() == "HearthColumns" {
        let end = span(w, root).map_or(0.0, |s| s.1);
        let y = |k: &gtk::Widget| k.compute_bounds(root).map_or(0.0, |b| b.y());
        for (i, k) in kids.iter().enumerate() {
            let last = kids.get(i + 1).is_none_or(|n| y(n) > y(k) + 1.0);
            let ends = span(k, root).map_or(0.0, |s| s.1);
            if last && (ends - end).abs() > 1.5 {
                wrong.push(format!("a row of a grid ends at {ends:.0}, the grid at {end:.0}"));
            }
        }
    }
    kids.iter().for_each(|k| inside(k, root, edge, wrong));
}

/// Measures the open chat; `names` are its replies.
pub(super) async fn one_column(app: &App, at: &str, names: &[&str]) {
    frames(app, 4).await;
    let root: &gtk::Widget = app.window.upcast_ref();
    let composer = find(root, &|w| w.has_css_class("composer")).unwrap_or_else(|| fail("no message box"));
    let edge = span(&composer, root).unwrap_or_else(|| fail("the message box has no width"));
    let mut wrong = Vec::new();
    for (i, answer) in app.shell.pane.answers().iter().enumerate() {
        let name = names.get(i).copied().unwrap_or("a reply");
        for c in std::iter::successors(answer.first_child(), |c| c.next_sibling()).filter(|c| c.is_visible()) {
            let Some(inner) = c.first_child() else { continue };
            let Some((l, r)) = span(&inner, root) else { continue };
            if (l - edge.0).abs() > 1.5 || r > edge.1 + 1.5 || (r < edge.1 - 1.5 && !may_end_early(&inner)) {
                wrong.push(format!("{name}: {} goes from {l:.0} to {r:.0}", say(&inner)));
            }
            let mut more = Vec::new();
            inside(&inner, root, edge, &mut more);
            wrong.extend(more.into_iter().map(|m| format!("{name}: {m}")));
        }
    }
    for b in super::rich::all::<gtk::Label>(root).iter().filter(|l| l.has_css_class("bubble")) {
        let (l, r) = span(b.upcast_ref(), root).unwrap_or(edge);
        if (r - edge.1).abs() > 1.5 || l < edge.0 {
            wrong.push(format!("the bubble \"{}\" goes from {l:.0} to {r:.0}", b.text()));
        }
    }
    let (page, width) = (app.shell.pane.page().width() as f32, edge.1 - edge.0);
    println!("column: {at}: {:.0} to {:.0}, {width:.0} wide on a page of {page:.0}", edge.0, edge.1);
    if !wrong.is_empty() {
        wrong.dedup();
        fail(&format!("{at}: the column goes from {:.0} to {:.0}, but\n  {}", edge.0, edge.1, wrong.join("\n  ")));
    }
    println!("check ok: {at}: one column, one left and one right edge");
}
