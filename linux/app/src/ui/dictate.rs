//! Dictation into the message box. While it listens the words stand in the box where the cursor
//! was; the box can't be typed in until they are all there. It never sends by itself. A recording
//! whose text did not come waits in a line above the box.

use std::cell::{Cell, OnceCell, RefCell};
use std::collections::HashSet;
use std::rc::{Rc, Weak};
use std::sync::Arc;
use std::time::Duration;

use adw::prelude::*;
use gtk::glib;
use hearth_core::dictation::{self as rules, Dictation, Heard, Mic, Setup, Waits, LISTENING, NOT_HEARD, WORKING};
use hearth_core::recordings::Recordings;
use hearth_core::speech::Choice;

use super::ask::{ask, Ask};
use super::chat_pane::ChatPane;
use super::{icons, App};
use crate::{mic, rt};

struct Going {
    d: Dictation,
    chat: String,
    /// What stands before and after the words.
    before: String,
    after: String,
    stopping: Cell<bool>,
    /// Send was pressed: it goes once every word is there.
    send: Cell<bool>,
    /// A click in the box chose where the cursor goes.
    clicked: Cell<bool>,
    /// The words that are in the box already, once it was left.
    left: RefCell<String>,
}

pub struct Dictate {
    /// The microphone beside Send.
    pub button: gtk::Button,
    /// What goes on, under the text, when it is more than listening.
    pub said: gtk::Label,
    pub level: gtk::ProgressBar,
    /// The recordings that wait.
    pub row: gtk::Box,
    line: gtk::Label,
    pub again: gtk::Button,
    pub delete: gtk::Button,
    going: RefCell<Option<Rc<Going>>>,
    /// The chats whose recordings are on their way once more.
    trying: RefCell<HashSet<String>>,
    recordings: OnceCell<Recordings>,
    mic: OnceCell<Arc<dyn Mic>>,
    app: RefCell<Weak<App>>,
}

fn quiet(label: &str) -> gtk::Button {
    gtk::Button::builder().label(label).valign(gtk::Align::Center).css_classes(["quiet"]).build()
}

/// The text after a cursor at `at` characters, and the text before it.
fn split(text: &str, at: usize) -> (String, String) {
    let i = text.char_indices().nth(at).map_or(text.len(), |(i, _)| i);
    (text[..i].to_owned(), text[i..].to_owned())
}

impl Dictate {
    pub fn new() -> Dictate {
        let button = gtk::Button::builder().child(&icons::image("mic")).valign(gtk::Align::Center).visible(false).css_classes(["tool", "round"]).build();
        let said = gtk::Label::builder().xalign(0.0).wrap(true).margin_start(8).visible(false).css_classes(["small", "dim"]).build();
        let level = gtk::ProgressBar::builder().visible(false).margin_start(8).margin_end(8).css_classes(["mic-level"]).accessible_role(gtk::AccessibleRole::Presentation).build();
        let row = gtk::Box::builder().spacing(8).visible(false).css_classes(["status-row"]).build();
        let line = gtk::Label::builder().xalign(0.0).hexpand(true).wrap(true).css_classes(["status"]).build();
        let (again, delete) = (quiet("Try again"), quiet("Delete…"));
        row.append(&line);
        row.append(&again);
        row.append(&delete);
        Dictate { button, said, level, row, line, again, delete, going: RefCell::default(), trying: RefCell::default(), recordings: OnceCell::new(), mic: OnceCell::new(), app: RefCell::default() }
    }

    pub fn is_going(&self) -> bool {
        self.going.borrow().is_some()
    }

    pub fn recordings(&self) -> Option<&Recordings> {
        self.recordings.get()
    }

    /// The line of the recordings that wait, as shown (dev walk).
    pub fn waits(&self) -> Option<String> {
        self.row.is_visible().then(|| self.line.label().to_string())
    }

