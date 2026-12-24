//! Brain: what Hearth remembers in this profile, its notes and its skills, and one of them
//! opened to read and edit. The rules are in `hearth_core::brain`.

use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use std::rc::{Rc, Weak};

use adw::prelude::*;
use gtk::{glib, pango};
use hearth_core::brain::{self, Brain, Edit, Item, Kind};

use super::group::{self, Group};
use super::icons;
use super::new_project::buttons;
use super::projects::{asleep_at_first, clear, label, pill};
use super::{App, View};
use crate::rt;

/// How long "Forgot" stays, with its Undo.
const UNDO: std::time::Duration = std::time::Duration::from_secs(5);

/// An edit: of this kind, and of the item with this id. A new one has none.
type Which = (Kind, String);

fn column(spacing: i32) -> gtk::Box {
    gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(spacing).build()
}

fn text_of(v: &gtk::TextView) -> String {
    let b = v.buffer();
    b.text(&b.start_iter(), &b.end_iter(), true).to_string()
}

/// GTK measures a new text before it knows how wide it is, one word on each line, and keeps
/// that height. Asked again once the width is known, it is as high as its text.
fn settle(v: &gtk::TextView) {
    let left = Cell::new(3);
    v.add_tick_callback(move |v, _| {
        v.queue_resize();
        left.set(left.get() - 1);
        if left.get() > 0 {
            glib::ControlFlow::Continue
        } else {
            glib::ControlFlow::Break
        }
    });
}

/// Text of several lines, as high as it is.
pub(super) fn text_box(editable: bool) -> gtk::TextView {
    let v = gtk::TextView::builder().editable(editable).cursor_visible(editable).wrap_mode(gtk::WrapMode::WordChar).accepts_tab(false).top_margin(10).bottom_margin(10).hexpand(true).css_classes(["doc"]).build();
    if editable {
        v.add_css_class("well");
        v.set_left_margin(14);
        v.set_right_margin(14);
    }
    v.connect_map(settle);
    v
}

/// A part of a group: what a field is called, over the field.
pub(super) fn named(name: &str, field: &(impl IsA<gtk::Widget> + IsA<gtk::Accessible>)) -> gtk::Box {
    let part = group::part();
    part.set_spacing(6);
    part.append(&label(name, &["field-label"]));
    part.append(field);
    field.update_property(&[gtk::accessible::Property::Label(name)]);
    part
}

pub struct BrainPage {
    pub root: adw::ToolbarView,
    pub menu_button: gtk::Button,
    back: gtk::Button,
    title: gtk::Label,
    pub add: gtk::Button,
    tabs: Vec<(gtk::Button, gtk::Label, Kind)>,
    pub search: gtk::SearchEntry,
    offline: gtk::Label,
    stack: gtk::Stack,
    parts: gtk::Box,
    quiet: gtk::Label,
    retry: gtk::Button,
    ring: gtk::Spinner,
    /// The one that is open: what is to say or to choose, and its fields.
    top: gtk::Box,
    pub name: gtk::Entry,
    about_part: gtk::Box,
    about_name: gtk::Label,
    pub about: gtk::Entry,
    name_part: gtk::Box,
    on_part: gtk::Box,
    on: gtk::Switch,
    pub text: gtk::TextView,
    theirs: gtk::Box,
    pub save: gtk::Button,
    discard: gtk::Button,
    pub remove: gtk::Button,
    bar: gtk::Box,
    bar_text: gtk::Label,
    undo: gtk::Button,
    open: RefCell<Option<Which>>,
    /// What is typed and not saved, for as long as the app runs.
    edits: RefCell<HashMap<Which, Edit>>,
    asking: Cell<bool>,
    /// The fields are being set, not typed in.
    setting: Cell<bool>,
    /// What the list was drawn from.
    drawn: RefCell<Option<(Brain, Vec<Which>)>>,
    app: RefCell<Weak<App>>,
}

