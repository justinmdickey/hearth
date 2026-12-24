//! Desktop notifications for questions in chats that are not being looked at. What a note
//! says and offers is decided in `hearth_core::notify`; this file hands it to the desktop and
//! acts on the presses.

use std::rc::Rc;

use adw::prelude::*;
use gtk::{gio, glib};
use hearth_core::api::ChatSummary;
use hearth_core::notify::{self, Note};

use super::{App, View};
use crate::rt;
use crate::settings::About;

const OPEN: &str = "note-open";
const DENY: &str = "note-deny";
const ALLOW: &str = "note-allow";
pub(super) const ANSWER: &str = "note-answer";

/// Registers what the buttons of a notification do. Once, when the window is made.
pub fn wire(app: &Rc<App>, application: &adw::Application) {
    for name in [OPEN, DENY, ALLOW, ANSWER] {
        let action = gio::SimpleAction::new(name, Some(glib::VariantTy::STRING));
        let weak = Rc::downgrade(app);
        action.connect_activate(move |_, target| {
            let (Some(app), Some(target)) = (weak.upgrade(), target.and_then(|t| t.str().map(str::to_owned))) else { return };
            app.note_pressed(name, &target);
        });
        application.add_action(&action);
    }
}

impl App {
    /// The chat of `session` is the one on screen, in a window that is in front.
    pub(super) fn looking_at(&self, session: &str) -> bool {
        let shown = self.session.borrow().as_ref().is_some_and(|s| s.view == View::Chat && s.open_session.as_deref() == Some(session));
        shown && !self.settings_open() && self.pretend_active.get().unwrap_or_else(|| self.window.is_active())
    }

    /// `session` asks something: say so, unless its chat is being looked at. `request` is the
    /// question just told of, when that is known.
    pub(super) fn note_question(self: &Rc<Self>, session: &str, request: Option<String>) {
        if self.looking_at(session) || !super::current_settings().wants(About::Approval) {
            return;
        }
        let Some((api, hub, profile, profiles, known, project)) = self.session.borrow().as_ref().map(|s| {
            let known = s.chats.iter().find(|c| c.session_id == session || c.id == session).cloned();
            let project = known.as_ref().and_then(|c| c.project_id.as_deref()).and_then(|id| s.projects.by_id(id)).map(|p| p.name.clone());
            (s.api.clone(), s.hub.clone(), s.profile.clone(), s.profiles.iter().map(|p| p.id.clone()).collect::<Vec<_>>(), known, project)
        }) else {
            return;
        };
        let (app, generation, session) = (self.clone(), self.generation.get(), session.to_owned());
        glib::spawn_future_local(async move {
            let asked_for = session.clone();
            let found = rt::net(async move {
                // A chat of another profile is not in the list on screen: its own list says where it is.
                let mut chat: Option<ChatSummary> = known;
                if chat.is_none() {
                    for other in profiles.iter().filter(|p| **p != profile) {
                        let list = api.chats(other).await.unwrap_or_default();
                        chat = list.into_iter().find(|c| c.session_id == asked_for || c.id == asked_for);
                        if chat.is_some() {
                            break;
                        }
                    }
                }
                let chat = chat?;
                let asked = hub.pending_with(&asked_for, request.as_deref()).await.ok()?;
                Some((chat, asked))
            })
            .await;
            let Some((chat, asked)) = found else { return };
            if app.generation.get() != generation {
                return;
            }
            let notes: Vec<Note> = asked.iter().map(|a| notify::approval_note(&chat.profile, &chat, &session, project.as_deref(), a)).collect();
            let looking = app.looking_at(&session);
            let fresh = match app.session.borrow_mut().as_mut() {
                Some(s) => s.said.fresh(looking, notes),
                None => return,
            };
            for (note, a) in fresh.into_iter().filter_map(|n| asked.iter().find(|a| a.id == n.approval).map(|a| (n, a))) {
                app.show_note(note, notify::may_deny(a));
            }
        });
    }

