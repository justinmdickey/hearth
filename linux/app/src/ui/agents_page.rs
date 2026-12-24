//! A project's AGENTS.md, or the instructions of a profile: read and edit. What is typed is kept on this computer until it is
//! saved, and a text somebody else changed meanwhile is never overwritten: the person sees both
//! and chooses. The rules are in `hearth_core::doc`.

use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use std::rc::Rc;

use adw::prelude::*;
use gtk::glib;

use hearth_core::doc::{aside_key, draft_key, to_draft, Edit, Kept};
use hearth_core::draft::{Draft, Drafts};
use hearth_core::new_project;

use super::group::{plain, standing, Group};
use super::new_project::{buttons, page, waiting};
use super::projects::{asleep_at_first, clear, label, pill};
use super::{App, View};
use crate::rt;

/// A button of this page: its label, and what a press does.
type Act = (&'static str, fn(&AgentsPage, &Rc<App>));

pub struct AgentsPage {
    pub root: adw::ToolbarView,
    title: gtk::Label,
    pub back: gtk::Button,
    pub save: gtk::Button,
    discard: gtk::Button,
    /// What is to say or to choose, above the text.
    top: gtk::Box,
    pub text: gtk::TextView,
    text_box: gtk::Box,
    /// Two versions beside each other, or the one that was set aside.
    versions: gtk::Box,
    /// The project; of a profile's instructions its key with [`PROFILE`] in front.
    project: RefCell<String>,
    name: RefCell<String>,
    /// The edits of this session, by project.
    edits: RefCell<HashMap<String, Edit>>,
    store: RefCell<Option<Drafts>>,
    /// The text on the page is being set, not typed.
    setting: Cell<bool>,
    comparing: Cell<bool>,
    showing_aside: Cell<bool>,
    drafting: Cell<bool>,
    /// What to know about a text that was just put in the box.
    lead: RefCell<Option<&'static str>>,
}

/// In front of a profile's id, where a project's would stand.
const PROFILE: &str = "profile:";

fn of_profile(key: &str) -> Option<&str> {
    key.strip_prefix(PROFILE)
}

fn text_view(editable: bool) -> gtk::TextView {
    let v = gtk::TextView::builder().editable(editable).cursor_visible(editable).wrap_mode(gtk::WrapMode::WordChar).accepts_tab(false).top_margin(12).bottom_margin(12).left_margin(14).right_margin(14).build();
    // The letters of code in chats, and their line height.
    v.add_css_class("mono");
    v.add_css_class("doc");
    v
}

fn boxed(v: &gtk::TextView) -> gtk::Box {
    let b = gtk::Box::builder().build();
    b.add_css_class("group");
    v.set_hexpand(true);
    b.append(v);
    b
}

impl AgentsPage {
    pub fn new() -> AgentsPage {
        let title = gtk::Label::new(None);
        let (root, back, body) = page(&title);
        let top = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(8).build();
        let text = text_view(true);
        text.set_size_request(-1, 220);
        let text_box = boxed(&text);
        let versions = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(12).visible(false).build();
        let (save, discard) = (pill("Save", true), pill("Discard", false));
        body.append(&top);
        body.append(&text_box);
        body.append(&versions);
        // The buttons stay in sight under a long text.
        let row = buttons();
        row.set_margin_top(8);
        row.set_margin_bottom(12);
        row.set_margin_start(16);
        row.set_margin_end(16);
        row.append(&save);
        row.append(&discard);
        root.add_bottom_bar(&adw::Clamp::builder().unit(adw::LengthUnit::Px).maximum_size(super::columns::WIDEST).tightening_threshold(super::columns::WIDEST).child(&row).build());
        AgentsPage {
            root,
            title,
            back,
            save,
            discard,
            top,
            text,
            text_box,
            versions,
            project: Default::default(),
            name: Default::default(),
            edits: Default::default(),
            store: Default::default(),
            setting: Cell::new(false),
            comparing: Cell::new(false),
            showing_aside: Cell::new(false),
            drafting: Cell::new(false),
            lead: RefCell::new(None),
        }
    }

    pub fn wire(&self, app: &Rc<App>) {
        let weak = Rc::downgrade(app);
        self.text.buffer().connect_changed(move |b| {
            let Some(app) = weak.upgrade() else { return };
            let page = &app.shell.agents;
            if page.setting.get() {
                return;
            }
            let typed = b.text(&b.start_iter(), &b.end_iter(), true).to_string();
            page.lead.replace(None);
            page.with(|e| e.typed(&typed));
            page.keep();
            page.draw(&app);
        });
        let weak = Rc::downgrade(app);
        self.save.connect_clicked(move |_| {
            if let Some(app) = weak.upgrade() {
                app.shell.agents.save_now(&app, false);
            }
        });
        let weak = Rc::downgrade(app);
        self.discard.connect_clicked(move |_| {
            if let Some(app) = weak.upgrade() {
                app.shell.agents.ask_discard(&app);
            }
        });
        let weak = Rc::downgrade(app);
        self.back.connect_clicked(move |_| {
            let Some(app) = weak.upgrade() else { return };
            let page = &app.shell.agents;
            if page.comparing.replace(false) | page.showing_aside.replace(false) {
                return page.draw(&app);
            }
            let id = page.project.borrow().clone();
            if of_profile(&id).is_some() {
                return app.back_to_settings();
            }
            app.open_project(&id);
        });
    }

    /// Where unfinished edits are kept from here on.
    pub fn set_store(&self, store: Option<Drafts>) {
        self.edits.borrow_mut().clear();
        self.store.replace(store);
    }

    fn with<R>(&self, f: impl FnOnce(&mut Edit) -> R) -> Option<R> {
        self.edits.borrow_mut().get_mut(&*self.project.borrow()).map(f)
    }

    /// The edit on the page (dev walk).
    pub fn edit(&self) -> Edit {
        self.edits.borrow().get(&*self.project.borrow()).cloned().unwrap_or_default()
    }

    fn load(&self, key: &str) -> Draft {
        self.store.borrow().as_ref().map(|s| s.load(key)).unwrap_or_default()
    }

    /// Keeps what is typed, and the version set aside, on this computer.
    fn keep(&self) {
        let (id, edit) = (self.project.borrow().clone(), self.edit());
        if let Some(store) = self.store.borrow().as_ref() {
            store.save(&draft_key(&id), edit.to_keep());
            if let Some((text, _)) = &edit.set_aside {
                store.save(&aside_key(&id), to_draft(text, ""));
            }
        }
    }

    fn open(&self, app: &Rc<App>, id: &str, name: &str) {
        self.project.replace(id.to_owned());
        self.name.replace(name.to_owned());
        self.comparing.set(false);
        self.showing_aside.set(false);
        self.drafting.set(false);
        self.lead.replace(None);
        let project = of_profile(id).is_none();
        self.title.set_label(if project { "AGENTS.md" } else { "Instructions" });
        // Instructions are read as words, not as a file.
        if project {
            self.text.add_css_class("mono");
        } else {
            self.text.remove_css_class("mono");
        }
        if !self.edits.borrow().contains_key(id) {
            let kept = self.load(&draft_key(id));
            self.edits.borrow_mut().insert(id.to_owned(), Edit::open(&kept));
        }
        self.draw(app);
        self.read(app);
    }

    fn read(&self, app: &Rc<App>) {
        let Some((api, ..)) = app.place() else { return };
        let (app, generation, id) = (app.clone(), app.generation(), self.project.borrow().clone());
        glib::spawn_future_local(async move {
            let asked = id.clone();
            let got = rt::net(async move {
                match of_profile(&asked) {
                    Some(profile) => api.instructions(profile).await,
                    None => api.agents(&asked).await,
                }
            })
            .await;
            if app.generation() != generation {
                return;
            }
            let page = &app.shell.agents;
            if let Some(e) = page.edits.borrow_mut().get_mut(&id) {
                match got {
                    Ok(doc) => e.read(doc),
                    Err(why) => e.read_failed(&why),
                }
            }
            if *page.project.borrow() == id {
                page.keep();
                page.draw(&app);
            }
        });
    }

    /// A push says the project's AGENTS.md has this version now.
    pub fn news(&self, app: &Rc<App>, version: &str) {
        if self.edit().is_news(version) {
            self.read(app);
        }
    }

    fn save_now(&self, app: &Rc<App>, mine: bool) {
        let Some((api, ..)) = app.place() else { return };
        let Some((text, base)) = self.with(|e| if mine { e.keep_mine() } else { e.save() }).flatten() else { return };
        self.comparing.set(false);
        self.lead.replace(None);
        self.draw(app);
        let (app, generation, id) = (app.clone(), app.generation(), self.project.borrow().clone());
        glib::spawn_future_local(async move {
            let (asked, sent) = (id.clone(), text.clone());
            let done = rt::net(async move {
                match of_profile(&asked) {
                    Some(profile) => api.save_instructions(profile, &sent, &base).await,
                    None => api.save_agents(&asked, &sent, &base).await,
                }
            })
            .await;
            if app.generation() != generation {
                return;
            }
            let page = &app.shell.agents;
            if let Some(e) = page.edits.borrow_mut().get_mut(&id) {
                e.saved(&text, done);
            }
            if *page.project.borrow() == id {
                page.keep();
                page.draw(&app);
            }
        });
    }

    fn ask_discard(&self, app: &Rc<App>) {
        clear(&self.top);
        let over = standing();
        over.append(&label("Discard what you typed?", &["strong"]));
        over.append(&label("The saved text comes back.", &["dim"]));
        let row = buttons();
        let (yes, no) = (pill("Discard it", false), pill("Keep it", false));
        asleep_at_first(&yes);
        let weak = Rc::downgrade(app);
        yes.connect_clicked(move |_| {
            if let Some(app) = weak.upgrade() {
                app.shell.agents.with(Edit::discard);
                app.shell.agents.keep();
                app.shell.agents.draw(&app);
            }
        });
        let weak = Rc::downgrade(app);
        no.connect_clicked(move |_| {
            if let Some(app) = weak.upgrade() {
                app.shell.agents.draw(&app);
            }
        });
        row.append(&yes);
        row.append(&no);
        over.append(&row);
        self.top.append(&over);
        self.discard.set_sensitive(false);
        no.grab_focus();
    }

    /// A line with buttons, above the text.
    fn say(&self, app: &Rc<App>, text: &str, classes: &[&str], acts: &[Act]) {
        let over = standing();
        over.append(&label(text, classes));
        self.top.append(&over);
        if acts.is_empty() {
            return;
        }
        let row = buttons();
        for (name, act) in acts {
            let b = pill(name, false);
            let (weak, act) = (Rc::downgrade(app), *act);
            b.connect_clicked(move |_| {
                if let Some(app) = weak.upgrade() {
                    act(&app.shell.agents, &app);
                }
            });
            row.append(&b);
        }
        over.append(&row);
    }

    pub fn draw(&self, app: &Rc<App>) {
        let e = self.edit();
        let b = self.text.buffer();
        if b.text(&b.start_iter(), &b.end_iter(), true) != e.text {
            self.setting.set(true);
            b.set_text(&e.text);
            b.place_cursor(&b.start_iter());
            self.setting.set(false);
        }
        clear(&self.top);
        clear(&self.versions);
        let comparing = self.comparing.get() && e.theirs.is_some();
        let aside = self.load(&aside_key(&self.project.borrow())).text;
        let aside = e.set_aside.as_ref().map(|(text, _)| text.clone()).unwrap_or(aside);
        let showing_aside = self.showing_aside.get() && !aside.is_empty();
        let known = e.base.is_some() || !e.text.is_empty();
        self.text_box.set_visible(known && !comparing && !showing_aside);
        self.versions.set_visible(comparing || showing_aside);
        if comparing {
            return self.draw_versions(app, &e);
        }
        if showing_aside {
            return self.draw_aside(app, &aside);
        }
        self.save.set_visible(true);
        self.save.set_label(match (e.saving, e.dirty(), e.base.as_ref().is_some_and(|b| b.exists)) {
            (true, ..) => "Saving",
            (_, false, true) => "Saved",
            _ => "Save",
        });
        self.save.set_sensitive(e.can_save());
        self.discard.set_visible(e.base.is_some() && e.dirty() && !e.saving && e.theirs.is_none());
        self.discard.set_sensitive(true);

        let about = match of_profile(&self.project.borrow()) {
            Some(_) => format!("{} · Read at the start of every chat in this profile.", self.name.borrow()),
            None => "Claude and the local models both follow it".to_owned(),
        };
        self.top.append(&label(&about, &["small", "muted"]));
        if e.loading && !known {
            self.top.append(&waiting("Loading"));
        }
        if let Some(p) = &e.problem {
            let again: &[Act] = if e.base.is_none() { &[("Try again", |page, app| page.read(app))] } else { &[] };
            self.say(app, p, &["error-text"], again);
        }
        if e.theirs.is_some() {
            self.say(
                app,
                "This changed somewhere else while you were editing. Your text is safe here. Nothing has been overwritten.",
                &["warning-text"],
                &[("Compare", |page, app| {
                    page.comparing.set(true);
                    page.draw(app);
                })],
            );
        } else if e.restored && e.dirty() {
            self.say(app, "Not saved yet. You typed this last time.", &["dim"], &[]);
        }
        if let Some((_, kept)) = &e.set_aside {
            let what = if *kept == Kept::Mine { "Saved your version. The other one is set aside." } else { "Kept the saved version. Yours is set aside." };
            self.say(app, what, &["dim"], &[("See it", |page, app| page.see_aside(app))]);
        } else if !aside.is_empty() && !e.dirty() {
            self.say(app, "Another version is set aside on this computer.", &["small", "dim"], &[("See it", |page, app| page.see_aside(app))]);
        }
        if let Some(lead) = *self.lead.borrow() {
            self.say(app, lead, &["dim"], &[]);
        }
        if self.drafting.get() {
            self.top.append(&waiting("Writing a first draft from what is in the project. This can take half a minute."));
        } else if e.base.as_ref().is_some_and(|b| !b.exists) && e.text.is_empty() {
            self.say(
                app,
                "There is no text yet. They can work without it; they just start cold.",
                &["dim"],
                &[
                    ("Draft one from the project", |page, app| page.draft(app)),
                    ("Blank starter", |page, app| {
                        let text = new_project::starter(&page.name.borrow());
                        page.put(app, &text, "A blank starter. Fill in what matters: nothing is saved until you press Save.");
                    }),
                ],
            );
        }
    }

    fn see_aside(&self, app: &Rc<App>) {
        self.showing_aside.set(true);
        self.draw(app);
    }

    fn draw_versions(&self, app: &Rc<App>, e: &Edit) {
        self.save.set_visible(false);
        self.discard.set_visible(false);
        let over = standing();
        self.top.append(&over);
        over.append(&label("Two versions", &["strong"]));
        over.append(&label("The one you don’t keep is set aside, not deleted.", &["dim"]));
        let theirs = e.theirs.as_ref().map(|t| t.text.as_str()).unwrap_or("");
        for (head, text, keep, mine) in [("Yours", e.text.as_str(), "Keep mine", true), ("Saved", theirs, "Keep the saved one", false)] {
            let button = pill(keep, false);
            let weak = Rc::downgrade(app);
            button.connect_clicked(move |_| {
                let Some(app) = weak.upgrade() else { return };
                let page = &app.shell.agents;
                if mine {
                    return page.save_now(&app, true);
                }
                page.comparing.set(false);
                page.with(Edit::keep_theirs);
                page.keep();
                page.draw(&app);
            });
            let version = Group::new(head);
            version.at_end(&button);
            version.body.append(&read_only(text));
            self.versions.append(&version.root);
        }
    }

    fn draw_aside(&self, app: &Rc<App>, text: &str) {
        self.save.set_visible(false);
        self.discard.set_visible(false);
        let over = standing();
        over.append(&label("The version that was set aside", &["strong"]));
        let row = buttons();
        let (close, delete) = (pill("Back to the text", false), pill("Delete it", false));
        let weak = Rc::downgrade(app);
        close.connect_clicked(move |_| {
            if let Some(app) = weak.upgrade() {
                app.shell.agents.showing_aside.set(false);
                app.shell.agents.draw(&app);
            }
        });
        let weak = Rc::downgrade(app);
        delete.connect_clicked(move |_| {
            let Some(app) = weak.upgrade() else { return };
            let page = &app.shell.agents;
            page.showing_aside.set(false);
            page.with(|e| e.set_aside = None);
            if let Some(store) = page.store.borrow().as_ref() {
                store.save(&aside_key(&page.project.borrow()), Draft::default());
            }
            page.draw(&app);
        });
        row.append(&close);
        row.append(&delete);
        over.append(&row);
        self.top.append(&over);
        let version = plain();
        version.append(&read_only(text));
        self.versions.append(&version);
    }

    /// Puts a text in the box as if it had been typed: nothing is saved.
    fn put(&self, app: &Rc<App>, text: &str, lead: &'static str) {
        self.with(|e| e.typed(text));
        self.lead.replace(Some(lead));
        self.keep();
        self.draw(app);
    }

    fn draft(&self, app: &Rc<App>) {
        let Some((api, ..)) = app.place() else { return };
        self.drafting.set(true);
        self.draw(app);
        let (app, generation, id) = (app.clone(), app.generation(), self.project.borrow().clone());
        glib::spawn_future_local(async move {
            let asked = id.clone();
            let got = rt::net(async move { api.agents_draft(&asked).await }).await;
            let page = &app.shell.agents;
            if app.generation() != generation || *page.project.borrow() != id {
                return;
            }
            page.drafting.set(false);
            // Typed meanwhile: that stays.
            if !page.edit().text.is_empty() {
                return page.draw(&app);
            }
            match got {
                Ok((text, true)) => page.put(&app, &text, "A first draft, written from what is in the project. Check it: nothing is saved until you press Save."),
                Ok((text, false)) => page.put(&app, &text, "A blank starter: no model was free to write one. Nothing is saved until you press Save."),
                Err(_) => {
                    let text = new_project::starter(&page.name.borrow());
                    page.put(&app, &text, "Couldn’t write a draft, so this is a blank starter. Nothing is saved until you press Save.");
                }
            }
        });
    }
}

fn read_only(text: &str) -> gtk::TextView {
    let v = text_view(false);
    v.buffer().set_text(text);
    v
}

impl App {
    /// The instructions of a profile, from its page in Settings: Back goes there again.
    pub fn open_instructions(self: &Rc<Self>, profile: &str, name: &str) {
        self.set_view(View::Instructions);
        self.show_chats();
        self.shell.close_drawer();
        self.close_settings();
        self.shell.agents.open(self, &format!("{PROFILE}{profile}"), name);
    }

    /// Settings as they were left for a page beside them.
    pub(super) fn back_to_settings(self: &Rc<Self>) {
        self.back_to_chat();
        self.stack.set_visible_child_name("settings");
        self.settings.profiles.back.grab_focus();
    }

    /// A project's AGENTS.md, to read and edit.
    pub fn open_agents(self: &Rc<Self>, id: &str) {
        let Some(name) = self.session.borrow().as_ref().and_then(|s| s.projects.by_id(id).map(|p| p.name.clone())) else { return };
        self.set_view(View::Agents(id.to_owned()));
        self.show_chats();
        self.shell.close_drawer();
        self.shell.agents.open(self, id, &name);
    }
}