impl BrainPage {
    pub fn new() -> Rc<BrainPage> {
        let menu_button = icons::button("menu", "Chats");
        menu_button.set_visible(false);
        let back = icons::button("back", "Back (Esc)");
        let title = gtk::Label::builder().ellipsize(pango::EllipsizeMode::End).single_line_mode(true).css_classes(["chat-title"]).build();
        let add = icons::button("plus", "Add");
        let header = adw::HeaderBar::builder().title_widget(&title).build();
        header.pack_start(&menu_button);
        header.pack_start(&back);
        header.pack_end(&add);

        let tab_box = gtk::Box::builder().spacing(4).build();
        tab_box.add_css_class("tabs");
        let tabs: Vec<_> = Kind::ALL
            .into_iter()
            .map(|kind| {
                let count = label("", &["dim"]);
                let line = gtk::Box::builder().spacing(6).build();
                line.append(&gtk::Label::new(Some(kind.label())));
                line.append(&count);
                let b = gtk::Button::builder().child(&line).css_classes(["chip"]).build();
                tab_box.append(&b);
                (b, count, kind)
            })
            .collect();
        let search = gtk::SearchEntry::builder().placeholder_text("Search").hexpand(true).width_chars(12).css_classes(["field"]).build();
        icons::search(&search);
        let offline = label("Offline", &["small", "error-text"]);
        let parts = column(16);
        let inside = column(12);
        inside.append(&search);
        inside.append(&tab_box);
        inside.append(&offline);
        inside.append(&parts);
        let list = scrolled(&inside, super::columns::WIDEST);
        let quiet = gtk::Label::builder().wrap(true).css_classes(["dim"]).build();
        let retry = pill("Try again", false);
        retry.set_halign(gtk::Align::Center);
        let ring = gtk::Spinner::builder().spinning(true).halign(gtk::Align::Center).width_request(24).height_request(24).build();
        let middle = column(12);
        middle.set_valign(gtk::Align::Center);
        middle.set_halign(gtk::Align::Center);
        middle.append(&quiet);
        middle.append(&retry);
        middle.append(&ring);
        let over = gtk::Overlay::builder().child(&list).vexpand(true).build();
        over.add_overlay(&middle);

        let entry = || gtk::Entry::builder().hexpand(true).css_classes(["field"]).build();
        let (name, about) = (entry(), entry());
        let name_part = named("Name", &name);
        let about_part = named("About", &about);
        let about_name = about_part.first_child().and_downcast::<gtk::Label>().unwrap_or_default();
        let on = gtk::Switch::builder().valign(gtk::Align::Center).build();
        let on_part = gtk::Box::builder().spacing(12).css_classes(["setting"]).build();
        let on_name = label("On", &[]);
        on_name.set_hexpand(true);
        on_part.append(&on_name);
        on_part.append(&on);
        on.update_property(&[gtk::accessible::Property::Label("On")]);
        let text = text_box(true);
        text.set_size_request(-1, 200);
        let fields = group::plain();
        let body = column(0);
        body.add_css_class("group-body");
        body.append(&on_part);
        body.append(&name_part);
        body.append(&about_part);
        body.append(&named("Text", &text));
        fields.append(&body);
        let (top, theirs) = (group::standing(), column(12));
        let page = column(12);
        page.append(&top);
        page.append(&fields);
        page.append(&theirs);
        let (save, discard, remove) = (pill("Save", true), pill("Discard", false), pill("Remove", false));
        remove.add_css_class("deletes");
        // The buttons stay in sight under a long text.
        let row = buttons();
        row.append(&save);
        row.append(&discard);
        row.append(&remove);
        for side in [gtk::Widget::set_margin_start, gtk::Widget::set_margin_end, gtk::Widget::set_margin_top, gtk::Widget::set_margin_bottom] {
            side(row.upcast_ref(), 16);
        }
        let one = column(0);
        one.append(&scrolled(&page, READS));
        one.append(&adw::Clamp::builder().unit(adw::LengthUnit::Px).maximum_size(READS).tightening_threshold(READS).child(&row).build());

        let stack = gtk::Stack::builder().vexpand(true).hhomogeneous(false).vhomogeneous(false).build();
        stack.add_named(&over, Some("list"));
        stack.add_named(&one, Some("one"));
        let bar_text = gtk::Label::builder().xalign(0.0).hexpand(true).ellipsize(pango::EllipsizeMode::End).build();
        let undo = gtk::Button::builder().label("Undo").tooltip_text("Ctrl+Z").css_classes(["stop"]).build();
        let bar = gtk::Box::builder().spacing(8).margin_start(16).margin_end(16).margin_top(8).margin_bottom(12).visible(false).css_classes(["undo-bar"]).build();
        bar.append(&bar_text);
        bar.append(&undo);
        let all = column(0);
        all.append(&stack);
        all.append(&bar);
        let root = adw::ToolbarView::new();
        root.add_top_bar(&header);
        root.set_content(Some(&all));
        Rc::new(BrainPage {
            root,
            menu_button,
            back,
            title,
            add,
            tabs,
            search,
            offline,
            stack,
            parts,
            quiet,
            retry,
            ring,
            top,
            name,
            about_part,
            about_name,
            about,
            name_part,
            on_part,
            on,
            text,
            theirs,
            save,
            discard,
            remove,
            bar,
            bar_text,
            undo,
            open: RefCell::default(),
            edits: RefCell::default(),
            asking: Cell::new(false),
            setting: Cell::new(false),
            drawn: RefCell::default(),
            app: RefCell::new(Weak::new()),
        })
    }

