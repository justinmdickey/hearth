//! Controls: what Hearth can reach, what it was allowed to do, and what it does on its own. The
//! rules are in `hearth_core::controls`.

use hearth_core::listed::Listed;
use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use std::rc::{Rc, Weak};

use adw::prelude::*;
use gtk::{glib, pango};
use hearth_core::api::ApiError;
use hearth_core::brain::{self, Automation, DAYS, EVERY_DAY, WEEKDAYS};
use hearth_core::chat_list::{mark_of, Mark};
use hearth_core::controls::{Controls, Home, Plan, Tool};

use super::brain::{named, scrolled, text_box, READS};
use super::columns::{Columns, WIDEST};
use super::connectors_page::ConnectorsPage;
use super::group::{self, Group};
use super::icons;
use super::new_project::buttons;
use super::projects::{asleep_at_first, clear, label, pill};
use super::{App, View};
use crate::rt;

/// The chats that wait for an answer: id and title.
type Waiting = Vec<(String, String)>;

/// What is open in the page.
#[derive(Clone, Debug, PartialEq, Default)]
pub enum Part {
    #[default]
    List,
    Tool(Tool),
    /// The address and token of Home Assistant.
    Home,
    Approvals,
    /// The connectors of the Claude account, and one of them.
    Connectors,
    Connector(String),
    /// An automation by id; empty for a new one.
    Automation(String),
}

fn column(spacing: i32) -> gtk::Box {
    gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(spacing).build()
}

fn pressed(b: &gtk::Button, on: bool) {
    if on {
        b.add_css_class("on")
    } else {
        b.remove_css_class("on")
    }
    b.update_state(&[gtk::accessible::State::Pressed(if on { gtk::AccessibleTristate::True } else { gtk::AccessibleTristate::False })]);
}

fn chip(name: &str) -> gtk::Button {
    gtk::Button::builder().label(name).css_classes(["chip"]).build()
}

/// A line that says something and has something at its end.
fn setting(name: &str, end: &impl IsA<gtk::Widget>) -> gtk::Box {
    let line = gtk::Box::builder().spacing(12).css_classes(["setting"]).build();
    let l = label(name, &[]);
    l.set_hexpand(true);
    line.append(&l);
    end.set_valign(gtk::Align::Center);
    line.append(end);
    line
}

pub(super) fn named_switch(name: &str, on: bool) -> gtk::Switch {
    let s = gtk::Switch::builder().active(on).valign(gtk::Align::Center).build();
    s.update_property(&[gtk::accessible::Property::Label(name)]);
    s
}

/// The fields of an automation.
struct Editor {
    top: gtk::Box,
    name: gtk::Entry,
    on: gtk::Switch,
    other_times: gtk::Label,
    every_day: gtk::Button,
    weekdays: gtk::Button,
    days: Vec<gtk::Button>,
    time: gtk::Entry,
    always: gtk::Button,
    problems: gtk::Button,
    prompt: gtk::TextView,
    save: gtk::Button,
    discard: gtk::Button,
    remove: gtk::Button,
    chat: gtk::Button,
}

pub struct ControlsPage {
    pub root: adw::ToolbarView,
    pub menu_button: gtk::Button,
    back: gtk::Button,
    title: gtk::Label,
    stack: gtk::Stack,
    list: Columns,
    one: gtk::Box,
    note: gtk::Label,
    part: RefCell<Part>,
    /// What is typed and not saved, by automation, for as long as the app runs.
    plans: RefCell<HashMap<String, Plan>>,
    editor: RefCell<Option<Rc<Editor>>>,
    /// The fields are being set, not typed in.
    setting: Cell<bool>,
    /// Something was sent whose answer the page waits for.
    busy: Cell<bool>,
    /// What the open part was drawn from.
    drawn: RefCell<Option<(Part, Controls, Waiting)>>,
    app: RefCell<Weak<App>>,
    pub connectors: Rc<ConnectorsPage>,
}

impl ControlsPage {
    pub fn new() -> Rc<ControlsPage> {
        let menu_button = icons::button("menu", "Chats");
        menu_button.set_visible(false);
        let back = icons::button("back", "Back (Esc)");
        let title = gtk::Label::builder().ellipsize(pango::EllipsizeMode::End).single_line_mode(true).css_classes(["chat-title"]).build();
        let header = adw::HeaderBar::builder().title_widget(&title).build();
        header.pack_start(&menu_button);
        header.pack_start(&back);
        // Tools and Access, and beside them the automations.
        let list = Columns::new(2);
        let one = column(0);
        let stack = gtk::Stack::builder().vexpand(true).hhomogeneous(false).vhomogeneous(false).build();
        stack.add_named(&scrolled(&list, WIDEST), Some("list"));
        stack.add_named(&one, Some("one"));
        let note = gtk::Label::builder().xalign(0.0).wrap(true).visible(false).margin_start(16).margin_end(16).margin_top(8).margin_bottom(12).css_classes(["undo-bar"]).build();
        let all = column(0);
        all.append(&stack);
        all.append(&note);
        let root = adw::ToolbarView::new();
        root.add_top_bar(&header);
        root.set_content(Some(&all));
        Rc::new(ControlsPage {
            root,
            menu_button,
            back,
            title,
            stack,
            list,
            one,
            note,
            part: RefCell::default(),
            plans: RefCell::default(),
            editor: RefCell::default(),
            setting: Cell::new(false),
            busy: Cell::new(false),
            drawn: RefCell::default(),
            app: RefCell::new(Weak::new()),
            connectors: ConnectorsPage::new(),
        })
    }

