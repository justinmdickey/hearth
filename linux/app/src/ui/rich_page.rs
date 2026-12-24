//! A page the assistant wrote, and Mermaid diagrams, in a locked-down web view.
//!
//! A page is hostile until proven otherwise, and it is never proven. It has no network (its own
//! policy, the engine's filter and a proxy that leads nowhere), no storage, no file, no way to
//! call the app, and the web engine's sandbox around it. Without that sandbox no page is drawn.
//! Few run at a time: only near what is seen, at most [`MOST`].

use std::cell::{Cell, RefCell};
use std::rc::{Rc, Weak};
use std::time::Duration;

use adw::prelude::*;
use gtk::{gdk, gio, glib, gsk};
use webkit::prelude::*;

use hearth_core::approval;
use hearth_core::rich_page::{self as rules, Colors, LinkGate, FILTER, POLICY};

use super::panel::{self, NewTab};
use super::rich::{action, column, plate, row, words, Env};
use super::rich_pick::Whole;
use super::{blocks, rich_media, scale};
use crate::style;

/// Pages in the chat that run at the same time.
const MOST: usize = 3;
/// A page this near to what is seen starts, so that it is there when it comes into view.
const NEAR: f64 = 500.0;
/// The scrolling rests this long before a page starts.
const REST_MS: u64 = 150;
/// A page that does not answer for this long has hung.
const HUNG: Duration = Duration::from_secs(10);
/// What asks a page something runs in a world of its own, which the page cannot reach.
const WORLD: Option<&str> = Some("hearth");

const HEIGHT: &str = "(() => { const b = document.body; if (!b) return 0; return b.getBoundingClientRect().bottom + scrollY + (parseFloat(getComputedStyle(b).marginBottom) || 0); })()";
const FOCUSED: &str = "!!document.activeElement && document.activeElement !== document.body && document.activeElement !== document.documentElement";

const UNSAFE: &str = "Pages can't be shown safely on this computer";
const STOPPED: &str = "This page stopped";

// ---- the lock ----

enum Guard {
    Asking,
    Ready(webkit::UserContentFilter),
    /// The sandbox or the filter is not there: no page is drawn in this run.
    Missing,
}

thread_local! {
    static GUARD: RefCell<Option<Guard>> = const { RefCell::new(None) };
    static LOOK: RefCell<(bool, Colors)> = RefCell::new((true, colors(true, "")));
    static PAGES: RefCell<Vec<Weak<Page>>> = const { RefCell::new(Vec::new()) };
    /// The page that is open large, by its place in the chat.
    static LARGE: RefCell<Vec<(String, Rc<Page>)>> = const { RefCell::new(Vec::new()) };
    /// What the web engine makes of a pixel by itself: it follows the desktop's text scaling, or
    /// the screen's size, which the interface has in its own factor already. Measured on a page.
    static OWN: Cell<f64> = const { Cell::new(1.0) };
    static WAITING: RefCell<Option<glib::SourceId>> = const { RefCell::new(None) };
    static DIAGRAMS: RefCell<Vec<Box<dyn Fn() -> bool>>> = const { RefCell::new(Vec::new()) };
    static DRAWN: RefCell<Vec<(String, gdk::Texture)>> = const { RefCell::new(Vec::new()) };
}

fn colors(dark: bool, accent: &str) -> Colors {
    let p = style::palette(dark);
    let accent = style::accent_text(dark, accent);
    let [bg, surface, text, muted, accent, hairline] = [p.bg, p.surface, p.text, p.text2, accent, p.hairline].map(str::to_owned);
    Colors { bg, surface, text, muted, accent, hairline }
}

/// The theme or the accent changed: the pages that run get the new sheet, and keep their place.
pub fn recolor(dark: bool, accent: &str) {
    let new = (dark, colors(dark, accent));
    if LOOK.with(|l| *l.borrow() == new) {
        return;
    }
    let sheet = rules::css(&new.1);
    LOOK.with(|l| l.replace(new));
    for p in pages() {
        p.still.set_paintable(gdk::Paintable::NONE);
        if let Some(v) = &*p.view.borrow() {
            v.evaluate_javascript(&format!("(() => {{ const s = document.querySelector('head style'); if (s) s.textContent = {}; }})()", quoted(&sheet)), WORLD, None, gio::Cancellable::NONE, |_| {});
        }
    }
    let all = DIAGRAMS.take();
    let mut alive: Vec<_> = all.into_iter().filter(|d| d()).collect();
    DIAGRAMS.with(|d| d.borrow_mut().append(&mut alive));
}

fn quoted(s: &str) -> String {
    serde_json::Value::from(s).to_string()
}

/// The web engine starts its processes in bubblewrap and gives up with the whole program when
/// that does not work, so this tries it first, the same way: asking for more than the engine does
/// (a user namespace) can work where the engine then fails.
fn sandbox_works() -> bool {
    // Set at a person's desk, this takes the sandbox away without a word.
    if std::env::var_os("WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS").is_some_and(|v| v != "0") {
        return false;
    }
    let runs = |program: &str, args: &[&str]| std::process::Command::new(program).args(args).stdin(std::process::Stdio::null()).stdout(std::process::Stdio::null()).stderr(std::process::Stdio::null()).status().is_ok_and(|s| s.success());
    let wrap = ["--die-with-parent", "--unshare-pid", "--unshare-uts", "--unshare-ipc", "--unshare-net", "--ro-bind", "/", "/", "--proc", "/proc", "--dev", "/dev", "true"];
    runs("bwrap", &wrap) && runs("xdg-dbus-proxy", &["--version"])
}

