//! What a reply fetches when it is shown or pressed: pictures, files, sound, a device of the
//! house. All of it comes from the person's own server; a map opens in the browser.

use std::cell::{Cell, RefCell};
use std::path::PathBuf;
use std::rc::{Rc, Weak};
use std::time::Duration;

use adw::prelude::*;
use gtk::{gdk, gio, glib, pango};

use hearth_core::rich_blocks::{self as read, Audio, Device, MapCard};
use hearth_core::rich_net::{on_step, Control, DeviceError, DeviceState, FileError, FILE_MAX, PICTURE_MAX};

use super::picture::{unpack, Unpacked};
use super::rich::{action, column, pair, pill, plate, row, words, Env};
use super::rich_draw::Canvas;
use super::{blocks, rich_act, scale};
use crate::rt;

impl rt::Lost for FileError {
    fn lost() -> Self {
        FileError::Other
    }
}

impl rt::Lost for DeviceError {
    fn lost() -> Self {
        DeviceError("Couldn't reach the device".to_owned())
    }
}

/// The longest side a picture is unpacked at: sharp on a dense screen, never huge in memory.
const PICTURE_SIDE: i32 = 2400;
/// The tallest a picture is drawn in the page.
const PICTURE_TALL: f64 = 520.0;

async fn fetch(env: &Env, path: &str, max: usize) -> Result<Vec<u8>, FileError> {
    let Some(api) = env.api.borrow().clone() else { return Err(FileError::Other) };
    let path = path.to_owned();
    rt::net(async move { api.file(&path, max).await }).await
}

// ---- pictures and files ----

pub fn picture(env: &Rc<Env>, alt: &str, path: &str) -> gtk::Widget {
    let holder = gtk::Box::new(gtk::Orientation::Vertical, 0);
    if let Some(t) = env.picture(path) {
        holder.append(&shown_picture(env, alt, path, &t));
        return holder.upcast();
    }
    let wait = gtk::Box::builder().height_request(220).build();
    wait.add_css_class("picture");
    holder.append(&wait);
    let (env, alt, path, weak) = (env.clone(), alt.to_owned(), path.to_owned(), holder.downgrade());
    glib::spawn_future_local(async move {
        let made = match fetch(&env, &path, PICTURE_MAX).await {
            Ok(bytes) => gio::spawn_blocking(move || match unpack(&bytes, PICTURE_SIDE) {
                Unpacked::Ok(p) => Some(gdk::Texture::for_pixbuf(&p.apply_embedded_orientation().unwrap_or(p))),
                _ => None,
            })
            .await
            .ok()
            .flatten(),
            Err(_) => None,
        };
        let Some(holder) = weak.upgrade() else { return };
        while let Some(c) = holder.first_child() {
            holder.remove(&c);
        }
        match made {
            Some(t) => {
                env.keep_picture(&path, &t);
                holder.append(&shown_picture(&env, &alt, &path, &t));
            }
            // As on the phone: its words stand in for it.
            None => holder.append(&words(if alt.trim().is_empty() { &path } else { &alt }, &["muted"])),
        }
    });
    holder.upcast()
}

fn shown_picture(env: &Rc<Env>, alt: &str, path: &str, t: &gdk::Texture) -> gtk::Widget {
    let (w, h) = (f64::from(t.width().max(1)), f64::from(t.height().max(1)));
    let name = if alt.trim().is_empty() { "Picture" } else { alt };
    let natural = w.min(PICTURE_TALL * w / h);
    let picture = t.clone();
    let p = Canvas::new(
        name,
        ((natural as i32).min(60), natural as i32),
        move |_, at| (f64::from(at).min(natural) * h / w).round() as i32,
        move |pen| {
            pen.snapshot.append_scaled_texture(&picture, gtk::gsk::ScalingFilter::Trilinear, &gtk::graphene::Rect::new(0.0, 0.0, pen.w, pen.h));
        },
    );
    // One that is narrower than the column stands in the middle of a frame that is not.
    p.set_halign(gtk::Align::Center);
    let b = gtk::Button::builder().child(&p).overflow(gtk::Overflow::Hidden).tooltip_text(name).build();
    b.add_css_class("picture-open");
    b.update_property(&[gtk::accessible::Property::Label(&format!("Open {name}"))]);
    let (env, name, path, t) = (env.clone(), name.to_owned(), path.to_owned(), t.clone());
    b.connect_clicked(move |b| open_picture(&env, b, &name, &path, &t));
    b.upcast()
}

