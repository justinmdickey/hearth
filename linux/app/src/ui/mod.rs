//! The window. `App` holds the two screens (first connection, the shell) and the live session.
//!
//! The UI layer is thin on purpose: every decision (what a chat shows, what happens to a
//! message, what the box holds) is made in `hearth-core` and arrives here as a ready
//! [`ChatView`](hearth_core::chat::ChatView); the files in this folder only turn it into widgets.

mod again;
mod agents_page;
mod aloud;
mod aloud_page;
mod aside;
mod ask;
mod attach;
mod auto_ship;
mod blocked;
mod blocks;
mod brain;
mod chat_cards;
mod chat_menu;
mod chat_pane;
mod columns;
mod commands;
mod connect;
mod connectors_page;
mod controls;
mod deleted_chats;
pub(crate) mod devshot;
mod dictate;
mod diff_view;
mod files;
mod find;
mod group;
mod handoff;
mod home;
mod icons;
mod inbox;
mod layouts;
mod links;
mod listed;
mod live;
mod new_project;
mod notes;
mod panel;
mod picture;
mod profiles_page;
mod project_cards;
mod project_pick;
mod projects;
mod questions;
mod queue_row;
mod reminders;
mod rich;
mod rich_act;
mod rich_answer;
mod rich_chart;
mod rich_draw;
mod rich_layout;
mod rich_media;
mod rich_page;
mod rich_pick;
mod rich_pieces;
mod rich_rows;
mod rich_sheet;
mod rich_soft;
mod rich_zoom;
mod rubber;
pub mod scale;
mod settings_page;
mod shell;
mod speech_page;
mod steps;
mod text;
mod update;
mod usage;
mod work;

use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use std::rc::Rc;

use adw::prelude::*;
use gtk::{gdk, glib};

use hearth_core::api::{apply_chat_change, Api, ChatSummary, ModelInfo, Profile};
use hearth_core::cache::Cache;
use hearth_core::chat::ChatOptions;
use hearth_core::draft::Drafts;
use hearth_core::hub::Hub;
use hearth_core::json::JsonExt;
use hearth_core::link::{Link, LinkOptions, LinkState, StopReason};
use hearth_core::listed::Listed;
use hearth_core::projects::{Features, Projects, Pushed, ShipRun};
use hearth_core::rich_store::RichStore;
use hearth_core::secrets::{self, KeyringProblem};
use hearth_core::wire::Push;
use hearth_core::ServerUrl;

use crate::settings::Settings;
use crate::{rt, style};

thread_local! {
    static STYLE: gtk::CssProvider = gtk::CssProvider::new();
}

/// Dev only: `HEARTH_THEME=light|dark|system` overrides the saved theme (screenshots).
fn theme_override() -> Option<String> {
    std::env::var("HEARTH_THEME").ok().filter(|t| !t.is_empty())
}

thread_local! {
    /// With a pretend server (dev) nothing is read from or written to the person's own settings
    /// file: the settings live here for the run.
    static DEV_SETTINGS: RefCell<Option<Settings>> = const { RefCell::new(None) };
}

/// Draws the app in these settings; the theme and the accent of the layout in use come first.
fn apply_theme(settings: &Settings) {
    let mut effective = settings.clone();
    effective.accent = effective.effective_accent().to_owned();
    let settings = &layouts::in_use(&effective);
    let sm = adw::StyleManager::default();
    sm.set_color_scheme(match settings.theme.as_str() {
        "light" => adw::ColorScheme::ForceLight,
        "system" => adw::ColorScheme::Default,
        _ => adw::ColorScheme::ForceDark,
    });
    let dark = settings.dark(sm.is_dark());
    scale::set(settings.size);
    STYLE.with(|p| p.load_from_string(&style::css(dark, &settings.accent, scale::factor())));
    rich_draw::recolor(dark, &settings.accent);
    rich_page::recolor(dark, &settings.accent);
}

fn current_settings() -> Settings {
    if let Some(s) = DEV_SETTINGS.with(|d| d.borrow().clone()) {
        return s;
    }
    let mut s = Settings::load();
    if let Some(t) = theme_override() {
        s.theme = t;
    }
    s
}

/// Loads the stylesheet, the theme and the size. Called once at startup, before any window.
pub fn setup_style() {
    apply_theme(&current_settings());
    if let Some(display) = gdk::Display::default() {
        let provider = STYLE.with(|p| p.clone());
        gtk::style_context_add_provider_for_display(&display, &provider, gtk::STYLE_PROVIDER_PRIORITY_APPLICATION);
    }
    // "System" follows the desktop when it flips.
    adw::StyleManager::default().connect_dark_notify(|_| apply_theme(&current_settings()));
    // The desktop's own text scaling counts too, also when it changes.
    if let Some(gtk) = gtk::Settings::default() {
        gtk.connect_gtk_xft_dpi_notify(|_| apply_theme(&current_settings()));
    }
}

/// A connection to one server and what is known about it.
pub struct Session {
    pub server: ServerUrl,
    pub api: Api,
    pub link: Link,
    pub profile: String,
    pub profiles: Vec<Profile>,
    pub chats: Vec<ChatSummary>,
    pub open_id: Option<String>,
    /// The new chat made here last, while nothing was sent in it.
    pub fresh: Option<hearth_core::new_chat::Fresh>,
    /// The chat that was deleted last, for its Undo.
    pub deleted: Option<hearth_core::delete_chat::Deleted>,
    /// Which chats left the lists while those were on their way.
    pub left: hearth_core::delete_chat::Left,
    /// What was shown instead of the chat that was deleted while it was open: Undo opens that
    /// chat again only from there.
    pub left_to: Option<(View, Option<String>)>,
    /// The session the open chat is attached to. A chat can move to another one.
    pub open_session: Option<String>,
    /// The chat tasks of this connection: they outlive the pane's interest in them while
    /// messages are unanswered.
    pub hub: Hub,
    /// The newest status heard for each chat (`sessions.status`).
    pub statuses: HashMap<String, String>,
    /// What the server can do with projects; all off for a server from before them.
    pub features: Features,
    pub projects: Projects,
    pub view: View,
    /// The chats the open project's page came with; the chat list keeps them fresh.
    page_chats: Vec<ChatSummary>,
    /// Which of the lists are here: an empty one says nothing before that.
    pub listed: hearth_core::listed::Lists,
    /// The model providers' names, by id.
    pub providers: HashMap<String, String>,
    /// The archived projects of this profile, once read.
    pub archived: Option<Vec<hearth_core::projects::Project>>,
    /// The projects the side list showed when it was last drawn: the open one keeps its row.
    side_shown: Vec<String>,
    pub inbox: hearth_core::inbox::Inbox,
    /// The questions that wait, of every profile.
    pub questions: hearth_core::questions::Questions,
    /// The reminders that wait, of every profile.
    pub reminders: hearth_core::reminders::Reminders,
    pub files: hearth_core::files::Files,
    pub brain: hearth_core::brain::Brain,
    pub controls: hearth_core::controls::Controls,
    /// Chats of this profile with a message that was not sent: id and title.
    pub not_sent: Vec<(String, String)>,
    /// The questions a notification was shown for.
    said: hearth_core::notify::Said,
}

/// What the content beside the list shows.
#[derive(Clone, Debug, PartialEq, Default)]
pub enum View {
    #[default]
    Chat,
    Inbox,
    Files,
    Brain,
    Controls,
    Project(String),
    AllProjects,
    /// Looking for a repo to make a project of.
    AddRepo,
    /// Making the open chat a project.
    MakeProject,
    /// A project's AGENTS.md.
    Agents(String),
    /// The instructions of a profile.
    Instructions,
}

/// A callback a widget is given after it is built.
pub(crate) type Callback<T> = RefCell<Option<Box<dyn Fn(T)>>>;

pub struct App {
    pub window: adw::ApplicationWindow,
    /// The size just picked, shown for a moment.
    pub size_note: gtk::Label,
    size_serial: Cell<u64>,
    stack: gtk::Stack,
    pub connect: connect::ConnectPage,
    pub shell: shell::Shell,
    pub settings: settings_page::SettingsPage,
    pub session: RefCell<Option<Session>>,
    /// Counts sessions, so tasks of an old one stop.
    generation: Cell<u64>,
    /// Counts searches, so only the newest answer is drawn.
    search_serial: Cell<u64>,
    refreshing: Cell<bool>,
    /// Dev walk only: behave as if the system had no keyring.
    pub no_keyring: Cell<bool>,
    refresh_again: Cell<bool>,
    /// Dev only: a server and token from the environment (a pretend server); the keyring and
    /// the saved-copy folder are left alone.
    pub dev: Option<(String, String)>,
    /// The notifications that are up, and whether each offers Deny.
    notes: RefCell<Vec<(hearth_core::notify::Note, bool)>>,
    /// Dev walk: notifications are kept here only and never handed to a desktop.
    quiet_notes: bool,
    /// Dev walk: a headless window is never "in front"; the walk says when it is looked at.
    pub pretend_active: Cell<Option<bool>>,
    /// Sessions seen working, so only a run that ended here is said as finished.
    was_running: RefCell<std::collections::HashSet<String>>,
    /// Dev walk: the minute of the day to take for quiet hours.
    pub pretend_minute: Cell<Option<u32>>,
    update: update::Update,
    update_state: RefCell<update::UpState>,
    /// When the last check said "up to date", ms.
    update_checked: Cell<Option<i64>>,
    /// What the server last refused about a project, by project: said on its page.
    project_notes: RefCell<HashMap<String, String>>,
    /// Projects whose GitHub repo could not be made with them, and what was said.
    repo_failed: RefCell<HashMap<String, String>>,
    /// A look at the Inbox is due; how many were asked for, and which answer is drawn.
    inbox_queued: Cell<bool>,
    inbox_asked: Cell<u64>,
    inbox_drawn: Cell<u64>,
    inbox_ticks: Cell<bool>,
    /// Which chats are to be asked for questions, and the questions told of already.
    questions_due: RefCell<questions::Due>,
    /// A new chat is being made on the server.
    making_chat: Cell<bool>,
    /// "Chat deleted", with Undo, over every page.
    pub chat_gone: chat_menu::UndoBar,
    chat_gone_serial: Cell<u64>,
    /// How the assistant laid out Home and the side menu, for the profile on screen.
    pub layouts: RefCell<hearth_core::layout::Layouts>,
    /// The layout that Undo brings back, while the line says the standard one is back.
    layout_undo: Cell<Option<i64>>,
    home_ticks: Cell<bool>,
    lives: live::Lives,
    pages: project_cards::Pages,
    chat_cards: chat_cards::ChatCards,
    questions_noted: RefCell<hearth_core::questions::Noted>,
    /// The same for reminders, how often their sound was played, and what plays it.
    reminders_due: RefCell<reminders::Due>,
    reminders_noted: RefCell<hearth_core::questions::Noted>,
    pub chimes: Cell<u32>,
    chime: RefCell<Option<gtk::MediaFile>>,
    /// The same for the lists of pages and files, and the delete that waits for its Undo.
    files_queued: Cell<bool>,
    files_asked: Cell<u64>,
    files_held: Cell<u64>,
    /// Counts settles and snoozes, so that only the newest one's wait ends.
    held_serial: Cell<u64>,
}