/// The filter, once the sandbox is known to work; None when a page cannot be drawn safely.
async fn guard() -> Option<webkit::UserContentFilter> {
    loop {
        let known = GUARD.with(|g| match &*g.borrow() {
            None => None,
            Some(Guard::Asking) => Some(None),
            Some(Guard::Ready(f)) => Some(Some(Some(f.clone()))),
            Some(Guard::Missing) => Some(Some(None)),
        });
        match known {
            Some(Some(answer)) => return answer,
            Some(None) => glib::timeout_future(Duration::from_millis(30)).await,
            None => {
                GUARD.with(|g| g.replace(Some(Guard::Asking)));
                let made = if gio::spawn_blocking(sandbox_works).await.unwrap_or(false) {
                    let dir = glib::user_cache_dir().join("hearth").join("pages");
                    let store = webkit::UserContentFilterStore::new(&dir.to_string_lossy());
                    store.save_future("nothing-from-outside", &glib::Bytes::from_static(FILTER.as_bytes())).await.ok()
                } else {
                    None
                };
                GUARD.with(|g| g.replace(Some(made.map_or(Guard::Missing, Guard::Ready))));
            }
        }
    }
}

/// A web view with everything off that can reach out of it. Each has a session of its own, which
/// is kept in memory and gone with it.
fn locked(filter: &webkit::UserContentFilter) -> webkit::WebView {
    let session = webkit::NetworkSession::new_ephemeral();
    // Nothing listens there. The engine's own filter comes first; this is what stands behind it.
    session.set_proxy_settings(webkit::NetworkProxyMode::Custom, Some(&webkit::NetworkProxySettings::new(Some("http://127.0.0.1:9"), &[])));
    session.connect_download_started(|_, d| d.cancel());
    if let Some(c) = session.cookie_manager() {
        c.set_accept_policy(webkit::CookieAcceptPolicy::Never);
    }
    let content = webkit::UserContentManager::new();
    content.add_filter(filter);
    let settings = webkit::Settings::builder()
        .allow_file_access_from_file_urls(false)
        .allow_universal_access_from_file_urls(false)
        .allow_top_navigation_to_data_urls(false)
        .allow_modal_dialogs(false)
        .disable_web_security(false)
        .enable_back_forward_navigation_gestures(false)
        .enable_developer_extras(false)
        .enable_encrypted_media(false)
        .enable_fullscreen(false)
        .enable_html5_database(false)
        .enable_html5_local_storage(false)
        .enable_media_stream(false)
        .enable_page_cache(false)
        .enable_site_specific_quirks(false)
        .enable_webgl(false)
        .enable_webrtc(false)
        .javascript_can_access_clipboard(false)
        .javascript_can_open_windows_automatically(false)
        .media_playback_requires_user_gesture(true)
        // The card's memory belongs to other things, and the graphics driver to the trusted.
        .hardware_acceleration_policy(webkit::HardwareAccelerationPolicy::Never)
        .build();
    let v = webkit::WebView::builder().network_session(&session).user_content_manager(&content).settings(&settings).default_content_security_policy(POLICY).build();
    v.connect_create(|_, _| None);
    v.connect_permission_request(|_, r| {
        r.deny();
        true
    });
    v.connect_query_permission_state(|_, q| {
        q.finish(webkit::PermissionState::Denied);
        true
    });
    v.connect_script_dialog(|_, _| true);
    v.connect_run_file_chooser(|_, r| {
        r.cancel();
        true
    });
    v.connect_show_notification(|_, _| true);
    v.connect_authenticate(|_, r| {
        r.cancel();
        true
    });
    v.connect_print(|_, _| true);
    v.connect_enter_fullscreen(|_| true);
    v.connect_context_menu(|_, menu, _| {
        use webkit::ContextMenuAction as A;
        let keep = [A::Copy, A::SelectAll];
        menu.items().iter().filter(|i| !keep.contains(&i.stock_action())).for_each(|i| menu.remove(i));
        menu.items().is_empty()
    });
    v
}

/// Lets the view load the one document it is given; everything else is refused, and `link` hears
/// of it when it was an address: (address, by a real gesture).
fn only_first(v: &webkit::WebView, link: impl Fn(&str, bool) + 'static) {
    let loaded = Cell::new(false);
    v.connect_decide_policy(move |_, d, kind| {
        if let Some(r) = d.downcast_ref::<webkit::ResponsePolicyDecision>() {
            let ok = r.request().and_then(|r| r.uri()).is_some_and(|u| rules::allowed(&u));
            if ok && r.is_mime_type_supported() {
                d.use_();
            } else {
                d.ignore();
            }
            return true;
        }
        let action = d.downcast_ref::<webkit::NavigationPolicyDecision>().and_then(|n| n.navigation_action());
        let uri = action.as_ref().and_then(|a| a.request()).and_then(|r| r.uri()).unwrap_or_default();
        let here = kind == webkit::PolicyDecisionType::NavigationAction;
        if here && uri == "about:blank" && !loaded.replace(true) || here && uri.starts_with("about:blank#") {
            d.use_();
            return true;
        }
        d.ignore();
        link(&uri, action.is_some_and(|a| a.is_user_gesture()));
        true
    });
}

// ---- a web view inside the scaled interface ----

