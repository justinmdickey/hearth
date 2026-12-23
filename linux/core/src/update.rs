//! Updates for the desktop app, from the project's releases on GitHub.
//!
//! The rule that matters: nothing is installed unless the release carries a `.sha256` file for
//! the package and the downloaded bytes match it. A missing file, an unreadable one or a
//! mismatch all end the same way: the download is deleted and nothing is installed.
//!
//! The desktop's releases live beside the phone's in one repository. The phone reads
//! `releases/latest`; the desktop's releases are never marked latest, so this reads the list of
//! releases and takes the newest one that has a desktop package (see `docs` in `linux/`).
//!
//! Installing is one command, `pkexec pacman -U <file>`, and it is handed to an [`Installer`]
//! so that no test ever runs it.

use std::path::{Path, PathBuf};
use std::time::Duration;

use serde_json::Value;
use sha2::{Digest, Sha256};

use crate::json::JsonExt;

/// Where releases come from. One place, as on the phone.
pub const REPO: &str = "justinmdickey/hearth";
pub const API_BASE: &str = "https://api.github.com";
/// A package larger than this is not a Hearth package.
/// A quiet check is made again when the last "up to date" is this old (the phone's six hours).
pub const RECHECK_AFTER_MS: i64 = 6 * 3_600_000;

/// Whether a check nobody asked for is due: nothing was checked yet in this run of the app,
/// or the last "up to date" (`up_to_date_at`, ms) is old. Never while something is in
/// progress, a version is on offer, or a check failed (`settled` false).
pub fn quiet_check_due(settled: bool, up_to_date_at: Option<i64>, now: i64) -> bool {
    settled && up_to_date_at.is_none_or(|at| now - at >= RECHECK_AFTER_MS)
}

pub const MAX_PACKAGE: u64 = 200 * 1024 * 1024;

/// Why a step failed. `plain` is one sentence for the Settings page.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum UpdateError {
    Offline,
    /// GitHub answered, but not with something usable (the status, for the log).
    Network(String),
    RateLimit,
    NoChecksum,
    ChecksumMismatch,
    TooLarge,
    UntrustedHost(String),
    /// The install command could not run, or ended with an error.
    Install(String),
    /// The system has no `pacman` or no `pkexec`.
    NoInstaller,
    Disk(String),
}

impl UpdateError {
    pub fn plain(&self) -> String {
        match self {
            UpdateError::Offline => "Can’t reach GitHub. Check the connection and try again.".to_owned(),
            UpdateError::Network(_) => "GitHub did not answer as expected. Try again later.".to_owned(),
            UpdateError::RateLimit => "GitHub is limiting requests from this address. Try again in an hour.".to_owned(),
            UpdateError::NoChecksum => "This release has no usable .sha256 file, so it was not installed.".to_owned(),
            UpdateError::ChecksumMismatch => "The download does not match its sha256, so it was deleted. Nothing was installed.".to_owned(),
            UpdateError::TooLarge => "The download is larger than a Hearth package can be, so it was stopped.".to_owned(),
            UpdateError::UntrustedHost(host) => format!("The release points at {host}, which is not GitHub. Nothing was downloaded."),
            UpdateError::Install(why) => format!("The update was not installed. {why}"),
            UpdateError::NoInstaller => "Updates install with pacman and pkexec, which this system does not have.".to_owned(),
            UpdateError::Disk(_) => "The download could not be saved. Check the free space and try again.".to_owned(),
        }
    }
}

/// A release that has a desktop package.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Release {
    /// `1.2.3`, from the package's own name.
    pub version: String,
    /// `hearth-1.2.3-1-x86_64.pkg.tar.zst`.
    pub package: String,
    pub package_url: String,
    /// The `.sha256` file of that package. `None` when the release has none: never installed.
    pub sha256_url: Option<String>,
    /// The release's page, for reading what changed.
    pub page: String,
}

/// `major.minor.patch` as numbers. Anything else is not a version.
pub fn version(v: &str) -> Option<[u64; 3]> {
    let mut parts = v.trim().trim_start_matches('v').split('.');
    let out = [parts.next()?.parse().ok()?, parts.next()?.parse().ok()?, parts.next()?.parse().ok()?];
    parts.next().is_none().then_some(out)
}

pub fn is_newer(candidate: &str, current: &str) -> bool {
    matches!((version(candidate), version(current)), (Some(a), Some(b)) if a > b)
}

