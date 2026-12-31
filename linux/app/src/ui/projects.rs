//! Projects: the page of one project, the list of all of them, and the work panel (changes,
//! checks, Ship) that sits beside a project's chat in a wide window and on the project's page.
//!
//! Every sentence and every on/off rule comes from `hearth_core::projects`; this file only
//! lays them out. Text that will run on the server (a check command, a ship step) is shown
//! exactly, with hidden characters written out, as approvals are.

use hearth_core::listed::{Listed, Lists};
use std::cell::{Cell, RefCell};
use std::rc::{Rc, Weak};

use adw::prelude::*;
use gtk::glib;

use hearth_core::api::{Api, ApiError, ChatSummary, ModelInfo, ModelRef};
use hearth_core::approval as rules;
use hearth_core::chat_list::{self, Mark};
use hearth_core::projects::{self, Changes, Checks, DiffPiece, FileDiff, Opens, Project, ShipPlan, ShipRun, Tone};
use hearth_core::tracker::{self, AgentState, Task, Tracker};

use super::auto_ship::AutoShip;
use super::diff_view::{self, DiffView};
use super::group::{self, Group};
use super::icons;
use super::scale::scaled;
use super::shell::clock;
use super::App;
use crate::{rt, style};

pub fn label(text: &str, classes: &[&str]) -> gtk::Label {
    let l = gtk::Label::builder().label(text).xalign(0.0).wrap(true).wrap_mode(gtk::pango::WrapMode::WordChar).build();
    classes.iter().for_each(|c| l.add_css_class(c));
    l
}

