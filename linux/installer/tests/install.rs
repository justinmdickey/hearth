//! `hearth-install` without root and without pacman: a stand-in answers for pacman, the folder is
//! a temporary one, and the key is made up here.

use std::cell::RefCell;
use std::ffi::OsString;
use std::path::{Path, PathBuf};

use ed25519_dalek::{Signer, SigningKey};
use hearth_install::{package_build, run, sha256_of, statement, Key, Pacman, PUBLIC_KEY};

const NAME: &str = "hearth-0.2.0-1-x86_64.pkg.tar.zst";
const BYTES: &[u8] = b"a pretend package";

fn hex(raw: &[u8]) -> String {
    raw.iter().map(|b| format!("{b:02x}")).collect()
}

fn maker(seed: u8) -> SigningKey {
    SigningKey::from_bytes(&[seed; 32])
}

fn key() -> Key {
    Key::from_hex(&hex(maker(1).verifying_key().as_bytes())).unwrap()
}

struct Pretend {
    holds: &'static str,
    installed: Result<&'static str, String>,
    fails: Option<&'static str>,
    /// Something that happens between the check and the install, given the copy's path.
    meanwhile: Box<dyn Fn()>,
    /// The path and the bytes of each install.
    installs: RefCell<Vec<(PathBuf, Vec<u8>)>>,
}

impl Default for Pretend {
    fn default() -> Self {
        Pretend { holds: "hearth 0.2.0-1", installed: Ok("hearth 0.1.0-1"), fails: None, meanwhile: Box::new(|| ()), installs: RefCell::default() }
    }
}

impl Pacman for Pretend {
    fn of_file(&self, _: &Path) -> Result<String, String> {
        (self.meanwhile)();
        Ok(format!("{}\n", self.holds))
    }
    fn installed(&self) -> Result<String, String> {
        self.installed.clone().map(|s| format!("{s}\n"))
    }
    fn install(&self, package: &Path) -> Result<(), String> {
        self.installs.borrow_mut().push((package.to_owned(), std::fs::read(package).unwrap()));
        self.fails.map_or(Ok(()), |why| Err(why.to_owned()))
    }
}

/// A download folder with a package and its signature, and the place for the private folder.
struct Place {
    _dir: tempfile::TempDir,
    root: PathBuf,
}

impl Place {
    fn new() -> Place {
        let dir = tempfile::tempdir().unwrap();
        // The folder for temporary files may itself be behind a link.
        let root = dir.path().canonicalize().unwrap();
        std::fs::create_dir(root.join("downloads")).unwrap();
        let place = Place { _dir: dir, root };
        std::fs::write(place.package(), BYTES).unwrap();
        place.sign(NAME, 1);
        place
    }
    fn package(&self) -> PathBuf {
        self.root.join("downloads").join(NAME)
    }
    fn signature(&self) -> PathBuf {
        self.root.join("downloads").join(format!("{NAME}.sha256.sig"))
    }
    fn sign(&self, name: &str, seed: u8) {
        let said = statement(name, &sha256_of(&self.package()).unwrap());
        std::fs::write(self.signature(), maker(seed).sign(said.as_bytes()).to_bytes()).unwrap();
    }
    fn run(&self, path: &Path, pacman: &Pretend) -> Result<(), String> {
        let done = run(Some(&key()), &[path.into()], &self.root.join("work"), pacman);
        assert!(!self.root.join("work").exists(), "the private folder is gone again");
        done
    }
    /// Refused, and pacman was never asked to install.
    fn refused(&self, path: &Path, pacman: Pretend, why: &str) {
        let said = self.run(path, &pacman).unwrap_err();
        assert!(said.contains(why), "{said:?} should say {why:?}");
        assert!(pacman.installs.borrow().is_empty());
    }
}

#[test]
fn a_signed_newer_package_is_installed_from_the_private_copy() {
    let place = Place::new();
    let pacman = Pretend::default();
    place.run(&place.package(), &pacman).unwrap();
    assert_eq!(*pacman.installs.borrow(), [(place.root.join("work").join(NAME), BYTES.to_vec())]);
}

