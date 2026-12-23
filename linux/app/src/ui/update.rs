//! The app's own update: the state behind the Update section of Settings. The rules (which
//! release, its signature, the sha256 check, the one install command) are in `hearth_core::update`.

use std::path::{Path, PathBuf};
use std::rc::Rc;
use std::sync::Arc;

use gtk::prelude::*;
use gtk::{gio, glib};
use hearth_core::update::{Installer, Key, Pacman, Release, UpdateError, Updater, RELEASES_PAGE};

use super::App;
use crate::rt;

/// Where the update stands.
#[derive(Clone, Debug, PartialEq)]
pub enum UpState {
    /// This build has no key to check releases with: it asks and offers nothing.
    NotSetUp,
    Idle,
    Checking,
    UpToDate,
    Found {
        release: Release,
        can_install: bool,
    },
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
    /// Checks by itself (start, every six hours, on opening Settings). Off with a pretend
    /// server: a test never asks GitHub, and the walk asks when it means to.
    pub auto: bool,
}

/// What a check nobody asked for leaves behind: a failure (offline, GitHub away) changes nothing
/// and says nothing.
fn quiet_result(found: Result<Option<Release>, UpdateError>, can_install: bool) -> Option<UpState> {
    match found {
        Ok(Some(release)) => Some(UpState::Found { release, can_install }),
        Ok(None) => Some(UpState::UpToDate),
        Err(_) => None,
    }
}

fn now_ms() -> i64 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_millis() as i64).unwrap_or(0)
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
    /// set, that address instead (its key in `HEARTH_DEV_RELEASES_KEY`), and then nothing is ever installed: the stand-in only
    /// writes down what it was given.
    pub fn new(dev: bool) -> Update {
        let folder = dirs::cache_dir().unwrap_or_else(std::env::temp_dir).join("hearth").join("updates");
        match std::env::var("HEARTH_DEV_RELEASES").ok().filter(|v| dev && !v.is_empty()) {
            Some(base) => {
                let record = folder.join("installed.txt");
                // What an earlier run wrote down is not this run's.
                let _ = std::fs::remove_file(&record);
                let key = std::env::var("HEARTH_DEV_RELEASES_KEY").ok().and_then(|k| Key::from_hex(&k));
                Update { updater: Updater::at(&base, hearth_core::update::REPO, false, folder, key), installer: Arc::new(WriteDown(record.clone())), record: Some(record), auto: false }
            }
            None => {
                let updater = Updater::github(folder);
                let auto = !dev && updater.set_up();
                Update { updater, installer: Arc::new(Pacman), record: None, auto }
            }
        }
    }

    /// Where the Update section starts.
    pub fn first_state(&self) -> UpState {
        if self.updater.set_up() {
            UpState::Idle
        } else {
            UpState::NotSetUp
        }
    }
}

impl App {
    pub(super) fn set_update(&self, state: UpState) {
        self.settings.set_update(&state);
        // A version is out: an accent dot on the Settings button says so, and nothing else does.
        self.shell.set_update_dot(matches!(state, UpState::Found { .. }));
        if state == UpState::UpToDate {
            self.update_checked.set(Some(now_ms()));
        }
        self.update_state.replace(state);
    }

    /// The check nobody asked for, when one is due. It downloads and installs nothing, and a
    /// failure leaves no trace.
    pub fn quiet_check(self: &Rc<Self>) {
        let settled = |s: &UpState| matches!(s, UpState::Idle | UpState::UpToDate);
        if !hearth_core::update::quiet_check_due(settled(&self.update_state.borrow()), self.update_checked.get(), now_ms()) {
            return;
        }
        let (app, updater, can_install) = (self.clone(), self.update.updater.clone(), self.update.installer.available());
        glib::spawn_future_local(async move {
            let found = rt::net(async move { updater.check(&hearth_core::update::this_version()).await }).await;
            // Something asked for meanwhile (a press of the button) wins.
            if !settled(&app.update_state.borrow()) {
                return;
            }
            if let Some(state) = quiet_result(found, can_install) {
                app.set_update(state);
            }
        });
    }