    pub fn wire(self: &Rc<Self>, app: &Rc<App>) {
        self.app.replace(Rc::downgrade(app));
        self.connectors.wire(app);
        self.press(&self.menu_button, |_, app| app.shell.root.set_show_sidebar(true));
        self.press(&self.back, |me, _| {
            me.leave();
        });
    }

    fn press(self: &Rc<Self>, b: &gtk::Button, f: impl Fn(&Rc<ControlsPage>, &Rc<App>) + 'static) {
        let me = Rc::downgrade(self);
        b.connect_clicked(move |_| {
            let Some(me) = me.upgrade() else { return };
            let app = me.app.borrow().upgrade();
            if let Some(app) = app {
                f(&me, &app);
            }
        });
    }

    pub fn part(&self) -> Part {
        self.part.borrow().clone()
    }

    pub fn open(self: &Rc<Self>, app: &Rc<App>, part: Part) {
        self.connectors.opened(app, &part);
        if self.part.replace(part) == Part::List {
            self.connectors.shown_from_list();
        }
        self.drawn.replace(None);
        app.draw_controls();
        self.one.child_focus(gtk::DirectionType::TabForward);
    }

    /// One step back. False from the list itself.
    pub fn leave(self: &Rc<Self>) -> bool {
        let was = self.part();
        if was == Part::List {
            return false;
        }
        self.plans.borrow_mut().retain(|_, p| p.dirty() || p.saving);
        self.editor.replace(None);
        let app = self.app.borrow().upgrade();
        if let Some(app) = app {
            let to = match was {
                Part::Home => Part::Tool(Tool::Home),
                Part::Connector(_) => Part::Connectors,
                Part::Connectors if self.connectors.leads_to_settings() => {
                    self.part.replace(Part::List);
                    app.back_to_settings();
                    return true;
                }
                Part::Connectors if self.connectors.leads_to_chat() => {
                    self.part.replace(Part::List);
                    app.back_to_chat();
                    return true;
                }
                _ => Part::List,
            };
            self.open(&app, to);
        }
        true
    }

    fn show(self: &Rc<Self>, app: &Rc<App>, state: &Controls, waiting: Waiting) {
        let part = self.part();
        self.back.set_visible(part != Part::List);
        self.stack.set_visible_child_name(if part == Part::List { "list" } else { "one" });
        self.note.set_visible(state.note.is_some());
        self.note.set_label(state.note.as_deref().unwrap_or(""));
        if matches!(part, Part::Connectors | Part::Connector(_)) {
            self.title.set_label(&self.connectors.show(app, &part, &self.one));
            self.drawn.replace(None);
            return;
        }
        let of = (part.clone(), Controls { note: None, ..state.clone() }, waiting);
        if self.drawn.borrow().as_ref() == Some(&of) {
            return;
        }
        // An address being typed, or an automation, is not redrawn by news from the server.
        let same_part = self.drawn.borrow().as_ref().is_some_and(|d| d.0 == part);
        let title = match &part {
            Part::List => "Controls".to_owned(),
            Part::Tool(t) => t.label().to_owned(),
            Part::Home => "Home Assistant".to_owned(),
            Part::Approvals => "Approvals".to_owned(),
            Part::Automation(id) if id.is_empty() => "New automation".to_owned(),
            Part::Connectors | Part::Connector(_) => String::new(),
            Part::Automation(id) => state.find(id).map_or("Automation".to_owned(), |a| a.name.clone()),
        };
        self.title.set_label(&title);
        match &part {
            Part::List => self.draw_list(app, state, of.2.len()),
            Part::Tool(tool) => self.draw_tool(state, *tool),
            Part::Home if same_part && self.drawn.borrow().as_ref().is_some_and(|d| d.1.home == state.home) => {}
            Part::Home => self.draw_home(state),
            Part::Approvals => self.draw_approvals(state, &of.2),
            Part::Automation(_) if same_part && self.editor.borrow().is_some() => self.draw_plan(),
            Part::Automation(id) => self.draw_editor(state, id),
            Part::Connectors | Part::Connector(_) => {}
        }
        if let (Part::Automation(id), Some(e)) = (&part, self.editor.borrow().as_ref()) {
            let ran = state.find(id).is_some_and(|a| a.chat.is_some());
            e.chat.set_sensitive(ran);
            e.chat.set_tooltip_text((!ran).then_some("It has no chat until its first run"));
        }
        self.drawn.replace(Some(of));
    }

