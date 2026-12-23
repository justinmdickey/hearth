//! What makes a file a Hearth update, and the steps that install one.
//!
//! The app uses the first half (names, versions, the signature) to decide what it offers. The
//! program `hearth-install` uses all of it, as root: it is handed the path of a package, trusts
//! nothing about it, and works only on a copy no one else can write to.
//!
//! What is signed is the `.sha256` file's one line, `<sha256>  <package name>`: the bytes and
//! the version in one statement.

use std::ffi::OsString;
use std::fs::File;
use std::io::{Read, Write};
use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt};
use std::path::{Path, PathBuf};

use ed25519_dalek::{Signature, VerifyingKey};
use rustix::fs::{openat2, Mode, OFlags, ResolveFlags, CWD};
use sha2::{Digest, Sha256};

mod key;
pub use key::PUBLIC_KEY;

/// A package larger than this is not a Hearth package.
pub const MAX_PACKAGE: u64 = 200 * 1024 * 1024;
/// The signature lies beside the package under the package's name and this. (Not `.sig`: pacman
/// reads that as a PGP signature of its own.)
pub const SIGNATURE_SUFFIX: &str = ".sha256.sig";
pub const SIGNATURE_LEN: usize = 64;
/// The machine type packages are built for.
pub const ARCH: &str = "x86_64";

/// `major.minor.patch` as numbers. Anything else is not a version.
pub fn version(v: &str) -> Option<[u64; 3]> {
    let mut parts = v.trim().trim_start_matches('v').split('.');
    let out = [parts.next()?.parse().ok()?, parts.next()?.parse().ok()?, parts.next()?.parse().ok()?];
    parts.next().is_none().then_some(out)
}

/// What a test build's number stands behind: `0.1.0test57` is test build 57 of what becomes 0.1.0.
/// pacman orders it the same: letters right after a version come before that version.
pub const TEST: &str = "test";

/// An installed version as something that compares: `0.1.0`, or a test build of it, which comes
/// before it and after the test builds with a smaller number. Releases are never test builds, so
/// what is offered or installed goes through [`version`] and [`package_build`], which take none.
pub fn installed_version(v: &str) -> Option<([u64; 3], u64)> {
    let digits = |s: &str| !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit());
    let (plain, test) = match v.split_once(TEST) {
        Some((plain, n)) => (plain, n.parse().ok().filter(|_| digits(n))?),
        None => (v, u64::MAX),
    };
    plain.split('.').all(digits).then_some((version(plain)?, test))
}

/// The version and build in a package name, `0.2.0-1`, when the name is exactly a Hearth
/// package for this machine: `hearth-<version>-<build>-x86_64.pkg.tar.zst`. Nothing with a path in it.
pub fn package_build(name: &str) -> Option<&str> {
    let full = name.strip_prefix("hearth-")?.strip_suffix(".pkg.tar.zst")?.strip_suffix(ARCH)?.strip_suffix('-')?;
    (build(full).is_some() && !full.contains(TEST)).then_some(full)
}

/// `0.2.0-1` or `0.2.0test57-1` as numbers that compare.
fn build(full: &str) -> Option<(([u64; 3], u64), u64)> {
    let (v, n) = full.rsplit_once('-')?;
    let digits = !n.is_empty() && n.len() <= 4 && n.bytes().all(|b| b.is_ascii_digit());
    digits.then_some((installed_version(v)?, n.parse().ok()?))
}

/// The key packages are checked against.
#[derive(Clone, Debug)]
pub struct Key(VerifyingKey);

impl Key {
    /// The one built into this program, if it has one.
    pub fn built_in() -> Option<Key> {
        Key::from_hex(PUBLIC_KEY)
    }

    pub fn from_hex(hex: &str) -> Option<Key> {
        let hex = hex.trim();
        if hex.len() != 64 || !hex.bytes().all(|b| b.is_ascii_hexdigit()) {
            return None;
        }
        let mut raw = [0u8; 32];
        for (i, b) in raw.iter_mut().enumerate() {
            *b = u8::from_str_radix(&hex[2 * i..2 * i + 2], 16).ok()?;
        }
        VerifyingKey::from_bytes(&raw).ok().filter(|k| !k.is_weak()).map(Key)
    }

    /// Whether `signature` says that the package called `package` has these bytes.
    pub fn signed(&self, package: &str, sha256: &str, signature: &[u8]) -> bool {
        Signature::from_slice(signature).is_ok_and(|s| self.0.verify_strict(statement(package, sha256).as_bytes(), &s).is_ok())
    }
}

/// What is signed: the line `sha256sum` writes for the package.
pub fn statement(package: &str, sha256: &str) -> String {
    format!("{sha256}  {package}\n")
}