    pub fn wire(self: &Rc<Self>, app: &Rc<App>) {
        self.app.replace(Rc::downgrade(app));
        let press = |b: &gtk::Button, f: fn(&Rc<BrainPage>, &Rc<App>)| {
            let app = Rc::downgrade(app);
            b.connect_clicked(move |_| {
                if let Some(app) = app.upgrade() {
                    f(&app.shell.brain, &app);
                }
            });
        };
        press(&self.menu_button, |_, app| app.shell.root.set_show_sidebar(true));
        press(&self.back, |me, _| {
            me.leave();
        });
        press(&self.retry, |_, app| {
            app.with_brain(|b| b.offline = false);
            app.draw_brain();
            app.request_brain();
        });
        press(&self.undo, |_, app| {
            app.undo_forget();
        });
        press(&self.add, |me, app| {
            let kind = app.with_brain(|b| b.tab).unwrap_or_default();
            me.open_edit(app, (kind, String::new()), || Edit::new(kind));
        });
        press(&self.save, |me, app| me.save_now(app));
        press(&self.discard, |me, app| {
            let new = me.open.borrow().as_ref().is_some_and(|w| w.1.is_empty());
            me.with(Edit::discard);
            if new {
                me.leave();
            } else {
                me.draw_one(app);
            }
        });
        press(&self.remove, |me, app| {
            let Some(item) = me.edit().and_then(|e| e.was.map(|w| (e.kind, w))) else { return };
            if item.0 == Kind::Memory {
                app.forget(item.0, item.1);
            } else {
                me.asking.set(true);
                me.draw_one(app);
            }
        });
        let weak = Rc::downgrade(app);
        self.search.connect_search_changed(move |s| {
            if let Some(app) = weak.upgrade() {
                app.with_brain(|b| b.query = s.text().to_string());
                app.draw_brain();
            }
        });
        for (chip, _, kind) in &self.tabs {
            let (weak, kind) = (Rc::downgrade(app), *kind);
            chip.connect_clicked(move |_| {
                if let Some(app) = weak.upgrade() {
                    app.with_brain(|b| b.tab = kind);
                    app.draw_brain();
                }
            });
        }
        // Typing in any field is one edit.
        let me = Rc::downgrade(self);
        let typed = move || {
            let Some(me) = me.upgrade().filter(|me| !me.setting.get()) else { return };
            let (name, about, text, on) = (me.name.text().to_string(), me.about.text().to_string(), text_of(&me.text), me.on.is_active());
            me.with(|e| {
                let id = e.now.id.clone();
                e.now = Item { id, name, about, text, on, group: e.now.group.clone() };
                e.problem = None;
            });
            let app = me.app.borrow().upgrade();
            if let Some(app) = app {
                me.draw_one(&app);
            }
        };
        for entry in [&self.name, &self.about] {
            let typed = typed.clone();
            entry.connect_changed(move |_| typed());
        }
        let typed2 = typed.clone();
        self.on.connect_active_notify(move |_| typed2());
        self.text.buffer().connect_changed(move |_| typed());
    }

    fn with<R>(&self, f: impl FnOnce(&mut Edit) -> R) -> Option<R> {
        let which = self.open.borrow().clone()?;
        self.edits.borrow_mut().get_mut(&which).map(f)
    }

    /// The edit that is open.
    pub fn edit(&self) -> Option<Edit> {
        self.with(|e| e.clone())
    }

