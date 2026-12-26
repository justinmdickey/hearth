//! Holds the pretend server to the names the real one uses.
//!
//! `contract.txt` lists every address, frame and field of the real server that the app has to do
//! with. Each request, answer and frame that passes here is held against it. A name that is not in
//! the list ends the program at once, with the name: a pretend server that makes up a field lets
//! the app rely on something the real one never sends.

use std::collections::HashMap;
use std::sync::OnceLock;

use axum::body::{to_bytes, Body};
use axum::extract::Request;
use axum::http::{Method, StatusCode};
use axum::middleware::Next;
use axum::response::Response;
use serde_json::Value;

const TEXT: &str = include_str!("contract.txt");

/// What may be in one field.
#[derive(Clone, Debug)]
enum Kind {
    /// Text, a number, yes or no, nothing, or a list of these.
    Plain,
    /// One of these words, or nothing.
    Words(Vec<String>),
    Shape(Shape),
    /// Its keys are data.
    Any,
}

type Shape = HashMap<String, Kind>;

#[derive(Clone, Debug)]
enum Body_ {
    Json(Shape),
    /// JSON whose keys are data.
    Any,
    Raw,
    Empty,
}

struct Call {
    method: String,
    path: Vec<String>,
    query: Vec<String>,
    /// `None`: it takes no body.
    takes: Option<Body_>,
    gives: Body_,
}

pub struct Contract {
    calls: Vec<Call>,
    frames: HashMap<String, Shape>,
    commands: HashMap<String, Shape>,
    results: HashMap<String, Shape>,
    events: HashMap<String, Shape>,
    error: Shape,
}

/// Reads one list of fields, up to the closing brace or the end.
fn fields(text: &str, at: &mut usize, shapes: &HashMap<String, Shape>) -> Shape {
    let mut out = Shape::new();
    loop {
        let rest = &text[*at..];
        let lead = rest.len() - rest.trim_start().len();
        *at += lead;
        let rest = &text[*at..];
        if rest.is_empty() {
            return out;
        }
        if rest.starts_with('}') {
            *at += 1;
            return out;
        }
        let end = rest.find([' ', '{', '}']).unwrap_or(rest.len());
        let word = &rest[..end];
        *at += end;
        let shape = |name: &str| shapes.get(name).unwrap_or_else(|| panic!("contract.txt: no shape @{name}")).clone();
        if text[*at..].starts_with('{') {
            *at += 1;
            let inner = fields(text, at, shapes);
            out.insert(word.to_owned(), Kind::Shape(inner));
        } else if let Some(name) = word.strip_prefix("+@") {
            out.extend(shape(name));
        } else if let Some((name, of)) = word.split_once(":@") {
            out.insert(name.to_owned(), Kind::Shape(shape(of)));
        } else if let Some((name, words)) = word.split_once('=') {
            out.insert(name.to_owned(), Kind::Words(words.split('|').map(str::to_owned).collect()));
        } else if let Some(name) = word.strip_suffix('*') {
            out.insert(name.to_owned(), Kind::Any);
        } else {
            out.insert(word.to_owned(), Kind::Plain);
        }
    }
}

fn body(text: &str, shapes: &HashMap<String, Shape>) -> Body_ {
    match text.trim() {
        "*" => Body_::Any,
        "raw" => Body_::Raw,
        "empty" => Body_::Empty,
        list => Body_::Json(fields(list, &mut 0, shapes)),
    }
}