    /// Once, when the window is made.
    pub fn wire(&self, app: &Rc<App>) {
        let pane = &app.shell.pane;
        self.app.replace(Rc::downgrade(app));
        let real = app.dev.is_none();
        let kept = if real { Recordings::default_location() } else { None };
        // A pretend server never touches the person's recordings, nor their microphone.
        let kept = kept.unwrap_or_else(|| Recordings::at(std::env::temp_dir().join(format!("hearth-recordings-{}", std::process::id()))));
        let mut waiting = kept.waiting();
        let _ = self.recordings.set(kept);
        let _ = self.mic.set(if real { Arc::new(mic::Computer) } else { Arc::new(mic::Tone) });

        let weak = Rc::downgrade(pane);
        self.button.connect_clicked(move |_| weak.upgrade().iter().for_each(|p| p.dictate.toggle(p)));
        let weak = Rc::downgrade(pane);
        self.again.connect_clicked(move |_| weak.upgrade().iter().for_each(|p| p.dictate.try_again(p)));
        let weak = Rc::downgrade(pane);
        self.delete.connect_clicked(move |b| {
            let Some(p) = weak.upgrade() else { return };
            let chat = p.chat_id();
            let Some(waits) = p.dictate.recordings().and_then(|r| r.waiting_in(&chat)) else { return };
            let weak = weak.clone();
            ask(b, Ask::recording(waits.count), move || {
                if let Some(p) = weak.upgrade() {
                    p.dictate.recordings().iter().for_each(|r| r.drop_all(&chat));
                    p.focus();
                }
            });
        });
        // A click in the box: the words end there and the cursor is where one clicked.
        let click = gtk::GestureClick::new();
        click.set_propagation_phase(gtk::PropagationPhase::Capture);
        let weak = Rc::downgrade(pane);
        click.connect_pressed(move |_, _, _, _| {
            if let Some(p) = weak.upgrade() {
                p.dictate.going.borrow().iter().for_each(|g| g.clicked.set(true));
                p.dictate.stop();
            }
        });
        pane.input.add_controller(click);
        // Another view is shown: nobody sees that it listens.
        let weak = Rc::downgrade(pane);
        pane.input.connect_unmap(move |_| weak.upgrade().iter().for_each(|p| p.dictate.leave(p)));
        let weak = Rc::downgrade(pane);
        glib::spawn_future_local(async move {
            while waiting.changed().await.is_ok() {
                let Some(p) = weak.upgrade() else { break };
                p.dictate.draw_waiting(&p);
            }
        });
    }

    /// The server can or can't; or another chat is shown.
    pub fn know(&self, pane: &ChatPane) {
        let on = self.app.borrow().upgrade().is_some_and(|a| a.features().voice_models);
        self.button.set_visible(on);
        self.draw_button();
        self.draw_waiting(pane);
    }

    fn draw_button(&self) {
        let going = self.going.borrow();
        let name = if going.is_some() { "Stop dictation" } else { "Dictate" };
        self.button.set_tooltip_text(Some(&format!("{name} (Ctrl+D)")));
        self.button.update_property(&[gtk::accessible::Property::Label(name)]);
        self.button.set_sensitive(!going.as_ref().is_some_and(|g| g.stopping.get()));
        if going.is_some() {
            self.button.add_css_class("listening");
        } else {
            self.button.remove_css_class("listening");
        }
    }

    fn draw_waiting(&self, pane: &ChatPane) {
        let chat = pane.chat_id();
        let trying = self.trying.borrow().contains(&chat);
        let waits = self.recordings().and_then(|r| r.waiting_in(&chat)).filter(|_| !trying);
        self.row.set_visible(!chat.is_empty() && (trying || waits.is_some()));
        self.line.set_label(&waits.as_ref().map_or_else(|| WORKING.to_owned(), |w| w.line()));
        self.again.set_visible(waits.is_some());
        self.delete.set_visible(waits.is_some());
    }