    fn open_edit(self: &Rc<Self>, app: &Rc<App>, which: Which, fresh: impl FnOnce() -> Edit) {
        {
            let mut edits = self.edits.borrow_mut();
            let kept = edits.get(&which).is_some_and(|e| e.dirty() || e.saving);
            if !kept {
                edits.insert(which.clone(), fresh());
            }
        }
        self.asking.set(false);
        self.open.replace(Some(which.clone()));
        self.draw_one(app);
        app.draw_brain();
        if which.0 == Kind::Memory || !which.1.is_empty() {
            self.text.grab_focus();
        } else {
            self.name.grab_focus();
        }
        if !which.1.is_empty() {
            self.read(app, which);
        }
    }

    /// Opens one of the list.
    pub fn open_item(self: &Rc<Self>, app: &Rc<App>, kind: Kind, item: &Item) {
        self.open_edit(app, (kind, item.id.clone()), || Edit::open(kind, item));
    }

    /// The newest text and its version. Without them a save would not know what it is based on.
    fn read(self: &Rc<Self>, app: &Rc<App>, which: Which) {
        let Some((api, profile, _)) = app.place() else { return };
        let (me, app, generation) = (self.clone(), app.clone(), app.generation());
        glib::spawn_future_local(async move {
            let (asked, of) = (which.clone(), profile.clone());
            let got = rt::net(async move { api.brain_item(&of, asked.0, &asked.1).await }).await;
            if app.generation() != generation || !app.shows_profile(&profile) {
                return;
            }
            if let (Some(e), Ok((item, version))) = (me.edits.borrow_mut().get_mut(&which), got) {
                e.read(item, version);
            }
            if *me.open.borrow() == Some(which) {
                me.draw_one(&app);
            }
        });
    }

    /// Back to the list. What is typed is kept. False when nothing was open.
    pub fn leave(self: &Rc<Self>) -> bool {
        let Some(was) = self.open.borrow_mut().take() else { return false };
        self.asking.set(false);
        self.edits.borrow_mut().retain(|_, e| e.dirty() || e.saving);
        self.drawn.replace(None);
        let app = self.app.borrow().upgrade();
        if let Some(app) = app {
            app.draw_brain();
        }
        match self.line(&was.1) {
            Some(row) => row.grab_focus(),
            None => self.search.grab_focus(),
        };
        true
    }

    fn save_now(self: &Rc<Self>, app: &Rc<App>) {
        let Some((api, profile, _)) = app.place() else { return };
        let Some(which) = self.open.borrow().clone() else { return };
        let asked = self.with(Edit::save).flatten();
        self.draw_one(app);
        let Some((item, was, base)) = asked else { return };
        let (me, app, generation) = (self.clone(), app.clone(), app.generation());
        glib::spawn_future_local(async move {
            let (sent, of, kind) = (item.clone(), profile.clone(), which.0);
            let done = rt::net(async move { api.save_brain_item(&of, kind, &sent, was.as_ref(), base.as_deref()).await }).await;
            if app.generation() != generation || !app.shows_profile(&profile) {
                return;
            }
            let saved = {
                let mut edits = me.edits.borrow_mut();
                let Some(mut e) = edits.remove(&which) else { return };
                let saved = e.saved(&item, done).then(|| e.was.clone()).flatten();
                // A new one has an id from here on.
                let key = saved.as_ref().map_or(which.clone(), |i| (kind, i.id.clone()));
                edits.insert(key, e);
                saved
            };
            let shown = *me.open.borrow() == Some(which.clone());
            if let Some(item) = saved {
                app.with_brain(|b| b.saved(kind, item.clone()));
                let clean = me.edits.borrow().get(&(kind, item.id.clone())).is_some_and(|e| !e.dirty());
                if shown {
                    me.open.replace(Some((kind, item.id.clone())));
                    if clean {
                        me.leave();
                    } else {
                        me.read(&app, (kind, item.id.clone()));
                    }
                }
                app.draw_brain();
            }
            if me.open.borrow().is_some() {
                me.draw_one(&app);
            }
        });
    }

