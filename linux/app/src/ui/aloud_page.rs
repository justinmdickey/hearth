//! "Text to speech" in Settings: the address that reads aloud, its key, and the model and voice it
//! offers. The rules are in `hearth_core::aloud`.

use std::cell::{Cell, RefCell};
use std::rc::Rc;

use adw::prelude::*;
use gtk::glib;
use hearth_core::aloud::{key_for, Connected, Draft, Line, Offers, Voice};
use hearth_core::speech::Pick;

use super::ask::{ask, Ask};
use super::brain::named;
use super::group::{self, Group};
use super::new_project::buttons;
use super::projects::{clear, label};
use super::speech_page::{picker, value_row};
use super::{aloud, current_settings, App};
use crate::rt;

const NOT_KEPT: &str = "The keyring did not take the key. Hearth knows it until it is closed.";

#[derive(Default)]
struct State {
    offers: Offers,
    /// It was asked what it offers: without a list the names are typed.
    asked: bool,
    ok: Option<bool>,
    checking: bool,
    error: Option<String>,
}

pub struct AloudPage {
    pub root: gtk::Box,
    says: gtk::Label,
    pub address: gtk::Entry,
    pub key: gtk::PasswordEntry,
    model: gtk::Entry,
    voice: gtk::Entry,
    rows: gtk::Box,
    error: gtk::Label,
    pub connect: gtk::Button,
    remove: gtk::Button,
    state: RefCell<State>,
    /// What an earlier question brings is not heard any more.
    turn: Cell<u64>,
    /// The fields are being filled, not typed in.
    filling: Cell<bool>,
}

fn show_part(field: &impl IsA<gtk::Widget>, on: bool) {
    field.parent().iter().for_each(|p| p.set_visible(on));
}

impl AloudPage {
    pub fn new() -> AloudPage {
        let g = Group::new("Text to speech");
        let says = label("", &["small", "dim"]);
        says.set_wrap(false);
        says.set_margin_end(6);
        g.at_end(&says);
        let entry = |hint: &str| gtk::Entry::builder().placeholder_text(hint).hexpand(true).css_classes(["field"]).build();
        let address = entry("https://speech.example.com/v1");
        address.set_input_purpose(gtk::InputPurpose::Url);
        let key = gtk::PasswordEntry::builder().hexpand(true).css_classes(["field"]).build();
        let (model, voice) = (entry(""), entry(""));
        g.body.append(&named("Address", &address));
        g.body.append(&named("API key", &key));
        g.body.append(&named("Model", &model));
        g.body.append(&named("Voice", &voice));
        let rows = gtk::Box::builder().orientation(gtk::Orientation::Vertical).css_classes(["group-body"]).build();
        g.body.append(&rows);
        let part = group::part();
        let error = gtk::Label::builder().xalign(0.0).wrap(true).css_classes(["error-text"]).accessible_role(gtk::AccessibleRole::Alert).build();
        let connect = gtk::Button::builder().label("Connect").css_classes(["pill", "primary"]).build();
        let remove = gtk::Button::builder().label("Remove…").css_classes(["pill", "outline"]).build();
        let line = buttons();
        line.append(&connect);
        line.append(&remove);
        part.append(&error);
        part.append(&line);
        g.body.append(&part);
        AloudPage { root: g.root, says, address, key, model, voice, rows, error, connect, remove, state: RefCell::default(), turn: Cell::default(), filling: Cell::default() }
    }