/// The picture in a window of its own, with Save.
fn open_picture(env: &Rc<Env>, from: &gtk::Button, name: &str, path: &str, t: &gdk::Texture) {
    let bar = adw::HeaderBar::builder().title_widget(&adw::WindowTitle::new(name, "")).build();
    let save = action("Save");
    saves(env, &save, path, path.rsplit('/').next().unwrap_or(name), None);
    bar.pack_start(&save);
    let page = adw::ToolbarView::new();
    page.add_top_bar(&bar);
    page.set_content(Some(&gtk::Picture::builder().paintable(t).content_fit(gtk::ContentFit::ScaleDown).alternative_text(name).build()));
    let w = adw::Window::builder().title(name).default_width(1000).default_height(760).content(&scale::scaled(&page)).build();
    w.set_transient_for(from.root().and_downcast::<gtk::Window>().as_ref());
    let keys = gtk::EventControllerKey::new();
    let weak = w.downgrade();
    keys.connect_key_pressed(move |_, key, _, _| {
        if key == gdk::Key::Escape {
            if let Some(w) = weak.upgrade() {
                w.close();
            }
        }
        glib::Propagation::Proceed
    });
    w.add_controller(keys);
    w.present();
}

/// Pressing `b` saves the file under the person's downloads and says so, in `line` when there
/// is one and else on the button itself.
pub fn saves(env: &Rc<Env>, b: &gtk::Button, path: &str, name: &str, line: Option<&gtk::Label>) {
    let (env, path, name, line) = (env.clone(), path.to_owned(), name.to_owned(), line.map(|l| l.downgrade()));
    b.connect_clicked(move |b| {
        b.set_sensitive(false);
        let (env, path, name, line, b) = (env.clone(), path.clone(), name.clone(), line.clone(), b.downgrade());
        glib::spawn_future_local(async move {
            let saved = match fetch(&env, &path, FILE_MAX).await {
                Ok(bytes) => env.keep(&name, bytes).await,
                Err(_) => false,
            };
            let said = if saved { "Saved to Downloads" } else { "Couldn't get that file" };
            let Some(b) = b.upgrade() else { return };
            b.set_sensitive(true);
            match line.and_then(|l| l.upgrade()) {
                Some(l) => {
                    l.set_visible(true);
                    l.set_label(said);
                    if saved {
                        l.remove_css_class("error-text");
                    } else {
                        l.add_css_class("error-text");
                    }
                }
                None => b.set_label(said),
            }
        });
    });
}

pub fn file(env: &Rc<Env>, name: &str, path: &str) -> gtk::Widget {
    let line = row(12);
    line.append(&gtk::Image::from_icon_name("text-x-generic-symbolic"));
    let col = column(0);
    col.set_hexpand(true);
    col.set_valign(gtk::Align::Center);
    let l = words(name, &["name"]);
    l.set_ellipsize(pango::EllipsizeMode::Middle);
    l.set_wrap(false);
    let said = words("", &["small", "muted"]);
    said.set_visible(false);
    col.append(&l);
    col.append(&said);
    line.append(&col);
    line.append(&gtk::Image::from_icon_name("folder-download-symbolic"));
    let b = gtk::Button::builder().child(&line).tooltip_text(format!("Save {name}")).build();
    b.add_css_class("option");
    b.update_property(&[gtk::accessible::Property::Label(&format!("Save {name}"))]);
    saves(env, &b, path, name, Some(&said));
    b.upcast()
}

/// A page the assistant wrote. This app has no locked-down web view, so it shows the source.
pub fn page(title: &str, html: &str) -> gtk::Widget {
    let p = plate(8);
    let line = row(12);
    let col = column(0);
    col.set_hexpand(true);
    col.append(&words(title, &["plate-title"]));
    col.append(&words("Page", &["small", "muted"]));
    line.append(&col);
    let show = action("Show source");
    line.append(&show);
    p.append(&line);
    let (html, open) = (html.to_owned(), RefCell::new(None::<gtk::Widget>));
    let weak = p.downgrade();
    show.connect_clicked(move |b| {
        let Some(p) = weak.upgrade() else { return };
        let was = open.take();
        b.set_label(if was.is_some() { "Show source" } else { "Hide source" });
        match was {
            Some(w) => p.remove(&w),
            None => {
                let w = blocks::code_block("html", &html);
                p.append(&w);
                open.replace(Some(w));
            }
        }
    });
    p.upcast()
}