    fn draw_one(self: &Rc<Self>, app: &Rc<App>) {
        let Some(e) = self.edit() else { return };
        let new = e.was.is_none();
        self.setting.set(true);
        for (entry, text) in [(&self.name, &e.now.name), (&self.about, &e.now.about)] {
            if entry.text() != *text {
                entry.set_text(text);
            }
        }
        if text_of(&self.text) != e.now.text {
            self.text.buffer().set_text(&e.now.text);
            self.text.buffer().place_cursor(&self.text.buffer().start_iter());
            settle(&self.text);
        }
        self.on.set_active(e.now.on);
        self.setting.set(false);
        self.name_part.set_visible(e.kind != Kind::Memory);
        self.on_part.set_visible(e.kind == Kind::Skills);
        self.about_part.set_visible(e.kind.about().is_some());
        if let Some(about) = e.kind.about() {
            self.about_name.set_label(about);
            self.about.update_property(&[gtk::accessible::Property::Label(about)]);
        }
        self.title.set_label(match &e.was {
            None => e.kind.new_one(),
            Some(_) if e.kind == Kind::Memory => "Memory",
            Some(was) => &was.name,
        });
        self.save.set_label(if e.saving { "Saving" } else { "Save" });
        self.save.set_sensitive(e.can_save());
        self.discard.set_visible(e.dirty() && !e.saving && e.theirs.is_none());
        self.remove.set_visible(!new);
        self.remove.set_sensitive(!e.saving && !self.asking.get());

        clear(&self.top);
        self.top.set_visible(true);
        clear(&self.theirs);
        if let Some(p) = &e.problem {
            self.top.append(&label(p, &["error-text"]));
        }
        if self.asking.get() {
            let what = if e.kind == Kind::Skills { "The skill is deleted." } else { "The note is deleted." };
            self.top.append(&label(&format!("Remove {}?", e.was.as_ref().map_or("it", |w| &w.name)), &["strong"]));
            self.top.append(&label(what, &["dim"]));
            let (yes, no) = (pill("Remove", false), pill("Keep it", false));
            yes.add_css_class("deletes");
            asleep_at_first(&yes);
            self.choice(app, &[(&yes, true), (&no, false)], |me, app, yes| {
                me.asking.set(false);
                match me.edit().and_then(|e| e.was.map(|w| (e.kind, w))).filter(|_| yes) {
                    Some((kind, item)) => app.forget(kind, item),
                    None => me.draw_one(app),
                }
            });
            no.grab_focus();
        }
        if let Some((text, _)) = &e.theirs {
            self.top.append(&label("This changed somewhere else while you were editing. Your text is safe here. Nothing has been overwritten.", &["warning-text"]));
            let (mine, other) = (pill("Keep mine", false), pill("Keep the saved one", false));
            self.choice(app, &[(&mine, true), (&other, false)], |me, app, mine| {
                me.with(|e| e.choose(mine));
                me.draw_one(app);
                if mine {
                    me.save_now(app);
                }
            });
            let saved = Group::new("Saved");
            let view = text_box(false);
            view.buffer().set_text(text);
            let part = group::part();
            part.append(&view);
            saved.body.append(&part);
            self.theirs.append(&saved.root);
            // The question is at the top, the keyboard goes there.
            mine.grab_focus();
        }
        self.top.set_visible(self.top.first_child().is_some());
    }

    /// Two buttons under the question at the top.
    fn choice(self: &Rc<Self>, app: &Rc<App>, of: &[(&gtk::Button, bool)], then: fn(&Rc<BrainPage>, &Rc<App>, bool)) {
        let row = buttons();
        for (button, answer) in of {
            let (app, answer) = (Rc::downgrade(app), *answer);
            button.connect_clicked(move |_| {
                if let Some(app) = app.upgrade() {
                    then(&app.shell.brain, &app, answer);
                }
            });
            row.append(*button);
        }
        self.top.append(&row);
    }

