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
