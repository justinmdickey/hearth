//! Projects: the page of one project, the list of all of them, and the work panel (changes,
//! checks, Ship) that sits beside a project's chat in a wide window and on the project's page.
//!
//! Every sentence and every on/off rule comes from `hearth_core::projects`; this file only
//! lays them out. Text that will run on the server (a check command, a ship step) is shown
//! exactly, with hidden characters written out, as approvals are.

use std::cell::{Cell, RefCell};
use std::rc::{Rc, Weak};

use adw::prelude::*;
use gtk::glib;

use hearth_core::api::{Api, ApiError, ChatSummary};
use hearth_core::approval as rules;
use hearth_core::chat_list;
use hearth_core::projects::{self, Changes, Checks, DiffPiece, FileDiff, Project, ShipPlan, ShipRun, Tone};

use super::scale::scaled;
use super::shell::clock;
use super::App;
use crate::{rt, style};

pub fn label(text: &str, classes: &[&str]) -> gtk::Label {
    let l = gtk::Label::builder().label(text).xalign(0.0).wrap(true).wrap_mode(gtk::pango::WrapMode::WordChar).build();
    classes.iter().for_each(|c| l.add_css_class(c));
    l
}

fn clear(b: &gtk::Box) {
    while let Some(child) = b.first_child() {
        b.remove(&child);
    }
}

pub fn tone_class(tone: Tone) -> &'static str {
    match tone {
        Tone::Act | Tone::Live => "accent-text",
        Tone::Bad => "error-text",
        Tone::Good => "good-text",
        Tone::Quiet => "dim",
    }
}

/// The little round mark before a line of state.
pub fn dot(tone: Tone) -> gtk::Box {
    let d = gtk::Box::builder().valign(gtk::Align::Center).build();
    d.add_css_class("dot");
    match tone {
        Tone::Act => d.add_css_class("warn"),
        Tone::Live => d.add_css_class("live"),
        Tone::Bad => d.add_css_class("bad"),
        Tone::Good => d.add_css_class("ok"),
        Tone::Quiet => {}
    }
    d
}

fn state_row(line: &projects::Line) -> gtk::Box {
    let row = gtk::Box::builder().spacing(8).build();
    row.append(&dot(line.1));
    row.append(&label(&line.0, &[tone_class(line.1)]));
    row
}

fn pill(text: &str, primary: bool) -> gtk::Button {
    let b = gtk::Button::builder().label(text).build();
    b.add_css_class("pill");
    b.add_css_class(if primary { "primary" } else { "outline" });
    b
}

/// Text that will run, exactly, in a box of its own.
fn exact(text: &str) -> gtk::Box {
    let l = gtk::Label::builder().label(rules::visible(text)).xalign(0.0).selectable(true).wrap(true).wrap_mode(gtk::pango::WrapMode::Char).build();
    l.add_css_class("mono");
    l.add_css_class("approval-text");
    l.set_hexpand(true);
    let b = gtk::Box::builder().build();
    b.add_css_class("approval-box");
    b.append(&l);
    b
}

fn section(text: &str) -> gtk::Label {
    label(&text.to_uppercase(), &["section"])
}

/// Puts a button that starts something to sleep for a moment, as with an approval: a press
/// aimed at whatever was drawn there before does not start it.
fn asleep_at_first(button: &gtk::Button) {
    button.set_sensitive(false);
    let wake = button.downgrade();
    glib::timeout_add_local_once(rules::GUARD, move || {
        if let Some(button) = wake.upgrade() {
            button.set_sensitive(true);
        }
    });
}

/// Where the Ship tab is between "Ship" and anything happening.
enum ShipUi {
    Idle,
    Loading,
    Plan(ShipPlan),
    Version {
        needed: bool,
    },
    NoPlan(String),
    Stale(&'static str),
    Failed(String),
    /// The server said no to a run.
    Refused(String),
    /// A run was asked for and no answer came: it may be going.
    Unclear,
}

const TABS: [&str; 3] = ["Changes", "Checks", "Ship"];

pub struct WorkPanel {
    pub root: gtk::Box,
    head: gtk::Box,
    chips: Vec<gtk::Button>,
    stack: gtk::Stack,
    changes_box: gtk::Box,
    checks_box: gtk::Box,
    pub ship_box: gtk::Box,
    diff_title: gtk::Label,
    diff_counts: gtk::Label,
    diff_view: gtk::TextView,
    diff_note: gtk::Label,
    /// The panel names its project at the top (beside a chat); the project's own page does not.
    titled: bool,
    project: RefCell<Option<Project>>,
    changes: RefCell<Option<Result<Changes, String>>>,
    checks: RefCell<Option<Result<Checks, String>>>,
    ship: RefCell<ShipUi>,
    notice: RefCell<Option<String>>,
    busy: Cell<bool>,
    serial: Cell<u64>,
    version: gtk::Entry,
    app: RefCell<Weak<App>>,
    on_diff: super::Callback<bool>,
}

impl WorkPanel {
    pub fn new(titled: bool) -> Rc<WorkPanel> {
        let root = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(12).build();
        root.add_css_class("work");
        let head = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(4).visible(titled).build();
        let chip_row = gtk::Box::builder().spacing(8).build();
        let chips: Vec<gtk::Button> = TABS
            .iter()
            .map(|t| {
                let b = gtk::Button::builder().label(*t).build();
                b.add_css_class("chip");
                chip_row.append(&b);
                b
            })
            .collect();
        let stack = gtk::Stack::builder().vhomogeneous(false).hhomogeneous(true).build();
        let column = || gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(10).build();
        let (changes_box, checks_box, ship_box) = (column(), column(), column());

        let back = gtk::Button::builder().icon_name("go-previous-symbolic").tooltip_text("Back to the changes").build();
        back.add_css_class("icon");
        let diff_title = gtk::Label::builder().xalign(0.0).hexpand(true).ellipsize(gtk::pango::EllipsizeMode::Start).build();
        diff_title.add_css_class("strong");
        let diff_counts = gtk::Label::new(None);
        diff_counts.add_css_class("mono");
        diff_counts.add_css_class("dim");
        let diff_head = gtk::Box::builder().spacing(8).build();
        diff_head.append(&back);
        diff_head.append(&diff_title);
        diff_head.append(&diff_counts);
        let diff_view = gtk::TextView::builder().editable(false).cursor_visible(false).monospace(true).wrap_mode(gtk::WrapMode::None).left_margin(12).right_margin(12).top_margin(8).bottom_margin(8).build();
        diff_view.add_css_class("diff");
        let diff_scroll = gtk::ScrolledWindow::builder().child(&diff_view).vscrollbar_policy(gtk::PolicyType::Never).build();
        diff_scroll.add_css_class("approval-box");
        let diff_note = label("", &["small", "muted"]);
        let diff_box = column();
        diff_box.append(&diff_head);
        diff_box.append(&diff_note);
        diff_box.append(&diff_scroll);

        stack.add_named(&changes_box, Some("Changes"));
        stack.add_named(&checks_box, Some("Checks"));
        stack.add_named(&ship_box, Some("Ship"));
        stack.add_named(&diff_box, Some("diff"));
        root.append(&head);
        root.append(&chip_row);
        root.append(&stack);

        let version = gtk::Entry::builder().placeholder_text("1.0.0").max_length(20).build();
        version.add_css_class("field");
        let panel = Rc::new(WorkPanel {
            root,
            head,
            chips,
            stack,
            changes_box,
            checks_box,
            ship_box,
            diff_title,
            diff_counts,
            diff_view,
            diff_note,
            titled,
            project: RefCell::new(None),
            changes: RefCell::new(None),
            checks: RefCell::new(None),
            ship: RefCell::new(ShipUi::Idle),
            notice: RefCell::new(None),
            busy: Cell::new(false),
            serial: Cell::new(0),
            version,
            app: RefCell::new(Weak::new()),
            on_diff: RefCell::new(None),
        });
        for (i, chip) in panel.chips.iter().enumerate() {
            let me = Rc::downgrade(&panel);
            chip.connect_clicked(move |_| {
                if let Some(me) = me.upgrade() {
                    me.show_tab(TABS[i]);
                }
            });
        }
        let me = Rc::downgrade(&panel);
        back.connect_clicked(move |_| {
            if let Some(me) = me.upgrade() {
                me.show_tab("Changes");
            }
        });
        let me = Rc::downgrade(&panel);
        panel.version.connect_changed(move |_| {
            if let Some(me) = me.upgrade() {
                me.draw_ship();
            }
        });
        panel.show_tab("Changes");
        panel
    }