    /// The microphone, and Ctrl+D.
    pub fn toggle(&self, pane: &Rc<ChatPane>) {
        if self.is_going() {
            return self.stop();
        }
        let Some(app) = self.app.borrow().upgrade().filter(|_| self.button.is_visible() && pane.input.is_mapped()) else { return };
        let (Some(recordings), Some(mic)) = (self.recordings.get(), self.mic.get()) else { return };
        let Some((api, profile, online)) = app.session.borrow().as_ref().map(|s| (s.api.clone(), s.profile.clone(), s.link.state().borrow().is_online())) else { return };
        if !online {
            return pane.show_notice("Dictation needs the server");
        }
        // It would hear itself.
        super::aloud::get().stop();
        let b = pane.input.buffer();
        // What is selected makes place for the words, as it does for typed ones.
        b.delete_selection(true, true);
        let (before, after) = split(&pane.text(), b.cursor_position().max(0) as usize);
        let chat = pane.chat_id();
        let choice = app.speech_choice(&profile);
        let d = Dictation::start(&rt::handle(), Setup { api, profile: profile.clone(), choice, chat: chat.clone(), recordings: recordings.clone(), mic: mic.clone(), waits: Waits::default() });
        let mut heard = d.heard.clone();
        let going = Rc::new(Going { d, chat, before, after, stopping: Cell::new(false), send: Cell::new(false), clicked: Cell::new(false), left: RefCell::default() });
        self.going.replace(Some(going.clone()));
        pane.input.set_editable(false);
        pane.input.grab_focus();
        b.set_enable_undo(false);
        self.level.set_visible(true);
        self.draw_button();
        pane.update_send();
        let weak = Rc::downgrade(pane);
        glib::spawn_future_local(async move {
            let mut gone = false;
            loop {
                let h = heard.borrow_and_update().clone();
                let Some(pane) = weak.upgrade() else { return };
                let mine = pane.dictate.going.borrow().as_ref().is_some_and(|g| Rc::ptr_eq(g, &going));
                if h.gone && !gone {
                    gone = true;
                    app.speech_gone(&profile);
                }
                if h.done {
                    if h.stale {
                        app.check_speech(&profile);
                    }
                    if mine {
                        pane.dictate.finish(&pane, &going, &h);
                    } else {
                        let had = going.left.borrow().clone();
                        pane.dictate.late(&pane, going.chat.clone(), had, h.spoken()).await;
                    }
                    return;
                }
                if mine {
                    pane.dictate.draw(&pane, &going, &h);
                }
                if heard.changed().await.is_err() {
                    return;
                }
            }
        });
    }

    /// The words so far, the last ones gray.
    fn draw(&self, pane: &ChatPane, going: &Going, h: &Heard) {
        let shown = rules::shown(&going.before, h, &going.after);
        let b = pane.input.buffer();
        if pane.text() != shown.text {
            b.set_text(&shown.text);
        }
        let table = b.tag_table();
        let tag = table.lookup("unsettled").unwrap_or_else(|| {
            let t = gtk::TextTag::builder().name("unsettled").build();
            table.add(&t);
            t
        });
        let mut dim = pane.input.color();
        dim.set_alpha(0.55);
        tag.set_foreground_rgba(Some(&dim));
        let at = |n: usize| b.iter_at_offset(n as i32);
        b.remove_all_tags(&b.start_iter(), &b.end_iter());
        b.apply_tag(&tag, &at(shown.settled), &at(shown.spoken));
        if !going.clicked.get() {
            b.place_cursor(&at(shown.spoken));
            pane.input.scroll_mark_onscreen(&b.get_insert());
        }
        let status = h.status(going.stopping.get());
        self.said.set_label(status);
        self.said.set_visible(status != LISTENING);
        // A voice is far from the loudest there is.
        self.level.set_fraction(f64::from((h.level * 6.0).min(1.0)));
    }

    /// The box is the person's again, with `spoken` in it as one step to undo.
    fn give_back(&self, pane: &ChatPane, going: &Going, spoken: &str) {
        self.going.replace(None);
        let b = pane.input.buffer();
        let cursor = b.cursor_position();
        let h = Heard { settled: spoken.to_owned(), ..Heard::default() };
        let shown = rules::shown(&going.before, &h, &going.after);
        b.set_text(&format!("{}{}", going.before, going.after));
        b.set_enable_undo(true);
        let start = going.before.chars().count();
        let words: String = shown.text.chars().skip(start).take(shown.text.chars().count() - start - going.after.chars().count()).collect();
        if !words.is_empty() {
            b.begin_user_action();
            b.insert(&mut b.iter_at_offset(start as i32), &words);
            b.end_user_action();
        }
        b.place_cursor(&b.iter_at_offset(if going.clicked.get() { cursor } else { shown.spoken as i32 }));
        pane.input.set_editable(true);
        self.said.set_visible(false);
        self.level.set_visible(false);
        self.level.set_fraction(0.0);
        self.draw_button();
        pane.update_send();
    }