mod imp {
    use super::*;

    /// Holds a web view at the size of the screen's own pixels: the interface around it is drawn
    /// larger, which would blur the page, so the page is laid out larger instead.
    #[derive(Default)]
    pub struct Sharp {
        pub view: RefCell<Option<webkit::WebView>>,
        /// 0: as tall as there is room.
        pub tall: Cell<i32>,
    }

    #[glib::object_subclass]
    impl ObjectSubclass for Sharp {
        const NAME: &'static str = "HearthSharp";
        type Type = super::Sharp;
        type ParentType = gtk::Widget;
    }

    impl ObjectImpl for Sharp {
        fn dispose(&self) {
            if let Some(v) = self.view.take() {
                v.unparent();
            }
        }
    }

    impl WidgetImpl for Sharp {
        fn measure(&self, orientation: gtk::Orientation, _for_size: i32) -> (i32, i32, i32, i32) {
            let n = if orientation == gtk::Orientation::Vertical { self.tall.get() } else { 0 };
            (n, n, -1, -1)
        }

        fn size_allocate(&self, width: i32, height: i32, _baseline: i32) {
            let view = self.view.borrow();
            let Some(v) = view.as_ref() else { return };
            let z = scale::drawn();
            let zoom = z / OWN.with(Cell::get);
            if (v.zoom_level() - zoom).abs() > 0.001 {
                v.set_zoom_level(zoom);
            }
            let size = |n: i32| (f64::from(n) * z).round().max(1.0) as i32;
            let _ = v.measure(gtk::Orientation::Horizontal, -1);
            let small = (1.0 / z) as f32;
            v.allocate(size(width), size(height), -1, Some(gsk::Transform::new().scale(small, small)));
        }
    }
}

use gtk::subclass::prelude::*;

glib::wrapper! {
    pub struct Sharp(ObjectSubclass<imp::Sharp>) @extends gtk::Widget, @implements gtk::Accessible, gtk::Buildable, gtk::ConstraintTarget;
}

impl Sharp {
    fn new(tall: i32) -> Sharp {
        let s: Sharp = glib::Object::new();
        s.set_overflow(gtk::Overflow::Hidden);
        s.set_hexpand(true);
        s.imp().tall.set(tall);
        s
    }

    fn set_tall(&self, tall: i32) {
        if self.imp().tall.replace(tall) != tall {
            self.queue_resize();
        }
    }

    fn hold(&self, view: Option<&webkit::WebView>) {
        if let Some(old) = self.imp().view.take() {
            old.unparent();
        }
        if let Some(v) = view {
            v.set_parent(self);
            self.imp().view.replace(Some(v.clone()));
        }
        self.queue_resize();
    }
}

// ---- a page ----

/// One page: what draws it, and what may come out of it.
pub struct Page {
    env: Rc<Env>,
    title: String,
    html: String,
    /// Its place in the chat.
    key: String,
    /// The view with what lies over it: moves between the chat and the large one.
    root: gtk::Overlay,
    sharp: Sharp,
    /// How it last looked, while it does not run.
    still: gtk::Picture,
    over: gtk::Box,
    pub view: RefCell<Option<webkit::WebView>>,
    starting: Cell<bool>,
    /// It stopped or cannot run: only the person starts it again.
    off: Cell<bool>,
    gate: RefCell<LinkGate>,
    /// What gets the keyboard when the person leaves the page.
    way_out: RefCell<Option<glib::WeakRef<gtk::Widget>>>,
    /// The card in the chat, redrawn when the page opens large and comes back.
    moved: RefCell<Option<Box<dyn Fn()>>>,
}

fn now_ms() -> i64 {
    glib::monotonic_time() / 1000
}

pub fn pages() -> Vec<Rc<Page>> {
    PAGES.with(|p| {
        p.borrow_mut().retain(|p| p.strong_count() > 0);
        p.borrow().iter().filter_map(Weak::upgrade).collect()
    })
}

impl Page {
    fn new(env: &Rc<Env>, title: &str, html: &str, key: &str) -> Rc<Page> {
        let tall = env.recall(&format!("{key}#tall")).and_then(|t| t.parse().ok()).unwrap_or(rules::TALL_FIRST);
        let sharp = Sharp::new(tall);
        let still = gtk::Picture::builder().content_fit(gtk::ContentFit::Cover).can_target(false).build();
        let over = column(0);
        over.set_visible(false);
        let root = gtk::Overlay::builder().child(&sharp).build();
        root.add_css_class("page");
        root.set_overflow(gtk::Overflow::Hidden);
        root.add_overlay(&still);
        root.add_overlay(&over);
        let page = Rc::new(Page {
            env: env.clone(),
            title: title.to_owned(),
            html: html.to_owned(),
            key: key.to_owned(),
            root,
            sharp,
            still,
            over,
            view: RefCell::default(),
            starting: Cell::default(),
            off: Cell::default(),
            gate: RefCell::default(),
            way_out: RefCell::default(),
            moved: RefCell::default(),
        });
        PAGES.with(|p| p.borrow_mut().push(Rc::downgrade(&page)));
        page.root.connect_map(|r| {
            watch_scroll(r);
            soon();
        });
        page.root.connect_unmap(|_| soon());
        let keys = gtk::EventControllerKey::new();
        keys.set_propagation_phase(gtk::PropagationPhase::Capture);
        let weak = Rc::downgrade(&page);
        keys.connect_key_pressed(move |_, key, _, _| {
            let Some(p) = weak.upgrade() else { return glib::Propagation::Proceed };
            match key {
                gdk::Key::Escape => {
                    p.leave();
                    return glib::Propagation::Stop;
                }
                gdk::Key::Tab | gdk::Key::ISO_Left_Tab => p.tabbed(),
                _ => {}
            }
            glib::Propagation::Proceed
        });
        page.root.add_controller(keys);
        page
    }

