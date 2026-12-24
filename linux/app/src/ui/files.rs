//! Files: the page with everything Hearth made in this profile, and one of them opened. What is
//! listed, in which order and words, is decided in `hearth_core::files`.

use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use std::rc::{Rc, Weak};

use adw::prelude::*;
use gtk::{gdk, glib, pango};
use hearth_core::api::Api;
use hearth_core::files::{self, Files, Item, Kind, Look, Sort};
use hearth_core::link::LinkState;

use super::group;
use super::icons;
use super::projects::{clear, label, pill};
use super::scale::scaled;
use super::{picture, App, View};
use crate::rt;

/// Rows drawn at first, and with each "Show more".
const STEP: usize = 200;
const TILE: i32 = 40;
/// Small pictures kept while the app runs.
const THUMBS_KEPT: usize = 300;

pub fn offset_at(ms: i64) -> i64 {
    glib::DateTime::from_unix_local(ms / 1000).map(|t| t.utc_offset().as_seconds()).unwrap_or(0)
}

fn column(spacing: i32) -> gtk::Box {
    gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(spacing).build()
}

/// A small quiet icon in a row, with what it means.
fn sign(name: &str, means: &str) -> gtk::Image {
    let i = icons::image(name);
    i.add_css_class("chat-kind");
    i.set_tooltip_text(Some(means));
    i
}

fn one_line(text: &str, classes: &[&str]) -> gtk::Label {
    let l = gtk::Label::builder().label(text).xalign(0.0).ellipsize(pango::EllipsizeMode::End).single_line_mode(true).build();
    classes.iter().for_each(|c| l.add_css_class(c));
    l
}

/// The letters of its type, on a small ground. A picture of it takes their place when there is one.
fn tile(item: &Item) -> gtk::Box {
    let b = gtk::Box::builder().width_request(TILE).height_request(TILE).hexpand(false).valign(gtk::Align::Center).overflow(gtk::Overflow::Hidden).build();
    b.add_css_class("tile");
    b.append(&gtk::Label::builder().label(item.tile()).hexpand(true).build());
    b
}

/// What a row of the menu does to its item.
type Does = Box<dyn Fn(&Rc<App>, &Item)>;

pub struct FilesPage {
    pub root: adw::ToolbarView,
    pub menu_button: gtk::Button,
    back: gtk::Button,
    title: gtk::Label,
    /// Pin, Rename and the rest, for the item that is open.
    more: gtk::MenuButton,
    pub search: gtk::SearchEntry,
    chips: Vec<(gtk::Button, files::Only)>,
    sort: gtk::MenuButton,
    sort_name: gtk::Label,
    offline: gtk::Label,
    /// The list, or the one that is open.
    stack: gtk::Stack,
    group: gtk::Box,
    list: gtk::ListBox,
    show_more: gtk::Button,
    quiet: gtk::Label,
    retry: gtk::Button,
    ring: gtk::Spinner,
    one: gtk::Box,
    bar: gtk::Box,
    bar_text: gtk::Label,
    undo: gtk::Button,
    rows: RefCell<Vec<Item>>,
    /// What the rows were drawn from: how many of them, and whether the server was there.
    drawn: Cell<Option<(usize, bool)>>,
    limit: Cell<usize>,
    open: RefCell<Option<Open>>,
    /// Counts what was opened: an answer for one that is closed is dropped.
    serial: Cell<u64>,
    app: RefCell<Weak<App>>,
}

/// The item that is open, and what is in it once that is here.
struct Open {
    item: Item,
    bytes: Option<Rc<Vec<u8>>>,
}

thread_local! {
    /// By path and time of change. `None`: the server makes no small picture of it.
    static THUMBS: RefCell<HashMap<(String, i64), Option<gdk::Texture>>> = RefCell::default();
}

