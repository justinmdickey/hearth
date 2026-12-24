//! The pretend server's pages and files (`/api/artifacts`, `/api/files`), as in hearth-server's
//! `hearth-library.ts`: lists in parts, a new name, a pin, a delete that leaves a mark, small pictures.

use std::collections::HashMap;

use axum::body::Bytes;
use axum::extract::{Path, Query, State};
use axum::http::{header, HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde_json::{json, Value};

use super::inbox::{iso, no};
use super::{refuse, AppState, FakeHost, Inner};

/// The real server gives up to 200 in one part; this one gives few, so that parts are always read.
const PART: usize = 4;

pub(crate) struct Doc {
    page: bool,
    /// The id of a page, the path of a file.
    key: String,
    name: String,
    profile: &'static str,
    at: i64,
    pinned: bool,
    chat: Option<&'static str>,
    automation: Option<&'static str>,
    body: Vec<u8>,
}

#[derive(Default)]
pub(crate) struct Library {
    docs: Vec<Doc>,
    gone: Vec<String>,
    /// The next change is refused, as if the server had a problem.
    fail: u32,
}

fn mime(name: &str) -> &'static str {
    match name.rsplit('.').next().unwrap_or("") {
        "png" => "image/png",
        "pdf" => "application/pdf",
        "csv" => "text/csv",
        "md" => "text/markdown",
        _ => "application/octet-stream",
    }
}

impl Doc {
    fn wire(&self) -> Value {
        let automation = self.automation.map(|name| json!({"id": "auto-1", "name": name}));
        let session = self.chat.map(|c| format!("s-{c}"));
        let message = self.chat.map(|_| "m-1");
        if self.page {
            json!({"id": self.key, "title": self.name, "created": iso(self.at), "pinned": self.pinned, "session": session, "message": message, "automation": automation})
        } else {
            let ext = self.name.rsplit_once('.').map(|(_, e)| e.to_lowercase()).unwrap_or_default();
            json!({"path": self.key, "name": self.name, "type": ext, "mime": mime(&self.name), "size": self.body.len(), "modified": iso(self.at), "pinned": self.pinned, "session": session, "message": message, "automation": automation})
        }
    }
}

/// A plain picture: a sky, a hill and a sun, unpacked.
fn picture(w: usize, h: usize) -> Vec<u8> {
    let crc = |data: &[u8]| !data.iter().fold(!0u32, |c, b| (0..8).fold(c ^ u32::from(*b), |c, _| if c & 1 == 1 { 0xedb8_8320 ^ (c >> 1) } else { c >> 1 }));
    let mut raw = Vec::with_capacity(h * (1 + w * 3));
    for y in 0..h {
        raw.push(0);
        for x in 0..w {
            let hill = h * 2 / 3 + (x * 2).abs_diff(w) * h / (6 * w);
            let sun = (x as i64 - w as i64 * 3 / 4).pow(2) + (y as i64 - h as i64 / 4).pow(2) < (h as i64 / 9).pow(2);
            raw.extend(if y > hill {
                [70, 110, 74]
            } else if sun {
                [233, 185, 73]
            } else {
                [96, 140, 170]
            });
        }
    }
    let (mut a, mut b) = (1u32, 0u32);
    raw.iter().for_each(|x| {
        a = (a + u32::from(*x)) % 65521;
        b = (b + a) % 65521;
    });
    let mut packed = vec![0x78, 1];
    let parts = raw.chunks(65535).count();
    for (i, part) in raw.chunks(65535).enumerate() {
        packed.push(u8::from(i + 1 == parts));
        packed.extend((part.len() as u16).to_le_bytes());
        packed.extend((!(part.len() as u16)).to_le_bytes());
        packed.extend(part);
    }
    packed.extend((b << 16 | a).to_be_bytes());
    let mut head = Vec::new();
    head.extend((w as u32).to_be_bytes());
    head.extend((h as u32).to_be_bytes());
    head.extend([8, 2, 0, 0, 0]);
    let mut png = vec![0x89, b'P', b'N', b'G', 13, 10, 26, 10];
    for (name, data) in [(b"IHDR", head), (b"IDAT", packed), (b"IEND", Vec::new())] {
        png.extend((data.len() as u32).to_be_bytes());
        let part: Vec<u8> = name.iter().copied().chain(data).collect();
        png.extend(&part);
        png.extend(crc(&part).to_be_bytes());
    }
    png
}

