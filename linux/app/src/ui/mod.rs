//! The window. `App` holds the two screens (first connection, the shell) and the live session.
//!
//! The UI layer is thin on purpose: every decision (what a chat shows, what happens to a
//! message, what the box holds) is made in `hearth-core` and arrives here as a ready
//! [`ChatView`](hearth_core::chat::ChatView); the files in this folder only turn it into widgets.

mod blocks;
mod chat_pane;
mod connect;
mod devshot;
mod shell;

use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use std::rc::Rc;

use adw::prelude::*;
use gtk::{gdk, glib};

use hearth_core::api::{apply_chat_change, Api, ChatSummary};
use hearth_core::cache::Cache;
use hearth_core::chat::{Chat, ChatOptions};
use hearth_core::link::{Link, LinkOptions, LinkState, StopReason};
use hearth_core::wire::Push;
use hearth_core::{secrets, ServerUrl};

use crate::settings::Settings;
use crate::{rt, style};

thread_local! {
    static STYLE: gtk::CssProvider = gtk::CssProvider::new();
}

/// Dev only: `HEARTH_THEME=light|dark|system` overrides the saved theme (screenshots).
fn theme_override() -> Option<String> {
    std::env::var("HEARTH_THEME").ok().filter(|t| !t.is_empty())
}

fn apply_theme(settings: &Settings) {
    let sm = adw::StyleManager::default();
    sm.set_color_scheme(match settings.theme.as_str() {
        "light" => adw::ColorScheme::ForceLight,
        "system" => adw::ColorScheme::Default,
        _ => adw::ColorScheme::ForceDark,
    });
    let dark = settings.dark(sm.is_dark());
    STYLE.with(|p| p.load_from_string(&style::css(dark)));
}

fn current_settings() -> Settings {
    let mut s = Settings::load();
    if let Some(t) = theme_override() {
        s.theme = t;
    }
    s
}

/// Loads the stylesheet and the theme. Called once at startup.
pub fn setup_style() {
    apply_theme(&current_settings());
    if let Some(display) = gdk::Display::default() {
        let provider = STYLE.with(|p| p.clone());
        gtk::style_context_add_provider_for_display(&display, &provider, gtk::STYLE_PROVIDER_PRIORITY_APPLICATION);
    }
    // "System" follows the desktop when it flips.
    adw::StyleManager::default().connect_dark_notify(|_| apply_theme(&current_settings()));
}

/// A connection to one server and what is known about it.
pub struct Session {
    pub server: ServerUrl,
    pub api: Api,
    pub link: Link,
    pub profile: String,
    pub chats: Vec<ChatSummary>,
    pub open_id: Option<String>,
    /// The newest status heard for each chat (`sessions.status`).
    pub statuses: HashMap<String, String>,
}

pub struct App {
    pub window: adw::ApplicationWindow,
    stack: gtk::Stack,
    pub connect: connect::ConnectPage,
    pub shell: shell::Shell,
    pub session: RefCell<Option<Session>>,
    /// Counts sessions, so tasks of an old one stop.
    generation: Cell<u64>,
    /// Dev only: a server and token from the environment (a pretend server); the keyring and
    /// the saved-copy folder are left alone.
    pub dev: Option<(String, String)>,
}

fn dev_server() -> Option<(String, String)> {
    let server = std::env::var("HEARTH_DEV_SERVER").ok().filter(|s| !s.is_empty())?;
    Some((server, std::env::var("HEARTH_DEV_TOKEN").unwrap_or_default()))
}

pub fn activate(application: &adw::Application) {
    if let Some(w) = application.active_window() {
        return w.present();
    }
    let window = adw::ApplicationWindow::builder().application(application).title("Hearth").default_width(1180).default_height(780).build();
    window.set_size_request(360, 480);
    if let Some((w, h)) = devshot::forced_size() {
        window.set_default_size(w, h);
    }
    let stack = gtk::Stack::new();
    stack.set_transition_type(gtk::StackTransitionType::Crossfade);
    window.set_content(Some(&stack));

    let connect = connect::ConnectPage::new();
    let shell = shell::Shell::new(&window);
    stack.add_named(&connect.root, Some("connect"));
    stack.add_named(&shell.root, Some("shell"));

    let app = Rc::new(App { window: window.clone(), stack, connect, shell, session: RefCell::new(None), generation: Cell::new(0), dev: dev_server() });
    connect::wire(&app);
    shell::wire(&app);
    shortcuts(&app);

    app.show_connect(None);
    window.present();

    if devshot::start(&app) {
        return;
    }
    let app2 = app.clone();
    glib::spawn_future_local(async move { app2.resume().await });
}

fn shortcuts(app: &Rc<App>) {
    let keys = gtk::EventControllerKey::new();
    keys.set_propagation_phase(gtk::PropagationPhase::Capture);
    let app2 = app.clone();
    keys.connect_key_pressed(move |_, key, _, mods| {
        let ctrl = mods.contains(gdk::ModifierType::CONTROL_MASK);
        match key {
            gdk::Key::n if ctrl => app2.new_chat(),
            gdk::Key::q if ctrl => app2.window.close(),
            gdk::Key::Escape if app2.shell.pane.is_running() => app2.shell.pane.stop(),
            _ => return glib::Propagation::Proceed,
        }
        glib::Propagation::Stop
    });
    app.window.add_controller(keys);
}

