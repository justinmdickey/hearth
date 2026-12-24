//! First connection: the server's address and the token, nothing else.

use std::rc::Rc;

use adw::prelude::*;
use gtk::glib;

use hearth_core::secrets::KeyringProblem;
use hearth_core::ServerUrl;

use super::App;

pub struct ConnectPage {
    pub root: gtk::Widget,
    address: gtk::Entry,
    token: gtk::PasswordEntry,
    hint: gtk::Label,
    error: gtk::Label,
    button: gtk::Button,
    /// Shown when the system has no keyring: why, and the way on without saving the token.
    no_keyring: gtk::Label,
    session_only: gtk::Button,
}

/// What the connect screen says when the system has no keyring.
const NO_KEYRING: &str = "This system has no keyring, so the token cannot be saved safely. You can connect for this session and enter it again next time.";

/// The same when there is one, but it stayed locked.
const LOCKED: &str = "Your keyring is locked, so the token cannot be saved. Unlock it and connect again, or connect for this session and enter the token again next time.";

fn field_label(text: &str) -> gtk::Label {
    let l = gtk::Label::builder().label(text).xalign(0.0).build();
    l.add_css_class("field-label");
    l
}

impl ConnectPage {
    pub fn new() -> ConnectPage {
        let title = gtk::Label::builder().label("Hearth").xalign(0.0).build();
        title.add_css_class("connect-title");
        let sub = gtk::Label::builder().label("Connect to your server").xalign(0.0).margin_bottom(14).build();
        sub.add_css_class("dim");

        let address = gtk::Entry::builder().placeholder_text("https://").input_purpose(gtk::InputPurpose::Url).build();
        address.add_css_class("field");
        let token = gtk::PasswordEntry::builder().show_peek_icon(true).build();
        token.add_css_class("field");

        let hint = gtk::Label::builder().label("Not encrypted. Fine at home, not over the internet.").xalign(0.0).wrap(true).visible(false).build();
        hint.add_css_class("muted");
        hint.add_css_class("small");
        let error = gtk::Label::builder().xalign(0.0).wrap(true).visible(false).build();
        error.add_css_class("error-text");

        let button = gtk::Button::builder().label("Connect").halign(gtk::Align::End).margin_top(10).build();
        button.add_css_class("primary");
        button.set_size_request(120, -1);
        let no_keyring = gtk::Label::builder().label(NO_KEYRING).xalign(0.0).wrap(true).visible(false).margin_top(6).build();
        no_keyring.add_css_class("muted");
        no_keyring.add_css_class("small");
        let session_only = gtk::Button::builder().label("Connect for this session").halign(gtk::Align::End).margin_top(10).visible(false).build();
        session_only.add_css_class("primary");

        let column = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(8).valign(gtk::Align::Center).margin_start(24).margin_end(24).build();
        column.append(&title);
        column.append(&sub);
        column.append(&field_label("Server address"));
        column.append(&address);
        column.append(&hint);
        let token_label = field_label("Token");
        token_label.set_margin_top(8);
        column.append(&token_label);
        column.append(&token);
        column.append(&error);
        column.append(&no_keyring);
        column.append(&button);
        column.append(&session_only);

        let clamp = adw::Clamp::builder().unit(adw::LengthUnit::Px).maximum_size(420).child(&column).vexpand(true).build();
        let view = adw::ToolbarView::new();
        view.add_top_bar(&adw::HeaderBar::builder().show_title(false).build());
        view.set_content(Some(&clamp));
        ConnectPage { root: view.upcast(), address, token, hint, error, button, no_keyring, session_only }
    }

    pub fn set_error(&self, error: Option<&str>) {
        self.error.set_label(error.unwrap_or(""));
        self.error.set_visible(error.is_some());
    }

    pub fn set_busy(&self, busy: bool) {
        self.button.set_sensitive(!busy);
        self.session_only.set_sensitive(!busy);
        self.button.set_label(if busy { "Connecting" } else { "Connect" });
    }

    /// The token could not be kept safe: says so and offers to go on without saving it. The
    /// usual button makes way, so there is one thing to press.
    pub fn offer_session_only(&self, on: bool) {
        self.no_keyring.set_visible(on);
        self.session_only.set_visible(on);
        self.button.set_visible(!on);
    }

    /// Offers the way on without saving the token, with the reason it cannot be saved.
    pub fn offer_session_because(&self, why: KeyringProblem) {
        self.no_keyring.set_label(match why {
            KeyringProblem::Locked => LOCKED,
            KeyringProblem::Unavailable => NO_KEYRING,
        });
        self.offer_session_only(true);
    }

    /// True while the way on without a keyring is offered.
    pub fn offering_session_only(&self) -> bool {
        self.session_only.is_visible()
    }

    pub fn set_address(&self, address: &str) {
        self.address.set_text(address);
    }

    /// The address as typed (dev walk).
    pub fn address_text(&self) -> String {
        self.address.text().to_string()
    }

    /// Whether the keyboard is in the address (dev walk).
    pub fn in_address(&self) -> bool {
        self.address.root().and_then(|r| r.focus()).is_some_and(|f| f.is_ancestor(&self.address))
    }

    /// The token does not stay in the window once it is in the keyring.
    pub fn clear_token(&self) {
        self.token.set_text("");
    }

    pub fn focus(&self) {
        if self.address.text().is_empty() {
            self.address.grab_focus();
        } else {
            self.token.grab_focus();
        }
    }

    /// Dev only (screenshots): fills the fields.
    pub fn fill(&self, address: &str, token: &str) {
        self.address.set_text(address);
        self.token.set_text(token);
    }
}

pub fn wire(app: &Rc<App>) {
    let page = &app.connect;
    let submit = {
        let app = app.clone();
        move || {
            let (address, token) = (app.connect.address.text().to_string(), app.connect.token.text().to_string());
            let app = app.clone();
            glib::spawn_future_local(async move { app.connect_with(address, token).await });
        }
    };
    let s = submit.clone();
    page.button.connect_clicked(move |_| s());
    let app2 = app.clone();
    page.session_only.connect_clicked(move |_| {
        let (address, token) = (app2.connect.address.text().to_string(), app2.connect.token.text().to_string());
        let app = app2.clone();
        glib::spawn_future_local(async move { app.connect(address, token, false).await });
    });
    // Another address or token is another try at saving it.
    let app2 = app.clone();
    page.token.connect_changed(move |_| app2.connect.offer_session_only(false));
    let s = submit.clone();
    page.token.connect_activate(move |_| s());
    let app2 = app.clone();
    page.address.connect_activate(move |_| {
        app2.connect.token.grab_focus();
    });
    let app2 = app.clone();
    page.address.connect_changed(move |entry| {
        let plain = ServerUrl::normalize(&entry.text()).map(|s| s.is_plain_http() && !s.is_local()).unwrap_or(false);
        app2.connect.hint.set_visible(plain);
    });
}