    /// A run of `session` ended. Said by the phone's rule: only for the chat last opened here
    /// or an automation's chat, never a test chat, not while it is being looked at, and not
    /// inside its profile's quiet hours.
    pub(super) fn note_finished(self: &Rc<Self>, session: &str) {
        if self.looking_at(session) {
            return;
        }
        let Some((api, hub, profile, profiles, known, current)) = self.session.borrow().as_ref().map(|s| {
            let known = s.chats.iter().chain(s.page_chats.iter()).find(|c| c.session_id == session || c.id == session).cloned();
            (s.api.clone(), s.hub.clone(), s.profile.clone(), s.profiles.clone(), known, s.open_id.clone())
        }) else {
            return;
        };
        let (app, generation, session) = (self.clone(), self.generation.get(), session.to_owned());
        glib::spawn_future_local(async move {
            let asked_for = session.clone();
            let ids: Vec<String> = profiles.iter().map(|p| p.id.clone()).collect();
            // The row as the server has it now: its preview is the start of the new answer.
            let chat = rt::net(async move {
                let home = known.map(|c| c.profile).filter(|p| !p.is_empty()).unwrap_or(profile);
                let mut order = vec![home.clone()];
                order.extend(ids.into_iter().filter(|p| *p != home));
                for p in order {
                    let found = api.chats(&p).await.unwrap_or_default().into_iter().find(|c| c.session_id == asked_for || c.id == asked_for);
                    if found.is_some() {
                        return found;
                    }
                }
                None
            })
            .await;
            if app.generation.get() != generation || app.looking_at(&session) || !notify::may_say_done(chat.as_ref(), current.as_deref()) {
                return;
            }
            let Some(chat) = chat else { return };
            if !super::current_settings().wants(if chat.kind == "auto" { About::Automation } else { About::Reply }) {
                return;
            }
            let now = glib::DateTime::now_local().map(|t| (t.hour() * 60 + t.minute()) as u32).unwrap_or(12 * 60);
            if profiles.iter().find(|p| p.id == chat.profile).is_some_and(|p| p.notes.silent_at(app.pretend_minute.get().unwrap_or(now))) {
                return;
            }
            let project = app.session.borrow().as_ref().and_then(|s| chat.project_id.as_deref().and_then(|id| s.projects.by_id(id)).cloned());
            let answer = hub.last_answer(&session).unwrap_or_else(|| chat.preview.clone());
            let note = notify::done_note(&chat, &session, project.as_ref(), &answer);
            // A newer "finished" of the same chat takes the place of the older one.
            app.take_down(&note.key);
            app.show_done(note);
        });
    }

    fn show_done(&self, note: Note) {
        let n = gio::Notification::new(&note.title);
        self.show_plain(note, n);
    }

    /// Hands `n` to the desktop with the words of `note`; a press on it opens the chat.
    pub(super) fn show_plain(&self, note: Note, n: gio::Notification) {
        n.set_body(Some(&note.for_desktop()));
        let target = notify::target(&note).to_variant();
        n.set_default_action_and_target_value(&format!("app.{OPEN}"), Some(&target));
        if note.open {
            n.add_button_with_target_value("Open", &format!("app.{OPEN}"), Some(&target));
        }
        if !self.quiet_notes {
            if let Some(application) = self.window.application() {
                application.send_notification(Some(&note.key), &n);
            }
        }
        self.notes.borrow_mut().retain(|(old, _)| old.key != note.key);
        self.notes.borrow_mut().push((note, false));
    }

    /// Takes every "finished" notice down (dev walk: the steps before left theirs up).
    pub fn clear_done_notes(&self) {
        let keys: Vec<String> = self.notes.borrow().iter().filter(|(n, _)| n.key.starts_with("done:")).map(|(n, _)| n.key.clone()).collect();
        for key in keys {
            self.take_down(&key);
        }
    }

    /// The chat of `session` is opened or runs again: its "finished" notice comes down.
    pub(super) fn done_seen(&self, session: &str) {
        self.take_down(&format!("done:{session}"));
    }