    fn row(self: &Rc<Self>, app: &Rc<App>, kind: Kind, item: &Item, unsaved: bool) -> gtk::ListBoxRow {
        let (first, second) = item.row(kind);
        let words = column(2);
        words.set_hexpand(true);
        words.set_valign(gtk::Align::Center);
        let name = gtk::Label::builder().label(&first).xalign(0.0).wrap(true).wrap_mode(pango::WrapMode::WordChar).lines(if kind == Kind::Memory { 3 } else { 1 }).ellipsize(pango::EllipsizeMode::End).build();
        if kind == Kind::Skills && !item.on {
            name.add_css_class("dim");
        }
        words.append(&name);
        if unsaved {
            words.append(&label("Not saved", &["small", "warning-text"]));
        } else if !second.is_empty() {
            words.append(&gtk::Label::builder().label(&second).xalign(0.0).ellipsize(pango::EllipsizeMode::End).css_classes(["small", "dim"]).build());
        }
        let line = gtk::Box::builder().spacing(12).build();
        line.append(&words);
        if kind == Kind::Skills {
            let on = gtk::Switch::builder().valign(gtk::Align::Center).active(item.on).build();
            on.update_property(&[gtk::accessible::Property::Label(&item.name)]);
            let (app, item) = (Rc::downgrade(app), item.clone());
            on.connect_state_set(move |_, to| {
                if let Some(app) = app.upgrade() {
                    app.switch_skill(&item, to);
                }
                glib::Propagation::Proceed
            });
            line.append(&on);
        }
        let row = group::row(&line);
        if kind == Kind::Memory {
            // Delete on a memory forgets it; Undo brings it back.
            let keys = gtk::EventControllerKey::new();
            let (app, item) = (Rc::downgrade(app), item.clone());
            keys.connect_key_pressed(move |_, key, _, _| match app.upgrade() {
                Some(app) if key == gtk::gdk::Key::Delete => {
                    app.forget(kind, item.clone());
                    glib::Propagation::Stop
                }
                _ => glib::Propagation::Proceed,
            });
            row.add_controller(keys);
        }
        row
    }

    fn show(self: &Rc<Self>, app: &Rc<App>, state: &Brain) {
        let open = self.open.borrow().is_some();
        self.back.set_visible(open);
        self.add.set_visible(!open);
        self.add.set_tooltip_text(Some(state.tab.new_one()));
        self.add.update_property(&[gtk::accessible::Property::Label(state.tab.new_one())]);
        self.add.set_sensitive(state.loaded);
        self.stack.set_visible_child_name(if open { "one" } else { "list" });
        let text = state.note.clone().or_else(|| state.gone.as_ref().map(|_| "Forgot".to_owned()));
        self.undo.set_visible(state.note.is_none() && state.gone.is_some());
        self.bar.set_visible(text.is_some());
        self.bar_text.set_label(&text.unwrap_or_default());
        if !open {
            self.title.set_label("Brain");
        }
        for (chip, count, kind) in &self.tabs {
            let on = *kind == state.tab;
            if on {
                chip.add_css_class("on")
            } else {
                chip.remove_css_class("on")
            }
            chip.update_state(&[gtk::accessible::State::Pressed(if on { gtk::AccessibleTristate::True } else { gtk::AccessibleTristate::False })]);
            count.set_label(&state.count(*kind).to_string());
            count.set_visible(state.loaded);
        }
        self.offline.set_visible(state.offline && state.loaded);
        let quiet = state.quiet();
        self.quiet.set_visible(quiet.is_some());
        self.quiet.set_label(quiet.unwrap_or(""));
        self.retry.set_visible(quiet.is_some() && !state.loaded);
        self.ring.set_visible(!state.loaded && !state.offline);
        let mut unsaved: Vec<Which> = self.edits.borrow().iter().filter(|(_, e)| e.dirty()).map(|(w, _)| w.clone()).collect();
        unsaved.sort_by(|a, b| a.1.cmp(&b.1));
        // Only what the rows are made of counts.
        let mut of = (state.clone(), unsaved);
        (of.0.gone, of.0.note, of.0.offline) = (None, None, false);
        if self.drawn.borrow().as_ref() == Some(&of) {
            return;
        }
        let at = self.focused();
        clear(&self.parts);
        for (heading, items) in state.parts() {
            let list = group::rows();
            for item in &items {
                list.append(&self.row(app, state.tab, item, of.1.contains(&(state.tab, item.id.clone()))));
            }
            let (weak, kind) = (Rc::downgrade(app), state.tab);
            list.connect_row_activated(move |_, row| {
                if let (Some(app), Some(item)) = (weak.upgrade(), items.get(row.index().max(0) as usize)) {
                    app.shell.brain.open_item(&app, kind, item);
                }
            });
            if heading.is_empty() {
                let g = group::plain();
                g.append(&list);
                self.parts.append(&g);
            } else {
                let g = Group::new(&heading);
                g.body.append(&list);
                self.parts.append(&g.root);
            }
        }
        self.drawn.replace(Some(of));
        if let Some(at) = at {
            let rows = self.rows();
            if let Some(row) = rows.get(at.min(rows.len().saturating_sub(1))) {
                row.grab_focus();
            }
        }
    }

