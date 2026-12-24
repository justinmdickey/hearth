//! The panel at the right of the chat: the steps of a turn, a page or a diagram opened large, a
//! file, later an app. It has one tab for each; with a single one there is only its title. What a
//! tab shows is any widget, and whoever opens it hears when it closes.

use std::cell::{Cell, RefCell};
use std::rc::{Rc, Weak};

use adw::prelude::*;
use gtk::{accessible, gdk, glib};
use hearth_core::panel::{self as rules, MOST};

use super::{icons, App};

/// What to open.
pub struct NewTab {
    /// The same key is the same tab.
    pub key: String,
    pub title: String,
    pub child: gtk::Widget,
    /// The tab is gone: the child has no parent any more.
    pub closed: Box<dyn Fn()>,
}

struct Tab {
    key: String,
    title: String,
    child: gtk::Widget,
    closed: Box<dyn Fn()>,
    /// When it was looked at last, as a count.
    seen: u64,
    pill: gtk::Box,
}

pub struct Panel {
    pub root: gtk::Box,
    title: gtk::Label,
    /// What pulls the panel wider.
    pub grip: gtk::Box,
    strip: gtk::ScrolledWindow,
    pills: gtk::Box,
    stack: gtk::Stack,
    tabs: RefCell<Vec<Tab>>,
    now: RefCell<String>,
    count: Cell<u64>,
    /// Open or not, said when that or the tab that is shown changes.
    changed: super::Callback<bool>,
    pulled: super::Callback<(f64, bool)>,
    /// Who had the keyboard before the panel took it.
    back: glib::WeakRef<gtk::Widget>,
}

thread_local! {
    static PANEL: RefCell<Weak<Panel>> = const { RefCell::new(Weak::new()) };
}

/// The panel of the window, once there is one.
pub fn get() -> Option<Rc<Panel>> {
    PANEL.with(|p| p.borrow().upgrade())
}

impl Panel {
    pub fn new() -> Rc<Panel> {
        let title = gtk::Label::builder().ellipsize(gtk::pango::EllipsizeMode::End).single_line_mode(true).build();
        title.add_css_class("chat-title");
        let close = icons::button("close", "Close (Esc)");
        let bar = adw::HeaderBar::builder().title_widget(&title).build();
        bar.pack_start(&close);
        let pills = gtk::Box::builder().spacing(4).accessible_role(gtk::AccessibleRole::TabList).margin_start(12).margin_end(12).margin_bottom(8).build();
        let strip = gtk::ScrolledWindow::builder().vscrollbar_policy(gtk::PolicyType::Never).hscrollbar_policy(gtk::PolicyType::External).child(&pills).visible(false).build();
        let stack = gtk::Stack::builder().vexpand(true).hexpand(true).hhomogeneous(false).vhomogeneous(false).build();
        let page = adw::ToolbarView::builder().hexpand(true).build();
        page.add_top_bar(&bar);
        page.add_top_bar(&strip);
        page.set_content(Some(&stack));
        let grip = gtk::Box::builder().width_request(6).focusable(true).accessible_role(gtk::AccessibleRole::Separator).build();
        grip.add_css_class("panel-grip");
        grip.set_cursor_from_name(Some("col-resize"));
        grip.update_property(&[accessible::Property::Label("Width of the panel")]);
        let root = gtk::Box::builder().build();
        root.add_css_class("work-side");
        root.append(&grip);
        root.append(&page);
        let panel = Rc::new(Panel { root, title, grip, strip, pills, stack, tabs: RefCell::default(), now: RefCell::default(), count: Cell::new(0), changed: RefCell::new(None), pulled: RefCell::new(None), back: glib::WeakRef::new() });
        PANEL.with(|p| p.replace(Rc::downgrade(&panel)));
        let me = Rc::downgrade(&panel);
        close.connect_clicked(move |_| me.upgrade().iter().for_each(|p| p.close_all()));
        panel.pulls();
        panel
    }

    /// The grip: pulled with the pointer, or with the arrow keys.
    fn pulls(self: &Rc<Self>) {
        let drag = gtk::GestureDrag::new();
        let me = Rc::downgrade(self);
        // The grip moves with the panel: each offset is from where it now is.
        drag.connect_drag_update(move |_, x, _| {
            if let Some(p) = me.upgrade() {
                p.pull(f64::from(p.root.width()) - x, false);
            }
        });
        let me = Rc::downgrade(self);
        drag.connect_drag_end(move |_, _, _| me.upgrade().iter().for_each(|p| p.pull(f64::from(p.root.width()), true)));
        self.grip.add_controller(drag);
        let keys = gtk::EventControllerKey::new();
        let me = Rc::downgrade(self);
        keys.connect_key_pressed(move |_, key, _, _| {
            let by = match key {
                gdk::Key::Left => 24.0,
                gdk::Key::Right => -24.0,
                _ => return glib::Propagation::Proceed,
            };
            if let Some(p) = me.upgrade() {
                p.pull(f64::from(p.root.width()) + by, true);
            }
            glib::Propagation::Stop
        });
        self.grip.add_controller(keys);
    }