fn dev_server() -> Option<(String, String)> {
    let server = std::env::var("HEARTH_DEV_SERVER").ok().filter(|s| !s.is_empty())?;
    Some((server, std::env::var("HEARTH_DEV_TOKEN").unwrap_or_default()))
}

/// The least width and height a page is laid out in, at any size.
pub const LEAST: (i32, i32) = (360, 400);

/// From this width inside, a project's work sits beside its chat: the side list (260), the chat
/// (340) and the work (320). A window of 1024 has it at the default size.
pub const ROOMY: i32 = 920;
/// From this width on something opened in a chat has a place beside it.
const WIDE: i32 = 1100;

pub fn activate(application: &adw::Application) {
    if let Some(w) = application.active_window() {
        return w.present();
    }
    let window = adw::ApplicationWindow::builder().application(application).title("Hearth").icon_name(crate::APP_ID).build();
    let (w, h) = first_size();
    window.set_default_size(w, h);
    if let Some((w, h)) = devshot::forced_size() {
        window.set_default_size(w, h);
    }
    let stack = gtk::Stack::new();
    stack.set_transition_type(gtk::StackTransitionType::Crossfade);
    // Everything lives in `bin`, at 100%: the breakpoints look at its width, and the least size
    // holds at every zoom. The scaler draws it larger or smaller.
    let bin = adw::BreakpointBin::builder().width_request(LEAST.0).height_request(LEAST.1).child(&stack).build();
    let size_note = gtk::Label::builder().halign(gtk::Align::Center).valign(gtk::Align::Center).can_target(false).visible(false).build();
    size_note.add_css_class("size-note");
    let over = gtk::Overlay::builder().child(&bin).build();
    over.add_overlay(&size_note);
    let chat_gone = chat_menu::UndoBar::new();
    over.add_overlay(&chat_gone.root);
    window.set_content(Some(&scale::scaled_window(&over)));

    let connect = connect::ConnectPage::new();
    let shell = shell::Shell::new(&bin);
    let settings = settings_page::SettingsPage::new();
    stack.add_named(&connect.root, Some("connect"));
    stack.add_named(&shell.root, Some("shell"));
    stack.add_named(&settings.root, Some("settings"));

    let app = Rc::new(App {
        window: window.clone(),
        stack,
        size_note,
        size_serial: Cell::new(0),
        connect,
        shell,
        settings,
        session: RefCell::new(None),
        generation: Cell::new(0),
        search_serial: Cell::new(0),
        refreshing: Cell::new(false),
        no_keyring: Cell::new(false),
        refresh_again: Cell::new(false),
        dev: dev_server(),
        notes: RefCell::new(Vec::new()),
        quiet_notes: devshot::headless(),
        pretend_active: Cell::new(None),
        was_running: RefCell::new(Default::default()),
        pretend_minute: Cell::new(None),
        update: update::Update::new(dev_server().is_some()),
        update_state: RefCell::new(update::UpState::Idle),
        update_checked: Cell::new(None),
        project_notes: Default::default(),
        repo_failed: Default::default(),
        inbox_queued: Cell::new(false),
        files_queued: Cell::new(false),
        files_asked: Cell::new(0),
        files_held: Cell::new(0),
        inbox_asked: Cell::new(0),
        inbox_drawn: Cell::new(0),
        inbox_ticks: Cell::new(false),
        questions_due: Default::default(),
        making_chat: Cell::new(false),
        chat_gone,
        chat_gone_serial: Cell::new(0),
        layouts: RefCell::default(),
        layout_undo: Cell::new(None),
        home_ticks: Cell::new(false),
        lives: Default::default(),
        pages: Default::default(),
        chat_cards: Default::default(),
        questions_noted: RefCell::new(App::open_noted(dev_server().is_some())),
        reminders_due: Default::default(),
        reminders_noted: RefCell::new(App::open_reminded(dev_server().is_some())),
        chimes: Cell::new(0),
        chime: Default::default(),
        held_serial: Cell::new(0),
    });
    notes::wire(&app, application);
    links::wire(&app);
    app.wire_layouts();
    app.wire_lives();
    app.wire_pages();
    app.wire_chat_cards();
    app.wire_handoff();
    app.wire_picker();
    app.wire_questions();
    app.wire_project_pick();
    app.wire_chat_menu();
    let back = Rc::downgrade(&app);
    app.shell.pane.back_button.connect_clicked(move |_| {
        back.upgrade().iter().for_each(|app| _ = app.back_to_project());
    });
    connect::wire(&app);
    shell::wire(&app);
    panel::wire(&app);
    // From `ROOMY` on a project's work sits beside its chat; under that it has a page of its own.
    let roomy = adw::Breakpoint::new(adw::BreakpointCondition::parse(&format!("min-width: {ROOMY}px")).expect("breakpoint"));
    let wide = adw::Breakpoint::new(adw::BreakpointCondition::parse(&format!("min-width: {WIDE}px")).expect("breakpoint"));
    bin.add_breakpoint(roomy.clone());
    // One at a time applies, the last one that fits: `wide` is `roomy` too.
    bin.add_breakpoint(wide.clone());
    let weak = Rc::downgrade(&app);
    bin.connect_current_breakpoint_notify(move |bin| {
        if let Some(app) = weak.upgrade() {
            let now = bin.current_breakpoint();
            app.shell.wide.set(now.as_ref() == Some(&wide));
            app.set_roomy(now.as_ref() == Some(&wide) || now.as_ref() == Some(&roomy));
        }
    });
    app.shell.pane.dictate.wire(&app);
    aloud::get().wire(&app);
    app.shell.pane.slash.wire(&app, &app.shell.pane, app.shell.pane.composer());
    app.settings.aloud.wire(&app);
    settings_page::wire(&app);
    app.set_update(app.update.first_state());
    if app.dev.is_some() {
        DEV_SETTINGS.with(|d| d.replace(Some(current_settings())));
    }
    shortcuts(&app);
    if app.dev.is_none() {
        files::clear_outside();
    }

    let weak = Rc::downgrade(&app);
    window.connect_close_request(move |_| {
        if let Some(app) = weak.upgrade() {
            app.shell.pane.keep_now(true);
            app.flush_inbox_last(true);
            app.flush_files_last(true);
        }
        glib::Propagation::Proceed
    });

    // A chat that waited unread behind another window or behind Settings is read when it is
    // looked at again.
    let weak = Rc::downgrade(&app);
    app.stack.connect_visible_child_notify(move |_| {
        // Later: whoever turned the page may still hold the session.
        let weak = weak.clone();
        glib::idle_add_local_once(move || weak.upgrade().into_iter().for_each(|app| app.read_open()));
    });
    let weak = Rc::downgrade(&app);
    window.connect_is_active_notify(move |_| weak.upgrade().into_iter().for_each(|app| app.read_open()));

    app.show_connect(None);
    app.start_quiet_checks();
    window.present();

    if devshot::start(&app) {
        return;
    }
    let app2 = app.clone();
    glib::spawn_future_local(async move { app2.resume().await });
}

/// The window's first size: the interface at its scale, within the screen.
fn first_size() -> (i32, i32) {
    let z = scale::factor();
    let screen = gdk::Display::default().and_then(|d| d.monitors().item(0)).and_downcast::<gdk::Monitor>().map(|m| m.geometry());
    let fit = |wanted: f64, screen: Option<i32>| ((wanted * z) as i32).min(screen.filter(|s| *s > 400).map_or(i32::MAX, |s| s * 9 / 10));
    (fit(1180.0, screen.map(|s| s.width())), fit(780.0, screen.map(|s| s.height())))
}

/// What a key pressed with Ctrl does to the size: larger, smaller, or back to the default.
pub fn size_key(key: gdk::Key) -> Option<SizeKey> {
    match key {
        gdk::Key::plus | gdk::Key::equal | gdk::Key::KP_Add => Some(SizeKey::Larger),
        gdk::Key::minus | gdk::Key::underscore | gdk::Key::KP_Subtract => Some(SizeKey::Smaller),
        gdk::Key::_0 | gdk::Key::KP_0 | gdk::Key::KP_Insert => Some(SizeKey::Default),
        _ => None,
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SizeKey {
    Larger,
    Smaller,
    Default,
}

/// What Esc does.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Esc {
    /// Nothing of ours: whatever has the keyboard (an open popover, a menu) gets the key.
    Leave,
    EndSearch,
    ClosePanel,
    Stop,
}

/// The panel at the right, for Esc.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Side {
    Closed,
    /// Beside the chat, with the keyboard elsewhere.
    Beside,
    /// It has the keyboard, or lies over the chat.
    First,
}

/// Esc closes the nearest thing first: an open popover, then the search, then the panel when the
/// person is in it. It stops a run only when the keyboard is in the message box or the
/// conversation, never from elsewhere; with nothing to stop it closes the panel beside the chat.
pub fn escape_does(in_popover: bool, searching: bool, panel: Side, in_chat: bool, running: bool) -> Esc {
    if in_popover {
        Esc::Leave
    } else if searching {
        Esc::EndSearch
    } else if panel == Side::First {
        Esc::ClosePanel
    } else if in_chat && running {
        Esc::Stop
    } else if panel == Side::Beside {
        Esc::ClosePanel
    } else {
        Esc::Leave
    }
}

