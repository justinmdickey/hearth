//! Files: everything Hearth made in a profile, pages and files in one list, as on the phone
//! (1.13). What is listed, in which order and words, and what may be done with it. The lists come
//! whole from the server, so search and sort need no call and go on working without a connection.

use std::io::{self, Write};
use std::path::{Path, PathBuf};

use serde_json::Value;
use sha2::{Digest, Sha256};

use crate::inbox::iso_ms;
use crate::json::JsonExt;

/// How long a delete waits for its Undo.
pub const HOLD: std::time::Duration = std::time::Duration::from_secs(5);
/// The largest file that is fetched, and the most text that is shown.
pub const MAX_BYTES: u64 = 40 * 1024 * 1024;
pub const MAX_TEXT: usize = 400_000;

/// A page (HTML that Hearth wrote) or a file.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum Kind {
    Page,
    File,
}

/// One page or file.
#[derive(Clone, Debug, PartialEq)]
pub struct Item {
    pub kind: Kind,
    /// The id of a page, the path of a file: what the server is asked with.
    pub key: String,
    pub name: String,
    /// "pdf", "csv": the end of a file's name, as the server read it.
    pub ext: String,
    pub mime: String,
    pub size: u64,
    /// When it was made (page) or last changed (file), in ms.
    pub at: i64,
    pub pinned: bool,
    /// Where it was made. Both, or it cannot be shown in its chat.
    pub session: Option<String>,
    pub message: Option<String>,
    /// The automation that made it.
    pub automation: Option<String>,
}

/// How a file is shown.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Look {
    Page,
    Picture,
    Text,
    /// Not by this app: another program opens it.
    Other,
}

const TEXTS: [&str; 18] = ["txt", "csv", "tsv", "json", "md", "log", "xml", "yaml", "yml", "ini", "toml", "html", "css", "js", "kt", "py", "sh", "sql"];

impl Item {
    pub fn from_json(kind: Kind, v: &Value) -> Option<Item> {
        let (key, name, at) = match kind {
            Kind::Page => ("id", "title", "created"),
            Kind::File => ("path", "name", "modified"),
        };
        let key = v.str_at(key).filter(|k| !k.is_empty())?.to_owned();
        let said = |k: &str| v.str_at(k).filter(|s| !s.is_empty()).map(str::to_owned);
        Some(Item {
            kind,
            name: said(name).unwrap_or_else(|| key.rsplit('/').next().unwrap_or(&key).to_owned()),
            key,
            ext: v.str_at("type").unwrap_or("").to_lowercase(),
            mime: v.str_at("mime").unwrap_or("").to_owned(),
            size: v.i64_at("size").unwrap_or(0).max(0) as u64,
            at: v.str_at(at).and_then(iso_ms).or_else(|| v.i64_at(at)).unwrap_or(0),
            pinned: v.bool_at("pinned") == Some(true),
            session: said("session"),
            message: said("message"),
            automation: v.val_at("automation").and_then(|a| a.str_at("name").or(a.str_at("id"))).map(str::to_owned),
        })
    }

    pub fn is(&self, other: &Item) -> bool {
        self.kind == other.kind && self.key == other.key
    }

    pub fn look(&self) -> Look {
        match self.kind {
            Kind::Page => Look::Page,
            // SVG can carry scripts and links, and is no picture to the picture reader.
            Kind::File if self.mime.starts_with("image/") && self.ext != "svg" => Look::Picture,
            Kind::File if self.ext != "svg" && (self.mime.starts_with("text/") || self.mime == "application/json" || TEXTS.contains(&self.ext.as_str())) => Look::Text,
            Kind::File => Look::Other,
        }
    }

    /// The letters on its tile.
    pub fn tile(&self) -> String {
        match self.kind {
            Kind::Page => "PAGE".to_owned(),
            Kind::File if self.ext.is_empty() => "FILE".to_owned(),
            Kind::File => self.ext.to_uppercase().chars().take(4).collect(),
        }
    }