    pub fn bind(&self, app: &Rc<App>) {
        *self.app.borrow_mut() = Rc::downgrade(app);
    }

    /// Told when a file's diff opens (true) or closes: the host gives it more room.
    pub fn connect_diff(&self, f: impl Fn(bool) + 'static) {
        *self.on_diff.borrow_mut() = Some(Box::new(f));
    }

    pub fn project_id(&self) -> Option<String> {
        self.project.borrow().as_ref().map(|p| p.id.clone())
    }

    pub fn tab(&self) -> String {
        self.stack.visible_child_name().map(|n| n.to_string()).unwrap_or_default()
    }

    pub fn ship_tab_shown(&self) -> bool {
        self.chips.get(2).is_some_and(|c| c.get_visible())
    }

    pub fn show_tab(&self, name: &str) {
        let was_diff = self.tab() == "diff";
        self.stack.set_visible_child_name(name);
        for (chip, tab) in self.chips.iter().zip(TABS) {
            let on = tab == name || (name == "diff" && tab == "Changes");
            if on {
                chip.add_css_class("on")
            } else {
                chip.remove_css_class("on")
            }
        }
        if was_diff != (name == "diff") {
            if let Some(f) = self.on_diff.borrow().as_ref() {
                f(name == "diff");
            }
        }
    }

    fn api(&self) -> Option<(Rc<App>, Api)> {
        let app = self.app.borrow().upgrade()?;
        let api = app.session.borrow().as_ref()?.api.clone();
        Some((app, api))
    }

    /// Shows `project`. The same project again only brings its numbers up to date.
    pub fn set_project(self: &Rc<Self>, project: Option<Project>) {
        let same = self.project_id() == project.as_ref().map(|p| p.id.clone());
        let stale = match (self.project.borrow().as_ref(), project.as_ref()) {
            (Some(old), Some(new)) => old.changes != new.changes || old.checks != new.checks || old.state != new.state,
            _ => true,
        };
        *self.project.borrow_mut() = project;
        if !same {
            self.serial.set(self.serial.get() + 1);
            *self.changes.borrow_mut() = None;
            *self.checks.borrow_mut() = None;
            *self.ship.borrow_mut() = ShipUi::Idle;
            *self.notice.borrow_mut() = None;
            self.busy.set(false);
            self.show_tab("Changes");
        }
        self.draw();
        if stale || !same {
            self.load();
        }
    }

    fn load(self: &Rc<Self>) {
        let Some(project) = self.project.borrow().clone() else { return };
        if !project.has_files() {
            return;
        }
        let Some((_, api)) = self.api() else { return };
        let (serial, me) = (self.serial.get(), self.clone());
        glib::spawn_future_local(async move {
            let id = project.id.clone();
            let (changes, checks) = rt::net(async move { (api.project_changes(&id).await, api.project_checks(&id).await) }).await;
            if me.serial.get() != serial {
                return;
            }
            *me.changes.borrow_mut() = Some(changes.map_err(|e| e.plain()));
            *me.checks.borrow_mut() = Some(checks.map_err(|e| e.plain()));
            me.draw();
        });
    }

    fn draw(self: &Rc<Self>) {
        // Ship is a tab only for a project that can be shipped at all.
        let ships = self.project.borrow().as_ref().is_none_or(projects::offers_ship);
        if let Some(chip) = self.chips.get(2) {
            chip.set_visible(ships);
        }
        if !ships && self.tab() == "Ship" {
            self.show_tab("Changes");
        }
        self.draw_head();
        self.draw_changes();
        self.draw_checks();
        self.draw_ship();
    }