    /// Starts the quiet checks: soon after the start, then hourly (six hours after the last
    /// "up to date" is when one is really made).
    pub fn start_quiet_checks(self: &Rc<Self>) {
        if !self.update.auto {
            return;
        }
        let weak = Rc::downgrade(self);
        glib::timeout_add_seconds_local(30, move || {
            let Some(app) = weak.upgrade() else { return glib::ControlFlow::Break };
            app.quiet_check();
            let weak = Rc::downgrade(&app);
            glib::timeout_add_seconds_local(3600, move || match weak.upgrade() {
                Some(app) => {
                    app.quiet_check();
                    glib::ControlFlow::Continue
                }
                None => glib::ControlFlow::Break,
            });
            glib::ControlFlow::Break
        });
    }

    /// Dev walk: the last "up to date" is made this old.
    pub fn age_update_check(&self, by_ms: i64) {
        self.update_checked.set(self.update_checked.get().map(|at| at - by_ms));
    }

    /// The button of the Update section: checks, or installs what the check found.
    pub fn update_pressed(self: &Rc<Self>) {
        let state = self.update_state.borrow().clone();
        match state {
            UpState::Found { release, can_install: true } => self.install_update(release),
            UpState::Checking | UpState::Working(_) | UpState::NotSetUp => {}
            _ => self.check_update(),
        }
    }

    pub fn check_update(self: &Rc<Self>) {
        self.set_update(UpState::Checking);
        let (app, updater, can_install) = (self.clone(), self.update.updater.clone(), self.update.installer.available());
        glib::spawn_future_local(async move {
            let found = rt::net(async move { updater.check(&hearth_core::update::this_version()).await }).await;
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
            let (version, fetch, with) = (release.version.clone(), updater.clone(), installer.clone());
            let fetched = rt::net(async move { fetch.download(&release, with.as_ref(), |_, _| {}).await }).await;
            let path = match fetched {
                Ok(path) => path,
                Err(e) => return app.set_update(UpState::Failed(e.plain())),
            };
            // Closed while it was downloading: nobody is here to give a password.
            if !app.window.is_visible() {
                return;
            }
            app.set_update(UpState::Working(format!("Installing {version}")));
            // The window can be closed from here on; the app itself stays until this is over.
            let _stay = app.window.application().map(|a: gtk::Application| a.upcast::<gio::Application>().hold());
            let done: Result<(), UpdateError> = rt::net(async move { updater.install(path, installer).await }).await;
            app.set_update(match done {
                Ok(()) => UpState::Installed(version),
                Err(e) => UpState::Failed(e.plain()),
            });
        });
    }

    /// Opens the found release's page in the browser, or the list of releases when this build
    /// cannot look for itself.
    pub fn open_release_page(&self) {
        let page = match &*self.update_state.borrow() {
            UpState::Found { release, .. } => release.page.clone(),
            UpState::NotSetUp => RELEASES_PAGE.to_owned(),
            _ => return,
        };
        if page.starts_with("https://") {
            gtk::UriLauncher::new(&page).launch(Some(&self.window), gio::Cancellable::NONE, |_| {});
        }
    }

    /// Dev walk: what the stand-in installer was last asked to install.
    pub fn update_installed(&self) -> Option<String> {
        std::fs::read_to_string(self.update.record.as_ref()?).ok()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_version_shown_is_the_packages() {
        use hearth_core::update::{this_version, version_text};
        // Set while the package is built (packaging/PKGBUILD).
        if let Ok(package) = std::env::var("HEARTH_PACKAGE_VERSION") {
            assert_eq!(this_version(), package);
        }
        assert_eq!(version_text("0.1.0"), "Hearth 0.1.0");
        assert_eq!(version_text("0.1.0test57"), "Hearth 0.1.0, test build 57");
    }

    #[test]
    fn a_quiet_check_that_fails_changes_nothing() {
        assert_eq!(quiet_result(Err(UpdateError::Offline), true), None);
        assert_eq!(quiet_result(Ok(None), true), Some(UpState::UpToDate));
    }
}