fn shortcuts(app: &Rc<App>) {
    let keys = gtk::EventControllerKey::new();
    keys.set_propagation_phase(gtk::PropagationPhase::Capture);
    let app2 = app.clone();
    keys.connect_key_pressed(move |_, key, _, mods| {
        let ctrl = mods.contains(gdk::ModifierType::CONTROL_MASK);
        if let Some(size) = size_key(key).filter(|_| ctrl && !mods.contains(gdk::ModifierType::ALT_MASK)) {
            app2.change_size(size);
            return glib::Propagation::Stop;
        }
        if text::key(&app2.window, &app2.shell.pane.picks, key, mods) {
            return glib::Propagation::Stop;
        }
        if key == gdk::Key::Left && mods.contains(gdk::ModifierType::ALT_MASK) && !ctrl && !app2.settings_open() && !app2.in_popover() && app2.back_to_project() {
            return glib::Propagation::Stop;
        }
        if app2.settings_open() {
            return match key {
                gdk::Key::Escape => {
                    app2.settings_back();
                    glib::Propagation::Stop
                }
                gdk::Key::q if ctrl => {
                    app2.window.close();
                    glib::Propagation::Stop
                }
                _ => glib::Propagation::Proceed,
            };
        }
        match key {
            gdk::Key::comma if ctrl => app2.open_settings(),
            gdk::Key::n if ctrl => app2.new_chat(),
            gdk::Key::m if ctrl => app2.shell.pane.open_picker(),
            gdk::Key::k if ctrl => app2.toggle_search(),
            gdk::Key::i if ctrl => app2.show_inbox(),
            gdk::Key::j if ctrl && app2.in_chat_view() => app2.shell.pane.toggle_newest_steps(),
            gdk::Key::w if ctrl && panel::get().is_some_and(|p| p.has_focus()) => panel::get().iter().for_each(|p| p.close_shown()),
            gdk::Key::z if ctrl && (app2.undo_put_away() || app2.undo_delete() || app2.undo_forget() || app2.undo_chat_delete()) => {}
            gdk::Key::q if ctrl => app2.window.close(),
            gdk::Key::d if ctrl && app2.shell.pane.input.is_mapped() => app2.shell.pane.dictate.toggle(&app2.shell.pane),
            gdk::Key::f | gdk::Key::F if ctrl && app2.in_chat_view() && !app2.in_popover() => app2.shell.pane.find.begin(&app2.shell.pane),
            gdk::Key::g | gdk::Key::G if ctrl && app2.in_chat_view() && !app2.in_popover() => {
                app2.shell.pane.find.next(&app2.shell.pane, !mods.contains(gdk::ModifierType::SHIFT_MASK));
            }
            gdk::Key::Escape if app2.shell.pane.find.has_focus() => app2.shell.pane.find.close(&app2.shell.pane),
            gdk::Key::Escape if !app2.in_popover() && app2.shell.pane.slash.key(&app2.shell.pane, key) => {}
            gdk::Key::Escape if !app2.in_popover() && app2.shell.pane.dictate.escape(&app2.shell.pane) => {}
            gdk::Key::Escape if !app2.in_popover() && app2.shell.pane.redo.escape(&app2.shell.pane) => {}
            gdk::Key::Escape if !app2.in_popover() && app2.in_chat_view() && !app2.shell.searching() && app2.shell.pane.find.is_open() => app2.shell.pane.find.close(&app2.shell.pane),
            gdk::Key::Escape => match app2.escape() {
                Esc::Leave if !app2.in_popover() && app2.shows(&View::Files) && app2.shell.files.leave_item() => {}
                Esc::Leave if !app2.in_popover() && app2.shows(&View::Brain) && app2.shell.brain.leave() => {}
                Esc::Leave if !app2.in_popover() && app2.shows(&View::Controls) && app2.shell.controls.leave() => {}
                Esc::Leave => return glib::Propagation::Proceed,
                Esc::EndSearch => app2.end_search(),
                Esc::ClosePanel => panel::get().iter().for_each(|p| p.close_all()),
                Esc::Stop => app2.shell.pane.stop(),
            },
            _ => return glib::Propagation::Proceed,
        }
        glib::Propagation::Stop
    });
    app.window.add_controller(keys);
    let pane = Rc::downgrade(&app.shell.pane);
    text::watch(&app.window, app.shell.pane.page(), &app.shell.pane.picks, move || {
        if let Some(pane) = pane.upgrade() {
            pane.focus();
        }
    });

    // Ctrl and the wheel: a step for each notch, or for as much of a touchpad's movement.
    let wheel = gtk::EventControllerScroll::new(gtk::EventControllerScrollFlags::VERTICAL);
    wheel.set_propagation_phase(gtk::PropagationPhase::Capture);
    let (app2, moved) = (app.clone(), Cell::new(0.0f64));
    wheel.connect_scroll(move |wheel, _, dy| {
        if !wheel.current_event_state().contains(gdk::ModifierType::CONTROL_MASK) || rich_zoom::takes_wheel() {
            moved.set(0.0);
            return glib::Propagation::Proceed;
        }
        let notch = if wheel.unit() == gdk::ScrollUnit::Surface { 40.0 } else { 1.0 };
        moved.set(moved.get() + dy / notch);
        if moved.get().abs() >= 1.0 {
            app2.change_size(if moved.get() < 0.0 { SizeKey::Larger } else { SizeKey::Smaller });
            moved.set(0.0);
        }
        glib::Propagation::Stop
    });
    app.window.add_controller(wheel);
}

impl App {
    fn in_popover(&self) -> bool {
        let focus = gtk::prelude::RootExt::focus(&self.window);
        focus.as_ref().is_some_and(|f| f.ancestor(gtk::Popover::static_type()).is_some()) || self.shell.pane.picker_open()
    }

    /// What Esc does right now.
    pub fn escape(&self) -> Esc {
        let panel = match panel::get().filter(|p| p.is_open() && self.in_chat_view()) {
            None => Side::Closed,
            Some(p) if p.has_focus() || self.shell.chat_split.is_collapsed() => Side::First,
            Some(_) => Side::Beside,
        };
        escape_does(self.in_popover(), self.shell.searching(), panel, self.shell.pane.has_focus(), self.shell.pane.is_running())
    }

    /// From a chat of a project to the project's page. False when there is none to go to.
    pub fn back_to_project(self: &Rc<Self>) -> bool {
        let project = self.session.borrow().as_ref().filter(|s| s.view == View::Chat && s.features.projects).and_then(|s| {
            let open = s.open_id.as_deref()?;
            let id = s.chats.iter().find(|c| c.id == open)?.project_id.as_deref()?;
            s.projects.by_id(id).map(|p| p.id.clone())
        });
        project.iter().for_each(|id| self.open_project(id));
        project.is_some()
    }

    /// A conversation is on the screen, and not another page.
    fn in_chat_view(&self) -> bool {
        self.shell.content.visible_child_name().as_deref() == Some("chat")
    }

    /// Shows the first-connection screen, with one plain line when something went wrong.
    pub fn show_connect(&self, error: Option<&str>) {
        self.connect.set_error(error);
        self.connect.set_busy(false);
        self.stack.set_visible_child_name("connect");
        self.connect.focus();
    }

    /// At startup: connect with the saved address and the token from the keyring, if both exist.
    async fn resume(self: &Rc<Self>) {
        if let Some((server, token)) = self.dev.clone() {
            if let Some(server) = ServerUrl::normalize(&server) {
                self.start_session(server, token);
            }
            return;
        }
        let saved = Settings::load().server;
        let Some(server) = ServerUrl::normalize(&saved) else { return };
        self.connect.set_address(server.as_str());
        let key = server.as_str().to_owned();
        let found = rt::net(async move { secrets::load_token(&key).await }).await;
        // The desktop may have asked for the keyring's password: by now the person may have
        // connected by hand.
        if self.session.borrow().is_some() {
            return;
        }
        match found {
            Ok(Some(token)) => self.start_session(server, token),
            Ok(None) => {}
            Err(why) => self.connect.set_error(Some(why.plain())),
        }
    }

    /// Checks address and token, stores them, and opens the shell. Errors land on the connect screen.
    pub async fn connect_with(self: &Rc<Self>, address: String, token: String) {
        self.connect(address, token, true).await
    }

    /// The same; with `remember` false the token is used for this session and kept nowhere.
    /// It is never written to disk outside the keyring.
    pub async fn connect(self: &Rc<Self>, address: String, token: String, remember: bool) {
        let Some(server) = ServerUrl::normalize(&address) else {
            return self.show_connect(Some("That address does not look right"));
        };
        if token.trim().is_empty() {
            return self.show_connect(Some("Enter the token from your server"));
        }
        let token = token.trim().to_owned();
        self.connect.set_error(None);
        self.connect.set_busy(true);
        let api = Api::new(server.clone(), token.clone());
        if let Err(e) = rt::net(async move { api.check().await }).await {
            return self.show_connect(Some(&e.plain()));
        }
        if remember {
            let stored = if self.no_keyring.get() {
                Err(KeyringProblem::Unavailable)
            } else if self.dev.is_some() {
                Ok(())
            } else {
                let (key, secret) = (server.as_str().to_owned(), token.clone());
                rt::net(async move { secrets::store_token(&key, &secret).await }).await
            };
            // No keyring: the server and token were right, so say what is wrong and offer to
            // go on without saving. The token stays in its field for that.
            if let Err(why) = stored {
                self.show_connect(None);
                self.connect.offer_session_because(why);
                return;
            }
        }
        if self.dev.is_none() {
            let mut settings = Settings::load();
            settings.server = server.as_str().to_owned();
            settings.save();
        }
        self.connect.offer_session_only(false);
        self.start_session(server, token);
    }

