//! Updates for the desktop app, from the project's releases on GitHub.
//!
//! The rule that matters: a release is offered only when its `.sha256` file is signed with
//! Hearth's key (see [`hearth_install`]), and it is installed only when the downloaded bytes match
//! that file. In every other case the download is deleted and nothing is installed. A build
//! without a key offers nothing.
//!
//! The desktop's releases live beside the phone's in one repository. The phone reads
//! `releases/latest`; the desktop's releases are never marked latest, so this reads the list of
//! releases and takes the newest one that has a desktop package (see `linux/README.md`).
//!
//! Installing is one command, `/usr/bin/pkexec /usr/lib/hearth/hearth-install <file>`, and it is
//! handed to an [`Installer`] so that no test ever runs it. That program checks the signature
//! again, on a copy only root can write to.

use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

pub use hearth_install::Key;
use hearth_install::{installed_version, package_build, version, SIGNATURE_LEN, SIGNATURE_SUFFIX, TEST};
pub use hearth_install::{sha256_of, ARCH, MAX_PACKAGE};
use serde_json::Value;
use sha2::{Digest, Sha256};

use crate::json::JsonExt;

/// Where releases come from. One place, as on the phone.
pub const REPO: &str = "justinmdickey/hearth";
pub const API_BASE: &str = "https://api.github.com";
/// What the app is made from.
pub const SOURCE_PAGE: &str = "https://github.com/justinmdickey/hearth";
/// Every release, for a person to read and download from.
pub const RELEASES_PAGE: &str = "https://github.com/justinmdickey/hearth/releases";
/// GitHub's largest page, and how many of them are read at most.
const PER_PAGE: usize = 100;
const MAX_PAGES: usize = 20;
/// A `.sha256` file is one line.
const MAX_NOTE: usize = 4096;

/// A quiet check is made again when the last "up to date" is this old (the phone's six hours).
pub const RECHECK_AFTER_MS: i64 = 6 * 3_600_000;

/// Whether a check nobody asked for is due: nothing was checked yet in this run of the app,
/// or the last "up to date" (`up_to_date_at`, ms) is old. Never while something is in
/// progress, a version is on offer, or a check failed (`settled` false).
pub fn quiet_check_due(settled: bool, up_to_date_at: Option<i64>, now: i64) -> bool {
    settled && up_to_date_at.is_none_or(|at| now - at >= RECHECK_AFTER_MS)
}

/// Why a step failed. `plain` is one sentence for the Settings page.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum UpdateError {
    Offline,
    /// GitHub answered, but not with something usable (the status, for the log).
    Network(String),
    RateLimit,
    /// This build has no key to check releases with.
    NotSetUp,
    /// There is a newer release (its version), but none that Hearth's key signed.
    NotSigned(String),
    ChecksumMismatch,
    TooLarge,
    UntrustedHost(String),
    /// The install command could not run, or ended with an error.
    Install(String),
    /// The system has no `pacman`, no `pkexec`, or not the program that came with the package.
    NoInstaller,
    Disk(String),
}

impl UpdateError {
    pub fn plain(&self) -> String {
        match self {
            UpdateError::Offline => "Can’t reach GitHub. Check the connection and try again.".to_owned(),
            UpdateError::Network(_) => "GitHub did not answer as expected. Try again later.".to_owned(),
            UpdateError::RateLimit => "GitHub is limiting requests from this address. Try again in an hour.".to_owned(),
            UpdateError::NotSetUp => "Updates are not set up in this build.".to_owned(),
            UpdateError::NotSigned(version) => format!("Version {version} is out, but it is not signed with Hearth’s key, so it is not offered."),
            UpdateError::ChecksumMismatch => "The download does not match its sha256, so it was deleted. Nothing was installed.".to_owned(),
            UpdateError::TooLarge => "The download is larger than a Hearth package can be, so it was stopped.".to_owned(),
            UpdateError::UntrustedHost(host) => format!("The release points at {host}, which is not GitHub. Nothing was downloaded."),
            UpdateError::Install(why) => format!("The update was not installed. {why}"),
            UpdateError::NoInstaller => "Updates install with pacman and pkexec, and only when Hearth itself was installed as a package.".to_owned(),
            UpdateError::Disk(_) => "The download could not be saved. Check the free space and try again.".to_owned(),
        }
    }
}