    /// The body of an open part, scrolling.
    fn body(&self) -> gtk::Box {
        self.body_of(READS)
    }

    fn body_of(&self, widest: i32) -> gtk::Box {
        clear(&self.one);
        let body = column(16);
        self.one.append(&scrolled(&body, widest));
        body
    }

    /// A list of rows; each opens its part.
    fn rows(self: &Rc<Self>, app: &Rc<App>, into: &Group, rows: Vec<(gtk::Widget, Part)>) {
        let list = group::rows();
        rows.iter().for_each(|(w, _)| list.append(&group::row(w)));
        let app = Rc::downgrade(app);
        list.connect_row_activated(move |_, row| {
            if let (Some(app), Some((_, part))) = (app.upgrade(), rows.get(row.index().max(0) as usize)) {
                app.shell.controls.open(&app, part.clone());
            }
        });
        into.body.append(&list);
    }

    fn draw_list(self: &Rc<Self>, app: &Rc<App>, state: &Controls, waiting: usize) {
        // The keyboard stays on the row it is on.
        let at = super::group::focused(&self.list);
        self.list.clear();
        let value = |name: &str, value: &str| {
            let line = gtk::Box::builder().spacing(12).build();
            let l = label(name, &[]);
            l.set_hexpand(true);
            line.append(&l);
            line.append(&label(value, &["dim"]));
            line.upcast::<gtk::Widget>()
        };
        let tools = Group::new("Tools");
        self.rows(app, &tools, Tool::ALL.into_iter().map(|t| (value(t.label(), state.tool_line(t)), Part::Tool(t))).collect());
        self.list.append(&tools.root);
        let access = Group::new("Access");
        let line = hearth_core::controls::needs_you(waiting);
        let mut rows = vec![(value("Approvals", &line), Part::Approvals)];
        if app.features().connectors {
            rows.push((value("Connectors", ""), Part::Connectors));
        }
        self.rows(app, &access, rows);
        self.list.append(&access.root);

        let own = Group::new("Automations");
        let add = pill("New automation", false);
        self.press(&add, |me, app| me.open(app, Part::Automation(String::new())));
        own.at_end(&add);
        add.set_sensitive(state.automations.is_some());
        let rows: Vec<_> = state.automations.iter().flatten().map(|a| (self.automation_row(app, a), Part::Automation(a.id.clone()))).collect();
        match (&state.automations, rows.is_empty()) {
            (Some(_), true) => {
                let part = group::part();
                part.append(&label("No automations yet", &["dim"]));
                own.body.append(&part);
            }
            (_, false) => self.rows(app, &own, rows),
            _ => own.body.append(&self.again(if state.offline { Listed::Failed } else { Listed::Loading }, "", "Couldn’t load the automations")),
        }
        // What is listed is from before.
        if state.offline && state.automations.is_some() {
            own.body.append(&self.again(Listed::Failed, "", "Can’t reach the server"));
        }
        self.list.append(&own.root);
        if let Some(at) = at {
            super::group::focus(&self.list, at);
        }
    }

    fn automation_row(self: &Rc<Self>, app: &Rc<App>, a: &Automation) -> gtk::Widget {
        let words = column(2);
        words.set_hexpand(true);
        words.set_valign(gtk::Align::Center);
        let one = |text: &str, classes: &[&str]| gtk::Label::builder().label(text).xalign(0.0).ellipsize(pango::EllipsizeMode::End).css_classes(classes.iter().map(|c| c.to_string()).collect::<Vec<_>>()).build();
        words.append(&one(&a.name, if a.on && !a.done { &[] } else { &["dim"] }));
        let unsaved = self.plans.borrow().get(&a.id).is_some_and(Plan::dirty);
        words.append(&if unsaved { one("Not saved", &["small", "warning-text"]) } else { one(&a.when_line(), if a.failed { &["small", "error-text"] } else { &["small", "dim"] }) });
        let line = gtk::Box::builder().spacing(12).build();
        line.append(&words);
        if a.done {
            // It had its one time: there is nothing to switch.
            return line.upcast();
        }
        let on = named_switch(&a.name, a.on);
        let (app, a) = (Rc::downgrade(app), a.clone());
        on.connect_state_set(move |_, to| {
            if let Some(app) = app.upgrade() {
                app.switch_automation(&a, to);
            }
            glib::Propagation::Proceed
        });
        line.append(&on);
        line.upcast()
    }

