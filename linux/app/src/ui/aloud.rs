//! Reading an answer aloud: the button under it, and the one voice of the window. One answer at a
//! time; pressed again it stops, and so it does when the chat is left or dictation begins.

use std::cell::RefCell;
use std::rc::{Rc, Weak};
use std::sync::Arc;

use adw::prelude::*;
use gtk::glib;
use hearth_core::aloud::{Draft, Line, Speaker, Voice, NOT_SET_UP};
use hearth_core::secrets;
use tokio::sync::watch;

use super::{current_settings, icons, App};
use crate::{mic, rt};

const NO_KEY: &str = "The voice key could not be read from the keyring";

struct Going {
    /// The message that is read.
    of: String,
    off: watch::Sender<bool>,
}

/// A button, and the message it belongs to.
struct Button {
    of: String,
    button: glib::WeakRef<gtk::Button>,
}

#[derive(Default)]
pub struct Aloud {
    going: RefCell<Option<Going>>,
    buttons: RefCell<Vec<Button>>,
    /// The key of an address, once it was read or typed: not in a file, only here and in the
    /// keyring.
    key: RefCell<Option<(String, String)>>,
    /// What it said last above the box.
    said: RefCell<String>,
    app: RefCell<Weak<App>>,
}

thread_local! {
    static ALOUD: Rc<Aloud> = Rc::default();
}

pub fn get() -> Rc<Aloud> {
    ALOUD.with(Rc::clone)
}

/// The quiet button that reads the message `of` aloud; `text` is asked for when it is pressed.
pub fn button(of: &str, text: impl Fn() -> String + 'static) -> gtk::Button {
    let b = gtk::Button::builder().child(&icons::image("speak")).css_classes(["answer-tool", "read-aloud"]).build();
    let me = get();
    {
        let mut all = me.buttons.borrow_mut();
        all.retain(|b| b.button.upgrade().is_some());
        all.push(Button { of: of.to_owned(), button: b.downgrade() });
    }
    show(&b, me.is_reading(of));
    let of = of.to_owned();
    b.connect_clicked(move |_| get().toggle(&of, &text()));
    b
}

fn show(b: &gtk::Button, on: bool) {
    let name = if on { "Stop reading" } else { "Read aloud" };
    b.set_tooltip_text(Some(name));
    b.update_property(&[gtk::accessible::Property::Label(name)]);
    if on {
        b.add_css_class("reading");
    } else {
        b.remove_css_class("reading");
    }
}

impl Aloud {
    /// Once, when the window is made.
    pub fn wire(&self, app: &Rc<App>) {
        self.app.replace(Rc::downgrade(app));
    }

    pub fn is_reading(&self, of: &str) -> bool {
        self.going.borrow().as_ref().is_some_and(|g| g.of == of)
    }

    fn draw(&self) {
        self.buttons.borrow().iter().for_each(|b| b.button.upgrade().iter().for_each(|w| show(w, self.is_reading(&b.of))));
    }

    pub fn stop(&self) {
        if let Some(g) = self.going.take() {
            g.off.send_replace(true);
            self.draw();
        }
    }

    fn say(&self, app: &App, line: &str) {
        app.shell.pane.show_notice(line);
        self.said.replace(line.to_owned());
    }

    fn toggle(self: &Rc<Self>, of: &str, text: &str) {
        let was = self.is_reading(of);
        self.stop();
        let Some(app) = self.app.borrow().upgrade().filter(|_| !was) else { return };
        let voice = current_settings().aloud;
        if !voice.is_set() {
            return self.say(&app, NOT_SET_UP);
        }
        app.shell.pane.drop_notice(&self.said.take());
        app.shell.pane.dictate.stop();
        let (on, off) = watch::channel(false);
        self.going.replace(Some(Going { of: of.to_owned(), off: on.clone() }));
        self.draw();
        let speaker: Arc<dyn Speaker> = if app.dev.is_none() { Arc::new(mic::Computer) } else { Arc::new(mic::Tone) };
        let (me, text) = (self.clone(), text.to_owned());
        glib::spawn_future_local(async move {
            let said = match me.key_of(&voice).await {
                None => Some(NO_KEY.to_owned()),
                Some(key) => {
                    let d = Draft { address: voice.address, key, model: voice.model, voice: voice.voice };
                    rt::net(async move { Line::default().read(&d, &text, speaker, off).await.err() }).await
                }
            };
            // Another answer may be read by now.
            if !me.going.borrow().as_ref().is_some_and(|g| g.off.same_channel(&on)) {
                return;
            }
            me.stop();
            said.iter().for_each(|line| me.say(&app, line));
        });
    }

    /// The key that goes with `voice`; empty when it wants none. `None`: there is one, and it
    /// can't be read.
    pub async fn key_of(&self, voice: &Voice) -> Option<String> {
        if let Some((_, key)) = self.key.borrow().as_ref().filter(|(a, _)| *a == voice.address) {
            return Some(key.clone());
        }
        if !voice.keyed {
            return Some(String::new());
        }
        let address = voice.address.clone();
        let key = rt::net(async move { secrets::load_voice_key(&address).await }).await.ok().flatten()?;
        self.key.replace(Some((voice.address.clone(), key.clone())));
        Some(key)
    }

    /// Keeps what Connect settled on, or nothing. False: the keyring did not take the key, which
    /// is known until the app ends.
    pub async fn keep(&self, app: &App, new: Option<&Draft>) -> bool {
        let old = current_settings().aloud;
        self.stop();
        self.key.replace(new.filter(|d| !d.key.is_empty()).map(|d| (d.address.clone(), d.key.clone())));
        let real = app.dev.is_none();
        let mut voice = new.map(|d| Voice { address: d.address.clone(), model: d.model.clone(), voice: d.voice.clone(), keyed: false }).unwrap_or_default();
        let mut kept = true;
        if let Some(d) = new.filter(|d| !d.key.is_empty()) {
            let (address, key) = (d.address.clone(), d.key.clone());
            kept = !real || rt::net(async move { secrets::store_voice_key(&address, &key).await }).await.is_ok();
            voice.keyed = kept;
        }
        if real && old.keyed && (!voice.keyed || old.address != voice.address) {
            rt::handle().spawn(async move { secrets::delete_voice_key(&old.address).await });
        }
        app.change_settings(|s| s.aloud = voice);
        kept
    }
}