impl Contract {
    fn read(text: &str) -> Contract {
        let mut shapes: HashMap<String, Shape> = HashMap::new();
        let mut calls = Vec::new();
        let [mut frames, mut commands, mut results, mut events] = [(); 4].map(|()| HashMap::new());
        let lines = || text.lines().map(str::trim).filter(|l| !l.is_empty() && !l.starts_with('#'));
        // A shape may use one that is written further down.
        let mut waiting: Vec<(&str, &str)> = lines().filter_map(|l| l.strip_prefix('@')?.split_once('=')).map(|(n, f)| (n.trim(), f)).collect();
        while !waiting.is_empty() {
            let before = waiting.len();
            waiting.retain(|(name, list)| {
                let known = list.split([' ', '{', '}']).filter_map(|w| w.split_once('@')).all(|(_, of)| shapes.contains_key(of));
                if known {
                    let shape = fields(list, &mut 0, &shapes);
                    shapes.insert((*name).to_owned(), shape);
                }
                !known
            });
            assert!(waiting.len() < before, "contract.txt: shapes that need each other or one that is not there: {:?}", waiting.iter().map(|w| w.0).collect::<Vec<_>>());
        }
        for line in lines().filter(|l| !l.starts_with('@')) {
            let (kind, rest) = line.split_once(' ').expect("contract.txt: a line with one word");
            let to = match kind {
                "WS" => Some(&mut frames),
                "CMD" => Some(&mut commands),
                "RES" => Some(&mut results),
                "EV" => Some(&mut events),
                _ => None,
            };
            if let Some(to) = to {
                let (name, list) = rest.split_once(':').expect("contract.txt: a frame without a colon");
                to.insert(name.trim().to_owned(), fields(list, &mut 0, &shapes));
                continue;
            }
            let (ask, gives) = rest.split_once("->").unwrap_or_else(|| panic!("contract.txt: no answer: {line}"));
            let (ask, takes) = ask.split_once('<').map_or((ask, None), |(a, b)| (a, Some(body(b, &shapes))));
            let (path, query) = ask.split_once('?').unwrap_or((ask, ""));
            calls.push(Call { method: kind.to_owned(), path: path.trim().trim_start_matches('/').split('/').map(str::to_owned).collect(), query: query.split_whitespace().map(str::to_owned).collect(), takes, gives: body(gives, &shapes) });
        }
        let error = shapes.remove("error").expect("contract.txt: no @error");
        Contract { calls, frames, commands, results, events, error }
    }

    /// The list that is built in.
    pub fn get() -> &'static Contract {
        static ONE: OnceLock<Contract> = OnceLock::new();
        ONE.get_or_init(|| Contract::read(TEXT))
    }

    /// The first call in the list that fits: a word before a name in braces, as on the server.
    fn call(&self, method: &str, path: &str) -> Option<&Call> {
        let parts: Vec<&str> = path.trim_start_matches('/').split('/').collect();
        let fits = |c: &&Call| {
            let tail = c.path.last().is_some_and(|p| p.starts_with("{*"));
            (if tail { parts.len() >= c.path.len() } else { parts.len() == c.path.len() }) && c.path.iter().zip(&parts).all(|(want, is)| want.starts_with('{') || want == is)
        };
        self.calls.iter().filter(|c| c.method == method).find(fits)
    }

    /// What is wrong with a frame the server sends.
    pub fn frame(&self, frame: &Value) -> Result<(), String> {
        let kind = frame["type"].as_str().unwrap_or("");
        let shape = self.frames.get(kind).ok_or_else(|| format!("the server sends no frame “{kind}”"))?;
        held(frame, shape, &format!("frame {kind}"), &["v", "seq", "type"])?;
        let event = &frame["event"];
        let what = event["type"].as_str().unwrap_or("");
        self.events.get(what).map_or(Ok(()), |shape| held(event, shape, &format!("event {what}"), &["type"]))
    }

    /// What is wrong with the answer to a frame of this kind (or, for a command, of that kind).
    pub fn answered(&self, kind: &str, data: &Value) -> Result<(), String> {
        let shape = self.results.get(kind).or_else(|| self.results.get("pi.command")).expect("contract.txt: RES pi.command");
        held(data, shape, &format!("answer to {kind}"), &[])
    }

    /// What is wrong with a frame the app sends.
    pub fn asked(&self, frame: &Value) -> Result<(), String> {
        let kind = frame["type"].as_str().unwrap_or("");
        let shape = self.commands.get(kind).ok_or_else(|| format!("the server takes no frame “{kind}”"))?;
        held(frame, shape, &format!("sent frame {kind}"), &["v", "seq", "type", "id", "sessionId"])?;
        if kind != "pi.command" {
            return Ok(());
        }
        let inner = frame["command"]["type"].as_str().unwrap_or("");
        let shape = self.commands.get(inner).ok_or_else(|| format!("the server takes no command “{inner}”"))?;
        held(&frame["command"], shape, &format!("command {inner}"), &["type"])
    }

    /// Every field name in the list.
    pub fn words(&self) -> std::collections::HashSet<String> {
        fn into(shape: &Shape, all: &mut std::collections::HashSet<String>) {
            for (name, kind) in shape {
                all.insert(name.clone());
                if let Kind::Shape(s) = kind {
                    into(s, all);
                }
            }
        }
        let mut all = std::collections::HashSet::new();
        let bodies = self.calls.iter().flat_map(|c| c.takes.iter().chain([&c.gives])).filter_map(|b| if let Body_::Json(s) = b { Some(s) } else { None });
        bodies.chain(self.frames.values()).chain(self.commands.values()).chain(self.results.values()).chain(self.events.values()).chain([&self.error]).for_each(|s| into(s, &mut all));
        all.extend(self.calls.iter().flat_map(|c| c.query.iter().cloned()));
        all
    }
}