impl Inner {
    pub(crate) fn fill_library(&mut self) {
        const HOUR: i64 = 3_600_000;
        let now = self.clock;
        let csv = "bed,plant,rows,sown\n1,carrots,4,Mar 12\n2,beans,3,Apr 30\n3,squash,2,May 14\n4,kale,3,Apr 2\n".to_owned();
        let notes = "# Beds this year\n\n- Bed 1 gets the most sun.\n- Water beds 2 and 3 in the evening.\n- Kale goes in twice: once in April, once in August.\n\n```\nwidth = 120\nrows  = 4\n```\n".to_owned();
        let page = "<!doctype html><title>Seed table</title><h1>Seed table</h1><script>document.title = 'Seeds'</script>".to_owned();
        let doc = |page: bool, key: &str, name: &str, hours: i64, body: Vec<u8>| Doc { page, key: key.to_owned(), name: name.to_owned(), profile: "personal", at: now - hours * HOUR, pinned: false, chat: None, automation: None, body };
        self.library.docs = vec![
            Doc { chat: Some("chat-beds"), ..doc(true, "art-seeds", "Seed table", 1, page.clone().into_bytes()) },
            Doc { chat: Some("chat-beds"), ..doc(false, "garden/beds.csv", "beds.csv", 2, csv.into_bytes()) },
            doc(false, "garden/bed plan.png", "bed plan.png", 26, picture(720, 480)),
            Doc { pinned: true, ..doc(false, "garden/beds this year.md", "beds this year.md", 50, notes.into_bytes()) },
            Doc { automation: Some("Week plan"), ..doc(true, "art-week", "The week in the garden, with the weather for each day", 75, page.into_bytes()) },
            doc(false, "print/labels.pdf", "labels.pdf", 24 * 12, vec![b'%'; 2_440_000]),
            doc(false, "models/plant label.3mf", "plant label.3mf", 24 * 30, vec![7; 18_400]),
            doc(false, "log.txt", "log.txt", 24 * 40, "2026-01-02 watered\n".repeat(30_000).into_bytes()),
            Doc { profile: "work", ..doc(false, "minutes.md", "minutes.md", 3, b"# Minutes\n".to_vec()) },
        ];
    }

    pub(crate) fn refuse_file_changes(&mut self, n: u32) {
        self.library.fail = n;
    }

    fn library_news(&self, page: bool, key: &str, change: &str) {
        let (kind, name) = if page { ("artifact", "id") } else { ("file", "path") };
        self.push_all(json!({"v": 1, "type": "library.changed", "kind": kind, name: key, "change": change}));
    }
}

impl FakeHost {
    /// The next `n` changes to a page or a file are refused.
    pub fn fail_next_file_changes(&self, n: u32) {
        self.inner.lock().unwrap().refuse_file_changes(n);
    }

    /// The names in a profile's lists, as the server has them.
    pub fn library_names(&self, profile: &str) -> Vec<String> {
        self.inner.lock().unwrap().library.docs.iter().filter(|d| d.profile == profile).map(|d| d.name.clone()).collect()
    }

    /// Something else made a file.
    pub fn add_file(&self, path: &str, body: &[u8]) {
        let mut g = self.inner.lock().unwrap();
        let at = g.tick();
        g.library.docs.push(Doc { page: false, key: path.to_owned(), name: path.rsplit('/').next().unwrap_or(path).to_owned(), profile: "personal", at, pinned: false, chat: None, automation: None, body: body.to_vec() });
        g.library_news(false, path, "created");
    }
}

fn list(st: &AppState, headers: &HeaderMap, q: &HashMap<String, String>, page: bool) -> Response {
    if let Some(r) = refuse(&st.0, headers) {
        return r;
    }
    let g = st.0.lock().unwrap();
    let profile = q.get("profile").map(String::as_str).unwrap_or("personal");
    let from: usize = q.get("cursor").and_then(|c| c.parse().ok()).unwrap_or(0);
    let mut docs: Vec<&Doc> = g.library.docs.iter().filter(|d| d.page == page && d.profile == profile).collect();
    docs.sort_by_key(|d| (!d.pinned, -d.at));
    let next = (from + PART < docs.len()).then(|| (from + PART).to_string());
    Json(json!({"items": docs.iter().skip(from).take(PART).map(|d| d.wire()).collect::<Vec<_>>(), "next": next})).into_response()
}

pub(crate) async fn pages(State(st): State<AppState>, headers: HeaderMap, Query(q): Query<HashMap<String, String>>) -> Response {
    list(&st, &headers, &q, true)
}

pub(crate) async fn files(State(st): State<AppState>, headers: HeaderMap, Query(q): Query<HashMap<String, String>>) -> Response {
    list(&st, &headers, &q, false)
}