    /// The line under the name: "Morning plan · 18 KB · Yesterday".
    pub fn second(&self, now: i64, offset: &impl Fn(i64) -> i64) -> String {
        let size = (self.kind == Kind::File).then(|| size(self.size));
        let day = Some(day(self.at, now, offset)).filter(|d| !d.is_empty());
        self.automation.clone().into_iter().chain(size).chain(day).collect::<Vec<_>>().join(" · ")
    }

    /// The name it is offered under when it is saved outside the app: always a plain file name.
    pub fn save_name(&self) -> String {
        let mut plain: String = self.name.chars().map(|c| if c == '/' || c == '\\' || c.is_control() { ' ' } else { c }).collect();
        plain = plain.trim().trim_start_matches('.').trim().chars().take(120).collect();
        if plain.is_empty() {
            plain = "file".to_owned();
        }
        if self.kind == Kind::Page && !plain.to_lowercase().ends_with(".html") {
            plain.push_str(".html");
        }
        plain
    }

    fn matches(&self, query: &str) -> bool {
        let q = query.trim().to_lowercase();
        // A file's path has its folder in it, which the phone searches too.
        let path = if self.kind == Kind::File { self.key.as_str() } else { "" };
        q.is_empty() || [self.name.as_str(), path, self.automation.as_deref().unwrap_or("")].iter().any(|t| t.to_lowercase().contains(&q))
    }
}

/// "812 B", "18 KB", "2.4 MB".
pub fn size(bytes: u64) -> String {
    match bytes {
        0..=999 => format!("{bytes} B"),
        1000..=999_499 => format!("{} KB", (bytes + 500) / 1000),
        999_500..=9_949_999 => format!("{:.1} MB", bytes as f64 / 1e6),
        9_950_000..=999_499_999 => format!("{} MB", (bytes + 500_000) / 1_000_000),
        _ => format!("{:.1} GB", bytes as f64 / 1e9),
    }
}

/// "Today", "Yesterday", "Dec 13", "Dec 13, 2024".
pub fn day(at: i64, now: i64, offset: &impl Fn(i64) -> i64) -> String {
    if at <= 0 {
        return String::new();
    }
    let local = |ms: i64| (ms + offset(ms) * 1000).div_euclid(86_400_000);
    let (then, today) = (local(at), local(now));
    match today - then {
        i64::MIN..=0 => "Today".to_owned(),
        1 => "Yesterday".to_owned(),
        _ => {
            let ((y, m, d), (this, _, _)) = (crate::chat_list::civil(then), crate::chat_list::civil(today));
            let date = format!("{} {d}", &crate::chat_list::MONTHS[m - 1][..3]);
            if y == this {
                date
            } else {
                format!("{date}, {y}")
            }
        }
    }
}

/// What a name typed for a file may not be; `None` when it is fine. The server's own rules.
pub fn name_problem(kind: Kind, name: &str) -> Option<&'static str> {
    let name = name.trim();
    if name.is_empty() {
        return Some("Type a name");
    }
    if kind == Kind::File && (name.contains('/') || name.contains('\\') || name.starts_with('.') || name.chars().any(char::is_control)) {
        return Some("A name has no slash and doesn’t start with a dot");
    }
    (name.len() > 255).then_some("That name is too long")
}

/// The policy the server sends with a page, for a copy that leaves the app: it can run and draw
/// what is in it, and load or send nothing.
const POLICY: &str = "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data: blob:; form-action 'none'; base-uri 'none'\">";

/// The page's HTML with the policy in it, before anything else that counts.
pub fn sealed(html: &str) -> String {
    let start = html.len() - html.trim_start_matches(|c: char| c.is_whitespace() || c == '\u{feff}').len();
    let typed = html[start..].get(..9).is_some_and(|d| d.eq_ignore_ascii_case("<!doctype"));
    let at = if typed { html[start..].find('>').map_or(html.len(), |i| start + i + 1) } else { 0 };
    // Cut off in the middle of its first tag: there is nothing to show.
    format!("{}{}{POLICY}{}", if typed { "" } else { "<!DOCTYPE html>" }, &html[..at], &html[at..])
}

