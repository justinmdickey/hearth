//! The pages of Settings about profiles: the profiles, one of them with its models and logins,
//! the Claude account, the model providers, and the server's details. One page that is drawn for
//! where it is; the words and rules are in `hearth_core::access`.

use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use std::rc::Rc;

use adw::prelude::*;
use gtk::glib;
use hearth_core::access::{self as rules, Access, Details, Limit, Provider, ServerInfo, Source};
use hearth_core::api::{effort_label, Api, ApiError, ModelInfo, ModelRef};
use hearth_core::live::{self, Widget};
use hearth_core::models::{self, PickRow};
use serde_json::{json, Value};

use super::columns::{Columns, WIDEST};
use super::connectors_page::choices;
use super::group::{plain, standing, value_line, Group};
use super::projects::{asleep_at_first, clear, label, pill};
use super::shell::clock;
use super::{icons, rt, App};
use crate::licenses;
use crate::style;

/// Where the page is.
#[derive(Clone, Debug, PartialEq)]
pub enum At {
    Profiles,
    Profile(String),
    /// What the new chats of a profile start with.
    Model(String),
    /// The cards of a profile that keep themselves up to date.
    Live(String),
    Claude(String),
    Providers,
    Provider(String),
    AddProvider,
    Server,
    Licenses,
    /// One of them, by its place.
    License(usize),
}

#[derive(Clone, Debug, Default)]
struct Data {
    profiles: Option<Vec<Details>>,
    access: HashMap<String, Access>,
    models: HashMap<String, Vec<ModelInfo>>,
    sources: Option<Vec<Source>>,
    server: Option<ServerInfo>,
    lives: HashMap<String, Vec<Widget>>,
}

pub struct ProfilesPage {
    pub root: adw::ToolbarView,
    pub back: gtk::Button,
    title: gtk::Label,
    list: gtk::Box,
    scroller: gtk::ScrolledWindow,
    way: RefCell<Vec<At>>,
    data: RefCell<Data>,
    /// The part of the page that is being typed in, or asks before it does something. While there
    /// is one, an answer of the server does not draw the page again.
    editing: RefCell<String>,
    problem: RefCell<Option<String>>,
    busy: Cell<bool>,
    /// Counts the changes: an answer from before one is dropped.
    turn: Cell<u64>,
    /// The live card whose script and buttons are shown.
    live_open: RefCell<Option<String>>,
    /// Opened from a card on Home: Back leads there.
    from_chat: Cell<bool>,
}

type Done<T> = Box<dyn FnOnce(&Rc<App>, T)>;

/// The automatic color for a profile, as `hearth_core::api::Profile::accent`: Personal has the
/// app's own accent, Work is blue, Homelab green, the rest follow from the id.
fn default_accent(id: &str, template: &str) -> Option<&'static str> {
    let is = |t: &str| id == t || template == t;
    if is("personal") {
        return None;
    }
    if is("work") {
        return Some("Blue");
    }
    if is("homelab") {
        return Some("Green");
    }
    let n = id.encode_utf16().fold(7i32, |h, c| h.wrapping_mul(31).wrapping_add(i32::from(c)));
    Some(["Teal", "Purple", "Pink", "Orange", "Red"][n.rem_euclid(5) as usize])
}

fn column() -> gtk::Box {
    gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(8).css_classes(["setting"]).build()
}

fn note(words: &str) -> gtk::Label {
    label(words, &["small", "muted"])
}

/// A row that opens something. `key` finds it again after the page was drawn anew.
fn opens(key: &str, name: &str, under: &str, value: &str, act: impl Fn(&gtk::Button) + 'static) -> gtk::Button {
    let b = gtk::Button::builder().name(key).child(&value_line(name, under, &gtk::Label::new(Some(value)), false)).css_classes(["row"]).build();
    b.connect_clicked(act);
    b
}

fn picks(key: &str, name: &str, value: &str, act: impl Fn(&gtk::Button) + 'static) -> gtk::Button {
    let b = gtk::Button::builder().name(key).child(&value_line(name, "", &gtk::Label::new(Some(value)), true)).css_classes(["row"]).build();
    b.connect_clicked(act);
    b
}

fn says(name: &str, under: &str, value: &str) -> gtk::Box {
    let words = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(2).hexpand(true).valign(gtk::Align::Center).build();
    words.append(&label(name, &[]));
    if !under.is_empty() {
        words.append(&note(under));
    }
    let line = gtk::Box::builder().spacing(12).css_classes(["setting"]).build();
    line.append(&words);
    if !value.is_empty() {
        line.append(&gtk::Label::builder().label(value).ellipsize(gtk::pango::EllipsizeMode::End).css_classes(["dim"]).build());
    }
    line
}

fn entry(text: &str, hint: &str) -> gtk::Entry {
    gtk::Entry::builder().text(text).placeholder_text(hint).hexpand(true).css_classes(["field"]).build()
}

pub(super) fn named(root: &gtk::Widget, name: &str) -> Option<gtk::Widget> {
    if root.widget_name() == name {
        return Some(root.clone());
    }
    let mut child = root.first_child();
    while let Some(c) = child {
        if let Some(found) = named(&c, name) {
            return Some(found);
        }
        child = c.next_sibling();
    }
    None
}