    fn start_session(self: &Rc<Self>, server: ServerUrl, token: String) {
        self.end_session();
        let generation = self.generation.get();
        let api = Api::new(server.clone(), token.clone());
        let link = Link::start(&rt::handle(), server.clone(), token, LinkOptions::default());
        let mut states = link.state();
        let mut pushes = link.subscribe();
        // A pretend server (dev) leaves the person's saved copies and kept messages alone.
        let cache = if self.dev.is_some() { None } else { Cache::default_location() };
        // Drafts too: what is typed outlives the connection and the app.
        let drafts = cache.clone().map(|c| Drafts::new(c, server.as_str()));
        self.shell.agents.set_store(drafts.clone());
        self.shell.pane.set_store(server.as_str(), drafts);
        self.shell.pane.rich.start(self.rich_store(server.as_str()));
        self.open_layouts(server.as_str());
        let hub = Hub::new(&rt::handle(), link.clone(), server.as_str(), cache, ChatOptions::default());
        *self.session.borrow_mut() = Some(Session {
            server,
            api,
            link,
            profile: String::new(),
            profiles: Vec::new(),
            chats: Vec::new(),
            open_id: None,
            open_session: None,
            hub,
            statuses: HashMap::new(),
            fresh: None,
            deleted: None,
            left: Default::default(),
            left_to: None,
            features: Features::default(),
            projects: Projects::default(),
            view: View::Chat,
            page_chats: Vec::new(),
            listed: Default::default(),
            archived: None,
            providers: HashMap::new(),
            side_shown: Vec::new(),
            inbox: Default::default(),
            questions: Default::default(),
            reminders: Default::default(),
            files: Default::default(),
            brain: Default::default(),
            controls: Default::default(),
            not_sent: Vec::new(),
            said: Default::default(),
        });
        self.connect.clear_token();
        self.stack.set_visible_child_name("shell");
        self.shell.set_link_state(&LinkState::Connecting);
        self.shell.pane.focus();

        // The connection: the footer follows it, the list is fetched again whenever it comes back.
        let app = self.clone();
        glib::spawn_future_local(async move {
            loop {
                let state = states.borrow_and_update().clone();
                if app.generation.get() != generation {
                    break;
                }
                app.shell.set_link_state(&state);
                app.inbox_link(&state);
                app.files_link(&state);
                app.lists_link(&state);
                app.lives_link();
                app.shell.pane.find.online(&app.shell.pane, state.is_online());
                match state {
                    LinkState::Online(_) => {
                        if let Some(s) = app.session.borrow_mut().as_mut() {
                            s.questions.connected();
                            s.reminders.connected();
                        }
                        let app2 = app.clone();
                        glib::spawn_future_local(async move { app2.refresh_chats(generation).await });
                    }
                    LinkState::Stopped(reason) if reason != StopReason::VersionMismatch => {
                        app.end_session();
                        app.show_connect(Some(reason.plain()));
                        break;
                    }
                    _ => {}
                }
                if states.changed().await.is_err() {
                    break;
                }
            }
        });

        // The chat list follows the server's pushes.
        let app = self.clone();
        glib::spawn_future_local(async move {
            use tokio::sync::broadcast::error::RecvError;
            loop {
                let push = pushes.recv().await;
                if app.generation.get() != generation {
                    break;
                }
                match push {
                    Ok(Push::ChatsChanged(frame)) => {
                        if app.settings.page_is("deleted") && frame.str_at("change") == Some("deleted") {
                            app.read_deleted();
                        }
                        if let Some(s) = app.session.borrow_mut().as_mut() {
                            let profile = s.profile.clone();
                            // Before the profile is known nothing is listed, so nothing is added.
                            if s.left.heard(&frame) && !profile.is_empty() {
                                apply_chat_change(&mut s.chats, &frame, &profile);
                            }
                        }
                        app.inbox_news(&frame);
                        app.questions_news(&frame);
                        app.reminders_news(&frame);
                        app.recordings_news(&frame);
                        app.show_chats();
                        app.follow_move();
                        app.read_open();
                    }
                    Ok(Push::Library) => app.files_news(),
                    Ok(Push::Side(frame)) => app.shell.pane.aside.pushed(&app.shell.pane, &frame),
                    Ok(Push::Inbox(frame)) => app.inbox_pushed(&frame),
                    Ok(Push::Layout(frame)) => app.layout_pushed(&frame),
                    Ok(Push::Page(frame)) => app.page_pushed(&frame),
                    Ok(Push::ChatCard(frame)) => app.chat_card_pushed(&frame),
                    Ok(Push::ChatKept(frame)) => app.chat_kept_pushed(&frame),
                    Ok(Push::Projects(frame)) => {
                        let pushed = app.session.borrow_mut().as_mut().map(|s| s.projects.on_push(&frame));
                        match pushed {
                            Some(Pushed::Changed) => app.show_chats(),
                            Some(Pushed::Unreadable) => app.request_refresh(generation),
                            _ => {}
                        }
                    }
                    Ok(Push::Status { session, status }) => {
                        if let Some(s) = app.session.borrow_mut().as_mut() {
                            s.statuses.insert(session.clone(), status.clone());
                        }
                        app.show_chats();
                        if status == "needs_input" {
                            app.note_question(&session, None);
                        } else {
                            app.notes_settled(&session);
                        }
                        // A run seen working here that ends is said once.
                        if status == "streaming" {
                            app.was_running.borrow_mut().insert(session.clone());
                            app.done_seen(&session);
                        } else if (status == "idle" || status == "error") && app.was_running.borrow_mut().remove(&session) {
                            app.note_finished(&session);
                        }
                    }
                    // A chat that asks already can ask a second thing: its status says nothing new
                    // then. (Told only for chats this app is attached to.)
                    Ok(Push::UiRequest { session, request }) => {
                        if let Some(id) = request.str_at("id") {
                            app.note_question(&session, Some(id.to_owned()));
                        }
                    }
                    Ok(Push::PendingUi { session, pending }) => {
                        let asked: Vec<String> = pending.iter().filter_map(|r| r.str_at("id").map(str::to_owned)).collect();
                        app.notes_of(&session, &asked);
                    }
                    // Asked for, not awaited here: pushes keep being read, and a burst of these is one fetch.
                    Ok(Push::Lost) | Err(RecvError::Lagged(_)) => app.request_refresh(generation),
                    Ok(_) => {}
                    Err(RecvError::Closed) => break,
                }
            }
        });
    }

    /// Where the cards keep what is typed in them: beside the saved chats, or nowhere (dev).
    fn rich_store(&self, server: &str) -> RichStore {
        let dir = if self.dev.is_some() { None } else { Some(glib::user_cache_dir().join("hearth")) };
        RichStore::open(dir, server)
    }

    /// Closes the open chat and the connection.
    pub fn end_session(&self) {
        self.flush_inbox_last(false);
        self.flush_files_last(false);
        self.forget_files();
        self.forget_brain();
        self.forget_controls();
        self.generation.set(self.generation.get() + 1);
        self.search_serial.set(self.search_serial.get() + 1);
        self.shell.close_search();
        self.shell.pane.set_chat(None, "", "");
        self.close_layouts();
        self.was_running.borrow_mut().clear();
        if let Some(s) = self.session.borrow_mut().take() {
            s.link.shutdown();
        }
        self.shell.set_chats(&[], None, &HashMap::new(), None, None, None);
        self.shell.set_profiles(&[], "", &Default::default());
        self.shell.content.set_visible_child_name("chat");
        self.shell.chat_work.set_project(None);
        self.shell.project_side.set(false);
        self.shell.draw_side();
        self.shell.pane.set_project_bar(None);
        self.shell.pane.make_button.set_visible(false);
        self.shell.add_repo.reset();
        self.shell.make_project.reset();
        self.project_notes.borrow_mut().clear();
        self.repo_failed.borrow_mut().clear();
    }

    /// Fetches the list again. While one fetch is out, more requests fold into one more after it.
    fn request_refresh(self: &Rc<Self>, generation: u64) {
        if self.refreshing.replace(true) {
            self.refresh_again.set(true);
            return;
        }
        let app = self.clone();
        glib::spawn_future_local(async move {
            loop {
                app.refresh_again.set(false);
                app.refresh_chats(generation).await;
                if !app.refresh_again.get() || app.generation.get() != generation {
                    break;
                }
            }
            app.refreshing.set(false);
        });
    }

    async fn refresh_chats(self: &Rc<Self>, generation: u64) {
        let Some(api) = self.session.borrow().as_ref().map(|s| s.api.clone()) else { return };
        let (known, before) = self.session.borrow().as_ref().map(|s| (s.profile.clone(), s.features.projects)).unwrap_or_default();
        let asked = known.clone();
        let nr = self.session.borrow_mut().as_mut().map_or(0, |s| s.left.ask());
        // The profile used last is remembered; a pretend server (dev) starts from the server's own.
        let last = if self.dev.is_some() { String::new() } else { Settings::load().profile };
        let result = rt::net(async move {
            // Two trips to the server, not four: what does not need the other's answer is asked together.
            let (server, features) = tokio::join!(api.profiles(), api.check());
            let (server, features) = (server.ok(), features.map(|f| Features::from_json(&f)).ok());
            // No list without a known profile: one asked for under none would mix them all.
            let profile = hearth_core::api::profile_to_list(&known, server.as_ref(), &last)?;
            // A server from before projects has no such list, and none is asked for.
            let has_projects = features.as_ref().map_or(before, |f| f.projects);
            let projects = async {
                if has_projects {
                    api.projects(&profile).await.ok()
                } else {
                    Some(Vec::new())
                }
            };
            let (chats, projects) = tokio::join!(api.chats(&profile), projects);
            let chats = chats.ok()?;
            Some((server.map(|s| s.0).unwrap_or_default(), profile, chats, features, projects))
        })
        .await;
        if self.generation.get() != generation {
            return;
        }
        let Some((profiles, profile, chats, features, projects)) = result else {
            // Tried again shortly while nothing is shown and the connection is up.
            let nothing_yet = |s: &Session| s.profile == asked && s.listed.chats != Listed::Ready;
            let waiting = match self.session.borrow_mut().as_mut() {
                Some(s) if nothing_yet(s) => {
                    s.listed.chats.lost();
                    s.listed.projects.lost();
                    s.link.state().borrow().is_online()
                }
                _ => return,
            };
            self.show_chats();
            if waiting {
                let app = self.clone();
                glib::timeout_add_local_once(std::time::Duration::from_secs(3), move || {
                    glib::spawn_future_local(async move {
                        let still = app.session.borrow().as_ref().is_some_and(|s| s.profile == asked && s.listed.chats != Listed::Ready);
                        if still && app.generation.get() == generation {
                            app.refresh_chats(generation).await;
                        }
                    });
                });
            }
            return;
        };
        // Not told is not the same as told that there are none.
        let layout = features.as_ref().map(|f| f.layout);
        let on = profile.clone();
        let features = features.or_else(|| self.session.borrow().as_ref().map(|s| s.features.clone())).unwrap_or_default();
        // What was deleted while the list was on its way is not in it, and is not opened.
        let mut chats = chats;
        self.session.borrow().iter().for_each(|s| s.left.sift(nr, &mut chats));
        // A project's chats are found under their project, not in the list.
        let first = chats.iter().find(|c| !features.projects || c.project_id.is_none()).map(|c| c.id.clone());
        let mut shipping = Vec::new();
        let nothing_open = {
            let mut session = self.session.borrow_mut();
            let Some(s) = session.as_mut() else { return };
            // Someone switched profile while this was out: that newer request draws the list.
            if !s.profile.is_empty() && s.profile != profile {
                return;
            }
            s.profile = profile;
            if !profiles.is_empty() {
                s.profiles = profiles;
            }
            s.chats = chats;
            s.keep_fresh();
            s.statuses.clear();
            s.listed.chats.came();
            // Projects that could not be read are not projects that are gone.
            match projects {
                Some(list) => {
                    let (now, ask) = Projects::after(&s.projects, &s.profile, list);
                    s.projects = now;
                    shipping = ask;
                    s.listed.projects.came();
                }
                None => s.listed.projects.lost(),
            }
            s.features = features;
            self.shell.pane.tray.know(s.features.files);
            self.shell.pane.connected();
            if s.inbox.profile != s.profile {
                s.inbox = hearth_core::inbox::Inbox::of(&s.profile);
            }
            if s.files.profile != s.profile {
                s.files = files::fresh(&s.profile);
            }
            if s.controls.profile != s.profile {
                s.controls = hearth_core::controls::Controls::of(&s.profile);
            }
            if s.brain.profile != s.profile {
                s.brain = hearth_core::brain::Brain::of(&s.profile);
            }
            self.shell.set_profiles(&s.profiles, &s.profile, &s.inbox.others);
            // Messages kept on disk for chats nobody has open go out now, each to the session
            // its chat lives in today.
            let (hub, places) = (s.hub.clone(), s.chats.iter().filter(|c| !c.session_id.is_empty()).map(|c| (c.id.clone(), c.session_id.clone())).collect::<Vec<_>>());
            rt::handle().spawn(async move {
                hub.send_waiting(&places).await;
            });
            s.open_id.is_none()
        };
        self.layouts_of(&on, layout);
        self.read_ships(shipping);
        self.read_providers();
        self.show_chats();
        self.follow_move();
        self.tell_model();
        self.read_open();
        self.request_inbox();
        self.ask_questions(None);
        self.read_reminders();
        self.files_news();
        self.shell.pane.dictate.know(&self.shell.pane);
        self.sweep_recordings(None);
        if self.shows(&View::Brain) {
            self.request_brain();
        }
        if self.shows(&View::Controls) {
            self.request_controls();
        }
        self.ask_other_inboxes();
        // A wide window opens on the newest chat; a narrow one stays on the list it shows.
        if nothing_open {
            if let Some(id) = first {
                self.open_chat(&id, false);
            }
        }
    }

