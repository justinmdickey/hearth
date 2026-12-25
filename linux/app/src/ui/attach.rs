//! Files on a message: the menu of the +, the files that wait above the words, and those on a
//! message in the chat. What goes where and when is in `hearth_core::attach`.

use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::rc::Rc;

use gtk::prelude::*;
use gtk::{glib, pango};

use hearth_core::api::Api;
use hearth_core::attach::{self, BoxFile, ChatCan, Limits, SentFile};
use hearth_core::files::{Item, Kind};

use super::icons;
use super::rich::Env;
use super::rich_draw::Columns;
use super::scale::scaled;
use crate::rt;

/// The narrowest a file in the box is, and the most beside each other.
const CHIP: i32 = 210;
const CHIPS: i32 = 3;

type Tell = Box<dyn Fn(&BoxFile)>;

/// The files of the next message.
pub struct Tray {
    pub root: gtk::Box,
    files: RefCell<Vec<BoxFile>>,
    place: RefCell<Option<(Api, String)>>,
    chat: RefCell<String>,
    limits: Cell<Option<Limits>>,
    can: RefCell<ChatCan>,
    uploads: RefCell<HashMap<String, tokio::task::AbortHandle>>,
    /// The files changed: how the box is kept, and whether it can go.
    changed: RefCell<Option<Box<dyn Fn()>>>,
    /// A file of a chat that is not shown went on.
    elsewhere: RefCell<Option<Tell>>,
    /// The chips as drawn, to change one line and not the row.
    chips: RefCell<Vec<(BoxFile, gtk::Label)>>,
}

impl Tray {
    pub fn new() -> Rc<Tray> {
        let root = gtk::Box::builder().orientation(gtk::Orientation::Vertical).margin_start(6).margin_end(6).margin_top(6).visible(false).build();
        Rc::new(Tray {
            root,
            files: RefCell::default(),
            place: RefCell::default(),
            chat: RefCell::default(),
            limits: Cell::default(),
            can: RefCell::default(),
            uploads: RefCell::default(),
            changed: RefCell::default(),
            elsewhere: RefCell::default(),
            chips: RefCell::default(),
        })
    }

    pub fn wire(&self, changed: impl Fn() + 'static, elsewhere: impl Fn(&BoxFile) + 'static) {
        self.changed.replace(Some(Box::new(changed)));
        self.elsewhere.replace(Some(Box::new(elsewhere)));
    }

    /// The chat that opens next: where its files go. Before its draft is shown.
    pub fn place(self: &Rc<Self>, api: Api, profile: &str, chat: &str, limits: Option<Limits>) {
        self.place.replace(Some((api.clone(), profile.to_owned())));
        self.can.take();
        self.chat.replace(chat.to_owned());
        self.limits.set(limits);
        let (me, chat) = (Rc::downgrade(self), chat.to_owned());
        let asked = (chat.clone(), profile.to_owned());
        glib::spawn_future_local(async move {
            let Some(can) = rt::net(async move { api.can(&asked.0, &asked.1).await.ok() }).await else { return };
            if let Some(me) = me.upgrade().filter(|me| *me.chat.borrow() == chat) {
                me.can.replace(can);
                if let Some(f) = me.changed.borrow().as_ref() {
                    f();
                }
            }
        });
    }

    /// What the server takes, once it has said so.
    pub fn know(&self, limits: Option<Limits>) {
        self.limits.set(limits);
    }

    /// What the server says can be done with this chat.
    pub fn can(&self) -> ChatCan {
        self.can.borrow().clone()
    }

    pub fn chat(&self) -> String {
        self.chat.borrow().clone()
    }

    /// The server, the profile and the chat.
    pub fn place_of(&self) -> Option<(Api, String, String)> {
        self.place.borrow().clone().map(|(api, profile)| (api, profile, self.chat()))
    }

    /// Whether File is offered: the server knows files, and this chat did not say no.
    pub fn offers(&self) -> bool {
        self.limits.get().is_some() && self.can.borrow().no_files().is_none()
    }

    pub fn files(&self) -> Vec<BoxFile> {
        self.files.borrow().clone()
    }

    pub fn is_empty(&self) -> bool {
        self.files.borrow().is_empty()
    }

    /// Why the message cannot go yet.
    pub fn holds_up(&self) -> Option<String> {
        attach::holds_up(&self.files.borrow(), self.limits.get())
    }