/// The sha256 of a file on disk.
pub fn sha256_of(path: &Path) -> std::io::Result<String> {
    let mut file = File::open(path)?;
    let (mut hash, mut buf) = (Sha256::new(), vec![0u8; 1 << 16]);
    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hash.update(&buf[..n]);
    }
    Ok(hash.finalize().iter().map(|b| format!("{b:02x}")).collect())
}

/// The three things asked of pacman. Tests answer for it.
pub trait Pacman {
    /// `<name> <version>-<build>` of a package file.
    fn of_file(&self, package: &Path) -> Result<String, String>;
    /// The same of the Hearth that is installed.
    fn installed(&self) -> Result<String, String>;
    fn install(&self, package: &Path) -> Result<(), String>;
}

/// The whole of `hearth-install <package>`. `work` is a folder that does not exist yet, in a
/// place only root can write to; it is gone again afterwards.
pub fn run(key: Option<&Key>, args: &[OsString], work: &Path, pacman: &dyn Pacman) -> Result<(), String> {
    let key = key.ok_or("This build of Hearth has no key to check updates with.")?;
    let [path] = args else { return Err("Usage: hearth-install <package>".into()) };
    let path = Path::new(path);
    let name = path.file_name().and_then(|n| n.to_str()).filter(|_| path.is_absolute()).ok_or("That is not the path of a package.")?;
    let full = package_build(name).ok_or("That is not a Hearth package.")?;

    let work = Work::new(work)?;
    let copy = work.0.join(name);
    let signature = read_signature(&path.with_file_name(format!("{name}{SIGNATURE_SUFFIX}")))?;
    copy_package(path, &copy)?;

    install_checked(key, name, full, &copy, &signature, pacman)
}

/// Everything after the copy was made. It knows nothing of the file the copy came from, which can
/// change as it likes.
fn install_checked(key: &Key, name: &str, full: &str, copy: &Path, signature: &[u8], pacman: &dyn Pacman) -> Result<(), String> {
    let sha256 = sha256_of(copy).map_err(|_| "The package could not be read.")?;
    if !key.signed(name, &sha256, signature) {
        return Err("The package is not signed with Hearth's key.".into());
    }
    if pacman.of_file(copy)?.trim() != format!("hearth {full}") {
        return Err("The package holds something else than its name says.".into());
    }
    let installed = pacman.installed()?;
    let now = installed.trim().strip_prefix("hearth ").and_then(build).ok_or("The installed version could not be read.")?;
    if build(full) <= Some(now) {
        return Err("This version is not newer than the installed one.".into());
    }
    pacman.install(copy)
}

/// The folder of one install. Only its owner can look into it.
struct Work(PathBuf);

impl Work {
    fn new(path: &Path) -> Result<Work, String> {
        // It must not be there yet: what is, was not made here.
        std::fs::DirBuilder::new().mode(0o700).create(path).map_err(|_| "No private folder could be made for the update.")?;
        Ok(Work(path.to_owned()))
    }
}

impl Drop for Work {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

/// Opens a plain file for reading. No link is followed anywhere in the path, and nothing that is
/// not a file (a pipe, a device) is waited for or read.
fn open_plain(path: &Path, most: u64) -> Result<File, String> {
    let flags = OFlags::RDONLY | OFlags::CLOEXEC | OFlags::NONBLOCK | OFlags::NOCTTY;
    let fd = openat2(CWD, path, flags, Mode::empty(), ResolveFlags::NO_SYMLINKS).map_err(|_| "The package or its signature could not be opened.")?;
    let file = File::from(fd);
    let meta = file.metadata().map_err(|_| "The package could not be read.")?;
    if !meta.is_file() || meta.len() > most {
        return Err("That is not a Hearth package.".into());
    }
    Ok(file)
}

fn read_signature(path: &Path) -> Result<Vec<u8>, String> {
    let mut out = Vec::new();
    open_plain(path, SIGNATURE_LEN as u64)?.take(SIGNATURE_LEN as u64).read_to_end(&mut out).map_err(|_| "The signature could not be read.")?;
    Ok(out)
}

fn copy_package(from: &Path, to: &Path) -> Result<(), String> {
    // The file can grow while it is read: the limit holds for what is copied, too.
    let mut from = open_plain(from, MAX_PACKAGE)?.take(MAX_PACKAGE);
    let mut copy = std::fs::OpenOptions::new().write(true).create_new(true).mode(0o600).open(to).map_err(|_| "The package could not be copied.")?;
    std::io::copy(&mut from, &mut copy).and_then(|_| copy.flush()).map_err(|_| "The package could not be copied.".to_owned())
}