    /// Asks how the ships of these projects went on: their steps came by while nobody listened.
    fn read_ships(self: &Rc<Self>, projects: Vec<String>) {
        let Some(api) = self.session.borrow().as_ref().map(|s| s.api.clone()) else { return };
        for project in projects {
            let (app, api, generation) = (self.clone(), api.clone(), self.generation.get());
            glib::spawn_future_local(async move {
                let id = project.clone();
                let got = rt::net(async move { api.ship(&id).await }).await;
                if let (Ok(Some(run)), true) = (got, app.generation.get() == generation) {
                    app.ship_news(&project, run);
                }
            });
        }
    }

    /// The connection is gone: a list that never came is not on its way any more.
    fn lists_link(self: &Rc<Self>, state: &LinkState) {
        if !matches!(state, LinkState::Offline | LinkState::Stopped(_)) {
            return;
        }
        let changed = self.session.borrow_mut().as_mut().is_some_and(|s| {
            let was = s.listed;
            s.listed.all().into_iter().for_each(Listed::lost);
            was != s.listed
        });
        if changed {
            self.show_chats();
        }
    }

    /// "Try again" on a list: connects if the connection is gone (the lists are read then), else
    /// reads them again.
    pub fn retry_lists(self: &Rc<Self>) {
        let online = match self.session.borrow_mut().as_mut() {
            Some(s) => {
                s.listed.all().into_iter().for_each(Listed::again);
                let online = s.link.state().borrow().is_online();
                if !online {
                    s.link.retry();
                }
                online
            }
            None => return,
        };
        self.show_chats();
        if online {
            self.request_refresh(self.generation.get());
        }
        let view = self.session.borrow().as_ref().map(|s| s.view.clone());
        match view {
            Some(View::Project(id)) => self.open_project(&id),
            Some(View::AllProjects) => self.read_archived(),
            _ => {}
        }
    }

    fn show_chats(self: &Rc<Self>) {
        // What to draw is worked out first: drawing can start requests that look at the session.
        let shown: Vec<String>;
        let drawn = {
            let session = self.session.borrow();
            let Some(s) = session.as_ref() else { return };
            let on = s.features.projects;
            let plain: Vec<ChatSummary> = s.chats.iter().filter(|c| !on || c.project_id.is_none()).cloned().collect();
            let open = s.open_id.as_deref().and_then(|id| s.chats.iter().find(|c| c.id == id));
            let chat_project = open.and_then(|c| c.project_id.as_deref()).filter(|_| on).and_then(|id| s.projects.by_id(id)).cloned();
            let marked = match &s.view {
                View::Chat => chat_project.as_ref().map(|p| p.id.clone()),
                View::Project(id) | View::Agents(id) => Some(id.clone()),
                View::Inbox | View::Files | View::Brain | View::Controls | View::AllProjects | View::AddRepo | View::MakeProject | View::Instructions => None,
            };
            let note = s.features.reason.clone().filter(|_| !s.features.ready);
            let rows = hearth_core::projects::side_rows(&s.projects.list, &s.side_shown, marked.as_deref());
            shown = rows.iter().map(|p| p.id.clone()).collect();
            let side = shell::SideProjects { list: &s.projects.list, chats: &s.chats, rows: &rows, open: marked.as_deref(), note: note.as_deref(), listed: s.listed.projects };
            let chat_shown = if s.view == View::Chat { s.open_id.as_deref() } else { None };
            let inbox = s.features.inbox.then(|| shell::SideInbox { needs: s.inbox.needs_you(&s.not_sent), open: s.view == View::Inbox });
            let page = match s.view {
                View::Files => Some(shell::Row::Files),
                View::Brain => Some(shell::Row::Brain),
                View::Controls => Some(shell::Row::Controls),
                _ => None,
            };
            let menu = self.layouts.borrow().shown().and_then(|l| l.menu.clone());
            self.shell.set_chats(&plain, chat_shown, &s.statuses, inbox.as_ref(), Some(&shell::SideParts { page, menu, listed: s.listed.chats }), on.then_some(&side));
            if let Some(open) = open {
                self.shell.pane.set_title(&open.display_title());
            }
            self.shell.pane.set_title_menu(open.is_some_and(|c| s.fresh.as_ref().is_none_or(|f| f.chat.id != c.id)));
            let back = &self.shell.pane.back_button;
            back.set_visible(chat_project.is_some());
            if let Some(p) = &chat_project {
                back.set_tooltip_text(Some(&format!("Back to {}", p.name)));
                back.update_property(&[gtk::accessible::Property::Label(&format!("Back to {}", p.name))]);
            }
            self.shell.pane.make_button.set_visible(on && open.is_some_and(hearth_core::new_project::can_become_project));
            let page = match &s.view {
                View::Project(id) | View::Agents(id) => s.projects.by_id(id).map(|p| (p.clone(), hearth_core::projects::page_chats(&s.page_chats, &s.chats, id, &s.statuses))),
                _ => None,
            };
            (s.view.clone(), chat_project, page, s.projects.list.clone(), s.archived.clone().unwrap_or_default(), s.listed)
        };
        if let Some(s) = self.session.borrow_mut().as_mut() {
            s.side_shown = shown;
        }
        self.draw_home();
        self.say_in_use();
        let (view, chat_project, page, all, archived, listed) = drawn;
        let roomy = self.shell.roomy.get();
        self.shell.project_side.set(roomy && chat_project.is_some());
        self.shell.draw_side();
        self.draw_pick();
        let (now, offset) = shell::clock();
        // Above the message box, in a narrow window: only a ship that is running, with Stop.
        // Where shipping is asked for in words, the work beside the chat has no Ship, so the line is
        // there at every width.
        let beside = roomy && !self.features().ship_chat;
        let line = chat_project.as_ref().and_then(|p| hearth_core::projects::chat_line(p, now, offset).map(|line| (p.name.clone(), line, hearth_core::projects::stopping(p))));
        self.shell.pane.set_project_bar(line.as_ref().filter(|_| !beside).map(|(name, state, stopping)| (name.as_str(), state.as_str(), *stopping)));
        self.shell.chat_work.set_project(chat_project);
        match view {
            View::Project(_) => match page {
                Some((project, chats)) => self.shell.project_page.show(self, &project, &chats, listed.page),
                // The project is gone (removed elsewhere): back to the list of them.
                None => self.show_all_projects(false),
            },
            View::AllProjects => self.shell.all_projects.show(self, &all, &archived, listed),
            View::Agents(_) => match page {
                Some((project, _)) => {
                    if let Some((_, version)) = &project.agents {
                        self.shell.agents.news(self, version);
                    }
                }
                None => self.show_all_projects(false),
            },
            View::Inbox => self.draw_inbox(),
            View::Files => self.draw_files(),
            View::Brain => self.draw_brain(),
            View::Controls => self.draw_controls(),
            View::Chat | View::AddRepo | View::MakeProject | View::Instructions => {}
        }
    }

    /// The dots of the profiles that need the person.
    fn mark_profiles(&self) {
        if let Some(s) = self.session.borrow().as_ref() {
            self.shell.set_profiles(&s.profiles, &s.profile, &s.inbox.others);
        }
    }

    pub fn features(&self) -> Features {
        self.session.borrow().as_ref().map(|s| s.features.clone()).unwrap_or_default()
    }

    fn set_roomy(self: &Rc<Self>, roomy: bool) {
        self.shell.roomy.set(roomy);
        self.shell.project_page.set_roomy(roomy);
        self.show_chats();
    }

    fn set_view(self: &Rc<Self>, view: View) {
        let name = match &view {
            View::Chat => "chat",
            View::Inbox => "inbox",
            View::Files => "files",
            View::Brain => "brain",
            View::Controls => "controls",
            View::Project(_) => "project",
            View::AllProjects => "projects",
            View::AddRepo => "add-repo",
            View::MakeProject => "make-project",
            View::Agents(_) | View::Instructions => "agents",
        };
        if view != View::Inbox {
            self.flush_inbox();
        }
        if view != View::Files {
            self.flush_files();
        }
        if let Some(s) = self.session.borrow_mut().as_mut() {
            if s.view != view {
                s.page_chats.clear();
                s.listed.page = Listed::Loading;
            }
            s.view = view;
        }
        self.shell.content.set_visible_child_name(name);
    }

    /// Opens a project's page, and asks the server for its chats.
    pub fn open_project(self: &Rc<Self>, id: &str) {
        let Some(api) = self.session.borrow().as_ref().map(|s| s.api.clone()) else { return };
        self.end_search();
        self.set_view(View::Project(id.to_owned()));
        self.show_chats();
        self.shell.close_drawer();
        let (app, generation, id) = (self.clone(), self.generation.get(), id.to_owned());
        let nr = self.session.borrow_mut().as_mut().map_or(0, |s| s.left.ask());
        glib::spawn_future_local(async move {
            let asked = id.clone();
            let got = rt::net(async move { api.project(&asked).await }).await;
            if app.generation.get() != generation {
                return;
            }
            {
                let mut session = app.session.borrow_mut();
                let Some(s) = session.as_mut() else { return };
                if s.view != View::Project(id) {
                    return;
                }
                if let Ok(detail) = got {
                    s.listed.page.came();
                    s.page_chats = detail.chats;
                    s.left.sift(nr, &mut s.page_chats);
                    s.projects.apply(detail.project);
                } else {
                    s.listed.page.lost();
                }
            }
            app.show_chats();
        });
    }

    /// Shows every project; `make` puts the keyboard in the box for a new one's name.
    pub fn show_all_projects(self: &Rc<Self>, make: bool) {
        if self.session.borrow().is_none() {
            return;
        }
        self.end_search();
        self.set_view(View::AllProjects);
        self.shell.all_projects.say(None);
        self.show_chats();
        self.shell.close_drawer();
        if make {
            self.shell.all_projects.name.grab_focus();
        }
        self.read_archived();
    }

    /// Reads the archived projects of this profile, for the list of all projects.
    fn read_archived(self: &Rc<Self>) {
        let Some((api, profile)) = self.session.borrow().as_ref().filter(|s| s.features.projects).map(|s| (s.api.clone(), s.profile.clone())) else { return };
        let (app, generation) = (self.clone(), self.generation.get());
        glib::spawn_future_local(async move {
            let asked = profile.clone();
            let got = rt::net(async move { api.archived_projects(&asked).await }).await;
            if app.generation.get() != generation {
                return;
            }
            let changed = match app.session.borrow_mut().as_mut() {
                Some(s) if s.profile == profile => {
                    let was = s.listed.archived;
                    match got {
                        Ok(list) => {
                            let changed = s.archived.as_ref() != Some(&list);
                            s.archived = Some(list);
                            s.listed.archived.came();
                            changed || was != s.listed.archived
                        }
                        Err(_) => {
                            s.listed.archived.lost();
                            was != s.listed.archived
                        }
                    }
                }
                _ => false,
            };
            if changed {
                app.show_chats();
            }
        });
    }