    fn draw_head(self: &Rc<Self>) {
        clear(&self.head);
        if !self.titled {
            return;
        }
        let Some(p) = self.project.borrow().clone() else { return };
        let (now, offset) = clock();
        let name = gtk::Button::builder().child(&gtk::Label::builder().label(&p.name).xalign(0.0).ellipsize(gtk::pango::EllipsizeMode::End).build()).tooltip_text("Open the project").halign(gtk::Align::Start).build();
        name.add_css_class("project-name");
        let me = Rc::downgrade(self);
        name.connect_clicked(move |_| {
            if let Some((app, _)) = me.upgrade().and_then(|m| m.api()) {
                app.open_project(&p.id);
            }
        });
        self.head.append(&name);
        if let Some(p) = self.project.borrow().as_ref() {
            self.head.append(&state_row(&projects::state_line(p, now, offset)));
        }
    }

    fn draw_changes(self: &Rc<Self>) {
        let b = &self.changes_box;
        clear(b);
        let Some(p) = self.project.borrow().clone() else { return };
        if !p.has_files() {
            b.append(&label("Changes show here once the download finishes.", &["dim"]));
            return;
        }
        match self.changes.borrow().as_ref() {
            None => b.append(&label(&projects::changes_line(p.changes.as_ref()), &["dim"])),
            Some(Err(why)) => {
                b.append(&label(&format!("Couldn’t read the changes. {why}"), &["error-text"]));
                let again = pill("Try again", false);
                again.set_halign(gtk::Align::Start);
                let me = Rc::downgrade(self);
                again.connect_clicked(move |_| {
                    if let Some(me) = me.upgrade() {
                        me.load();
                    }
                });
                b.append(&again);
            }
            Some(Ok(c)) if c.files.is_empty() => b.append(&label(c.message.as_deref().unwrap_or("No changes"), &["dim"])),
            Some(Ok(c)) => {
                let totals = format!("{} · +{} \u{2212}{}", projects::changes_line(Some(&c.totals)), projects::num(c.totals.additions), projects::num(c.totals.deletions));
                b.append(&label(&totals, &["small", "dim", "changes-total"]));
                let list = gtk::ListBox::builder().selection_mode(gtk::SelectionMode::None).build();
                list.add_css_class("files");
                for f in &c.files {
                    let name = gtk::Label::builder().label(rules::visible(f.name())).xalign(0.0).ellipsize(gtk::pango::EllipsizeMode::Middle).build();
                    let top = gtk::Box::builder().spacing(8).build();
                    top.append(&name);
                    if let Some(tag) = f.tag() {
                        top.append(&label(tag, &["small", "muted"]));
                    }
                    top.append(&gtk::Box::builder().hexpand(true).build());
                    let counts = gtk::Label::new(Some(&f.counts()));
                    counts.add_css_class("chat-time");
                    top.append(&counts);
                    let row = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(2).build();
                    row.append(&top);
                    let place = gtk::Label::builder().label(rules::visible(&f.line())).xalign(0.0).ellipsize(gtk::pango::EllipsizeMode::Start).build();
                    place.add_css_class("small");
                    place.add_css_class("muted");
                    row.append(&place);
                    list.append(&gtk::ListBoxRow::builder().child(&row).build());
                }
                let (me, files) = (Rc::downgrade(self), c.files.clone());
                list.connect_row_activated(move |_, row| {
                    if let (Some(me), Some(f)) = (me.upgrade(), files.get(row.index().max(0) as usize)) {
                        me.open_diff(&f.path, &f.counts());
                    }
                });
                b.append(&list);
                if c.truncated {
                    b.append(&label("There are more changed files than fit here.", &["small", "muted"]));
                }
            }
        }
    }

    /// Opens the diff of one changed file in place of the list.
    pub fn open_diff(self: &Rc<Self>, path: &str, counts: &str) {
        let Some(id) = self.project_id() else { return };
        let Some((_, api)) = self.api() else { return };
        self.diff_title.set_label(&rules::visible(path));
        self.diff_counts.set_label(counts);
        self.diff_view.buffer().set_text("");
        self.diff_note.set_label("Reading the file");
        self.diff_note.set_visible(true);
        self.show_tab("diff");
        let (serial, me, path) = (self.serial.get(), self.clone(), path.to_owned());
        glib::spawn_future_local(async move {
            let asked = path.clone();
            let got = rt::net(async move { api.project_diff(&id, &asked).await }).await;
            if me.serial.get() != serial || me.diff_title.label().as_str() != rules::visible(&path).as_str() {
                return;
            }
            match got {
                Ok(diff) => me.draw_diff(&diff),
                Err(e) => me.diff_note.set_label(&format!("Couldn’t read the file. {}", e.plain())),
            }
        });
    }

    fn draw_diff(&self, diff: &FileDiff) {
        let buffer = gtk::TextBuffer::new(None);
        let pal = style::palette(adw::StyleManager::default().is_dark());
        let wash = |hex: &str| {
            let mut c = gtk::gdk::RGBA::parse(hex).unwrap_or(gtk::gdk::RGBA::BLACK);
            c.set_alpha(0.16);
            c
        };
        let muted = gtk::gdk::RGBA::parse(pal.muted).unwrap_or(gtk::gdk::RGBA::BLACK);
        let add = buffer.create_tag(Some("add"), &[("paragraph-background-rgba", &wash(pal.success))]);
        let del = buffer.create_tag(Some("del"), &[("paragraph-background-rgba", &wash(pal.error))]);
        let place = buffer.create_tag(Some("place"), &[("foreground-rgba", &muted), ("pixels-above-lines", &8i32)]);
        let mut end = buffer.end_iter();
        self.diff_note.set_visible(true);
        if diff.binary {
            self.diff_note.set_label("Not text, so there is nothing to show.");
        } else if diff.diff.trim().is_empty() {
            self.diff_note.set_label("Nothing changed inside the file.");
        } else {
            self.diff_note.set_label("The rest is not shown: the file’s changes are too long.");
            self.diff_note.set_visible(diff.truncated);
            for piece in projects::diff_pieces(&diff.diff) {
                let (text, tag) = match piece {
                    DiffPiece::Place(p) => (p, place.as_ref()),
                    DiffPiece::Gap(n) => (if n == 1 { "1 line the same".to_owned() } else { format!("{} lines the same", projects::num(n)) }, place.as_ref()),
                    DiffPiece::Line('+', t) => (format!("+ {}", rules::visible(&t)), add.as_ref()),
                    DiffPiece::Line('-', t) => (format!("\u{2212} {}", rules::visible(&t)), del.as_ref()),
                    DiffPiece::Line(_, t) => (format!("  {}", rules::visible(&t)), None),
                };
                let line = format!("{text}\n");
                match tag {
                    Some(tag) => buffer.insert_with_tags(&mut end, &line, &[tag]),
                    None => buffer.insert(&mut end, &line),
                }
            }
        }
        self.diff_view.set_buffer(Some(&buffer));
    }