    /// Asks for a width, as the grip does; `done` when that is the last word.
    pub fn pull(&self, width: f64, done: bool) {
        if let Some(f) = &*self.pulled.borrow() {
            f((width.clamp(rules::WIDTH.0, rules::WIDTH.1), done));
        }
    }

    pub fn connect_changed(&self, f: impl Fn(bool) + 'static) {
        self.changed.replace(Some(Box::new(f)));
    }

    pub fn connect_pulled(&self, f: impl Fn((f64, bool)) + 'static) {
        self.pulled.replace(Some(Box::new(f)));
    }

    fn tell(&self, open: bool) {
        if let Some(f) = &*self.changed.borrow() {
            f(open);
        }
    }

    pub fn is_open(&self) -> bool {
        !self.tabs.borrow().is_empty()
    }

    /// The key of the tab that is shown.
    pub fn shown(&self) -> Option<String> {
        self.is_open().then(|| self.now.borrow().clone())
    }

    pub fn has(&self, key: &str) -> bool {
        self.tabs.borrow().iter().any(|t| t.key == key)
    }

    /// The titles of the tabs, in order (dev walk).
    pub fn titles(&self) -> Vec<String> {
        self.tabs.borrow().iter().map(|t| t.title.clone()).collect()
    }

    pub fn has_focus(&self) -> bool {
        self.root.root().and_then(|r| r.focus()).is_some_and(|f| f.is_ancestor(&self.root))
    }

    /// Shows a tab, new or known, and gives it the keyboard.
    pub fn open(self: &Rc<Self>, tab: NewTab) {
        if let Some(f) = self.root.root().and_then(|r| r.focus()).filter(|f| !f.is_ancestor(&self.root)) {
            self.back.set(Some(&f));
        }
        if self.has(&tab.key) {
            return self.show(&tab.key);
        }
        let over = {
            let tabs = self.tabs.borrow();
            let seen: Vec<u64> = tabs.iter().map(|t| t.seen).collect();
            rules::makes_room(&seen).map(|n| tabs[n].key.clone())
        };
        if let Some(key) = over {
            self.remove(&key);
        }
        let pill = self.pill(&tab.key, &tab.title);
        self.pills.append(&pill);
        self.stack.add_child(&tab.child);
        let key = tab.key.clone();
        self.tabs.borrow_mut().push(Tab { key: tab.key, title: tab.title, child: tab.child, closed: tab.closed, seen: 0, pill });
        debug_assert!(self.tabs.borrow().len() <= MOST);
        self.show(&key);
    }

    pub fn show(self: &Rc<Self>, key: &str) {
        let Some(child) = self.tabs.borrow().iter().find(|t| t.key == key).map(|t| t.child.clone()) else { return };
        self.count.set(self.count.get() + 1);
        self.now.replace(key.to_owned());
        self.stack.set_visible_child(&child);
        self.draw();
        // First the place for it, then the keyboard.
        self.tell(true);
        if child.is_focusable() {
            child.grab_focus();
        } else {
            child.child_focus(gtk::DirectionType::TabForward);
        }
    }

    fn draw(&self) {
        let now = self.now.borrow().clone();
        let mut tabs = self.tabs.borrow_mut();
        let several = tabs.len() > 1;
        self.strip.set_visible(several);
        for t in tabs.iter_mut() {
            let on = t.key == now;
            if on {
                t.seen = self.count.get();
                self.title.set_label(if several { "" } else { &t.title });
                t.pill.add_css_class("on");
                in_sight(&self.strip, &t.pill);
            } else {
                t.pill.remove_css_class("on");
            }
            if let Some(b) = t.pill.first_child() {
                b.update_state(&[accessible::State::Selected(Some(on))]);
            }
        }
    }