    fn show_note(&self, note: Note, deny: bool) {
        let n = gio::Notification::new(&note.title);
        n.set_body(Some(&note.for_desktop()));
        n.set_priority(gio::NotificationPriority::Urgent);
        let target = notify::target(&note).to_variant();
        n.set_default_action_and_target_value(&format!("app.{OPEN}"), Some(&target));
        n.add_button_with_target_value("Open", &format!("app.{OPEN}"), Some(&target));
        if deny {
            n.add_button_with_target_value("Deny", &format!("app.{DENY}"), Some(&target));
        }
        if note.allow {
            n.add_button_with_target_value("Allow", &format!("app.{ALLOW}"), Some(&target));
        }
        // The walk has no desktop to show it on, and must not reach a real one.
        if !self.quiet_notes {
            if let Some(application) = self.window.application() {
                application.send_notification(Some(&note.key), &n);
            }
        }
        self.notes.borrow_mut().push((note, deny));
    }

    /// `session` asks nothing any more: its notifications come down.
    pub(super) fn notes_settled(&self, session: &str) {
        let gone = self.session.borrow_mut().as_mut().map(|s| s.said.settled(session)).unwrap_or_default();
        for key in gone {
            self.take_down(&key);
        }
    }

    /// What `session` still asks, as the server lists it: the notifications of the other
    /// questions (answered elsewhere) come down, one that is new is said.
    pub(super) fn notes_of(self: &Rc<Self>, session: &str, asked: &[String]) {
        let gone: Vec<String> = self.notes.borrow().iter().filter(|(n, _)| n.session == session && n.key.starts_with("approval:") && !asked.contains(&n.approval)).map(|(n, _)| n.key.clone()).collect();
        for key in gone {
            self.take_down(&key);
        }
        if let Some(newest) = asked.last() {
            self.note_question(session, Some(newest.clone()));
        }
    }

    pub(super) fn take_down(&self, key: &str) {
        let before = self.notes.borrow().len();
        self.notes.borrow_mut().retain(|(n, _)| n.key != key);
        if self.notes.borrow().len() != before && !self.quiet_notes {
            if let Some(application) = self.window.application() {
                application.withdraw_notification(key);
            }
        }
    }

    /// A press on a notification or one of its buttons.
    pub fn note_pressed(self: &Rc<Self>, action: &str, target: &str) {
        let Some((profile, chat, session, approval, key)) = notify::read_target(target) else { return };
        // Only a notification that is up counts, and Allow only if that one offered it.
        let live = self.notes.borrow().iter().find(|(n, _)| n.key == key).cloned();
        match action {
            OPEN => {
                if key.starts_with("done:") || key.starts_with("reminder:") || key.starts_with("question-settled:") {
                    self.take_down(&key);
                }
                self.window.present();
                self.close_settings();
                self.go_to_chat(&profile, &chat, &session);
            }
            DENY | ALLOW => {
                let yes = action == ALLOW;
                let Some((note, deny)) = live else { return };
                if (yes && !note.allow) || (!yes && !deny) || note.session != session || note.approval != approval {
                    return;
                }
                let Some(hub) = self.session.borrow().as_ref().map(|s| s.hub.clone()) else { return };
                self.take_down(&key);
                let (app, generation) = (self.clone(), self.generation.get());
                glib::spawn_future_local(async move {
                    let (s, a) = (session.clone(), approval.clone());
                    let sent = rt::net(async move { hub.answer(&s, &a, yes).await }).await;
                    // Not answered (offline, or answered elsewhere): the chat shows how it stands.
                    if sent.is_err() && app.generation.get() == generation {
                        app.window.present();
                        app.go_to_chat(&profile, &chat, &session);
                    }
                });
            }
            ANSWER => {
                let (Some((note, _)), Some(label)) = (live, notify::read_answer(target)) else { return };
                if note.answers.contains(&label) {
                    self.take_down(&key);
                    self.answer_question(&approval, &label, Some(note));
                }
            }
            _ => {}
        }
    }

    /// Opens `chat`, switching to its profile first when it lives in another. It opens at once,
    /// by its id and session: its profile's list may still be on its way, or not have it.
    pub fn go_to_chat(self: &Rc<Self>, profile: &str, chat: &str, session: &str) {
        let here = self.session.borrow().as_ref().map(|s| s.profile.clone());
        let Some(here) = here else { return };
        if here != profile {
            self.switch_profile(profile);
        }
        self.open_chat_in(chat, Some(session).filter(|s| !s.is_empty()), true);
    }

    /// The notifications that are up (dev walk).
    pub fn notes_up(&self) -> Vec<(Note, bool)> {
        self.notes.borrow().clone()
    }
}