/// The version in a package name, when the name is exactly a Hearth package for this
/// machine: `hearth-<version>-<build>-x86_64.pkg.tar.zst`. Nothing with a path in it.
pub fn package_version(name: &str) -> Option<String> {
    let rest = name.strip_prefix("hearth-")?.strip_suffix(&format!("-{ARCH}.pkg.tar.zst"))?;
    let (v, build) = rest.rsplit_once('-')?;
    let numeric = !build.is_empty() && build.len() <= 4 && build.bytes().all(|b| b.is_ascii_digit());
    (numeric && version(v).is_some() && v.bytes().all(|b| b.is_ascii_digit() || b == b'.')).then(|| v.to_owned())
}

/// The machine type packages are built for.
pub const ARCH: &str = "x86_64";

/// The newest release in GitHub's list (`GET /repos/{owner}/{repo}/releases`) that has a
/// desktop package. Drafts and pre-releases are skipped, and so is every release without
/// one, which is every release of the phone app.
pub fn newest(list: &Value) -> Option<Release> {
    let mut best: Option<Release> = None;
    for r in list.as_array()? {
        if r.bool_at("draft") == Some(true) || r.bool_at("prerelease") == Some(true) {
            continue;
        }
        let assets = r.arr_at("assets");
        let url = |name: &str| assets.iter().find(|a| a.str_at("name") == Some(name)).and_then(|a| a.str_at("browser_download_url")).map(str::to_owned);
        for a in assets {
            let Some(name) = a.str_at("name") else { continue };
            let (Some(v), Some(package_url)) = (package_version(name), a.str_at("browser_download_url")) else { continue };
            if best.as_ref().is_none_or(|b| is_newer(&v, &b.version)) {
                best = Some(Release { version: v, package: name.to_owned(), package_url: package_url.to_owned(), sha256_url: url(&format!("{name}.sha256")), page: r.str_at("html_url").unwrap_or("").to_owned() });
            }
        }
    }
    best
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

/// The sha256 of a file on disk.
pub fn sha256_of(path: &Path) -> std::io::Result<String> {
    use std::io::Read;
    let mut file = std::fs::File::open(path)?;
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

/// Runs the install. The real one asks for the password through pkexec; tests record.
pub trait Installer: Send + Sync {
    /// False when this system cannot install packages this way.
    fn available(&self) -> bool;
    fn install(&self, package: &Path) -> Result<(), String>;
}

/// `pkexec pacman -U --noconfirm <file>`: pkexec asks for the password in its own window.
pub struct Pacman;

/// The exact command, for the page to show before it runs.
pub fn install_command(package: &Path) -> Vec<String> {
    vec!["pkexec".to_owned(), "pacman".to_owned(), "-U".to_owned(), "--noconfirm".to_owned(), package.display().to_string()]
}

fn on_path(program: &str) -> bool {
    std::env::var_os("PATH").is_some_and(|paths| std::env::split_paths(&paths).any(|dir| dir.join(program).is_file()))
}

impl Installer for Pacman {
    fn available(&self) -> bool {
        on_path("pkexec") && on_path("pacman")
    }

    fn install(&self, package: &Path) -> Result<(), String> {
        let command = install_command(package);
        let out = std::process::Command::new(&command[0]).args(&command[1..]).stdin(std::process::Stdio::null()).output().map_err(|_| "pkexec could not be started.".to_owned())?;
        match out.status.code() {
            Some(0) => Ok(()),
            // pkexec's own codes: 126 the dialog was dismissed, 127 not authorized.
            Some(126) | Some(127) => Err("The password was not given.".to_owned()),
            _ => {
                let said = String::from_utf8_lossy(&out.stderr);
                let last = said.lines().rev().find(|l| !l.trim().is_empty()).unwrap_or("pacman ended with an error.").trim().to_owned();
                Err(last.chars().take(200).collect())
            }
        }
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
}

impl Updater {
    /// The real one: GitHub, downloads into `folder`.
    pub fn github(folder: PathBuf) -> Updater {
        Updater::at(API_BASE, REPO, true, folder)
    }

    pub fn at(base: &str, repo: &str, strict_hosts: bool, folder: PathBuf) -> Updater {
        let http =
            reqwest::Client::builder().connect_timeout(Duration::from_secs(10)).read_timeout(Duration::from_secs(30)).user_agent(concat!("hearth-desktop/", env!("CARGO_PKG_VERSION"))).https_only(strict_hosts).build().expect("http client");
        Updater { http, base: base.trim_end_matches('/').to_owned(), repo: repo.to_owned(), strict_hosts, folder }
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

    /// The newest release with a desktop package that is newer than `current`, if any.
    pub async fn check(&self, current: &str) -> Result<Option<Release>, UpdateError> {
        let url = self.trusted(&format!("{}/repos/{}/releases?per_page=30", self.base, self.repo))?;
        let list: Value = self.get(url).await?.json().await.map_err(|e| UpdateError::Network(e.to_string()))?;
        Ok(newest(&list).filter(|r| is_newer(&r.version, current)))
    }

    /// Downloads the package and checks it against the release's `.sha256` file. The file
    /// that comes back matched; in every other case nothing is left on disk.
    pub async fn download(&self, release: &Release, progress: impl Fn(u64, Option<u64>) + Send) -> Result<PathBuf, UpdateError> {
        self.checked(release, progress).await.map(|(path, _)| path)
    }

    async fn checked(&self, release: &Release, progress: impl Fn(u64, Option<u64>) + Send) -> Result<(PathBuf, String), UpdateError> {
        // The name is used as a file name: it must be exactly a package name.
        if package_version(&release.package).as_deref() != Some(release.version.as_str()) {
            return Err(UpdateError::Network("not a package name".to_owned()));
        }
        let sha_url = self.trusted(release.sha256_url.as_deref().ok_or(UpdateError::NoChecksum)?)?;
        let package_url = self.trusted(&release.package_url)?;
        let text = self.get(sha_url).await?.text().await.map_err(|e| UpdateError::Network(e.to_string()))?;
        let expected = stated_sha256(&text, &release.package).ok_or(UpdateError::NoChecksum)?;

        std::fs::create_dir_all(&self.folder).map_err(|e| UpdateError::Disk(e.to_string()))?;
        let path = self.folder.join(&release.package);
        let part = self.folder.join(format!("{}.part", release.package));
        let fetched = self.fetch(package_url, &part, &expected, progress).await;
        if let Err(e) = fetched {
            let _ = std::fs::remove_file(&part);
            return Err(e);
        }
        std::fs::rename(&part, &path).map_err(|e| UpdateError::Disk(e.to_string()))?;
        Ok((path, expected))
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

    /// Downloads, checks, and installs. The package is read from disk once more right
    /// before the install: what is installed is what was checked.
    pub async fn install(&self, release: &Release, installer: &dyn Installer, progress: impl Fn(u64, Option<u64>) + Send) -> Result<(), UpdateError> {
        if !installer.available() {
            return Err(UpdateError::NoInstaller);
        }
        let (path, expected) = self.checked(release, progress).await?;
        if sha256_of(&path).ok().as_deref() != Some(expected.as_str()) {
            let _ = std::fs::remove_file(&path);
            return Err(UpdateError::ChecksumMismatch);
        }
        let installed = installer.install(&path).map_err(UpdateError::Install);
        let _ = std::fs::remove_file(&path);
        installed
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
            {"tag_name":"linux-v0.2.0","draft":false,"prerelease":false,"html_url":"https://github.com/o/r/releases/tag/linux-v0.2.0","assets":[asset("hearth-0.2.0-1-x86_64.pkg.tar.zst"), asset("hearth-0.2.0-1-x86_64.pkg.tar.zst.sha256")]},
        ]);
        let r = newest(&list).unwrap();
        assert_eq!((r.version.as_str(), r.package.as_str()), ("0.2.0", "hearth-0.2.0-1-x86_64.pkg.tar.zst"));
        assert_eq!(r.sha256_url.as_deref(), Some("https://github.com/o/r/releases/download/t/hearth-0.2.0-1-x86_64.pkg.tar.zst.sha256"));
        assert_eq!(r.page, "https://github.com/o/r/releases/tag/linux-v0.2.0");
        // Only phone releases: nothing for the desktop.
        assert_eq!(newest(&json!([list[0].clone()])), None);
        assert_eq!(newest(&json!({"message":"Not Found"})), None);
        // A package without its checksum file is found, and marked as having none.
        let bare = json!([{"draft":false,"prerelease":false,"assets":[asset("hearth-0.4.0-1-x86_64.pkg.tar.zst")]}]);
        assert_eq!(newest(&bare).unwrap().sha256_url, None);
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
    fn the_install_is_one_exact_command() {
        assert_eq!(install_command(Path::new("/tmp/x/hearth-0.2.0-1-x86_64.pkg.tar.zst")), ["pkexec", "pacman", "-U", "--noconfirm", "/tmp/x/hearth-0.2.0-1-x86_64.pkg.tar.zst"]);
    }
}