    /// The text of the open diff, for the walk.
    pub fn diff_text(&self) -> String {
        let b = self.diff_view.buffer();
        b.text(&b.start_iter(), &b.end_iter(), false).to_string()
    }

    fn act(self: &Rc<Self>, what: impl std::future::Future<Output = Result<(), ApiError>> + Send + 'static) {
        if self.busy.replace(true) {
            return;
        }
        *self.notice.borrow_mut() = None;
        self.draw_checks();
        let (serial, me) = (self.serial.get(), self.clone());
        glib::spawn_future_local(async move {
            let done = rt::net(what).await;
            if me.serial.get() != serial {
                return;
            }
            me.busy.set(false);
            if let Err(e) = done {
                *me.notice.borrow_mut() = Some(e.plain());
            }
            me.load();
            me.draw();
        });
    }

    fn draw_checks(self: &Rc<Self>) {
        let b = &self.checks_box;
        clear(b);
        let Some(p) = self.project.borrow().clone() else { return };
        let checks = self.checks.borrow();
        let line = match checks.as_ref() {
            Some(Ok(c)) => c.line(),
            _ => projects::checks_line(p.checks.status, p.checks.summary.as_deref(), &p.checks.source, false),
        };
        b.append(&state_row(&line));
        if let Some(Err(why)) = checks.as_ref() {
            b.append(&label(&format!("Couldn’t read the checks. {why}"), &["error-text"]));
        }
        let Some(Ok(c)) = checks.as_ref() else { return };
        if let Some(reason) = c.reason.as_deref().filter(|_| c.command.is_none()) {
            b.append(&label(reason, &["small", "dim"]));
        }
        if let Some(command) = &c.command {
            b.append(&label(if c.needs_accept() { "AGENTS.md asks to run this as the check. It runs only after you accept it as written." } else { "Runs" }, &["small", "dim"]));
            b.append(&exact(command));
            let buttons = gtk::Box::builder().spacing(8).build();
            if c.needs_accept() {
                let accept = pill("Accept", false);
                if self.busy.get() {
                    accept.set_sensitive(false);
                } else {
                    asleep_at_first(&accept);
                }
                let (me, id, kind, command) = (Rc::downgrade(self), p.id.clone(), c.source.clone(), command.clone());
                accept.connect_clicked(move |_| {
                    let Some(me) = me.upgrade() else { return };
                    let Some((_, api)) = me.api() else { return };
                    let (id, kind, command) = (id.clone(), kind.clone(), command.clone());
                    me.act(async move { api.accept_checks(&id, &kind, &command).await.map(|_| ()) });
                });
                buttons.append(&accept);
            } else {
                let run = pill(if c.status == projects::CheckStatus::Running { "Running" } else { "Run checks" }, false);
                run.set_sensitive(c.can_run() && !self.busy.get() && !p.archived);
                let (me, id) = (Rc::downgrade(self), p.id.clone());
                run.connect_clicked(move |_| {
                    let Some(me) = me.upgrade() else { return };
                    let Some((_, api)) = me.api() else { return };
                    let id = id.clone();
                    me.act(async move { api.run_checks(&id).await });
                });
                buttons.append(&run);
            }
            b.append(&buttons);
        }
        if let Some(notice) = self.notice.borrow().as_ref() {
            b.append(&label(notice, &["small", "error-text"]));
        }
        if c.status == projects::CheckStatus::Failed && !c.stale {
            for failure in &c.failures {
                b.append(&label(&rules::visible(failure), &["small"]));
            }
            if !c.output.trim().is_empty() {
                b.append(&exact(c.output.trim_end()));
            }
        }
    }

    fn set_ship(self: &Rc<Self>, to: ShipUi) {
        *self.ship.borrow_mut() = to;
        self.draw_ship();
    }

    /// Asks the server what Ship would do. Nothing happens yet.
    pub fn ask_plan(self: &Rc<Self>, version: Option<String>) {
        let Some(id) = self.project_id() else { return };
        let Some((_, api)) = self.api() else { return };
        self.set_ship(ShipUi::Loading);
        let (serial, me) = (self.serial.get(), self.clone());
        glib::spawn_future_local(async move {
            let got = rt::net(async move { api.ship_plan(&id, version.as_deref()).await }).await;
            if me.serial.get() != serial {
                return;
            }
            me.set_ship(match got {
                Ok(plan) if plan.version_needed() => ShipUi::Version { needed: true },
                Ok(plan) => {
                    if let Some(v) = &plan.version {
                        me.version.set_text(v);
                    }
                    ShipUi::Plan(plan)
                }
                Err(ApiError::Server { code, message, .. }) if code == "no_plan" => ShipUi::NoPlan(if message.is_empty() { "This project has no exact steps for shipping.".to_owned() } else { message }),
                Err(e) => ShipUi::Failed(e.plain()),
            });
        });
    }

    fn run_plan(self: &Rc<Self>, plan: String) {
        let Some(id) = self.project_id() else { return };
        let Some((app, api)) = self.api() else { return };
        if self.busy.replace(true) {
            return;
        }
        let (serial, me) = (self.serial.get(), self.clone());
        glib::spawn_future_local(async move {
            let project = id.clone();
            let got = rt::net(async move { api.ship_run(&id, &plan).await }).await;
            if me.serial.get() != serial {
                return;
            }
            me.busy.set(false);
            match got {
                Ok(run) => {
                    *me.ship.borrow_mut() = ShipUi::Idle;
                    app.ship_news(&project, run);
                    me.draw_ship();
                }
                Err(e) if projects::ship_unclear(&e) => me.set_ship(ShipUi::Unclear),
                Err(ApiError::Server { code, message, .. }) => match projects::stale_reason(&code) {
                    Some(why) => me.set_ship(ShipUi::Stale(why)),
                    None => me.set_ship(ShipUi::Refused(if message.is_empty() { "The server refused to ship".to_owned() } else { message })),
                },
                Err(e) => me.set_ship(ShipUi::Refused(e.plain())),
            }
        });
    }