impl FilesPage {
    pub fn new() -> Rc<FilesPage> {
        let menu_button = icons::button("menu", "Chats");
        menu_button.set_visible(false);
        let back = icons::button("back", "All files");
        let title = gtk::Label::builder().ellipsize(pango::EllipsizeMode::Middle).single_line_mode(true).build();
        title.add_css_class("chat-title");
        let more = icons::menu_button("more", "More");
        let header = adw::HeaderBar::builder().title_widget(&title).build();
        header.pack_start(&menu_button);
        header.pack_start(&back);
        header.pack_end(&more);

        let search = gtk::SearchEntry::builder().placeholder_text("Search files").hexpand(true).width_chars(12).build();
        search.add_css_class("field");
        icons::search(&search);
        let sort_name = gtk::Label::new(None);
        let sort_line = gtk::Box::builder().spacing(6).build();
        sort_line.append(&icons::image("sort"));
        sort_line.append(&sort_name);
        let sort = gtk::MenuButton::builder().child(&sort_line).tooltip_text("Sort").valign(gtk::Align::Center).build();
        sort.add_css_class("sort");
        let chips: Vec<_> = [("All", None), ("Pages", Some(Kind::Page)), ("Files", Some(Kind::File))]
            .into_iter()
            .map(|(name, only)| {
                let b = gtk::Button::with_label(name);
                b.add_css_class("chip");
                (b, only)
            })
            .collect();
        let tabs = gtk::Box::builder().spacing(4).hexpand(true).build();
        tabs.add_css_class("tabs");
        chips.iter().for_each(|(b, _)| tabs.append(b));
        let under = gtk::Box::builder().spacing(8).build();
        under.append(&tabs);
        under.append(&sort);
        let offline = label("Offline", &["small", "error-text"]);

        let list = group::rows();
        let group = column(0);
        group.add_css_class("group");
        group.set_overflow(gtk::Overflow::Hidden);
        group.append(&list);
        let show_more = pill("Show more", false);
        show_more.set_halign(gtk::Align::Center);
        let inside = column(12);
        for side in [gtk::Widget::set_margin_top, gtk::Widget::set_margin_start, gtk::Widget::set_margin_end] {
            side(inside.upcast_ref(), 16);
        }
        inside.set_margin_bottom(24);
        inside.append(&search);
        inside.append(&under);
        inside.append(&offline);
        inside.append(&group);
        inside.append(&show_more);
        let scroller = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).vexpand(true).child(&inside).build();
        super::rubber::band(&scroller);

        let quiet = gtk::Label::builder().wrap(true).build();
        quiet.add_css_class("dim");
        let retry = pill("Try again", false);
        retry.set_halign(gtk::Align::Center);
        let ring = gtk::Spinner::builder().spinning(true).halign(gtk::Align::Center).width_request(24).height_request(24).build();
        let middle = column(12);
        middle.set_valign(gtk::Align::Center);
        middle.set_halign(gtk::Align::Center);
        middle.append(&quiet);
        middle.append(&retry);
        middle.append(&ring);
        let over = gtk::Overlay::builder().child(&scroller).vexpand(true).build();
        over.add_overlay(&middle);

        let one = column(0);
        let stack = gtk::Stack::builder().vexpand(true).hhomogeneous(false).vhomogeneous(false).build();
        stack.add_named(&over, Some("list"));
        stack.add_named(&one, Some("one"));