impl ProfilesPage {
    pub fn new() -> ProfilesPage {
        let back = icons::button("back", "Back (Esc)");
        let title = gtk::Label::builder().css_classes(["title"]).ellipsize(gtk::pango::EllipsizeMode::End).build();
        let header = adw::HeaderBar::builder().title_widget(&title).build();
        header.pack_start(&back);
        let list = gtk::Box::builder().orientation(gtk::Orientation::Vertical).margin_top(16).margin_bottom(32).margin_start(16).margin_end(16).spacing(12).build();
        let clamp = adw::Clamp::builder().unit(adw::LengthUnit::Px).maximum_size(WIDEST).tightening_threshold(WIDEST).child(&list).build();
        let scroller = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).child(&clamp).build();
        super::rubber::band(&scroller);
        let root = adw::ToolbarView::new();
        root.add_top_bar(&header);
        root.set_content(Some(&scroller));
        ProfilesPage {
            root,
            back,
            title,
            list,
            scroller,
            way: RefCell::default(),
            data: RefCell::default(),
            editing: RefCell::default(),
            problem: RefCell::default(),
            busy: Cell::new(false),
            turn: Cell::new(0),
            live_open: RefCell::default(),
            from_chat: Cell::new(false),
        }
    }

    pub fn at(&self) -> Option<At> {
        self.way.borrow().last().cloned()
    }

    /// Nothing of the last server stays.
    pub fn forget(&self) {
        self.way.take();
        self.data.take();
        self.editing.take();
        self.problem.take();
        self.busy.set(false);
        self.live_open.take();
        self.from_chat.set(false);
        self.turn.set(self.turn.get() + 1);
    }

    fn profile(&self, id: &str) -> Option<Details> {
        self.data.borrow().profiles.iter().flatten().find(|p| p.id == id).cloned()
    }

    pub(super) fn edits(&self, what: &str) -> bool {
        *self.editing.borrow() == what
    }

    /// The next page is opened from the chat, so that Back leads there.
    pub(super) fn start_from_chat(&self) {
        self.way.take();
        self.from_chat.set(true);
    }

    pub(super) fn leads_to_chat(&self) -> bool {
        self.from_chat.replace(false)
    }

    /// The live cards of a profile. `None`: not known yet.
    pub(super) fn lives(&self, profile: &str) -> Option<Vec<Widget>> {
        self.data.borrow().lives.get(profile).cloned()
    }

    pub(super) fn live_open(&self, id: &str) -> bool {
        self.live_open.borrow().as_deref() == Some(id)
    }

    pub(super) fn turn_live(&self, id: &str) {
        self.editing.take();
        let open = self.live_open(id);
        self.live_open.replace((!open).then(|| id.to_owned()));
    }

    pub(super) fn has_problem(&self) -> bool {
        self.problem.borrow().is_some()
    }
}

/// What the app is made of. The full texts of Hearth's and Mermaid's come with the package.
fn links_to(source: &str) -> impl Fn(&gtk::Button) + 'static {
    let source = source.to_owned();
    move |b| {
        let window = b.root().and_downcast::<gtk::Window>();
        gtk::UriLauncher::new(&source).launch(window.as_ref(), gtk::gio::Cancellable::NONE, |_| {});
    }
}

/// One of [`licenses::all`]: where it is from, and its texts.
fn draw_license(groups: &Columns, at: usize) -> String {
    let Some(l) = licenses::all().get(at) else { return "Licenses".to_owned() };
    let g = plain();
    // The terms can be long, so they stand under their name.
    g.append(&says("License", &l.license, ""));
    if !l.version.is_empty() {
        g.append(&says("Version", "", &l.version));
    }
    g.append(&opens("source", "Source", l.source.trim_start_matches("https://"), "", links_to(&l.source)));
    groups.append(&g);
    for text in &l.texts {
        let g = plain();
        let words = note(text);
        words.set_selectable(true);
        let into = column();
        into.append(&words);
        g.append(&into);
        groups.append(&g);
    }
    l.name.clone()
}

impl App {
    fn draw_licenses(self: &Rc<Self>, groups: &Columns) -> String {
        let row = |at: usize, l: &licenses::Library, under: &str| opens(&format!("license-{at}"), &l.name, under, "", self.goes(At::License(at)));
        let all = licenses::all();
        let g = plain();
        all.iter().take(2).enumerate().for_each(|(at, l)| g.append(&row(at, l, &l.license)));
        g.append(&says("GTK and libadwaita", "LGPL 2.1 or later · part of your system", ""));
        g.append(&says("WebKitGTK", "LGPL and BSD · part of your system", ""));
        groups.append(&g);
        let rust = Group::new("Libraries");
        all.iter().enumerate().skip(2).for_each(|(at, l)| rust.body.append(&row(at, l, &l.license)));
        groups.append(&rust.root);
        "Licenses".to_owned()
    }

    pub fn open_profiles(self: &Rc<Self>, at: At) {
        let page = &self.settings.profiles;
        page.way.borrow_mut().push(at);
        self.turned();
        page.back.grab_focus();
        self.read_profiles();
    }

    /// Another of the pages is shown: nothing of the last one is open, and it starts at its top.
    fn turned(self: &Rc<Self>) {
        let page = &self.settings.profiles;
        page.editing.take();
        page.problem.take();
        self.draw_profiles();
        page.scroller.vadjustment().set_value(0.0);
        self.settings.show_page("profiles");
    }

    /// One step back. False when that leads to Settings.
    pub(super) fn profiles_back(self: &Rc<Self>) -> bool {
        let page = &self.settings.profiles;
        if !page.editing.borrow().is_empty() {
            page.editing.take();
            self.draw_profiles();
            return true;
        }
        page.way.borrow_mut().pop();
        if page.at().is_none() {
            return false;
        }
        self.turned();
        page.back.grab_focus();
        self.read_profiles();
        true
    }

    fn edit_profile(self: &Rc<Self>, what: &str) {
        let page = &self.settings.profiles;
        page.editing.replace(what.to_owned());
        page.problem.take();
        self.draw_profiles();
        if let Some(w) = named(page.list.upcast_ref(), "typed") {
            w.grab_focus();
        }
    }

    /// Calls the server. What is said wrong stands on the page.
    fn ask_server<T: Send + 'static, F: std::future::Future<Output = Result<T, ApiError>> + Send + 'static>(self: &Rc<Self>, call: impl FnOnce(Api) -> F + Send + 'static, done: Done<Result<T, ApiError>>) {
        let Some(api) = self.session.borrow().as_ref().map(|s| s.api.clone()) else { return };
        let (app, generation) = (self.clone(), self.generation());
        glib::spawn_future_local(async move {
            let got = rt::net(async move { call(api).await }).await;
            if app.generation() == generation {
                done(&app, got);
            }
        });
    }