    fn draw_tool(self: &Rc<Self>, state: &Controls, tool: Tool) {
        let body = self.body();
        let g = group::plain();
        let inside = column(0);
        inside.add_css_class("group-body");
        let on = named_switch("Allowed", state.allows(tool));
        on.set_sensitive(state.access.is_some());
        let me = Rc::downgrade(self);
        on.connect_state_set(move |_, to| {
            let app = me.upgrade().and_then(|me| me.app.borrow().upgrade());
            if let Some(app) = app {
                app.allow_tool(tool, to);
            }
            glib::Propagation::Proceed
        });
        inside.append(&setting("Allowed", &on));
        g.append(&inside);
        body.append(&g);
        if tool == Tool::Home {
            let g = Group::new("Connection");
            let (line, class) = state.home.as_ref().map_or((String::new(), "dim"), |h| (h.line(), if h.error.is_some() && !h.connected { "error-text" } else { "dim" }));
            let status = label(&line, &[class]);
            status.set_justify(gtk::Justification::Right);
            status.set_xalign(1.0);
            status.set_natural_wrap_mode(gtk::NaturalWrapMode::None);
            g.body.append(&setting("Status", &status));
            let open = gtk::Button::builder().child(&group::value_line("Address and token", "", &gtk::Label::new(None), false)).css_classes(["row"]).build();
            self.press(&open, |me, app| me.open(app, Part::Home));
            g.body.append(&open);
            body.append(&g.root);
        }
    }

    /// The place of a list that is not here; "Try again" reads the page again.
    fn again(self: &Rc<Self>, now: Listed, none: &str, failed: &str) -> gtk::Box {
        let me = Rc::downgrade(self);
        super::listed::no_rows(now, none, failed, move || {
            let Some(app) = me.upgrade().and_then(|me| me.app.borrow().upgrade()) else { return };
            app.with_controls(|c| (c.offline, c.answered_lost) = (false, false));
            app.draw_controls();
            app.request_controls();
        })
    }

    fn draw_home(self: &Rc<Self>, state: &Controls) {
        let body = self.body();
        let Some(home) = state.home.clone() else {
            let g = Group::new("Home Assistant");
            g.body.append(&self.again(if state.offline { Listed::Failed } else { Listed::Loading }, "", "Can’t reach the server"));
            body.append(&g.root);
            return;
        };
        let g = Group::new(&home.line());
        let url = gtk::Entry::builder().text(&home.url).placeholder_text("http://homeassistant.local:8123").hexpand(true).css_classes(["field"]).build();
        // Never shown, and not kept anywhere on this computer.
        let token = gtk::PasswordEntry::builder().placeholder_text("Long-lived access token").hexpand(true).css_classes(["field"]).build();
        g.body.append(&named("Address", &url));
        g.body.append(&named("Token", &token));
        let part = group::part();
        let row = buttons();
        let (connect, disconnect) = (pill(if self.busy.get() { "Checking" } else { "Connect" }, true), pill("Disconnect", false));
        disconnect.add_css_class("deletes");
        row.append(&connect);
        if home.connected || home.error.is_some() {
            row.append(&disconnect);
        }
        part.append(&row);
        part.append(&label("The token is sent to your server once. It is never shown again and never stored on this computer. The Allowed switch is separate.", &["small", "dim"]));
        g.body.append(&part);
        body.append(&g.root);

        let ready = {
            let (url, token, connect) = (url.downgrade(), token.downgrade(), connect.downgrade());
            let (me, home) = (Rc::downgrade(self), home.clone());
            move || {
                if let (Some(me), Some(url), Some(token), Some(connect)) = (me.upgrade(), url.upgrade(), token.upgrade(), connect.upgrade()) {
                    connect.set_sensitive(!me.busy.get() && home.can_connect(&url.text(), &token.text()));
                }
            }
        };
        ready();
        let ready2 = ready.clone();
        url.connect_changed(move |_| ready());
        token.connect_changed(move |_| ready2());
        let go = {
            let (url, token, connect) = (url.downgrade(), token.downgrade(), connect.downgrade());
            move |me: &Rc<ControlsPage>, app: &Rc<App>| {
                if let (Some(url), Some(token), Some(connect)) = (url.upgrade(), token.upgrade(), connect.upgrade()) {
                    if connect.is_sensitive() {
                        me.busy.set(true);
                        connect.set_sensitive(false);
                        connect.set_label("Checking");
                        app.connect_home(url.text().to_string(), token.text().to_string(), &connect);
                    }
                }
            }
        };
        self.press(&connect, go);
        let press = connect.downgrade();
        token.connect_activate(move |_| {
            if let Some(b) = press.upgrade() {
                b.emit_clicked();
            }
        });
        // Asked in the place of the button.
        self.press(&disconnect, move |me, _| {
            clear(&part);
            part.append(&label("Disconnect Home Assistant?", &["strong"]));
            part.append(&label("The server forgets the token. Reconnecting needs a new one.", &["dim"]));
            let (yes, no) = (pill("Disconnect", false), pill("Keep it", false));
            yes.add_css_class("deletes");
            asleep_at_first(&yes);
            me.press(&yes, |_, app| app.disconnect_home());
            me.press(&no, |me, app| me.open(app, Part::Home));
            let row = buttons();
            row.append(&yes);
            row.append(&no);
            part.append(&row);
            no.grab_focus();
        });
    }