// ---- map ----

pub fn map(env: &Rc<Env>, m: &MapCard) -> gtk::Widget {
    let p = plate(4);
    let note = match m {
        MapCard::Place { place, address, note, .. } => {
            p.append(&super::rich::text(place, &["plate-title"]));
            if let Some(a) = address {
                p.append(&super::rich::text(a, &["dim"]));
            }
            note
        }
        MapCard::Route { from, to, distance, duration, mode, note, .. } => {
            p.append(&super::rich::text(&format!("{from} → {to}"), &["plate-title"]));
            let bits: Vec<String> = [distance.clone(), duration.clone(), Some(super::rich::capital(mode))].into_iter().flatten().collect();
            p.append(&words(&bits.join(" · "), &["dim"]));
            note
        }
    };
    if let Some(n) = note {
        p.append(&words(n, &["dim"]));
    }
    let open = pill("Open in Maps", true);
    open.set_margin_top(8);
    let url = read::map_url(m);
    open.set_tooltip_text(Some(&url));
    let env = env.clone();
    open.connect_clicked(move |b| env.open_link(b, &url));
    p.append(&open);
    p.upcast()
}

// ---- sound ----

/// "1:05" for seconds.
fn length(s: f64) -> String {
    let s = s.max(0.0).round() as u64;
    format!("{}:{:02}", s / 60, s % 60)
}

struct Player {
    env: Rc<Env>,
    path: String,
    /// What the reply said it lasts, until the sound itself says so.
    said: Option<String>,
    button: glib::WeakRef<gtk::Button>,
    slider: glib::WeakRef<gtk::Scale>,
    time: glib::WeakRef<gtk::Label>,
    error: glib::WeakRef<gtk::Label>,
    media: RefCell<Option<gtk::MediaFile>>,
    copy: RefCell<Option<PathBuf>>,
    busy: Cell<bool>,
    moving: Cell<bool>,
}

impl Player {
    fn fail(&self, why: &str) {
        self.stop();
        self.busy.set(false);
        if let Some(e) = self.error.upgrade() {
            e.set_label(why);
            e.set_visible(true);
        }
        self.show();
    }

    fn stop(&self) {
        if let Some(m) = self.media.take() {
            m.set_playing(false);
        }
        if let Some(f) = self.copy.take() {
            let _ = std::fs::remove_file(f);
        }
    }

    fn show(&self) {
        let (Some(button), Some(slider), Some(time)) = (self.button.upgrade(), self.slider.upgrade(), self.time.upgrade()) else { return };
        let media = self.media.borrow().clone();
        let playing = media.as_ref().is_some_and(|m| m.is_playing());
        button.set_icon_name(if playing { "media-playback-pause-symbolic" } else { "media-playback-start-symbolic" });
        button.update_property(&[gtk::accessible::Property::Label(if playing { "Pause" } else { "Play" })]);
        button.set_sensitive(!self.busy.get());
        let whole = media.as_ref().map(|m| m.duration() as f64 / 1e6).filter(|d| *d > 0.0);
        let at = media.as_ref().map(|m| m.timestamp() as f64 / 1e6);
        slider.set_sensitive(media.is_some() && whole.is_some());
        self.moving.set(true);
        slider.set_range(0.0, whole.unwrap_or(1.0).max(0.1));
        slider.set_value(at.unwrap_or(0.0));
        self.moving.set(false);
        time.set_label(&match (at, whole) {
            (Some(a), Some(w)) => format!("{} / {}", length(a), length(w)),
            (_, Some(w)) => length(w),
            _ => self.said.clone().unwrap_or_else(|| "—".to_owned()),
        });
    }