        let bar_text = one_line("", &[]);
        bar_text.set_hexpand(true);
        let undo = gtk::Button::builder().label("Undo").tooltip_text("Ctrl+Z").build();
        undo.add_css_class("stop");
        let bar = gtk::Box::builder().spacing(8).margin_start(16).margin_end(16).margin_top(8).margin_bottom(12).visible(false).build();
        bar.add_css_class("undo-bar");
        bar.append(&bar_text);
        bar.append(&undo);
        let body = column(0);
        body.append(&stack);
        body.append(&bar);
        let root = adw::ToolbarView::new();
        root.add_top_bar(&header);
        root.set_content(Some(&body));
        Rc::new(FilesPage {
            root,
            menu_button,
            back,
            title,
            more,
            search,
            chips,
            sort,
            sort_name,
            offline,
            stack,
            group,
            list,
            show_more,
            quiet,
            retry,
            ring,
            one,
            bar,
            bar_text,
            undo,
            rows: RefCell::default(),
            drawn: Cell::new(None),
            limit: Cell::new(STEP),
            open: RefCell::new(None),
            serial: Cell::new(0),
            app: RefCell::new(Weak::new()),
        })
    }

    pub fn wire(self: &Rc<Self>, app: &Rc<App>) {
        *self.app.borrow_mut() = Rc::downgrade(app);
        let on = |f: fn(&Rc<App>)| {
            let app = Rc::downgrade(app);
            move || {
                if let Some(app) = app.upgrade() {
                    f(&app);
                }
            }
        };
        let show = on(|app| app.shell.root.set_show_sidebar(true));
        self.menu_button.connect_clicked(move |_| show());
        let back = on(|app| {
            app.shell.files.leave_item();
        });
        self.back.connect_clicked(move |_| back());
        let undo = on(|app| {
            app.undo_delete();
        });
        self.undo.connect_clicked(move |_| undo());
        let retry = on(|app| app.request_files());
        self.retry.connect_clicked(move |_| retry());
        let more = on(|app| {
            let page = &app.shell.files;
            page.limit.set(page.limit.get() + STEP);
            app.draw_files();
        });
        self.show_more.connect_clicked(move |_| more());
        let weak = Rc::downgrade(app);
        self.search.connect_search_changed(move |s| {
            if let Some(app) = weak.upgrade() {
                app.shell.files.limit.set(STEP);
                app.with_files(|f| f.query = s.text().to_string());
                app.draw_files();
            }
        });
        // Typing with the keyboard on a row searches.
        self.search.set_key_capture_widget(Some(&self.group));
        for (chip, only) in &self.chips {
            let (weak, only) = (Rc::downgrade(app), *only);
            chip.connect_clicked(move |_| {
                if let Some(app) = weak.upgrade() {
                    app.shell.files.limit.set(STEP);
                    app.with_files(|f| f.only = only);
                    app.draw_files();
                }
            });
        }
        let weak = Rc::downgrade(app);
        self.sort.set_create_popup_func(move |button| {
            let choices = column(2);
            for sort in Sort::ALL {
                let b = menu_row(sort.label(), None);
                let (weak, button) = (weak.clone(), button.downgrade());
                b.connect_clicked(move |_| {
                    if let Some(button) = button.upgrade() {
                        button.popdown();
                    }
                    if let Some(app) = weak.upgrade() {
                        app.sort_files(sort);
                    }
                });
                choices.append(&b);
            }
            button.set_popover(Some(&menu_popover(&choices)));
        });
        let me = Rc::downgrade(self);
        self.list.connect_row_activated(move |_, row| {
            let Some(me) = me.upgrade() else { return };
            let item = me.rows.borrow().get(row.index().max(0) as usize).cloned();
            let app = me.app.borrow().upgrade();
            if let (Some(app), Some(item)) = (app, item) {
                open(&app, &item);
            }
        });
        let me = Rc::downgrade(self);
        self.more.set_create_popup_func(move |button| {
            let Some(me) = me.upgrade() else { return };
            let item = me.open.borrow().as_ref().map(|o| o.item.clone());
            if let Some(item) = item {
                me.menu(button, &item);
            }
        });
    }

    /// The actions on one item, in a list under `button`.
    fn menu(self: &Rc<Self>, button: &gtk::MenuButton, item: &Item) {
        let Some(app) = self.app.borrow().upgrade() else { return };
        let (item, offline) = app.with_files(|f| (f.find(item).cloned().unwrap_or_else(|| item.clone()), f.offline)).unwrap_or((item.clone(), true));
        let menu = column(2);
        let popover = menu_popover(&menu);
        let add = |icon: &str, name: &str, needs_server: bool, does: Does| {
            let b = menu_row(name, Some(icon));
            b.set_sensitive(!(needs_server && offline));
            let (app, item, button) = (Rc::downgrade(&app), item.clone(), button.downgrade());
            b.connect_clicked(move |_| {
                if let Some(button) = button.upgrade() {
                    button.popdown();
                }
                if let Some(app) = app.upgrade() {
                    does(&app, &item);
                }
            });
            menu.append(&b);
        };
        let pinned = item.pinned;
        add("pin", if pinned { "Unpin" } else { "Pin" }, true, Box::new(move |app, item| app.change_item(item, None, Some(!pinned))));
        let rename = menu_row("Rename", Some("edit"));
        rename.set_sensitive(!offline);
        menu.append(&rename);
        add("", outside_words(&item), true, Box::new(|app, item| app.open_outside(item)));
        add("download", "Save as…", true, Box::new(|app, item| app.save_item(item)));
        if item.session.is_some() {
            add("chat", "Show in chat", false, Box::new(|app, item| app.show_item_chat(item)));
        }
        add("trash", "Delete", true, Box::new(|app, item| app.delete_item(item)));

        // The new name is typed where the actions were.
        let name = gtk::Entry::builder().max_length(255).width_chars(26).text(&item.name).build();
        name.add_css_class("field");
        let save = pill("Rename", false);
        save.set_halign(gtk::Align::Start);
        let problem = label("", &["small", "error-text"]);
        problem.set_visible(false);
        let form = column(10);
        form.append(&name);
        form.append(&problem);
        form.append(&save);
        let done = {
            let (app, item, button, name, problem) = (Rc::downgrade(&app), item.clone(), button.downgrade(), name.downgrade(), problem.downgrade());
            move || {
                let (Some(app), Some(button), Some(name), Some(problem)) = (app.upgrade(), button.upgrade(), name.upgrade(), problem.upgrade()) else { return };
                let wanted = name.text().trim().to_owned();
                if let Some(why) = files::name_problem(item.kind, &wanted) {
                    problem.set_label(why);
                    problem.set_visible(true);
                    return;
                }
                button.popdown();
                if wanted != item.name {
                    app.change_item(&item, Some(wanted), None);
                }
            }
        };
        let done2 = done.clone();
        save.connect_clicked(move |_| done());
        name.connect_activate(move |_| done2());
        let (holder, stem) = (menu.clone(), if item.kind == Kind::File { item.name.rfind('.').map(|i| item.name[..i].chars().count() as i32) } else { None });
        rename.connect_clicked(move |_| {
            clear(&holder);
            holder.append(&form);
            name.grab_focus();
            // The end of a file's name stays unless it is meant to go.
            name.select_region(0, stem.filter(|n| *n > 0).unwrap_or(-1));
        });
        button.set_popover(Some(&popover));
    }

    /// The page starts where the search is.
    pub fn focus(&self) {
        if self.open.borrow().is_none() {
            self.search.grab_focus();
        }
    }

    fn row(self: &Rc<Self>, app: &Rc<App>, item: &Item, now: i64) -> gtk::ListBoxRow {
        let line = gtk::Box::builder().spacing(12).build();
        let picture = tile(item);
        self.draw_thumb(app, item, &picture);
        line.append(&picture);
        let words = column(2);
        words.set_hexpand(true);
        words.set_valign(gtk::Align::Center);
        words.append(&one_line(&item.name, &[]));
        let second = gtk::Box::builder().spacing(5).build();
        if item.automation.is_some() {
            second.append(&sign("clock", "Made by an automation"));
        }
        second.append(&one_line(&item.second(now, &offset_at), &["small", "dim"]));
        words.append(&second);
        line.append(&words);
        if item.pinned {
            line.append(&sign("pin", "Pinned"));
        }
        let more = icons::menu_button("more", "More");
        more.set_valign(gtk::Align::Center);
        more.update_property(&[gtk::accessible::Property::Label(&format!("More for {}", item.name))]);
        let (me, of) = (Rc::downgrade(self), item.clone());
        more.set_create_popup_func(move |button| {
            if let Some(me) = me.upgrade() {
                me.menu(button, &of);
            }
        });
        line.append(&more);
        let row = group::row(&line);
        let right = gtk::GestureClick::builder().button(gdk::BUTTON_SECONDARY).build();
        right.connect_pressed(move |_, _, _, _| more.popup());
        row.add_controller(right);
        row
    }

    fn draw_thumb(self: &Rc<Self>, app: &Rc<App>, item: &Item, into: &gtk::Box) {
        if item.look() != Look::Picture {
            return;
        }
        let key = (item.key.clone(), item.at);
        let put = |into: &gtk::Box, texture: &gdk::Texture| {
            clear(into);
            into.append(&gtk::Image::builder().paintable(texture).pixel_size(TILE).build());
        };
        if let Some(kept) = THUMBS.with(|t| t.borrow().get(&key).cloned()) {
            if let Some(texture) = kept {
                put(into, &texture);
            }
            return;
        }
        let Some((api, _, _)) = app.place() else { return };
        let (item, into) = (item.clone(), into.downgrade());
        glib::spawn_future_local(async move {
            let Ok(got) = rt::net(async move { api.item_thumb(&item, 2 * TILE as u32).await }).await else { return };
            let texture = match got {
                Some(bytes) => gtk::gio::spawn_blocking(move || picture::small(&bytes, 2 * TILE)).await.ok().flatten(),
                None => None,
            };
            THUMBS.with(|t| {
                let mut t = t.borrow_mut();
                if t.len() >= THUMBS_KEPT {
                    t.clear();
                }
                t.insert(key, texture.clone());
            });
            if let (Some(texture), Some(into)) = (texture, into.upgrade()) {
                put(&into, &texture);
            }
        });
    }

    fn show(self: &Rc<Self>, app: &Rc<App>, state: &Files) {
        self.draw_bar(state);
        let open = self.open.borrow().is_some();
        self.back.set_visible(open);
        self.more.set_visible(open);
        self.stack.set_visible_child_name(if open { "one" } else { "list" });
        if !open {
            self.title.set_label("Files");
        }
        let found = state.rows();
        for (chip, only) in &self.chips {
            let on = *only == state.only;
            if on {
                chip.add_css_class("on")
            } else {
                chip.remove_css_class("on")
            }
            chip.update_state(&[gtk::accessible::State::Pressed(if on { gtk::AccessibleTristate::True } else { gtk::AccessibleTristate::False })]);
        }
        self.sort_name.set_label(state.sort.label());
        self.offline.set_visible(state.offline && state.loaded);
        let quiet = if found.is_empty() { state.quiet() } else { None };
        self.group.set_visible(!found.is_empty());
        self.quiet.set_visible(quiet.is_some());
        self.quiet.set_label(quiet.unwrap_or(""));
        self.retry.set_visible(quiet.is_some() && state.offline && !state.loaded);
        self.ring.set_visible(!state.loaded && !state.offline);
        let limit = self.limit.get();
        self.show_more.set_visible(found.len() > limit);
        let drawn = Some((found.len().min(limit), state.offline));
        if self.drawn.get() == drawn && *self.rows.borrow() == found {
            return;
        }
        self.drawn.set(drawn);
        // The keyboard stays on the item it is on, else on the row in its place.
        let at = self.list.focus_child().and_downcast::<gtk::ListBoxRow>().map(|r| r.index().max(0) as usize);
        let on = at.and_then(|i| self.rows.borrow().get(i).cloned());
        while let Some(row) = self.list.first_child() {
            self.list.remove(&row);
        }
        let now = super::shell::clock().0;
        for item in found.iter().take(limit) {
            self.list.append(&self.row(app, item, now));
        }
        if let Some(at) = at.filter(|_| !found.is_empty()) {
            let place = on.and_then(|on| found.iter().position(|i| i.is(&on))).unwrap_or(at.min(found.len().min(limit) - 1));
            if let Some(row) = self.list.row_at_index(place as i32) {
                row.grab_focus();
            }
        }
        self.rows.replace(found);
    }

    fn draw_bar(&self, state: &Files) {
        let text = state.held.as_ref().map(|i| format!("Deleted {}", i.name)).or_else(|| state.note.clone());
        self.undo.set_visible(state.held.is_some());
        self.bar.set_visible(text.is_some());
        self.bar_text.set_label(&text.unwrap_or_default());
    }

    /// Back to the list. False when nothing was open.
    pub fn leave_item(self: &Rc<Self>) -> bool {
        let Some(was) = self.open.borrow_mut().take() else { return false };
        self.serial.set(self.serial.get() + 1);
        clear(&self.one);
        if let Some(app) = self.app.borrow().upgrade() {
            app.draw_files();
        }
        let at = self.rows.borrow().iter().position(|i| i.is(&was.item));
        if let Some(row) = at.and_then(|i| self.list.row_at_index(i as i32)) {
            row.grab_focus();
        }
        true
    }

    /// The item that is open.
    pub fn opened(&self) -> Option<Item> {
        self.open.borrow().as_ref().map(|o| o.item.clone())
    }

    /// Dev walk: the names drawn, a row, what the line at the bottom says, and opening one.
    pub fn drawn(&self) -> Vec<String> {
        self.rows.borrow().iter().map(|i| i.name.clone()).collect()
    }
    pub fn line(&self, name: &str) -> Option<gtk::Widget> {
        let at = self.rows.borrow().iter().position(|i| i.name == name)?;
        self.list.row_at_index(at as i32).map(|r| r.upcast())
    }
    pub fn said(&self) -> Option<String> {
        self.bar.is_visible().then(|| self.bar_text.label().to_string())
    }
    pub fn open_named(self: &Rc<Self>, name: &str) {
        let item = self.rows.borrow().iter().find(|i| i.name == name).cloned();
        if let (Some(app), Some(item)) = (self.app.borrow().upgrade(), item) {
            open(&app, &item);
        }
    }

    fn load(self: &Rc<Self>, app: &Rc<App>, item: &Item) {
        let serial = self.serial.get() + 1;
        self.serial.set(serial);
        self.open.replace(Some(Open { item: item.clone(), bytes: None }));
        self.title.set_label(&item.name);
        app.draw_files();
        clear(&self.one);
        if matches!(item.look(), Look::Other | Look::Page) {
            self.one.append(&self.card(app, item));
            return;
        }
        let ring = gtk::Spinner::builder().spinning(true).halign(gtk::Align::Center).valign(gtk::Align::Center).vexpand(true).width_request(24).height_request(24).build();
        self.one.append(&ring);
        let Some((api, _, _)) = app.place() else { return };
        let (me, item) = (self.clone(), item.clone());
        glib::spawn_future_local(async move {
            let asked = item.clone();
            let got = rt::net(async move { api.item_bytes(&asked).await }).await;
            if me.serial.get() != serial {
                return;
            }
            match got {
                Ok(bytes) => {
                    let bytes = Rc::new(bytes);
                    if let Some(o) = me.open.borrow_mut().as_mut() {
                        o.bytes = Some(bytes.clone());
                    }
                    me.draw_one(&item, &bytes, serial).await;
                }
                Err(e) => me.failed(&item, &files::problem(&e)),
            }
        });
    }

    fn failed(self: &Rc<Self>, item: &Item, why: &str) {
        clear(&self.one);
        let middle = column(12);
        middle.set_valign(gtk::Align::Center);
        middle.set_halign(gtk::Align::Center);
        middle.set_vexpand(true);
        middle.append(&label(why, &["dim"]));
        let again = pill("Try again", false);
        let (me, item) = (Rc::downgrade(self), item.clone());
        again.connect_clicked(move |_| {
            let Some(me) = me.upgrade() else { return };
            let app = me.app.borrow().upgrade();
            if let Some(app) = app {
                me.load(&app, &item);
            }
        });
        middle.append(&again);
        self.one.append(&middle);
    }

    async fn draw_one(self: &Rc<Self>, item: &Item, bytes: &Rc<Vec<u8>>, serial: u64) {
        let app = self.app.borrow().upgrade();
        let Some(app) = app else { return };
        if item.look() == Look::Picture {
            let data = bytes.to_vec();
            let texture = gtk::gio::spawn_blocking(move || picture::large(&data)).await.ok().flatten();
            if self.serial.get() != serial {
                return;
            }
            clear(&self.one);
            match texture {
                Some(texture) => {
                    let p =
                        gtk::Picture::builder().paintable(&texture).content_fit(gtk::ContentFit::ScaleDown).vexpand(true).hexpand(true).margin_start(16).margin_end(16).margin_top(8).margin_bottom(16).alternative_text(&item.name).build();
                    self.one.append(&p);
                }
                // A kind of picture this machine can't read: another program may.
                None => self.one.append(&self.card(&app, item)),
            }
            return;
        }
        clear(&self.one);
        let (text, cut) = files::shown_text(bytes);
        if cut {
            let note = label("Only the start is shown. Open it with another app to see all of it.", &["small", "dim", "file-note"]);
            self.one.append(&note);
        }
        let view = gtk::TextView::builder().editable(false).cursor_visible(false).wrap_mode(gtk::WrapMode::WordChar).left_margin(20).right_margin(20).top_margin(12).bottom_margin(24).build();
        view.add_css_class("doc");
        view.add_css_class("mono");
        view.buffer().set_text(&text);
        view.update_property(&[gtk::accessible::Property::Label(&item.name)]);
        self.one.append(&gtk::ScrolledWindow::builder().vexpand(true).child(&view).build());
        view.grab_focus();
    }

    /// A file that is not shown here: what it is, and where it can go.
    fn card(self: &Rc<Self>, app: &Rc<App>, item: &Item) -> gtk::Box {
        let b = column(12);
        b.set_valign(gtk::Align::Center);
        b.set_halign(gtk::Align::Center);
        b.set_vexpand(true);
        for side in [gtk::Widget::set_margin_start, gtk::Widget::set_margin_end] {
            side(b.upcast_ref(), 16);
        }
        let big = tile(item);
        big.set_halign(gtk::Align::Center);
        big.set_size_request(72, 72);
        b.append(&big);
        let name = label(&item.name, &["strong"]);
        name.set_justify(gtk::Justification::Center);
        name.set_xalign(0.5);
        b.append(&name);
        let second = label(&item.second(super::shell::clock().0, &offset_at), &["small", "dim"]);
        second.set_xalign(0.5);
        b.append(&second);
        let buttons = adw::WrapBox::builder().child_spacing(8).line_spacing(8).align(0.5).halign(gtk::Align::Center).build();
        for (words, primary) in [(outside_words(item), true), ("Save as…", false)] {
            let button = pill(words, primary);
            let (app, item) = (Rc::downgrade(app), item.clone());
            button.connect_clicked(move |_| {
                let Some(app) = app.upgrade() else { return };
                if primary {
                    app.open_outside(&item);
                } else {
                    app.save_item(&item);
                }
            });
            buttons.append(&button);
        }
        b.append(&buttons);
        b
    }
}

