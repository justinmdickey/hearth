//! Making a project: "Add a repo" and "Make this a project". Two pages beside the list; what is
//! typed and picked stays through every failure. The rules and words are in
//! `hearth_core::new_project`.

use std::cell::{Cell, RefCell};
use std::rc::Rc;
use std::time::Duration;

use adw::prelude::*;
use gtk::glib;

use hearth_core::api::{ApiError, ChatSummary};
use hearth_core::new_project::{self as rules, MakeWish, ProjectDraft, Repo, RepoList};
use hearth_core::projects::{self, Project};

use super::brain::named;
use super::group;
use super::icons;
use super::projects::{clear, label, pill};
use super::shell::clock;
use super::{App, View};
use crate::rt;

/// How long the typing has to rest before the server is asked.
const PAUSE: Duration = Duration::from_millis(300);

/// A page beside the list: a header with a way back, and one column.
pub(super) fn page(title: &gtk::Label) -> (adw::ToolbarView, gtk::Button, gtk::Box) {
    let back = icons::button("back", "Back");
    title.add_css_class("chat-title");
    title.set_ellipsize(gtk::pango::EllipsizeMode::End);
    let header = adw::HeaderBar::builder().title_widget(title).build();
    header.pack_start(&back);
    let body = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(12).margin_top(12).margin_bottom(24).margin_start(16).margin_end(16).build();
    let clamp = adw::Clamp::builder().unit(adw::LengthUnit::Px).maximum_size(super::columns::WIDEST).tightening_threshold(super::columns::WIDEST).child(&body).build();
    let scroller = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).vexpand(true).child(&clamp).build();
    super::rubber::band(&scroller);
    let root = adw::ToolbarView::new();
    root.add_top_bar(&header);
    root.set_content(Some(&scroller));
    (root, back, body)
}

/// Something is going on: a turning mark and what it is.
pub(super) fn waiting(text: &str) -> gtk::Box {
    let row = gtk::Box::builder().spacing(10).margin_top(6).build();
    let turning = adw::Spinner::builder().width_request(18).height_request(18).valign(gtk::Align::Start).build();
    row.append(&turning);
    row.append(&label(text, &["dim"]));
    row
}

pub(super) fn buttons() -> adw::WrapBox {
    adw::WrapBox::builder().child_spacing(8).line_spacing(8).margin_top(4).build()
}

fn field(placeholder: &str) -> gtk::Entry {
    let e = gtk::Entry::builder().placeholder_text(placeholder).hexpand(true).build();
    e.add_css_class("field");
    e
}

/// "Add a repo".
pub struct AddRepo {
    pub root: adw::ToolbarView,
    back: gtk::Button,
    title: gtk::Label,
    pub search: gtk::Entry,
    /// What the search found, or the question before adding.
    found: gtk::Box,
    pub name: gtk::Entry,
    confirm: gtk::Box,
    promise: gtk::Label,
    promises: gtk::Box,
    add: gtk::Button,
    leave: gtk::Button,
    problem: gtk::Label,
    /// The profile whose sign-ins are searched.
    profile: RefCell<(String, String)>,
    list: RefCell<Option<Result<RepoList, String>>>,
    searching: Cell<bool>,
    picked: RefCell<Option<Repo>>,
    adding: Cell<bool>,
    serial: Cell<u64>,
}