    /// Nobody knows whether the run started: asks the server how the project stands.
    pub fn look_again(self: &Rc<Self>) {
        let Some(id) = self.project_id() else { return };
        let Some((app, api)) = self.api() else { return };
        if self.busy.replace(true) {
            return;
        }
        self.draw_ship();
        let (serial, me) = (self.serial.get(), self.clone());
        glib::spawn_future_local(async move {
            let got = rt::net(async move { api.project(&id).await }).await;
            if me.serial.get() != serial {
                return;
            }
            me.busy.set(false);
            if let Ok(detail) = got {
                // What it says now is drawn: the run, or Ship again.
                *me.ship.borrow_mut() = ShipUi::Idle;
                app.project_news(detail.project);
            }
            me.draw_ship();
        });
    }

    /// Shows the "no answer" state, for the walk.
    pub fn pretend_unclear(self: &Rc<Self>) {
        self.set_ship(ShipUi::Unclear);
    }

    fn steps(b: &gtk::Box, steps: &[projects::ShipStep], run: bool) {
        for (i, s) in steps.iter().enumerate() {
            let head = gtk::Box::builder().spacing(10).build();
            head.append(&label(&format!("{}", i + 1), &["muted", "step-n"]));
            let title = label(&rules::visible(&s.title), &[]);
            title.set_hexpand(true);
            head.append(&title);
            if run {
                head.append(&label(s.word(), &["small", tone_class(s.tone())]));
            }
            b.append(&head);
            let detail = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(6).margin_start(22).build();
            if !run {
                match &s.command {
                    Some(command) => detail.append(&exact(command)),
                    None if s.kind == "wait" => detail.append(&label("No command: Hearth watches until it ends.", &["small", "muted"])),
                    None => detail.append(&label("The server gave no command for this step.", &["small", "warning-text"])),
                }
                if !s.files.is_empty() {
                    let names: Vec<String> = s.files.iter().map(|f| rules::visible(f)).collect();
                    detail.append(&label(&names.join("\n"), &["small", "mono", "dim"]));
                }
            } else if s.status == "failed" && !s.output.trim().is_empty() {
                detail.append(&exact(s.output.trim_end()));
            }
            if detail.first_child().is_some() {
                b.append(&detail);
            }
        }
    }