    pub fn wire(self: &Rc<Self>, app: &Rc<App>) {
        let typed = |change: fn(&AloudPage)| {
            let me = Rc::downgrade(self);
            let app = Rc::downgrade(app);
            move || {
                if let (Some(me), Some(app)) = (me.upgrade(), app.upgrade()) {
                    if !me.filling.get() {
                        change(&me);
                        me.draw(&app);
                    }
                }
            }
        };
        // Another address or key: what the last one offered says nothing about it.
        let other = |me: &AloudPage| {
            me.turn.set(me.turn.get() + 1);
            me.state.take();
        };
        let (a, k) = (typed(other), typed(other));
        self.address.connect_changed(move |_| a());
        self.key.connect_changed(move |_| k());
        let go = |me: &Rc<AloudPage>, app: &Rc<App>| me.try_it(app, None, None);
        let press = |act: fn(&Rc<AloudPage>, &Rc<App>)| {
            let (me, app) = (Rc::downgrade(self), Rc::downgrade(app));
            move || {
                if let (Some(me), Some(app)) = (me.upgrade(), app.upgrade()) {
                    act(&me, &app);
                }
            }
        };
        let (p1, p2, p3, p4, p5) = (press(go), press(go), press(go), press(go), press(go));
        self.connect.connect_clicked(move |_| p1());
        self.address.connect_activate(move |_| p2());
        self.key.connect_activate(move |_| p3());
        self.model.connect_activate(move |_| p4());
        self.voice.connect_activate(move |_| p5());
        let gone = Rc::new(press(|me, app| {
            let (me, app) = (me.clone(), app.clone());
            glib::spawn_future_local(async move {
                aloud::get().keep(&app, None).await;
                me.open(&app);
                me.address.grab_focus();
            });
        }));
        self.remove.connect_clicked(move |b| {
            // What is kept, whatever is typed over it.
            let (kept, gone) = (current_settings().aloud, gone.clone());
            ask(b, Ask::speech(&kept.address, kept.keyed), move || gone());
        });
    }

    fn fill(&self, v: &Voice) {
        self.filling.set(true);
        self.address.set_text(&v.address);
        self.key.set_text("");
        self.model.set_text(&v.model);
        self.voice.set_text(&v.voice);
        self.filling.set(false);
    }

    /// Settings was opened: what is kept, and what it offers now.
    pub fn open(self: &Rc<Self>, app: &Rc<App>) {
        let saved = current_settings().aloud;
        let turn = self.turn.get() + 1;
        self.turn.set(turn);
        self.state.take();
        self.fill(&saved);
        self.draw(app);
        if !saved.is_set() {
            return;
        }
        let (me, app) = (self.clone(), app.clone());
        glib::spawn_future_local(async move {
            let key = aloud::get().key_of(&saved).await.unwrap_or_default();
            let d = Draft { address: saved.address, key, model: saved.model, voice: saved.voice };
            let got = rt::net(async move { Some(Line::default().offers(&d).await) }).await;
            // Typed over or tried meanwhile: that says more.
            if me.turn.get() != turn {
                return;
            }
            {
                let mut s = me.state.borrow_mut();
                s.asked = true;
                match got {
                    Some(Ok(offers)) => s.offers = offers,
                    Some(Err(line)) => (s.ok, s.error) = (Some(false), Some(line)),
                    None => {}
                }
            }
            me.draw(&app);
        });
    }

    /// Tries what is typed, or what was picked from a list, and keeps it when it speaks.
    fn try_it(self: &Rc<Self>, app: &Rc<App>, model: Option<String>, voice: Option<String>) {
        if self.state.borrow().checking || self.address.text().trim().is_empty() {
            return;
        }
        let turn = self.turn.get() + 1;
        self.turn.set(turn);
        {
            let mut s = self.state.borrow_mut();
            (s.checking, s.error) = (true, None);
        }
        self.draw(app);
        let (me, app) = (self.clone(), app.clone());
        glib::spawn_future_local(async move {
            let saved = current_settings().aloud;
            let saved_key = aloud::get().key_of(&saved).await.unwrap_or_default();
            let address = me.address.text().trim().to_owned();
            let d = Draft { key: key_for(&address, &me.key.text(), &saved.address, &saved_key), address, model: model.unwrap_or_else(|| me.model.text().into()), voice: voice.unwrap_or_else(|| me.voice.text().into()) };
            let got = rt::net(async move { Some(Line::default().connect(&d).await) }).await;
            if me.turn.get() != turn {
                return;
            }
            let mut choose = false;
            let new = match got {
                Some(Connected::Works(d, offers)) => {
                    let kept = aloud::get().keep(&app, Some(&d)).await;
                    me.fill(&Voice { address: d.address, model: d.model, voice: d.voice, keyed: false });
                    State { offers, asked: true, ok: Some(true), checking: false, error: (!kept).then(|| NOT_KEPT.to_owned()) }
                }
                Some(Connected::Choose(offers)) => {
                    choose = true;
                    State { offers, asked: true, ..State::default() }
                }
                Some(Connected::Failed { line, offers, reached }) => State { offers, asked: reached, ok: Some(false), checking: false, error: Some(line) },
                None => State { error: Some("Couldn’t connect.".into()), ..State::default() },
            };
            me.state.replace(new);
            me.draw(&app);
            // More than one model and none chosen yet: its list opens.
            if choose {
                if let Some(b) = me.rows.first_child().and_downcast::<gtk::Button>() {
                    b.emit_clicked();
                }
            }
        });
    }