impl AddRepo {
    pub fn new() -> AddRepo {
        let title = gtk::Label::new(Some("Add a repo"));
        let (root, back, body) = page(&title);
        let search = field("Search your repos, or paste an address");
        icons::in_front(&search, "search");
        let found = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(8).build();
        let name = field("Project name");
        name.set_max_length(60);
        let promise = label("", &["dim"]);
        let promises = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(8).build();
        let problem = label("", &["error-text"]);
        let add = pill("Add project", true);
        let leave = pill("Back", false);
        let row = buttons();
        row.append(&add);
        row.append(&leave);
        let confirm = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(12).visible(false).build();
        let inside = gtk::Box::builder().orientation(gtk::Orientation::Vertical).build();
        inside.add_css_class("group-body");
        let (what, go) = (group::part(), group::part());
        what.append(&promise);
        what.append(&promises);
        go.append(&problem);
        go.append(&row);
        inside.append(&named("Name", &name));
        inside.append(&what);
        inside.append(&go);
        let all = group::plain();
        all.append(&inside);
        confirm.append(&all);
        body.append(&search);
        body.append(&found);
        body.append(&confirm);
        AddRepo {
            root,
            back,
            title,
            search,
            found,
            name,
            confirm,
            promise,
            promises,
            add,
            leave,
            problem,
            profile: Default::default(),
            list: Default::default(),
            searching: Cell::new(false),
            picked: Default::default(),
            adding: Cell::new(false),
            serial: Cell::new(0),
        }
    }

    pub fn wire(&self, app: &Rc<App>) {
        let weak = Rc::downgrade(app);
        self.search.connect_changed(move |_| {
            if let Some(app) = weak.upgrade() {
                app.shell.add_repo.ask(&app, PAUSE);
            }
        });
        let weak = Rc::downgrade(app);
        self.name.connect_changed(move |_| {
            if let Some(app) = weak.upgrade() {
                app.shell.add_repo.problem.set_visible(false);
                app.shell.add_repo.draw_confirm();
            }
        });
        let weak = Rc::downgrade(app);
        let add = move || {
            if let Some(app) = weak.upgrade() {
                app.shell.add_repo.add(&app);
            }
        };
        let add2 = add.clone();
        self.add.connect_clicked(move |_| add());
        self.name.connect_activate(move |_| add2());
        let weak = Rc::downgrade(app);
        let back = move || {
            let Some(app) = weak.upgrade() else { return };
            let page = &app.shell.add_repo;
            if page.picked.borrow().is_some() {
                // While it is being added there is nothing to go back to choose.
                if !page.adding.get() {
                    page.pick(&app, None);
                }
            } else {
                app.show_all_projects(false);
            }
        };
        let back2 = back.clone();
        self.back.connect_clicked(move |_| back());
        self.leave.connect_clicked(move |_| back2());
    }

    /// Forgets everything: another server or profile.
    pub fn reset(&self) {
        self.serial.set(self.serial.get() + 1);
        (*self.list.borrow_mut(), *self.picked.borrow_mut()) = (None, None);
        self.adding.set(false);
        self.search.set_text("");
        // The empty box asked for a search: that one is not wanted either.
        self.serial.set(self.serial.get() + 1);
    }

    fn open(&self, app: &Rc<App>) {
        let Some((_, id, name)) = app.place() else { return };
        if self.profile.borrow().0 != id {
            self.reset();
        }
        self.profile.replace((id, name));
        let picked = self.picked.borrow().clone();
        self.pick(app, picked);
        self.ask(app, Duration::ZERO);
    }

    /// Asks the server for the repos that fit what is typed. A slower answer to an older
    /// question never replaces a newer one.
    fn ask(&self, app: &Rc<App>, wait: Duration) {
        let serial = self.serial.get() + 1;
        self.serial.set(serial);
        let typed = self.search.text().to_string();
        let Some(query) = rules::query_for(&typed) else {
            self.searching.set(false);
            self.list.replace(Some(Err(rules::UNREADABLE.to_owned())));
            return self.draw_found(app);
        };
        self.searching.set(true);
        self.draw_found(app);
        let (app, generation) = (app.clone(), app.generation());
        glib::spawn_future_local(async move {
            if !wait.is_zero() {
                glib::timeout_future(wait).await;
            }
            let page = &app.shell.add_repo;
            if app.generation() != generation || page.serial.get() != serial {
                return;
            }
            let Some((api, _, _)) = app.place() else { return };
            let profile = page.profile.borrow().0.clone();
            let got = rt::net(async move { api.repos(&profile, &query).await }).await;
            if app.generation() != generation || page.serial.get() != serial {
                return;
            }
            page.searching.set(false);
            page.list.replace(Some(got.map_err(|e| e.plain())));
            page.draw_found(&app);
        });
    }