/// A release with a desktop package, as the list states it. Nothing about it is checked yet.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Listed {
    /// `1.2.3`, from the package's own name.
    pub version: String,
    /// `hearth-1.2.3-1-x86_64.pkg.tar.zst`.
    pub package: String,
    pub package_url: String,
    /// The `.sha256` file of that package and its signature. Without both it is never offered.
    pub sha256_url: Option<String>,
    pub signature_url: Option<String>,
    /// The release's page, for reading what changed.
    pub page: String,
}

/// A newer release whose signature was checked: only [`Updater::check`] makes one.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Release {
    pub version: String,
    pub package: String,
    pub page: String,
    package_url: String,
    /// The bytes the signature speaks for.
    sha256: String,
    signature: Vec<u8>,
}

/// The number of a test build, given to the compiler by `packaging/PKGBUILD`. A release has none.
const TEST_BUILD: Option<&str> = option_env!("HEARTH_TEST_BUILD");

/// The version of this app as pacman knows it: `0.1.0`, or `0.1.0test57` for a test build.
pub fn this_version() -> String {
    match TEST_BUILD {
        Some(n) if !n.is_empty() => format!("{}{TEST}{n}", env!("CARGO_PKG_VERSION")),
        _ => env!("CARGO_PKG_VERSION").to_owned(),
    }
}

/// A version as Settings writes it: `Hearth 0.1.0`, or `Hearth 0.1.0, test build 57`.
pub fn version_text(version: &str) -> String {
    match version.split_once(TEST) {
        Some((plain, n)) => format!("Hearth {plain}, test build {n}"),
        None => format!("Hearth {version}"),
    }
}

/// Whether the release `candidate` is newer than `current`, which may be a test build.
pub fn is_newer(candidate: &str, current: &str) -> bool {
    matches!((version(candidate), installed_version(current)), (Some(a), Some(b)) if (a, u64::MAX) > b)
}

/// The version in a package name, when the name is exactly a Hearth package for this machine.
pub fn package_version(name: &str) -> Option<String> {
    package_build(name).and_then(|full| full.split_once('-')).map(|(v, _)| v.to_owned())
}

/// The releases in a page of GitHub's list (`GET /repos/{owner}/{repo}/releases`) that have a
/// desktop package, newest version first. Drafts and pre-releases are skipped, and so is every
/// release without one, which is every release of the phone app.
pub fn desktop_releases(list: &Value) -> Vec<Listed> {
    let mut found = Vec::new();
    for r in list.as_array().into_iter().flatten() {
        if r.bool_at("draft") == Some(true) || r.bool_at("prerelease") == Some(true) {
            continue;
        }
        let assets = r.arr_at("assets");
        let url = |name: &str| assets.iter().find(|a| a.str_at("name") == Some(name)).and_then(|a| a.str_at("browser_download_url")).map(str::to_owned);
        for a in assets {
            let Some(name) = a.str_at("name") else { continue };
            let (Some(v), Some(package_url)) = (package_version(name), a.str_at("browser_download_url")) else { continue };
            found.push(Listed {
                version: v,
                package: name.to_owned(),
                package_url: package_url.to_owned(),
                sha256_url: url(&format!("{name}.sha256")),
                signature_url: url(&format!("{name}{SIGNATURE_SUFFIX}")),
                page: r.str_at("html_url").unwrap_or("").to_owned(),
            });
        }
    }
    found.sort_by_key(|l| std::cmp::Reverse(version(&l.version)));
    found
}