    fn lists(&self) -> Vec<gtk::ListBox> {
        let mut found = Vec::new();
        let mut group = self.parts.first_child();
        while let Some(g) = group {
            let mut inside = g.first_child();
            while let Some(w) = inside {
                let list = w.clone().downcast::<gtk::ListBox>().ok().or_else(|| w.first_child().and_downcast::<gtk::ListBox>());
                found.extend(list);
                inside = w.next_sibling();
            }
            group = g.next_sibling();
        }
        found
    }

    /// All rows drawn, over the groups.
    pub fn rows(&self) -> Vec<gtk::ListBoxRow> {
        self.lists().iter().flat_map(|l| (0..).map_while(|i| l.row_at_index(i)).collect::<Vec<_>>()).collect()
    }

    fn focused(&self) -> Option<usize> {
        self.rows().iter().position(|r| r.has_focus() || r.focus_child().is_some())
    }

    /// The items drawn, in order.
    pub fn drawn(&self) -> Vec<Item> {
        self.drawn.borrow().iter().flat_map(|d| d.0.parts()).flat_map(|p| p.1).collect()
    }

    /// The row of the item with this id.
    pub fn line(&self, id: &str) -> Option<gtk::Widget> {
        let at = self.drawn().iter().position(|i| i.id == id)?;
        self.rows().get(at).map(|r| r.clone().upcast())
    }

    /// Dev walk: what the line at the bottom says.
    pub fn said(&self) -> Option<String> {
        self.bar.is_visible().then(|| self.bar_text.label().to_string())
    }
}

/// As wide as text and fields read well.
pub(super) const READS: i32 = 840;

/// `inside` with room around it, up to `widest`.
pub(super) fn scrolled(inside: &impl IsA<gtk::Widget>, widest: i32) -> gtk::ScrolledWindow {
    for side in [gtk::Widget::set_margin_top, gtk::Widget::set_margin_start, gtk::Widget::set_margin_end] {
        side(inside.as_ref(), 16);
    }
    inside.as_ref().set_margin_bottom(24);
    let page = adw::Clamp::builder().unit(adw::LengthUnit::Px).maximum_size(widest).tightening_threshold(widest).child(inside).build();
    let scroller = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).vexpand(true).child(&page).build();
    super::rubber::band(&scroller);
    scroller
}

impl App {
    fn with_brain<T>(&self, f: impl FnOnce(&mut Brain) -> T) -> Option<T> {
        self.session.borrow_mut().as_mut().map(|s| f(&mut s.brain))
    }

    pub fn show_brain(self: &Rc<Self>) {
        if self.session.borrow().is_none() {
            return;
        }
        self.end_search();
        self.set_view(View::Brain);
        self.show_chats();
        self.shell.close_drawer();
        // "Brain" is the list, also from inside one of them.
        if !self.shell.brain.leave() {
            self.shell.brain.search.grab_focus();
        }
        self.request_brain();
    }

    pub(super) fn draw_brain(self: &Rc<Self>) {
        let state = self.session.borrow().as_ref().filter(|s| s.view == View::Brain).map(|s| s.brain.clone());
        if let Some(state) = state {
            self.shell.brain.show(self, &state);
        }
    }

    /// Another profile, or none: nothing of the last one stays.
    pub(super) fn forget_brain(&self) {
        let page = &self.shell.brain;
        page.open.replace(None);
        page.edits.borrow_mut().clear();
        page.drawn.replace(None);
        clear(&page.parts);
        page.search.set_text("");
    }

    pub(super) fn request_brain(self: &Rc<Self>) {
        let Some((api, profile, _)) = self.place() else { return };
        let (app, generation) = (self.clone(), self.generation());
        glib::spawn_future_local(async move {
            let of = profile.clone();
            let got = rt::net(async move { tokio::try_join!(api.brain(&of, Kind::Memory), api.brain(&of, Kind::Knowledge), api.brain(&of, Kind::Skills)) }).await;
            if app.generation() != generation || !app.shows_profile(&profile) {
                return;
            }
            app.with_brain(|b| match got {
                Ok((memory, knowledge, skills)) => b.read([memory, knowledge, skills]),
                Err(_) => b.offline = true,
            });
            app.draw_brain();
        });
    }