    fn press(self: &Rc<Self>) {
        if let Some(e) = self.error.upgrade() {
            e.set_visible(false);
        }
        if let Some(m) = self.media.borrow().clone() {
            if m.is_ended() {
                m.seek(0);
            }
            m.set_playing(!m.is_playing());
            return self.show();
        }
        if self.busy.replace(true) {
            return;
        }
        self.show();
        let me: Weak<Player> = Rc::downgrade(self);
        let (env, path) = (self.env.clone(), self.path.clone());
        glib::spawn_future_local(async move {
            let got = fetch(&env, &path, FILE_MAX).await;
            let copy = match got {
                Ok(bytes) => {
                    let dir = env.dev.borrow().clone().unwrap_or_else(|| glib::user_cache_dir().join("hearth")).join("sound");
                    let end = path.rsplit('.').next().unwrap_or("").chars().filter(char::is_ascii_alphanumeric).take(5).collect::<String>();
                    let name = format!("{}-{}.{end}", std::process::id(), glib::monotonic_time());
                    let file = dir.join(name);
                    let to = file.clone();
                    let kept = gio::spawn_blocking(move || std::fs::create_dir_all(&dir).and_then(|()| std::fs::write(&to, bytes)).is_ok()).await.unwrap_or(false);
                    if kept {
                        Ok(file)
                    } else {
                        Err("Couldn't load the audio")
                    }
                }
                Err(FileError::Missing) => Err("File not found"),
                Err(FileError::Deleted) => Err("Deleted"),
                Err(FileError::Other) => Err("Couldn't load the audio"),
            };
            let Some(me) = me.upgrade() else {
                // The reply is gone: nothing plays, nothing stays.
                if let Ok(f) = copy {
                    let _ = std::fs::remove_file(f);
                }
                return;
            };
            match copy {
                Ok(f) => me.play(f),
                Err(why) => me.fail(why),
            }
        });
    }

    fn play(self: &Rc<Self>, file: PathBuf) {
        let m = gtk::MediaFile::for_filename(&file);
        self.copy.replace(Some(file));
        let me = Rc::downgrade(self);
        m.connect_error_notify(move |m| {
            if let (Some(me), true) = (me.upgrade(), m.error().is_some()) {
                me.fail("Couldn't play this file");
            }
        });
        for what in ["timestamp", "duration", "playing", "ended"] {
            let me = Rc::downgrade(self);
            m.connect_notify_local(Some(what), move |_, _| {
                if let Some(me) = me.upgrade() {
                    me.show();
                }
            });
        }
        self.busy.set(false);
        let broken = m.error().is_some();
        self.media.replace(Some(m.clone()));
        if broken {
            return self.fail("Can't play here");
        }
        // A walk plays without a sound.
        m.set_muted(self.env.dev.borrow().is_some());
        m.set_playing(true);
        self.show();
    }
}

impl Drop for Player {
    fn drop(&mut self) {
        self.stop();
    }
}

pub fn audio(env: &Rc<Env>, a: &Audio) -> gtk::Widget {
    let p = plate(6);
    p.append(&words(&a.title, &["plate-title"]));
    let line = row(12);
    let button = gtk::Button::builder().icon_name("media-playback-start-symbolic").valign(gtk::Align::Center).build();
    button.add_css_class("round-step");
    let slider = rich_act::slider("Position", (0.0, 1.0, 1.0), 0.0);
    let time = words("", &["small", "muted", "nums"]);
    time.set_wrap(false);
    line.append(&button);
    line.append(&slider);
    line.append(&time);
    p.append(&line);
    let error = words("", &["small", "error-text"]);
    error.set_visible(false);
    p.append(&error);
    let player = Rc::new(Player {
        env: env.clone(),
        path: a.path.clone(),
        said: a.duration.clone(),
        button: button.downgrade(),
        slider: slider.downgrade(),
        time: time.downgrade(),
        error: error.downgrade(),
        media: RefCell::default(),
        copy: RefCell::default(),
        busy: Cell::default(),
        moving: Cell::default(),
    });
    player.show();
    let me = Rc::downgrade(&player);
    slider.connect_value_changed(move |s| {
        let Some(me) = me.upgrade().filter(|m| !m.moving.get()) else { return };
        let media = me.media.borrow().clone();
        if let Some(m) = media {
            m.seek((s.value() * 1e6) as i64);
        }
    });
    // The button owns the player: when the reply goes, the sound stops and its copy is deleted.
    button.connect_clicked(move |_| player.press());
    p.upcast()
}

// ---- devices ----

struct DeviceCard {
    env: Rc<Env>,
    entity: String,
    body: glib::WeakRef<gtk::Box>,
    title: glib::WeakRef<gtk::Label>,
    under: glib::WeakRef<gtk::Label>,
    refresh: glib::WeakRef<gtk::Button>,
    state: RefCell<Option<DeviceState>>,
    error: RefCell<Option<String>>,
    busy: Cell<bool>,
}