    fn finish(&self, pane: &Rc<ChatPane>, going: &Going, h: &Heard) {
        self.give_back(pane, going, &h.spoken());
        let waits = self.recordings().is_some_and(|r| r.waiting_in(&going.chat).is_some());
        let nothing = h.spoken().is_empty().then(|| NOT_HEARD.to_owned());
        if let Some(line) = h.error.clone().filter(|_| !waits).or_else(|| h.note.clone()).or(nothing.filter(|_| h.error.is_none())) {
            pane.show_notice(&line);
        } else if going.send.get() && h.error.is_none() {
            pane.send();
        }
    }

    /// No more is heard; the last words are on their way.
    pub fn stop(&self) {
        if let Some(g) = self.going.borrow().as_ref() {
            g.stopping.set(true);
            g.d.stop();
            self.said.set_label(WORKING);
            self.said.set_visible(true);
        }
        self.draw_button();
    }

    /// Send while it listens: every word first. False when it does not listen.
    pub fn send_after(&self) -> bool {
        let going = self.going.borrow().clone();
        if let Some(g) = &going {
            g.send.set(true);
            self.stop();
        }
        going.is_some()
    }

    /// Esc: it stops. Once more: the box is free, and the last words follow when they come.
    pub fn escape(&self, pane: &ChatPane) -> bool {
        let stopping = self.going.borrow().as_ref().map(|g| g.stopping.get());
        match stopping {
            None => return false,
            Some(false) => self.stop(),
            Some(true) => self.leave(pane),
        }
        true
    }

    /// The box goes to another chat, or out of sight: the words so far stay in it, and the last
    /// ones go where it went.
    pub fn leave(&self, pane: &ChatPane) {
        let Some(going) = self.going.borrow().clone() else { return };
        going.d.stop();
        let spoken = going.d.heard.borrow().spoken();
        self.give_back(pane, &going, &spoken);
        going.left.replace(spoken);
    }

    async fn late(&self, pane: &Rc<ChatPane>, chat: String, had: String, now: String) {
        self.change_box(pane, chat, move |text| rules::settle(text, &had, &now)).await;
    }

    /// Changes what is in the box of `chat`, wherever that is now.
    async fn change_box(&self, pane: &Rc<ChatPane>, chat: String, change: impl Fn(&str) -> String) {
        // Not under the hands of a dictation in the same box.
        while self.going.borrow().as_ref().is_some_and(|g| g.chat == chat) {
            glib::timeout_future(Duration::from_millis(200)).await;
        }
        pane.change_draft(&chat, change);
    }

    /// The recordings that wait here, once more, oldest first. After one that fails the others
    /// are not tried: they would wait as long for the same answer.
    fn try_again(&self, pane: &Rc<ChatPane>) {
        let (Some(app), Some(recordings)) = (self.app.borrow().upgrade(), self.recordings.get()) else { return };
        let Some((api, profile)) = app.session.borrow().as_ref().map(|s| (s.api.clone(), s.profile.clone())) else { return };
        let chat = pane.chat_id();
        if !self.trying.borrow_mut().insert(chat.clone()) {
            return;
        }
        let clips = recordings.take(&chat);
        let choice = app.speech_choice(&profile);
        self.draw_waiting(pane);
        pane.focus();
        let weak = Rc::downgrade(pane);
        glib::spawn_future_local(async move {
            let mut why: Option<String> = None;
            for clip in clips {
                if let Some(why) = &why {
                    clip.failed(why);
                    continue;
                }
                let (api, profile2, choice) = (api.clone(), profile.clone(), choice.clone());
                let (clip, got) = rt::net(async move {
                    let got = rules::again(&api, &profile2, &choice, &clip).await;
                    Some((clip, got))
                })
                .await
                .map_or((None, None), |(c, g)| (Some(c), Some(g)));
                let (Some(clip), Some(got), Some(pane)) = (clip, got, weak.upgrade()) else { break };
                match got {
                    Ok(text) => {
                        // Its box may have gone to another chat meanwhile.
                        pane.dictate.change_box(&pane, clip.chat(), |now| rules::join(now, &text)).await;
                        clip.sent();
                        if text.is_empty() {
                            pane.show_notice(NOT_HEARD);
                        }
                    }
                    Err(e) => {
                        if e.stale {
                            app.check_speech(&profile);
                        }
                        clip.failed(&e.line);
                        why = Some(e.line);
                    }
                }
            }
            if let Some(pane) = weak.upgrade() {
                pane.dictate.trying.borrow_mut().remove(&chat);
                pane.dictate.draw_waiting(&pane);
            }
        });
    }
}