fn outside_words(item: &Item) -> &'static str {
    match item.kind {
        Kind::Page => "Open in browser",
        Kind::File => "Open with another app",
    }
}

/// A row of a menu. `icon` may be empty: the phone has none for it, and the words stay in line.
pub(super) fn menu_row(name: &str, icon: Option<&str>) -> gtk::Button {
    let line = gtk::Box::builder().spacing(10).build();
    if let Some(icon) = icon {
        line.append(&icons::in_column(Some(icon).filter(|i| !i.is_empty())));
    }
    line.append(&gtk::Label::builder().label(name).xalign(0.0).build());
    let b = gtk::Button::builder().child(&line).build();
    if icon == Some("trash") {
        b.add_css_class("deletes");
    }
    b.add_css_class("menu-row");
    b
}

fn menu_popover(inside: &gtk::Box) -> gtk::Popover {
    inside.set_width_request(180);
    let popover = gtk::Popover::builder().child(&scaled(inside)).has_arrow(false).halign(gtk::Align::End).build();
    popover.add_css_class("picker");
    popover
}

/// Opens a page or a file: for whatever shows one, in this page or beside a chat.
pub fn open(app: &Rc<App>, item: &Item) {
    if !app.shows(&View::Files) {
        app.show_files();
    }
    app.shell.files.load(app, item);
}

