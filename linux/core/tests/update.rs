//! The updater against a pretend release server. The install command is a recorder here:
//! pkexec and pacman are never run by a test. (The program that runs as root is tested in `installer`.)

mod common;

use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

use hearth_core::update::{Installer, Key, Release, UpdateError, Updater};
use hearth_fakehost::{release_key, FakeHost, ReleaseSha};

#[derive(Default)]
struct Recorder {
    /// The file each install was asked for, its bytes at that moment, and the signature beside it.
    installs: Mutex<Vec<(PathBuf, Vec<u8>, usize)>>,
    absent: bool,
    fail: Option<String>,
}

impl Installer for Recorder {
    fn available(&self) -> bool {
        !self.absent
    }
    fn install(&self, package: &Path) -> Result<(), String> {
        let signature = std::fs::read(format!("{}.sha256.sig", package.display())).unwrap_or_default().len();
        self.installs.lock().unwrap().push((package.to_owned(), std::fs::read(package).unwrap_or_default(), signature));
        match &self.fail {
            Some(why) => Err(why.clone()),
            None => Ok(()),
        }
    }
}

fn updater(host: &FakeHost, dir: &Path) -> Updater {
    Updater::at(&host.url(), "someone/hearth", false, dir.join("updates"), Key::from_hex(&release_key()))
}

/// What pressing Update does: download, check, install.
async fn update(u: &Updater, release: &Release, installer: &Arc<Recorder>) -> Result<(), UpdateError> {
    let path = u.download(release, installer.as_ref(), |_, _| {}).await?;
    u.install(path, installer.clone()).await
}

