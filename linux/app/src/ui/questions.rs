//! Questions an agent waits with: their card in the chat, and the calls behind it, the Inbox row
//! and the notification. What is known and what may be done is decided in `hearth_core::questions`.

use std::rc::Rc;

use adw::prelude::*;
use gtk::{glib, pango};
use hearth_core::approval::visible;
use hearth_core::notify::{self, Note};
use hearth_core::questions::{self, Asked, Card, Noted, Outcome, Questions};

use super::chat_pane::ChatPane;
use super::notes::ANSWER;
use super::App;
use crate::rt;

fn text(words: &str, classes: &[&str]) -> gtk::Label {
    let l = gtk::Label::builder().label(words).xalign(0.0).wrap(true).wrap_mode(pango::WrapMode::WordChar).build();
    classes.iter().for_each(|c| l.add_css_class(c));
    l
}

/// The question, its answers as rows, and "Something else". Settled elsewhere it says so, with
/// nothing to press.
pub fn card(pane: &Rc<ChatPane>, c: &Card) -> gtk::Widget {
    let q = &c.asked.q;
    let out = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(8).build();
    out.add_css_class("approval");
    out.append(&text(questions::HEADING, &["small", "muted"]));
    out.append(&text(&visible(&q.question), if c.open { &["approval-title"] } else { &["approval-title", "dim"] }));
    let note = c.note.as_deref().map(|n| text(n, if c.open { &["error-text"] } else { &["dim"] }));
    if !c.open {
        note.iter().for_each(|n| out.append(n));
        return out.upcast();
    }
    out.add_css_class("asks");
    let live = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(8).build();
    for label in &q.answers {
        let line = gtk::Box::builder().spacing(12).build();
        let name = text(&visible(label), &[]);
        name.set_hexpand(true);
        line.append(&name);
        let b = gtk::Button::builder().child(&line).build();
        b.add_css_class("option");
        b.update_property(&[gtk::accessible::Property::Label(&visible(label))]);
        if c.sending.as_ref() == Some(label) {
            b.add_css_class("on");
            line.append(&gtk::Spinner::builder().spinning(true).tooltip_text("Sending").valign(gtk::Align::Center).build());
        } else if c.sending.is_some() {
            b.add_css_class("off");
        }
        let (weak, id, label) = (Rc::downgrade(pane), q.id.clone(), label.clone());
        b.connect_clicked(move |_| weak.upgrade().into_iter().for_each(|p| p.answer_question(&id, &label)));
        live.append(&b);
    }
    note.iter().for_each(|n| live.append(n));
    let other = gtk::Button::builder().label(questions::ELSE).halign(gtk::Align::Start).build();
    other.add_css_class("pill");
    other.add_css_class("outline");
    let weak = Rc::downgrade(pane);
    other.connect_clicked(move |_| weak.upgrade().into_iter().for_each(|p| p.focus()));
    live.append(&other);
    out.append(&live);
    if c.sending.is_some() {
        live.set_sensitive(false);
    } else {
        // Not for a moment after they appear or move: a click may be meant for something else.
        pane.hold_approval_row(&live);
    }
    out.upcast()
}

/// Which profiles and chats are to be asked, one look after the other: an older answer never
/// comes after a newer one.
#[derive(Default)]
pub struct Due {
    all: bool,
    chats: Vec<(String, String)>,
    running: bool,
}

impl App {
    fn with_questions<T>(&self, f: impl FnOnce(&mut Questions) -> T) -> Option<T> {
        self.session.borrow_mut().as_mut().filter(|s| s.features.questions).map(|s| f(&mut s.questions))
    }

    /// The questions told of already; nothing is kept for a pretend server.
    pub(super) fn open_noted(dev: bool) -> Noted {
        Noted::open((!dev).then(|| glib::user_cache_dir().join("hearth").join("questions-said")))
    }

    pub(super) fn wire_questions(self: &Rc<Self>) {
        let weak = Rc::downgrade(self);
        self.shell.pane.connect_question(move |id, label| weak.upgrade().into_iter().for_each(|app| app.answer_question(&id, &label, None)));
    }

    /// `chats.changed`: maybe a chat asks, or was answered.
    pub(super) fn questions_news(self: &Rc<Self>, frame: &serde_json::Value) {
        if let Some(read) = self.with_questions(|q| q.changed(frame)) {
            match read {
                Some(place) => self.ask_questions(Some(place)),
                // Its snooze may have ended.
                None => self.questions_drawn(),
            }
        }
    }

    /// Asks one chat, or every profile (`None`).
    pub(super) fn ask_questions(self: &Rc<Self>, place: Option<(String, String)>) {
        if !self.features().questions {
            return;
        }
        {
            let mut due = self.questions_due.borrow_mut();
            match place {
                None => due.all = true,
                Some(p) if !due.chats.contains(&p) => due.chats.push(p),
                Some(_) => {}
            }
            if std::mem::replace(&mut due.running, true) {
                return;
            }
        }
        let app = self.clone();
        glib::spawn_future_local(async move {
            loop {
                let next = {
                    let mut due = app.questions_due.borrow_mut();
                    let all = std::mem::take(&mut due.all);
                    if all {
                        due.chats.clear();
                    }
                    let chat = due.chats.pop();
                    due.running = all || chat.is_some();
                    (all, chat)
                };
                if !next.0 && next.1.is_none() {
                    break;
                }
                app.read_questions(next.1).await;
            }
        });
    }