    fn draw_approvals(self: &Rc<Self>, state: &Controls, waiting: &[(String, String)]) {
        // A list, as wide as the other lists.
        let body = self.body_of(WIDEST);
        let (now, offset) = super::shell::clock();
        // The chat, and its one or two lines.
        let waiting: Vec<_> = waiting.iter().map(|(id, title)| (id.clone(), title.clone(), String::new())).collect();
        let past: Vec<_> = state.answered.iter().flatten().map(|a| (a.chat.clone(), a.what.clone(), a.line(now, offset))).collect();
        for (name, rows) in [("Needs you", waiting), ("History", past)].into_iter().filter(|g| !g.1.is_empty()) {
            let g = Group::new(name);
            let list = group::rows();
            for (_, first, second) in &rows {
                let words = column(2);
                words.set_valign(gtk::Align::Center);
                words.append(&gtk::Label::builder().label(hearth_core::approval::visible(first)).xalign(0.0).ellipsize(pango::EllipsizeMode::End).build());
                if !second.is_empty() {
                    words.append(&label(second, &["small", "dim"]));
                }
                list.append(&group::row(&words));
            }
            let me = Rc::downgrade(self);
            list.connect_row_activated(move |_, row| {
                let app = me.upgrade().and_then(|me| me.app.borrow().upgrade());
                if let (Some(app), Some((chat, ..))) = (app, rows.get(row.index().max(0) as usize)) {
                    if !chat.is_empty() {
                        app.open_chat(chat, true);
                    }
                }
            });
            g.body.append(&list);
            body.append(&g.root);
        }
        let now = match &state.answered {
            Some(_) => Listed::Ready,
            None if state.answered_lost => Listed::Failed,
            None => Listed::Loading,
        };
        // Beside what waits it is only said when the past answers are missing.
        if body.first_child().is_none() || now == Listed::Failed {
            let g = Group::new("History");
            g.body.append(&self.again(now, "Nothing yet", "Couldn’t load the past approvals"));
            body.append(&g.root);
        }
    }

    fn with_plan<R>(&self, f: impl FnOnce(&mut Plan) -> R) -> Option<R> {
        let Part::Automation(id) = self.part() else { return None };
        self.plans.borrow_mut().get_mut(&id).map(f)
    }

    /// The automation being edited (dev walk).
    pub fn plan(&self) -> Option<Plan> {
        self.with_plan(|p| p.clone())
    }