    fn draw_found(&self, app: &Rc<App>) {
        clear(&self.found);
        let list = self.list.borrow();
        if let Some(Ok(l)) = list.as_ref() {
            self.found.append(&label(&l.searched(), &["small", "muted"]));
            l.notes().iter().for_each(|n| self.found.append(&label(n, &["small", "dim"])));
        }
        match list.as_ref() {
            None => self.found.append(&waiting("Looking for repos")),
            Some(Err(why)) => {
                self.found.append(&label(why, &["error-text"]));
                if why != rules::UNREADABLE {
                    let again = pill("Try again", false);
                    again.set_halign(gtk::Align::Start);
                    let weak = Rc::downgrade(app);
                    again.connect_clicked(move |_| {
                        if let Some(app) = weak.upgrade() {
                            app.shell.add_repo.ask(&app, Duration::ZERO);
                        }
                    });
                    self.found.append(&again);
                }
            }
            Some(Ok(l)) => {
                let (rows, none) = l.rows(&self.search.text());
                if let Some(none) = none {
                    // Not yet known while the answer is out.
                    self.found.append(&if self.searching.get() { waiting("Looking for repos") } else { waiting_done(&none) });
                }
                if rows.is_empty() {
                    return;
                }
                let (now, offset) = clock();
                let view = gtk::ListBox::builder().selection_mode(gtk::SelectionMode::None).build();
                super::group::one_stop(&view);
                view.add_css_class("rows");
                for r in &rows {
                    let row = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(1).build();
                    row.append(&gtk::Label::builder().label(&r.name).xalign(0.0).ellipsize(gtk::pango::EllipsizeMode::End).build());
                    let line = gtk::Label::builder().label(r.line(now, offset)).xalign(0.0).ellipsize(gtk::pango::EllipsizeMode::End).build();
                    line.add_css_class("small");
                    line.add_css_class("muted");
                    row.append(&line);
                    view.append(&group::row(&row));
                }
                let weak = Rc::downgrade(app);
                view.connect_row_activated(move |_, row| {
                    let (Some(app), Some(repo)) = (weak.upgrade(), rows.get(row.index().max(0) as usize)) else { return };
                    match &repo.project_id {
                        Some(id) => app.open_project(id),
                        None => app.shell.add_repo.pick(&app, Some(repo.clone())),
                    }
                });
                let around = group::plain();
                around.append(&view);
                self.found.append(&around);
            }
        }
    }

    /// Picks a repo, as a press on its row does; `None` goes back to the list.
    pub fn pick(&self, app: &Rc<App>, repo: Option<Repo>) {
        let fresh = self.picked.borrow().as_ref() != repo.as_ref();
        self.picked.replace(repo);
        let picked = self.picked.borrow().clone();
        self.search.set_visible(picked.is_none());
        self.found.set_visible(picked.is_none());
        self.confirm.set_visible(picked.is_some());
        self.title.set_label(&picked.as_ref().map(|r| format!("Add {}?", r.name)).unwrap_or_else(|| "Add a repo".to_owned()));
        match picked {
            Some(r) if fresh => {
                self.problem.set_visible(false);
                self.name.set_text(&r.name.chars().take(60).collect::<String>());
                self.name.grab_focus();
            }
            Some(_) => {}
            None => self.draw_found(app),
        }
        self.draw_confirm();
    }