    async fn read_questions(self: &Rc<Self>, place: Option<(String, String)>) {
        let generation = self.generation();
        let Some((api, profiles)) = self.session.borrow().as_ref().map(|s| (s.api.clone(), s.profiles.iter().map(|p| p.id.clone()).collect::<Vec<_>>())) else { return };
        match place {
            Some((chat, profile)) => {
                let (c, p) = (chat.clone(), profile.clone());
                let got = rt::net(async move { api.questions(&p, Some(&c)).await }).await;
                if self.generation() != generation {
                    return;
                }
                let list = match got {
                    Ok(list) => list,
                    // The chat was deleted.
                    Err(hearth_core::api::ApiError::Server { status: 404, .. }) => Vec::new(),
                    Err(_) => return,
                };
                self.with_questions(|q| q.read_chat(&chat, &profile, list));
            }
            None => {
                let got = rt::net(async move { api.all_questions(&profiles).await }).await;
                if self.generation() != generation {
                    return;
                }
                let Ok((all, snoozed)) = got else { return };
                self.with_questions(|q| q.read_all(all, snoozed));
            }
        }
        self.questions_drawn();
    }

    /// The cards of the open chat, the Inbox and the notifications follow what is known now.
    pub(super) fn questions_drawn(self: &Rc<Self>) {
        let said = {
            let mut session = self.session.borrow_mut();
            let Some(s) = session.as_mut().filter(|s| s.features.questions) else { return };
            s.inbox.questions(&s.questions);
            s.questions.say(&mut self.questions_noted.borrow_mut())
        };
        self.draw_cards();
        self.show_chats();
        for id in said.0 {
            self.take_down(&format!("question:{id}"));
        }
        for asked in said.1 {
            self.note_asked(asked);
        }
    }

    /// The open chat's cards.
    pub(super) fn draw_cards(&self) {
        let cards = self.session.borrow().as_ref().map(|s| s.open_id.as_deref().map(|id| s.questions.cards(id)).unwrap_or_default());
        self.shell.pane.set_questions(cards.unwrap_or_default());
    }

    /// Says a question, unless its chat is being looked at.
    fn note_asked(self: &Rc<Self>, asked: Asked) {
        if !super::current_settings().wants(crate::settings::About::Approval) {
            return;
        }
        let Some((api, known)) = self.session.borrow().as_ref().map(|s| (s.api.clone(), s.chats.iter().find(|c| c.id == asked.q.chat).cloned())) else { return };
        let (app, generation) = (self.clone(), self.generation());
        glib::spawn_future_local(async move {
            let (profile, id) = (asked.profile.clone(), asked.q.chat.clone());
            let chat = match known {
                Some(c) => Some(c),
                // A chat of another profile: its own list says where it is and what it is called.
                None => rt::net(async move { api.chats(&profile).await }).await.unwrap_or_default().into_iter().find(|c| c.id == id),
            };
            if app.generation() != generation {
                return;
            }
            let session = chat.as_ref().map(|c| c.session_id.clone()).filter(|s| !s.is_empty()).unwrap_or_else(|| asked.q.chat.clone());
            let waits = app.with_questions(|q| q.get(&asked.q.id).is_some()) == Some(true);
            if !waits || app.looking_at(&session) || chat.as_ref().is_some_and(|c| notify::is_test(&c.title)) {
                return;
            }
            let project = app.session.borrow().as_ref().and_then(|s| chat.as_ref()?.project_id.as_deref().and_then(|p| s.projects.by_id(p)).map(|p| p.name.clone()));
            app.show_answers(notify::question_note(&asked, &session, project.as_deref(), None));
        });
    }

    fn show_answers(&self, note: Note) {
        let n = gtk::gio::Notification::new(&note.title);
        for label in &note.answers {
            let target = notify::target_with(&note, label).to_variant();
            n.add_button_with_target_value(&visible(label).replace('\n', " "), &format!("app.{ANSWER}"), Some(&target));
        }
        self.show_plain(note, n);
    }

    /// Gives an answer: from the card, from the Inbox, or from its notification (`note`).
    pub fn answer_question(self: &Rc<Self>, id: &str, label: &str, note: Option<Note>) {
        let Some(asked) = self.with_questions(|q| q.begin(id, label)).flatten() else { return };
        let Some(api) = self.session.borrow().as_ref().map(|s| s.api.clone()) else { return };
        self.questions_drawn();
        let (app, generation, label) = (self.clone(), self.generation(), label.to_owned());
        glib::spawn_future_local(async move {
            let what = asked.clone();
            let how = rt::net(async move { api.answer_question(&what, &label).await }).await;
            if app.generation() != generation {
                return;
            }
            let open = app.session.borrow().as_ref().is_some_and(|s| s.open_id.as_deref() == Some(asked.q.chat.as_str()));
            app.with_questions(|q| {
                q.ended(&asked, &how);
                if !open && matches!(how, Outcome::Settled { .. }) {
                    // Said where the answer was given; the chat needn't say it again later.
                    q.seen(&asked.q.chat);
                }
            });
            app.questions_drawn();
            let line = match &how {
                Outcome::Taken => None,
                Outcome::Settled { message, answer } => Some(questions::settled_line(message, answer.as_deref())),
                Outcome::Failed(why) => Some(why.clone()),
            };
            match (note, line) {
                (Some(note), Some(why)) if matches!(how, Outcome::Failed(_)) => {
                    // It still waits: the same buttons, and why the answer did not go.
                    let again = Note { body: questions::note_text(&asked.q, Some(&why)), ..note };
                    app.show_answers(again);
                }
                (Some(note), Some(line)) => app.show_answers(notify::question_over(&note, &line)),
                (None, Some(line)) if app.shows(&super::View::Inbox) => app.inbox_says(Some(line)),
                _ => {}
            }
            if matches!(how, Outcome::Failed(_)) {
                // What was not taken may have been settled meanwhile.
                app.ask_questions(Some((asked.q.chat.clone(), asked.profile.clone())));
            }
            app.request_inbox();
        });
    }
}
