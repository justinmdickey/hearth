//! "Speech to text" in Settings: whose models a profile dictates with, and which one. The rules
//! and the words are in `hearth_core::speech`.

use std::cell::{Cell, RefCell};
use std::rc::Rc;

use adw::prelude::*;
use gtk::{glib, pango};
use hearth_core::api::ApiError;
use hearth_core::speech::{self as rules, Choice, Models, Pick};

use super::group::{self, Group};
use super::projects::{clear, label};
use super::scale::scaled;
use super::{icons, App};
use crate::rt;

pub struct SpeechPage {
    pub root: gtk::Box,
    rows: gtk::Box,
    list: RefCell<Models>,
    problem: RefCell<Option<String>>,
    turn: Cell<u64>,
}

/// A list to pick one of under `button`. `more` stay behind a row named `all`; a long list can
/// be searched.
pub(super) fn picker<T: Clone + PartialEq + 'static>(button: &gtk::Button, first: Vec<Pick<T>>, more: Vec<Pick<T>>, all: &'static str, now: T, act: impl Fn(T) + 'static) {
    let list = gtk::Box::builder().orientation(gtk::Orientation::Vertical).width_request(260).build();
    let search = gtk::SearchEntry::builder().placeholder_text("Search models").margin_bottom(6).build();
    search.set_visible(first.len() + more.len() > rules::SEARCH_FROM);
    let scroller = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).propagate_natural_height(true).max_content_height(380).child(&list).build();
    let inside = gtk::Box::builder().orientation(gtk::Orientation::Vertical).build();
    inside.append(&search);
    inside.append(&scroller);
    let pop = gtk::Popover::builder().has_arrow(false).position(gtk::PositionType::Bottom).halign(gtk::Align::End).css_classes(["picker"]).build();
    let opened = Rc::new(Cell::new(more.iter().any(|p| p.value == now)));
    let act = Rc::new(act);
    let draw: Rc<dyn Fn()> = Rc::new_cyclic(|me: &std::rc::Weak<Box<dyn Fn()>>| {
        let (me, list, search, pop) = (me.clone(), list.downgrade(), search.downgrade(), pop.downgrade());
        Box::new(move || {
            let (Some(list), Some(search)) = (list.upgrade(), search.upgrade()) else { return };
            clear(&list);
            let words = search.text();
            let looking = !words.trim().is_empty();
            let mut shown = first.clone();
            if opened.get() || looking {
                shown.extend(more.iter().cloned());
            }
            let shown = rules::search(&shown, &words);
            for p in &shown {
                let on = p.value == now;
                let text = gtk::Box::builder().orientation(gtk::Orientation::Vertical).hexpand(true).valign(gtk::Align::Center).build();
                text.append(&label(&p.label, &[]));
                if !p.second.is_empty() {
                    text.append(&label(&p.second, &["small", "dim"]));
                }
                let row = gtk::Box::builder().spacing(10).margin_top(4).margin_bottom(4).build();
                row.append(&text);
                if on {
                    let check = icons::image("check");
                    check.add_css_class("accent-text");
                    row.append(&check);
                }
                let b = gtk::Button::builder().child(&row).css_classes(["menu-row"]).build();
                b.update_state(&[gtk::accessible::State::Checked(if on { gtk::AccessibleTristate::True } else { gtk::AccessibleTristate::False })]);
                let (pop, act, value) = (pop.clone(), act.clone(), p.value.clone());
                b.connect_clicked(move |_| {
                    pop.upgrade().iter().for_each(|p| p.popdown());
                    if !on {
                        act(value.clone());
                    }
                });
                list.append(&b);
            }
            if shown.is_empty() {
                let none = label("No matches", &["dim"]);
                none.set_margin_top(12);
                none.set_margin_bottom(12);
                none.set_margin_start(12);
                list.append(&none);
            }
            if !more.is_empty() && !opened.get() && !looking {
                let b = gtk::Button::builder().child(&label(all, &["accent-text"])).css_classes(["menu-row"]).build();
                let (me, opened) = (me.clone(), opened.clone());
                b.connect_clicked(move |_| {
                    opened.set(true);
                    // Not while the button that was pressed is still at work.
                    let me = me.clone();
                    glib::idle_add_local_once(move || me.upgrade().iter().for_each(|draw| draw()));
                });
                list.append(&b);
            }
        }) as Box<dyn Fn()>
    });
    draw();
    // The list draws itself as long as it is open.
    let again = draw.clone();
    search.connect_search_changed(move |_| again());
    pop.set_child(Some(&scaled(&inside)));
    pop.set_parent(button);
    pop.connect_closed(move |pop| {
        let pop = pop.clone();
        glib::idle_add_local_once(move || pop.unparent());
    });
    pop.popup();
}

/// A row that opens a list under itself. `id` is what a walk finds it by.
pub(super) fn value_row(id: &str, name: &str, second: &str, value: &str, pick: impl Fn(&gtk::Button) + 'static) -> gtk::Button {
    let value = gtk::Label::builder().label(value).ellipsize(pango::EllipsizeMode::End).build();
    let b = gtk::Button::builder().child(&group::value_line(name, second, &value, true)).css_classes(["row"]).name(id).build();
    b.connect_clicked(move |b| pick(b));
    b
}