async fn delete(api: Api, item: Item) -> Option<String> {
    api.delete_item(&item).await.err().map(|e| files::problem(&e))
}

impl App {
    fn with_files<T>(&self, f: impl FnOnce(&mut Files) -> T) -> Option<T> {
        self.session.borrow_mut().as_mut().map(|s| f(&mut s.files))
    }

    pub fn show_files(self: &Rc<Self>) {
        if self.session.borrow().is_none() {
            return;
        }
        self.end_search();
        self.set_view(View::Files);
        self.show_chats();
        self.shell.close_drawer();
        // "Files" is the list, also from inside one of them.
        if !self.shell.files.leave_item() {
            self.shell.files.focus();
        }
        self.request_files();
    }

    pub(super) fn draw_files(self: &Rc<Self>) {
        let state = self.session.borrow().as_ref().filter(|s| s.view == View::Files).map(|s| s.files.clone());
        if let Some(state) = state {
            self.shell.files.show(self, &state);
        }
    }

    /// Another profile, or none: nothing of the last one stays.
    pub(super) fn forget_files(&self) {
        let page = &self.shell.files;
        page.leave_item();
        page.search.set_text("");
        page.limit.set(STEP);
        page.rows.borrow_mut().clear();
        page.drawn.set(None);
        while let Some(row) = page.list.first_child() {
            page.list.remove(&row);
        }
    }