/// The sha256 a `.sha256` file states for `file`: `<64 hex>  <file name>` (as `sha256sum`
/// writes it) or the bare hex. A line for another file does not count.
pub fn stated_sha256(text: &str, file: &str) -> Option<String> {
    for line in text.lines() {
        let t = line.trim();
        let hash = t.split([' ', '\t']).next().unwrap_or("");
        if hash.len() != 64 || !hash.bytes().all(|b| b.is_ascii_hexdigit()) {
            continue;
        }
        let name = t[hash.len()..].trim().trim_start_matches('*');
        if name.is_empty() || name == file {
            return Some(hash.to_ascii_lowercase());
        }
    }
    None
}

pub fn sha256_hex(bytes: &[u8]) -> String {
    Sha256::digest(bytes).iter().map(|b| format!("{b:02x}")).collect()
}

/// Runs the install. The real one asks for the password through pkexec; tests record. It takes as
/// long as the person takes, so it is called on a thread of its own.
pub trait Installer: Send + Sync {
    /// False when this system cannot install packages this way.
    fn available(&self) -> bool;
    /// Installs `package`; its signature lies beside it.
    fn install(&self, package: &Path) -> Result<(), String>;
}

/// The whole paths: no `PATH` decides what asks for the password or what runs as root.
const PKEXEC: &str = "/usr/bin/pkexec";
const PACMAN: &str = "/usr/bin/pacman";
const HELPER: &str = "/usr/lib/hearth/hearth-install";

/// pkexec asks for the password in the desktop's own window, then starts the program that came
/// with the package.
pub struct Pacman;

/// The exact command.
pub fn install_command(package: &Path) -> [&std::ffi::OsStr; 3] {
    [PKEXEC.as_ref(), HELPER.as_ref(), package.as_os_str()]
}

/// How the command ended, from its exit code and what it wrote to stderr.
pub fn outcome(code: Option<i32>, said: &str) -> Result<(), String> {
    match code {
        Some(0) => Ok(()),
        // pkexec's own two: the window was closed, and everything else that kept it from asking.
        Some(126) => Err("The password was not given.".to_owned()),
        Some(127) => Err("This desktop did not allow it, or could not ask for the password.".to_owned()),
        _ => {
            let last = said.lines().rev().find(|l| !l.trim().is_empty()).unwrap_or("The installer ended with an error.").trim();
            Err(last.chars().take(200).collect())
        }
    }
}

impl Installer for Pacman {
    fn available(&self) -> bool {
        [PKEXEC, PACMAN, HELPER].iter().all(|p| Path::new(p).is_file())
    }

    fn install(&self, package: &Path) -> Result<(), String> {
        // The installer follows no links, so it gets the path without any.
        let package = package.canonicalize().map_err(|_| "The download is gone.".to_owned())?;
        let [program, args @ ..] = install_command(&package);
        let out = std::process::Command::new(program).args(args).stdin(std::process::Stdio::null()).output().map_err(|_| "pkexec could not be started.".to_owned())?;
        outcome(out.status.code(), &String::from_utf8_lossy(&out.stderr))
    }
}

/// Talks to the release server.
#[derive(Clone)]
pub struct Updater {
    http: reqwest::Client,
    base: String,
    repo: String,
    /// True for the real thing: https only, and only GitHub's hosts. Tests against a
    /// pretend server on this machine turn it off.
    strict_hosts: bool,
    folder: PathBuf,
    key: Option<Key>,
}

impl Updater {
    /// The real one: GitHub, the built-in key, downloads into `folder`.
    pub fn github(folder: PathBuf) -> Updater {
        Updater::at(API_BASE, REPO, true, folder, Key::built_in())
    }

    /// Whether this build has a key. Without one nothing is asked, offered or installed.
    pub fn set_up(&self) -> bool {
        self.key.is_some()
    }