    fn draw_confirm(&self) {
        let Some(repo) = self.picked.borrow().clone() else { return };
        let name = self.name.text();
        let (now, offset) = clock();
        self.promise.set_label(&repo.line(now, offset));
        clear(&self.promises);
        for promise in repo.promises(&self.profile.borrow().1, &name) {
            let line = gtk::Box::builder().spacing(10).build();
            let mark = icons::image("check");
            mark.set_valign(gtk::Align::Start);
            mark.add_css_class("dim");
            line.append(&mark);
            let words = label(&promise, &["dim"]);
            words.set_hexpand(true);
            line.append(&words);
            self.promises.append(&line);
        }
        self.add.set_label(match (self.adding.get(), self.problem.get_visible()) {
            (true, _) => "Adding",
            (_, true) => "Try again",
            _ => "Add project",
        });
        self.add.set_sensitive(!self.adding.get() && projects::name_problem(&name).is_none());
        self.leave.set_sensitive(!self.adding.get());
        self.name.set_sensitive(!self.adding.get());
    }

    fn add(&self, app: &Rc<App>) {
        let (Some(repo), Some((api, now_in, _))) = (self.picked.borrow().clone(), app.place()) else { return };
        let (name, (profile, profile_name)) = (self.name.text().to_string(), self.profile.borrow().clone());
        if self.adding.get() || projects::name_problem(&name).is_some() || now_in != profile {
            return;
        }
        self.adding.set(true);
        self.problem.set_visible(false);
        self.draw_confirm();
        let (app, generation) = (app.clone(), app.generation());
        glib::spawn_future_local(async move {
            let (source, full, asked) = (repo.source.clone(), repo.full_name.clone(), profile.clone());
            let made = rt::net(async move { api.add_repo(&asked, &source, &full, &name).await }).await;
            let page = &app.shell.add_repo;
            if app.generation() != generation || page.profile.borrow().0 != profile {
                return;
            }
            page.adding.set(false);
            match made {
                Ok(project) => {
                    let (id, here) = (project.id.clone(), app.shows(&View::AddRepo));
                    page.picked.replace(None);
                    app.project_news(project);
                    // Somebody who went elsewhere meanwhile is left there: the side list shows it.
                    if here {
                        app.open_project(&id);
                    }
                }
                Err(e) => {
                    if e == ApiError::Unreachable {
                        app.request_refresh(generation);
                    }
                    page.problem.set_label(&rules::add_problem(&e, &repo, &profile_name));
                    page.problem.set_visible(true);
                }
            }
            page.draw_confirm();
        });
    }
}

fn waiting_done(text: &str) -> gtk::Box {
    let b = gtk::Box::builder().build();
    b.append(&label(text, &["muted"]));
    b
}

/// "Make this a project".
pub struct MakeProject {
    pub root: adw::ToolbarView,
    back: gtk::Button,
    /// The chat it is about: its id and title.
    chat: RefCell<(String, String)>,
    wait: gtk::Box,
    form: gtk::Box,
    draft_problem: gtk::Label,
    draft_again: gtk::Button,
    pub name: gtk::Entry,
    folder: gtk::Label,
    agents: gtk::Label,
    agents_note: gtk::Label,
    pub repo: gtk::Switch,
    repo_note: gtk::Label,
    pub files: gtk::Switch,
    files_row: gtk::Box,
    files_title: gtk::Label,
    files_note: gtk::Label,
    create: gtk::Button,
    cancel: gtk::Button,
    problem: gtk::Label,
    draft: RefCell<Option<ProjectDraft>>,
    text: RefCell<String>,
    drafting: Cell<bool>,
    creating: Cell<bool>,
    serial: Cell<u64>,
}

/// A switch with its title and a line under it that says what it does.
pub(super) fn choice(title: &gtk::Label, note: &gtk::Label, switch: &gtk::Switch) -> gtk::Box {
    let words = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(2).hexpand(true).build();
    words.append(title);
    words.append(note);
    let row = gtk::Box::builder().spacing(12).build();
    row.add_css_class("setting");
    switch.set_valign(gtk::Align::Center);
    row.append(&words);
    row.append(switch);
    row
}