    fn read_one<T: Send + 'static, F: std::future::Future<Output = Result<T, ApiError>> + Send + 'static>(self: &Rc<Self>, call: impl FnOnce(Api) -> F + Send + 'static, put: impl FnOnce(&mut Data, T) + 'static) {
        let turn = self.settings.profiles.turn.get();
        self.ask_server(
            call,
            Box::new(move |app, got| {
                let page = &app.settings.profiles;
                if page.turn.get() != turn {
                    return;
                }
                match got {
                    Ok(v) => put(&mut page.data.borrow_mut(), v),
                    Err(e) => {
                        page.problem.replace(Some(e.plain()));
                    }
                }
                if page.editing.borrow().is_empty() {
                    app.draw_profiles();
                }
            }),
        );
    }

    pub(super) fn try_profiles_again(self: &Rc<Self>) {
        self.settings.profiles.problem.take();
        self.draw_profiles();
        self.read_profiles();
    }

    /// Reads what the open page shows.
    pub(super) fn read_profiles(self: &Rc<Self>) {
        let Some(at) = self.settings.profiles.at() else { return };
        self.read_one(|api| async move { api.profile_details().await }, |d, v| d.profiles = Some(v));
        match at {
            At::Profile(id) | At::Model(id) | At::Claude(id) => {
                let (of, to) = (id.clone(), id.clone());
                self.read_one(
                    move |api| async move { api.profile_access(&of, true).await },
                    move |d, v| {
                        d.access.insert(to, v);
                    },
                );
                let to = id.clone();
                self.read_one(
                    move |api| async move { api.models_for_profile(&id).await },
                    move |d, v| {
                        d.models.insert(to, v);
                    },
                );
            }
            At::Live(id) => {
                let to = id.clone();
                self.read_one(
                    move |api| async move { api.widgets(&id).await },
                    move |d, v| {
                        d.lives.insert(to, v);
                    },
                );
            }
            At::Providers | At::Provider(_) => self.read_one(|api| async move { api.sources().await }, |d, v| d.sources = Some(v)),
            At::Server => self.read_one(|api| async move { api.server_details().await }, |d, v| d.server = Some(v)),
            _ => {}
        }
    }

    /// Changes something on the server, then reads the page again. `after` is for one that worked.
    pub(super) fn change_server<T: Send + 'static, F: std::future::Future<Output = Result<T, ApiError>> + Send + 'static>(self: &Rc<Self>, call: impl FnOnce(Api) -> F + Send + 'static, after: impl FnOnce(&Rc<App>, T) + 'static) {
        let page = &self.settings.profiles;
        if page.busy.replace(true) {
            return;
        }
        page.turn.set(page.turn.get() + 1);
        page.problem.take();
        self.ask_server(
            call,
            Box::new(move |app, got| {
                let page = &app.settings.profiles;
                page.busy.set(false);
                match got {
                    Ok(v) => {
                        page.editing.take();
                        after(app, v);
                    }
                    Err(e) => {
                        page.problem.replace(Some(format!("Nothing was changed. {}", e.plain())));
                    }
                }
                if page.editing.borrow().is_empty() {
                    app.draw_profiles();
                } else {
                    app.say_problem();
                }
                app.read_profiles();
                // The menu, the picker and the notices use the profiles too.
                app.request_refresh(app.generation());
                app.read_providers();
            }),
        );
    }

    fn change_this(self: &Rc<Self>, id: &str, change: Value) {
        let id = id.to_owned();
        self.change_server(move |api| async move { api.change_profile(&id, change).await }, |_, _| {});
    }

    /// The problem, over a page that is being typed in.
    fn say_problem(&self) {
        let page = &self.settings.profiles;
        if let (Some(w), Some(p)) = (named(page.list.upcast_ref(), "problem").and_downcast::<gtk::Label>(), page.problem.borrow().as_ref()) {
            w.set_label(p);
            w.set_visible(true);
        }
    }

    pub(super) fn draw_profiles(self: &Rc<Self>) {
        let page = &self.settings.profiles;
        let Some(at) = page.at() else { return };
        let held = page.root.root().and_then(|r| r.focus()).filter(|f| f.is_ancestor(&page.list)).map(|f| f.widget_name().to_string());
        let place = page.scroller.vadjustment().value();
        clear(&page.list);
        let problem = label("", &["error-text"]);
        problem.set_widget_name("problem");
        problem.set_visible(false);
        let over = standing();
        over.append(&problem);
        problem.bind_property("visible", &over, "visible").sync_create().build();
        page.list.append(&over);
        self.say_problem();
        let left = match &at {
            At::Profile(id) => 2 + usize::from(page.data.borrow().access.get(id).is_some_and(|a| !a.logins.is_empty())),
            At::Model(_) | At::Claude(_) => 2,
            _ => 1,
        };
        let groups = Columns::new(left);
        let title = match &at {
            At::Profiles => self.draw_all_profiles(&groups),
            At::Profile(id) => self.draw_profile(&groups, id),
            At::Model(id) => self.draw_default_model(&groups, id),
            At::Live(id) => self.draw_live(&groups, id),
            At::Claude(id) => self.draw_claude(&groups, id),
            At::Providers => self.draw_providers(&groups),
            At::Provider(id) => self.draw_provider(&groups, id),
            At::AddProvider => self.draw_add_provider(&groups),
            At::Server => self.draw_server(&groups),
            At::Licenses => self.draw_licenses(&groups),
            At::License(at) => draw_license(&groups, *at),
        };
        page.title.set_label(&title);
        page.list.append(&groups);
        page.scroller.vadjustment().set_value(place);
        if let Some(w) = held.and_then(|name| named(page.list.upcast_ref(), &name)) {
            w.grab_focus();
        }
    }