    pub fn at(base: &str, repo: &str, strict_hosts: bool, folder: PathBuf, key: Option<Key>) -> Updater {
        let http =
            reqwest::Client::builder().connect_timeout(Duration::from_secs(10)).read_timeout(Duration::from_secs(30)).user_agent(concat!("hearth-desktop/", env!("CARGO_PKG_VERSION"))).https_only(strict_hosts).build().expect("http client");
        Updater { http, base: base.trim_end_matches('/').to_owned(), repo: repo.to_owned(), strict_hosts, folder, key }
    }

    fn trusted(&self, url: &str) -> Result<url::Url, UpdateError> {
        let u = url::Url::parse(url).map_err(|_| UpdateError::UntrustedHost("an unreadable address".to_owned()))?;
        let host = u.host_str().unwrap_or("").to_owned();
        let base = url::Url::parse(&self.base).ok();
        let same = base.as_ref().is_some_and(|b| b.host_str() == u.host_str() && b.port_or_known_default() == u.port_or_known_default() && b.scheme() == u.scheme());
        let github = host == "github.com" || host.ends_with(".github.com") || host.ends_with(".githubusercontent.com");
        let ok = if self.strict_hosts { u.scheme() == "https" && (same || github) } else { same };
        if ok {
            Ok(u)
        } else {
            Err(UpdateError::UntrustedHost(if host.is_empty() { "an unreadable address".to_owned() } else { host }))
        }
    }

    async fn get(&self, url: url::Url) -> Result<reqwest::Response, UpdateError> {
        let r = self.http.get(url).header("Accept", "application/vnd.github+json, */*").send().await.map_err(|e| if e.is_connect() || e.is_timeout() { UpdateError::Offline } else { UpdateError::Network(e.to_string()) })?;
        // Redirects were followed: where it ended must be trusted too.
        self.trusted(r.url().as_str())?;
        match r.status().as_u16() {
            200 => Ok(r),
            403 | 429 => Err(UpdateError::RateLimit),
            other => Err(UpdateError::Network(format!("status {other}"))),
        }
    }

    /// The newest release that is newer than `current` and signed with Hearth's key, if any.
    pub async fn check(&self, current: &str) -> Result<Option<Release>, UpdateError> {
        let key = self.key.as_ref().ok_or(UpdateError::NotSetUp)?;
        let mut newer = Vec::new();
        // The phone's releases are in the same list. It is newest first, so the first page that
        // has a desktop package has the newest one.
        for page in 1..=MAX_PAGES {
            let url = self.trusted(&format!("{}/repos/{}/releases?per_page={PER_PAGE}&page={page}", self.base, self.repo))?;
            let list: Value = self.get(url).await?.json().await.map_err(|e| UpdateError::Network(e.to_string()))?;
            let found = desktop_releases(&list);
            if !found.is_empty() || list.as_array().is_none_or(|l| l.len() < PER_PAGE) {
                newer = found.into_iter().filter(|r| is_newer(&r.version, current)).collect();
                break;
            }
        }
        let Some(newest) = newer.first().map(|r| r.version.clone()) else { return Ok(None) };
        for listed in newer.into_iter().take(5) {
            if let Some(release) = self.signed(listed, key).await? {
                return Ok(Some(release));
            }
        }
        Err(UpdateError::NotSigned(newest))
    }

    /// `listed` when its signature is there and right, `None` when not.
    async fn signed(&self, listed: Listed, key: &Key) -> Result<Option<Release>, UpdateError> {
        let (Some(sha256_url), Some(signature_url)) = (&listed.sha256_url, &listed.signature_url) else { return Ok(None) };
        self.trusted(&listed.package_url)?;
        let Some(text) = self.small(self.trusted(sha256_url)?, MAX_NOTE).await? else { return Ok(None) };
        let Some(sha256) = stated_sha256(&String::from_utf8_lossy(&text), &listed.package) else { return Ok(None) };
        let Some(signature) = self.small(self.trusted(signature_url)?, SIGNATURE_LEN).await? else { return Ok(None) };
        if !key.signed(&listed.package, &sha256, &signature) {
            return Ok(None);
        }
        Ok(Some(Release { version: listed.version, package: listed.package, page: listed.page, package_url: listed.package_url, sha256, signature }))
    }