    /// The box of another chat. What was going on goes on; what stopped with the app starts again.
    pub fn show(self: &Rc<Self>, files: Vec<BoxFile>) {
        self.files.replace(files);
        self.draw();
        let idle: Vec<BoxFile> = self.files.borrow().iter().filter(|f| f.going() && !self.uploads.borrow().contains_key(&f.upload_id)).cloned().collect();
        idle.into_iter().for_each(|f| self.upload(f));
    }

    /// Files of a message that came back go before those added since.
    pub fn came_back(self: &Rc<Self>, files: &[SentFile]) {
        let mut all: Vec<BoxFile> = files.iter().map(BoxFile::back).collect();
        let since = self.files.take();
        all.extend(since.into_iter().filter(|f| !files.iter().any(|b| f.sent.as_ref().is_some_and(|s| s.id == b.id))));
        self.files.replace(all);
        self.draw();
    }

    /// Takes files from the disk. The first of the answer: those for a chat that is no longer
    /// shown; the second: one line about what could not come.
    pub async fn take(self: &Rc<Self>, paths: Vec<PathBuf>, online: bool, here: impl Fn() -> bool) -> (Vec<BoxFile>, Option<String>) {
        let no = |why: &str| (Vec::new(), Some(why.to_owned()));
        let Some(limits) = self.limits.get() else { return no(if online { attach::OLD_SERVER } else { "Can\u{2019}t send files while offline" }) };
        if let Some(why) = self.can.borrow().no_files() {
            return no(&why);
        }
        let Some((_, profile)) = self.place.borrow().clone() else { return no(attach::OLD_SERVER) };
        let looked = gtk::gio::spawn_blocking(move || paths.iter().map(|p| attach::take(p, limits.bytes, &profile)).collect::<Vec<_>>()).await.unwrap_or_default();
        let mut why = None;
        let mut out = Vec::new();
        let there = if here() { self.files.borrow().len() } else { 0 };
        for f in looked {
            match f {
                Ok(_) if there + out.len() >= limits.files => why = why.or_else(|| Some(attach::too_many(limits.files))),
                Ok(f) => out.push(f),
                Err(e) => why = why.or(Some(e)),
            }
        }
        if here() {
            self.files.borrow_mut().extend(out.iter().cloned());
            self.draw();
            out.drain(..).for_each(|f| self.upload(f));
        }
        (out, why)
    }

    fn upload(self: &Rc<Self>, f: BoxFile) {
        let Some((api, _)) = self.place.borrow().clone() else { return };
        let id = f.upload_id.clone();
        let (tell, mut told) = tokio::sync::mpsc::unbounded_channel();
        let task = rt::handle().spawn(async move {
            api.attach(f, |f| {
                let _ = tell.send(f.clone());
            })
            .await;
        });
        if let Some(old) = self.uploads.borrow_mut().insert(id.clone(), task.abort_handle()) {
            old.abort();
        }
        let me = Rc::downgrade(self);
        glib::spawn_future_local(async move {
            while let Some(f) = told.recv().await {
                let Some(me) = me.upgrade() else { return };
                if !f.going() {
                    me.uploads.borrow_mut().remove(&f.upload_id);
                }
                me.went_on(f);
            }
        });
    }

    fn went_on(self: &Rc<Self>, f: BoxFile) {
        let at = self.files.borrow().iter().position(|b| b.upload_id == f.upload_id);
        match at {
            Some(i) => {
                self.files.borrow_mut()[i] = f;
                self.draw();
            }
            None => {
                if let Some(tell) = self.elsewhere.borrow().as_ref() {
                    tell(&f);
                }
            }
        }
    }

    pub fn retry(self: &Rc<Self>, upload_id: &str) {
        let f = self.files.borrow().iter().find(|f| f.upload_id == upload_id && f.again).cloned();
        if let Some(f) = f {
            self.upload(BoxFile { problem: None, again: false, ..f });
        }
    }

    pub fn remove(self: &Rc<Self>, upload_id: &str) {
        let Some(at) = self.files.borrow().iter().position(|f| f.upload_id == upload_id) else { return };
        let f = self.files.borrow_mut().remove(at);
        if let Some(going) = self.uploads.borrow_mut().remove(upload_id) {
            going.abort();
        }
        self.draw();
        // One that came back stays with the chat; the server says so itself.
        if let Some((api, _)) = self.place.borrow().clone() {
            rt::handle().spawn(async move { api.unattach(&f).await });
        }
    }