impl MakeProject {
    pub fn new() -> MakeProject {
        let (root, back, body) = page(&gtk::Label::new(Some("Make this a project")));
        let wait = waiting("Reading the chat\nDrafting a name and a first AGENTS.md. This can take half a minute.");
        let form = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(12).build();
        let draft_problem = label("", &["dim"]);
        let draft_again = pill("Try the draft again", false);
        draft_again.set_halign(gtk::Align::Start);
        let name = field("Project name");
        name.set_max_length(60);
        let folder = label("", &["small", "dim"]);
        let agents = label("", &["mono", "doc"]);
        agents.set_lines(8);
        agents.set_ellipsize(gtk::pango::EllipsizeMode::End);
        agents.set_hexpand(true);
        let agents_note = label("", &["small", "muted"]);
        let (repo, files) = (gtk::Switch::new(), gtk::Switch::new());
        let (repo_note, files_note, files_title) = (label("", &["small", "dim"]), label("", &["small", "dim"]), label("", &[]));
        let files_row = choice(&files_title, &files_note, &files);
        let choices = gtk::Box::builder().orientation(gtk::Orientation::Vertical).build();
        choices.add_css_class("group");
        choices.append(&choice(&label("Also create a GitHub repo", &[]), &repo_note, &repo));
        choices.append(&files_row);
        let problem = label("", &["error-text"]);
        let (create, cancel) = (pill("Create project", true), pill("Cancel", false));
        let row = buttons();
        row.append(&create);
        row.append(&cancel);
        let over = group::standing();
        over.append(&draft_problem);
        over.append(&draft_again);
        draft_problem.bind_property("visible", &over, "visible").sync_create().build();
        form.append(&over);
        let called = named("Name", &name);
        called.append(&folder);
        let about = group::plain();
        about.append(&called);
        form.append(&about);
        let first = group::Group::new("First AGENTS.md");
        let text = group::part();
        text.append(&agents);
        text.append(&agents_note);
        first.body.append(&text);
        form.append(&first.root);
        form.append(&choices);
        form.append(&problem);
        form.append(&row);
        body.append(&wait);
        body.append(&form);
        MakeProject {
            root,
            back,
            chat: Default::default(),
            wait,
            form,
            draft_problem,
            draft_again,
            name,
            folder,
            agents,
            agents_note,
            repo,
            repo_note,
            files,
            files_row,
            files_title,
            files_note,
            create,
            cancel,
            problem,
            draft: Default::default(),
            text: Default::default(),
            drafting: Cell::new(false),
            creating: Cell::new(false),
            serial: Cell::new(0),
        }
    }

    pub fn wire(&self, app: &Rc<App>) {
        let weak = Rc::downgrade(app);
        let redraw = move || {
            if let Some(app) = weak.upgrade() {
                app.shell.make_project.problem.set_visible(false);
                app.shell.make_project.draw();
            }
        };
        let (redraw2, redraw3) = (redraw.clone(), redraw.clone());
        self.name.connect_changed(move |_| redraw());
        self.repo.connect_active_notify(move |_| redraw2());
        self.files.connect_active_notify(move |_| redraw3());
        let weak = Rc::downgrade(app);
        self.draft_again.connect_clicked(move |_| {
            if let Some(app) = weak.upgrade() {
                app.shell.make_project.read_chat(&app);
            }
        });
        let weak = Rc::downgrade(app);
        self.create.connect_clicked(move |_| {
            if let Some(app) = weak.upgrade() {
                app.shell.make_project.create(&app);
            }
        });
        for b in [&self.back, &self.cancel] {
            let weak = Rc::downgrade(app);
            b.connect_clicked(move |_| {
                if let Some(app) = weak.upgrade() {
                    app.back_to_chat();
                }
            });
        }
    }

    pub fn reset(&self) {
        self.serial.set(self.serial.get() + 1);
        self.chat.replace(Default::default());
        self.draft.replace(None);
        self.drafting.set(false);
        self.creating.set(false);
    }

    /// Opens it for a chat. Opened again for the same one it is as it was left.
    fn open(&self, app: &Rc<App>, chat: &ChatSummary) {
        if self.chat.borrow().0 == chat.id {
            return self.draw();
        }
        self.reset();
        self.chat.replace((chat.id.clone(), chat.title.clone()));
        self.text.replace(String::new());
        self.name.set_text("");
        self.repo.set_active(false);
        self.files.set_active(false);
        self.problem.set_visible(false);
        self.read_chat(app);
    }