impl DeviceCard {
    /// Reads the device, or acts on it: one call at a time.
    fn run(self: &Rc<Self>, act: Option<(String, Option<(String, f64)>)>) {
        if self.busy.get() {
            return self.draw();
        }
        let api = self.env.api.borrow().clone().filter(|_| self.env.devices.get());
        let Some(api) = api else {
            self.error.replace(Some("Devices aren't available".to_owned()));
            return self.draw();
        };
        self.busy.set(true);
        self.draw();
        let (me, entity, session) = (Rc::downgrade(self), self.entity.clone(), self.env.session.borrow().clone());
        glib::spawn_future_local(async move {
            let got = rt::net(async move {
                match act {
                    None => api.device(&entity).await,
                    Some((action, data)) => {
                        let session = Some(session.as_str()).filter(|s| !s.is_empty());
                        api.device_act(&entity, &action, data.as_ref().map(|(f, v)| (f.as_str(), *v)), session).await
                    }
                }
            })
            .await;
            let Some(me) = me.upgrade() else { return };
            me.busy.set(false);
            match got {
                Ok(s) => {
                    me.state.replace(Some(s));
                    me.error.replace(None);
                }
                Err(DeviceError(why)) => {
                    me.error.replace(Some(why));
                }
            }
            me.draw();
        });
    }

    fn act(self: &Rc<Self>, action: &str, data: Option<(String, f64)>) {
        self.run(Some((action.to_owned(), data)));
    }

    fn draw(self: &Rc<Self>) {
        let (Some(body), Some(title), Some(under), Some(refresh)) = (self.body.upgrade(), self.title.upgrade(), self.under.upgrade(), self.refresh.upgrade()) else { return };
        let (state, error, busy) = (self.state.borrow().clone(), self.error.borrow().clone(), self.busy.get());
        refresh.set_sensitive(!busy);
        if let Some(s) = &state {
            title.set_label(&s.name);
        }
        under.set_label(&match &state {
            Some(s) if s.display.is_empty() => s.state.clone(),
            Some(s) => s.display.clone(),
            None if busy => "Loading".to_owned(),
            None => String::new(),
        });
        // While a call is out the controls only go quiet: nothing is rebuilt under the pointer.
        if busy && body.first_child().is_some() {
            return body.set_sensitive(false);
        }
        body.set_sensitive(true);
        while let Some(c) = body.first_child() {
            body.remove(&c);
        }
        if let Some(e) = &error {
            let me = Rc::downgrade(self);
            rich_act::retry(&body, e, move || {
                if let Some(me) = me.upgrade() {
                    me.run(None);
                }
            });
        }
        let view_only = state.as_ref().is_none_or(|s| s.readonly || s.controls.is_empty());
        for c in state.iter().flat_map(|s| &s.controls) {
            let w = self.control(c);
            w.set_sensitive(error.is_none() && !view_only && !busy);
            body.append(&w);
        }
        if let Some(s) = state.as_ref().filter(|_| view_only) {
            body.append(&words(if s.readonly_reason.as_deref() == Some("safety") { "View only (safety)" } else { "View only" }, &["small", "muted"]));
        }
        for (k, v) in state.iter().flat_map(|s| &s.details) {
            body.append(&pair(k, v, &["small", "muted"], &["small", "dim"]));
        }
        body.set_visible(body.first_child().is_some());
    }