    /// The person pressed in it.
    pub fn touched(&self) {
        self.gate.borrow_mut().touched();
    }

    /// How high it stands in the chat.
    pub fn tall(&self) -> i32 {
        self.sharp.imp().tall.get()
    }

    pub fn width(&self) -> i32 {
        self.sharp.width()
    }

    pub fn is_large(&self) -> bool {
        self.sharp.imp().tall.get() == 0
    }

    pub fn is_running(&self) -> bool {
        self.view.borrow().is_some()
    }

    /// The keyboard goes back to the app.
    pub fn leave(&self) {
        if self.asking() {
            return self.answer(None);
        }
        if let Some(w) = self.way_out.borrow().as_ref().and_then(|w| w.upgrade()) {
            w.grab_focus();
        }
    }

    /// Tab walks through the page's own controls; after the last one it leaves the page, which
    /// the web engine by itself does not do.
    fn tabbed(self: &Rc<Self>) {
        let weak = Rc::downgrade(self);
        glib::timeout_add_local_once(Duration::from_millis(60), move || {
            let Some((p, v)) = weak.upgrade().and_then(|p| p.view.borrow().clone().map(|v| (p.clone(), v))) else { return };
            v.evaluate_javascript(FOCUSED, WORLD, None, gio::Cancellable::NONE, move |r| {
                if r.is_ok_and(|v| !v.to_boolean()) {
                    p.leave();
                }
            });
        });
    }

    fn start(self: &Rc<Self>) {
        if self.is_running() || self.off.get() || self.starting.replace(true) {
            return;
        }
        let weak = Rc::downgrade(self);
        glib::spawn_future_local(async move {
            let filter = guard().await;
            let Some(p) = weak.upgrade() else { return };
            p.starting.set(false);
            match filter {
                Some(f) => p.run(&f),
                None => {
                    p.off.set(true);
                    p.say(UNSAFE, false);
                }
            }
        });
    }

    fn run(self: &Rc<Self>, filter: &webkit::UserContentFilter) {
        let v = locked(filter);
        v.update_property(&[gtk::accessible::Property::Label(&self.title)]);
        let look = LOOK.with(|l| l.borrow().1.clone());
        if let Ok(bg) = gdk::RGBA::parse(&look.bg) {
            v.set_background_color(&bg);
        }
        let weak = Rc::downgrade(self);
        only_first(&v, move |url, gesture| {
            if let Some(p) = weak.upgrade() {
                p.offered(url, gesture);
            }
        });
        let press = gtk::GestureClick::builder().button(0).propagation_phase(gtk::PropagationPhase::Capture).build();
        let weak = Rc::downgrade(self);
        press.connect_pressed(move |_, _, _, _| {
            if let Some(p) = weak.upgrade() {
                p.touched();
            }
        });
        v.add_controller(press);
        let weak = Rc::downgrade(self);
        v.connect_load_changed(move |_, e| {
            if let (webkit::LoadEvent::Finished, Some(p)) = (e, weak.upgrade()) {
                p.loaded();
            }
        });
        let weak = Rc::downgrade(self);
        v.connect_web_process_terminated(move |v, _| {
            // It is told of its own end too when this app ends it: then it is not the one held.
            // Later, because this can come in the middle of a call to it.
            let (weak, v) = (weak.clone(), v.clone());
            glib::idle_add_local_once(move || {
                if let Some(p) = weak.upgrade() {
                    let ours = p.view.borrow().as_ref() == Some(&v);
                    if ours {
                        p.broke();
                    }
                }
            });
        });
        self.sharp.hold(Some(&v));
        self.wheel(&v);
        v.load_html(&rules::build(&self.html, &look), None);
        self.view.replace(Some(v));
    }

    /// In the chat the wheel belongs to the chat; large, to the page.
    fn wheel(&self, v: &webkit::WebView) {
        let phase = if self.is_large() { gtk::PropagationPhase::Bubble } else { gtk::PropagationPhase::None };
        for c in v.observe_controllers().iter::<glib::Object>().flatten().filter_map(|c| c.downcast::<gtk::EventControllerScroll>().ok()) {
            c.set_propagation_phase(phase);
        }
    }

    fn loaded(self: &Rc<Self>) {
        let Some(v) = self.view.borrow().clone() else { return };
        let weak = Rc::downgrade(self);
        let view = v.clone();
        v.evaluate_javascript("innerWidth", WORLD, None, gio::Cancellable::NONE, move |r| {
            let Some(p) = weak.upgrade() else { return };
            let own = r.map_or(0.0, |w| f64::from(view.width()) / (w.to_double() * view.zoom_level()));
            if (0.1..10.0).contains(&own) && (own / OWN.with(|o| o.get()) - 1.0).abs() > 0.02 {
                OWN.with(|o| o.set(own));
                pages().iter().for_each(|p| p.sharp.queue_allocate());
            }
            p.still.set_paintable(gdk::Paintable::NONE);
        });
        // Its scripts may still add to it.
        for ms in [0, 400, 1500] {
            let weak = Rc::downgrade(self);
            glib::timeout_add_local_once(Duration::from_millis(ms), move || {
                if let Some(p) = weak.upgrade() {
                    p.look_at_height();
                }
            });
        }
    }