    fn read_chat(&self, app: &Rc<App>) {
        let Some((api, ..)) = app.place() else { return };
        let serial = self.serial.get() + 1;
        self.serial.set(serial);
        self.drafting.set(true);
        self.draw();
        let (app, id) = (app.clone(), self.chat.borrow().0.clone());
        glib::spawn_future_local(async move {
            let got = rt::net(async move { api.project_draft(&id).await }).await;
            let page = &app.shell.make_project;
            if page.serial.get() != serial {
                return;
            }
            page.drafting.set(false);
            let typed = page.name.text().trim().to_owned();
            let name = match &got {
                Ok(d) => d.name.clone(),
                Err(_) => page.chat.borrow().1.clone(),
            };
            let name = if typed.is_empty() { name.chars().take(60).collect() } else { typed };
            match got {
                Ok(d) => {
                    page.text.replace(d.agents_md.clone());
                    page.draft_problem.set_label("");
                    page.draft.replace(Some(d));
                }
                // Not a dead end: a blank starter, and the draft can be tried again.
                Err(e) => {
                    page.text.replace(rules::starter(if name.is_empty() { "Project" } else { &name }));
                    page.draft_problem.set_label(&format!("Couldn’t draft from the chat: {}. You can still create it and write AGENTS.md yourself.", e.plain().trim_end_matches('.')));
                }
            }
            page.name.set_text(&name);
            page.draw();
        });
    }

    fn draw(&self) {
        let (drafting, creating) = (self.drafting.get(), self.creating.get());
        self.wait.set_visible(drafting);
        self.form.set_visible(!drafting);
        let failed = !self.draft_problem.label().is_empty();
        self.draft_problem.set_visible(failed);
        self.draft_again.set_visible(failed && !creating);
        let name = self.name.text();
        let draft = self.draft.borrow();
        let folder = draft.as_ref().map(|d| d.folder(&name)).unwrap_or_default();
        self.folder.set_label(&format!("Folder it will make: {folder}"));
        self.folder.set_visible(!folder.is_empty());
        self.agents.set_label(self.text.borrow().trim_end());
        self.agents_note.set_label(if draft.as_ref().is_some_and(|d| d.by_model) {
            "Drafted from this chat. You can edit it on the project page."
        } else {
            "No model was free to read the chat, so this AGENTS.md is a blank starter. You can fill it in now or later."
        });
        self.repo_note.set_label(if self.repo.is_active() { "It will be private." } else { "Off: the project stays on your server." });
        let made = draft.as_ref().map(|d| d.files).unwrap_or(0);
        self.files_row.set_visible(made > 0);
        self.files_title.set_label(&format!("Bring the {} this chat made", projects::files(made)));
        let mut note = vec![if self.files.is_active() { "Copied into the project. The originals stay where they are." } else { "Off: the project starts in a new, empty folder. The files stay where they are." }.to_owned()];
        if let Some(d) = draft.as_ref() {
            if self.files.is_active() && !d.skipped.is_empty() {
                note.push(format!("Left out because they look like secrets: {}", d.skipped.join(", ")));
            }
            if !d.complete {
                note.push("This chat also ran commands, which may have made files the server can’t see. Those are not brought along.".to_owned());
            }
        }
        self.files_note.set_label(&note.join("\n"));
        self.create.set_label(if creating { "Creating" } else { "Create project" });
        self.create.set_sensitive(!creating && projects::name_problem(&name).is_none());
        for w in [self.name.upcast_ref::<gtk::Widget>(), self.repo.upcast_ref(), self.files.upcast_ref()] {
            w.set_sensitive(!creating);
        }
    }