    /// A small file whole; `None` when it is larger than it can be.
    async fn small(&self, url: url::Url, most: usize) -> Result<Option<Vec<u8>>, UpdateError> {
        let mut r = self.get(url).await?;
        let mut out = Vec::new();
        while let Some(chunk) = r.chunk().await.map_err(|e| UpdateError::Network(e.to_string()))? {
            out.extend_from_slice(&chunk);
            if out.len() > most {
                return Ok(None);
            }
        }
        Ok(Some(out))
    }

    /// Downloads the package and checks it against what the signature speaks for. The file that
    /// comes back matched, and its signature lies beside it; in every other case nothing is left
    /// on disk. Nothing is fetched when `installer` could not install it.
    pub async fn download(&self, release: &Release, installer: &dyn Installer, progress: impl Fn(u64, Option<u64>) + Send) -> Result<PathBuf, UpdateError> {
        if !installer.available() {
            return Err(UpdateError::NoInstaller);
        }
        let package_url = self.trusted(&release.package_url)?;
        self.clear();
        let disk = |e: std::io::Error| UpdateError::Disk(e.to_string());
        std::fs::create_dir_all(&self.folder).map_err(disk)?;
        let path = self.folder.join(&release.package);
        let part = self.folder.join(format!("{}.part", release.package));
        let done = match self.fetch(package_url, &part, &release.sha256, progress).await {
            Ok(()) => std::fs::write(self.folder.join(format!("{}{SIGNATURE_SUFFIX}", release.package)), &release.signature).and_then(|()| std::fs::rename(&part, &path)).map_err(disk),
            Err(e) => Err(e),
        };
        if let Err(e) = done {
            self.clear();
            return Err(e);
        }
        Ok(path)
    }

    /// Removes every download, also one an earlier run did not finish.
    fn clear(&self) {
        for entry in std::fs::read_dir(&self.folder).into_iter().flatten().flatten() {
            if entry.file_name().to_string_lossy().starts_with("hearth-") {
                let _ = std::fs::remove_file(entry.path());
            }
        }
    }

    async fn fetch(&self, url: url::Url, part: &Path, expected: &str, progress: impl Fn(u64, Option<u64>) + Send) -> Result<(), UpdateError> {
        use std::io::Write;
        let mut r = self.get(url).await?;
        let total = r.content_length();
        if total.is_some_and(|t| t > MAX_PACKAGE) {
            return Err(UpdateError::TooLarge);
        }
        let mut file = std::fs::File::create(part).map_err(|e| UpdateError::Disk(e.to_string()))?;
        let (mut hash, mut done) = (Sha256::new(), 0u64);
        while let Some(chunk) = r.chunk().await.map_err(|e| if e.is_timeout() { UpdateError::Offline } else { UpdateError::Network(e.to_string()) })? {
            done += chunk.len() as u64;
            if done > MAX_PACKAGE {
                return Err(UpdateError::TooLarge);
            }
            hash.update(&chunk);
            file.write_all(&chunk).map_err(|e| UpdateError::Disk(e.to_string()))?;
            progress(done, total);
        }
        file.sync_all().map_err(|e| UpdateError::Disk(e.to_string()))?;
        let actual: String = hash.finalize().iter().map(|b| format!("{b:02x}")).collect();
        if actual != expected {
            return Err(UpdateError::ChecksumMismatch);
        }
        Ok(())
    }