/// The text of a file as it is shown, and whether that is only its start.
pub fn shown_text(bytes: &[u8]) -> (String, bool) {
    let part = &bytes[..bytes.len().min(MAX_TEXT)];
    let mut text = String::from_utf8_lossy(part).replace('\0', "\u{fffd}");
    if bytes.len() > MAX_TEXT {
        // A sign cut in two at the end is no broken sign.
        text.truncate(text.trim_end_matches('\u{fffd}').len());
    }
    (text, bytes.len() > MAX_TEXT)
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Sort {
    #[default]
    Newest,
    Name,
    Size,
}

impl Sort {
    pub const ALL: [Sort; 3] = [Sort::Newest, Sort::Name, Sort::Size];

    pub fn label(self) -> &'static str {
        match self {
            Sort::Newest => "Newest",
            Sort::Name => "Name",
            Sort::Size => "Size",
        }
    }

    pub fn from_label(s: &str) -> Sort {
        Sort::ALL.into_iter().find(|x| x.label() == s).unwrap_or_default()
    }
}

/// All, or one kind only.
pub type Only = Option<Kind>;

/// What is known about the files of the profile on screen.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Files {
    pub profile: String,
    items: Vec<Item>,
    /// A first good answer is in.
    pub loaded: bool,
    /// The last look did not reach the server: what is listed is from before.
    pub offline: bool,
    pub query: String,
    pub sort: Sort,
    pub only: Only,
    /// Deleted here and not yet on the server: Undo is there.
    pub held: Option<Item>,
    /// One short line about something that did not work.
    pub note: Option<String>,
    /// Deletes that are on their way: not listed, whatever an older answer says.
    leaving: Vec<Item>,
}

impl Files {
    pub fn of(profile: &str, sort: Sort) -> Files {
        Files { profile: profile.to_owned(), sort, ..Files::default() }
    }

    /// The rows: pinned first, then as sorted. Pages have no size and come last by it.
    pub fn rows(&self) -> Vec<Item> {
        let gone = |i: &Item| self.held.iter().chain(&self.leaving).any(|h| h.is(i));
        let mut rows: Vec<Item> = self.items.iter().filter(|i| self.only.is_none_or(|k| k == i.kind) && i.matches(&self.query) && !gone(i)).cloned().collect();
        rows.sort_by(|a, b| {
            b.pinned.cmp(&a.pinned).then_with(|| match self.sort {
                Sort::Newest => b.at.cmp(&a.at),
                Sort::Name => a.name.to_lowercase().cmp(&b.name.to_lowercase()),
                Sort::Size => b.size.cmp(&a.size),
            })
        });
        rows
    }

    /// The line in the middle of a page without rows; `None` while the first look is on its way.
    pub fn quiet(&self) -> Option<&'static str> {
        match () {
            _ if !self.loaded && !self.offline => None,
            _ if !self.loaded => Some("Can’t reach the server"),
            _ if !self.query.trim().is_empty() => Some("No matches"),
            _ => Some("Nothing yet"),
        }
    }

    /// The item as it is listed now.
    pub fn find(&self, item: &Item) -> Option<&Item> {
        self.items.iter().find(|i| i.is(item))
    }

    pub fn read(&mut self, items: Vec<Item>) {
        self.leaving.retain(|l| items.iter().any(|i| i.is(l)));
        (self.items, self.loaded, self.offline) = (items, true, false);
    }

    /// Takes the item off the list. What an earlier delete still held is returned: it goes now.
    pub fn delete(&mut self, item: &Item) -> Option<Item> {
        let before = self.take();
        self.held = self.find(item).cloned();
        self.note = None;
        before
    }

    /// Undo: the row is back.
    pub fn undo(&mut self) -> bool {
        self.held.take().is_some()
    }

    /// The wait is over: what is to be deleted on the server now. It stays off the list.
    pub fn take(&mut self) -> Option<Item> {
        let item = self.held.take()?;
        self.leaving.push(item.clone());
        Some(item)
    }

    /// The server has answered for a delete. Refused: the row is back.
    pub fn deleted(&mut self, item: &Item, problem: Option<String>) {
        match problem {
            Some(p) => {
                self.leaving.retain(|l| !l.is(item));
                self.note = Some(p);
            }
            None => self.items.retain(|i| !i.is(item)),
        }
    }

    /// The server's answer to a new name or pin takes the place of what is listed.
    pub fn changed(&mut self, was: &Item, now: Item) {
        if let Some(i) = self.items.iter_mut().find(|i| i.is(was)) {
            *i = now;
        }
    }
}