fn left_on_disk(dir: &Path) -> Vec<String> {
    std::fs::read_dir(dir.join("updates")).map(|d| d.filter_map(|e| e.ok()).map(|e| e.file_name().to_string_lossy().into_owned()).collect()).unwrap_or_default()
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_test_build_is_offered_the_release_it_was_a_test_of() {
    let host = FakeHost::start().await;
    let dir = tempfile::tempdir().unwrap();
    let u = updater(&host, dir.path());
    host.add_desktop_release("0.1.0", b"package bytes 0.1.0", ReleaseSha::Right);
    let offered = async |current: &str| u.check(current).await.unwrap().map(|r| r.version);
    assert_eq!(offered("0.1.0test57").await.as_deref(), Some("0.1.0"));
    assert_eq!(offered("0.0.9test57").await.as_deref(), Some("0.1.0"));
    assert_eq!(offered("0.1.0").await, None);
    assert_eq!(offered("0.1.1test1").await, None, "a test of a later version is not taken back");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_newer_release_is_found_checked_and_installed() {
    let host = FakeHost::start().await;
    let dir = tempfile::tempdir().unwrap();
    let u = updater(&host, dir.path());
    assert_eq!(u.check("0.1.0").await, Ok(None), "no releases at all");
    host.add_desktop_release("0.2.0", b"package bytes 0.2.0", ReleaseSha::Right);
    // The phone's release is the newest in the list and is not a desktop release.
    host.add_phone_release("1.30.0");
    let found = u.check("0.1.0").await.unwrap().expect("0.2.0 is newer");
    assert_eq!((found.version.as_str(), found.package.as_str()), ("0.2.0", "hearth-0.2.0-1-x86_64.pkg.tar.zst"));
    assert_eq!(u.check("0.2.0").await, Ok(None), "the same version is not an update");
    assert_eq!(u.check("0.3.0").await, Ok(None), "an older one neither");

    let rec = Arc::new(Recorder::default());
    update(&u, &found, &rec).await.unwrap();
    let installs = rec.installs.lock().unwrap();
    assert_eq!(installs.len(), 1);
    assert_eq!(installs[0].0.file_name().unwrap(), "hearth-0.2.0-1-x86_64.pkg.tar.zst");
    assert_eq!(installs[0].1, b"package bytes 0.2.0", "what was installed is what was checked");
    assert_eq!(installs[0].2, 64, "its signature lies beside it, for the installer to check again");
    assert!(left_on_disk(dir.path()).is_empty(), "the download is removed afterwards");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_release_without_a_valid_signature_is_never_offered() {
    for sha in [ReleaseSha::Unsigned, ReleaseSha::OtherKey, ReleaseSha::OtherVersion, ReleaseSha::Missing, ReleaseSha::OtherFile, ReleaseSha::Garbage] {
        let host = FakeHost::start().await;
        let dir = tempfile::tempdir().unwrap();
        let u = updater(&host, dir.path());
        host.add_desktop_release("0.3.0", b"package bytes", sha);
        assert_eq!(u.check("0.1.0").await, Err(UpdateError::NotSigned("0.3.0".into())), "{sha:?}");
        // Behind it is a signed one that is newer too: that one is offered.
        host.add_desktop_release("0.2.0", b"package bytes", ReleaseSha::Right);
        assert_eq!(u.check("0.1.0").await.unwrap().unwrap().version, "0.2.0", "{sha:?}");
        assert!(!host.release_downloads().iter().any(|n| n.ends_with(".pkg.tar.zst")), "{sha:?}: no package is fetched to look");
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_build_without_a_key_asks_and_offers_nothing() {
    let host = FakeHost::start().await;
    let dir = tempfile::tempdir().unwrap();
    host.add_desktop_release("0.2.0", b"package bytes", ReleaseSha::Right);
    let u = Updater::at(&host.url(), "someone/hearth", false, dir.path().join("updates"), None);
    assert!(!u.set_up());
    assert_eq!(u.check("0.1.0").await, Err(UpdateError::NotSetUp));
    assert!(host.release_downloads().is_empty());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_package_that_does_not_match_its_signed_sha256_is_not_installed() {
    let host = FakeHost::start().await;
    let dir = tempfile::tempdir().unwrap();
    let u = updater(&host, dir.path());
    host.add_desktop_release("0.2.0", b"package bytes", ReleaseSha::Wrong);
    let found = u.check("0.1.0").await.unwrap().expect("its signature is right");
    let rec = Arc::new(Recorder::default());
    assert_eq!(update(&u, &found, &rec).await, Err(UpdateError::ChecksumMismatch));
    assert!(rec.installs.lock().unwrap().is_empty(), "the installer never ran");
    assert!(left_on_disk(dir.path()).is_empty());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_desktop_release_behind_many_phone_releases_is_found() {
    let host = FakeHost::start().await;
    let dir = tempfile::tempdir().unwrap();
    host.add_desktop_release("0.2.0", b"package bytes", ReleaseSha::Right);
    for n in 0..230 {
        host.add_phone_release(&format!("1.{n}.0"));
    }
    let u = updater(&host, dir.path());
    assert_eq!(u.check("0.1.0").await.unwrap().map(|r| r.version).as_deref(), Some("0.2.0"));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn bytes_swapped_after_the_checksum_was_written_are_refused() {
    let host = FakeHost::start().await;
    let dir = tempfile::tempdir().unwrap();
    let u = updater(&host, dir.path());
    let name = host.add_desktop_release("0.2.0", b"the real package", ReleaseSha::Right);
    let found = u.check("0.1.0").await.unwrap().unwrap();
    host.swap_release_file(&name, b"something else entirely");
    let rec = Arc::new(Recorder::default());
    assert_eq!(update(&u, &found, &rec).await, Err(UpdateError::ChecksumMismatch));
    assert!(rec.installs.lock().unwrap().is_empty());
    assert!(left_on_disk(dir.path()).is_empty());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_release_that_points_elsewhere_is_not_downloaded() {
    let host = FakeHost::start().await;
    let other = FakeHost::start().await;
    let dir = tempfile::tempdir().unwrap();
    let u = updater(&host, dir.path());
    // The other server has the files, and a rightly signed release that points there.
    other.add_desktop_release("0.2.0", b"package bytes", ReleaseSha::Right);
    let found = updater(&other, dir.path()).check("0.1.0").await.unwrap().unwrap();
    let before = other.release_downloads().len();
    let rec = Arc::new(Recorder::default());
    assert!(matches!(update(&u, &found, &rec).await, Err(UpdateError::UntrustedHost(_))));
    assert!(rec.installs.lock().unwrap().is_empty());
    assert!(other.release_downloads().len() == before && host.release_downloads().is_empty());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn failures_are_said_and_change_nothing() {
    let host = FakeHost::start().await;
    let dir = tempfile::tempdir().unwrap();
    let u = updater(&host, dir.path());
    host.add_desktop_release("0.2.0", b"package bytes", ReleaseSha::Right);
    let found = u.check("0.1.0").await.unwrap().unwrap();
    // A system without pacman or pkexec: the package is not downloaded.
    let none = Arc::new(Recorder { absent: true, ..Recorder::default() });
    assert_eq!(update(&u, &found, &none).await, Err(UpdateError::NoInstaller));
    assert!(!host.release_downloads().iter().any(|n| n.ends_with(".pkg.tar.zst")));
    // The password dialog was dismissed: said, and the download is removed.
    let refused = Arc::new(Recorder { fail: Some("The password was not given.".to_owned()), ..Recorder::default() });
    let e = update(&u, &found, &refused).await.unwrap_err();
    assert_eq!(e.plain(), "The update was not installed. The password was not given.");
    assert!(left_on_disk(dir.path()).is_empty());
    // GitHub limits the address.
    host.limit_releases(true);
    assert_eq!(u.check("0.1.0").await, Err(UpdateError::RateLimit));
    // No server at all.
    let gone = Updater::at("http://127.0.0.1:9", "someone/hearth", false, dir.path().join("updates"), Key::from_hex(&release_key()));
    assert_eq!(gone.check("0.1.0").await, Err(UpdateError::Offline));
}

/// The real `hearth-install`, as pkexec would start it, with a stand-in for pacman alone.
struct AsRoot {
    work: PathBuf,
    /// What is on this computer: what pacman says of the installed package.
    on_disk: Mutex<String>,
    /// Something that happens to the download while the password is typed.
    meanwhile: Box<dyn Fn(&Path) + Send + Sync>,
}

impl AsRoot {
    fn new(dir: &Path, installed: &str, meanwhile: impl Fn(&Path) + Send + Sync + 'static) -> Arc<AsRoot> {
        Arc::new(AsRoot { work: dir.join("private"), on_disk: Mutex::new(installed.to_owned()), meanwhile: Box::new(meanwhile) })
    }
}

impl hearth_install::Pacman for AsRoot {
    fn of_file(&self, package: &Path) -> Result<String, String> {
        // The pretend package holds what pacman says of it.
        std::fs::read_to_string(package).map_err(|e| e.to_string())
    }
    fn installed(&self) -> Result<String, String> {
        Ok(self.on_disk.lock().unwrap().clone())
    }
    fn install(&self, package: &Path) -> Result<(), String> {
        assert!(package.starts_with(&self.work), "only the private copy is installed");
        let holds = self.of_file(package)?;
        *self.on_disk.lock().unwrap() = holds;
        Ok(())
    }
}

impl Installer for AsRoot {
    fn available(&self) -> bool {
        true
    }
    fn install(&self, package: &Path) -> Result<(), String> {
        let package = package.canonicalize().unwrap();
        (self.meanwhile)(&package);
        hearth_install::run(Key::from_hex(&release_key()).as_ref(), &[package.into_os_string()], &self.work, self)
    }
}

async fn press_update(u: &Updater, current: &str, root: &Arc<AsRoot>) -> Result<(), UpdateError> {
    let found = u.check(current).await?.expect("something newer");
    let path = u.download(&found, root.as_ref(), |_, _| {}).await?;
    u.install(path, root.clone()).await
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn from_the_release_list_to_the_installed_package() {
    let host = FakeHost::start().await;
    let dir = tempfile::tempdir().unwrap();
    let u = updater(&host, dir.path());
    host.add_desktop_release("0.1.0", b"hearth 0.1.0-1", ReleaseSha::Right);
    // A test build becomes the release it was a test of, and that one the next.
    let root = AsRoot::new(dir.path(), "hearth 0.1.0test57-1", |_| ());
    press_update(&u, "0.1.0test57", &root).await.unwrap();
    assert_eq!(*root.on_disk.lock().unwrap(), "hearth 0.1.0-1");
    assert_eq!(u.check("0.1.0").await, Ok(None), "and now it is up to date");
    host.add_desktop_release("0.2.0", b"hearth 0.2.0-1", ReleaseSha::Right);
    press_update(&u, "0.1.0", &root).await.unwrap();
    assert_eq!(*root.on_disk.lock().unwrap(), "hearth 0.2.0-1");
    assert!(left_on_disk(dir.path()).is_empty() && !root.work.exists(), "nothing is left behind");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_installer_trusts_nothing_the_app_checked() {
    let host = FakeHost::start().await;
    let dir = tempfile::tempdir().unwrap();
    let u = updater(&host, dir.path());
    host.add_desktop_release("0.2.0", b"hearth 0.2.0-1", ReleaseSha::Right);
    let said = |e: UpdateError| e.plain();
    // Another file is put in its place while the password is typed.
    let swapped = AsRoot::new(dir.path(), "hearth 0.1.0-1", |p| std::fs::write(p, b"hearth 0.2.0-1 and more").unwrap());
    let e = press_update(&u, "0.1.0", &swapped).await.unwrap_err();
    assert_eq!(said(e), "The update was not installed. The package is not signed with Hearth's key.");
    // The signature is taken away.
    let bare = AsRoot::new(dir.path(), "hearth 0.1.0-1", |p| std::fs::remove_file(format!("{}.sha256.sig", p.display())).unwrap());
    assert!(matches!(press_update(&u, "0.1.0", &bare).await, Err(UpdateError::Install(_))));
    // The computer has it already: installed in a terminal while this window stayed open.
    let already = AsRoot::new(dir.path(), "hearth 0.2.0-1", |_| ());
    let e = press_update(&u, "0.1.0", &already).await.unwrap_err();
    assert_eq!(said(e), "The update was not installed. This version is not newer than the installed one.");
    for (root, still) in [(swapped, "hearth 0.1.0-1"), (bare, "hearth 0.1.0-1"), (already, "hearth 0.2.0-1")] {
        assert_eq!(*root.on_disk.lock().unwrap(), still, "nothing was installed");
        assert!(!root.work.exists());
    }
    assert!(left_on_disk(dir.path()).is_empty());
}