    fn draw_ship(self: &Rc<Self>) {
        let b = &self.ship_box;
        // The version box keeps the keyboard while its buttons are redrawn around it.
        let typing = self.version.parent().is_some() && matches!(*self.ship.borrow(), ShipUi::Version { .. });
        if typing {
            if let Some(next) = b.last_child().and_then(|row| row.first_child()).and_downcast::<gtk::Button>() {
                next.set_sensitive(projects::version_ok(&self.version.text()));
            }
            return;
        }
        clear(b);
        let Some(p) = self.project.borrow().clone() else { return };
        // The run whose answer was lost is there after all.
        if matches!(*self.ship.borrow(), ShipUi::Unclear) && p.ship.as_ref().is_some_and(ShipRun::running) {
            *self.ship.borrow_mut() = ShipUi::Idle;
        }
        let (_, offset) = clock();
        // Three buttons are wider than the column at its least width: they wrap.
        let buttons = adw::WrapBox::builder().child_spacing(8).line_spacing(8).margin_top(4).build();
        let cancel = |text: &str| {
            let c = pill(text, false);
            let me = Rc::downgrade(self);
            c.connect_clicked(move |_| {
                if let Some(me) = me.upgrade() {
                    me.set_ship(ShipUi::Idle);
                }
            });
            c
        };
        let ask = |text: &str, primary: bool, with_version: bool| {
            let a = pill(text, primary);
            let me = Rc::downgrade(self);
            a.connect_clicked(move |_| {
                if let Some(me) = me.upgrade() {
                    let version = Some(me.version.text().trim().to_owned()).filter(|v| with_version && !v.is_empty());
                    me.ask_plan(version);
                }
            });
            a
        };
        match &*self.ship.borrow() {
            ShipUi::Idle => {
                if let Some(run) = &p.ship {
                    b.append(&state_row(&projects::ship_title(run, offset)));
                    WorkPanel::steps(b, &run.steps, true);
                    if let Some(next) = projects::ship_next(run) {
                        b.append(&label(next, &["small", "dim"]));
                    }
                    if run.running() {
                        let stop = pill(if run.stop_requested { "Stopping" } else { "Stop" }, false);
                        stop.set_sensitive(!run.stop_requested);
                        stop.set_tooltip_text(Some("Stops between steps. Steps already done stay done."));
                        let (me, id) = (Rc::downgrade(self), p.id.clone());
                        stop.connect_clicked(move |_| {
                            let Some(me) = me.upgrade() else { return };
                            let Some((_, api)) = me.api() else { return };
                            let id = id.clone();
                            me.act(async move { api.ship_stop(&id).await });
                        });
                        buttons.append(&stop);
                    }
                }
                if !p.ship.as_ref().is_some_and(ShipRun::running) {
                    let on = self.app.borrow().upgrade().is_some_and(|a| a.features().ship);
                    let ship = pill("Ship", true);
                    ship.set_sensitive(on && projects::can_ask_to_ship(&p));
                    let me = Rc::downgrade(self);
                    ship.connect_clicked(move |_| {
                        if let Some(me) = me.upgrade() {
                            me.version.set_text("");
                            me.ask_plan(None);
                        }
                    });
                    buttons.append(&ship);
                    let why = if on { projects::ship_off_reason(&p) } else { Some("This server can’t ship yet.") };
                    if let Some(why) = why {
                        b.append(&label(why, &["small", "dim", "ship-off"]));
                    }
                }
                if let Some(notice) = self.notice.borrow().as_ref() {
                    b.append(&label(notice, &["small", "error-text"]));
                }
            }
            ShipUi::Loading => b.append(&label("Working out the exact steps", &["dim"])),
            ShipUi::NoPlan(why) => {
                b.append(&label("No safe way to ship yet", &["strong"]));
                b.append(&label("Hearth only ships with exact steps, and this project doesn’t give them:", &["dim"]));
                b.append(&label(&rules::visible(why), &[]));
                b.append(&label("Nothing was changed.", &["dim"]));
                buttons.append(&cancel("Close"));
            }
            ShipUi::Stale(why) => {
                b.append(&label("This plan is out of date", &["strong"]));
                b.append(&label(why, &[]));
                b.append(&label("A new plan is made from the files as they are now.", &["dim"]));
                buttons.append(&ask("Make a new plan", false, true));
                buttons.append(&cancel("Cancel"));
            }
            ShipUi::Failed(why) => {
                b.append(&label("Couldn’t make the plan", &["strong"]));
                b.append(&label(&rules::visible(why), &["error-text"]));
                buttons.append(&ask("Try again", false, true));
                buttons.append(&cancel("Close"));
            }
            ShipUi::Refused(why) => {
                b.append(&label("Couldn’t ship", &["strong"]));
                b.append(&label(&rules::visible(why), &["error-text"]));
                buttons.append(&ask("Make a new plan", false, true));
                buttons.append(&cancel("Close"));
            }
            ShipUi::Unclear => {
                b.append(&label("The server did not answer", &["strong"]));
                b.append(&label("The ship may have started. Look before you ship again.", &["warning-text"]));
                let look = pill(if self.busy.get() { "Looking" } else { "Look again" }, false);
                look.set_sensitive(!self.busy.get());
                let me = Rc::downgrade(self);
                look.connect_clicked(move |_| {
                    if let Some(me) = me.upgrade() {
                        me.look_again();
                    }
                });
                buttons.append(&look);
            }
            ShipUi::Version { needed } => {
                b.append(&label(if *needed { "Which version is this?" } else { "Change version" }, &["strong"]));
                if *needed {
                    b.append(&label("This project has never shipped, so there is no last version to count up from.", &["dim"]));
                }
                if let Some(parent) = self.version.parent().and_downcast::<gtk::Box>() {
                    parent.remove(&self.version);
                }
                b.append(&self.version);
                b.append(&label("Three numbers with dots, such as 1.0.0.", &["small", "muted"]));
                let next = ask("Show the plan", false, true);
                next.set_sensitive(projects::version_ok(&self.version.text()));
                buttons.append(&next);
                buttons.append(&cancel("Cancel"));
            }
            ShipUi::Plan(plan) => {
                if plan.can_ship {
                    b.append(&label("Hearth will do exactly this, in order:", &["dim"]));
                } else {
                    b.append(&label("Can’t ship yet", &["strong"]));
                    for (_, why) in &plan.blockers {
                        b.append(&label(&rules::visible(why), &[]));
                    }
                    if !plan.steps.is_empty() {
                        b.append(&label("This is what Ship will do once that is sorted.", &["small", "muted"]));
                    }
                }
                for warning in &plan.warnings {
                    b.append(&label(&rules::visible(warning), &["warning-text"]));
                }
                for (title, why) in &plan.already_done {
                    b.append(&label(&format!("Already done: {}. {}", rules::visible(title), rules::visible(why)), &["small", "muted"]));
                }
                WorkPanel::steps(b, &plan.steps, false);
                if plan.steps.is_empty() && plan.can_ship {
                    b.append(&label("The plan has no steps.", &["dim"]));
                }
                if plan.can_ship {
                    b.append(&label("Nothing else is touched. You can stop it between steps.", &["small", "muted"]));
                    let go = pill(&plan.version.as_ref().map(|v| format!("Ship {v}")).unwrap_or_else(|| "Ship".to_owned()), true);
                    asleep_at_first(&go);
                    let (me, id) = (Rc::downgrade(self), plan.plan_id.clone());
                    go.connect_clicked(move |_| {
                        if let Some(me) = me.upgrade() {
                            me.run_plan(id.clone());
                        }
                    });
                    buttons.append(&go);
                    let change = pill("Change version", false);
                    let me = Rc::downgrade(self);
                    change.connect_clicked(move |_| {
                        if let Some(me) = me.upgrade() {
                            me.set_ship(ShipUi::Version { needed: false });
                        }
                    });
                    buttons.append(&change);
                    buttons.append(&cancel("Cancel"));
                } else {
                    buttons.append(&cancel("Close"));
                }
            }
        }
        if buttons.first_child().is_some() {
            b.append(&buttons);
        }
    }
}

/// One project: its state, its chats, and its work.
pub struct ProjectPage {
    pub root: adw::ToolbarView,
    pub menu_button: gtk::Button,
    title: gtk::Label,
    info: gtk::Box,
    cols: gtk::Box,
    pub work: Rc<WorkPanel>,
    roomy: Cell<bool>,
    /// Rename and Archive.
    more: gtk::MenuButton,
    pub rename: gtk::Entry,
    rename_button: gtk::Button,
    archive: gtk::Button,
    problem: gtk::Label,
    shown: RefCell<Option<(String, String)>>,
}

impl ProjectPage {
    pub fn new() -> ProjectPage {
        let menu_button = gtk::Button::builder().icon_name("sidebar-show-symbolic").tooltip_text("Chats").visible(false).build();
        menu_button.add_css_class("icon");
        let title = gtk::Label::builder().ellipsize(gtk::pango::EllipsizeMode::End).single_line_mode(true).build();
        title.add_css_class("chat-title");
        let header = adw::HeaderBar::builder().title_widget(&title).build();
        header.pack_start(&menu_button);
        let rename = gtk::Entry::builder().max_length(60).width_chars(24).build();
        rename.add_css_class("field");
        let rename_button = pill("Rename", false);
        let archive = pill("Archive", false);
        archive.set_halign(gtk::Align::Start);
        let problem = label("", &["small", "error-text"]);
        problem.set_visible(false);
        let name_line = gtk::Box::builder().spacing(8).build();
        name_line.append(&rename);
        name_line.append(&rename_button);
        let menu = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(10).margin_top(10).margin_bottom(10).margin_start(10).margin_end(10).build();
        menu.append(&name_line);
        menu.append(&problem);
        menu.append(&archive);
        let popover = gtk::Popover::builder().child(&scaled(&menu)).build();
        let more = gtk::MenuButton::builder().icon_name("view-more-symbolic").tooltip_text("Rename or archive").popover(&popover).build();
        more.add_css_class("icon");
        header.pack_end(&more);
        let info = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(10).hexpand(true).build();
        let work = WorkPanel::new(false);
        work.root.set_hexpand(true);
        let cols = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(28).margin_top(12).margin_bottom(24).margin_start(20).margin_end(20).build();
        cols.append(&info);
        cols.append(&work.root);
        // The columns take the whole width up to the limit, whatever is in them: a clamp that
        // eases towards its limit makes them move when their content changes.
        let clamp = adw::Clamp::builder().unit(adw::LengthUnit::Px).maximum_size(1400).tightening_threshold(1400).child(&cols).build();
        let scroller = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).vexpand(true).child(&clamp).build();
        let root = adw::ToolbarView::new();
        root.add_top_bar(&header);
        root.set_content(Some(&scroller));
        ProjectPage { root, menu_button, title, info, cols, work, roomy: Cell::new(false), more, rename, rename_button, archive, problem, shown: RefCell::new(None) }
    }