    fn look_at_height(self: &Rc<Self>) {
        let Some(v) = self.view.borrow().clone() else { return };
        let answered = Rc::new(Cell::new(false));
        let (weak, seen) = (Rc::downgrade(self), answered.clone());
        v.evaluate_javascript(HEIGHT, WORLD, None, gio::Cancellable::NONE, move |r| {
            seen.set(true);
            let (Some(p), Ok(said)) = (weak.upgrade(), r) else { return };
            let tall = rules::height(said.to_double());
            p.env.remember(&format!("{}#tall", p.key), tall.to_string());
            if !p.is_large() && !p.asking() {
                p.sharp.set_tall(tall);
            }
        });
        let (weak, v) = (Rc::downgrade(self), v.downgrade());
        glib::timeout_add_local_once(HUNG, move || {
            if let (false, Some(p), Some(v)) = (answered.get(), weak.upgrade(), v.upgrade()) {
                if p.view.borrow().as_ref() == Some(&v) {
                    p.broke();
                }
            }
        });
    }

    /// Lets the page go, with a picture of it in its place.
    fn rest(&self) {
        if let Some(v) = self.view.take() {
            if self.root.is_mapped() || self.root.width() > 0 {
                self.still.set_paintable(Some(&gtk::WidgetPaintable::new(Some(&v)).current_image()));
            }
            self.answer(None);
            self.sharp.hold(None);
            v.terminate_web_process();
        }
    }

    fn broke(self: &Rc<Self>) {
        self.off.set(true);
        self.rest();
        self.still.set_paintable(gdk::Paintable::NONE);
        self.say(STOPPED, true);
    }

    /// A sentence where the page would be.
    fn say(self: &Rc<Self>, what: &str, again: bool) {
        let said = column(12);
        said.set_valign(gtk::Align::Center);
        said.set_halign(gtk::Align::Center);
        said.set_vexpand(true);
        said.append(&words(what, &["dim"]));
        if again {
            let b = action("Try again");
            b.set_halign(gtk::Align::Center);
            let weak = Rc::downgrade(self);
            b.connect_clicked(move |_| {
                if let Some(p) = weak.upgrade() {
                    p.off.set(false);
                    p.cover(None);
                    p.start();
                }
            });
            said.append(&b);
        }
        if !self.is_large() {
            self.sharp.set_tall(120);
        }
        self.cover(Some(said.upcast_ref()));
    }

    fn cover(&self, w: Option<&gtk::Widget>) {
        while let Some(c) = self.over.first_child() {
            self.over.remove(&c);
        }
        if let Some(w) = w {
            self.over.append(w);
        }
        self.over.set_visible(w.is_some());
    }

    fn asking(&self) -> bool {
        self.over.first_child().is_some_and(|c| c.has_css_class("ask-link"))
    }

    // ---- a link out of it ----

    pub fn offered(self: &Rc<Self>, url: &str, gesture: bool) {
        if !self.gate.borrow_mut().offer(url, gesture, now_ms()) {
            return;
        }
        let ask = plate(12);
        ask.add_css_class("ask-link");
        ask.set_valign(gtk::Align::Center);
        ask.set_vexpand(true);
        ask.append(&words("Open in browser?", &["dim"]));
        ask.append(&words(&rules::host(url).unwrap_or_default(), &["big-host"]));
        let address = words(&approval::visible(url), &["mono", "dim"]);
        address.set_wrap_mode(gtk::pango::WrapMode::Char);
        let scroll = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).propagate_natural_height(true).max_content_height(100).child(&address).build();
        ask.append(&scroll);
        if let Some(note) = rules::long_note(url) {
            ask.append(&words(&note, &["small", "warning-text"]));
        }
        let line = row(8);
        line.set_halign(gtk::Align::End);
        let (cancel, open) = (action("Cancel"), action("Open"));
        let weak = Rc::downgrade(self);
        cancel.connect_clicked(move |_| {
            if let Some(p) = weak.upgrade() {
                p.answer(None);
            }
        });
        let (weak, url) = (Rc::downgrade(self), url.to_owned());
        open.connect_clicked(move |_| {
            if let Some(p) = weak.upgrade() {
                p.answer(Some(&url));
            }
        });
        line.append(&cancel);
        line.append(&open);
        ask.append(&line);
        self.cover(Some(ask.upcast_ref()));
        if !self.is_large() {
            // Room for the question in a page of two lines.
            let need = ask.measure(gtk::Orientation::Vertical, self.root.width().max(1)).1 + 24;
            self.sharp.set_tall(self.sharp.imp().tall.get().max(need));
        }
        cancel.grab_focus();
    }

    fn answer(&self, open: Option<&str>) {
        if !self.asking() {
            return;
        }
        self.cover(None);
        self.gate.borrow_mut().closed(now_ms());
        if let Some(url) = open {
            self.env.open_link(&self.root, url);
        }
    }

    // ---- large ----

    /// Moves the page, as it stands, out of the chat into a tab of the panel.
    fn enlarge(self: &Rc<Self>) {
        let Some(panel) = panel::get() else { return };
        LARGE.with(|l| l.borrow_mut().push((self.key.clone(), self.clone())));
        self.tell();
        self.sharp.set_tall(0);
        self.root.set_vexpand(true);
        self.root.set_visible(true);
        let (child, source) = with_source(&self.root, "html", &self.html);
        self.way_out.replace(Some(source.upcast_ref::<gtk::Widget>().downgrade()));
        if let Some(v) = &*self.view.borrow() {
            self.wheel(v);
        }
        let key = self.key.clone();
        panel.open(NewTab { key: tab(&self.key), title: self.title.clone(), child, closed: Box::new(move || put_back(&key)) });
        soon();
    }

    fn tell(&self) {
        if let Some(f) = &*self.moved.borrow() {
            f();
        }
    }
}