    /// Installs what [`download`](Self::download) left at `path`, on a thread of its own (the
    /// password can take minutes), and removes the download.
    pub async fn install(&self, path: PathBuf, installer: Arc<dyn Installer>) -> Result<(), UpdateError> {
        let done = tokio::task::spawn_blocking(move || installer.install(&path)).await.unwrap_or_else(|_| Err("The installer broke off.".to_owned()));
        self.clear();
        done.map_err(UpdateError::Install)
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn a_quiet_check_is_due_at_first_and_six_hours_after_up_to_date() {
        use super::{quiet_check_due, RECHECK_AFTER_MS};
        assert!(quiet_check_due(true, None, 0));
        assert!(!quiet_check_due(true, Some(1_000), 1_000 + RECHECK_AFTER_MS - 1));
        assert!(quiet_check_due(true, Some(1_000), 1_000 + RECHECK_AFTER_MS));
        // Busy, on offer or failed: never by itself.
        assert!(!quiet_check_due(false, None, 0));
    }

    use super::*;
    use serde_json::json;

    #[test]
    fn versions_compare_by_number() {
        assert!(is_newer("0.10.0", "0.9.9") && is_newer("1.0.0", "0.99.99") && is_newer("v0.1.1", "0.1.0"));
        assert!(!is_newer("0.1.0", "0.1.0") && !is_newer("0.0.9", "0.1.0"));
        // What is not three numbers is never newer.
        assert!(!is_newer("2", "0.1.0") && !is_newer("1.0.0-beta", "0.1.0") && !is_newer("latest", "0.1.0") && !is_newer("1.0.0.1", "0.1.0"));
    }

    #[test]
    fn only_an_exact_package_name_is_a_package() {
        assert_eq!(package_version("hearth-0.2.0-1-x86_64.pkg.tar.zst").as_deref(), Some("0.2.0"));
        assert_eq!(package_version("hearth-12.0.3-12-x86_64.pkg.tar.zst").as_deref(), Some("12.0.3"));
        for bad in [
            "hearth-1.29.1.apk",
            "hearth-0.2.0-1-aarch64.pkg.tar.zst",
            "hearth-0.2.0-1-x86_64.pkg.tar.zst.sha256",
            "../hearth-0.2.0-1-x86_64.pkg.tar.zst",
            "hearth-../../x-0.2.0-1-x86_64.pkg.tar.zst",
            "hearth-0.2-1-x86_64.pkg.tar.zst",
            "hearth-0.2.0-x86_64.pkg.tar.zst",
            "hearth-0.2.0-a-x86_64.pkg.tar.zst",
            "other-0.2.0-1-x86_64.pkg.tar.zst",
            "hearth-+0.2.0-1-x86_64.pkg.tar.zst",
        ] {
            assert_eq!(package_version(bad), None, "{bad}");
        }
    }

    fn asset(name: &str) -> Value {
        json!({"name": name, "browser_download_url": format!("https://github.com/o/r/releases/download/t/{name}")})
    }

    #[test]
    fn the_newest_release_with_a_desktop_package_is_taken() {
        let list = json!([
            // The phone's newest release, marked latest by GitHub: no desktop package, skipped.
            {"tag_name":"v1.30.0","draft":false,"prerelease":false,"html_url":"https://github.com/o/r/releases/tag/v1.30.0","assets":[asset("hearth-1.30.0.apk"), asset("hearth-1.30.0.apk.sha256"), asset("latest.json")]},
            {"tag_name":"linux-v0.3.0","draft":true,"prerelease":false,"assets":[asset("hearth-0.3.0-1-x86_64.pkg.tar.zst"), asset("hearth-0.3.0-1-x86_64.pkg.tar.zst.sha256")]},
            {"tag_name":"linux-v0.2.5","draft":false,"prerelease":true,"assets":[asset("hearth-0.2.5-1-x86_64.pkg.tar.zst"), asset("hearth-0.2.5-1-x86_64.pkg.tar.zst.sha256")]},
            {"tag_name":"linux-v0.1.9","draft":false,"prerelease":false,"assets":[asset("hearth-0.1.9-1-x86_64.pkg.tar.zst"), asset("hearth-0.1.9-1-x86_64.pkg.tar.zst.sha256")]},
            {"tag_name":"linux-v0.2.0","draft":false,"prerelease":false,"html_url":"https://github.com/o/r/releases/tag/linux-v0.2.0","assets":[asset("hearth-0.2.0-1-x86_64.pkg.tar.zst"), asset("hearth-0.2.0-1-x86_64.pkg.tar.zst.sha256"), asset("hearth-0.2.0-1-x86_64.pkg.tar.zst.sha256.sig")]},
        ]);
        let found = desktop_releases(&list);
        assert_eq!(found.iter().map(|r| r.version.as_str()).collect::<Vec<_>>(), ["0.2.0", "0.1.9"]);
        let r = &found[0];
        assert_eq!(r.package, "hearth-0.2.0-1-x86_64.pkg.tar.zst");
        assert_eq!(r.sha256_url.as_deref(), Some("https://github.com/o/r/releases/download/t/hearth-0.2.0-1-x86_64.pkg.tar.zst.sha256"));
        assert_eq!(r.signature_url.as_deref(), Some("https://github.com/o/r/releases/download/t/hearth-0.2.0-1-x86_64.pkg.tar.zst.sha256.sig"));
        assert_eq!(r.page, "https://github.com/o/r/releases/tag/linux-v0.2.0");
        assert_eq!(found[1].signature_url, None);
        // Only phone releases: nothing for the desktop.
        assert_eq!(desktop_releases(&json!([list[0].clone()])), []);
        assert_eq!(desktop_releases(&json!({"message":"Not Found"})), []);
    }

    #[test]
    fn a_checksum_file_must_name_this_file_or_none() {
        let hex = "a".repeat(64);
        assert_eq!(stated_sha256(&format!("{hex}  hearth-0.2.0-1-x86_64.pkg.tar.zst\n"), "hearth-0.2.0-1-x86_64.pkg.tar.zst"), Some(hex.clone()));
        assert_eq!(stated_sha256(&format!("{}\n", hex.to_uppercase()), "x"), Some(hex.clone()));
        assert_eq!(stated_sha256(&format!("{hex} *x"), "x"), Some(hex.clone()));
        assert_eq!(stated_sha256(&format!("{hex}  another-file"), "x"), None);
        assert_eq!(stated_sha256(&hex[..63], "x"), None);
        assert_eq!(stated_sha256(&format!("{}g", &hex[..63]), "x"), None);
        assert_eq!(stated_sha256("", "x"), None);
        assert_eq!(stated_sha256("<html>Not Found</html>", "x"), None);
    }

    #[test]
    fn the_real_updater_talks_to_github_only_and_only_over_https() {
        let u = Updater::github(PathBuf::from("/nonexistent"));
        assert!(u.trusted("https://api.github.com/repos/o/r/releases").is_ok());
        assert!(u.trusted("https://github.com/o/r/releases/download/t/f").is_ok());
        assert!(u.trusted("https://objects.githubusercontent.com/x").is_ok());
        for bad in ["http://github.com/o/r/f", "https://github.com.example.org/f", "https://example.org/f", "https://notgithub.com/f", "file:///etc/passwd", "not a url"] {
            assert!(matches!(u.trusted(bad), Err(UpdateError::UntrustedHost(_))), "{bad}");
        }
    }

    #[test]
    fn the_install_is_one_exact_command_with_whole_paths() {
        assert_eq!(install_command(Path::new("/x/hearth-0.2.0-1-x86_64.pkg.tar.zst")), ["/usr/bin/pkexec", "/usr/lib/hearth/hearth-install", "/x/hearth-0.2.0-1-x86_64.pkg.tar.zst"]);
    }

    #[test]
    fn the_password_is_blamed_only_when_it_was_not_given() {
        assert_eq!(outcome(Some(0), "a warning"), Ok(()));
        assert_eq!(outcome(Some(126), "x").unwrap_err(), "The password was not given.");
        assert!(!outcome(Some(127), "x").unwrap_err().contains("not given"));
        assert_eq!(outcome(Some(1), "first\nThis version is not newer than the installed one.\n\n").unwrap_err(), "This version is not newer than the installed one.");
        assert_eq!(outcome(None, "").unwrap_err(), "The installer ended with an error.");
    }
}