    pub fn wire(&self, app: &Rc<App>) {
        let weak = Rc::downgrade(app);
        let rename = move || {
            let Some(app) = weak.upgrade() else { return };
            let page = &app.shell.project_page;
            let Some((id, name)) = page.shown.borrow().clone() else { return };
            let wanted = page.rename.text().trim().to_owned();
            if wanted == name {
                return page.close_menu();
            }
            app.rename_project(&id, &wanted);
        };
        let rename2 = rename.clone();
        self.rename_button.connect_clicked(move |_| rename());
        self.rename.connect_activate(move |_| rename2());
        let weak = Rc::downgrade(app);
        self.archive.connect_clicked(move |_| {
            let Some(app) = weak.upgrade() else { return };
            let id = app.shell.project_page.shown.borrow().as_ref().map(|(id, _)| id.clone());
            if let Some(id) = id {
                app.archive_project(&id, true);
            }
        });
        // Opened fresh each time: the name as it is, and no old complaint.
        let weak = Rc::downgrade(app);
        if let Some(popover) = self.more.popover() {
            popover.connect_show(move |_| {
                let Some(app) = weak.upgrade() else { return };
                let page = &app.shell.project_page;
                page.say(None);
                let name = page.shown.borrow().as_ref().map(|(_, name)| name.clone());
                if let Some(name) = name {
                    page.rename.set_text(&name);
                }
            });
        }
    }

    /// A refusal, under the name box of the menu.
    pub fn say(&self, problem: Option<&str>) {
        self.problem.set_label(problem.unwrap_or(""));
        self.problem.set_visible(problem.is_some());
    }

    pub fn close_menu(&self) {
        self.more.popdown();
        self.say(None);
    }

    /// The refusal shown in the menu (dev walk).
    pub fn problem_text(&self) -> String {
        if self.problem.get_visible() {
            self.problem.label().to_string()
        } else {
            String::new()
        }
    }

    /// Whether Archive is offered (dev walk).
    pub fn offers_archive(&self) -> bool {
        self.archive.get_visible()
    }

    /// Whether the Ship tab is offered (dev walk).
    pub fn offers_ship(&self) -> bool {
        self.work.ship_tab_shown()
    }

    /// Presses Archive (dev walk).
    pub fn press_archive(&self) {
        self.archive.emit_clicked();
    }

    /// A wide window puts the chats and the work side by side; a diff then takes the room.
    pub fn set_roomy(&self, roomy: bool) {
        self.roomy.set(roomy);
        self.lay_out();
    }

    /// Where the two columns are in the page: left edge and width of each (dev walk).
    pub fn columns(&self) -> [i32; 4] {
        let at = |w: &gtk::Widget| w.compute_bounds(&self.root).map(|b| (b.x().round() as i32, b.width().round() as i32)).unwrap_or((-1, -1));
        let (a, b) = (at(self.info.upcast_ref()), at(self.work.root.upcast_ref()));
        [a.0, a.1, b.0, b.1]
    }

    pub fn lay_out(&self) {
        let diff = self.work.tab() == "diff";
        self.cols.set_orientation(if self.roomy.get() { gtk::Orientation::Horizontal } else { gtk::Orientation::Vertical });
        self.cols.set_homogeneous(self.roomy.get() && !diff);
        self.info.set_visible(!diff);
    }

    pub fn show(&self, app: &Rc<App>, p: &Project, chats: &[ChatSummary]) {
        self.title.set_label(&p.name);
        let another = self.shown.borrow().as_ref().map(|(id, _)| id.as_str()) != Some(p.id.as_str());
        self.shown.replace(Some((p.id.clone(), p.name.clone())));
        if another {
            self.close_menu();
        }
        // Archive is there only when it can be done: not while the project works, downloads or ships.
        self.archive.set_visible(projects::can_archive(p));
        clear(&self.info);
        let (now, offset) = clock();
        self.info.append(&state_row(&projects::state_line(p, now, offset)));
        if !p.folder_label.is_empty() {
            self.info.append(&label(&p.folder_label, &["small", "muted"]));
        }
        let head = section("Chats");
        head.set_margin_top(14);
        self.info.append(&head);
        if chats.is_empty() {
            self.info.append(&label(if p.has_files() { "No chats yet" } else { "Chats start once the download finishes." }, &["dim"]));
        } else {
            let list = gtk::ListBox::builder().selection_mode(gtk::SelectionMode::None).build();
            list.add_css_class("files");
            for chat in chats {
                let line = gtk::Box::builder().spacing(8).build();
                line.append(&gtk::Label::builder().label(chat.display_title()).xalign(0.0).hexpand(true).ellipsize(gtk::pango::EllipsizeMode::End).build());
                let time = gtk::Label::new(Some(&chat_list::when_label(chat.updated_at, now, offset)));
                time.add_css_class("chat-time");
                line.append(&time);
                list.append(&gtk::ListBoxRow::builder().child(&line).build());
            }
            let (app2, ids) = (Rc::downgrade(app), chats.iter().map(|c| c.id.clone()).collect::<Vec<_>>());
            list.connect_row_activated(move |_, row| {
                if let (Some(app), Some(id)) = (app2.upgrade(), ids.get(row.index().max(0) as usize)) {
                    app.open_chat(id, true);
                }
            });
            self.info.append(&list);
        }
        let new = pill("New chat", false);
        new.set_halign(gtk::Align::Start);
        new.set_sensitive(p.can_new_chat());
        let (app2, id) = (Rc::downgrade(app), p.id.clone());
        new.connect_clicked(move |_| {
            if let Some(app) = app2.upgrade() {
                app.new_project_chat(&id);
            }
        });
        self.info.append(&new);
        self.work.set_project(Some(p.clone()));
        self.lay_out();
    }
}

