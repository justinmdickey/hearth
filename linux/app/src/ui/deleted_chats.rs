//! "Deleted chats", from Settings: the chats of the profile that can still be brought back.

use std::cell::Cell;
use std::rc::Rc;

use adw::prelude::*;
use gtk::{glib, pango};
use hearth_core::delete_chat::{when_deleted, Gone, KEPT_ANY, NONE_GONE};

use super::group::part;
use super::projects::{clear, label, pill};
use super::shell::clock;
use super::{icons, rt, App};

pub struct DeletedPage {
    pub root: adw::ToolbarView,
    pub back: gtk::Button,
    list: gtk::Box,
    /// Counts the times it was opened: an answer to an earlier time is dropped.
    asked: Cell<u64>,
}

impl DeletedPage {
    pub fn new() -> DeletedPage {
        let back = icons::button("back", "Back (Esc)");
        let header = adw::HeaderBar::builder().title_widget(&gtk::Label::builder().label("Deleted chats").css_classes(["title"]).build()).build();
        header.pack_start(&back);
        let list = gtk::Box::builder().orientation(gtk::Orientation::Vertical).margin_top(16).margin_bottom(32).margin_start(16).margin_end(16).spacing(12).build();
        // Names and one button: no wider than it reads.
        let clamp = adw::Clamp::builder().unit(adw::LengthUnit::Px).maximum_size(960).tightening_threshold(960).child(&list).build();
        let scroller = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).child(&clamp).build();
        super::rubber::band(&scroller);
        let root = adw::ToolbarView::new();
        root.add_top_bar(&header);
        root.set_content(Some(&scroller));
        DeletedPage { root, back, list, asked: Cell::new(0) }
    }

    fn say(&self, words: &str) {
        clear(&self.list);
        self.list.append(&label(words, &["dim"]));
    }

    fn draw(&self, app: &Rc<App>, chats: &[Gone]) {
        if chats.is_empty() {
            return self.say(NONE_GONE);
        }
        clear(&self.list);
        self.list.append(&label(KEPT_ANY, &["dim"]));
        let group = super::group::plain();
        self.list.append(&group);
        let (now, offset) = clock();
        for gone in chats {
            group.append(&self.row(app, gone, now, offset));
        }
    }

    fn row(&self, app: &Rc<App>, gone: &Gone, now: i64, offset: i64) -> gtk::Box {
        let title = gone.chat.display_title();
        let words = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(2).hexpand(true).valign(gtk::Align::Center).build();
        words.append(&gtk::Label::builder().label(&title).xalign(0.0).ellipsize(pango::EllipsizeMode::End).build());
        words.append(&label(&when_deleted(gone.at, now, offset), &["small", "muted"]));
        let trouble = label("", &["small", "error-text"]);
        trouble.set_visible(false);
        words.append(&trouble);
        let restore = gtk::Button::builder().label("Restore").valign(gtk::Align::Center).css_classes(["chip"]).build();
        restore.update_property(&[gtk::accessible::Property::Label(&format!("Restore {title}"))]);
        let line = gtk::Box::builder().spacing(12).css_classes(["setting"]).build();
        line.append(&words);
        line.append(&restore);
        let (weak, id, row) = (Rc::downgrade(app), gone.chat.id.clone(), line.downgrade());
        restore.connect_clicked(move |b| {
            let Some(app) = weak.upgrade() else { return };
            b.set_sensitive(false);
            trouble.set_visible(false);
            let (b, trouble, row, id) = (b.clone(), trouble.clone(), row.clone(), id.clone());
            app.bring_back(id, move |app, done| match (done, row.upgrade()) {
                (Ok(()), Some(row)) => app.settings.deleted.leave(&row),
                (Err(why), _) => {
                    b.set_sensitive(true);
                    trouble.set_label(&why);
                    trouble.set_visible(true);
                }
                _ => {}
            });
        });
        line
    }

    /// A row that was restored goes, and the keyboard goes to the next one.
    fn leave(&self, row: &gtk::Box) {
        let Some(group) = row.parent().and_downcast::<gtk::Box>() else { return };
        let near = row.next_sibling().or_else(|| row.prev_sibling());
        group.remove(row);
        match near {
            Some(next) => _ = next.last_child().is_some_and(|b| b.grab_focus()),
            None => {
                self.say(NONE_GONE);
                self.back.grab_focus();
            }
        }
    }
}

impl App {
    /// Opens "Deleted chats" and reads them.
    pub fn open_deleted(self: &Rc<Self>) {
        let page = &self.settings.deleted;
        self.settings.show_page("deleted");
        page.back.grab_focus();
        page.say("Loading");
        self.read_deleted();
    }

    /// Reads them again: also when a chat is deleted while the page is open.
    pub(super) fn read_deleted(self: &Rc<Self>) {
        let page = &self.settings.deleted;
        let Some((api, profile)) = self.session.borrow().as_ref().map(|s| (s.api.clone(), s.profile.clone())) else { return };
        let (asked, generation) = (page.asked.get() + 1, self.generation());
        page.asked.set(asked);
        let app = self.clone();
        glib::spawn_future_local(async move {
            let read = rt::net(async move { api.deleted_chats(&profile).await }).await;
            let page = &app.settings.deleted;
            if app.generation() != generation || page.asked.get() != asked {
                return;
            }
            match read {
                Ok(chats) => page.draw(&app, &chats),
                Err(e) => {
                    clear(&page.list);
                    let box_ = part();
                    box_.append(&label(&e.plain(), &["error-text"]));
                    let again = pill("Try again", false);
                    again.set_halign(gtk::Align::Start);
                    let weak = Rc::downgrade(&app);
                    again.connect_clicked(move |_| weak.upgrade().iter().for_each(|app| app.open_deleted()));
                    box_.append(&again);
                    page.list.append(&box_);
                }
            }
        });
    }

    fn bring_back(self: &Rc<Self>, id: String, then: impl FnOnce(&Rc<App>, Result<(), String>) + 'static) {
        let Some(api) = self.session.borrow().as_ref().map(|s| s.api.clone()) else { return };
        let (app, generation) = (self.clone(), self.generation());
        glib::spawn_future_local(async move {
            let chat = id.clone();
            let done = rt::net(async move { api.restore_chat(&chat).await }).await;
            if app.generation() != generation {
                return;
            }
            if done.is_ok() {
                // An Undo that still stands has nothing left to do, and the lists show it again.
                if let Some(s) = app.session.borrow_mut().as_mut() {
                    s.deleted.take_if(|d| d.chat.id == id);
                    s.left.back(&id);
                }
                app.chat_gone.root.set_visible(false);
                app.request_refresh(generation);
            }
            then(&app, done.map_err(|e| e.plain()));
        });
    }
}