    fn draw_editor(self: &Rc<Self>, state: &Controls, id: &str) {
        let known = state.find(id);
        if !id.is_empty() && known.is_none() {
            self.body().append(&label("Not found", &["dim"]));
            return;
        }
        {
            let mut plans = self.plans.borrow_mut();
            if !plans.get(id).is_some_and(|p| p.dirty() || p.saving) {
                plans.insert(id.to_owned(), known.map_or_else(Plan::new, Plan::open));
            }
        }
        let body = self.body();
        let top = group::standing();
        body.append(&top);
        let g = group::plain();
        let inside = column(0);
        inside.add_css_class("group-body");
        g.append(&inside);
        body.append(&g);

        let on = named_switch("On", false);
        let (once, remind, done) = known.as_ref().map_or((false, false, false), |a| (a.once.is_some(), a.remind, a.done));
        if !done {
            inside.append(&setting("On", &on));
        }
        let entry = |hint: &str| gtk::Entry::builder().placeholder_text(hint).hexpand(true).css_classes(["field"]).build();
        let name = entry("");
        inside.append(&named("Name", &name));

        let when = group::part();
        when.append(&label("When", &["field-label"]));
        let other_times = label("", &[]);
        when.append(&other_times);
        let often = buttons();
        let (every_day, weekdays) = (chip("Every day"), chip("Weekdays"));
        often.append(&every_day);
        often.append(&weekdays);
        when.append(&often);
        let days: Vec<_> = DAYS
            .iter()
            .map(|d| {
                let b = gtk::Button::builder().label(&d[..3]).tooltip_text(*d).css_classes(["chip"]).build();
                b.update_property(&[gtk::accessible::Property::Label(d)]);
                b
            })
            .collect();
        let row = buttons();
        days.iter().for_each(|b| row.append(b));
        when.append(&row);
        let time = entry("8:00 AM");
        time.set_hexpand(false);
        time.set_halign(gtk::Align::Start);
        time.set_width_chars(10);
        time.update_property(&[gtk::accessible::Property::Label("Time")]);
        when.append(&time);
        // One that runs once: the server says when, and there are no days to choose.
        [often.upcast_ref::<gtk::Widget>(), row.upcast_ref(), time.upcast_ref()].into_iter().for_each(|w| w.set_visible(!once));
        inside.append(&when);

        let tell = group::part();
        tell.append(&label("Tell me", &["field-label"]));
        let (always, problems) = (chip("Always"), chip("Only if something is wrong"));
        let row = buttons();
        row.append(&always);
        row.append(&problems);
        tell.append(&row);
        tell.set_visible(!remind);
        inside.append(&tell);
        let prompt = text_box(true);
        prompt.set_size_request(-1, 140);
        inside.append(&named(if remind { "Says" } else { "What" }, &prompt));

        let (save, discard, remove) = (pill("Save", true), pill("Discard", false), pill("Remove", false));
        remove.add_css_class("deletes");
        let row = buttons();
        row.append(&save);
        row.append(&discard);
        let chat = pill("Open chat", false);
        if known.is_some() {
            let run = pill("Run now", false);
            self.press(&run, |me, app| {
                if let Some(a) = me.with_plan(|p| p.was.clone()).flatten() {
                    app.run_automation(&a);
                }
            });
            asleep_at_first(&run);
            row.append(&run);
            self.press(&chat, |me, app| {
                let known = me.with_plan(|p| p.was.clone()).flatten();
                if let Some(chat) = known.and_then(|a| app.with_controls(|c| c.find(&a.id).and_then(|a| a.chat.clone())).flatten()) {
                    app.open_chat(&chat, true);
                }
            });
            row.append(&chat);
            row.append(&remove);
        }
        for side in [gtk::Widget::set_margin_start, gtk::Widget::set_margin_end, gtk::Widget::set_margin_top, gtk::Widget::set_margin_bottom] {
            side(row.upcast_ref(), 16);
        }
        self.one.append(&adw::Clamp::builder().unit(adw::LengthUnit::Px).maximum_size(READS).tightening_threshold(READS).child(&row).build());

        let change = |f: fn(&mut Plan)| {
            let me = Rc::downgrade(self);
            move |_: &gtk::Button| {
                if let Some(me) = me.upgrade() {
                    me.with_plan(f);
                    me.draw_plan();
                }
            }
        };
        every_day.connect_clicked(change(|p| p.set_days(EVERY_DAY)));
        weekdays.connect_clicked(change(|p| p.set_days(WEEKDAYS)));
        always.connect_clicked(change(|p| p.now.only_problems = false));
        problems.connect_clicked(change(|p| p.now.only_problems = true));
        for (i, b) in days.iter().enumerate() {
            self.press(b, move |me, _| {
                me.with_plan(|p| {
                    let mut days = p.days();
                    days[i] = !days[i];
                    p.set_days(days);
                });
                me.draw_plan();
            });
        }
        let typed = |f: fn(&mut Plan, &str)| {
            let me = Rc::downgrade(self);
            move |text: &str| {
                let Some(me) = me.upgrade().filter(|me| !me.setting.get()) else { return };
                me.with_plan(|p| {
                    f(p, text);
                    p.problem = None;
                });
                me.draw_plan();
            }
        };
        let f = typed(|p, t| t.clone_into(&mut p.now.name));
        name.connect_changed(move |e| f(&e.text()));
        let f = typed(Plan::set_time);
        time.connect_changed(move |e| f(&e.text()));
        let f = typed(|p, t| t.clone_into(&mut p.now.prompt));
        prompt.buffer().connect_changed(move |b| f(&b.text(&b.start_iter(), &b.end_iter(), true)));
        let me = Rc::downgrade(self);
        on.connect_active_notify(move |s| {
            if let Some(me) = me.upgrade().filter(|me| !me.setting.get()) {
                me.with_plan(|p| p.now.on = s.is_active());
                me.draw_plan();
            }
        });
        self.press(&save, |me, app| me.save_now(app));
        self.press(&discard, |me, app| {
            let new = me.with_plan(|p| {
                *p = p.was.as_ref().map_or_else(Plan::new, Plan::open);
                p.was.is_none()
            });
            if new == Some(true) {
                me.leave();
            } else {
                me.open(app, me.part());
            }
        });
        self.press(&remove, |me, _| me.ask_remove());
        self.editor.replace(Some(Rc::new(Editor { top, name, on, other_times, every_day, weekdays, days, time, always, problems, prompt, save, discard, remove, chat })));
        self.draw_plan();
    }

    fn draw_plan(self: &Rc<Self>) {
        let (Some(p), Some(e)) = (self.plan(), self.editor.borrow().clone()) else { return };
        self.setting.set(true);
        for (entry, text) in [(&e.name, &p.now.name), (&e.time, &p.time)] {
            if entry.text() != *text {
                entry.set_text(text);
            }
        }
        let b = e.prompt.buffer();
        if b.text(&b.start_iter(), &b.end_iter(), true) != p.now.prompt {
            b.set_text(&p.now.prompt);
        }
        e.on.set_active(p.now.on);
        self.setting.set(false);
        let days = p.days();
        let other = !days.contains(&true);
        e.other_times.set_visible(other);
        e.other_times.set_label(&p.now.when);
        pressed(&e.every_day, days == EVERY_DAY);
        pressed(&e.weekdays, days == WEEKDAYS);
        e.days.iter().zip(days).for_each(|(b, on)| pressed(b, on));
        pressed(&e.always, !p.now.only_problems);
        pressed(&e.problems, p.now.only_problems);
        e.save.set_label(if p.saving { "Saving" } else { "Save" });
        e.save.set_sensitive(p.dirty() && !p.saving);
        e.discard.set_visible(p.dirty() && !p.saving);
        e.remove.set_sensitive(!p.saving);
        clear(&e.top);
        if let Some(why) = &p.problem {
            e.top.append(&label(why, &["error-text"]));
        }
        e.top.set_visible(p.problem.is_some());
    }