/// What is written when it leaves the app: a file as it is, a page with its policy.
pub fn leaving(item: &Item, bytes: &[u8]) -> Vec<u8> {
    match item.kind {
        Kind::File => bytes.to_vec(),
        Kind::Page => sealed(&String::from_utf8_lossy(bytes)).into_bytes(),
    }
}

/// Puts a copy for another program under `dir`, under its own name, readable by this person only.
pub fn put_outside(dir: &Path, item: &Item, bytes: &[u8]) -> io::Result<PathBuf> {
    // One folder for each item and each change of it: names repeat, and a copy that another
    // program still shows is not written over by a newer one.
    let mark = Sha256::digest(format!("{:?}\n{}\n{}", item.kind, item.key, item.at));
    let folder: String = mark.iter().take(12).map(|b| format!("{b:02x}")).collect();
    let folder = dir.join(folder);
    let mut make = std::fs::DirBuilder::new();
    make.recursive(true);
    let mut open = std::fs::OpenOptions::new();
    open.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt};
        make.mode(0o700);
        open.mode(0o600);
    }
    make.create(&folder)?;
    let path = folder.join(item.save_name());
    match std::fs::remove_file(&path) {
        Err(e) if e.kind() != io::ErrorKind::NotFound => return Err(e),
        _ => {}
    }
    open.open(&path)?.write_all(bytes)?;
    Ok(path)
}

