//! The updater against a pretend release server. The install command is a recorder here:
//! pkexec and pacman are never run by a test.

mod common;

use std::path::{Path, PathBuf};
use std::sync::Mutex;

use hearth_core::update::{self, Installer, UpdateError, Updater};
use hearth_fakehost::{FakeHost, ReleaseSha};

#[derive(Default)]
struct Recorder {
    /// The file each install was asked for, and its bytes at that moment.
    installs: Mutex<Vec<(PathBuf, Vec<u8>)>>,
    absent: bool,
    fail: Option<String>,
}

impl Installer for Recorder {
    fn available(&self) -> bool {
        !self.absent
    }
    fn install(&self, package: &Path) -> Result<(), String> {
        self.installs.lock().unwrap().push((package.to_owned(), std::fs::read(package).unwrap_or_default()));
        match &self.fail {
            Some(why) => Err(why.clone()),
            None => Ok(()),
        }
    }
}

fn updater(host: &FakeHost, dir: &Path) -> Updater {
    Updater::at(&host.url(), "someone/hearth", false, dir.join("updates"))
}

fn left_on_disk(dir: &Path) -> Vec<String> {
    std::fs::read_dir(dir.join("updates")).map(|d| d.filter_map(|e| e.ok()).map(|e| e.file_name().to_string_lossy().into_owned()).collect()).unwrap_or_default()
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

    let rec = Recorder::default();
    u.install(&found, &rec, |_, _| {}).await.unwrap();
    let installs = rec.installs.lock().unwrap();
    assert_eq!(installs.len(), 1);
    assert_eq!(installs[0].0.file_name().unwrap(), "hearth-0.2.0-1-x86_64.pkg.tar.zst");
    assert_eq!(installs[0].1, b"package bytes 0.2.0", "what was installed is what was checked");
    assert!(left_on_disk(dir.path()).is_empty(), "the download is removed afterwards");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn nothing_is_installed_without_a_matching_sha256() {
    for (sha, want) in [
        (ReleaseSha::Wrong, UpdateError::ChecksumMismatch),
        (ReleaseSha::Missing, UpdateError::NoChecksum),
        (ReleaseSha::OtherFile, UpdateError::NoChecksum),
        (ReleaseSha::Garbage, UpdateError::NoChecksum),
    ] {
        let host = FakeHost::start().await;
        let dir = tempfile::tempdir().unwrap();
        let u = updater(&host, dir.path());
        host.add_desktop_release("0.2.0", b"package bytes", sha);
        let found = u.check("0.1.0").await.unwrap().expect("it is listed");
        let rec = Recorder::default();
        assert_eq!(u.install(&found, &rec, |_, _| {}).await, Err(want.clone()), "{sha:?}");
        assert!(rec.installs.lock().unwrap().is_empty(), "{sha:?}: the install command never ran");
        assert!(left_on_disk(dir.path()).is_empty(), "{sha:?}: nothing is left on disk");
        // Without a checksum the package itself is not even fetched.
        if want == UpdateError::NoChecksum {
            assert!(!host.release_downloads().iter().any(|n| n.ends_with(".pkg.tar.zst")), "{sha:?}");
        }
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn bytes_swapped_after_the_checksum_was_written_are_refused() {
    let host = FakeHost::start().await;
    let dir = tempfile::tempdir().unwrap();
    let u = updater(&host, dir.path());
    let name = host.add_desktop_release("0.2.0", b"the real package", ReleaseSha::Right);
    let found = u.check("0.1.0").await.unwrap().unwrap();
    host.swap_release_file(&name, b"something else entirely");
    let rec = Recorder::default();
    assert_eq!(u.install(&found, &rec, |_, _| {}).await, Err(UpdateError::ChecksumMismatch));
    assert!(rec.installs.lock().unwrap().is_empty());
    assert!(left_on_disk(dir.path()).is_empty());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_release_that_points_elsewhere_is_not_downloaded() {
    let host = FakeHost::start().await;
    let other = FakeHost::start().await;
    let dir = tempfile::tempdir().unwrap();
    let u = updater(&host, dir.path());
    // The other server has the files; this one's release would have to point there.
    other.add_desktop_release("0.2.0", b"package bytes", ReleaseSha::Right);
    let mut found = updater(&other, dir.path()).check("0.1.0").await.unwrap().unwrap();
    let rec = Recorder::default();
    assert!(matches!(u.install(&found, &rec, |_, _| {}).await, Err(UpdateError::UntrustedHost(_))));
    // A name that is not exactly a package name is never used as a file name.
    found.package = "../hearth-0.2.0-1-x86_64.pkg.tar.zst".to_owned();
    assert!(updater(&other, dir.path()).install(&found, &rec, |_, _| {}).await.is_err());
    assert!(rec.installs.lock().unwrap().is_empty());
    assert!(other.release_downloads().is_empty() && host.release_downloads().is_empty());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn failures_are_said_and_change_nothing() {
    let host = FakeHost::start().await;
    let dir = tempfile::tempdir().unwrap();
    let u = updater(&host, dir.path());
    host.add_desktop_release("0.2.0", b"package bytes", ReleaseSha::Right);
    let found = u.check("0.1.0").await.unwrap().unwrap();
    // A system without pacman or pkexec: nothing is downloaded.
    let none = Recorder { absent: true, ..Recorder::default() };
    assert_eq!(u.install(&found, &none, |_, _| {}).await, Err(UpdateError::NoInstaller));
    assert!(host.release_downloads().is_empty());
    // The password dialog was dismissed: said, and the download is removed.
    let refused = Recorder { fail: Some("The password was not given.".to_owned()), ..Recorder::default() };
    let e = u.install(&found, &refused, |_, _| {}).await.unwrap_err();
    assert_eq!(e.plain(), "The update was not installed. The password was not given.");
    assert!(left_on_disk(dir.path()).is_empty());
    // GitHub limits the address.
    host.limit_releases(true);
    assert_eq!(u.check("0.1.0").await, Err(UpdateError::RateLimit));
    // No server at all.
    let gone = Updater::at("http://127.0.0.1:9", "someone/hearth", false, dir.path().join("updates"));
    assert_eq!(gone.check("0.1.0").await, Err(UpdateError::Offline));
    assert_eq!(update::install_command(Path::new("/x/p"))[..3], ["pkexec", "pacman", "-U"]);
}