    fn sort_files(self: &Rc<Self>, sort: Sort) {
        self.with_files(|f| f.sort = sort);
        self.draw_files();
        self.change_settings(|s| s.files_sort = sort.label().to_owned());
    }

    /// The connection came or went.
    pub(super) fn files_link(self: &Rc<Self>, state: &LinkState) {
        if matches!(state, LinkState::Offline) {
            self.with_files(|f| f.offline = true);
            self.draw_files();
        }
    }

    /// Something in the lists changed on the server: read again if they were ever looked at.
    pub(super) fn files_news(self: &Rc<Self>) {
        if self.with_files(|f| f.loaded || f.offline) == Some(true) || self.shows(&View::Files) {
            self.request_files();
        }
    }

    /// A burst of news is one look.
    pub(super) fn request_files(self: &Rc<Self>) {
        if self.files_queued.replace(true) {
            return;
        }
        let (weak, generation) = (Rc::downgrade(self), self.generation());
        glib::timeout_add_local_once(std::time::Duration::from_millis(120), move || {
            let Some(app) = weak.upgrade() else { return };
            app.files_queued.set(false);
            glib::spawn_future_local(async move { app.read_files(generation).await });
        });
    }

    async fn read_files(self: &Rc<Self>, generation: u64) {
        if self.generation() != generation {
            return;
        }
        let Some((api, profile, _)) = self.place() else { return };
        let number = self.files_asked.get() + 1;
        self.files_asked.set(number);
        let asked = profile.clone();
        let got = rt::net(async move { tokio::try_join!(api.library(&asked, Kind::Page), api.library(&asked, Kind::File)) }).await;
        // An answer after one asked for later says nothing new.
        if self.generation() != generation || !self.shows_profile(&profile) || number != self.files_asked.get() {
            return;
        }
        self.with_files(|f| match got {
            Ok((mut pages, files)) => {
                pages.extend(files);
                f.read(pages);
            }
            Err(_) => f.offline = true,
        });
        // One that is open follows its new name; one deleted elsewhere stays until it is left.
        let open = self.shell.files.opened();
        if let Some(now) = open.and_then(|o| self.with_files(|f| f.find(&o).cloned()).flatten()) {
            self.shell.files.title.set_label(&now.name);
            if let Some(o) = self.shell.files.open.borrow_mut().as_mut() {
                o.item = now;
            }
        }
        self.draw_files();
    }