    fn create(&self, app: &Rc<App>) {
        let Some((api, profile, _)) = app.place() else { return };
        if self.creating.get() || self.drafting.get() || projects::name_problem(&self.name.text()).is_some() {
            return;
        }
        self.creating.set(true);
        self.problem.set_visible(false);
        self.draw();
        let chat = self.chat.borrow().0.clone();
        let copy_files = self.files.is_active() && self.draft.borrow().as_ref().is_some_and(|d| d.files > 0);
        let wish = MakeWish { chat: chat.clone(), name: self.name.text().to_string(), agents_md: self.text.borrow().clone(), create_repo: self.repo.is_active(), copy_files };
        let (app, generation, asked) = (app.clone(), app.generation(), profile.clone());
        glib::spawn_future_local(async move {
            let made = rt::net(async move { api.project_from_chat(&profile, &wish).await }).await;
            if app.generation() != generation {
                return;
            }
            let page = &app.shell.make_project;
            let mine = page.chat.borrow().0 == chat;
            if mine {
                page.creating.set(false);
            }
            match made {
                Ok(made) => {
                    let here = mine && app.shows(&View::MakeProject);
                    if mine {
                        page.reset();
                    }
                    if app.shows_profile(&asked) {
                        app.chat_became_project(made, here);
                    }
                }
                Err(e) => {
                    if e == ApiError::Unreachable {
                        app.request_refresh(generation);
                    }
                    if mine {
                        page.problem.set_label(&rules::make_problem(&e));
                        page.problem.set_visible(true);
                    }
                }
            }
            if mine {
                page.draw();
            }
        });
    }
}

/// The part of a project's page that is there while its files are not: how far the download
/// is, or why it stopped.
pub(super) fn download_box(app: &Rc<App>, p: &Project) -> gtk::Box {
    let b = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(10).build();
    let percent = p.download.and_then(|(_, percent)| percent);
    if !p.download_failed() {
        let bar = gtk::ProgressBar::builder().fraction(percent.unwrap_or(0) as f64 / 100.0).build();
        b.append(&bar);
        b.append(&label("You can leave this page. It carries on, and the side list shows how far it is.", &["small", "dim"]));
        return b;
    }
    let why = p.download_note.as_deref().map(|w| format!("{} ", w.trim())).unwrap_or_default();
    b.append(&label(&format!("Couldn’t download {}. {why}Nothing else was touched.", p.name), &[]));
    if let Some(said) = app.project_note(&p.id) {
        b.append(&label(&said, &["small", "error-text"]));
    }
    let row = buttons();
    for (text, primary, again) in [("Try again", true, true), ("Remove", false, false)] {
        let button = pill(text, primary);
        let (weak, id) = (Rc::downgrade(app), p.id.clone());
        button.connect_clicked(move |button| {
            if let Some(app) = weak.upgrade() {
                button.set_sensitive(false);
                if again {
                    app.project_call(&id, |api, id| async move { api.retry_download(&id).await });
                } else {
                    app.remove_download(&id);
                }
            }
        });
        row.append(&button);
    }
    b.append(&row);
    b
}

impl App {
    /// The search for repos to add.
    pub fn open_add_repo(self: &Rc<Self>) {
        self.end_search();
        self.set_view(View::AddRepo);
        self.show_chats();
        self.shell.close_drawer();
        self.shell.add_repo.open(self);
        if self.shell.add_repo.search.get_visible() {
            self.shell.add_repo.search.grab_focus();
        }
    }

    /// Turns the open chat into a project: first a look at what it would become.
    pub fn open_make_project(self: &Rc<Self>) {
        let chat = self.session.borrow().as_ref().and_then(|s| s.chats.iter().find(|c| Some(&c.id) == s.open_id.as_ref()).cloned());
        let Some(chat) = chat.filter(rules::can_become_project) else { return };
        self.set_view(View::MakeProject);
        self.show_chats();
        self.shell.make_project.open(self, &chat);
    }

    pub(super) fn back_to_chat(self: &Rc<Self>) {
        self.set_view(View::Chat);
        self.show_chats();
        self.shell.pane.focus();
    }