#[test]
fn a_file_swapped_after_the_check_changes_nothing() {
    let place = Place::new();
    let (package, signature) = (place.package(), place.signature());
    let pacman = Pretend {
        meanwhile: Box::new(move || {
            std::fs::write(&package, b"something else").unwrap();
            std::fs::remove_file(&signature).unwrap();
        }),
        ..Pretend::default()
    };
    place.run(&place.package(), &pacman).unwrap();
    assert_eq!(pacman.installs.borrow()[0].1, BYTES, "what was checked is what is installed");
}

#[test]
fn only_hearths_signature_for_these_bytes_and_this_name_counts() {
    let place = Place::new();
    let unsigned = "not signed with Hearth's key";
    place.sign(NAME, 2);
    place.refused(&place.package(), Pretend::default(), unsigned);
    // An older package's signature does not make it this version.
    place.sign("hearth-0.1.0-1-x86_64.pkg.tar.zst", 1);
    place.refused(&place.package(), Pretend::default(), unsigned);
    std::fs::write(place.signature(), b"short").unwrap();
    place.refused(&place.package(), Pretend::default(), unsigned);
    std::fs::write(place.signature(), [0u8; 65]).unwrap();
    place.refused(&place.package(), Pretend::default(), "not a Hearth package");
    place.sign(NAME, 1);
    std::fs::write(place.package(), b"a pretend packagf").unwrap();
    place.refused(&place.package(), Pretend::default(), unsigned);
    std::fs::remove_file(place.signature()).unwrap();
    place.refused(&place.package(), Pretend::default(), "could not be opened");
}

#[test]
fn the_package_must_be_hearth_and_newer() {
    let place = Place::new();
    let holds = |holds| Pretend { holds, ..Pretend::default() };
    place.refused(&place.package(), holds("other 0.2.0-1"), "something else");
    place.refused(&place.package(), holds("hearth 0.1.5-1"), "something else");
    let installed = |v| Pretend { installed: Ok(v), ..Pretend::default() };
    for v in ["hearth 0.2.0-1", "hearth 0.2.0-2", "hearth 0.10.0-1"] {
        place.refused(&place.package(), installed(v), "not newer");
    }
    place.refused(&place.package(), installed("hearth 1:0.1.0-1"), "could not be read");
    place.refused(&place.package(), Pretend { installed: Err("Hearth was not installed as a package here.".into()), ..Pretend::default() }, "not installed");
}

#[test]
fn no_link_is_followed_and_only_plain_files_are_read() {
    use std::os::unix::fs::symlink;
    let place = Place::new();
    let closed = "could not be opened";
    // A link in the way there.
    symlink(place.root.join("downloads"), place.root.join("link")).unwrap();
    place.refused(&place.root.join("link").join(NAME), Pretend::default(), closed);
    // The package itself is a link, then the signature.
    let elsewhere = place.root.join("elsewhere");
    std::fs::rename(place.package(), &elsewhere).unwrap();
    symlink(&elsewhere, place.package()).unwrap();
    place.refused(&place.package(), Pretend::default(), closed);
    std::fs::remove_file(place.package()).unwrap();
    std::fs::rename(&elsewhere, place.package()).unwrap();
    std::fs::rename(place.signature(), &elsewhere).unwrap();
    symlink(&elsewhere, place.signature()).unwrap();
    place.refused(&place.package(), Pretend::default(), closed);
    std::fs::remove_file(place.signature()).unwrap();
    std::fs::rename(&elsewhere, place.signature()).unwrap();
    // A folder, and a pipe nobody writes to: refused, not waited for.
    std::fs::remove_file(place.package()).unwrap();
    std::fs::create_dir(place.package()).unwrap();
    place.refused(&place.package(), Pretend::default(), "not a Hearth package");
    std::fs::remove_dir(place.package()).unwrap();
    rustix::fs::mknodat(rustix::fs::CWD, place.package(), rustix::fs::FileType::Fifo, rustix::fs::Mode::from_raw_mode(0o600), 0).unwrap();
    place.refused(&place.package(), Pretend::default(), "not a Hearth package");
    // One that is too large (a hole, not real bytes).
    std::fs::remove_file(place.package()).unwrap();
    std::fs::File::create(place.package()).unwrap().set_len(hearth_install::MAX_PACKAGE + 1).unwrap();
    place.refused(&place.package(), Pretend::default(), "not a Hearth package");
}