    /// A new name, or pinned or not. The row changes when the server has said yes.
    pub fn change_item(self: &Rc<Self>, item: &Item, name: Option<String>, pinned: Option<bool>) {
        let Some((api, _, _)) = self.place() else { return };
        let (app, generation, was) = (self.clone(), self.generation(), item.clone());
        glib::spawn_future_local(async move {
            let asked = was.clone();
            let done = rt::net(async move { api.change_item(&asked, name.as_deref(), pinned).await }).await;
            if app.generation() != generation {
                return;
            }
            match done {
                Ok(now) => {
                    app.with_files(|f| f.changed(&was, now.clone()));
                    let page = &app.shell.files;
                    if let Some(o) = page.open.borrow_mut().as_mut().filter(|o| o.item.is(&was)) {
                        page.title.set_label(&now.name);
                        o.item = now;
                    }
                    app.draw_files();
                    app.request_files();
                }
                Err(e) => app.files_say(files::problem(&e)),
            }
        });
    }

    /// Takes it off the list now; the server is told when Undo has gone.
    pub fn delete_item(self: &Rc<Self>, item: &Item) {
        let Some(before) = self.with_files(|f| f.delete(item)) else { return };
        if let Some(before) = before {
            self.send_delete(before);
        }
        if self.shell.files.opened().is_some_and(|o| o.is(item)) {
            self.shell.files.leave_item();
        }
        self.draw_files();
        let serial = self.files_held.get() + 1;
        self.files_held.set(serial);
        let weak = Rc::downgrade(self);
        glib::timeout_add_local_once(files::HOLD, move || {
            if let Some(app) = weak.upgrade().filter(|a| a.files_held.get() == serial) {
                app.flush_files();
            }
        });
    }

    /// Undo, by the button or Ctrl+Z. False when there is nothing to undo.
    pub fn undo_delete(self: &Rc<Self>) -> bool {
        let was = self.shows(&View::Files) && self.with_files(Files::undo) == Some(true);
        if was {
            self.draw_files();
        }
        was
    }

    /// The wait is over, or the page is left.
    pub(super) fn flush_files(self: &Rc<Self>) {
        if let Some(item) = self.with_files(Files::take).flatten() {
            self.send_delete(item);
            self.draw_files();
        }
    }

    /// The same when the session ends or the window closes, which waits for it a moment.
    pub(super) fn flush_files_last(&self, wait: bool) {
        let api = self.session.borrow().as_ref().map(|s| s.api.clone());
        let (Some(api), Some(item)) = (api, self.with_files(Files::take).flatten()) else { return };
        let sent = rt::handle().spawn(delete(api, item));
        if wait {
            let _ = rt::handle().block_on(async { tokio::time::timeout(std::time::Duration::from_millis(1500), sent).await });
        }
    }

