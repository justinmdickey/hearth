//! Hearth for the Linux desktop. Everything that is not a window lives in `hearth-core`;
//! this crate only draws and forwards what the person does.

mod mic;
mod rt;
mod settings;
mod style;
mod ui;

use adw::prelude::*;

pub const APP_ID: &str = "dev.dickey.Hearth";

fn main() -> gtk::glib::ExitCode {
    // A walk is a run of its own: it never hands over to a Hearth that is open already.
    let flags = if ui::devshot::headless() { gtk::gio::ApplicationFlags::NON_UNIQUE } else { gtk::gio::ApplicationFlags::default() };
    let app = adw::Application::builder().application_id(APP_ID).flags(flags).build();
    app.connect_startup(|_| ui::setup_style());
    app.connect_activate(ui::activate);
    app.run()
}