impl Drop for Page {
    fn drop(&mut self) {
        if let Some(v) = self.view.take() {
            self.sharp.hold(None);
            v.terminate_web_process();
        }
    }
}

/// The panel's tab for a page.
fn tab(key: &str) -> String {
    format!("page:{key}")
}

/// What a tab holds: the thing itself, with its source behind a button.
fn with_source(what: &impl IsA<gtk::Widget>, lang: &'static str, text: &str) -> (gtk::Widget, gtk::Button) {
    let source = action("Source");
    source.set_halign(gtk::Align::End);
    source.set_margin_end(16);
    source.set_margin_bottom(8);
    let body = gtk::Box::builder().orientation(gtk::Orientation::Vertical).vexpand(true).build();
    body.append(what);
    toggles_source(&source, &body, what, lang, text);
    let all = column(0);
    all.append(&source);
    all.append(&body);
    (all.upcast(), source)
}

/// A page shown in the panel goes back to its card in the chat, or away when that is gone.
fn put_back(key: &str) {
    let found = LARGE.with(|l| {
        let mut l = l.borrow_mut();
        l.iter().position(|(k, _)| k == key).map(|n| l.remove(n))
    });
    let Some((key, page)) = found else { return };
    page.root.set_visible(true);
    page.root.unparent_from_box();
    page.root.set_vexpand(false);
    page.sharp.set_tall(page.env.recall(&format!("{key}#tall")).and_then(|t| t.parse().ok()).unwrap_or(rules::TALL_FIRST));
    if let Some(v) = &*page.view.borrow() {
        page.wheel(v);
    }
    page.tell();
    soon();
}

trait FromBox {
    fn unparent_from_box(&self);
}

impl FromBox for gtk::Overlay {
    fn unparent_from_box(&self) {
        if let Some(b) = self.parent().and_downcast::<gtk::Box>() {
            b.remove(self);
        }
    }
}

/// Which pages run now: looked at a moment after the last movement.
fn soon() {
    WAITING.with(|w| {
        if let Some(id) = w.take() {
            id.remove();
        }
        w.replace(Some(glib::timeout_add_local_once(Duration::from_millis(REST_MS), || {
            WAITING.take();
            tend();
        })));
    });
}

fn tend() {
    let all = pages();
    let far = |p: &Rc<Page>| -> f64 {
        let r = &p.root;
        if p.is_large() {
            // The tab that is looked at comes first; one behind it runs on while there is room.
            return if r.is_mapped() { -1.0 } else { NEAR - 1.0 };
        }
        let Some(page) = r.ancestor(gtk::ScrolledWindow::static_type()).filter(|_| r.is_mapped()) else { return f64::INFINITY };
        r.compute_bounds(&page).map_or(f64::INFINITY, |b| f64::from((b.y() - page.height() as f32).max(-(b.y() + b.height())).max(0.0)))
    };
    let at: Vec<(f64, bool)> = all.iter().map(|p| (far(p), p.is_running())).collect();
    let run = rules::runners(&at, MOST, NEAR);
    // First let go, then start: never more than MOST at once.
    all.iter().zip(&run).filter(|(_, run)| !**run).for_each(|(p, _)| p.rest());
    all.iter().zip(&run).filter(|(_, run)| **run).for_each(|(p, _)| p.start());
}

/// The page moves under its scroller: look again. Once for each scroller.
fn watch_scroll(r: &gtk::Overlay) {
    let Some(s) = r.ancestor(gtk::ScrolledWindow::static_type()).and_downcast::<gtk::ScrolledWindow>() else { return };
    // SAFETY: the key is this module's own and always holds a bool; nothing reads it back.
    if unsafe { s.data::<bool>("hearth-pages") }.is_some() {
        return;
    }
    unsafe { s.set_data("hearth-pages", true) };
    s.vadjustment().connect_value_changed(|_| soon());
    s.vadjustment().connect_changed(|_| soon());
}

fn toggles_source(b: &gtk::Button, body: &gtk::Box, page: &impl IsA<gtk::Widget>, lang: &'static str, html: &str) {
    let page = page.upcast_ref::<gtk::Widget>();
    let name = if lang == "html" { "Page" } else { "Picture" };
    let (body, page, html, open) = (body.downgrade(), page.downgrade(), html.to_owned(), RefCell::new(None::<gtk::Widget>));
    b.connect_clicked(move |b| {
        let (Some(body), Some(page)) = (body.upgrade(), page.upgrade()) else { return };
        let was = open.take();
        b.set_label(if was.is_some() { "Source" } else { name });
        page.set_visible(was.is_some());
        match was {
            Some(w) => body.remove(&w),
            None => {
                let code = blocks::code_block(lang, &html);
                let w = gtk::ScrolledWindow::builder().hscrollbar_policy(gtk::PolicyType::Never).propagate_natural_height(true).max_content_height(rules::TALL.1).child(&code).build();
                w.set_vexpand(body.vexpands());
                body.append(&w);
                open.replace(Some(w.upcast()));
            }
        }
    });
}