impl SpeechPage {
    pub fn new() -> SpeechPage {
        let g = Group::new("Speech to text");
        g.root.set_visible(false);
        SpeechPage { root: g.root, rows: g.body, list: RefCell::default(), problem: RefCell::default(), turn: Cell::new(0) }
    }

    /// Settings was opened: the group is there if the server lets one choose, and its list is
    /// asked for once more.
    pub fn open(self: &Rc<Self>, app: &Rc<App>, refresh: bool) {
        self.root.set_visible(app.features().voice_models);
        let Some((api, profile)) = app.session.borrow().as_ref().map(|s| (s.api.clone(), s.profile.clone())) else { return };
        if !app.features().voice_models {
            return;
        }
        let turn = self.turn.get() + 1;
        self.turn.set(turn);
        self.draw(app);
        let (me, app) = (self.clone(), app.clone());
        glib::spawn_future_local(async move {
            let asked = profile.clone();
            let got = rt::net(async move { api.speech_models(&asked, refresh).await }).await;
            if me.turn.get() != turn {
                return;
            }
            me.problem.replace(match &got {
                Ok(_) => None,
                Err(ApiError::Unauthorized) => Some("The server refused the token".to_owned()),
                Err(_) => Some("Can’t load the speech models".to_owned()),
            });
            if let Ok(l) = got {
                app.compare_speech(&profile, &l);
                me.list.replace(l);
            }
            me.draw(&app);
        });
    }

    fn row(&self, name: &str, second: &str, value: &str, pick: impl Fn(&gtk::Button) + 'static) {
        self.rows.append(&value_row(&format!("speech {name}"), name, second, value, pick));
    }

    pub fn draw(self: &Rc<Self>, app: &Rc<App>) {
        let Some((profile, name)) = app.session.borrow().as_ref().map(|s| (s.profile.clone(), s.profiles.iter().find(|p| s.profiles.len() > 1 && p.id == s.profile).map(|p| p.name.clone()))) else { return };
        let chosen = app.speech_choice(&profile);
        let service = chosen.service();
        clear(&self.rows);
        let take = {
            let (me, app, profile) = (Rc::downgrade(self), Rc::downgrade(app), profile.clone());
            Rc::new(move |c: Choice| {
                if let (Some(me), Some(app)) = (me.upgrade(), app.upgrade()) {
                    app.set_speech(&profile, &c);
                    me.draw(&app);
                }
            })
        };
        let (me, chosen2, take2, now) = (Rc::downgrade(self), chosen.clone(), take.clone(), service.clone());
        self.row("Service", &name.map(|n| format!("For {n}")).unwrap_or_default(), &service, move |b| {
            let Some(me) = me.upgrade() else { return };
            let (first, more) = rules::services(&me.list.borrow(), &chosen2);
            let (me, b2, take, chosen) = (Rc::downgrade(&me), b.downgrade(), take2.clone(), chosen2.clone());
            picker(b, first, more, "Show all services", now.clone(), move |s: String| {
                let (Some(me), Some(b)) = (me.upgrade(), b2.upgrade()) else { return };
                if let Some(c) = rules::picked(&s, &me.list.borrow()) {
                    let take = take.clone();
                    // Drawing the rows again takes the button of this list away: once it is shut.
                    glib::idle_add_local_once(move || take(c));
                    return;
                }
                let (first, more) = rules::models(&me.list.borrow(), &s, &chosen);
                let take = take.clone();
                picker(&b, first, more, "Show all models", chosen.clone(), move |c| take(c));
            });
        });
        if rules::has_models(&self.list.borrow(), &chosen) {
            let (me, take, live) = (Rc::downgrade(self), take.clone(), if chosen.is_live() { "Live" } else { "" });
            let now = chosen.clone();
            self.row("Model", live, chosen.label(), move |b| {
                let Some(me) = me.upgrade() else { return };
                let (first, more) = rules::models(&me.list.borrow(), &now.service(), &now);
                let take = take.clone();
                picker(b, first, more, "Show all models", now.clone(), move |c| take(c));
            });
        }
        let problem = self.problem.borrow().clone();
        if let Some(line) = problem.clone().or_else(|| self.list.borrow().unreachable_line()) {
            let words = label(&line, &[if problem.is_some() { "error-text" } else { "dim" }]);
            words.set_wrap(true);
            words.set_hexpand(true);
            let again = gtk::Button::builder().label("Try again").valign(gtk::Align::Center).css_classes(["chip"]).build();
            let (me, app) = (Rc::downgrade(self), Rc::downgrade(app));
            again.connect_clicked(move |_| {
                if let (Some(me), Some(app)) = (me.upgrade(), app.upgrade()) {
                    glib::idle_add_local_once(move || me.open(&app, true));
                }
            });
            let row = gtk::Box::builder().spacing(12).css_classes(["setting"]).build();
            row.append(&words);
            row.append(&again);
            self.rows.append(&row);
        }
    }
}
