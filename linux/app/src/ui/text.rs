//! Words that can be selected with the mouse and copied, without the ways of a text field: no
//! caret, no stop for the Tab key (unless there is a link), one selection at a time, and it ends
//! with a press anywhere else or Escape.

use gtk::prelude::*;
use gtk::{gdk, glib};

/// Makes a label selectable. Call it again after its markup changed.
pub fn calm(label: &gtk::Label) {
    if !label.is_selectable() {
        label.set_selectable(true);
    }
    // Only a link is something to reach by keyboard. A label that takes the keyboard also takes
    // it from the message box, and moves the page to show itself.
    label.set_focusable(has_link(label));
}

fn has_link(label: &gtk::Label) -> bool {
    label.uses_markup() && label.label().contains("<a ")
}

fn each(w: &gtk::Widget, f: &mut impl FnMut(&gtk::Widget)) {
    f(w);
    let mut child = w.first_child();
    while let Some(c) = child {
        child = c.next_sibling();
        each(&c, f);
    }
}

/// The words selected on a page, if any.
pub fn selected(root: &impl IsA<gtk::Widget>) -> Option<String> {
    let mut found = None;
    each(root.upcast_ref(), &mut |w| {
        if let Some((l, (a, b))) = w.downcast_ref::<gtk::Label>().and_then(|l| Some((l, l.selection_bounds()?))) {
            found = Some(l.text().chars().skip(a.max(0) as usize).take((b - a).max(0) as usize).collect());
        }
    });
    found
}

/// Ends every selection of a page but the one in `keep`. True when there was one.
pub fn end_selections(root: &impl IsA<gtk::Widget>, keep: Option<&gtk::Widget>) -> bool {
    let mut ended = false;
    each(root.upcast_ref(), &mut |w| {
        if Some(w) == keep {
            return;
        }
        if let Some(l) = w.downcast_ref::<gtk::Label>() {
            if l.selection_bounds().is_some() {
                l.select_region(0, 0);
                ended = true;
            }
        } else if let Some(t) = w.downcast_ref::<gtk::TextView>().filter(|t| !t.is_editable()) {
            let b = t.buffer();
            if b.has_selection() {
                b.place_cursor(&b.start_iter());
                ended = true;
            }
        }
    });
    ended
}

/// The mouse went down on `on`: what was selected elsewhere is let go. Returns the words it went
/// down on, when they can be selected.
pub fn pressed(root: &impl IsA<gtk::Widget>, on: Option<&gtk::Widget>) -> Option<gtk::Label> {
    let label = on.and_then(|w| w.downcast_ref::<gtk::Label>()).filter(|l| l.is_selectable()).cloned();
    end_selections(root, label.as_ref().map(|l| l.upcast_ref()));
    label
}

/// True when a press on `on` is a press on the page itself, not on something that takes the keyboard.
fn on_page(on: &gtk::Widget, page: &gtk::Widget) -> bool {
    let mut at = Some(on.clone());
    while let Some(w) = at {
        if w == *page {
            return true;
        }
        if w.is_focusable() && !w.is::<gtk::Label>() {
            return false;
        }
        at = w.parent();
    }
    false
}

/// Watches the presses of a window. After one on the words or the empty parts of `page`,
/// `typing` puts the keyboard back where typing goes.
pub fn watch(window: &impl IsA<gtk::Window>, page: &impl IsA<gtk::Widget>, typing: impl Fn() + 'static) {
    if let Some(all) = gtk::Settings::default() {
        // Else reaching a label by keyboard selects all of it.
        all.set_gtk_label_select_on_focus(false);
    }
    let presses = gtk::EventControllerLegacy::new();
    presses.set_propagation_phase(gtk::PropagationPhase::Capture);
    let (page, typing) = (page.clone().upcast::<gtk::Widget>().downgrade(), std::rc::Rc::new(typing));
    let held: std::cell::RefCell<Option<gtk::Label>> = Default::default();
    let back = std::cell::Cell::new(false);
    presses.connect_event(move |me, event| {
        let Some(window) = me.widget().and_downcast::<gtk::Window>() else { return glib::Propagation::Proceed };
        // A menu over the page is a surface of its own: Copy in it needs the selection.
        if event.surface() != window.surface() {
            return glib::Propagation::Proceed;
        }
        match event.event_type() {
            gdk::EventType::ButtonPress | gdk::EventType::TouchBegin => {
                let Some((x, y)) = event.position() else { return glib::Propagation::Proceed };
                let (dx, dy) = window.surface_transform();
                let on = window.pick(x - dx, y - dy, gtk::PickFlags::DEFAULT);
                let label = pressed(&window, on.as_ref());
                // A link's label would take the keyboard and move the page: not for the mouse.
                if let Some(l) = &label {
                    l.set_focusable(false);
                }
                held.replace(label);
                back.set(on.zip(page.upgrade()).is_some_and(|(on, page)| on_page(&on, &page)));
            }
            gdk::EventType::ButtonRelease | gdk::EventType::TouchEnd | gdk::EventType::TouchCancel => {
                if let Some(l) = held.take() {
                    calm(&l);
                }
                let menu = event.downcast_ref::<gdk::ButtonEvent>().is_some_and(|b| b.button() == gdk::BUTTON_SECONDARY);
                if back.take() && !menu {
                    let typing = typing.clone();
                    glib::idle_add_local_once(move || typing());
                }
            }
            _ => {}
        }
        glib::Propagation::Proceed
    });
    window.upcast_ref::<gtk::Window>().add_controller(presses);
}

/// Ctrl C and Escape for words selected on the page. True when the key was for them.
pub fn key(window: &impl IsA<gtk::Window>, key: gdk::Key, mods: gdk::ModifierType) -> bool {
    let window = window.upcast_ref::<gtk::Window>();
    let focus = gtk::prelude::RootExt::focus(window);
    // An open menu takes its own keys.
    if focus.as_ref().is_some_and(|f| f.ancestor(gtk::Popover::static_type()).is_some()) {
        return false;
    }
    let ctrl = mods.contains(gdk::ModifierType::CONTROL_MASK);
    match key {
        gdk::Key::Escape => end_selections(window, None),
        gdk::Key::c | gdk::Key::C | gdk::Key::Insert if ctrl => {
            // What is selected in a field is what its person means.
            let in_field = focus.is_some_and(|f| match f.downcast_ref::<gtk::TextView>() {
                Some(t) => t.buffer().has_selection(),
                None => f.downcast_ref::<gtk::Text>().is_some_and(|t| t.selection_bounds().is_some()),
            });
            let words = if in_field { None } else { selected(window) };
            if let Some(words) = &words {
                window.clipboard().set_text(words);
            }
            words.is_some()
        }
        _ => false,
    }
}