    fn ask_remove(self: &Rc<Self>) {
        let (Some(was), Some(e)) = (self.plan().and_then(|p| p.was), self.editor.borrow().clone()) else { return };
        clear(&e.top);
        e.top.set_visible(true);
        e.remove.set_sensitive(false);
        e.top.append(&label(&format!("Remove {}?", was.name), &["strong"]));
        e.top.append(&label("The automation is deleted.", &["dim"]));
        let (yes, no) = (pill("Remove", false), pill("Keep it", false));
        yes.add_css_class("deletes");
        asleep_at_first(&yes);
        self.press(&yes, move |_, app| app.remove_automation(&was));
        self.press(&no, |me, _| me.draw_plan());
        let row = buttons();
        row.append(&yes);
        row.append(&no);
        e.top.append(&row);
        no.grab_focus();
    }

    fn save_now(self: &Rc<Self>, app: &Rc<App>) {
        let Part::Automation(id) = self.part() else { return };
        let asked = self.with_plan(|p| p.save().map(|now| (now, p.was.clone()))).flatten();
        self.draw_plan();
        let Some((now, was)) = asked else { return };
        let me = self.clone();
        app.ask_controls(
            async move |api, profile| match &was {
                Some(was) => api.change_automation(&profile, &now, was).await,
                None => api.create_automation(&profile, &now).await,
            },
            move |app, done| {
                let shown = me.part() == Part::Automation(id.clone());
                match done {
                    Ok(a) => {
                        me.plans.borrow_mut().remove(&id);
                        app.with_controls(|c| c.saved(a));
                        if shown {
                            me.leave();
                        }
                        app.draw_controls();
                    }
                    Err(e) => {
                        if let Some(p) = me.plans.borrow_mut().get_mut(&id) {
                            p.saving = false;
                            p.problem = Some(brain::problem(&e));
                        }
                        if shown {
                            me.draw_plan();
                        }
                    }
                }
            },
        );
    }

    /// Dev walk: what the line at the bottom says.
    pub fn said(&self) -> Option<String> {
        self.note.is_visible().then(|| self.note.label().to_string())
    }

    /// Dev walk: types into the automation that is open.
    pub fn type_plan(&self, name: &str, time: &str, prompt: &str) {
        let e = self.editor.borrow().clone();
        if let Some(e) = e {
            e.name.set_text(name);
            e.time.set_text(time);
            e.prompt.buffer().set_text(prompt);
        }
    }
}

impl App {
    fn with_controls<T>(&self, f: impl FnOnce(&mut Controls) -> T) -> Option<T> {
        self.session.borrow_mut().as_mut().map(|s| f(&mut s.controls))
    }

    pub fn show_controls(self: &Rc<Self>) {
        if self.session.borrow().is_none() {
            return;
        }
        self.end_search();
        self.set_view(View::Controls);
        self.show_chats();
        self.shell.close_drawer();
        // "Controls" is the list, also from inside one of its parts.
        let page = &self.shell.controls;
        page.editor.replace(None);
        page.connectors.forget();
        page.connectors.leads_to_chat();
        page.open(self, Part::List);
        page.list.child_focus(gtk::DirectionType::TabForward);
        self.request_controls();
    }

    pub(super) fn draw_controls(self: &Rc<Self>) {
        let state = self.session.borrow().as_ref().filter(|s| s.view == View::Controls).map(|s| {
            let waiting = s.chats.iter().filter(|c| mark_of(c, &s.statuses) == Mark::NeedsYou).map(|c| (c.id.clone(), c.display_title())).collect();
            (s.controls.clone(), waiting)
        });
        if let Some((state, waiting)) = state {
            self.shell.controls.show(self, &state, waiting);
        }
    }

    /// Another profile, or none: nothing of the last one stays.
    pub(super) fn forget_controls(&self) {
        let page = &self.shell.controls;
        page.part.replace(Part::List);
        page.connectors.forget();
        page.plans.borrow_mut().clear();
        page.editor.replace(None);
        page.drawn.replace(None);
        page.busy.set(false);
        page.list.clear();
        clear(&page.one);
    }

    /// Asks the server, and hands the answer over if it is still about this profile.
    fn ask_controls<T: Send + 'static, F: std::future::Future<Output = Result<T, ApiError>> + Send + 'static>(
        self: &Rc<Self>,
        ask: impl FnOnce(hearth_core::api::Api, String) -> F + Send + 'static,
        then: impl FnOnce(&Rc<App>, Result<T, ApiError>) + 'static,
    ) {
        let Some((api, profile, _)) = self.place() else { return };
        let (app, generation) = (self.clone(), self.generation());
        glib::spawn_future_local(async move {
            let done = rt::net(ask(api, profile.clone())).await;
            if app.generation() == generation && app.shows_profile(&profile) {
                then(&app, done);
            }
        });
    }