    /// Stop, on the line above the message box: the ship run stops between steps.
    pub fn stop_ship(self: &Rc<Self>, id: &str) {
        let Some(api) = self.session.borrow().as_ref().map(|s| s.api.clone()) else { return };
        let (app, generation, id) = (self.clone(), self.generation.get(), id.to_owned());
        glib::spawn_future_local(async move {
            let done = rt::net(async move { api.ship_stop(&id).await }).await;
            if app.generation.get() != generation {
                return;
            }
            if let Err(e) = done {
                app.shell.pane.show_notice(&if e == hearth_core::api::ApiError::Unreachable { "Couldn’t stop it: no connection. It is still shipping.".to_owned() } else { e.plain() });
                app.shell.pane.project_stop.set_sensitive(true);
            }
        });
    }

    fn generation(&self) -> u64 {
        self.generation.get()
    }

    /// The server's API, and the id and the name of the profile shown.
    fn place(&self) -> Option<(Api, String, String)> {
        let session = self.session.borrow();
        let s = session.as_ref().filter(|s| !s.profile.is_empty())?;
        let name = s.profiles.iter().find(|p| p.id == s.profile).map(|p| p.name.clone()).unwrap_or_else(|| s.profile.clone());
        Some((s.api.clone(), s.profile.clone(), name))
    }

    /// Whether the content shows `view`.
    pub fn shows(&self, view: &View) -> bool {
        self.session.borrow().as_ref().is_some_and(|s| s.view == *view)
    }

    fn shows_profile(&self, profile: &str) -> bool {
        self.session.borrow().as_ref().is_some_and(|s| s.profile == profile)
    }

    /// Something to say on a project's page, until the next call about it goes well.
    pub fn note_project(&self, id: &str, what: String) {
        self.project_notes.borrow_mut().insert(id.to_owned(), what);
    }

    pub fn forget_note(&self, id: &str) {
        self.project_notes.borrow_mut().remove(id);
    }

    /// A project as the server just answered it, ahead of the push.
    pub fn project_news(self: &Rc<Self>, project: hearth_core::projects::Project) {
        if let Some(s) = self.session.borrow_mut().as_mut() {
            s.projects.apply(project);
        }
        self.show_chats();
    }

    /// Renames a project. A refusal is said under the name box.
    pub fn rename_project(self: &Rc<Self>, id: &str, name: &str) {
        let Some((api, profile)) = self.session.borrow().as_ref().map(|s| (s.api.clone(), s.profile.clone())) else { return };
        if let Some(problem) = hearth_core::projects::name_problem(name) {
            return self.shell.project_page.say(Some(problem));
        }
        let (app, generation, id, name) = (self.clone(), self.generation.get(), id.to_owned(), name.to_owned());
        glib::spawn_future_local(async move {
            let done = rt::net(async move { api.rename_project(&id, &name).await }).await;
            // Another profile is shown by now: this answer is not about anything on screen.
            if app.generation.get() != generation || !app.shows_profile(&profile) {
                return;
            }
            match done {
                Ok(p) => {
                    if let Some(s) = app.session.borrow_mut().as_mut() {
                        s.projects.apply(p);
                    }
                    app.shell.project_page.close_menu();
                    app.show_chats();
                }
                Err(e) => app.shell.project_page.say(Some(&e.while_at("Couldn’t rename"))),
            }
        });
    }

    /// Archives a project (it leaves the lists, and is found under Archived), or restores it.
    pub fn archive_project(self: &Rc<Self>, id: &str, archived: bool) {
        let Some((api, profile)) = self.session.borrow().as_ref().map(|s| (s.api.clone(), s.profile.clone())) else { return };
        let (app, generation, id) = (self.clone(), self.generation.get(), id.to_owned());
        glib::spawn_future_local(async move {
            let done = rt::net(async move { api.set_project_archived(&id, archived).await }).await;
            if app.generation.get() != generation || !app.shows_profile(&profile) {
                return;
            }
            match done {
                Ok(p) => {
                    if let Some(s) = app.session.borrow_mut().as_mut() {
                        let list = s.archived.get_or_insert_with(Vec::new);
                        list.retain(|a| a.id != p.id);
                        if p.archived {
                            list.insert(0, p.clone());
                        }
                        s.projects.apply(p);
                    }
                    app.shell.project_page.close_menu();
                    if archived {
                        // Its page is gone with it: the list shows where it went.
                        app.show_all_projects(false);
                    } else {
                        app.shell.all_projects.say(None);
                        app.show_chats();
                    }
                }
                Err(e) if archived => app.shell.project_page.say(Some(&e.while_at("Couldn’t archive it"))),
                Err(e) => app.shell.all_projects.say(Some(&e.while_at("Couldn’t bring it back"))),
            }
        });
    }

    /// The chat "Fix the checks" goes to: the open one when it is the project's, else its newest.
    pub fn fix_chat(&self, project: &str) -> Option<(String, String)> {
        let s = self.session.borrow();
        let s = s.as_ref()?;
        let mine = |c: &&ChatSummary| c.project_id.as_deref() == Some(project);
        let open = s.chats.iter().filter(mine).find(|c| Some(&c.id) == s.open_id.as_ref());
        open.or_else(|| s.chats.iter().find(mine)).map(|c| (c.id.clone(), c.display_title()))
    }

    /// Opens that chat and sends it what failed.
    pub fn fix_checks(self: &Rc<Self>, project: &str, message: &str) {
        let Some((chat, _)) = self.fix_chat(project) else { return };
        self.open_chat(&chat, true);
        let there = self.session.borrow().as_ref().and_then(|s| s.open_session.clone().map(|session| s.hub.open(&session, &chat)));
        if !there.is_some_and(|c| c.send_all(message, Vec::new(), Vec::new())) {
            self.shell.pane.show_notice("Couldn’t send that. Open the project and try again.");
        }
    }

    /// Turns a project back into plain chats. It stays in the archive, with its files.
    pub fn project_to_chats(self: &Rc<Self>, id: &str, name: &str) {
        let Some((api, profile)) = self.session.borrow().as_ref().map(|s| (s.api.clone(), s.profile.clone())) else { return };
        let (app, generation, id, name) = (self.clone(), self.generation.get(), id.to_owned(), name.to_owned());
        glib::spawn_future_local(async move {
            let done = rt::net(async move { api.project_to_chats(&id).await }).await;
            if app.generation.get() != generation || !app.shows_profile(&profile) {
                return;
            }
            match done {
                Ok((project, moved)) => {
                    if let (Some(s), Some(p)) = (app.session.borrow_mut().as_mut(), project) {
                        let list = s.archived.get_or_insert_with(Vec::new);
                        list.retain(|a| a.id != p.id);
                        list.insert(0, p.clone());
                        s.projects.apply(p);
                    }
                    app.shell.project_page.close_menu();
                    app.show_all_projects(false);
                    app.request_refresh(generation);
                    app.say_at_bottom(&hearth_core::projects::to_chats_done(&name, moved), false);
                }
                Err(e) => {
                    app.shell.project_page.close_menu_ask();
                    app.shell.project_page.say(Some(&e.plain()));
                    app.show_chats();
                    app.shell.all_projects.say(Some(&e.plain()));
                }
            }
        });
    }

    /// Makes an empty project and opens it.
    pub fn new_project(self: &Rc<Self>, name: &str) {
        let Some((api, profile)) = self.session.borrow().as_ref().map(|s| (s.api.clone(), s.profile.clone())) else { return };
        if let Some(problem) = hearth_core::projects::name_problem(name) {
            return self.shell.all_projects.say(Some(problem));
        }
        self.shell.all_projects.say(None);
        let (app, generation, name) = (self.clone(), self.generation.get(), name.to_owned());
        glib::spawn_future_local(async move {
            let asked = profile.clone();
            let made = rt::net(async move { api.create_project(&profile, &name).await }).await;
            if app.generation.get() != generation {
                return;
            }
            match made {
                Ok(project) => {
                    let id = project.id.clone();
                    {
                        let mut session = app.session.borrow_mut();
                        let Some(s) = session.as_mut() else { return };
                        if s.profile != asked {
                            return;
                        }
                        s.projects.apply(project);
                    }
                    app.shell.all_projects.name.set_text("");
                    app.open_project(&id);
                }
                Err(e) => app.shell.all_projects.say(Some(&e.plain())),
            }
        });
    }

    /// A ship run as the server just answered it, ahead of the push.
    pub fn ship_news(self: &Rc<Self>, project: &str, run: ShipRun) {
        if let Some(s) = self.session.borrow_mut().as_mut() {
            s.projects.apply_ship(project, run);
        }
        self.show_chats();
    }

    /// A chat that was opened before its list was here learns its model from the list.
    fn tell_model(&self) {
        self.tell_engine();
        if self.shell.pane.shown_model().is_some() {
            return;
        }
        let model = self.session.borrow().as_ref().and_then(|s| s.chats.iter().find(|c| s.open_id.as_deref() == Some(c.id.as_str())).and_then(|c| c.model.clone()));
        if let Some(model) = model {
            self.shell.pane.with_chat(|c| c.know_model(model));
        }
    }

    /// The engine of the open chat, as its list has it. Said only on a server where a Claude Code
    /// chat can answer with other models: everywhere else its model says it.
    fn tell_engine(&self) {
        let engine = self.session.borrow().as_ref().filter(|s| s.features.own_models).and_then(|s| {
            let id = s.open_id.as_deref()?;
            s.chats.iter().chain(s.fresh.iter().map(|f| &f.chat)).find(|c| c.id == id).map(|c| c.engine.clone())
        });
        self.shell.pane.know_engine(&engine.unwrap_or_default());
    }

    /// Opens a chat in the conversation pane. `by_hand` is true when the person picked it.
    pub fn open_chat(self: &Rc<Self>, id: &str, by_hand: bool) {
        self.open_chat_in(id, None, by_hand)
    }

    /// The same for a chat that may not be in the list (it is still on its way, or the chat is
    /// not listed): `session` is where it was heard of. If it moved since, the list says so and
    /// [`follow_move`](Self::follow_move) goes after it.
    pub fn open_chat_in(self: &Rc<Self>, id: &str, session_hint: Option<&str>, by_hand: bool) {
        let opened = {
            let mut session = self.session.borrow_mut();
            let Some(s) = session.as_mut() else { return };
            if s.open_id.as_deref() == Some(id) {
                None
            } else {
                // What was said about questions settled elsewhere has been seen.
                s.open_id.iter().for_each(|left| s.questions.seen(left));
                let summary = s.chats.iter().find(|c| c.id == id);
                let title = summary.map(|c| c.display_title()).unwrap_or_else(|| "Chat".to_owned());
                let model = summary.and_then(|c| c.model.clone());
                let switches = summary.map_or(0, |c| c.switches);
                // A chat whose engine changed goes on in another session than the one it began in.
                let session_id = summary.map(|c| c.session_id.clone()).filter(|s| !s.is_empty()).unwrap_or_else(|| session_hint.unwrap_or(id).to_owned());
                let chat = s.hub.open(&session_id, id);
                self.shell.pane.rich.open(s.api.clone(), &session_id, !s.profile.eq_ignore_ascii_case("work"));
                self.shell.pane.rich.profile.replace(s.profile.clone());
                self.shell.pane.tray.place(s.api.clone(), &s.profile, id, s.features.files);
                s.open_id = Some(id.to_owned());
                s.open_session = Some(session_id.clone());
                Some((chat, title, model, (session_id, switches)))
            }
        };
        let was_elsewhere = self.session.borrow().as_ref().is_some_and(|s| s.view != View::Chat);
        if by_hand || opened.is_some() {
            self.set_view(View::Chat);
        }
        if let Some((chat, title, model, (session_id, switches))) = opened {
            if let Some(model) = model {
                chat.know_model(model);
            }
            self.fill_chat_cards();
            self.shell.pane.set_chat(Some(chat), &title, id);
            self.tell_engine();
            self.read_parts(id, &session_id, switches);
            self.shell.pane.aside.read(&self.shell.pane);
            self.shell.pane.slash.read(&self.shell.pane);
            self.draw_cards();
            self.show_chats();
            self.load_models(id);
        } else if was_elsewhere {
            self.show_chats();
        }
        self.read_open();
        if by_hand {
            self.end_search();
            self.shell.close_drawer();
            self.shell.pane.focus();
        }
    }