impl App {
    /// What `profile` dictates with.
    pub(super) fn speech_choice(&self, profile: &str) -> Choice {
        super::current_settings().speech.get(profile).map(Choice::from_json).unwrap_or_default().effective(self.features().voice_recordings)
    }

    pub(super) fn set_speech(&self, profile: &str, choice: &Choice) {
        self.change_settings(|s| {
            if *choice == Choice::Default {
                s.speech.remove(profile);
            } else {
                s.speech.insert(profile.to_owned(), choice.to_json());
            }
        });
    }

    /// The model of `profile` does not exist any more: that is said once.
    fn speech_gone(&self, profile: &str) {
        let was = self.speech_choice(profile);
        if was != Choice::Default {
            self.set_speech(profile, &Choice::Default);
            self.shell.pane.show_notice(&was.gone_line());
        }
    }

    /// The server's list, held against what `profile` dictates with.
    pub(super) fn check_speech(self: &Rc<Self>, profile: &str) {
        let Some(api) = self.session.borrow().as_ref().map(|s| s.api.clone()) else { return };
        let (app, profile) = (self.clone(), profile.to_owned());
        glib::spawn_future_local(async move {
            let asked = profile.clone();
            if let Some(l) = rt::net(async move { api.speech_models(&asked, true).await.ok() }).await {
                app.compare_speech(&profile, &l);
            }
        });
    }

    pub(super) fn compare_speech(&self, profile: &str, l: &hearth_core::speech::Models) {
        let now = self.speech_choice(profile);
        if let Some(moved) = now.moved(l) {
            self.set_speech(profile, &moved);
        } else if now.is_gone(l) {
            self.speech_gone(profile);
        }
    }

    /// The recordings of chats that ended while nobody looked end too.
    pub(super) fn sweep_recordings(self: &Rc<Self>, only: Option<String>) {
        let Some(api) = self.session.borrow().as_ref().map(|s| s.api.clone()) else { return };
        let Some(r) = self.shell.pane.dictate.recordings().cloned() else { return };
        let chats: Vec<String> = r.chats().into_iter().filter(|c| only.as_ref().is_none_or(|o| o == c)).collect();
        rt::handle().spawn(async move {
            for chat in chats {
                if api.chat_is_there(&chat).await == Some(false) {
                    r.forget(&chat);
                }
            }
        });
    }

    /// `chats.changed`: a chat that is gone takes its recordings along; one that was deleted can
    /// still come back for a moment.
    pub(super) fn recordings_news(self: &Rc<Self>, frame: &serde_json::Value) {
        let Some(id) = frame["chat"]["id"].as_str().map(str::to_owned) else { return };
        match frame["reason"].as_str() {
            Some("purged") => self.shell.pane.dictate.recordings().iter().for_each(|r| r.forget(&id)),
            Some("deleted") => {
                let weak = Rc::downgrade(self);
                glib::timeout_add_local_once(Duration::from_secs(30), move || weak.upgrade().iter().for_each(|a| a.sweep_recordings(Some(id.clone()))));
            }
            _ => {}
        }
    }
}