/// The card of a page in the chat.
pub fn page(env: &Rc<Env>, title: &str, html: &str, key: &str) -> gtk::Widget {
    // Drawn again while it is open large: the same page, so that it never runs twice.
    let large = LARGE.with(|l| l.borrow().iter().find(|(k, p)| k == key && p.html == html).map(|(_, p)| p.clone()));
    let page = large.unwrap_or_else(|| Page::new(env, title, html, key));
    let card = plate(0);
    card.add_css_class("flush");
    card.add_css_class("page-card");
    let head = row(4);
    head.add_css_class("page-head");
    let name = words(title, &["name"]);
    name.set_hexpand(true);
    name.set_ellipsize(gtk::pango::EllipsizeMode::End);
    head.append(&name);
    let (source, open) = (action("Source"), action("Open"));
    open.update_property(&[gtk::accessible::Property::Label(&format!("Open {title}"))]);
    head.append(&source);
    head.append(&open);
    card.append(&head);
    let body = gtk::Box::new(gtk::Orientation::Vertical, 0);
    card.append(&body);
    toggles_source(&source, &body, &page.root, "html", html);
    let (weak, source_) = (Rc::downgrade(&page), source.downgrade());
    open.connect_clicked(move |_| {
        let (Some(p), Some(panel)) = (weak.upgrade(), panel::get()) else { return };
        let key = tab(&p.key);
        if !panel.has(&key) {
            // Its source is open here: that stays closed when the page comes back.
            source_.upgrade().iter().filter(|_| !p.root.get_visible()).for_each(|s| s.emit_clicked());
            p.enlarge();
        } else if panel.shown().as_ref() == Some(&key) {
            panel.close(&key);
        } else {
            panel.show(&key);
        }
    });
    let (weak, body_, source_, open_) = (Rc::downgrade(&page), body.downgrade(), source.downgrade(), open.downgrade());
    let draw = move || {
        let (Some(p), Some(body), Some(source), Some(open)) = (weak.upgrade(), body_.upgrade(), source_.upgrade(), open_.upgrade()) else { return };
        let away = LARGE.with(|l| l.borrow().iter().any(|(k, _)| *k == p.key));
        open.set_label(if away { "Shown" } else { "Open" });
        source.set_visible(!away);
        body.set_visible(!away);
        if away {
            p.root.unparent_from_box();
        } else {
            p.root.unparent_from_box();
            body.prepend(&p.root);
            p.way_out.replace(Some(open.upcast_ref::<gtk::Widget>().downgrade()));
        }
    };
    draw();
    page.moved.replace(Some(Box::new(draw)));
    // The card owns the page: gone with the chat.
    let own = RefCell::new(Some(page));
    card.connect_destroy(move |_| {
        own.take();
    });
    card.upcast()
}

/// How many pages run (dev).
pub fn running() -> usize {
    pages().iter().filter(|p| p.is_running()).count()
}

// ---- diagrams ----

const MERMAID: &str = include_str!("../../../../app/src/main/assets/mermaid/mermaid.min.js");
const MERMAID_PAGE: &str = include_str!("../../../../app/src/main/assets/mermaid/index.html");
/// As on the phone.
const DIAGRAM_WAIT: Duration = Duration::from_secs(20);
const DIAGRAMS_KEPT: usize = 12;
/// The view that draws them is let go when none was drawn for this long.
const ARTIST_REST: Duration = Duration::from_secs(60);

struct Artist {
    view: webkit::WebView,
    jobs: u64,
}

thread_local! {
    static ARTIST: RefCell<Option<Artist>> = const { RefCell::new(None) };
    static TURN: Rc<tokio::sync::Mutex<()>> = Rc::new(tokio::sync::Mutex::new(()));
}