    /// The open chat's summary names another session than the one attached to: the chat moved
    /// (a model on another engine was picked, here or on another device). The old session's
    /// task stops, its unanswered messages go along, and the new session is opened in place.
    fn follow_move(self: &Rc<Self>) {
        let moved = {
            let mut session = self.session.borrow_mut();
            let Some(s) = session.as_mut() else { return };
            let Some(id) = s.open_id.clone() else { return };
            let now = s.chats.iter().find(|c| c.id == id).map(|c| c.session_id.clone()).filter(|n| !n.is_empty());
            match (s.open_session.clone(), now) {
                (Some(old), Some(new)) if old != new => {
                    s.open_session = Some(new.clone());
                    Some((s.hub.clone(), id, old, new))
                }
                _ => None,
            }
        };
        let Some((hub, id, old, new)) = moved else { return };
        let (app, generation) = (self.clone(), self.generation.get());
        glib::spawn_future_local(async move {
            let chat = id.clone();
            rt::net(async move { hub.moved(&old, &new, &chat).await }).await;
            let still_open = app.session.borrow().as_ref().is_some_and(|s| s.open_id.as_deref() == Some(id.as_str()));
            if app.generation.get() != generation || !still_open {
                return;
            }
            if let Some(s) = app.session.borrow_mut().as_mut() {
                s.open_id = None;
            }
            app.open_chat(&id, false);
        });
    }

    /// Fetches the models the open chat may use, for the picker.
    /// Tells the picker about the profile: its name, its default, and the models used last.
    fn model_around(&self) {
        let s = self.session.borrow();
        let Some(s) = s.as_ref() else { return };
        let shown = s.profiles.iter().find(|p| p.id == s.profile);
        let name = shown.map(|p| p.name.clone()).unwrap_or_default();
        self.shell.pane.blocked.profile.replace(if name.is_empty() { "this profile".to_owned() } else { name.clone() });
        let recent = current_settings().recent.get(&s.profile).cloned().unwrap_or_default();
        self.shell.pane.set_around(chat_pane::Around { names: s.providers.clone(), recent, profile: name, default: shown.and_then(|p| p.model.clone()), claude: shown.is_some_and(|p| p.engine == hearth_core::own_models::CLAUDE) });
    }

    /// The buttons of the model picker: read the models again, and make this one the default.
    fn wire_picker(self: &Rc<Self>) {
        let weak = Rc::downgrade(self);
        self.shell.pane.model_logins.connect_clicked(move |_| {
            let Some(app) = weak.upgrade() else { return };
            let Some(profile) = app.session.borrow().as_ref().map(|s| s.profile.clone()) else { return };
            app.shell.pane.close_picker();
            app.open_settings();
            app.settings.profiles.forget();
            app.open_profiles(profiles_page::At::Profile(profile));
        });
        let weak = Rc::downgrade(self);
        self.shell.pane.model_refresh.connect_clicked(move |b| {
            let Some(app) = weak.upgrade() else { return };
            let Some((api, id)) = app.session.borrow().as_ref().and_then(|s| Some((s.api.clone(), s.open_id.clone()?))) else { return };
            b.set_sensitive(false);
            let generation = app.generation.get();
            glib::spawn_future_local(async move {
                let done = rt::net(async move { api.refresh_models().await }).await;
                app.shell.pane.model_refresh.set_sensitive(true);
                if app.generation.get() != generation {
                    return;
                }
                if let Err(e) = done {
                    app.shell.pane.show_notice(&format!("Couldn’t read the models again. {}", e.plain()));
                }
                if app.session.borrow().as_ref().is_some_and(|s| s.open_id.as_deref() == Some(id.as_str())) {
                    app.load_models(&id);
                }
            });
        });
        let weak = Rc::downgrade(self);
        self.shell.pane.default_button().connect_clicked(move |b| {
            let Some(app) = weak.upgrade() else { return };
            let Some(model) = app.shell.pane.shown_model() else { return };
            let Some((api, profile)) = app.session.borrow().as_ref().map(|s| (s.api.clone(), s.profile.clone())) else { return };
            b.set_sensitive(false);
            let generation = app.generation.get();
            glib::spawn_future_local(async move {
                let (of, wanted) = (profile.clone(), model.clone());
                let done = rt::net(async move { api.set_profile_model(&of, &wanted).await }).await;
                if app.generation.get() != generation {
                    return;
                }
                match done {
                    Ok(()) => {
                        if let Some(p) = app.session.borrow_mut().as_mut().and_then(|s| s.profiles.iter_mut().find(|p| p.id == profile)) {
                            p.model = Some(model);
                        }
                    }
                    Err(e) => {
                        app.shell.pane.default_button().set_sensitive(true);
                        app.shell.pane.show_notice(&format!("Couldn’t change the default. {}", e.plain()));
                    }
                }
                app.model_around();
            });
        });
    }

    /// The providers' names, for the picker's groups. Without them the groups have the ids.
    fn read_providers(self: &Rc<Self>) {
        let Some(api) = self.session.borrow().as_ref().map(|s| s.api.clone()) else { return };
        let (app, generation) = (self.clone(), self.generation.get());
        glib::spawn_future_local(async move {
            let names = rt::net(async move { api.provider_names().await }).await;
            if let (Ok(names), true) = (names, app.generation.get() == generation) {
                if let Some(s) = app.session.borrow_mut().as_mut() {
                    s.providers = names;
                }
                app.model_around();
            }
        });
    }

    fn load_models(self: &Rc<Self>, id: &str) {
        let Some(api) = self.session.borrow().as_ref().map(|s| s.api.clone()) else { return };
        let (app, id, generation) = (self.clone(), id.to_owned(), self.generation.get());
        glib::spawn_future_local(async move {
            let chat = id.clone();
            let models = rt::net(async move { api.models_for_chat(&chat).await }).await;
            let still_open = app.session.borrow().as_ref().is_some_and(|s| s.open_id.as_deref() == Some(id.as_str()));
            if app.generation.get() == generation && still_open {
                app.model_around();
                app.shell.pane.set_models(models.unwrap_or_default());
                app.shell.pane.model_refresh.set_sensitive(true);
            }
        });
    }

    /// Puts the open chat on another model. The pill shows it at once and goes back if the
    /// server refuses.
    /// Lets a connector's tool run without a question in this profile, or ask again.
    pub fn always(self: &Rc<Self>, a: chat_pane::Always) {
        let Some((api, profile, _)) = self.place() else { return (a.then)(false) };
        let (app, generation) = (self.clone(), self.generation());
        glib::spawn_future_local(async move {
            let done = rt::net(async move { api.set_always(&profile, &a.tool, a.allow).await }).await;
            if app.generation() == generation {
                (a.then)(done.is_ok());
            }
        });
    }

    pub fn pick_model(self: &Rc<Self>, model: ModelInfo) {
        let Some((api, id)) = self.session.borrow().as_ref().and_then(|s| Some((s.api.clone(), s.open_id.clone()?))) else { return };
        let wanted = model.model_ref();
        if self.shell.pane.shown_model().is_some_and(|m| m.same(&wanted)) {
            return;
        }
        self.shell.pane.set_pending_model(Some(wanted.clone()));
        let (app, generation) = (self.clone(), self.generation.get());
        glib::spawn_future_local(async move {
            let chat = id.clone();
            let result = rt::net(async move { api.set_chat_model(&chat, &wanted).await }).await;
            let still_open = app.session.borrow().as_ref().is_some_and(|s| s.open_id.as_deref() == Some(id.as_str()));
            if app.generation.get() != generation || !still_open {
                return;
            }
            match result {
                Ok(hearth_core::api::Switch { chat: summary, moved, handoff }) => {
                    if let Some(h) = handoff {
                        app.handed_off(&id, h);
                    }
                    let known = summary.model.clone().unwrap_or_else(|| model.model_ref());
                    let on = app.session.borrow().as_ref().map(|s| s.profile.clone()).unwrap_or_default();
                    app.change_settings(|s| {
                        let last = s.recent.entry(on).or_default();
                        *last = hearth_core::models::used(last, &model.model_ref());
                    });
                    app.model_around();
                    if let Some(s) = app.session.borrow_mut().as_mut() {
                        if let Some(f) = s.fresh.as_mut().filter(|f| f.chat.id == id) {
                            (f.model, f.chat) = (Some(known.clone()), summary.clone());
                        }
                        if let Some(c) = s.chats.iter_mut().find(|c| c.id == id) {
                            *c = summary;
                        }
                    }
                    app.tell_engine();
                    // On another engine it goes on in a new session: that one is opened in its
                    // place, and what is typed stays in the box.
                    if !moved {
                        // Same engine: no card, one quiet line. In a new chat there is nothing to tell.
                        if !app.shell.pane.is_blank() {
                            app.say_at_bottom(&format!("Now with {} · same chat, same files", if known.name.is_empty() { &known.id } else { &known.name }), false);
                        }
                        app.shell.pane.with_chat(|c| c.know_model(known));
                    }
                    app.follow_move();
                    // The mark goes when the chat itself says the new model (no flash of the old one).
                    app.show_chats();
                }
                Err(e) => {
                    app.shell.pane.end_pending_model(&model.model_ref());
                    app.shell.pane.show_notice(&handoff::refused(&e));
                }
            }
        });
    }

    /// True while the Settings page is up.
    pub fn settings_open(&self) -> bool {
        self.stack.visible_child_name().as_deref() == Some("settings")
    }

    /// The theme in use: `system`, `dark` or `light`.
    pub fn settings_theme(&self) -> String {
        layouts::in_use(&current_settings()).theme_name().to_owned()
    }

    /// Ctrl+comma, or the gear under the chat list. Only with a server connected.
    pub fn open_settings(self: &Rc<Self>) {
        if self.session.borrow().is_none() {
            return;
        }
        // The size can change in there, while the conversation is not laid out.
        self.shell.pane.hold_place();
        self.settings.profiles.leads_to_chat();
        self.show_settings();
        self.draw_layout_rows();
        self.settings.show_page("settings");
        self.stack.set_visible_child_name("settings");
        self.settings.speech.open(self, false);
        self.settings.aloud.open(self);
        // Opening Settings is an ask too, as on the phone.
        if self.update.auto {
            self.quiet_check();
        }
    }