    /// Save and Cancel under something that is typed; Enter saves too.
    fn form(self: &Rc<Self>, into: &gtk::Box, fields: &[gtk::Entry], save: &str, act: impl Fn(&Rc<App>, Vec<String>) + 'static) {
        let act = Rc::new(act);
        let go: Rc<dyn Fn()> = {
            let (app, fields) = (Rc::downgrade(self), fields.iter().map(|f| f.downgrade()).collect::<Vec<_>>());
            Rc::new(move || {
                if let Some(app) = app.upgrade() {
                    act(&app, fields.iter().filter_map(|f| f.upgrade()).map(|f| f.text().to_string()).collect());
                }
            })
        };
        for (i, f) in fields.iter().enumerate() {
            if i == 0 {
                f.set_widget_name("typed");
            }
            into.append(f);
            let go = go.clone();
            f.connect_activate(move |_| go());
        }
        let ends = gtk::Box::builder().spacing(8).build();
        let ok = pill(save, true);
        ok.connect_clicked(move |_| go());
        ends.append(&ok);
        ends.append(&self.cancel());
        into.append(&ends);
    }

    pub(super) fn cancel(self: &Rc<Self>) -> gtk::Button {
        let (b, app) = (pill("Cancel", false), Rc::downgrade(self));
        b.connect_clicked(move |_| {
            if let Some(app) = app.upgrade() {
                app.edit_profile("");
            }
        });
        b
    }

    /// What asks before it deletes: the row, then the words with the button.
    fn deletes(self: &Rc<Self>, groups: &Columns, name: &str, words: &str, act: impl Fn(&Rc<App>) + 'static) {
        let group = plain();
        if self.settings.profiles.edits("delete") {
            let b = column();
            b.append(&label(&format!("{name}?"), &[]));
            b.append(&label(words, &["small", "dim"]));
            let ends = gtk::Box::builder().spacing(8).build();
            let yes = pill("Delete", true);
            asleep_at_first(&yes);
            let app = Rc::downgrade(self);
            yes.connect_clicked(move |_| app.upgrade().iter().for_each(&act));
            ends.append(&yes);
            ends.append(&self.cancel());
            b.append(&ends);
            group.append(&b);
        } else {
            let b = gtk::Button::builder().name("delete").child(&label(name, &["error-text"])).css_classes(["row"]).build();
            b.connect_clicked(self.edits_on("delete"));
            group.append(&b);
        }
        groups.append(&group);
    }