/// The hidden view with the library in it. It has no network either: the library is in this app.
async fn artist() -> Option<webkit::WebView> {
    if let Some(v) = ARTIST.with(|a| a.borrow().as_ref().map(|a| a.view.clone())) {
        return Some(v);
    }
    let v = locked(&guard().await?);
    only_first(&v, |_, _| {});
    v.connect_web_process_terminated(|_, _| drop(ARTIST.take()));
    let (done, ready) = tokio::sync::oneshot::channel();
    let done = Cell::new(Some(done));
    v.connect_load_changed(move |_, e| {
        if let (webkit::LoadEvent::Finished, Some(d)) = (e, (e == webkit::LoadEvent::Finished).then(|| done.take()).flatten()) {
            let _ = d.send(());
        }
    });
    v.load_html(&format!(r#"<!doctype html><html><head><meta charset="utf-8"><meta http-equiv="Content-Security-Policy" content="{POLICY}"></head><body></body></html>"#), None);
    ready.await.ok()?;
    // The library measures its words before it places them, and the engine rounds that to the
    // screen's pixels: on fine ones the lines meet the boxes on every screen.
    let dots = v.evaluate_javascript_future("devicePixelRatio", None, None).await.ok()?.to_double();
    if dots > 0.0 {
        v.set_zoom_level(4.0 / dots);
    }
    let script = rules::diagram_script(MERMAID_PAGE)?;
    v.evaluate_javascript_future(MERMAID, None, None).await.ok()?;
    v.evaluate_javascript_future(&format!("{script}\nglobalThis.renderDiagram = renderDiagram; 1"), None, None).await.ok()?;
    ARTIST.with(|a| a.replace(Some(Artist { view: v.clone(), jobs: 0 })));
    Some(v)
}

async fn png_of(source: &str, dark: bool, text: &str) -> Option<String> {
    let v = artist().await?;
    let job = ARTIST.with(|a| {
        a.borrow_mut().as_mut().map(|a| {
            a.jobs += 1;
            a.jobs
        })
    })?;
    let args = glib::VariantDict::new(None);
    args.insert("id", format!("d{job}"));
    args.insert("src", source);
    // Only texts and numbers can be handed over.
    args.insert("dark", if dark { 1.0 } else { 0.0 });
    args.insert("fg", text);
    let body = "return await new Promise(r => { globalThis.Hearth = { done: (i, p) => { if (i === id) r(p); } }; renderDiagram(id, src, dark, fg); });";
    let made = v.call_async_javascript_function_future(body, Some(&args.end()), None, None).await;
    glib::timeout_add_local_once(ARTIST_REST, move || {
        if ARTIST.with(|a| a.borrow().as_ref().is_some_and(|a| a.jobs == job)) {
            free_artist();
        }
    });
    made.ok().map(|p| p.to_str().to_string()).filter(|p| !p.is_empty())
}

fn free_artist() {
    if let Some(a) = ARTIST.take() {
        a.view.terminate_web_process();
    }
}

/// The diagram as a picture, or None when it cannot be drawn.
async fn drawn(source: &str) -> Option<gdk::Texture> {
    let (dark, text) = LOOK.with(|l| (l.borrow().0, l.borrow().1.text.clone()));
    let key = format!("{dark}{source}");
    let known = || DRAWN.with(|d| d.borrow().iter().find(|(k, _)| *k == key).map(|(_, t)| t.clone()));
    if let Some(t) = known() {
        return Some(t);
    }
    let turn = TURN.with(Clone::clone);
    let _mine = turn.lock().await;
    if let Some(t) = known() {
        return Some(t);
    }
    let png = match glib::future_with_timeout(DIAGRAM_WAIT, png_of(source, dark, &text)).await {
        Ok(p) => p?,
        Err(_) => {
            free_artist();
            return None;
        }
    };
    let t = gio::spawn_blocking(move || gdk::Texture::from_bytes(&glib::Bytes::from_owned(glib::base64_decode(&png))).ok()).await.ok().flatten()?;
    DRAWN.with(|d| {
        let mut d = d.borrow_mut();
        d.insert(0, (key, t.clone()));
        d.truncate(DIAGRAMS_KEPT);
    });
    Some(t)
}

/// A Mermaid diagram: its picture, which opens large. What cannot be drawn shows its source.
pub fn diagram(env: &Rc<Env>, source: &str) -> gtk::Widget {
    diagram_as(env, source, false)
}

/// The diagram in a tab of the panel, as large as there is room.
fn enlarge_diagram(env: &Rc<Env>, source: &str) {
    let Some(panel) = panel::get() else { return };
    let (child, _) = with_source(&diagram_as(env, source, true), "mermaid", source);
    panel.open(NewTab { key: format!("diagram:{source}"), title: "Diagram".to_owned(), child, closed: Box::new(|| {}) });
}

fn diagram_as(env: &Rc<Env>, source: &str, large: bool) -> gtk::Widget {
    let holder = gtk::Box::new(gtk::Orientation::Vertical, 0);
    let wait = plate(0);
    wait.set_height_request(96);
    let said = words("Drawing diagram", &["muted"]);
    said.set_vexpand(true);
    said.set_halign(gtk::Align::Center);
    wait.append(&said);
    holder.append(&wait);
    let (env, source, weak) = (env.clone(), source.to_owned(), holder.downgrade());
    let draw = move || {
        if weak.upgrade().is_none() {
            return false;
        }
        let (env, source, weak) = (env.clone(), source.clone(), weak.clone());
        glib::spawn_future_local(async move {
            let made = drawn(&source).await;
            let Some(holder) = weak.upgrade() else { return };
            while let Some(c) = holder.first_child() {
                holder.remove(&c);
            }
            match made {
                Some(t) if large => {
                    let p = gtk::Picture::builder().paintable(&t).content_fit(gtk::ContentFit::ScaleDown).vexpand(true).alternative_text("Diagram").build();
                    p.set_margin_start(16);
                    p.set_margin_end(16);
                    p.set_margin_bottom(16);
                    holder.append(&p);
                }
                Some(t) => {
                    let p = plate(0);
                    let from = source.clone();
                    let env_ = env.clone();
                    p.append(&rich_media::drawn("Diagram", &t, move || enlarge_diagram(&env_, &from)));
                    // Copied as what it was made from.
                    holder.append(&Whole::new(&p, source));
                }
                None => holder.append(&blocks::code_block("mermaid", &source)),
            }
        });
        true
    };
    // Only when it is first seen: the web engine is not started for a chat that is opened and
    // left at its end.
    let begun = Cell::new(false);
    holder.connect_map(move |_| {
        if !begun.replace(true) {
            draw();
            DIAGRAMS.with(|d| d.borrow_mut().push(Box::new(draw.clone())));
        }
    });
    holder.upcast()
}