/// Why the server refused, in the phone's words.
pub fn problem(e: &crate::api::ApiError) -> String {
    use crate::api::ApiError::*;
    match e {
        Server { status: 404, .. } => "Not found".to_owned(),
        Server { status: 409, .. } => "That name is taken".to_owned(),
        Server { status: 410, .. } => "Deleted".to_owned(),
        Server { status: 413, .. } => "That’s too big".to_owned(),
        Server { status: 415, .. } => "Can’t show that".to_owned(),
        other => other.plain(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use pretty_assertions::assert_eq;
    use serde_json::json;

    const UTC: fn(i64) -> i64 = |_| 0;
    const DAY: i64 = 86_400_000;

    fn file(path: &str, at: i64, size: u64) -> Item {
        let name = path.rsplit('/').next().unwrap();
        Item { kind: Kind::File, key: path.into(), name: name.into(), ext: name.rsplit('.').next().unwrap().into(), mime: String::new(), size, at, pinned: false, session: None, message: None, automation: None }
    }
    fn page(id: &str, title: &str, at: i64) -> Item {
        Item { kind: Kind::Page, name: title.into(), ext: String::new(), ..file(id, at, 0) }
    }
    fn names(f: &Files) -> Vec<String> {
        f.rows().into_iter().map(|i| i.name).collect()
    }
    fn some() -> Files {
        let mut f = Files::of("personal", Sort::Newest);
        let pinned = Item { pinned: true, automation: Some("Morning plan".into()), ..file("notes/old.md", DAY, 10) };
        f.read(vec![file("sheets/Beds.csv", 5 * DAY, 2000), page("a1", "Seed table", 6 * DAY), file("b.pdf", 4 * DAY, 90_000), pinned]);
        f
    }

    #[test]
    fn both_kinds_read_and_a_broken_one_is_left_out() {
        let v = json!({"path": "maps/Bed.PNG", "name": "Bed.PNG", "type": "PNG", "mime": "image/png", "size": 1200, "modified": "1970-01-02T00:00:00.000Z", "pinned": true, "session": "s", "message": "m", "automation": {"id": "x", "name": "Plan"}});
        let f = Item::from_json(Kind::File, &v).unwrap();
        assert_eq!((f.at, f.look(), f.tile().as_str(), f.pinned, f.automation.as_deref()), (DAY, Look::Picture, "PNG", true, Some("Plan")));
        let p = Item::from_json(Kind::Page, &json!({"id": "a1", "title": "Seeds", "created": "1970-01-02T00:00:00Z", "automation": null})).unwrap();
        assert_eq!((p.at, p.look(), p.session), (DAY, Look::Page, None));
        assert_eq!(Item::from_json(Kind::File, &json!({"name": "no path"})), None);
        assert_eq!(Item::from_json(Kind::File, &json!({"path": "a/b.txt"})).unwrap().name, "b.txt");
    }

    #[test]
    fn a_drawing_with_scripts_is_not_a_picture() {
        let svg = Item { mime: "image/svg+xml".into(), ..file("a.svg", 1, 1) };
        assert_eq!((svg.look(), file("a.rs", 1, 1).look(), file("a.md", 1, 1).look()), (Look::Other, Look::Other, Look::Text));
    }

    #[test]
    fn pinned_first_then_as_sorted() {
        let mut f = some();
        assert_eq!(names(&f), ["old.md", "Seed table", "Beds.csv", "b.pdf"]);
        f.sort = Sort::Name;
        assert_eq!(names(&f), ["old.md", "b.pdf", "Beds.csv", "Seed table"]);
        f.sort = Sort::Size;
        assert_eq!(names(&f), ["old.md", "b.pdf", "Beds.csv", "Seed table"]);
        f.only = Some(Kind::Page);
        assert_eq!(names(&f), ["Seed table"]);
    }

    #[test]
    fn search_finds_names_folders_and_automations() {
        let mut f = some();
        for (q, found) in [("SEED", vec!["Seed table"]), (" sheets ", vec!["Beds.csv"]), ("morning", vec!["old.md"]), ("a1", vec![])] {
            f.query = q.into();
            assert_eq!(names(&f), found, "{q}");
        }
        assert_eq!(f.quiet(), Some("No matches"));
    }

    #[test]
    fn an_empty_page_says_why() {
        let mut f = Files::default();
        assert_eq!(f.quiet(), None);
        f.offline = true;
        assert_eq!(f.quiet(), Some("Can’t reach the server"));
        f.read(vec![]);
        assert_eq!(f.quiet(), Some("Nothing yet"));
    }

    #[test]
    fn a_delete_waits_can_be_undone_and_does_not_flicker_back() {
        let mut f = some();
        let beds = file("sheets/Beds.csv", 5 * DAY, 2000);
        assert_eq!(f.delete(&beds), None);
        assert!(!names(&f).contains(&"Beds.csv".to_owned()));
        assert!(f.undo());
        assert!(names(&f).contains(&"Beds.csv".to_owned()));
        // A second delete sends the first one off.
        f.delete(&beds);
        assert!(f.delete(&file("b.pdf", 0, 0)).unwrap().is(&beds));
        // A list read before the server deleted it still has it.
        f.read(vec![beds.clone(), file("b.pdf", 0, 0)]);
        assert_eq!(names(&f), Vec::<String>::new());
        f.deleted(&beds, Some("Not connected".into()));
        assert_eq!((names(&f), f.note.as_deref()), (vec!["Beds.csv".to_owned()], Some("Not connected")));
    }

    #[test]
    fn a_page_and_a_file_with_one_key_are_two_things() {
        let mut f = Files::default();
        f.read(vec![page("same", "Page", 1), file("same", 2, 1)]);
        f.delete(&page("same", "", 0));
        assert_eq!(names(&f), ["same"]);
    }

    #[test]
    fn sizes_and_days_in_words() {
        let sizes: Vec<String> = [0, 999, 1000, 18_400, 999_499, 999_500, 2_440_000, 9_960_000, 25_000_000, 1_200_000_000].into_iter().map(size).collect();
        assert_eq!(sizes, ["0 B", "999 B", "1 KB", "18 KB", "999 KB", "1.0 MB", "2.4 MB", "10 MB", "25 MB", "1.2 GB"]);
        let now = iso_ms("2026-12-23T10:00:00Z").unwrap();
        let said: Vec<String> = ["2026-12-23T01:00:00Z", "2026-12-22T23:00:00Z", "2026-12-13T09:00:00Z", "2024-12-13T09:00:00Z"].iter().map(|t| day(iso_ms(t).unwrap(), now, &UTC)).collect();
        assert_eq!(said, ["Today", "Yesterday", "Dec 13", "Dec 13, 2024"]);
        assert_eq!(day(0, now, &UTC), "");
    }

    #[test]
    fn the_line_under_a_name() {
        let f = Item { automation: Some("Morning plan".into()), ..file("a.csv", DAY, 2000) };
        assert_eq!(f.second(DAY, &UTC), "Morning plan · 2 KB · Today");
        assert_eq!(page("a", "A", 0).second(DAY, &UTC), "");
    }

    #[test]
    fn a_name_saved_outside_is_only_a_name() {
        let named = |n: &str| Item { name: n.into(), ..file("x", 0, 0) }.save_name();
        assert_eq!((named("../../.bashrc").as_str(), named(".profile").as_str(), named("..").as_str(), named("a\nb.txt").as_str()), (".. .bashrc", "profile", "file", "a b.txt"));
        assert_eq!(page("a", "Seeds / beds", 0).save_name(), "Seeds   beds.html");
    }

    #[test]
    fn a_page_that_leaves_the_app_keeps_its_policy_before_everything() {
        for html in ["<!doctype html><script>1</script>", "\u{feff}\n <!DOCTYPE html>\n<html><head><script>1</script>", "<script>1</script>", "<!-- <!doctype html> --><script>1</script>", ""] {
            let out = sealed(html);
            let policy = out.find("<meta http-equiv").unwrap();
            assert!(policy < out.find("<script").unwrap_or(usize::MAX), "{html}");
            assert!(out[..policy].trim_start_matches('\u{feff}').trim().eq_ignore_ascii_case("<!doctype html>"), "{html}: {out}");
        }
    }

    #[test]
    fn a_copy_for_another_program_is_for_this_person_only() {
        let dir = tempfile::tempdir().unwrap();
        let odd = Item { name: "../../beds.csv".into(), ..file("x/beds.csv", 5, 4) };
        let path = put_outside(dir.path(), &odd, b"one").unwrap();
        assert!(path.starts_with(dir.path()) && path.file_name().unwrap() == ".. beds.csv", "{path:?}");
        // The same one again is written anew, another change of it goes elsewhere.
        assert_eq!(put_outside(dir.path(), &odd, b"two").unwrap(), path);
        assert_eq!(std::fs::read(&path).unwrap(), b"two");
        assert_ne!(put_outside(dir.path(), &Item { at: 6, ..odd }, b"").unwrap(), path);
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = |p: &Path| std::fs::metadata(p).unwrap().permissions().mode() & 0o777;
            assert_eq!((mode(&path), mode(path.parent().unwrap())), (0o600, 0o700));
        }
        // A link in the way is replaced, not followed.
        #[cfg(unix)]
        {
            let other = dir.path().join("other");
            std::fs::write(&other, b"mine").unwrap();
            std::fs::remove_file(&path).unwrap();
            std::os::unix::fs::symlink(&other, &path).unwrap();
            put_outside(dir.path(), &Item { name: "../../beds.csv".into(), ..file("x/beds.csv", 5, 4) }, b"new").unwrap();
            assert_eq!(std::fs::read(&other).unwrap(), b"mine");
        }
    }

    #[test]
    fn long_text_is_cut_between_signs() {
        assert_eq!(shown_text("grün".as_bytes()), ("grün".to_owned(), false));
        let long = "ü".repeat(MAX_TEXT);
        let odd = format!("a{long}");
        let (text, cut) = shown_text(odd.as_bytes());
        assert!(cut && !text.contains('\u{fffd}') && text.len() == MAX_TEXT - 1);
    }

    #[test]
    fn names_the_server_would_refuse() {
        assert_eq!(name_problem(Kind::File, "beds.csv"), None);
        assert_eq!(name_problem(Kind::Page, "Beds / seeds"), None);
        for bad in ["", "  ", "a/b", ".hidden", "a\\b"] {
            assert!(name_problem(Kind::File, bad).is_some(), "{bad}");
        }
        assert!(name_problem(Kind::Page, &"a".repeat(256)).is_some());
    }
}