    pub(super) fn edits_on(self: &Rc<Self>, what: &str) -> impl Fn(&gtk::Button) + 'static {
        let (app, what) = (Rc::downgrade(self), what.to_owned());
        move |_| app.upgrade().iter().for_each(|app| app.edit_profile(&what))
    }

    fn goes(self: &Rc<Self>, at: At) -> impl Fn(&gtk::Button) + 'static {
        let app = Rc::downgrade(self);
        move |_| app.upgrade().iter().for_each(|app| app.open_profiles(at.clone()))
    }

    /// A row that turns into a field.
    fn typed_row(self: &Rc<Self>, body: &gtk::Box, name: &str, value: &str, act: impl Fn(&Rc<App>, String) + 'static) {
        if !self.settings.profiles.edits(name) {
            body.append(&opens(name, name, "", value, self.edits_on(name)));
            return;
        }
        let b = column();
        b.append(&label(name, &["field-label"]));
        self.form(&b, &[entry(value, "")], "Save", move |app, typed| {
            let new = typed[0].trim();
            if !new.is_empty() {
                act(app, new.to_owned());
            }
        });
        body.append(&b);
    }

    // ---- the pages

    fn draw_all_profiles(self: &Rc<Self>, groups: &Columns) -> String {
        let page = &self.settings.profiles;
        let data = page.data.borrow().clone();
        let group = plain();
        for p in data.profiles.iter().flatten() {
            let model = p.model.as_ref().map_or("Server default model".to_owned(), |m| if m.name.is_empty() { m.id.clone() } else { m.name.clone() });
            group.append(&opens(&p.id, &p.name, &model, if p.active { "Active" } else { "" }, self.goes(At::Profile(p.id.clone()))));
        }
        if data.profiles.is_none() {
            group.append(&says("Loading", "", ""));
        }
        groups.append(&group);
        let more = plain();
        if page.edits("new") {
            let b = column();
            b.append(&label("New profile", &["field-label"]));
            let picked = Rc::new(Cell::new(0usize));
            let chips = gtk::Box::builder().spacing(6).build();
            let all: Vec<gtk::Button> = rules::TEMPLATES.iter().map(|(_, name)| gtk::Button::builder().label(*name).css_classes(["chip"]).build()).collect();
            all[0].add_css_class("on");
            for (i, chip) in all.iter().enumerate() {
                let (picked, others) = (picked.clone(), all.iter().map(|c| c.downgrade()).collect::<Vec<_>>());
                chip.connect_clicked(move |chip| {
                    others.iter().filter_map(|c| c.upgrade()).for_each(|c| c.remove_css_class("on"));
                    chip.add_css_class("on");
                    picked.set(i);
                });
                chips.append(chip);
            }
            b.append(&chips);
            self.form(&b, &[entry("", "Profile name")], "Add", move |app, typed| {
                let (name, template) = (typed[0].trim().to_owned(), rules::TEMPLATES[picked.get()].0);
                if !name.is_empty() {
                    app.change_server(move |api| async move { api.create_profile(&name, template).await }, |_, _| {});
                }
            });
            more.append(&b);
        } else {
            more.append(&opens("new", "Add profile", "", "", self.edits_on("new")));
        }
        groups.append(&more);
        "Profiles".to_owned()
    }

    fn draw_profile(self: &Rc<Self>, groups: &Columns, id: &str) -> String {
        let page = &self.settings.profiles;
        let Some(p) = page.profile(id) else {
            groups.append(&label(if page.data.borrow().profiles.is_none() { "Loading" } else { "This profile is no longer there." }, &["dim"]));
            return "Profile".to_owned();
        };
        let own = Group::new("Profile");
        let of = id.to_owned();
        self.typed_row(&own.body, "Name", &p.name, move |app, name| app.change_this(&of, json!({ "name": name })));
        {
            let settings = super::current_settings();
            let chosen = settings.profile_accent(id);
            let shown = chosen.or_else(|| default_accent(id, &p.template));
            let color = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(8).build();
            color.append(&label("Color", &[]));
            let swatches = gtk::Box::builder().spacing(5).build();
            for (name, _, _) in style::ACCENTS {
                let b = gtk::Button::builder().tooltip_text(name).build();
                b.add_css_class("swatch");
                b.add_css_class(&name.to_lowercase());
                if shown == Some(name) {
                    b.add_css_class("on");
                }
                let (app, id, name) = (Rc::downgrade(self), id.to_owned(), name);
                b.connect_clicked(move |_| app.upgrade().iter().for_each(|app| app.set_profile_accent(&id, Some(name))));
                swatches.append(&b);
            }
            color.append(&swatches);
            if chosen.is_some() {
                let back = gtk::Button::builder().label("Default color").css_classes(["chip"]).build();
                let (app, id) = (Rc::downgrade(self), id.to_owned());
                back.connect_clicked(move |_| app.upgrade().iter().for_each(|app| app.set_profile_accent(&id, None)));
                color.append(&back);
            }
            own.body.append(&color);
        }
        let (app, of, name) = (Rc::downgrade(self), id.to_owned(), p.name.clone());
        own.body.append(&opens("instructions", "Instructions", "Read at the start of every chat", "", move |_| app.upgrade().iter().for_each(|app| app.open_instructions(&of, &name))));
        if self.features().widgets {
            own.body.append(&opens("live", live::TITLE, "", "", self.goes(At::Live(id.to_owned()))));
        }
        groups.append(&own.root);
        self.draw_access(groups, &p);

        let tools = Group::new("Permissions");
        for (key, name) in rules::TOOLS {
            let level = p.levels.get(key).map_or("allow", String::as_str);
            let shown = rules::LEVELS.iter().find(|l| l.0 == level).map_or(level, |l| l.1);
            let (app, id, level) = (Rc::downgrade(self), id.to_owned(), level.to_owned());
            tools.body.append(&picks(key, name, shown, move |b| {
                let (app, id) = (app.clone(), id.clone());
                choices(b, rules::LEVELS.iter().map(|l| (label(l.1, &[]).upcast(), l.0 == level)).collect(), move |i| {
                    app.upgrade().iter().for_each(|app| app.change_this(&id, json!({"permissionLevels": { key: rules::LEVELS[i].0 }})));
                });
            }));
        }
        if p.shell != "off" {
            let shown = rules::REACH.iter().find(|r| r.0 == p.shell).map_or(p.shell.as_str(), |r| r.1);
            let (app, id, now) = (Rc::downgrade(self), id.to_owned(), p.shell.clone());
            tools.body.append(&picks("reach", "Shell reach", shown, move |b| {
                let (app, id) = (app.clone(), id.clone());
                choices(b, rules::REACH.iter().map(|r| (label(r.1, &[]).upcast(), r.0 == now)).collect(), move |i| {
                    app.upgrade().iter().for_each(|app| app.change_this(&id, json!({"permissions": { "shell": rules::REACH[i].0 }})));
                });
            }));
        }
        groups.append(&tools.root);

        let folders = Group::new("Knowledge folders");
        for (i, dir) in p.folders.iter().enumerate() {
            let line = says(dir, "", "");
            let gone = icons::button("close", "Remove folder");
            let (app, id, rest) = (Rc::downgrade(self), id.to_owned(), p.folders.iter().enumerate().filter(|(j, _)| *j != i).map(|(_, d)| d.clone()).collect::<Vec<_>>());
            gone.connect_clicked(move |_| app.upgrade().iter().for_each(|app| app.change_this(&id, json!({ "knowledgeDirs": rest }))));
            line.append(&gone);
            folders.body.append(&line);
        }
        if page.edits("folder") {
            let b = column();
            let (id, all) = (id.to_owned(), p.folders.clone());
            self.form(&b, &[entry("", "/path/on/the/server")], "Add", move |app, typed| {
                let dir = typed[0].trim().to_owned();
                if !dir.is_empty() {
                    app.change_this(&id, json!({ "knowledgeDirs": all.iter().cloned().chain([dir]).collect::<Vec<_>>() }));
                }
            });
            folders.body.append(&b);
        } else {
            folders.body.append(&opens("folder", "Add folder", "", "", self.edits_on("folder")));
        }
        groups.append(&folders.root);

        let told = Group::new("Notifications");
        let line = says("Notify for this profile", "", "");
        let on = super::controls::named_switch("Notify for this profile", p.notes.enabled);
        on.set_widget_name("notify");
        on.set_valign(gtk::Align::Center);
        let (app, of) = (Rc::downgrade(self), id.to_owned());
        on.connect_active_notify(move |s| app.upgrade().iter().for_each(|app| app.change_this(&of, json!({"notifications": { "enabled": s.is_active() }}))));
        line.append(&on);
        told.body.append(&line);
        if page.edits("quiet") {
            let b = column();
            b.append(&label("Quiet hours", &["field-label"]));
            b.append(&note("Leave it empty for none. Reminders still make a sound."));
            let now = p.notes.quiet.as_ref().map(|_| p.quiet_line()).unwrap_or_default();
            let id = id.to_owned();
            self.form(&b, &[entry(&now, "10 PM to 7 AM")], "Save", move |app, typed| match rules::read_quiet(&typed[0]) {
                Some(q) => app.change_this(&id, json!({"notifications": { "quietHours": q.map(|(from, to)| json!({ "from": from, "to": to })) }})),
                None => {
                    app.settings.profiles.problem.replace(Some("Write the quiet hours like “10 PM to 7 AM”.".to_owned()));
                    app.say_problem();
                }
            });
            told.body.append(&b);
        } else {
            told.body.append(&opens("quiet", "Quiet hours", if p.notes.quiet.is_some() { "Reminders still make a sound" } else { "" }, &p.quiet_line(), self.edits_on("quiet")));
        }
        groups.append(&told.root);
        if p.can_go() {
            let id = id.to_owned();
            self.deletes(groups, &format!("Delete {}", p.name), rules::DELETE_PROFILE, move |app| {
                let id = id.clone();
                let next = app.settings.profiles.data.borrow().profiles.iter().flatten().find(|p| p.id != id).map(|p| p.id.clone());
                let gone = id.clone();
                app.change_server(
                    move |api| async move { api.delete_profile(&id).await },
                    move |app, ()| {
                        if let Some(next) = next.filter(|_| app.shows_profile(&gone)) {
                            app.switch_profile(&next);
                        }
                        app.profiles_back();
                    },
                );
            });
        }
        p.name
    }

    /// Models and logins: what the profile may use.
    fn draw_access(self: &Rc<Self>, groups: &Columns, p: &Details) {
        let page = &self.settings.profiles;
        let (access, listed) = (page.data.borrow().access.get(&p.id).cloned(), page.data.borrow().models.get(&p.id).cloned().unwrap_or_default());
        let info = p.model.as_ref().and_then(|m| listed.iter().find(|i| i.model_ref().same(m)));
        let model = p.model.as_ref().map(|m| info.map_or(if m.name.is_empty() { m.id.clone() } else { m.name.clone() }, |i| i.label().to_owned()));
        let group = Group::new("Models and logins");
        group.body.append(&opens("model", "New chats start with", model.as_deref().unwrap_or("Server default"), "", self.goes(At::Model(p.id.clone()))));
        if access.as_ref().is_some_and(|a| a.blocked) {
            let b = column();
            b.append(&label(&rules::blocked_default(model.as_deref().unwrap_or("")), &["error-text"]));
            group.body.append(&b);
        }
        let levels: Vec<String> = info.map(|i| i.thinking_levels.clone()).unwrap_or_default();
        if !levels.is_empty() {
            let shown = p.thinking.as_ref().map_or("Server default".to_owned(), |t| effort_label(t));
            let (app, id, now) = (Rc::downgrade(self), p.id.clone(), p.thinking.clone());
            group.body.append(&picks("thinking", "Thinking", &shown, move |b| {
                let (app, id, levels) = (app.clone(), id.clone(), levels.clone());
                let rows = std::iter::once(("Server default".to_owned(), now.is_none())).chain(levels.iter().map(|l| (effort_label(l), now.as_ref() == Some(l))));
                choices(b, rows.map(|(t, on)| (label(&t, &[]).upcast(), on)).collect(), move |i| {
                    app.upgrade().iter().for_each(|app| app.change_this(&id, json!({ "thinking": i.checked_sub(1).map(|i| levels[i].clone()) })));
                });
            }));
        }
        let (now, offset) = clock();
        for one in access.iter().flat_map(|a| &a.providers) {
            group.body.append(&self.provider_row(p, one, now, offset));
        }
        if access.is_none() {
            group.body.append(&says("Providers", "", "Loading"));
        }
        group.body.append(&opens("add", "Add a provider", "", "", self.goes(At::AddProvider)));
        let foot = column();
        foot.append(&note(rules::FOOT));
        group.body.append(&foot);
        groups.append(&group.root);
        if let Some(a) = access.filter(|a| !a.logins.is_empty()) {
            let logins = Group::new("Logins");
            a.logins.iter().for_each(|l| logins.body.append(&says(&l.name, &l.note(), l.line())));
            groups.append(&logins.root);
        }
    }

    /// The name opens the provider, the switch is the profile's own.
    fn provider_row(self: &Rc<Self>, p: &Details, one: &Provider, now: i64, offset: i64) -> gtk::Box {
        let (words, wrong) = one.line(&p.name, now, offset);
        let inside = value_line(&one.name, "", &gtk::Label::new(None), false);
        let under = label(&words, &["small", if wrong { "accent-text" } else { "muted" }]);
        inside.first_child().and_downcast::<gtk::Box>().iter().for_each(|b| b.append(&under));
        let to = if one.claude { At::Claude(p.id.clone()) } else { At::Provider(one.id.clone()) };
        // The mark is at the end of the row, behind the switch, as in the other lists.
        let mark = inside.last_child();
        mark.iter().for_each(|m| inside.remove(m));
        let open = gtk::Button::builder().name(format!("open-{}", one.id)).child(&inside).hexpand(true).css_classes(["row"]).build();
        open.connect_clicked(self.goes(to));
        let line = gtk::Box::builder().spacing(4).css_classes(["with-switch"]).build();
        line.append(&open);
        line.append(&self.provider_switch(p, one));
        if let Some(mark) = mark {
            mark.set_margin_end(12);
            let press = gtk::GestureClick::new();
            press.connect_released(move |_, _, _, _| open.emit_clicked());
            mark.add_controller(press);
            line.append(&mark);
        }
        line
    }

    fn provider_switch(self: &Rc<Self>, p: &Details, one: &Provider) -> gtk::Switch {
        let s = super::controls::named_switch(&format!("Use {} in {}", one.name, p.name), one.on);
        s.set_widget_name(&format!("switch-{}", one.id));
        s.set_valign(gtk::Align::Center);
        s.set_margin_end(8);
        s.set_sensitive(one.can_switch());
        let (app, id, name, profile) = (Rc::downgrade(self), one.id.clone(), one.name.clone(), p.clone());
        s.connect_active_notify(move |s| {
            let Some(app) = app.upgrade() else { return };
            let (on, of, provider, name, shown) = (s.is_active(), profile.id.clone(), id.clone(), name.clone(), profile.clone());
            app.change_server(move |api| async move { api.switch_provider(&of, &provider, on).await }, {
                let id = id.clone();
                move |app, access: Access| {
                    if !on {
                        app.say_at_bottom(&rules::switched_off(&name, &shown.name, access.chats.get(&id).copied().unwrap_or(0)), false);
                    } else {
                        app.chat_gone.root.set_visible(false);
                    }
                    app.settings.profiles.data.borrow_mut().access.insert(shown.id.clone(), access);
                    let open = app.session.borrow().as_ref().and_then(|s| s.open_id.clone());
                    open.iter().for_each(|id| app.load_models(id));
                }
            });
        });
        s
    }

    fn draw_default_model(self: &Rc<Self>, groups: &Columns, id: &str) -> String {
        let page = &self.settings.profiles;
        let (Some(p), data) = (page.profile(id), page.data.borrow().clone()) else { return "New chats start with".to_owned() };
        let names = self.session.borrow().as_ref().map(|s| s.providers.clone()).unwrap_or_default();
        let choose = |m: Option<ModelRef>| {
            let (app, id) = (Rc::downgrade(self), id.to_owned());
            move |_: &gtk::Button| {
                let Some(app) = app.upgrade() else { return };
                let (id, change) = (id.clone(), rules::default_model(m.as_ref()));
                app.change_server(
                    move |api| async move { api.change_profile(&id, change).await },
                    |app, _| {
                        app.profiles_back();
                    },
                );
            }
        };
        let row = |key: &str, name: &str, under: &str, on: bool| {
            let b = opens(key, name, under, "", |_| {});
            if let Some(end) = b.child().and_then(|c| c.last_child()).and_downcast::<gtk::Image>() {
                icons::set(&end, "check");
                end.remove_css_class("chevron");
                end.add_css_class("accent-text");
                end.set_visible(on);
            }
            b
        };
        let first = plain();
        let own = row("default", "Server default", "The server picks the model", p.model.is_none());
        own.connect_clicked(choose(None));
        first.append(&own);
        groups.append(&first);
        let Some(listed) = data.models.get(id) else {
            groups.append(&label("Loading", &["dim"]));
            return "New chats start with".to_owned();
        };
        let mut group: Option<Group> = None;
        for r in models::rows(listed, &names, &[], "") {
            match r {
                PickRow::Head(t) => {
                    let g = Group::new(&t);
                    groups.append(&g.root);
                    group = Some(g);
                }
                PickRow::Model(m) if m.usable => {
                    let b = row(&models::key(&m.model_ref()), m.label(), &m.description, p.model.as_ref().is_some_and(|d| d.same(&m.model_ref())));
                    b.connect_clicked(choose(Some(m.model_ref())));
                    group.iter().for_each(|g| g.body.append(&b));
                }
                _ => {}
            }
        }
        "New chats start with".to_owned()
    }

    fn draw_claude(self: &Rc<Self>, groups: &Columns, id: &str) -> String {
        let page = &self.settings.profiles;
        let found = page.data.borrow().access.get(id).and_then(|a| a.providers.iter().find(|p| p.claude).cloned());
        let (Some(p), Some(c)) = (page.profile(id), found) else {
            groups.append(&label(if page.data.borrow().access.contains_key(id) { "Claude isn’t on this server." } else { "Loading" }, &["dim"]));
            return "Claude".to_owned();
        };
        let (now, offset) = clock();
        let use_it = plain();
        let line = says(&format!("Use in {}", p.name), "Claude models show in its chats", "");
        let s = self.provider_switch(&p, &c);
        s.set_margin_end(0);
        line.append(&s);
        use_it.append(&line);
        groups.append(&use_it);
        let account = Group::new("Account");
        let a = &c.account;
        if c.status == "unavailable" {
            account.body.append(&says("Claude", if c.message.is_empty() { "Not installed on the server" } else { &c.message }, ""));
        } else if a.signed_in && c.status != "not_signed_in" {
            let plan = a.plan.as_ref().map_or("Yes".to_owned(), |p| format!("{}{} plan", p[..p.chars().next().map_or(0, char::len_utf8)].to_uppercase(), &p[p.chars().next().map_or(0, char::len_utf8)..]));
            account.body.append(&says("Signed in", "", &plan));
            if let Some(at) = a.expires {
                account.body.append(&says("Sign-in ends", "", &rules::ends(at, now, offset)));
            }
        } else {
            account.body.append(&says("Not signed in", if c.sign_in.is_empty() { rules::NO_SIGN_IN } else { &c.sign_in }, ""));
        }
        let foot = column();
        foot.append(&note(rules::CLAUDE_FOOT));
        account.body.append(&foot);
        groups.append(&account.root);
        if self.features().connectors {
            let g = plain();
            let (app, of) = (Rc::downgrade(self), id.to_owned());
            g.append(&opens("connectors", "Connectors", "What Claude can reach in this profile’s chats", "", move |_| app.upgrade().iter().for_each(|app| app.connectors_of(&of))));
            groups.append(&g);
        }
        let limits: Vec<(&str, &Limit)> = [("This week", &a.week), ("These 5 hours", &a.hours)].into_iter().filter_map(|(t, l)| Some((t, l.as_ref()?))).collect();
        if !limits.is_empty() {
            let g = Group::new("Limits");
            for (title, l) in limits {
                let b = column();
                let head = gtk::Box::builder().spacing(12).build();
                let name = label(title, &[]);
                name.set_hexpand(true);
                head.append(&name);
                head.append(&label(&l.used_line(), &["dim"]));
                b.append(&head);
                if let Some(n) = l.used {
                    b.append(&gtk::ProgressBar::builder().fraction(n as f64 / 100.0).css_classes(["limit"]).accessible_role(gtk::AccessibleRole::Presentation).build());
                }
                if let Some(t) = l.resets_line(offset) {
                    b.append(&note(&t));
                }
                g.body.append(&b);
            }
            groups.append(&g.root);
        }
        "Claude".to_owned()
    }

    fn draw_providers(self: &Rc<Self>, groups: &Columns) -> String {
        let sources = self.settings.profiles.data.borrow().sources.clone();
        let group = plain();
        match &sources {
            None => group.append(&says("Loading", "", "")),
            Some(all) if all.is_empty() => group.append(&says("No providers on this server", "", "")),
            Some(all) => all.iter().for_each(|s| group.append(&opens(&s.id, &s.name, &s.models_line(), &s.status_line(), self.goes(At::Provider(s.id.clone()))))),
        }
        groups.append(&group);
        let more = plain();
        more.append(&opens("add", "Add a provider", "", "", self.goes(At::AddProvider)));
        groups.append(&more);
        "Providers".to_owned()
    }

    fn change_source(self: &Rc<Self>, id: &str, change: Value) {
        let id = id.to_owned();
        self.change_server(move |api| async move { api.change_source(&id, change).await }, |_, ()| {});
    }

    fn draw_provider(self: &Rc<Self>, groups: &Columns, id: &str) -> String {
        let page = &self.settings.profiles;
        let sources = page.data.borrow().sources.clone();
        let Some(s) = sources.iter().flatten().find(|s| s.id == id).cloned() else {
            groups.append(&label(if sources.is_none() { "Loading" } else { "This provider is no longer there." }, &["dim"]));
            return "Provider".to_owned();
        };
        let first = plain();
        first.append(&says("Status", "", &s.status_line()));
        first.append(&says("Models", "", &s.models.to_string()));
        let line = says("Use on this server", "Off here is off in every profile", "");
        let on = super::controls::named_switch("Use on this server", s.on);
        on.set_widget_name("on");
        on.set_valign(gtk::Align::Center);
        let (app, of) = (Rc::downgrade(self), id.to_owned());
        on.connect_active_notify(move |b| app.upgrade().iter().for_each(|app| app.change_source(&of, json!({ "enabled": b.is_active() }))));
        line.append(&on);
        first.append(&line);
        groups.append(&first);

        let how = Group::new("Connection");
        if s.builtin {
            if !s.url.is_empty() {
                how.body.append(&says("Address", "", &s.url));
            }
        } else {
            let of = id.to_owned();
            self.typed_row(&how.body, "Name", &s.name, move |app, v| app.change_source(&of, json!({ "name": v })));
            let of = id.to_owned();
            self.typed_row(&how.body, "Address", &s.url, move |app, v| app.change_source(&of, json!({ "baseUrl": v })));
        }
        if page.edits("key") {
            let b = column();
            b.append(&label("API key", &["field-label"]));
            b.append(&note(rules::KEY_HELP));
            let of = id.to_owned();
            let field = entry("", "Paste key");
            field.set_visibility(false);
            self.form(&b, &[field], "Save", move |app, typed| {
                if !typed[0].trim().is_empty() {
                    app.change_source(&of, json!({ "apiKey": typed[0].trim() }));
                }
            });
            if s.key.is_some() {
                let off = pill("Remove key", false);
                let (app, of) = (Rc::downgrade(self), id.to_owned());
                off.connect_clicked(move |_| app.upgrade().iter().for_each(|app| app.change_source(&of, json!({ "apiKey": "" }))));
                b.last_child().and_downcast::<gtk::Box>().iter().for_each(|ends| ends.append(&off));
            }
            how.body.append(&b);
        } else {
            how.body.append(&opens("key", "API key", "", s.key.as_deref().unwrap_or("Not set"), self.edits_on("key")));
        }
        groups.append(&how.root);
        if !s.builtin {
            let users: Vec<String> = page.data.borrow().profiles.iter().flatten().filter(|p| p.model.as_ref().is_some_and(|m| m.provider == s.id)).map(|p| p.name.clone()).collect();
            let id = id.to_owned();
            self.deletes(groups, &format!("Delete {}", s.name), &rules::delete_provider_line(&users), move |app| {
                let id = id.clone();
                app.change_server(
                    move |api| async move { api.delete_source(&id).await },
                    |app, ()| {
                        app.profiles_back();
                    },
                );
            });
        }
        s.name
    }

    fn draw_add_provider(self: &Rc<Self>, groups: &Columns) -> String {
        // Being typed in from the start: nothing the server says may draw over it.
        self.settings.profiles.editing.replace("provider".to_owned());
        let group = plain();
        let b = column();
        b.append(&label(rules::ADD_LEAD, &["dim"]));
        let key = entry("", "API key, if it needs one");
        key.set_visibility(false);
        self.form(&b, &[entry("", "Name"), entry("", "Address, like https://example.com/v1"), key], "Add", |app, typed| {
            let page = &app.settings.profiles;
            if !rules::ready(&typed[0], &typed[1]) {
                page.problem.replace(Some("Needs a name and an http(s) address".to_owned()));
                return app.say_problem();
            }
            if let Some(help) = named(page.list.upcast_ref(), "help").and_downcast::<gtk::Label>() {
                help.set_label(&format!("Asking {} for its list of models. This can take 15 seconds.", typed[0].trim()));
            }
            app.change_server(
                move |api| async move { api.add_source(&typed[0], &typed[1], &typed[2]).await },
                |app, why| match why {
                    None => {
                        app.profiles_back();
                    }
                    Some(why) => {
                        // What was typed stays.
                        let page = &app.settings.profiles;
                        page.editing.replace("provider".to_owned());
                        page.problem.replace(Some(why));
                        if let Some(help) = named(page.list.upcast_ref(), "help").and_downcast::<gtk::Label>() {
                            help.set_label(rules::KEY_HELP);
                        }
                    }
                },
            );
        });
        let help = note(rules::KEY_HELP);
        help.set_widget_name("help");
        b.append(&help);
        group.append(&b);
        groups.append(&group);
        "Add a provider".to_owned()
    }

    fn draw_server(self: &Rc<Self>, groups: &Columns) -> String {
        let info = self.settings.profiles.data.borrow().server.clone();
        let Some(i) = info else {
            groups.append(&label("Loading", &["dim"]));
            return "Server details".to_owned();
        };
        let g = Group::new("Version");
        g.body.append(&says("Server", "", &i.version));
        if !i.engine.is_empty() {
            g.body.append(&says("Engine", "", &i.engine));
        }
        if let Some(up) = i.up {
            g.body.append(&says("Running for", "", &rules::uptime(up)));
        }
        groups.append(&g.root);
        let g = Group::new("Recent errors");
        if i.errors.is_empty() {
            g.body.append(&says("None", "", ""));
        }
        i.errors.iter().rev().take(10).for_each(|e| {
            let b = column();
            let l = note(e);
            l.set_selectable(true);
            b.append(&l);
            g.body.append(&b);
        });
        groups.append(&g.root);
        "Server details".to_owned()
    }
}