    fn draw(self: &Rc<Self>, app: &Rc<App>) {
        let saved = current_settings().aloud;
        let s = self.state.borrow();
        let here = saved.is_set() && self.address.text().trim() == saved.address;
        self.says.set_label(match (s.checking, here, s.ok) {
            (true, ..) => "Checking",
            (_, false, _) => "Not set",
            (_, _, Some(true)) => "Connected",
            _ => "Saved",
        });
        self.key.set_placeholder_text(Some(if here && saved.keyed { "Saved" } else { "Optional" }));
        show_part(&self.model, s.asked && s.offers.models.is_none());
        show_part(&self.voice, s.asked && s.offers.voices.is_none() && (s.offers.models.is_none() || here));
        self.connect.set_label(if s.checking { "Checking" } else { "Connect" });
        self.connect.set_sensitive(!s.checking && !self.address.text().trim().is_empty());
        self.remove.set_visible(saved.is_set());
        self.remove.set_sensitive(!s.checking);
        self.error.set_visible(s.error.is_some());
        self.error.set_label(s.error.as_deref().unwrap_or(""));
        clear(&self.rows);
        let plain = |l: &[String]| l.iter().map(|m| Pick { value: m.clone(), label: m.clone(), second: String::new() }).collect::<Vec<_>>();
        if let Some(f) = &s.offers.models {
            let now = self.model.text().to_string();
            let known = f.fit.contains(&now) || f.rest.contains(&now);
            self.row(app, "Model", if known { &now } else { "Choose" }, plain(&f.fit), plain(&f.rest), now.clone(), |me, app, m| me.try_it(app, Some(m), None));
        }
        if let Some(l) = s.offers.voices.as_ref().filter(|_| !self.voice.text().is_empty()) {
            let now = self.voice.text().to_string();
            self.row(app, "Voice", &now, plain(l), Vec::new(), now.clone(), |me, app, v| me.try_it(app, None, Some(v)));
        }
        self.rows.set_sensitive(!s.checking);
        self.rows.set_visible(self.rows.first_child().is_some());
    }

    #[allow(clippy::too_many_arguments)]
    fn row(self: &Rc<Self>, app: &Rc<App>, name: &str, value: &str, first: Vec<Pick<String>>, more: Vec<Pick<String>>, now: String, act: fn(&Rc<AloudPage>, &Rc<App>, String)) {
        let (me, app) = (Rc::downgrade(self), Rc::downgrade(app));
        let b = value_row(&format!("aloud {name}"), name, "", value, move |b| {
            let (me, app) = (me.clone(), app.clone());
            picker(b, first.clone(), more.clone(), "Show all models", now.clone(), move |v| {
                let (me, app) = (me.clone(), app.clone());
                // Drawing the rows again takes the button of this list away: once it is shut.
                glib::idle_add_local_once(move || {
                    if let (Some(me), Some(app)) = (me.upgrade(), app.upgrade()) {
                        act(&me, &app, v);
                    }
                });
            });
        });
        self.rows.append(&b);
    }
}