/// Where a page or file is in the list, or the server's no.
fn find(g: &Inner, page: bool, key: &str) -> Result<usize, Response> {
    g.library.docs.iter().position(|d| d.page == page && d.key == key).ok_or_else(|| {
        if g.library.gone.iter().any(|k| k == key) {
            no(StatusCode::GONE, "gone", "This file was deleted.")
        } else {
            no(StatusCode::NOT_FOUND, "not_found", "no such file")
        }
    })
}

fn read(st: &AppState, headers: &HeaderMap, q: &HashMap<String, String>, page: bool, key: &str) -> Response {
    if let Some(r) = refuse(&st.0, headers) {
        return r;
    }
    let g = st.0.lock().unwrap();
    let doc = match find(&g, page, key) {
        Ok(i) => &g.library.docs[i],
        Err(r) => return r,
    };
    let kind = if page { "text/html; charset=utf-8" } else { mime(&doc.name) };
    if q.contains_key("thumb") && !kind.starts_with("image/") {
        return no(StatusCode::UNSUPPORTED_MEDIA_TYPE, "unsupported", "thumbnails are only made for pictures");
    }
    let body = if q.contains_key("thumb") { picture(80, 60) } else { doc.body.clone() };
    ([(header::CONTENT_TYPE, kind)], body).into_response()
}

fn change(st: &AppState, headers: &HeaderMap, page: bool, key: &str, body: Option<&[u8]>) -> Response {
    if let Some(r) = refuse(&st.0, headers) {
        return r;
    }
    let mut g = st.0.lock().unwrap();
    let i = match find(&g, page, key) {
        Ok(i) => i,
        Err(r) => return r,
    };
    if g.library.fail > 0 {
        g.library.fail -= 1;
        return no(StatusCode::INTERNAL_SERVER_ERROR, "internal", "The disk is full");
    }
    let Some(body) = body else {
        g.library.docs.remove(i);
        g.library.gone.push(key.to_owned());
        g.library_news(page, key, "deleted");
        return Json(json!({"ok": true})).into_response();
    };
    let body: Value = serde_json::from_slice(body).unwrap_or_default();
    if let Some(name) = body[if page { "title" } else { "name" }].as_str() {
        if page {
            g.library.docs[i].name = name.to_owned();
        } else {
            if name.is_empty() || name.contains('/') || name.starts_with('.') {
                return no(StatusCode::BAD_REQUEST, "bad_request", "name must be a plain file name (no slashes, not starting with a dot)");
            }
            let path = key.rsplit_once('/').map(|(dir, _)| format!("{dir}/{name}")).unwrap_or_else(|| name.to_owned());
            if g.library.docs.iter().enumerate().any(|(at, d)| at != i && !d.page && d.key == path) {
                return no(StatusCode::CONFLICT, "conflict", "a file with that name already exists");
            }
            (g.library.docs[i].name, g.library.docs[i].key) = (name.to_owned(), path);
        }
    }
    if let Some(pinned) = body["pinned"].as_bool() {
        g.library.docs[i].pinned = pinned;
    }
    let (now, key) = (g.library.docs[i].wire(), g.library.docs[i].key.clone());
    g.library_news(page, &key, "updated");
    Json(now).into_response()
}

type Q = Query<HashMap<String, String>>;

pub(crate) async fn page(State(st): State<AppState>, headers: HeaderMap, Path(id): Path<String>, Query(q): Q) -> Response {
    read(&st, &headers, &q, true, &id)
}
pub(crate) async fn file(State(st): State<AppState>, headers: HeaderMap, Path(path): Path<String>, Query(q): Q) -> Response {
    // The files that only stand in replies are not in the list.
    let listed = st.0.lock().is_ok_and(|g| find(&g, false, &path).is_ok() || g.library.gone.contains(&path));
    if !listed {
        return super::rich::file(State(st), headers, Path(path)).await;
    }
    read(&st, &headers, &q, false, &path)
}
pub(crate) async fn change_page(State(st): State<AppState>, headers: HeaderMap, Path(id): Path<String>, body: Bytes) -> Response {
    change(&st, &headers, true, &id, Some(&body))
}
pub(crate) async fn change_file(State(st): State<AppState>, headers: HeaderMap, Path(path): Path<String>, body: Bytes) -> Response {
    change(&st, &headers, false, &path, Some(&body))
}
pub(crate) async fn delete_page(State(st): State<AppState>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    change(&st, &headers, true, &id, None)
}
pub(crate) async fn delete_file(State(st): State<AppState>, headers: HeaderMap, Path(path): Path<String>) -> Response {
    change(&st, &headers, false, &path, None)
}