    /// One short line, for a moment.
    fn brain_say(self: &Rc<Self>, what: String) {
        self.with_brain(|b| b.note = Some(what.clone()));
        self.draw_brain();
        let weak = Rc::downgrade(self);
        glib::timeout_add_local_once(std::time::Duration::from_secs(4), move || {
            let Some(app) = weak.upgrade() else { return };
            app.with_brain(|b| b.note.take_if(|n| *n == what));
            app.draw_brain();
        });
    }

    fn switch_skill(self: &Rc<Self>, item: &Item, on: bool) {
        let Some((api, profile, _)) = self.place() else { return };
        let (app, generation, was) = (self.clone(), self.generation(), item.clone());
        let now = Item { on, ..was.clone() };
        glib::spawn_future_local(async move {
            let of = profile.clone();
            let (sent, before) = (now, was.clone());
            let done = rt::net(async move { api.save_brain_item(&of, Kind::Skills, &sent, Some(&before), None).await }).await;
            if app.generation() != generation || !app.shows_profile(&profile) {
                return;
            }
            match done {
                Ok(brain::Saved::Done(item)) => {
                    app.with_brain(|b| b.saved(Kind::Skills, item));
                    app.draw_brain();
                }
                Ok(brain::Saved::Changed { .. }) => app.request_brain(),
                Err(e) => {
                    // The switch goes back to what the server has.
                    app.shell.brain.drawn.replace(None);
                    app.brain_say(brain::problem(&e));
                }
            }
        });
    }

    /// Deletes one. A memory can be brought back for a moment.
    fn forget(self: &Rc<Self>, kind: Kind, item: Item) {
        let Some((api, profile, _)) = self.place() else { return };
        self.with_brain(|b| b.deleted(kind, &item.id));
        let page = &self.shell.brain;
        page.edits.borrow_mut().remove(&(kind, item.id.clone()));
        let shown = page.open.borrow().as_ref().is_some_and(|w| w.1 == item.id);
        if shown {
            page.leave();
        }
        // Undo waits for the answer: brought back before it is gone, it would be deleted after.
        page.undo.set_sensitive(false);
        if kind != Kind::Memory {
            self.with_brain(|b| b.gone = None);
        }
        self.draw_brain();
        let (app, generation) = (self.clone(), self.generation());
        glib::spawn_future_local(async move {
            let (of, id) = (profile.clone(), item.id.clone());
            let done = rt::net(async move { api.delete_from_brain(&of, kind.wire(), &id).await }).await;
            if app.generation() != generation || !app.shows_profile(&profile) {
                return;
            }
            let is_it = |b: &Brain| b.gone.as_ref().is_some_and(|(_, i)| i.id == item.id);
            if let Err(e) = done {
                app.with_brain(|b| {
                    if is_it(b) {
                        b.gone = None;
                    }
                    b.saved(kind, item.clone());
                });
                app.brain_say(brain::problem(&e));
                return app.request_brain();
            }
            app.shell.brain.undo.set_sensitive(true);
            glib::timeout_future(UNDO).await;
            app.with_brain(|b| {
                if is_it(b) {
                    b.gone = None;
                }
            });
            app.draw_brain();
        });
    }

    /// Undo, by the button or Ctrl+Z. False when there is nothing to undo.
    pub fn undo_forget(self: &Rc<Self>) -> bool {
        if !self.shows(&View::Brain) || !self.shell.brain.undo.is_sensitive() {
            return false;
        }
        let Some((api, profile, _)) = self.place() else { return false };
        let Some((kind, item)) = self.with_brain(|b| b.gone.take()).flatten() else { return false };
        self.with_brain(|b| b.saved(kind, item.clone()));
        self.draw_brain();
        let (app, generation) = (self.clone(), self.generation());
        glib::spawn_future_local(async move {
            let of = profile.clone();
            let done = rt::net(async move { api.save_brain_item(&of, kind, &item, Some(&item), None).await }).await;
            if app.generation() != generation || !app.shows_profile(&profile) {
                return;
            }
            if let Err(e) = done {
                app.brain_say(brain::problem(&e));
            }
            app.request_brain();
        });
        true
    }
}