    pub(super) fn request_controls(self: &Rc<Self>) {
        self.shell.controls.connectors.read(self, &self.shell.controls.part());
        self.ask_controls(
            |api, profile| async move { Ok(tokio::join!(async { tokio::try_join!(api.access(), api.automations(&profile)) }, api.answered(&profile))) },
            |app, got| {
                let Ok((page, answered)) = got else { return };
                app.with_controls(|c| {
                    c.offline = page.is_err();
                    if let Ok((access, automations)) = page {
                        (c.access, c.automations) = (Some(access), Some(automations));
                    }
                    c.answered_lost = answered.is_err();
                    c.answered = answered.ok().or(c.answered.take());
                });
                app.draw_controls();
            },
        );
        // The server asks Home Assistant itself for this, which can take a while.
        self.ask_controls(
            |api, _| async move { api.home().await },
            |app, got| {
                if let Ok(home) = got {
                    app.with_controls(|c| c.home = Some(home));
                    app.draw_controls();
                }
            },
        );
    }

    /// One short line, for a moment.
    pub(super) fn controls_say(self: &Rc<Self>, what: &str) {
        self.with_controls(|c| c.note = Some(what.to_owned()));
        self.draw_controls();
        let (weak, what) = (Rc::downgrade(self), what.to_owned());
        glib::timeout_add_local_once(std::time::Duration::from_secs(4), move || {
            let Some(app) = weak.upgrade() else { return };
            app.with_controls(|c| c.note.take_if(|n| *n == what));
            app.draw_controls();
        });
    }

    /// Says why it didn't work, and puts the switches back to what the server has.
    fn controls_refused(self: &Rc<Self>, e: &ApiError) {
        self.shell.controls.drawn.replace(None);
        self.controls_say(&brain::problem(e));
    }

    fn allow_tool(self: &Rc<Self>, tool: Tool, on: bool) {
        self.ask_controls(
            move |api, _| async move { api.set_access(tool.key(), on).await },
            |app, done| match done {
                Ok(access) => {
                    app.with_controls(|c| c.access = Some(access));
                    app.draw_controls();
                }
                Err(e) => app.controls_refused(&e),
            },
        );
    }

    fn switch_automation(self: &Rc<Self>, a: &Automation, on: bool) {
        let (was, now) = (a.clone(), Automation { on, ..a.clone() });
        self.ask_controls(
            |api, profile| async move { api.change_automation(&profile, &now, &was).await },
            |app, done| match done {
                Ok(a) => {
                    app.with_controls(|c| c.saved(a));
                    app.draw_controls();
                }
                Err(e) => app.controls_refused(&e),
            },
        );
    }

    fn run_automation(self: &Rc<Self>, a: &Automation) {
        let id = a.id.clone();
        self.controls_say("Running");
        self.ask_controls(
            |api, profile| async move { api.run_automation(&profile, &id).await },
            |app, done| match done {
                Ok(_) => {
                    app.controls_say("Started");
                    app.request_controls();
                }
                Err(e) => app.controls_say(&brain::problem(&e)),
            },
        );
    }

    fn remove_automation(self: &Rc<Self>, a: &Automation) {
        let (id, gone) = (a.id.clone(), a.id.clone());
        self.ask_controls(
            |api, profile| async move { api.delete_from_brain(&profile, "automations", &id).await },
            move |app, done| match done {
                Ok(()) => {
                    let page = &app.shell.controls;
                    page.plans.borrow_mut().remove(&gone);
                    app.with_controls(|c| c.automations.iter_mut().for_each(|l| l.retain(|a| a.id != gone)));
                    if page.part() == Part::Automation(gone) {
                        page.leave();
                    }
                    app.draw_controls();
                }
                Err(e) => app.controls_say(&brain::problem(&e)),
            },
        );
    }

    fn connect_home(self: &Rc<Self>, url: String, token: String, button: &gtk::Button) {
        let button = button.downgrade();
        self.ask_controls(
            |api, _| async move { api.connect_home(&url, &token).await },
            move |app, done| {
                app.shell.controls.busy.set(false);
                match done {
                    Ok(home) => app.home_is(home),
                    Err(e) => {
                        // What was typed stays, to correct it.
                        if let Some(b) = button.upgrade() {
                            b.set_label("Connect");
                            b.set_sensitive(true);
                        }
                        app.controls_say(&brain::problem(&e));
                    }
                }
            },
        );
    }

    fn disconnect_home(self: &Rc<Self>) {
        self.ask_controls(
            |api, _| async move { api.disconnect_home().await },
            |app, done| match done {
                Ok(home) => app.home_is(home),
                Err(e) => app.controls_refused(&e),
            },
        );
    }

    fn home_is(self: &Rc<Self>, home: Home) {
        self.with_controls(|c| c.home = Some(home));
        self.shell.controls.drawn.replace(None);
        if self.shell.controls.part() == Part::Home {
            self.shell.controls.leave();
        }
        self.draw_controls();
    }
}