    /// The chat is in its new project. What did not work beside it is said, and stays on the
    /// project's page until it does.
    fn chat_became_project(self: &Rc<Self>, made: rules::Made, here: bool) {
        let note = made.note();
        if let Some(why) = &made.repo_error {
            self.repo_failed.borrow_mut().insert(made.project.id.clone(), rules::repo_not_made(why));
        }
        if let (Some(chat), Some(s)) = (made.chat, self.session.borrow_mut().as_mut()) {
            if let Some(c) = s.chats.iter_mut().find(|c| c.id == chat.id) {
                *c = chat;
            }
        }
        self.project_news(made.project);
        if here {
            self.back_to_chat();
        }
        // When all went well the side list and the panel beside the chat show the project.
        if let Some(note) = note {
            self.shell.pane.show_notice(&format!("{note} Open the project to go on."));
        }
    }

    /// Something asked of a project that answers with the project; a refusal is said on its page.
    pub(super) fn project_call<F: std::future::Future<Output = Result<Project, ApiError>> + Send + 'static>(self: &Rc<Self>, id: &str, call: impl FnOnce(hearth_core::api::Api, String) -> F) {
        let Some((api, ..)) = self.place() else { return };
        let (app, generation, id) = (self.clone(), self.generation(), id.to_owned());
        let work = call(api, id.clone());
        glib::spawn_future_local(async move {
            let done = rt::net(work).await;
            if app.generation() != generation {
                return;
            }
            match done {
                Ok(p) => {
                    app.project_notes.borrow_mut().remove(&id);
                    if p.has_repo {
                        app.repo_failed.borrow_mut().remove(&id);
                    }
                    app.project_news(p);
                }
                Err(e) => {
                    app.project_notes.borrow_mut().insert(id, e.plain());
                    app.show_chats();
                }
            }
        });
    }

    /// Removes a project whose download never finished.
    fn remove_download(self: &Rc<Self>, id: &str) {
        let Some((api, ..)) = self.place() else { return };
        let (app, generation, id) = (self.clone(), self.generation(), id.to_owned());
        glib::spawn_future_local(async move {
            let asked = id.clone();
            let done = rt::net(async move { api.remove_failed_download(&asked).await }).await;
            if app.generation() != generation {
                return;
            }
            match done {
                Ok(()) => {
                    let open = app.shows(&View::Project(id.clone()));
                    if let Some(s) = app.session.borrow_mut().as_mut() {
                        s.projects.list.retain(|p| p.id != id);
                    }
                    if open {
                        app.show_all_projects(false);
                    } else {
                        app.show_chats();
                    }
                }
                Err(e) => {
                    app.project_notes.borrow_mut().insert(id, e.plain());
                    app.show_chats();
                }
            }
        });
    }

    /// Tries again to make the GitHub repo that could not be made with the project.
    pub(super) fn make_repo(self: &Rc<Self>, id: &str) {
        let Some((api, ..)) = self.place() else { return };
        let (app, generation, id) = (self.clone(), self.generation(), id.to_owned());
        glib::spawn_future_local(async move {
            let asked = id.clone();
            let done = rt::net(async move { api.create_repo(&asked).await }).await;
            if app.generation() != generation {
                return;
            }
            match done {
                Ok(p) => {
                    app.repo_failed.borrow_mut().remove(&id);
                    app.project_news(p);
                }
                Err(e) => {
                    app.repo_failed.borrow_mut().insert(id, rules::repo_not_made(&e.plain()));
                    app.show_chats();
                }
            }
        });
    }

    /// Why the project has no GitHub repo although one was asked for.
    pub(super) fn repo_note(&self, p: &Project) -> Option<String> {
        self.repo_failed.borrow().get(&p.id).filter(|_| !p.has_repo).cloned()
    }

    /// What the server last refused about this project.
    pub(super) fn project_note(&self, id: &str) -> Option<String> {
        self.project_notes.borrow().get(id).cloned()
    }
}