pub fn clear(b: &gtk::Box) {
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

pub fn pill(text: &str, primary: bool) -> gtk::Button {
    let b = gtk::Button::builder().label(text).build();
    b.add_css_class("pill");
    b.add_css_class(if primary { "primary" } else { "outline" });
    b
}

/// Text that will run, exactly, in a box of its own.
pub(super) fn exact(text: &str) -> gtk::Box {
    let l = gtk::Label::builder().label(rules::visible(text)).xalign(0.0).selectable(true).wrap(true).wrap_mode(gtk::pango::WrapMode::Char).build();
    l.add_css_class("mono");
    l.add_css_class("approval-text");
    l.set_hexpand(true);
    let b = gtk::Box::builder().build();
    b.add_css_class("approval-box");
    b.append(&l);
    b
}

/// Puts a button that starts something to sleep for a moment, as with an approval: a press
/// aimed at whatever was drawn there before does not start it.
pub(super) fn asleep_at_first(button: &gtk::Button) {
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
    diff_view: DiffView,
    diff_note: gtk::Label,
    diff_scroll: gtk::ScrolledWindow,
    /// A deleted file or a very large change: what it is, and the button that opens it.
    diff_fold: gtk::Box,
    beside: gtk::CenterBox,
    /// The panel names its project at the top (beside a chat); the project's own page does not.
    titled: bool,
    project: RefCell<Option<Project>>,
    changes: RefCell<Option<Result<Changes, String>>>,
    checks: RefCell<Option<Result<Checks, String>>>,
    ship: RefCell<ShipUi>,
    notice: RefCell<Option<String>>,
    busy: Cell<bool>,
    serial: Cell<u64>,
    /// The ship whose steps were asked for.
    steps_of: RefCell<String>,
    version: gtk::Entry,
    app: RefCell<Weak<App>>,
    on_diff: super::Callback<bool>,
}

impl WorkPanel {
    pub fn new(titled: bool) -> Rc<WorkPanel> {
        let root = gtk::Box::builder().orientation(gtk::Orientation::Vertical).build();
        root.add_css_class("work");
        let head = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(4).visible(titled).build();
        head.add_css_class("work-head");
        let chip_row = gtk::Box::builder().spacing(4).build();
        chip_row.add_css_class("work-tabs");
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
        let changes_box = gtk::Box::builder().orientation(gtk::Orientation::Vertical).build();
        let (checks_box, ship_box) = (group::part(), group::part());

        let back = icons::button("back", "Back to the changes");
        let diff_title = gtk::Label::builder().xalign(0.0).hexpand(true).ellipsize(gtk::pango::EllipsizeMode::Start).build();
        diff_title.add_css_class("strong");
        let diff_counts = gtk::Label::new(None);
        diff_counts.add_css_class("mono");
        diff_counts.add_css_class("dim");
        let diff_head = gtk::Box::builder().spacing(8).build();
        diff_head.append(&back);
        diff_head.append(&diff_title);
        diff_head.append(&diff_counts);
        let diff_view = DiffView::new();
        diff_view.add_css_class("mono");
        diff_view.add_css_class("diff");
        let diff_scroll = gtk::ScrolledWindow::builder().child(&diff_view).hscrollbar_policy(gtk::PolicyType::Never).vscrollbar_policy(gtk::PolicyType::Never).build();
        diff_scroll.add_css_class("approval-box");
        let diff_note = label("", &["small", "muted"]);
        let diff_fold = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(8).visible(false).build();
        let diff_box = group::part();
        diff_box.append(&diff_head);
        diff_box.append(&diff_note);
        diff_box.append(&diff_fold);
        diff_box.append(&diff_scroll);
        let beside = gtk::CenterBox::builder().visible(false).build();
        diff_box.append(&beside);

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
            diff_scroll,
            diff_fold,
            beside,
            titled,
            project: RefCell::new(None),
            changes: RefCell::new(None),
            checks: RefCell::new(None),
            ship: RefCell::new(ShipUi::Idle),
            notice: RefCell::new(None),
            busy: Cell::new(false),
            serial: Cell::new(0),
            steps_of: RefCell::default(),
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
        self.load_steps();
    }

    /// The list says only how a ship stands. Its steps are asked for once, when none came by push.
    fn load_steps(self: &Rc<Self>) {
        let bare = self.project.borrow().as_ref().and_then(|p| Some((p.id.clone(), p.ship.as_ref().filter(|s| s.steps.is_empty())?.id.clone())));
        let Some((id, ship)) = bare else { return };
        if self.steps_of.replace(ship.clone()) == ship {
            return;
        }
        let Some((app, api)) = self.api() else { return };
        let me = self.clone();
        glib::spawn_future_local(async move {
            let project = id.clone();
            let got = rt::net(async move { api.ship(&id).await }).await;
            // What came by push meanwhile is newer than this answer.
            let bare = me.project.borrow().as_ref().and_then(|p| p.ship.as_ref()).is_some_and(|s| s.id == ship && s.steps.is_empty());
            match got {
                Ok(Some(run)) if bare && run.id == ship => app.ship_news(&project, run),
                Ok(_) => {}
                Err(_) => me.steps_of.borrow_mut().clear(),
            }
        });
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
        // Ship is a tab only for a project that can be shipped at all. Beside a chat there is none
        // where shipping is asked for in words.
        let in_words = self.titled && self.app.borrow().upgrade().is_some_and(|a| a.features().ship_chat);
        let ships = !in_words && self.project.borrow().as_ref().is_none_or(projects::offers_ship);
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
        // Words have the panel's margins; the rows of the files reach its edges.
        let said = group::part();
        b.append(&said);
        if !p.has_files() {
            said.append(&label("Changes show here once the download finishes.", &["dim"]));
            return;
        }
        match self.changes.borrow().as_ref() {
            None => said.append(&label(&projects::changes_line(p.changes.as_ref()), &["dim"])),
            Some(Err(why)) => {
                said.append(&label(&format!("Couldn’t load the changes. {why}"), &["error-text"]));
                let again = pill("Try again", false);
                again.set_halign(gtk::Align::Start);
                let me = Rc::downgrade(self);
                again.connect_clicked(move |_| {
                    if let Some(me) = me.upgrade() {
                        me.load();
                    }
                });
                said.append(&again);
            }
            Some(Ok(c)) if c.files.is_empty() => said.append(&label(c.message.as_deref().unwrap_or("No changes"), &["dim"])),
            Some(Ok(c)) => {
                let totals = format!("{} · +{} \u{2212}{}", projects::changes_line(Some(&c.totals)), projects::num(c.totals.additions), projects::num(c.totals.deletions));
                said.append(&label(&totals, &["small", "dim", "changes-total"]));
                let list = group::rows();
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
                    list.append(&group::row(&row));
                }
                let (me, files) = (Rc::downgrade(self), c.files.clone());
                list.connect_row_activated(move |_, row| {
                    if let (Some(me), Some(f)) = (me.upgrade(), files.get(row.index().max(0) as usize)) {
                        me.open_diff(&f.path, &f.counts());
                    }
                });
                b.append(&list);
                if c.truncated {
                    let more = group::part();
                    b.append(&more);
                    more.append(&label(&format!("Showing the first {} of {} files.", projects::num(c.files.len() as i64), projects::num(c.totals.files)), &["small", "muted"]));
                }
                let foot = group::part();
                if !c.others.is_empty() {
                    let others = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(4).build();
                    others.append(&label("Also in this project", &["small", "muted"]));
                    c.others.iter().for_each(|o| others.append(&label(&format!("A second working copy \u{b7} {}", rules::visible(o)), &["dim"])));
                    others.append(&label("Its changes are not in this list, and Ship does not send them.", &["small", "muted"]));
                    foot.append(&others);
                }
                if let Some(with) = c.compared(&p.repo_source, super::shell::clock().1) {
                    foot.append(&label(&with, &["small", "muted", "compared"]));
                }
                if foot.first_child().is_some() {
                    b.append(&foot);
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
        self.draw_beside(path);
        self.diff_fold.set_visible(false);
        self.diff_scroll.set_visible(false);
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
                Ok(diff) => me.draw_diff(&Rc::new(diff), false),
                Err(e) => me.diff_note.set_label(&format!("Couldn’t load the changes. {}", e.plain())),
            }
        });
    }

    /// The files before and after the open one, by name, and "2 of 5" between them.
    fn draw_beside(self: &Rc<Self>, path: &str) {
        let files = self.changes.borrow().as_ref().and_then(|c| c.as_ref().ok().map(|c| c.files.clone())).unwrap_or_default();
        let at = files.iter().position(|f| f.path == path).filter(|_| files.len() > 1);
        self.beside.set_visible(at.is_some());
        let Some(at) = at else { return };
        let step = |to: Option<usize>, icon: &str, what: &str| {
            let holder = gtk::Box::builder().hexpand(true).build();
            if let Some(f) = to.and_then(|i| files.get(i)) {
                let name = gtk::Label::builder().label(rules::visible(f.name())).ellipsize(gtk::pango::EllipsizeMode::Middle).build();
                let inside = gtk::Box::builder().spacing(6).build();
                if what == "Previous file" {
                    inside.append(&icons::image(icon));
                    inside.append(&name);
                } else {
                    inside.append(&name);
                    inside.append(&icons::image(icon));
                    holder.set_halign(gtk::Align::End);
                }
                let b = gtk::Button::builder().child(&inside).tooltip_text(what).build();
                b.add_css_class("quiet");
                b.update_property(&[gtk::accessible::Property::Label(&format!("{what}, {}", f.name()))]);
                let (me, path, counts) = (Rc::downgrade(self), f.path.clone(), f.counts());
                b.connect_clicked(move |_| {
                    if let Some(me) = me.upgrade() {
                        me.open_diff(&path, &counts);
                    }
                });
                holder.append(&b);
            }
            holder
        };
        self.beside.set_start_widget(Some(&step(at.checked_sub(1), "back", "Previous file")));
        let place = label(&format!("{} of {}", at + 1, files.len()), &["small", "muted"]);
        place.set_wrap(false);
        self.beside.set_center_widget(Some(&place));
        self.beside.set_end_widget(Some(&step(Some(at + 1), "chevron", "Next file")));
    }

    /// The changes of the open file. `open`: a folded one was unfolded.
    fn draw_diff(self: &Rc<Self>, diff: &Rc<FileDiff>, open: bool) {
        let pieces = projects::diff_pieces(&diff.diff);
        let (name, status) = {
            let changes = self.changes.borrow();
            let file = changes.as_ref().and_then(|c| c.as_ref().ok()).and_then(|c| c.files.iter().find(|f| f.path == diff.path));
            let name = diff.path.rsplit('/').next().unwrap_or_default().to_owned();
            (rules::visible(&name), file.map(|f| f.status.clone()).unwrap_or_default())
        };
        let opens = projects::opens(&name, &status, diff.binary, &pieces);
        clear(&self.diff_fold);
        self.diff_fold.set_visible(false);
        match opens {
            Opens::Nothing(why) => {
                self.diff_note.set_label(&why);
                self.diff_note.set_visible(true);
            }
            Opens::Folded { title, about, button } if !open => {
                self.diff_note.set_visible(false);
                self.diff_fold.append(&label(title, &["strong"]));
                self.diff_fold.append(&label(&about, &["dim"]));
                let b = pill(button, false);
                b.set_halign(gtk::Align::Start);
                let (me, diff) = (Rc::downgrade(self), diff.clone());
                b.connect_clicked(move |_| {
                    if let Some(me) = me.upgrade() {
                        me.draw_diff(&diff, true);
                        me.diff_view.grab_focus();
                    }
                });
                self.diff_fold.append(&b);
                self.diff_fold.set_visible(true);
            }
            _ => {
                self.diff_note.set_label("The rest of this file is too long to show here. The numbers at the top count all of it.");
                self.diff_note.set_visible(diff.truncated);
                self.write_diff(pieces);
                self.diff_scroll.set_visible(true);
            }
        }
    }

    fn write_diff(&self, pieces: Vec<DiffPiece>) {
        let buffer = gtk::TextBuffer::new(None);
        let pal = style::palette(adw::StyleManager::default().is_dark());
        let wash = |hex: &str| {
            let mut c = gtk::gdk::RGBA::parse(hex).unwrap_or(gtk::gdk::RGBA::BLACK);
            c.set_alpha(0.16);
            c
        };
        let muted = gtk::gdk::RGBA::parse(pal.muted).unwrap_or(gtk::gdk::RGBA::BLACK);
        self.diff_view.set_grounds(wash(pal.success), wash(pal.error));
        let add = buffer.create_tag(Some(diff_view::ADD), &[]);
        let del = buffer.create_tag(Some(diff_view::DEL), &[]);
        let place = buffer.create_tag(Some("place"), &[("foreground-rgba", &muted), ("pixels-above-lines", &8i32)]);
        let mut end = buffer.end_iter();
        for (i, piece) in pieces.into_iter().enumerate() {
            let (text, tag) = match piece {
                DiffPiece::Place(p) => (p, place.as_ref()),
                DiffPiece::Gap(n) => (if n == 1 { "1 line the same".to_owned() } else { format!("{} lines the same", projects::num(n)) }, place.as_ref()),
                DiffPiece::Line('+', t) => (format!("+ {}", rules::visible(&t)), add.as_ref()),
                DiffPiece::Line('-', t) => (format!("\u{2212} {}", rules::visible(&t)), del.as_ref()),
                DiffPiece::Line(_, t) => (format!("  {}", rules::visible(&t)), None),
            };
            // A line ends the one before it, so that nothing empty is under the last one.
            let line = if i == 0 { text } else { format!("\n{text}") };
            match tag {
                Some(tag) => buffer.insert_with_tags(&mut end, &line, &[tag]),
                None => buffer.insert(&mut end, &line),
            }
        }
        self.diff_view.set_buffer(Some(&buffer));
    }

    /// The text of the open diff, for the walk.
    pub fn diff_text(&self) -> String {
        let b = self.diff_view.buffer();
        b.text(&b.start_iter(), &b.end_iter(), false).to_string()
    }

    fn act(self: &Rc<Self>, lost: &'static str, what: impl std::future::Future<Output = Result<(), ApiError>> + Send + 'static) {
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
                *me.notice.borrow_mut() = Some(if e == ApiError::Unreachable { lost.to_owned() } else { e.plain() });
            }
            me.load();
            me.draw();
        });
    }

    /// "Fix the checks": sends what failed to a chat of the project. None when it has no chat.
    fn fix_row(&self, p: &Project, c: &Checks) -> Option<gtk::Box> {
        let (app, _) = self.api()?;
        let (_, title) = app.fix_chat(&p.id).filter(|_| !p.archived)?;
        let button = pill("Fix the checks", false);
        button.set_halign(gtk::Align::Start);
        let (app, id, message) = (Rc::downgrade(&app), p.id.clone(), projects::fix_message(c, p.checks.summary.as_deref()));
        button.connect_clicked(move |b| {
            b.set_sensitive(false);
            if let Some(app) = app.upgrade() {
                app.fix_checks(&id, &message);
            }
        });
        let row = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(6).build();
        row.append(&button);
        row.append(&label(&format!("Sends what failed to “{title}”"), &["small", "dim"]));
        Some(row)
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
            b.append(&label(&format!("Couldn’t load the checks. {why}"), &["error-text"]));
        }
        let Some(Ok(c)) = checks.as_ref() else { return };
        if let Some(reason) = c.reason.as_deref().filter(|_| c.command.is_none()).and_then(projects::checks_reason) {
            b.append(&label(reason, &["small", "dim"]));
        }
        if let Some(command) = &c.command {
            b.append(&label(if c.needs_accept() { "AGENTS.md asks to run this as the check. It runs only after you accept it as written." } else { "Runs" }, &["small", "dim"]));
            b.append(&exact(command));
            let buttons = gtk::Box::builder().spacing(8).build();
            if c.needs_accept() {
                buttons.append(&self.accept("Accept", &p.id, "checks", command));
            } else {
                let run = pill(if c.status == projects::CheckStatus::Running { "Running" } else { "Run checks" }, false);
                run.set_sensitive(c.can_run() && !self.busy.get() && !p.archived);
                let (me, id) = (Rc::downgrade(self), p.id.clone());
                run.connect_clicked(move |_| {
                    let Some(me) = me.upgrade() else { return };
                    let Some((_, api)) = me.api() else { return };
                    let id = id.clone();
                    me.act("Couldn’t start the checks: no connection.", async move { api.run_checks(&id).await });
                });
                buttons.append(&run);
            }
            b.append(&buttons);
        }
        if let Some(notice) = self.notice.borrow().as_ref() {
            b.append(&label(notice, &["small", "error-text"]));
        }
        if c.status == projects::CheckStatus::Failed && !c.stale {
            if let Some(fix) = self.fix_row(&p, c) {
                b.append(&fix);
            }
            for failure in &c.failures {
                b.append(&label(&rules::visible(failure), &["small"]));
            }
            if !c.output.trim().is_empty() {
                b.append(&exact(c.output.trim_end()));
            }
        }
        self.draw_test_build(&p.id, &c.test_build);
    }

    /// The button that lets the server run `command`, exactly as shown above it.
    fn accept(self: &Rc<Self>, text: &str, id: &str, kind: &'static str, command: &str) -> gtk::Button {
        let accept = pill(text, false);
        if self.busy.get() {
            accept.set_sensitive(false);
        } else {
            asleep_at_first(&accept);
        }
        let (me, id, command) = (Rc::downgrade(self), id.to_owned(), command.to_owned());
        accept.connect_clicked(move |_| {
            let Some(me) = me.upgrade() else { return };
            let Some((_, api)) = me.api() else { return };
            let (id, command) = (id.clone(), command.clone());
            me.act("Not saved: no connection.", async move { api.accept_checks(&id, kind, &command).await.map(|_| ()) });
        });
        accept
    }

    /// The test build: its command while it waits for a yes, how it goes, and the way to get it.
    fn draw_test_build(self: &Rc<Self>, id: &str, t: &projects::TestBuild) {
        let b = &self.checks_box;
        let line = t.line();
        if line.is_none() && !t.needs_accept() {
            return;
        }
        let head = label("Test build", &["group-title"]);
        head.set_margin_top(14);
        b.append(&head);
        if let Some(line) = &line {
            b.append(&state_row(&(rules::visible(&line.0), line.1)));
        }
        if let Some(command) = t.command.as_ref().filter(|_| t.needs_accept()) {
            b.append(&label("Hearth has not run this either. It builds a test build after the checks pass, once you say it may.", &["small", "dim"]));
            b.append(&exact(command));
            let allow = self.accept("Allow this command", id, "testBuild", command);
            allow.set_halign(gtk::Align::Start);
            b.append(&allow);
        }
        if let Some(url) = t.url.clone().filter(|_| t.status == "ready") {
            let get = pill("Download", false);
            get.set_halign(gtk::Align::Start);
            get.set_tooltip_text(Some(&url));
            get.connect_clicked(move |b| {
                let window = b.root().and_downcast::<gtk::Window>();
                gtk::UriLauncher::new(&url).launch(window.as_ref(), gtk::gio::Cancellable::NONE, |_| {});
            });
            b.append(&get);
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
                Err(ApiError::Unreachable) => ShipUi::Failed("No connection. Nothing was changed.".to_owned()),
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
            // As on the phone: a tick, or a cross, where the step has ended.
            match s.status.as_str() {
                "done" | "failed" if run => {
                    let mark = icons::image(if s.status == "done" { "check" } else { "close" });
                    mark.add_css_class("step-mark");
                    mark.add_css_class(tone_class(s.tone()));
                    head.append(&mark);
                }
                _ => head.append(&label(&format!("{}", i + 1), &["muted", "step-n"])),
            }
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
                            me.act("Couldn’t stop it: no connection. It is still shipping.", async move { api.ship_stop(&id).await });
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

/// The first choice of the model list: no model of the project's own.
pub const OWN_MODEL: &str = "The profile’s own";

/// A chat's row as it was drawn: its id, title, day and dot.
type ChatDrawn = (String, String, String, Mark);

/// One project: its state, its chats, and its work.
pub struct ProjectPage {
    pub root: adw::ToolbarView,
    pub menu_button: gtk::Button,
    title: gtk::Label,
    /// The line under the title: how the project stands, and where it is.
    state: gtk::Box,
    /// What is in the way: a download, a repo that was not made.
    news: gtk::Box,
    /// The Tracker board, first in the groups when the server offers it.
    tracker: gtk::Box,
    tracker_data: RefCell<Option<Result<Tracker, String>>>,
    tracker_serial: Cell<u64>,
    /// What the assistant put here.
    cards: gtk::Box,
    pub pieces: super::home::Pieces,
    chats: Group,
    new_chat: gtk::Button,
    /// What the chats were drawn from: other news leaves them alone, and the keyboard in them.
    chats_drawn: RefCell<Option<Vec<ChatDrawn>>>,
    has_files: Cell<bool>,
    /// The rows here stay, so the open list of models is not closed by a push.
    settings: Group,
    pub agents: gtk::Button,
    agents_value: gtk::Label,
    pub auto: Rc<AutoShip>,
    pub model: gtk::MenuButton,
    model_name: gtk::Label,
    model_list: gtk::ListBox,
    /// What the rows of the model list pick; the first is the profile's own.
    models: RefCell<Vec<ModelInfo>>,
    /// The project's own model, when it has one.
    own_model: RefCell<Option<ModelRef>>,
    /// The groups, and under them the work where it has no pane.
    left: gtk::ScrolledWindow,
    groups: gtk::Box,
    under: gtk::Box,
    pane: gtk::ScrolledWindow,
    /// What the pane scrolls.
    beside: gtk::Box,
    pub work: Rc<WorkPanel>,
    roomy: Cell<bool>,
    /// Rename and Archive.
    more: gtk::MenuButton,
    pub rename: gtk::Entry,
    rename_button: gtk::Button,
    archive: gtk::Button,
    to_chats: ToChats,
    problem: gtk::Label,
    shown: RefCell<Option<(String, String)>>,
}

/// "Turn back into chats" in the project's menu: a press asks in place, a second one does it.
struct ToChats {
    root: gtk::Box,
    first: gtk::Button,
    ask: gtk::Box,
    words: gtk::Label,
    yes: gtk::Button,
    no: gtk::Button,
}

impl ToChats {
    fn new() -> ToChats {
        let root = gtk::Box::builder().spacing(8).build();
        let mark = icons::image("chat");
        mark.set_valign(gtk::Align::Start);
        mark.set_margin_top(8);
        let first = pill("Turn back into chats", false);
        first.set_halign(gtk::Align::Start);
        let words = label("", &["small", "dim"]);
        words.set_max_width_chars(34);
        let (yes, no) = (pill("Turn back", false), pill("Cancel", false));
        let buttons = gtk::Box::builder().spacing(8).build();
        buttons.append(&yes);
        buttons.append(&no);
        let ask = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(8).visible(false).build();
        ask.append(&words);
        ask.append(&buttons);
        root.append(&mark);
        root.append(&first);
        root.append(&ask);
        ToChats { root, first, ask, words, yes, no }
    }

    fn asks(&self, on: bool) {
        self.first.set_visible(!on);
        self.ask.set_visible(on);
        if on {
            asleep_at_first(&self.yes);
        }
    }

    fn wire(&self, app: &Rc<App>) {
        let me = |app: &Weak<App>| app.upgrade().filter(|a| a.shell.project_page.shown.borrow().is_some());
        for (button, on) in [(&self.first, true), (&self.no, false)] {
            let app = Rc::downgrade(app);
            button.connect_clicked(move |_| {
                if let Some(app) = me(&app) {
                    app.shell.project_page.to_chats.asks(on);
                }
            });
        }
        let app = Rc::downgrade(app);
        self.yes.connect_clicked(move |b| {
            let Some(app) = me(&app) else { return };
            b.set_sensitive(false);
            let shown = app.shell.project_page.shown.borrow().clone();
            if let Some((id, name)) = shown {
                app.project_to_chats(&id, &name);
            }
        });
    }

    /// There only when it can be done: not while the project works, downloads or ships.
    fn show(&self, app: &App, p: &Project) {
        let on = app.session.borrow().as_ref().is_some_and(|s| s.features.to_chats) && projects::can_archive(p) && p.state != projects::State::Cloning;
        self.root.set_visible(on);
        self.words.set_label(&projects::to_chats_ask(p));
        if !on {
            self.asks(false);
        }
    }
}

impl ProjectPage {
    pub fn new() -> ProjectPage {
        let menu_button = icons::button("menu", "Chats");
        menu_button.set_visible(false);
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
        name_line.append(&icons::image("edit"));
        name_line.append(&rename);
        name_line.append(&rename_button);
        let menu = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(10).margin_top(10).margin_bottom(10).margin_start(10).margin_end(10).build();
        menu.append(&name_line);
        menu.append(&problem);
        let archive_line = gtk::Box::builder().spacing(8).build();
        archive_line.append(&icons::image("download"));
        archive_line.append(&archive);
        menu.append(&archive_line);
        let to_chats = ToChats::new();
        menu.append(&to_chats.root);
        let popover = gtk::Popover::builder().child(&scaled(&menu)).build();
        let more = icons::menu_button("more", "Rename or archive");
        more.set_popover(Some(&popover));
        header.pack_end(&more);
        let state = gtk::Box::builder().spacing(16).build();
        state.add_css_class("project-head");
        let tracker = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(16).visible(false).build();
        let news = group::part();
        news.add_css_class("group");
        let chats = Group::new("Chats");
        let new_line = gtk::Box::builder().spacing(8).halign(gtk::Align::Center).build();
        new_line.append(&icons::image("plus"));
        new_line.append(&gtk::Label::new(Some("New chat")));
        // The first thing here, and not in the accent color: that is Ship's, when there is one.
        let new_chat = gtk::Button::builder().child(&new_line).build();
        new_chat.set_css_classes(&["pill", "outline", "lead"]);

        let model_name = gtk::Label::new(None);
        let model_list = gtk::ListBox::builder().selection_mode(gtk::SelectionMode::None).width_request(280).build();
        super::group::one_stop(&model_list);
        model_list.add_css_class("models");
        let model_scroll = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).propagate_natural_height(true).max_content_height(300).child(&model_list).build();
        let model_pop = gtk::Popover::builder().child(&scaled(&model_scroll)).has_arrow(false).halign(gtk::Align::End).build();
        model_pop.add_css_class("picker");
        let model = gtk::MenuButton::builder().child(&group::value_below("Model", "What new chats here start with", &model_name)).popover(&model_pop).build();
        model.add_css_class("row");
        let auto = AutoShip::new();
        let agents_value = gtk::Label::new(None);
        let agents = gtk::Button::builder().child(&group::value_line("AGENTS.md", "Claude and the local models both follow it", &agents_value, false)).build();
        agents.add_css_class("row");
        let settings = Group::new("Settings");
        settings.body.append(&model);
        settings.body.append(&auto.root);
        settings.body.append(&agents);

        let groups = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(16).build();
        groups.append(&tracker);
        groups.append(&news);
        let cards = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(16).visible(false).build();
        groups.append(&new_chat);
        groups.append(&cards);
        groups.append(&chats.root);
        let work = WorkPanel::new(false);
        let under = gtk::Box::builder().orientation(gtk::Orientation::Vertical).overflow(gtk::Overflow::Hidden).build();
        under.add_css_class("group");
        let column = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(16).margin_top(16).margin_bottom(24).margin_start(16).margin_end(16).build();
        column.append(&groups);
        column.append(&under);
        column.append(&settings.root);
        // The groups take the whole width up to the limit, whatever is in them: a clamp that
        // eases towards its limit makes them move when their content changes.
        let clamp = adw::Clamp::builder().unit(adw::LengthUnit::Px).maximum_size(960).tightening_threshold(960).child(&column).build();
        let scroller = || gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).vexpand(true).hexpand(true).build();
        let (left, pane) = (scroller(), scroller());
        left.set_child(Some(&clamp));
        super::rubber::band(&left);
        let beside = gtk::Box::builder().orientation(gtk::Orientation::Vertical).build();
        pane.set_child(Some(&beside));
        super::rubber::band(&pane);
        pane.add_css_class("work-pane");
        let cols = gtk::Box::builder().homogeneous(true).vexpand(true).build();
        cols.append(&left);
        cols.append(&pane);
        let body = gtk::Box::builder().orientation(gtk::Orientation::Vertical).build();
        body.append(&state);
        body.append(&cols);
        let root = adw::ToolbarView::new();
        root.add_top_bar(&header);
        root.set_content(Some(&body));
        ProjectPage {
            root,
            menu_button,
            title,
            state,
            news,
            tracker,
            tracker_data: RefCell::new(None),
            tracker_serial: Cell::new(0),
            pieces: super::home::Pieces::new(&cards),
            cards,
            chats,
            new_chat,
            chats_drawn: RefCell::new(None),
            has_files: Cell::new(false),
            settings,
            agents,
            agents_value,
            auto,
            model,
            model_name,
            model_list,
            models: RefCell::new(Vec::new()),
            own_model: RefCell::new(None),
            left,
            groups,
            under,
            pane,
            beside,
            work,
            roomy: Cell::new(false),
            more,
            rename,
            rename_button,
            archive,
            to_chats,
            problem,
            shown: RefCell::new(None),
        }
    }

    pub fn wire(&self, app: &Rc<App>) {
        self.auto.bind(app);
        for (button, act) in [(&self.new_chat, App::new_project_chat as fn(&Rc<App>, &str)), (&self.agents, App::open_agents)] {
            let weak = Rc::downgrade(app);
            button.connect_clicked(move |_| {
                let Some(app) = weak.upgrade() else { return };
                let id = app.shell.project_page.shown.borrow().as_ref().map(|(id, _)| id.clone());
                if let Some(id) = id {
                    act(&app, &id);
                }
            });
        }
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
        self.to_chats.wire(app);
        let weak = Rc::downgrade(app);
        if let Some(popover) = self.model.popover() {
            popover.connect_show(move |_| {
                if let Some(app) = weak.upgrade() {
                    app.shell.project_page.read_models(&app);
                }
            });
        }
        let weak = Rc::downgrade(app);
        self.model_list.connect_row_activated(move |_, row| {
            let Some(app) = weak.upgrade() else { return };
            let page = &app.shell.project_page;
            let Some((id, _)) = page.shown.borrow().clone() else { return };
            let picked = match row.index() {
                0 => None,
                n => match page.models.borrow().get(n as usize - 1) {
                    Some(m) if m.usable => Some(m.model_ref()),
                    _ => return,
                },
            };
            page.model.popdown();
            app.project_call(&id, |api, id| async move { api.set_project_model(&id, picked.as_ref()).await });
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

    /// The models of this profile, for the list that just opened.
    fn read_models(&self, app: &Rc<App>) {
        self.draw_models(None);
        let (Some((api, profile, _)), generation) = (app.place(), app.generation()) else { return };
        let app = app.clone();
        glib::spawn_future_local(async move {
            let asked = profile.clone();
            let got = rt::net(async move { api.models_for_profile(&asked).await }).await;
            if app.generation() != generation || !app.shows_profile(&profile) {
                return;
            }
            let page = &app.shell.project_page;
            let problem = got.as_ref().err().map(|e| format!("Couldn’t read the models. {}", e.plain()));
            if let Ok(models) = got {
                page.models.replace(models);
            }
            page.draw_models(problem.as_deref());
        });
    }

    fn draw_models(&self, problem: Option<&str>) {
        while let Some(row) = self.model_list.first_child() {
            self.model_list.remove(&row);
        }
        let add = |name: &str, under: &str, on: bool, usable: bool| {
            let cell = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(1).build();
            cell.append(&label(name, if on { &["accent-text"] } else { &[] }));
            if !under.is_empty() {
                cell.append(&label(under, &["small", "muted"]));
            }
            self.model_list.append(&gtk::ListBoxRow::builder().child(&cell).sensitive(usable).activatable(usable).build());
        };
        let own = self.own_model.borrow().clone();
        add(OWN_MODEL, "Whatever this profile starts chats with", own.is_none(), true);
        for m in self.models.borrow().iter() {
            let on = own.as_ref().is_some_and(|o| o.same(&m.model_ref()));
            add(m.label(), if m.usable { &m.description } else { &m.reason }, on, m.usable);
        }
        if let Some(problem) = problem {
            add(problem, "", false, false);
        }
    }

    /// Opens the list of models (dev walk).
    pub fn open_models(&self) {
        // The Settings group sits below the Tracker board, often out of the scrolled
        // column's view; a popover opened from an unseen parent gets no allocation.
        let adj = self.left.vadjustment();
        adj.set_value(adj.upper() - adj.page_size());
        self.model.popup();
    }

    /// Picks a model by the name shown, as a press on its row (dev walk).
    pub fn pick_model(&self, name: &str) -> bool {
        let at = if name == OWN_MODEL { Some(0) } else { self.models.borrow().iter().position(|m| m.label() == name).map(|n| n + 1) };
        let row = at.and_then(|n| self.model_list.row_at_index(n as i32));
        row.is_some_and(|row| {
            self.model_list.emit_by_name::<()>("row-activated", &[&row]);
            true
        })
    }

    /// The model the page names (dev walk).
    pub fn model_text(&self) -> String {
        self.model_name.label().to_string()
    }

    /// A refusal, under the name box of the menu.
    pub fn say(&self, problem: Option<&str>) {
        self.problem.set_label(problem.unwrap_or(""));
        self.problem.set_visible(problem.is_some());
    }

    pub fn close_menu(&self) {
        self.more.popdown();
        self.to_chats.asks(false);
        self.say(None);
    }

    /// Takes the question of "Turn back into chats" away again; the menu stays open.
    pub fn close_menu_ask(&self) {
        self.to_chats.asks(false);
    }

    /// The menu, open, and what is in it (dev walk).
    pub fn open_menu(&self) -> gtk::Widget {
        self.more.popup();
        self.more.popover().map(|p| p.upcast()).unwrap_or_else(|| self.to_chats.root.clone().upcast())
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

    /// Where the groups and the work are in the page: left edge and width of each (dev walk).
    pub fn columns(&self) -> [i32; 4] {
        let at = |w: &gtk::Widget| w.compute_bounds(&self.root).map(|b| (b.x().round() as i32, b.width().round() as i32)).unwrap_or((-1, -1));
        let (a, b) = (at(self.groups.upcast_ref()), at(self.work.root.upcast_ref()));
        [a.0, a.1, b.0, b.1]
    }

    pub fn lay_out(&self) {
        let (diff, roomy) = (self.work.tab() == "diff", self.roomy.get());
        let work = &self.work.root;
        if roomy && !work.is_ancestor(&self.pane) {
            if work.parent().is_some() {
                self.under.remove(work);
            }
            self.beside.append(work);
        } else if !roomy && work.parent().as_ref() != Some(self.under.upcast_ref()) {
            if work.parent().is_some() {
                self.beside.remove(work);
            }
            self.under.append(work);
        }
        self.pane.set_visible(roomy);
        self.under.set_visible(!roomy);
        self.left.set_visible(!(roomy && diff));
        self.groups.set_visible(!diff);
        self.settings.root.set_visible(!diff && self.has_files.get());
    }

    pub fn show(&self, app: &Rc<App>, p: &Project, chats: &[ChatSummary], listed: Listed) {
        self.title.set_label(&p.name);
        let another = self.shown.borrow().as_ref().map(|(id, _)| id.as_str()) != Some(p.id.as_str());
        self.shown.replace(Some((p.id.clone(), p.name.clone())));
        if another {
            self.close_menu();
        }
        // Archive is there only when it can be done: not while the project works, downloads or ships.
        self.archive.set_visible(projects::can_archive(p));
        self.to_chats.show(app, p);
        if app.features().project_tracker {
            self.tracker.set_visible(true);
            self.load_tracker(app, &p.id);
        } else {
            // The flag is off: no board, and no fetch for one that is no longer wanted.
            self.tracker_serial.set(self.tracker_serial.get() + 1);
            *self.tracker_data.borrow_mut() = None;
            clear(&self.tracker);
            self.tracker.set_visible(false);
        }
        clear(&self.state);
        let (now, offset) = clock();
        let state = state_row(&projects::state_line(p, now, offset));
        state.set_hexpand(true);
        self.state.append(&state);
        let place = gtk::Label::builder().label(&p.folder_label).ellipsize(gtk::pango::EllipsizeMode::End).build();
        place.add_css_class("small");
        place.add_css_class("muted");
        self.state.append(&place);
        clear(&self.news);
        if p.download.is_some() {
            self.news.append(&super::new_project::download_box(app, p));
        } else if let Some(said) = app.project_note(&p.id) {
            self.news.append(&label(&said, &["small", "error-text"]));
        }
        if let Some(why) = app.repo_note(p) {
            self.news.append(&label(&why, &["warning-text"]));
            let again = pill("Try again", false);
            again.set_halign(gtk::Align::Start);
            let (weak, id) = (Rc::downgrade(app), p.id.clone());
            again.connect_clicked(move |b| {
                if let Some(app) = weak.upgrade() {
                    b.set_sensitive(false);
                    b.set_label("Making the repo");
                    app.make_repo(&id);
                }
            });
            self.news.append(&again);
        }
        self.news.set_visible(self.news.first_child().is_some());
        app.draw_page_of(p);
        self.draw_chats(app, p, chats, listed);
        self.new_chat.set_sensitive(p.can_new_chat());
        self.auto.show(app, p);
        self.own_model.replace(p.model.clone());
        self.model_name.set_label(&p.model.as_ref().map(|m| if m.name.is_empty() { m.id.clone() } else { m.name.clone() }).unwrap_or_else(|| OWN_MODEL.to_owned()));
        self.model.set_sensitive(!p.archived);
        self.has_files.set(p.has_files());
        let lines = p.agents.as_ref().map(|(n, _)| if *n == 1 { "1 line".to_owned() } else { format!("{} lines", projects::num(*n)) });
        self.agents_value.set_label(lines.as_deref().unwrap_or("None yet"));
        self.work.set_project(Some(p.clone()));
        self.lay_out();
    }

    /// Fetches the Tracker board for `id` and draws it as it comes. Read-only in v1: there is
    /// no move, claim or approve call behind the board yet, so cards only open a detail view.
    fn load_tracker(&self, app: &Rc<App>, id: &str) {
        let Some(api) = app.session.borrow().as_ref().map(|s| s.api.clone()) else { return };
        self.tracker_serial.set(self.tracker_serial.get() + 1);
        let serial = self.tracker_serial.get();
        *self.tracker_data.borrow_mut() = None;
        self.draw_tracker(app, None);
        let (app, id) = (app.clone(), id.to_owned());
        glib::spawn_future_local(async move {
            let id_for_call = id.clone();
            let got = rt::net(async move { api.project_tracker(&id_for_call).await }).await;
            let page = &app.shell.project_page;
            if page.tracker_serial.get() != serial || page.shown.borrow().as_ref().is_none_or(|(sid, _)| sid != &id) {
                return;
            }
            *page.tracker_data.borrow_mut() = Some(got.map_err(|e| e.plain()));
            page.draw_tracker(&app, page.tracker_data.borrow().as_ref());
        });
    }

    /// Draws the board from `data` (`None` while it is being fetched). A summary line, then
    /// the five column groups in board order, each with its task cards.
    fn draw_tracker(&self, app: &Rc<App>, data: Option<&Result<Tracker, String>>) {
        clear(&self.tracker);
        let summary = group::part();
        summary.add_css_class("group");
        summary.append(&label("Tracker", &["group-title"]));
        self.tracker.append(&summary);
        match data {
            None => summary.append(&label("Loading the Tracker…", &["dim"])),
            Some(Err(why)) => {
                summary.append(&label(&format!("Couldn’t load the Tracker. {why}"), &["error-text"]));
                let again = pill("Try again", false);
                again.set_halign(gtk::Align::Start);
                let (weak, id) = (Rc::downgrade(app), self.shown.borrow().as_ref().map(|(id, _)| id.clone()).unwrap_or_default());
                again.connect_clicked(move |_| {
                    if let Some(app) = weak.upgrade() {
                        app.shell.project_page.load_tracker(&app, &id);
                    }
                });
                summary.append(&again);
            }
            Some(Ok(board)) => {
                let counts = tracker::counts(board).iter().map(|(column, n)| format!("{} {}", column.label(), n)).collect::<Vec<_>>().join(" · ");
                let running = board.agents.iter().filter(|a| a.state == AgentState::Running).count();
                let agents = if running == 0 {
                    "No agents running".to_owned()
                } else if running == 1 {
                    "1 agent running".to_owned()
                } else {
                    format!("{running} agents running")
                };
                summary.append(&label(&format!("{counts} · {agents}"), &["small", "dim"]));
                summary.append(&label("Read only for now: tasks cannot be moved or claimed here yet.", &["small", "muted"]));
                for column in tracker::COLUMNS {
                    let group = Group::new(column.label());
                    let tasks = tracker::tasks_in_column(board, column);
                    if tasks.is_empty() {
                        group.body.append(&label("No tasks here.", &["dim"]));
                    } else {
                        let list = group::rows();
                        for task in &tasks {
                            let cell = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(2).build();
                            cell.append(&label(&task.title, &["strong"]));
                            let line = task.card_line();
                            if !line.is_empty() {
                                cell.append(&label(&line, &["small", "dim"]));
                            }
                            if task.blocked {
                                cell.append(&label(&format!("Blocked{}", task.blocked_reason.as_deref().map(|r| format!(": {r}")).unwrap_or_default()), &["small", "error-text"]));
                            }
                            if let Some(agent) = board.agent_for(&task.id).filter(|a| a.state == AgentState::Running) {
                                let step = if agent.step.is_empty() { agent.elapsed() } else { format!("{} · {}", agent.step, agent.elapsed()) };
                                cell.append(&label(&format!("{} · {step}", agent.name), &["small", "accent-text"]));
                            }
                            list.append(&group::row(&cell));
                        }
                        let tasks: Vec<Task> = tasks.iter().map(|t| (*t).clone()).collect();
                        list.connect_row_activated(move |_, row| {
                            if let Some(task) = tasks.get(row.index().max(0) as usize).cloned() {
                                open_task_detail(row, task);
                            }
                        });
                        group.body.append(&list);
                    }
                    self.tracker.append(&group.root);
                }
            }
        }
    }
}

/// A task's detail, in a popover over the card that was pressed: title, detail, checks,
/// assignee, reviewer and history, with Approve shown only as eligible. The board is
/// read-only in v1, so Approve is not sent anywhere yet.
fn open_task_detail(row: &gtk::ListBoxRow, task: Task) {
    let body = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(8).width_request(320).margin_top(12).margin_bottom(12).margin_start(12).margin_end(12).build();
    body.append(&label(&task.title, &["strong"]));
    if !task.detail.is_empty() {
        body.append(&label(&task.detail, &[]));
    }
    body.append(&label(task.checks.label(), &["small", "dim"]));
    body.append(&label(&format!("Assignee: {}", task.assignee.as_deref().unwrap_or("None yet")), &["small"]));
    body.append(&label(&format!("Reviewer: {}", task.reviewer.as_deref().unwrap_or("None yet")), &["small"]));
    if task.history.is_empty() {
        body.append(&label("No history yet.", &["small", "dim"]));
    } else {
        for entry in &task.history {
            body.append(&label(&format!("{} — {}", entry.actor, entry.text), &["small", "dim"]));
        }
    }
    let approve = pill("Approve", true);
    approve.set_halign(gtk::Align::Start);
    approve.set_sensitive(tracker::can_approve(&task));
    if let Some(why) = tracker::approve_off_reason(&task) {
        body.append(&label(why, &["small", "dim"]));
    }
    body.append(&approve);
    let popover = gtk::Popover::builder().has_arrow(false).build();
    popover.set_parent(row);
    popover.set_child(Some(&scaled(&body)));
    popover.popup();
}

impl ProjectPage {
    /// The assistant's cards, over the chats. They come a moment after the page and change by
    /// themselves: right after that nothing under them takes a press meant for what stood there.
    pub fn show_cards(&self, app: &Rc<App>, pieces: Vec<super::home::Piece>) {
        let any = !pieces.is_empty();
        if !self.pieces.show(app, pieces, self.root.is_mapped()) {
            return;
        }
        self.cards.set_visible(any);
        if self.pieces.settled() {
            return;
        }
        let below = [self.chats.root.clone().upcast::<gtk::Widget>(), self.under.clone().upcast(), self.settings.root.clone().upcast()];
        below.iter().for_each(|w| w.set_can_target(false));
        let weak = Rc::downgrade(app);
        glib::timeout_add_local_once(super::home::SETTLE, move || {
            // Moved again meanwhile: the later one sees to it.
            if weak.upgrade().is_none_or(|app| app.shell.project_page.pieces.settled()) {
                below.iter().for_each(|w| w.set_can_target(true));
            }
        });
    }

    fn draw_chats(&self, app: &Rc<App>, p: &Project, chats: &[ChatSummary], listed: Listed) {
        let heard = app.session.borrow().as_ref().map(|s| s.statuses.clone()).unwrap_or_default();
        let (now, offset) = clock();
        let none = if p.has_files() { "No chats yet" } else { "Chats start once the download finishes." };
        let failed = "Couldn’t load the chats";
        let mut wanted: Vec<_> = chats.iter().map(|c| (c.id.clone(), c.display_title().to_owned(), chat_list::when_label(c.updated_at, now, offset), chat_list::mark_of(c, &heard))).collect();
        if wanted.is_empty() {
            wanted.push((String::new(), listed.line(none, failed).to_owned(), String::new(), Mark::None));
        }
        if self.chats_drawn.borrow().as_ref() == Some(&wanted) {
            return;
        }
        clear(&self.chats.body);
        if chats.is_empty() {
            self.chats.body.append(&again_on(app, listed, none, failed));
        } else {
            let list = group::rows();
            for (_, title, when, mark) in &wanted {
                let line = gtk::Box::builder().spacing(8).build();
                line.append(&gtk::Label::builder().label(title).xalign(0.0).hexpand(true).ellipsize(gtk::pango::EllipsizeMode::End).build());
                super::shell::dot(*mark).iter().for_each(|d| line.append(d));
                let time = gtk::Label::new(Some(when));
                time.add_css_class("chat-time");
                line.append(&time);
                list.append(&group::row(&line));
            }
            let (app2, ids) = (Rc::downgrade(app), wanted.iter().map(|w| w.0.clone()).collect::<Vec<_>>());
            list.connect_row_activated(move |_, row| {
                if let (Some(app), Some(id)) = (app2.upgrade(), ids.get(row.index().max(0) as usize)) {
                    app.open_chat(id, true);
                }
            });
            self.chats.body.append(&list);
        }
        self.chats_drawn.replace(Some(wanted));
    }
}

/// The place of the rows in a list of this profile without any.
fn again_on(app: &Rc<App>, now: Listed, none: &str, failed: &str) -> gtk::Box {
    let weak = Rc::downgrade(app);
    super::listed::no_rows(now, none, failed, move || weak.upgrade().iter().for_each(|app| app.retry_lists()))
}

/// Every project of the profile, and the place to make one.
pub struct AllProjects {
    pub root: adw::ToolbarView,
    pub menu_button: gtk::Button,
    list: gtk::ListBox,
    ids: RefCell<Vec<String>>,
    pub name: gtk::Entry,
    create: gtk::Button,
    add_repo: gtk::Button,
    problem: gtk::Label,
    empty: gtk::Box,
    old_group: gtk::Box,
    old: gtk::Box,
    /// The archived project that is to be turned back, while it is asked about.
    asking: RefCell<Option<String>>,
}

impl AllProjects {
    pub fn new() -> AllProjects {
        let menu_button = icons::button("menu", "Chats");
        menu_button.set_visible(false);
        let title = gtk::Label::new(Some("Projects"));
        title.add_css_class("chat-title");
        let header = adw::HeaderBar::builder().title_widget(&title).build();
        header.pack_start(&menu_button);
        let name = gtk::Entry::builder().placeholder_text("Name").max_length(60).hexpand(true).build();
        name.add_css_class("field");
        let create = pill("Create", false);
        create.set_sensitive(false);
        create.set_valign(gtk::Align::Center);
        let make = gtk::Box::builder().spacing(8).build();
        make.append(&name);
        make.append(&create);
        let problem = label("", &["small", "error-text"]);
        problem.set_visible(false);
        let list = group::rows();
        let empty = gtk::Box::builder().orientation(gtk::Orientation::Vertical).build();
        let body = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(16).margin_top(12).margin_bottom(24).margin_start(16).margin_end(16).build();
        let new = Group::new("New project");
        let named = group::part();
        named.append(&make);
        named.append(&problem);
        new.body.append(&named);
        let repo = gtk::Box::builder().spacing(12).build();
        repo.append(&icons::image("download"));
        repo.append(&group::value_line("Add a repo", "One you already have on GitHub or Forgejo", &gtk::Label::new(None), false));
        let add_repo = gtk::Button::builder().child(&repo).build();
        add_repo.add_css_class("row");
        new.body.append(&add_repo);
        body.append(&new.root);
        let yours = Group::new("Your projects");
        yours.body.append(&empty);
        yours.body.append(&list);
        body.append(&yours.root);
        let archived = Group::new("Archived");
        archived.root.set_visible(false);
        body.append(&archived.root);
        let clamp = adw::Clamp::builder().unit(adw::LengthUnit::Px).maximum_size(super::columns::WIDEST).tightening_threshold(super::columns::WIDEST).child(&body).build();
        let scroller = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).vexpand(true).child(&clamp).build();
        super::rubber::band(&scroller);
        let root = adw::ToolbarView::new();
        root.add_top_bar(&header);
        root.set_content(Some(&scroller));
        AllProjects { root, menu_button, list, ids: RefCell::new(Vec::new()), name, create, add_repo, problem, empty, old_group: archived.root, old: archived.body, asking: RefCell::default() }
    }

    pub fn show(&self, app: &Rc<App>, all: &[Project], archived: &[Project], listed: Lists) {
        while let Some(row) = self.list.first_child() {
            self.list.remove(&row);
        }
        clear(&self.old);
        for p in archived {
            let line = gtk::Box::builder().spacing(12).build();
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
            let item = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(8).css_classes(["setting"]).build();
            item.append(&line);
            // One without chats has nothing to give back.
            if p.chat_count > 0 && app.features().to_chats {
                item.append(&self.back_to_chats(app, p));
            }
            self.old.append(&item);
        }
        // Archived ones are not missed while they load, or when there are none.
        let lost = listed.archived == Listed::Failed && archived.is_empty();
        if lost {
            self.old.append(&again_on(app, listed.archived, "", "Couldn’t load the archived projects"));
        }
        self.old_group.set_visible(lost || !archived.is_empty());
        let (now, offset) = clock();
        for p in all {
            self.list.append(&group::row(&project_row(p, now, offset)));
        }
        *self.ids.borrow_mut() = all.iter().map(|p| p.id.clone()).collect();
        clear(&self.empty);
        if all.is_empty() {
            self.empty.append(&again_on(app, listed.projects, "No projects yet", "Couldn’t load the projects"));
        }
        self.empty.set_visible(all.is_empty());
        self.list.set_visible(!all.is_empty());
    }

    /// "Turn back into chats" under an archived project, and the question in its place. The page
    /// is drawn again on every news, so what is asked is kept beside it.
    fn back_to_chats(&self, app: &Rc<App>, p: &Project) -> gtk::Box {
        let it = ToChats::new();
        it.words.set_max_width_chars(-1);
        it.words.set_label(&projects::to_chats_ask(p));
        if self.asking.borrow().as_ref() == Some(&p.id) {
            it.asks(true);
            it.no.set_widget_name("not-back");
        }
        for (button, to) in [(&it.first, Some(p.id.clone())), (&it.no, None)] {
            let weak = Rc::downgrade(app);
            button.connect_clicked(move |_| {
                let Some(app) = weak.upgrade() else { return };
                app.shell.all_projects.asking.replace(to.clone());
                app.show_chats();
                // The question can reach below the window: once it has its place, its last button
                // comes into view.
                glib::timeout_add_local_once(std::time::Duration::from_millis(60), move || {
                    if let Some(no) = super::profiles_page::named(app.shell.all_projects.old.upcast_ref(), "not-back") {
                        no.grab_focus();
                    }
                });
            });
        }
        let (weak, id, name) = (Rc::downgrade(app), p.id.clone(), p.name.clone());
        it.yes.connect_clicked(move |b| {
            let Some(app) = weak.upgrade() else { return };
            b.set_sensitive(false);
            app.shell.all_projects.asking.take();
            app.project_to_chats(&id, &name);
        });
        it.root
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
        let app2 = Rc::downgrade(app);
        self.add_repo.connect_clicked(move |_| {
            if let Some(app) = app2.upgrade() {
                app.open_add_repo();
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
    row.set_hexpand(true);
    let line_up = gtk::Box::builder().spacing(10).build();
    line_up.append(&icons::folder_tile(false));
    line_up.append(&row);
    line_up
}