    fn send_delete(self: &Rc<Self>, item: Item) {
        let Some(api) = self.session.borrow().as_ref().map(|s| s.api.clone()) else { return };
        let (app, generation) = (self.clone(), self.generation());
        let profile = self.with_files(|f| f.profile.clone());
        glib::spawn_future_local(async move {
            let asked = item.clone();
            let problem = rt::net(async move { delete(api, asked).await }).await;
            if app.generation() != generation || app.with_files(|f| f.profile.clone()) != profile {
                return;
            }
            app.with_files(|f| f.deleted(&item, problem.clone()));
            match problem {
                Some(p) => app.files_say(p),
                None => app.draw_files(),
            }
        });
    }

    /// One short line, for a moment.
    fn files_say(self: &Rc<Self>, what: String) {
        if !self.shows(&View::Files) {
            return self.shell.pane.show_notice(&what);
        }
        self.with_files(|f| f.note = Some(what.clone()));
        self.draw_files();
        let weak = Rc::downgrade(self);
        glib::timeout_add_local_once(std::time::Duration::from_secs(4), move || {
            let Some(app) = weak.upgrade() else { return };
            app.with_files(|f| f.note.take_if(|n| *n == what));
            app.draw_files();
        });
    }

    fn show_item_chat(self: &Rc<Self>, item: &Item) {
        let Some(session) = item.session.clone() else { return };
        let chat = self.session.borrow().as_ref().and_then(|s| s.chats.iter().find(|c| c.session_id == session || c.id == session).map(|c| c.id.clone()));
        self.open_chat_in(chat.as_deref().unwrap_or(&session), Some(&session), true);
    }

    /// What is in it: from the open page when it is there, else from the server.
    async fn item_bytes(self: &Rc<Self>, item: &Item) -> Option<Rc<Vec<u8>>> {
        let here = self.shell.files.open.borrow().as_ref().filter(|o| o.item.is(item) && o.item.at == item.at).and_then(|o| o.bytes.clone());
        if here.is_some() {
            return here;
        }
        let (api, _, _) = self.place()?;
        let generation = self.generation();
        let asked = item.clone();
        let got = rt::net(async move { api.item_bytes(&asked).await }).await;
        if self.generation() != generation {
            return None;
        }
        match got {
            Ok(bytes) => Some(Rc::new(bytes)),
            Err(e) => {
                self.files_say(files::problem(&e));
                None
            }
        }
    }

    pub fn save_item(self: &Rc<Self>, item: &Item) {
        let dialog = gtk::FileDialog::builder().title("Save as").initial_name(item.save_name()).modal(true).build();
        let (app, item) = (self.clone(), item.clone());
        glib::spawn_future_local(async move {
            let Ok(place) = dialog.save_future(Some(&app.window)).await else { return };
            let Some(bytes) = app.item_bytes(&item).await else { return };
            let bytes = files::leaving(&item, &bytes);
            // Whole or not at all: a file that was there stays when writing fails.
            let done = place.replace_contents_future(bytes, None, false, gtk::gio::FileCreateFlags::REPLACE_DESTINATION).await;
            app.files_say(if done.is_ok() { "Saved".to_owned() } else { "Couldn’t save it there".to_owned() });
        });
    }

    /// Puts a copy where only this person can read it, and has another program open that.
    pub fn open_outside(self: &Rc<Self>, item: &Item) {
        let (app, item) = (self.clone(), item.clone());
        glib::spawn_future_local(async move {
            let Some(bytes) = app.item_bytes(&item).await else { return };
            let (dir, of) = (outside_dir(), item.clone());
            let bytes = files::leaving(&item, &bytes);
            let put = gtk::gio::spawn_blocking(move || files::put_outside(&dir, &of, &bytes)).await;
            let Ok(Ok(path)) = put else { return app.files_say("Couldn’t open it".to_owned()) };
            if app.dev.is_some() {
                return app.files_say(format!("Opened {}", path.file_name().unwrap_or_default().to_string_lossy()));
            }
            let launcher = gtk::FileLauncher::new(Some(&gtk::gio::File::for_path(&path)));
            // Nothing on this machine may know the kind: the person picks the program.
            launcher.set_always_ask(item.look() == Look::Other && item.ext != "pdf");
            if let Err(e) = launcher.launch_future(Some(&app.window)).await {
                if !e.matches(gtk::DialogError::Dismissed) {
                    app.files_say("No app here opens that".to_owned());
                }
            }
        });
    }
}

/// No files yet of this profile, sorted as the person last had them.
pub(super) fn fresh(profile: &str) -> Files {
    Files::of(profile, Sort::from_label(&super::current_settings().files_sort))
}

/// Removes the copies made for other programs.
pub(super) fn clear_outside() {
    gtk::gio::spawn_blocking(|| std::fs::remove_dir_all(outside_dir()));
}

/// Where copies for other programs lie, until the app starts the next time or signs out.
pub fn outside_dir() -> std::path::PathBuf {
    glib::user_cache_dir().join("hearth").join("open")
}