/// Every name in `v` must be in `shape`. `also`: names that need no line in the list.
fn held(v: &Value, shape: &Shape, at: &str, also: &[&str]) -> Result<(), String> {
    match v {
        Value::Array(all) => all.iter().try_for_each(|one| if one.is_object() { held(one, shape, at, also) } else { Err(format!("{at}: {one} is not an object")) }),
        Value::Object(map) => map.iter().filter(|(name, _)| !also.contains(&name.as_str())).try_for_each(|(name, v)| {
            let at = format!("{at}.{name}");
            let kind = shape.get(name).ok_or_else(|| format!("{at}: the server has no such field"))?;
            let nested = |v: &Value| v.is_object() || v.as_array().is_some_and(|a| a.iter().any(Value::is_object));
            match kind {
                Kind::Any => Ok(()),
                _ if v.is_null() => Ok(()),
                Kind::Plain if nested(v) => Err(format!("{at}: the server has no object here")),
                Kind::Plain => Ok(()),
                Kind::Words(words) => match v.as_str() {
                    Some(word) if words.iter().any(|w| w == word) => Ok(()),
                    _ => Err(format!("{at}: {v} is none of {}", words.join(", "))),
                },
                Kind::Shape(_) if !v.is_object() && !v.is_array() => Err(format!("{at}: the server has an object here, not {v}")),
                Kind::Shape(s) => held(v, s, &at, &[]),
            }
        }),
        Value::Null => Ok(()),
        other => Err(format!("{at}: {other} is not an object")),
    }
}

/// Ends the program: a fault that is only written down is a fault nobody sees.
pub(crate) fn must(what: Result<(), String>) {
    if let Err(fault) = what {
        use std::io::Write as _;
        // Past the test runner, which would keep it to itself and then be gone.
        let _ = writeln!(std::io::stderr(), "\nPRETEND SERVER: {fault}\nSee fakehost/src/contract.txt: the names of the real server.\n");
        std::process::abort();
    }
}

/// True for an address that is not Hearth's: the speech server and the releases page.
fn foreign(path: &str) -> bool {
    path == "/ws" || path == "/api/voice/stt" || path.starts_with("/v1/") || path.starts_with("/repos/") || path.starts_with("/releases/") || path.starts_with("/pretend/")
}

const MOST: usize = 64_000_000;