    /// One step back in Settings, and out of it from its first page.
    pub fn settings_back(self: &Rc<Self>) {
        if self.settings.page_is("profiles") {
            let from = self.settings.profiles.at();
            if !self.profiles_back() {
                if self.settings.profiles.leads_to_chat() {
                    return self.close_settings();
                }
                self.settings.show_page("settings");
                self.settings.profile_rows.iter().filter(|(_, at)| Some(at) == from.as_ref()).for_each(|(row, _)| {
                    row.grab_focus();
                });
            }
            return;
        }
        if self.settings.page_is("deleted") {
            self.settings.show_page("settings");
            self.settings.focus_deleted();
        } else if self.settings.page_is("hidden") {
            self.settings.show_page("settings");
            self.settings.hidden_row.grab_focus();
        } else if self.settings.page_is("hidden-chats") {
            self.settings.show_page("hidden");
            self.settings.hidden.back.grab_focus();
        } else {
            self.close_settings();
        }
    }

    /// Marks in Settings what is in use, the layout's theme and accent too.
    fn show_settings(&self) {
        if let Some(server) = self.session.borrow().as_ref().map(|s| s.server.as_str().to_owned()) {
            self.settings.show(&layouts::in_use(&current_settings()), &server);
        }
    }

    /// Back to the chats.
    pub fn close_settings(&self) {
        if self.settings_open() {
            self.stack.set_visible_child_name("shell");
            self.shell.pane.focus();
        }
    }

    /// Changes the saved settings and draws the app with them.
    fn change_settings(&self, change: impl FnOnce(&mut Settings)) {
        let settings = if self.dev.is_some() {
            let mut s = current_settings();
            change(&mut s);
            DEV_SETTINGS.with(|d| d.replace(Some(s.clone())));
            s
        } else {
            let mut s = Settings::load();
            change(&mut s);
            s.save();
            current_settings()
        };
        apply_theme(&settings);
        if self.settings_open() {
            self.show_settings();
        }
    }

    /// `system`, `dark` or `light`.
    pub fn set_theme(&self, theme: &str) {
        self.change_settings(|s| s.theme = theme.to_owned());
        self.chose_look(true, false);
    }

    /// The size of the interface: saved at once, drawn at once, and named on the page for a
    /// moment. The conversation stays at the line it was at.
    pub fn change_size(self: &Rc<Self>, to: SizeKey) {
        let now = current_settings().size;
        self.set_size(match to {
            SizeKey::Larger => scale::step(now, true),
            SizeKey::Smaller => scale::step(now, false),
            SizeKey::Default => scale::DEFAULT,
        });
    }

    pub fn set_size(self: &Rc<Self>, percent: u32) {
        let percent = scale::size(percent);
        self.shell.pane.hold_place();
        self.change_settings(|s| s.size = percent);
        let serial = self.size_serial.get() + 1;
        self.size_serial.set(serial);
        self.size_note.set_label(&format!("{percent}%"));
        self.size_note.set_visible(true);
        let weak = Rc::downgrade(self);
        glib::spawn_future_local(async move {
            // Once it is laid out: a small window may not hold it that large.
            glib::timeout_future(std::time::Duration::from_millis(120)).await;
            let Some(app) = weak.upgrade().filter(|a| a.size_serial.get() == serial) else { return };
            if scale::drawn() < scale::factor() * 0.99 {
                app.size_note.set_label(&format!("{percent}%, but this window has room for {:.0}%", f64::from(percent) * scale::drawn() / scale::factor()));
            }
            drop(app);
            glib::timeout_future(std::time::Duration::from_millis(1100)).await;
            if let Some(app) = weak.upgrade().filter(|a| a.size_serial.get() == serial) {
                app.size_note.set_visible(false);
            }
        });
    }

    /// One of `style::ACCENTS` by name.
    pub fn set_accent(&self, accent: &str) {
        self.change_settings(|s| s.accent = accent.to_owned());
        self.chose_look(false, true);
    }

    /// A profile's own color on this machine, or `None` for its automatic one.
    pub fn set_profile_accent(self: &Rc<Self>, id: &str, accent: Option<&str>) {
        self.change_settings(|s| s.set_profile_accent(id, accent));
        self.draw_profiles();
    }

    /// Leaves the server: the connection ends, its token is taken out of the keyring and the
    /// first screen comes back with the address filled in. Saved chats and waiting messages stay.
    pub fn disconnect(self: &Rc<Self>) {
        let Some(server) = self.session.borrow().as_ref().map(|s| s.server.as_str().to_owned()) else { return };
        self.end_session();
        self.shell.pane.dictate.recordings().iter().for_each(|r| r.forget_all());
        self.connect.set_address(&server);
        self.show_connect(None);
        if self.dev.is_none() {
            files::clear_outside();
            rt::handle().spawn(async move { secrets::delete_token(&server).await });
        }
    }

    /// Ctrl+K: opens the search, or puts it away when it is open.
    pub fn toggle_search(self: &Rc<Self>) {
        if self.session.borrow().is_none() {
            return;
        }
        if self.shell.searching() {
            self.end_search();
        } else {
            self.shell.open_search();
        }
    }

    /// Closes the search and shows the chats again.
    pub fn end_search(self: &Rc<Self>) {
        if self.shell.searching() {
            self.search_serial.set(self.search_serial.get() + 1);
            self.shell.close_search();
            self.show_chats();
            self.shell.pane.focus();
        }
    }

    /// Looks for `query` in this profile's chats. Only the newest question's answer is drawn.
    pub fn search_for(self: &Rc<Self>, query: &str) {
        if !self.shell.searching() {
            return;
        }
        let serial = self.search_serial.get() + 1;
        self.search_serial.set(serial);
        let query = query.trim().to_owned();
        if query.is_empty() {
            return self.shell.set_results(&shell::Found::default(), "");
        }
        let Some((api, profile, on, need_archived)) = self.session.borrow().as_ref().map(|s| (s.api.clone(), s.profile.clone(), s.features.projects, s.archived.is_none())) else { return };
        // Names and titles are known here: they are listed at once. Messages come from the server.
        let local = move |app: &App, query: &str, messages: Vec<hearth_core::api::SearchHit>, listed: Listed| {
            let session = app.session.borrow();
            let Some(s) = session.as_ref() else { return shell::Found::default() };
            let (projects, archived) = if on { hearth_core::projects::search(query, &s.projects.list, s.archived.as_deref().unwrap_or(&[])) } else { Default::default() };
            let q = query.to_lowercase();
            let chats = s.chats.iter().filter(|c| c.title.to_lowercase().contains(&q)).cloned().collect();
            shell::Found { projects, chats, messages, archived, listed }
        };
        let short = query.chars().count() < 2;
        self.shell.set_results(&local(self, &query, Vec::new(), if short { Listed::Ready } else { Listed::Loading }), &query);
        // One letter is in nearly every message.
        if short {
            return;
        }
        let app = self.clone();
        glib::spawn_future_local(async move {
            let (asked, api2, profile2) = (query.clone(), api.clone(), profile.clone());
            // A search is when archived projects are read, so that they can be found.
            let (found, archived) = rt::net(async move {
                let archived = if on && need_archived { api2.archived_projects(&profile2).await.ok() } else { None };
                (api2.search(&profile2, &asked).await, archived)
            })
            .await;
            if let (Some(list), Some(s)) = (archived, app.session.borrow_mut().as_mut()) {
                if s.profile == profile {
                    s.archived = Some(list);
                }
            }
            if app.search_serial.get() != serial || !app.shell.searching() {
                return;
            }
            match found {
                // A title match is listed from the chats held here, project chats too.
                Ok(hits) => app.shell.set_results(&local(&app, &query, hits.into_iter().filter(|h| !h.title_match).collect(), Listed::Ready), &query),
                Err(_) => app.shell.set_results(&local(&app, &query, Vec::new(), Listed::Failed), &query),
            }
        });
    }

    /// Shows another profile: its chats, and new chats go into it.
    pub fn switch_profile(self: &Rc<Self>, id: &str) {
        self.end_search();
        self.flush_inbox();
        if self.shows_profile(id) {
            return;
        }
        self.flush_files();
        self.forget_files();
        self.forget_brain();
        self.forget_controls();
        {
            let mut session = self.session.borrow_mut();
            let Some(s) = session.as_mut() else { return };
            if s.profile == id {
                return;
            }
            s.profile = id.to_owned();
            s.chats.clear();
            s.statuses.clear();
            s.projects = Projects::new(id, Vec::new());
            s.archived = None;
            s.listed = Default::default();
            s.open_id = None;
            s.open_session = None;
            s.fresh = None;
            // This profile's own count is on its row from here on, and the one left is asked for.
            let mut others = std::mem::take(&mut s.inbox.others);
            others.remove(id);
            s.inbox = hearth_core::inbox::Inbox::of(id);
            s.inbox.others = others;
            s.files = files::fresh(id);
            s.brain = hearth_core::brain::Brain::of(id);
            s.controls = hearth_core::controls::Controls::of(id);
            s.not_sent.clear();
            self.shell.set_profiles(&s.profiles, id, &s.inbox.others);
        }
        self.set_view(View::Chat);
        self.shell.pane.set_chat(None, "", "");
        self.show_chats();
        self.change_settings(|s| s.profile = id.to_owned());
        let (app, generation) = (self.clone(), self.generation.get());
        glib::spawn_future_local(async move { app.refresh_chats(generation).await });
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ctrl_plus_minus_and_zero_change_the_size() {
        use gdk::Key;
        assert!([Key::plus, Key::equal, Key::KP_Add].iter().all(|k| size_key(*k) == Some(SizeKey::Larger)));
        assert!([Key::minus, Key::KP_Subtract].iter().all(|k| size_key(*k) == Some(SizeKey::Smaller)));
        assert!([Key::_0, Key::KP_0].iter().all(|k| size_key(*k) == Some(SizeKey::Default)));
        assert_eq!([Key::n, Key::k, Key::_1].map(size_key), [None; 3]);
    }

    #[test]
    fn esc_closes_the_nearest_thing_and_stops_only_from_the_chat() {
        assert_eq!(escape_does(true, true, Side::First, true, true), Esc::Leave, "a popover takes it");
        assert_eq!(escape_does(false, true, Side::First, true, true), Esc::EndSearch, "then the search");
        assert_eq!(escape_does(false, false, Side::Closed, true, true), Esc::Stop);
        assert_eq!(escape_does(false, false, Side::First, false, true), Esc::ClosePanel, "in the panel it never stops a run");
        assert_eq!(escape_does(false, false, Side::Beside, true, true), Esc::Stop, "in the chat the run comes first");
        assert_eq!(escape_does(false, false, Side::Beside, true, false), Esc::ClosePanel);
        assert_eq!(escape_does(false, false, Side::Beside, false, true), Esc::ClosePanel, "and from the list");
        assert_eq!(escape_does(false, false, Side::Closed, false, true), Esc::Leave, "not from the list");
        assert_eq!(escape_does(false, false, Side::Closed, true, false), Esc::Leave);
    }
}