    fn pill(self: &Rc<Self>, key: &str, title: &str) -> gtk::Box {
        let name = gtk::Label::builder().label(title).ellipsize(gtk::pango::EllipsizeMode::End).width_chars((title.chars().count() as i32).min(8)).max_width_chars(18).single_line_mode(true).build();
        let b = gtk::Button::builder().child(&name).tooltip_text(title).accessible_role(gtk::AccessibleRole::Tab).build();
        b.update_property(&[accessible::Property::Label(title)]);
        let x = gtk::Button::builder().child(&icons::image("close")).tooltip_text("Close (Ctrl+W)").valign(gtk::Align::Center).build();
        x.update_property(&[accessible::Property::Label(&format!("Close {title}"))]);
        x.add_css_class("tab-close");
        let pill = gtk::Box::builder().build();
        pill.add_css_class("tab");
        pill.append(&b);
        pill.append(&x);
        let (me, k) = (Rc::downgrade(self), key.to_owned());
        b.connect_clicked(move |_| me.upgrade().iter().for_each(|p| p.show(&k)));
        let (me, k) = (Rc::downgrade(self), key.to_owned());
        x.connect_clicked(move |_| me.upgrade().iter().for_each(|p| p.close(&k)));
        let middle = gtk::GestureClick::builder().button(gdk::BUTTON_MIDDLE).build();
        let (me, k) = (Rc::downgrade(self), key.to_owned());
        middle.connect_released(move |_, _, _, _| me.upgrade().iter().for_each(|p| p.close(&k)));
        pill.add_controller(middle);
        pill
    }

    fn remove(&self, key: &str) -> Option<usize> {
        let at = self.tabs.borrow().iter().position(|t| t.key == key)?;
        // Out of the list first: whoever hears of it may look at the panel.
        let t = self.tabs.borrow_mut().remove(at);
        self.pills.remove(&t.pill);
        self.stack.remove(&t.child);
        (t.closed)();
        Some(at)
    }

    pub fn close(self: &Rc<Self>, key: &str) {
        let shown = *self.now.borrow() == key;
        let keyboard = self.has_focus();
        let last = self.tabs.borrow().len() == 1;
        if last {
            self.leave(keyboard);
        }
        let Some(at) = self.remove(key) else { return };
        let next = self.tabs.borrow().get(at).or(self.tabs.borrow().last()).map(|t| t.key.clone());
        match next {
            Some(next) if shown => self.show(&next),
            Some(_) => self.draw(),
            None => self.tell(false),
        }
    }

    /// Closes the tab that is shown.
    pub fn close_shown(self: &Rc<Self>) {
        if let Some(key) = self.shown() {
            self.close(&key);
        }
    }

    pub fn close_all(self: &Rc<Self>) {
        if !self.is_open() {
            return;
        }
        self.leave(self.has_focus());
        let keys: Vec<String> = self.tabs.borrow().iter().map(|t| t.key.clone()).collect();
        for k in keys {
            self.remove(&k);
        }
        self.tell(false);
    }

    /// The keyboard goes back to where it was.
    fn leave(&self, had: bool) {
        if let Some(w) = self.back.upgrade().filter(|w| had && w.is_mapped()) {
            w.grab_focus();
        }
        self.back.set(None);
    }
}

/// Moves the row of tabs, once it is laid out, until this one is in sight.
fn in_sight(strip: &gtk::ScrolledWindow, pill: &gtk::Box) {
    let (frames, a) = (Cell::new(0), strip.hadjustment());
    pill.add_tick_callback(move |pill, _| {
        frames.set(frames.get() + 1);
        if frames.get() < 3 {
            return glib::ControlFlow::Continue;
        }
        if let Some(b) = pill.parent().and_then(|p| pill.compute_bounds(&p)) {
            // With the space on both sides of the row.
            a.clamp_page(f64::from(b.x()), f64::from(b.x() + b.width()) + 24.0);
        }
        glib::ControlFlow::Break
    });
}

/// Puts the panel into its place at the right of the chat.
pub fn wire(app: &Rc<App>) {
    let panel = Panel::new();
    let shell = &app.shell;
    shell.side_stack.add_named(&panel.root, Some("panel"));
    shell.panel_width.set(rules::width(super::current_settings().panel));
    let weak = Rc::downgrade(app);
    panel.connect_changed(move |open| {
        let Some(app) = weak.upgrade() else { return };
        if app.shell.panel_open.replace(open) != open {
            // What is being read keeps its place while the chat gets another width.
            app.shell.pane.hold_place();
            app.shell.draw_side();
        }
        app.shell.pane.mark_work();
    });
    let weak = Rc::downgrade(app);
    panel.connect_pulled(move |(width, done)| {
        let Some(app) = weak.upgrade() else { return };
        app.shell.pane.hold_place();
        app.shell.panel_width.set(width);
        app.shell.draw_side();
        if done {
            app.change_settings(|s| s.panel = width as u32);
        }
    });
    // Over the chat, a press beside it closes it; the split view does that by itself. The split
    // view holds the panel.
    let shell = Rc::downgrade(app);
    shell_closes(&app.shell.chat_split, panel, move || shell.upgrade().is_some_and(|a| a.shell.panel_open.get()));
}

fn shell_closes(split: &adw::OverlaySplitView, panel: Rc<Panel>, open: impl Fn() -> bool + 'static) {
    split.connect_show_sidebar_notify(move |s| {
        if !s.shows_sidebar() && open() {
            panel.close_all();
        }
    });
}
