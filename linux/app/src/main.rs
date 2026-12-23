//! Hearth for the Linux desktop. Everything that is not a window lives in `hearth-core`;
//! this crate only draws and forwards what the person does.

mod rt;
mod settings;
mod style;
mod ui;

use adw::prelude::*;

pub const APP_ID: &str = "dev.dickey.Hearth";

fn main() -> gtk::glib::ExitCode {
    let app = adw::Application::builder().application_id(APP_ID).build();
    app.connect_startup(|_| ui::setup_style());
    app.connect_activate(ui::activate);
    app.run()
}
