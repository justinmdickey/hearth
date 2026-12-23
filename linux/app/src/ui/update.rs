//! The app's own update: the state behind the Update section of Settings. The rules (which
//! release, the sha256 check, the one install command) are in `hearth_core::update`.

use std::path::{Path, PathBuf};
use std::rc::Rc;
use std::sync::Arc;

use gtk::glib;
use hearth_core::update::{Installer, Pacman, Release, UpdateError, Updater};

use super::App;
use crate::rt;

/// Where the update stands.
#[derive(Clone, Debug, PartialEq)]
pub enum UpState {
    Idle,
    Checking,
    UpToDate,
    Found { release: Release, can_install: bool },
    /// Downloading or installing: the line to show.
    Working(String),
    Installed(String),
    Failed(String),
}

/// The updater and what installs for it.
pub struct Update {
    updater: Updater,
    installer: Arc<dyn Installer>,
    /// Dev only: where the stand-in installer writes what it was asked to install.
    record: Option<PathBuf>,
}

/// Dev only, for a pretend release server: writes down what it was handed and installs nothing.
struct WriteDown(PathBuf);

impl Installer for WriteDown {
    fn available(&self) -> bool {
        true
    }
    fn install(&self, package: &Path) -> Result<(), String> {
        let name = package.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
        let sha = hearth_core::update::sha256_of(package).map_err(|e| e.to_string())?;
        std::fs::write(&self.0, format!("{name} {sha}\n")).map_err(|e| e.to_string())
    }
}

impl Update {
    /// GitHub and pacman. With a pretend server (`HEARTH_DEV_SERVER`) and `HEARTH_DEV_RELEASES`
    /// set, that address instead, and then nothing is ever installed: the stand-in only
    /// writes down what it was given.
    pub fn new(dev: bool) -> Update {
        let folder = dirs::cache_dir().unwrap_or_else(std::env::temp_dir).join("hearth").join("updates");
        match std::env::var("HEARTH_DEV_RELEASES").ok().filter(|v| dev && !v.is_empty()) {
            Some(base) => {
                let record = folder.join("installed.txt");
                // What an earlier run wrote down is not this run's.
                let _ = std::fs::remove_file(&record);
                Update { updater: Updater::at(&base, hearth_core::update::REPO, false, folder), installer: Arc::new(WriteDown(record.clone())), record: Some(record) }
            }
            None => Update { updater: Updater::github(folder), installer: Arc::new(Pacman), record: None },
        }
    }
}

impl App {
    fn set_update(&self, state: UpState) {
        self.settings.set_update(&state);
        self.update_state.replace(state);
    }

    /// The button of the Update section: checks, or installs what the check found.
    pub fn update_pressed(self: &Rc<Self>) {
        let state = self.update_state.borrow().clone();
        match state {
            UpState::Found { release, can_install: true } => self.install_update(release),
            UpState::Checking | UpState::Working(_) => {}
            _ => self.check_update(),
        }
    }

    pub fn check_update(self: &Rc<Self>) {
        self.set_update(UpState::Checking);
        let (app, updater, can_install) = (self.clone(), self.update.updater.clone(), self.update.installer.available());
        glib::spawn_future_local(async move {
            let found = rt::net(async move { updater.check(env!("CARGO_PKG_VERSION")).await }).await;
            app.set_update(match found {
                Ok(Some(release)) => UpState::Found { release, can_install },
                Ok(None) => UpState::UpToDate,
                Err(e) => UpState::Failed(e.plain()),
            });
        });
    }

    fn install_update(self: &Rc<Self>, release: Release) {
        self.set_update(UpState::Working(format!("Downloading {}", release.version)));
        let (app, updater, installer) = (self.clone(), self.update.updater.clone(), self.update.installer.clone());
        glib::spawn_future_local(async move {
            let version = release.version.clone();
            let done: Result<(), UpdateError> = rt::net(async move { updater.install(&release, installer.as_ref(), |_, _| {}).await }).await;
            app.set_update(match done {
                Ok(()) => UpState::Installed(version),
                Err(e) => UpState::Failed(e.plain()),
            });
        });
    }

    /// Opens the found release's page in the browser.
    pub fn open_release_page(&self) {
        if let UpState::Found { release, .. } = &*self.update_state.borrow() {
            if release.page.starts_with("https://") {
                gtk::UriLauncher::new(&release.page).launch(Some(&self.window), gtk::gio::Cancellable::NONE, |_| {});
            }
        }
    }

    /// Dev walk: what the stand-in installer was last asked to install.
    pub fn update_installed(&self) -> Option<String> {
        std::fs::read_to_string(self.update.record.as_ref()?).ok()
    }
}