/// Holds one request and its answer against the list.
pub(crate) async fn watch(req: Request, next: Next) -> Response {
    let (method, path) = (req.method().clone(), req.uri().path().to_owned());
    if foreign(&path) || method == Method::OPTIONS {
        return next.run(req).await;
    }
    let at = format!("{method} {path}");
    let query = req.uri().query().unwrap_or("").to_owned();
    let call = Contract::get().call(method.as_str(), &path);
    let (parts, sent) = req.into_parts();
    let sent = to_bytes(sent, MOST).await.unwrap_or_default();
    if let Some(call) = call {
        for name in query.split('&').filter(|q| !q.is_empty()).map(|q| q.split('=').next().unwrap_or(q)) {
            must(if call.query.iter().any(|q| q == name) { Ok(()) } else { Err(format!("{at}: the server does not look at “{name}” in the address")) });
        }
        match &call.takes {
            Some(Body_::Json(shape)) if !sent.is_empty() => {
                if let Ok(v) = serde_json::from_slice::<Value>(&sent) {
                    must(held(&v, shape, &format!("{at} (sent)"), &[]));
                }
            }
            None if !sent.is_empty() => must(Err(format!("{at}: the server takes nothing here"))),
            _ => {}
        }
    }
    let answer = next.run(Request::from_parts(parts, Body::from(sent))).await;
    let status = answer.status();
    let (parts, given) = answer.into_parts();
    let given = to_bytes(given, MOST).await.unwrap_or_default();
    let json = serde_json::from_slice::<Value>(&given).ok();
    if !status.is_success() {
        if let Some(v) = &json {
            must(held(v, &Contract::get().error, &format!("{at} ({})", status.as_u16()), &[]));
        }
    } else if let Some(call) = call {
        must(match (&call.gives, &json) {
            (Body_::Raw | Body_::Any, _) => Ok(()),
            (Body_::Empty, _) if given.is_empty() && status == StatusCode::NO_CONTENT => Ok(()),
            (Body_::Empty, _) => Err(format!("{at}: the server answers 204 and nothing else")),
            (Body_::Json(shape), Some(v)) => held(v, shape, &at, &[]),
            (Body_::Json(_), None) => Err(format!("{at}: the server answers with JSON")),
        });
    } else {
        must(Err(format!("{at}: the server has no such address")));
    }
    Response::from_parts(parts, Body::from(given))
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn a_made_up_name_is_found() {
        let c = Contract::get();
        let fault = |v: Value| c.frame(&v).unwrap_err();
        assert!(fault(json!({"v":1,"type":"chats.changed","reason":"deleted"})).contains("chats.changed.reason"));
        assert!(fault(json!({"type":"chats.changed","change":"gone","chatId":"a"})).contains("none of"));
        assert!(fault(json!({"type":"chats.changed","change":"deleted","chat":{"id":"a","status":"idle"}})).contains("chat.status"));
        assert!(fault(json!({"type":"chats.moved"})).contains("chats.moved"));
        assert!(c.frame(&json!({"v":1,"seq":4,"type":"chats.changed","change":"purged","chatId":"a"})).is_ok());
        let sent = json!({"type":"pi.command","id":"1","sessionId":"s","command":{"type":"prompt","id":"p","message":"hi","files":[]}});
        assert!(c.asked(&sent).unwrap_err().contains("prompt.files"));
    }

    #[test]
    fn a_ship_in_a_project_has_no_steps_and_the_ship_itself_has() {
        let c = Contract::get();
        let Body_::Json(one) = &c.call("GET", "/api/projects/p1").unwrap().gives else { panic!() };
        assert!(held(&json!({"project":{"id":"p1","ship":{"id":"s","steps":[]}}}), one, "it", &[]).is_err());
        let Body_::Json(ship) = &c.call("GET", "/api/projects/p1/ship").unwrap().gives else { panic!() };
        assert!(held(&json!({"ship":{"id":"s","steps":[{"n":1,"title":"Tag","status":"done"}]}}), ship, "it", &[]).is_ok());
    }

    #[test]
    fn a_named_address_goes_before_one_with_a_gap() {
        let c = Contract::get();
        assert_eq!(c.call("GET", "/api/brain/ha").unwrap().path, ["api", "brain", "ha"]);
        assert_eq!(c.call("GET", "/api/chats/search").unwrap().path[2], "search");
        assert_eq!(c.call("GET", "/api/files/a/b/c.txt").unwrap().path[2], "{*path}");
        assert!(c.call("GET", "/api/nothing").is_none());
    }

    /// The names in quotes after one of `calls` in a source text, its tests left out.
    fn names<'a>(source: &'a str, calls: &'a [&'a str]) -> impl Iterator<Item = &'a str> + 'a {
        let source = source.split("#[cfg(test)]").next().unwrap_or("");
        calls.iter().flat_map(move |call| source.split(call).skip(1).filter_map(|rest| rest.split('"').next()))
    }

    #[test]
    fn the_app_reads_no_name_the_server_does_not_have() {
        // What these read besides is not the server's: what the app keeps on this computer, the
        // speech server, the releases page, and what the model itself wrote.
        let own: &[(&str, &[&str])] = &[
            ("access.rs", &["shell"]),
            ("aloud.rs", &["architecture", "keyed", "output_modalities", "voices"]),
            ("attach.rs", &["attachmentLimits", "ready"]),
            ("cache.rs", &["after", "ahead", "cameBack", "format", "lastEntryId", "page", "pictures", "savedAt", "server", "tried", "unsent", "waiting"]),
            ("chat_cards.rs", &["children"]),
            ("dictation.rs", &["fallback"]),
            ("layout.rs", &["accent", "app", "blocked", "cards", "children", "doc", "home", "menu", "rows", "theme", "v"]),
            ("rich.rs", &["bar", "line"]),
            ("rich_blocks.rs", &["choice"]),
            ("rich_sheet.rs", &["was"]),
            ("rich_store.rs", &["bad", "drawing"]),
            ("rich_ui.rs", &["children", "tabs", "values"]),
            ("speed.rs", &["arguments", "contentIndex", "delta", "toolCall"]),
            ("steps.rs", &["edits"]),
            // `automationName`: an older way to name an automation that the phone still reads.
            ("transcript.rs", &["arguments", "automationName", "contentIndex", "delta", "of", "toolCall"]),
            ("update.rs", &["assets", "browser_download_url", "html_url", "prerelease"]),
            ("wire.rs", &["seq"]),
        ];
        let known = Contract::get().words();
        let folder = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../core/src");
        let (mut unknown, mut read) = (Vec::new(), 0);
        for file in std::fs::read_dir(folder).unwrap().map(|f| f.unwrap().path()) {
            let name = file.file_name().unwrap().to_string_lossy().into_owned();
            let source = std::fs::read_to_string(&file).unwrap_or_default();
            let allowed = own.iter().find(|(f, _)| *f == name).map_or(&[][..], |(_, a)| a);
            for word in names(&source, &["str_at(\"", "i64_at(\"", "f64_at(\"", "bool_at(\"", "arr_at(\"", "val_at(\"", ".get(\""]) {
                read += 1;
                if !known.contains(word) && word != "type" && !word.starts_with('/') && !allowed.contains(&word) {
                    unknown.push(format!("{name}: {word}"));
                }
            }
        }
        assert!(read > 300, "the names are still read by these calls ({read})");
        assert_eq!(unknown, Vec::<String>::new());
    }

    #[test]
    fn every_address_of_the_pretend_server_is_in_the_list() {
        let source = include_str!("lib.rs");
        let mut missing = Vec::new();
        for route in source.split(".route(").skip(1) {
            let path = route.split('"').nth(1).unwrap_or("");
            let rest = route.split_once(',').map_or("", |r| r.1);
            for method in ["get", "post", "put", "patch", "delete"] {
                let takes = rest.trim_start().starts_with(&format!("{method}(")) || rest.contains(&format!(").{method}("));
                if !foreign(path) && takes && Contract::get().call(&method.to_uppercase(), path).is_none() {
                    missing.push(format!("{method} {path}"));
                }
            }
        }
        assert_eq!(missing, Vec::<String>::new());
    }
}