#[test]
fn it_takes_one_full_path_of_a_package_and_nothing_else() {
    let place = Place::new();
    let work = place.root.join("work");
    let with = |args: &[OsString]| run(Some(&key()), args, &work, &Pretend::default()).unwrap_err();
    let package: OsString = place.package().into();
    assert!(with(&[]).starts_with("Usage"));
    assert!(with(&["--root=/x".into(), package.clone()]).starts_with("Usage"));
    assert!(with(&[NAME.into()]).contains("not the path"));
    assert!(with(&["/etc/passwd".into()]).contains("not a Hearth package"));
    // Without a key nothing is installed, signed or not.
    assert!(run(None, std::slice::from_ref(&package), &work, &Pretend::default()).unwrap_err().contains("no key"));
    // A folder that is there already was not made by this run: left alone.
    std::fs::create_dir(&work).unwrap();
    assert!(with(&[package]).contains("private folder"));
    assert!(work.exists());
}

#[test]
fn what_pacman_says_is_passed_on_and_the_folder_still_goes() {
    let place = Place::new();
    let pacman = Pretend { fails: Some("error: failed to commit transaction"), ..Pretend::default() };
    assert_eq!(place.run(&place.package(), &pacman).unwrap_err(), "error: failed to commit transaction");
}

/// Test builds are called `0.1.0test<number>`: above all test builds with a smaller number, below
/// the 0.1.0 that is released later. (CI asks pacman's own `vercmp` the same.)
#[test]
fn a_test_build_takes_the_release_it_was_a_test_of() {
    let at = |installed: &'static str| Pretend { installed: Ok(installed), ..Pretend::default() };
    for older in ["hearth 0.2.0test57-1", "hearth 0.1.0test900-1", "hearth 0.1.0-1"] {
        let (place, pacman) = (Place::new(), at(older));
        place.run(&place.package(), &pacman).unwrap();
        assert_eq!(pacman.installs.borrow().len(), 1, "{older}");
    }
    let place = Place::new();
    for not_older in ["hearth 0.2.0-1", "hearth 0.2.0-2", "hearth 0.2.1test1-1", "hearth 0.3.0test57-1"] {
        place.refused(&place.package(), at(not_older), "not newer");
    }
    for unreadable in ["hearth 0.1.0test-1", "hearth 0.1.0test1x-1", "hearth 0.1.0rc1-1", "hearth test1-1", "hearth 0.1.0test+1-1"] {
        place.refused(&place.package(), at(unreadable), "could not be read");
    }
}

#[test]
fn only_an_exact_package_name_is_a_package() {
    assert_eq!(package_build(NAME), Some("0.2.0-1"));
    for bad in ["hearth-0.2.0-1-aarch64.pkg.tar.zst", "../hearth-0.2.0-1-x86_64.pkg.tar.zst", "hearth-0.2-1-x86_64.pkg.tar.zst", "hearth-v0.2.0-1-x86_64.pkg.tar.zst", "hearth--x86_64.pkg.tar.zst", "hearth-0.2.0test57-1-x86_64.pkg.tar.zst"]
    {
        assert_eq!(package_build(bad), None, "{bad}");
    }
}

#[test]
fn the_built_in_key_is_a_key_or_not_set() {
    assert!(PUBLIC_KEY.is_empty() || Key::built_in().is_some(), "PUBLIC_KEY is neither empty nor a public key");
    for bad in ["", "abc", &"0".repeat(64), &"g".repeat(64)] {
        assert!(Key::from_hex(bad).is_none(), "{bad}");
    }
}

#[test]
fn a_signature_made_by_openssl_as_the_release_job_makes_it_is_taken() {
    // From a throwaway key: `openssl pkeyutl -sign -rawin` over the .sha256 line of BYTES.
    let key = Key::from_hex("24a842b2db5290c89da19f239e5a2d285a5d31395fb890e426aebd7fc01a9fff").unwrap();
    let signature = "3a76254ada1cd0d103089717b993f4ab4f4ccde98595a01164a81b3cc74ba58e703ae356d1cf7fd8183e711ae766d43b7cf7016dd4ee97773cc92c8df59b5b07";
    let raw: Vec<u8> = (0..64).map(|i| u8::from_str_radix(&signature[2 * i..2 * i + 2], 16).unwrap()).collect();
    let place = Place::new();
    let sha256 = sha256_of(&place.package()).unwrap();
    assert!(key.signed(NAME, &sha256, &raw));
    assert!(!key.signed("hearth-0.3.0-1-x86_64.pkg.tar.zst", &sha256, &raw));
}
