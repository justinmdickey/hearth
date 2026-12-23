//! A pretend release server, shaped like GitHub's: a list of releases and their files.
//! For the updater's tests. Nothing here is a real package.

use std::collections::HashMap;

use axum::extract::{Path, Query, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use ed25519_dalek::{Signer, SigningKey};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};

use super::{AppState, FakeHost};

/// What the `.sha256` file of a pretend release says, and what its signature is worth.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Sha {
    Right,
    /// Signed, but the checksum of other bytes: a damaged or swapped package.
    Wrong,
    /// The release has no `.sha256` file.
    Missing,
    /// A checksum line for a file with another name.
    OtherFile,
    /// The file is there and says nothing usable.
    Garbage,
    /// Everything right, but not signed.
    Unsigned,
    /// Signed with another key.
    OtherKey,
    /// The signature of another version's package with the same bytes.
    OtherVersion,
}

fn signer(seed: u8) -> SigningKey {
    SigningKey::from_bytes(&[seed; 32])
}

/// The public half of the made-up key pretend releases are signed with, as hex.
pub fn release_key() -> String {
    signer(7).verifying_key().as_bytes().iter().map(|b| format!("{b:02x}")).collect()
}

#[derive(Default)]
pub(crate) struct Releases {
    /// This server's own address, for the links in the list.
    pub base: String,
    pub list: Vec<Value>,
    pub files: Vec<(String, Vec<u8>)>,
    pub downloads: Vec<String>,
    pub limited: bool,
}

fn hex(bytes: &[u8]) -> String {
    Sha256::digest(bytes).iter().map(|b| format!("{b:02x}")).collect()
}

fn asset(base: &str, name: &str) -> Value {
    json!({"name": name, "browser_download_url": format!("{base}/releases/download/{name}")})
}

/// Adds a desktop release to the top of the list. Returns the package's name.
pub(crate) fn add_desktop(r: &mut Releases, version: &str, bytes: &[u8], sha: Sha) -> String {
    let base = r.base.clone();
    let name = format!("hearth-{version}-1-x86_64.pkg.tar.zst");
    let mut assets = vec![asset(&base, &name)];
    let stated = match sha {
        Sha::Right | Sha::Unsigned | Sha::OtherKey | Sha::OtherVersion => Some(format!("{}  {name}\n", hex(bytes))),
        Sha::Wrong => Some(format!("{}  {name}\n", hex(b"other bytes"))),
        Sha::OtherFile => Some(format!("{}  hearth-9.9.9-1-x86_64.pkg.tar.zst\n", hex(bytes))),
        Sha::Garbage => Some("<html>Not Found</html>\n".to_owned()),
        Sha::Missing => None,
    };
    r.files.push((name.clone(), bytes.to_vec()));
    if let Some(text) = stated {
        assets.push(asset(&base, &format!("{name}.sha256")));
        let signature = match sha {
            Sha::Unsigned => None,
            Sha::OtherKey => Some(signer(8).sign(text.as_bytes())),
            Sha::OtherVersion => Some(signer(7).sign(format!("{}  hearth-0.0.1-1-x86_64.pkg.tar.zst\n", hex(bytes)).as_bytes())),
            _ => Some(signer(7).sign(text.as_bytes())),
        };
        r.files.push((format!("{name}.sha256"), text.into_bytes()));
        if let Some(signature) = signature {
            assets.push(asset(&base, &format!("{name}.sha256.sig")));
            r.files.push((format!("{name}.sha256.sig"), signature.to_bytes().to_vec()));
        }
    }
    r.list.insert(
        0,
        json!({"tag_name": format!("linux-v{version}"), "name": format!("Hearth for Linux {version}"), "draft": false, "prerelease": false,
        "html_url": format!("{base}/releases/tag/linux-v{version}"), "body": "Invented notes.", "assets": assets}),
    );
    name
}

impl FakeHost {
    /// Adds a desktop release, newest first as GitHub lists them. Returns the package's name.
    pub fn add_desktop_release(&self, version: &str, bytes: &[u8], sha: Sha) -> String {
        add_desktop(&mut self.inner.lock().unwrap().releases, version, bytes, sha)
    }

    /// Adds a release of the phone app (an APK, its checksum and latest.json): never for the desktop.
    pub fn add_phone_release(&self, version: &str) {
        let apk = format!("hearth-{version}.apk");
        let mut g = self.inner.lock().unwrap();
        let base = g.releases.base.clone();
        let assets = vec![asset(&base, &apk), asset(&base, &format!("{apk}.sha256")), asset(&base, "latest.json")];
        g.releases.list.insert(0, json!({"tag_name": format!("v{version}"), "draft": false, "prerelease": false, "assets": assets}));
    }

    /// Replaces the bytes a file is served with, after its checksum was written.
    pub fn swap_release_file(&self, name: &str, bytes: &[u8]) {
        let mut g = self.inner.lock().unwrap();
        if let Some(f) = g.releases.files.iter_mut().find(|f| f.0 == name) {
            f.1 = bytes.to_vec();
        }
    }

    /// Answers the release list with "rate limited", as GitHub does to a busy address.
    pub fn limit_releases(&self, on: bool) {
        self.inner.lock().unwrap().releases.limited = on;
    }

    /// The names of the release files that were asked for, in order.
    pub fn release_downloads(&self) -> Vec<String> {
        self.inner.lock().unwrap().releases.downloads.clone()
    }
}

/// One page of the list, as GitHub cuts it: 30 unless asked for more, 100 at most.
pub(crate) async fn list(State((st, _)): State<AppState>, Query(asked): Query<HashMap<String, usize>>) -> Response {
    let g = st.lock().unwrap();
    if g.releases.limited {
        return (StatusCode::FORBIDDEN, Json(json!({"message": "API rate limit exceeded"}))).into_response();
    }
    let per = asked.get("per_page").copied().unwrap_or(30).clamp(1, 100);
    let page = asked.get("page").copied().unwrap_or(1).max(1);
    Json(Value::Array(g.releases.list.iter().skip((page - 1) * per).take(per).cloned().collect())).into_response()
}

pub(crate) async fn download(State((st, _)): State<AppState>, Path(name): Path<String>) -> Response {
    let mut g = st.lock().unwrap();
    g.releases.downloads.push(name.clone());
    match g.releases.files.iter().find(|f| f.0 == name) {
        Some(f) => f.1.clone().into_response(),
        None => StatusCode::NOT_FOUND.into_response(),
    }
}