    fn draw(self: &Rc<Self>) {
        let files = self.files.borrow().clone();
        let same = {
            let mut chips = self.chips.borrow_mut();
            let same = chips.len() == files.len() && chips.iter().zip(&files).all(|((was, _), f)| was.upload_id == f.upload_id && was.problem == f.problem && was.again == f.again);
            if same {
                for ((was, line), f) in chips.iter_mut().zip(&files) {
                    line.set_label(&f.line());
                    *was = f.clone();
                }
            }
            same
        };
        if !same {
            while let Some(c) = self.root.first_child() {
                self.root.remove(&c);
            }
            let row = Columns::new(CHIP, CHIPS);
            let chips = files.iter().map(|f| {
                let (chip, line) = self.chip(f);
                row.append(&chip);
                (f.clone(), line)
            });
            let chips: Vec<_> = chips.collect();
            self.chips.replace(chips);
            self.root.append(&row);
            self.root.set_visible(!files.is_empty());
        }
        if let Some(tell) = self.changed.borrow().as_ref() {
            tell();
        }
    }

    fn chip(self: &Rc<Self>, f: &BoxFile) -> (gtk::Widget, gtk::Label) {
        let chip = gtk::Box::builder().spacing(10).build();
        chip.add_css_class("file-chip");
        chip.append(&icons::image("file"));
        let (words, line) = two_lines(&f.name, &f.line());
        if f.problem.is_some() {
            line.add_css_class("error-text");
            line.set_wrap(true);
            line.set_ellipsize(pango::EllipsizeMode::None);
        }
        chip.append(&words);
        if f.again {
            let again = icons::button("retry", &format!("Try {} again", f.name));
            let (me, id) = (Rc::downgrade(self), f.upload_id.clone());
            again.connect_clicked(move |_| {
                if let Some(me) = me.upgrade() {
                    me.retry(&id);
                }
            });
            chip.append(&again);
        }
        let off = icons::button("close", &format!("Remove {}", f.name));
        let (me, id) = (Rc::downgrade(self), f.upload_id.clone());
        off.connect_clicked(move |_| {
            if let Some(me) = me.upgrade() {
                me.remove(&id);
            }
        });
        chip.append(&off);
        (chip.upcast(), line)
    }
}

fn two_lines(name: &str, below: &str) -> (gtk::Box, gtk::Label) {
    let words = gtk::Box::builder().orientation(gtk::Orientation::Vertical).hexpand(true).valign(gtk::Align::Center).build();
    let n = gtk::Label::builder().label(name).xalign(0.0).ellipsize(pango::EllipsizeMode::Middle).tooltip_text(name).build();
    n.add_css_class("name");
    let line = gtk::Label::builder().label(below).xalign(0.0).ellipsize(pango::EllipsizeMode::End).build();
    line.add_css_class("small");
    line.add_css_class("muted");
    words.append(&n);
    words.append(&line);
    (words, line)
}

/// The files of a message in the chat: a press opens one, and it can be saved.
pub fn sent(env: &Rc<Env>, files: &[SentFile]) -> Option<gtk::Widget> {
    if files.is_empty() {
        return None;
    }
    let all = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(4).halign(gtk::Align::End).build();
    for f in files {
        let row = gtk::Box::builder().build();
        row.add_css_class("file-chip");
        row.add_css_class("sent");
        let inside = gtk::Box::builder().spacing(10).build();
        inside.append(&icons::image("file"));
        let (words, line) = two_lines(&f.name, &hearth_core::files::size(f.size));
        words.set_width_request(CHIP - 60);
        inside.append(&words);
        let open = gtk::Button::builder().child(&inside).hexpand(true).tooltip_text(format!("Open {}", f.name)).build();
        open.add_css_class("flat");
        open.update_property(&[gtk::accessible::Property::Label(&format!("Open {}", f.name))]);
        let save = icons::button("download", &format!("Save {}", f.name));
        for (b, opens) in [(&open, true), (&save, false)] {
            let (env, f, line) = (env.clone(), f.clone(), line.downgrade());
            b.connect_clicked(move |b| {
                b.set_sensitive(false);
                let (env, f, line, b) = (env.clone(), f.clone(), line.clone(), b.clone());
                glib::spawn_future_local(async move {
                    let said = if opens { open_file(&env, &b, &f).await } else { save_file(&env, &f).await };
                    b.set_sensitive(true);
                    if let (Some(line), Some((said, bad))) = (line.upgrade(), said) {
                        line.set_label(said);
                        if bad {
                            line.add_css_class("error-text");
                        } else {
                            line.remove_css_class("error-text");
                        }
                    }
                });
            });
        }
        row.append(&open);
        row.append(&save);
        all.append(&row);
    }
    Some(all.upcast())
}