impl App {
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
        if let Some(token) = rt::net(async move { secrets::load_token(&key).await }).await {
            self.start_session(server, token);
        }
    }

    /// Checks address and token, stores them, and opens the shell. Errors land on the connect screen.
    pub async fn connect_with(self: &Rc<Self>, address: String, token: String) {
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
        if self.dev.is_none() {
            let (key, secret) = (server.as_str().to_owned(), token.clone());
            if let Err(e) = rt::net(async move { secrets::store_token(&key, &secret).await }).await {
                return self.show_connect(Some(&e));
            }
            let mut settings = Settings::load();
            settings.server = server.as_str().to_owned();
            settings.save();
        }
        self.start_session(server, token);
    }

    fn start_session(self: &Rc<Self>, server: ServerUrl, token: String) {
        self.end_session();
        let generation = self.generation.get();
        let api = Api::new(server.clone(), token.clone());
        let link = Link::start(&rt::handle(), server.clone(), token, LinkOptions::default());
        let mut states = link.state();
        let mut pushes = link.subscribe();
        *self.session.borrow_mut() = Some(Session { server, api, link, profile: String::new(), chats: Vec::new(), open_id: None, statuses: HashMap::new() });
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
                match state {
                    LinkState::Online(_) => {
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
                        if let Some(s) = app.session.borrow_mut().as_mut() {
                            let profile = s.profile.clone();
                            apply_chat_change(&mut s.chats, &frame, &profile);
                        }
                        app.show_chats();
                    }
                    Ok(Push::Status { session, status }) => {
                        if let Some(s) = app.session.borrow_mut().as_mut() {
                            s.statuses.insert(session, status);
                        }
                        app.show_chats();
                    }
                    Ok(Push::Lost) | Err(RecvError::Lagged(_)) => app.refresh_chats(generation).await,
                    Ok(_) => {}
                    Err(RecvError::Closed) => break,
                }
            }
        });
    }

    /// Closes the open chat and the connection.
    pub fn end_session(&self) {
        self.generation.set(self.generation.get() + 1);
        self.shell.pane.set_chat(None, "");
        if let Some(s) = self.session.borrow_mut().take() {
            s.link.shutdown();
        }
        self.shell.set_chats(&[], None, &HashMap::new());
    }

    async fn refresh_chats(self: &Rc<Self>, generation: u64) {
        let Some(api) = self.session.borrow().as_ref().map(|s| s.api.clone()) else { return };
        let known = self.session.borrow().as_ref().map(|s| s.profile.clone()).unwrap_or_default();
        let result = rt::net(async move {
            let profile = if known.is_empty() { api.profiles().await.map(|(_, active)| active).unwrap_or_default() } else { known };
            api.chats(&profile).await.map(|chats| (profile, chats))
        })
        .await;
        if self.generation.get() != generation {
            return;
        }
        let Ok((profile, chats)) = result else { return };
        let first = chats.first().map(|c| c.id.clone());
        let nothing_open = {
            let mut session = self.session.borrow_mut();
            let Some(s) = session.as_mut() else { return };
            s.profile = profile;
            s.chats = chats;
            s.statuses.clear();
            s.open_id.is_none()
        };
        self.show_chats();
        // A wide window opens on the newest chat; a narrow one stays on the list it shows.
        if nothing_open {
            if let Some(id) = first {
                self.open_chat(&id, false);
            }
        }
    }

    fn show_chats(&self) {
        if let Some(s) = self.session.borrow().as_ref() {
            self.shell.set_chats(&s.chats, s.open_id.as_deref(), &s.statuses);
            if let Some(open) = s.open_id.as_deref().and_then(|id| s.chats.iter().find(|c| c.id == id)) {
                self.shell.pane.set_title(&open.display_title());
            }
        }
    }

    /// Opens a chat in the conversation pane. `by_hand` is true when the person picked it.
    pub fn open_chat(self: &Rc<Self>, id: &str, by_hand: bool) {
        let opened = {
            let mut session = self.session.borrow_mut();
            let Some(s) = session.as_mut() else { return };
            if s.open_id.as_deref() == Some(id) {
                None
            } else {
                let title = s.chats.iter().find(|c| c.id == id).map(|c| c.display_title()).unwrap_or_default();
                let cache = if self.dev.is_some() { None } else { Cache::default_location() };
                let chat = Chat::open(&rt::handle(), s.link.clone(), s.server.as_str(), id, cache, ChatOptions::default());
                s.open_id = Some(id.to_owned());
                Some((chat, title))
            }
        };
        if let Some((chat, title)) = opened {
            self.shell.pane.set_chat(Some(chat), &title);
            self.show_chats();
        }
        if by_hand {
            self.shell.close_drawer();
            self.shell.pane.focus();
        }
    }

    /// Starts a new chat and opens it.
    pub fn new_chat(self: &Rc<Self>) {
        let Some((api, profile)) = self.session.borrow().as_ref().map(|s| (s.api.clone(), s.profile.clone())) else { return };
        let generation = self.generation.get();
        let app = self.clone();
        glib::spawn_future_local(async move {
            let made = rt::net(async move { api.create_chat(&profile).await }).await;
            if app.generation.get() != generation {
                return;
            }
            match made {
                Ok(chat) => {
                    let id = chat.id.clone();
                    if let Some(s) = app.session.borrow_mut().as_mut() {
                        if !s.chats.iter().any(|c| c.id == id) {
                            s.chats.insert(s.chats.iter().take_while(|c| c.pinned).count(), chat);
                        }
                    }
                    app.open_chat(&id, true);
                }
                Err(e) => app.shell.pane.show_notice(&e.plain()),
            }
        });
    }
}
