//! Reminders that came: read after every connection, said once with a sound, taken back once seen.

use std::rc::Rc;

use gtk::prelude::*;
use gtk::{gdk, glib};
use hearth_core::notify;
use hearth_core::questions::Noted;
use hearth_core::reminders::{self, Reminders};

use super::inbox::offset_at;
use super::App;
use crate::rt;

/// Reads of the lists, one after the other.
#[derive(Default)]
pub struct Due {
    again: bool,
    running: bool,
}

impl App {
    fn with_reminders<T>(&self, f: impl FnOnce(&mut Reminders) -> T) -> Option<T> {
        self.session.borrow_mut().as_mut().filter(|s| s.features.reminders).map(|s| f(&mut s.reminders))
    }

    /// The reminders told of already; nothing is kept for a pretend server.
    pub(super) fn open_reminded(dev: bool) -> Noted {
        Noted::open((!dev).then(|| glib::user_cache_dir().join("hearth").join("reminders-said")))
    }

    /// `chats.changed`: maybe a reminder came, or was seen somewhere.
    pub(super) fn reminders_news(self: &Rc<Self>, frame: &serde_json::Value) {
        if self.with_reminders(|r| r.changed(frame)) == Some(true) {
            self.reminders_said();
        }
    }

    /// Reads what came while there was no connection, in every profile.
    pub(super) fn read_reminders(self: &Rc<Self>) {
        if !self.features().reminders {
            return;
        }
        {
            let mut due = self.reminders_due.borrow_mut();
            due.again = true;
            if std::mem::replace(&mut due.running, true) {
                return;
            }
        }
        let app = self.clone();
        glib::spawn_future_local(async move {
            while std::mem::take(&mut app.reminders_due.borrow_mut().again) {
                let generation = app.generation();
                let Some((api, profiles)) = app.session.borrow().as_ref().map(|s| (s.api.clone(), s.profiles.iter().map(|p| p.id.clone()).collect::<Vec<_>>())) else { break };
                app.with_reminders(Reminders::reading);
                let got = rt::net(async move { api.inbox_chats(&profiles).await }).await;
                if app.generation() != generation {
                    continue;
                }
                if let Ok(chats) = got {
                    app.with_reminders(|r| r.read(&chats));
                    app.reminders_said();
                }
            }
            app.reminders_due.borrow_mut().running = false;
        });
    }

    fn reminders_said(self: &Rc<Self>) {
        let Some((down, up)) = self.with_reminders(|r| r.say(&mut self.reminders_noted.borrow_mut())) else { return };
        for chat in down {
            self.take_down(&format!("reminder:{chat}"));
        }
        let mut heard = false;
        for w in up {
            // On the screen already, or a test's.
            if self.looking_at(&w.chat.session_id) || notify::is_test(&w.chat.title) || !super::current_settings().wants(crate::settings::About::Automation) {
                continue;
            }
            let note = notify::reminder_note(&w, super::shell::clock().0, &offset_at);
            self.show_plain(note.clone(), gtk::gio::Notification::new(&note.title));
            heard = true;
        }
        if heard {
            self.chime();
        }
    }

    /// The sound of a reminder. The desktop's notifications cannot carry one, so the app plays it
    /// itself; where nothing can play a file, the desktop's own bell.
    fn chime(&self) {
        self.chimes.set(self.chimes.get() + 1);
        if self.quiet_notes {
            return;
        }
        let bell = || {
            if let Some(d) = gdk::Display::default() {
                d.beep();
            }
        };
        let file = glib::user_cache_dir().join("hearth").join("reminder.wav");
        let written = file.parent().map_or(Ok(()), std::fs::create_dir_all).and_then(|()| std::fs::write(&file, reminders::chime()));
        if written.is_err() {
            return bell();
        }
        let media = gtk::MediaFile::for_filename(&file);
        media.connect_error_notify(move |m| {
            if m.error().is_some() {
                bell();
            }
        });
        media.play();
        // Kept until the next one: a file that nobody holds stops playing.
        self.chime.replace(Some(media));
    }
}