type Said = Option<(&'static str, bool)>;

async fn bytes(env: &Env, f: &SentFile) -> Option<Vec<u8>> {
    let (api, profile, id) = (env.api.borrow().clone()?, env.profile.borrow().clone(), f.id.clone());
    rt::net(async move { api.attached_file(&id, &profile).await.ok() }).await
}

async fn save_file(env: &Rc<Env>, f: &SentFile) -> Said {
    let Some(bytes) = bytes(env, f).await else { return Some(("Couldn't get that file", true)) };
    Some(if env.keep(&f.name, bytes).await { ("Saved to Downloads", false) } else { ("Couldn't save it", true) })
}

/// Another program opens a copy that only this person can read.
async fn open_file(env: &Rc<Env>, from: &gtk::Button, f: &SentFile) -> Said {
    let Some(bytes) = bytes(env, f).await else { return Some(("Couldn't get that file", true)) };
    let item = Item { kind: Kind::File, key: format!("attachments/{}", f.id), name: f.name.clone(), ext: String::new(), mime: f.kind.clone(), size: f.size, at: 0, pinned: false, session: None, message: None, automation: None };
    let dir = super::files::outside_dir();
    let put = gtk::gio::spawn_blocking(move || hearth_core::files::put_outside(&dir, &item, &bytes)).await;
    let Ok(Ok(path)) = put else { return Some(("Couldn't open it", true)) };
    if env.dev.borrow().is_some() {
        env.opened.borrow_mut().push(path.to_string_lossy().into_owned());
        return None;
    }
    let launcher = gtk::FileLauncher::new(Some(&gtk::gio::File::for_path(&path)));
    let window = from.root().and_downcast::<gtk::Window>();
    match launcher.launch_future(window.as_ref()).await {
        Err(e) if !e.matches(gtk::DialogError::Dismissed) => Some(("No app here opens that", true)),
        _ => None,
    }
}

/// One line of the menu under the +.
pub struct Row {
    pub icon: &'static str,
    pub name: &'static str,
    /// A short second line. May be empty.
    pub about: &'static str,
    pub act: Box<dyn Fn()>,
}

/// The menu, made anew each time it opens: what a chat can do differs.
pub fn menu(button: &gtk::Button, rows: Vec<Row>) -> gtk::Popover {
    menu_with(button, None, rows)
}

/// The same under a sentence that has no other place.
pub fn menu_with(button: &gtk::Button, says: Option<&str>, rows: Vec<Row>) -> gtk::Popover {
    let list = gtk::Box::builder().orientation(gtk::Orientation::Vertical).width_request(190).build();
    if let Some(says) = says {
        list.append(&gtk::Label::builder().label(says).xalign(0.0).wrap(true).max_width_chars(34).css_classes(["small", "dim", "menu-says"]).build());
    }
    let pop = gtk::Popover::builder().has_arrow(false).position(gtk::PositionType::Top).halign(gtk::Align::Start).build();
    pop.add_css_class("picker");
    for r in rows {
        let line = gtk::Box::builder().spacing(10).build();
        line.append(&icons::image(r.icon));
        let words = gtk::Box::builder().orientation(gtk::Orientation::Vertical).valign(gtk::Align::Center).build();
        words.append(&gtk::Label::builder().label(r.name).xalign(0.0).build());
        if !r.about.is_empty() {
            words.append(&gtk::Label::builder().label(r.about).xalign(0.0).css_classes(["small", "dim"]).build());
        }
        line.append(&words);
        let b = gtk::Button::builder().child(&line).build();
        b.add_css_class("menu-row");
        let (pop, act) = (pop.downgrade(), r.act);
        b.connect_clicked(move |_| {
            if let Some(pop) = pop.upgrade() {
                pop.popdown();
            }
            act();
        });
        list.append(&b);
    }
    pop.set_child(Some(&scaled(&list)));
    pop.set_parent(button);
    pop.connect_closed(|pop| {
        let pop = pop.clone();
        glib::idle_add_local_once(move || pop.unparent());
    });
    pop.popup();
    pop
}

/// Whether a dropped or pasted file goes as a picture the model sees.
pub fn is_picture(path: &Path) -> bool {
    path.file_name().is_some_and(|n| hearth_core::pictures::looks_like_a_picture(&n.to_string_lossy()))
}