/// Every project of the profile, and the place to make one.
pub struct AllProjects {
    pub root: adw::ToolbarView,
    pub menu_button: gtk::Button,
    list: gtk::ListBox,
    ids: RefCell<Vec<String>>,
    pub name: gtk::Entry,
    create: gtk::Button,
    problem: gtk::Label,
    empty: gtk::Label,
    old_head: gtk::Label,
    old: gtk::Box,
}

impl AllProjects {
    pub fn new() -> AllProjects {
        let menu_button = gtk::Button::builder().icon_name("sidebar-show-symbolic").tooltip_text("Chats").visible(false).build();
        menu_button.add_css_class("icon");
        let title = gtk::Label::new(Some("Projects"));
        title.add_css_class("chat-title");
        let header = adw::HeaderBar::builder().title_widget(&title).build();
        header.pack_start(&menu_button);
        let name = gtk::Entry::builder().placeholder_text("New project").max_length(60).hexpand(true).build();
        name.add_css_class("field");
        let create = pill("Create", false);
        create.set_sensitive(false);
        create.set_valign(gtk::Align::Center);
        let make = gtk::Box::builder().spacing(8).build();
        make.append(&name);
        make.append(&create);
        let problem = label("", &["small", "error-text"]);
        problem.set_visible(false);
        let list = gtk::ListBox::builder().selection_mode(gtk::SelectionMode::None).build();
        list.add_css_class("files");
        let empty = label("No projects yet", &["dim"]);
        let body = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(12).margin_top(12).margin_bottom(24).margin_start(20).margin_end(20).build();
        body.append(&make);
        body.append(&problem);
        body.append(&empty);
        body.append(&list);
        let old_head = section("Archived");
        old_head.set_margin_top(14);
        old_head.set_visible(false);
        let old = gtk::Box::builder().orientation(gtk::Orientation::Vertical).visible(false).build();
        old.add_css_class("card");
        body.append(&old_head);
        body.append(&old);
        let clamp = adw::Clamp::builder().unit(adw::LengthUnit::Px).maximum_size(720).child(&body).build();
        let scroller = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).vexpand(true).child(&clamp).build();
        let root = adw::ToolbarView::new();
        root.add_top_bar(&header);
        root.set_content(Some(&scroller));
        AllProjects { root, menu_button, list, ids: RefCell::new(Vec::new()), name, create, problem, empty, old_head, old }
    }

    pub fn show(&self, app: &Rc<App>, all: &[Project], archived: &[Project]) {
        while let Some(row) = self.list.first_child() {
            self.list.remove(&row);
        }
        clear(&self.old);
        for p in archived {
            let line = gtk::Box::builder().spacing(12).build();
            line.add_css_class("setting");
            line.append(&gtk::Label::builder().label(&p.name).xalign(0.0).hexpand(true).ellipsize(gtk::pango::EllipsizeMode::End).build());
            let restore = pill("Restore", false);
            restore.set_valign(gtk::Align::Center);
            let (weak, id) = (Rc::downgrade(app), p.id.clone());
            restore.connect_clicked(move |b| {
                if let Some(app) = weak.upgrade() {
                    b.set_sensitive(false);
                    app.archive_project(&id, false);
                }
            });
            line.append(&restore);
            self.old.append(&line);
        }
        self.old_head.set_visible(!archived.is_empty());
        self.old.set_visible(!archived.is_empty());
        let (now, offset) = clock();
        for p in all {
            self.list.append(&gtk::ListBoxRow::builder().child(&project_row(p, now, offset)).build());
        }
        *self.ids.borrow_mut() = all.iter().map(|p| p.id.clone()).collect();
        self.empty.set_visible(all.is_empty());
        self.list.set_visible(!all.is_empty());
    }

    pub fn say(&self, problem: Option<&str>) {
        self.problem.set_label(problem.unwrap_or(""));
        self.problem.set_visible(problem.is_some());
    }

    pub fn wire(&self, app: &Rc<App>) {
        let app2 = Rc::downgrade(app);
        self.list.connect_row_activated(move |_, row| {
            let Some(app) = app2.upgrade() else { return };
            let id = app.shell.all_projects.ids.borrow().get(row.index().max(0) as usize).cloned();
            if let Some(id) = id {
                app.open_project(&id);
            }
        });
        let create = self.create.clone();
        self.name.connect_changed(move |e| create.set_sensitive(!e.text().trim().is_empty()));
        let app2 = Rc::downgrade(app);
        let make = move || {
            if let Some(app) = app2.upgrade() {
                let name = app.shell.all_projects.name.text().to_string();
                app.new_project(&name);
            }
        };
        let make2 = make.clone();
        self.create.connect_clicked(move |_| make());
        self.name.connect_activate(move |_| make2());
    }
}

/// A project as a row: its name, and what is going on in it.
pub fn project_row(p: &Project, now: i64, offset: i64) -> gtk::Box {
    let line = projects::state_line(p, now, offset);
    let name = gtk::Label::builder().label(&p.name).xalign(0.0).hexpand(true).ellipsize(gtk::pango::EllipsizeMode::End).build();
    let top = gtk::Box::builder().spacing(8).build();
    top.append(&name);
    if matches!(line.1, Tone::Act | Tone::Live | Tone::Bad) {
        top.append(&dot(line.1));
    }
    let state = gtk::Label::builder().label(&line.0).xalign(0.0).ellipsize(gtk::pango::EllipsizeMode::End).build();
    state.add_css_class("small");
    state.add_css_class(if line.1 == Tone::Quiet { "muted" } else { tone_class(line.1) });
    let row = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(1).build();
    row.append(&top);
    row.append(&state);
    row
}