    fn control(self: &Rc<Self>, c: &Control) -> gtk::Widget {
        let me = Rc::downgrade(self);
        let act = move |action: &str, data: Option<(String, f64)>| {
            if let Some(me) = me.upgrade() {
                me.act(action, data);
            }
        };
        match c {
            Control::Toggle(on) => {
                let line = row(16);
                let l = words(if *on { "On" } else { "Off" }, &[]);
                l.set_hexpand(true);
                let s = gtk::Switch::builder().active(*on).valign(gtk::Align::Center).build();
                s.update_property(&[gtk::accessible::Property::Label("Power")]);
                s.connect_active_notify(move |s| act(if s.is_active() { "turn_on" } else { "turn_off" }, None));
                line.append(&l);
                line.append(&s);
                line.upcast()
            }
            Control::Level { stepper: true, label, min, max, step, unit, value, action, field } => {
                let line = row(16);
                let l = words(label, &[]);
                l.set_hexpand(true);
                line.append(&l);
                let (action, field) = (action.clone(), field.clone());
                line.append(&rich_act::stepper(label, (*min, *max, *step), Rc::new(Cell::new(*value)), unit, move |v| act(&action, Some((field.clone(), v)))));
                line.upcast()
            }
            Control::Level { label, min, max, step, unit, value, action, field, .. } => {
                let col = column(0);
                let head = pair(label, &read::with_unit(*value, unit), &[], &["dim", "nums"]);
                let shown = head.last_child().and_downcast::<gtk::Label>();
                col.append(&head);
                let s = rich_act::slider(label, (*min, *max, *step), *value);
                let (action, field, range, unit) = (action.clone(), field.clone(), (*min, *max, *step), unit.clone());
                settled(&s, move |v| act(&action, Some((field.clone(), on_step(v, range.0, range.1, range.2)))));
                s.connect_value_changed(move |s| {
                    if let Some(l) = &shown {
                        l.set_label(&read::with_unit(on_step(s.value(), range.0, range.1, range.2), &unit));
                    }
                });
                col.append(&s);
                col.upcast()
            }
            Control::Buttons(all) => {
                let wrap = adw::WrapBox::builder().child_spacing(8).line_spacing(8).build();
                for (label, action) in all {
                    let b = pill(label, false);
                    let (act, action) = (act.clone(), action.clone());
                    b.connect_clicked(move |_| act(&action, None));
                    wrap.append(&b);
                }
                wrap.upcast()
            }
        }
    }
}

/// Calls `f` once a slider rests: when the pointer lets go, or a moment after the last key.
fn settled(s: &gtk::Scale, f: impl Fn(f64) + 'static) {
    let (f, held, sent) = (Rc::new(f), Rc::new(Cell::new(false)), Rc::new(Cell::new(s.value())));
    let serial = Rc::new(Cell::new(0u32));
    let fire = {
        let (sent, weak) = (sent.clone(), s.downgrade());
        Rc::new(move || {
            if let Some(v) = weak.upgrade().map(|s| s.value()).filter(|v| *v != sent.get()) {
                sent.set(v);
                f(v);
            }
        })
    };
    let pointer = gtk::EventControllerLegacy::new();
    pointer.set_propagation_phase(gtk::PropagationPhase::Capture);
    let (h, go) = (held.clone(), fire.clone());
    pointer.connect_event(move |_, e| {
        match e.event_type() {
            gdk::EventType::ButtonPress | gdk::EventType::TouchBegin => h.set(true),
            gdk::EventType::ButtonRelease | gdk::EventType::TouchEnd | gdk::EventType::TouchCancel => {
                h.set(false);
                let go = go.clone();
                // After the slider itself has taken the last place of the pointer.
                glib::idle_add_local_once(move || go());
            }
            _ => {}
        }
        glib::Propagation::Proceed
    });
    s.add_controller(pointer);
    s.connect_value_changed(move |_| {
        if held.get() {
            return;
        }
        let now = serial.get().wrapping_add(1);
        serial.set(now);
        let (serial, fire, held) = (serial.clone(), fire.clone(), held.clone());
        glib::timeout_add_local_once(Duration::from_millis(500), move || {
            if serial.get() == now && !held.get() {
                fire();
            }
        });
    });
}

pub fn device(env: &Rc<Env>, d: &Device) -> gtk::Widget {
    let p = plate(12);
    let head = row(12);
    let col = column(0);
    col.set_hexpand(true);
    let title = words(d.name.as_deref().unwrap_or(&d.entity), &["plate-title"]);
    let under = words("", &["dim"]);
    col.append(&title);
    col.append(&under);
    let refresh = action("Refresh");
    refresh.set_valign(gtk::Align::Start);
    head.append(&col);
    head.append(&refresh);
    p.append(&head);
    let body = column(12);
    p.append(&body);
    let card = Rc::new(DeviceCard {
        env: env.clone(),
        entity: d.entity.clone(),
        body: body.downgrade(),
        title: title.downgrade(),
        under: under.downgrade(),
        refresh: refresh.downgrade(),
        state: RefCell::default(),
        error: RefCell::default(),
        busy: Cell::default(),
    });
    card.run(None);
    refresh.connect_clicked(move |_| card.run(None));
    p.upcast()
}

#[cfg(test)]
mod tests {
    #[test]
    fn lengths_read_as_minutes_and_seconds() {
        assert_eq!([0.4, 42.0, 65.2, 3600.0].map(super::length), ["0:00", "0:42", "1:05", "60:00"]);
    }
}
