//! Frames on the wire: building the ones the app sends, reading the ones it gets.
//!
//! Shapes are from `docs/backend/PROTOCOL.md`. Reading never fails on an unknown frame: it
//! becomes [`Push::Other`] and is ignored.

use serde_json::{json, Map, Value};

use crate::json::JsonExt;

/// Why a request did not get a good answer.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum WireError {
    /// There is no connection right now.
    Offline,
    /// The server did not answer in time.
    Timeout,
    /// The server answered no. `code` is its error code, `message` its one line.
    Refused { code: String, message: String },
}

impl WireError {
    /// One plain line for the person.
    pub fn plain(&self) -> String {
        match self {
            WireError::Offline => "Not connected".to_owned(),
            WireError::Timeout => "The server did not answer".to_owned(),
            WireError::Refused { code, message } => match code.as_str() {
                "not_found" => "This chat is no longer on the server".to_owned(),
                _ if message.is_empty() => "The server refused that".to_owned(),
                _ => message.clone(),
            },
        }
    }
}

impl std::fmt::Display for WireError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.plain())
    }
}

/// Something the server sends without being asked.
#[derive(Clone, Debug, PartialEq)]
pub enum Push {
    /// An event of a chat's run (`pi.event`).
    Event { session: String, event: Value },
    /// The server asks the person something (`pi.ui_request`).
    UiRequest { session: String, request: Value },
    /// The full set of unanswered questions of a chat (`pending_ui`).
    PendingUi { session: String, pending: Vec<Value> },
    /// A chat's status changed (`sessions.status`).
    Status { session: String, status: String },
    /// One chat in the list changed (`chats.changed`); the whole frame.
    ChatsChanged(Value),
    /// `page.changed`: the cards on a project's page are others, or have new values.
    Page(Value),
    /// `chat.card`: a live card of a chat was made, changed or deleted, or has new values.
    ChatCard(Value),
    /// `chat.kept`: how it ended that a live card of a chat was to be kept, after a question.
    ChatKept(Value),
    /// `layout.changed`: the assistant laid out a profile anew, or the person went back.
    Layout(Value),
    /// The session list is stale (`sessions.changed`).
    SessionsChanged,
    /// One project changed (`projects.changed`) or a ship step moved (`projects.ship`); the whole frame.
    Projects(Value),
    /// The Inbox of a profile changed (`inbox.changed`); the whole frame.
    Inbox(Value),
    /// A question on the side of a chat changed (`side.changed`); the whole frame.
    Side(Value),
    /// A page or a file was made, changed or deleted (`library.changed`).
    Library,
    /// The answer to a request made with `Link::request_ordered`, in its place among the
    /// frames: whoever reads pushes sees it after everything the server sent before it and
    /// before everything it sent after.
    Answer { token: u64, result: Result<Value, WireError> },
    /// Frames were lost on this connection (a gap in `seq`): every open chat must attach again.
    Lost,
    /// Anything else. Ignored.
    Other(Value),
}

/// A frame from the server, sorted.
#[derive(Clone, Debug, PartialEq)]
pub enum Incoming {
    /// The answer to `hello`.
    HelloOk { id: String, body: Value },
    /// The answer to a request.
    Result { id: String, outcome: Result<Value, WireError> },
    /// Not an answer.
    Push(Push),
}

/// Reads one text frame. `None` when it is not a JSON object. The number is its `seq` (0 when absent).
pub fn parse(text: &str) -> Option<(u64, Incoming)> {
    let v = crate::json::parse_object(text)?;
    let seq = v.i64_at("seq").unwrap_or(0).max(0) as u64;
    let session = || v.str_at("sessionId").unwrap_or("").to_owned();
    let incoming = match v.str_at("type").unwrap_or("") {
        "hello.ok" => Incoming::HelloOk { id: v.str_at("id").unwrap_or("").to_owned(), body: v.clone() },
        "result" => {
            let id = v.str_at("id").unwrap_or("").to_owned();
            let outcome = if v.bool_at("ok") == Some(true) {
                Ok(v.get("data").cloned().unwrap_or(Value::Null))
            } else {
                let e = v.get("error").cloned().unwrap_or(Value::Null);
                Err(WireError::Refused { code: e.str_at("code").unwrap_or("internal").to_owned(), message: e.str_at("message").unwrap_or("").to_owned() })
            };
            Incoming::Result { id, outcome }
        }
        "pi.event" => match v.val_at("event") {
            Some(event) if event.is_object() => Incoming::Push(Push::Event { session: session(), event: event.clone() }),
            _ => Incoming::Push(Push::Other(v.clone())),
        },
        "pi.ui_request" => match v.val_at("request") {
            Some(request) if request.is_object() => Incoming::Push(Push::UiRequest { session: session(), request: request.clone() }),
            _ => Incoming::Push(Push::Other(v.clone())),
        },
        "pending_ui" => Incoming::Push(Push::PendingUi { session: session(), pending: v.arr_at("pending").to_vec() }),
        "sessions.status" => Incoming::Push(Push::Status { session: session(), status: v.str_at("status").unwrap_or("idle").to_owned() }),
        "chats.changed" => Incoming::Push(Push::ChatsChanged(v.clone())),
        "sessions.changed" => Incoming::Push(Push::SessionsChanged),
        "library.changed" => Incoming::Push(Push::Library),
        "side.changed" => Incoming::Push(Push::Side(v.clone())),
        "inbox.changed" => Incoming::Push(Push::Inbox(v.clone())),
        "page.changed" => Incoming::Push(Push::Page(v.clone())),
        "chat.card" => Incoming::Push(Push::ChatCard(v.clone())),
        "chat.kept" => Incoming::Push(Push::ChatKept(v.clone())),
        "layout.changed" => Incoming::Push(Push::Layout(v.clone())),
        "projects.changed" | "projects.ship" => Incoming::Push(Push::Projects(v.clone())),
        _ => Incoming::Push(Push::Other(v.clone())),
    };
    Some((seq, incoming))
}

/// A frame to send: the envelope plus the fields of `extra` (an object; anything else adds nothing).
pub fn frame(seq: u64, id: &str, kind: &str, session: Option<&str>, extra: &Value) -> String {
    let mut m = Map::new();
    m.insert("v".into(), json!(1));
    m.insert("seq".into(), json!(seq));
    m.insert("id".into(), json!(id));
    m.insert("type".into(), json!(kind));
    if let Some(s) = session {
        m.insert("sessionId".into(), json!(s));
    }
    if let Some(o) = extra.as_object() {
        for (k, v) in o {
            if !matches!(k.as_str(), "v" | "seq" | "id" | "type" | "sessionId") {
                m.insert(k.clone(), v.clone());
            }
        }
    }
    Value::Object(m).to_string()
}

/// The first frame of every connection.
pub fn hello(seq: u64, id: &str, client_version: &str) -> String {
    frame(
        seq,
        id,
        "hello",
        None,
        &json!({"clientVersion": client_version,
                "capabilities": {"protocolVersions": [1], "reducedData": false, "wantsThinkingDeltas": true,
                                 "features": [crate::rich_ui::trim::FEATURE]}}),
    )
}

/// The pi response inside a `pi.command` answer, and whether pi said yes.
///
/// A command pi refuses still comes back as an `ok` result; the refusal is `success: false` inside.
pub fn command_outcome(data: &Value) -> Result<Value, WireError> {
    let r = data.get("response").cloned().unwrap_or(Value::Null);
    if r.bool_at("success") == Some(false) {
        return Err(WireError::Refused { code: "pi_error".to_owned(), message: r.str_at("error").unwrap_or("").to_owned() });
    }
    Ok(r.get("data").cloned().unwrap_or(Value::Null))
}

#[cfg(test)]
mod tests {
    use super::*;
    use pretty_assertions::assert_eq;

    #[test]
    fn a_frame_carries_the_envelope_and_the_extra_fields() {
        let f = frame(3, "r3", "sessions.attach", Some("chat-1"), &json!({"since": "e9", "id": "ignored"}));
        let v: Value = serde_json::from_str(&f).unwrap();
        assert_eq!(v, json!({"v":1,"seq":3,"id":"r3","type":"sessions.attach","sessionId":"chat-1","since":"e9"}));
    }

    #[test]
    fn results_are_sorted_into_yes_and_no() {
        let (seq, yes) = parse(r#"{"v":1,"seq":5,"type":"result","id":"r4","ok":true,"data":{"a":1}}"#).unwrap();
        assert_eq!(seq, 5);
        assert_eq!(yes, Incoming::Result { id: "r4".into(), outcome: Ok(json!({"a":1})) });
        let (_, no) = parse(r#"{"v":1,"seq":6,"type":"result","id":"r5","ok":false,"error":{"code":"not_found","message":"gone"}}"#).unwrap();
        assert_eq!(no, Incoming::Result { id: "r5".into(), outcome: Err(WireError::Refused { code: "not_found".into(), message: "gone".into() }) });
    }

    #[test]
    fn pushes_are_recognised_and_unknown_ones_survive() {
        let (_, e) = parse(r#"{"v":1,"seq":1,"type":"pi.event","sessionId":"s","event":{"type":"agent_start"}}"#).unwrap();
        assert_eq!(e, Incoming::Push(Push::Event { session: "s".into(), event: json!({"type":"agent_start"}) }));
        let (_, p) = parse(r#"{"v":1,"seq":2,"type":"pending_ui","sessionId":"s","pending":[{"id":"a"}]}"#).unwrap();
        assert_eq!(p, Incoming::Push(Push::PendingUi { session: "s".into(), pending: vec![json!({"id":"a"})] }));
        let (_, u) = parse(r#"{"v":1,"seq":3,"type":"something.new","x":1}"#).unwrap();
        assert!(matches!(u, Incoming::Push(Push::Other(_))));
        assert!(parse("not json").is_none());
        assert!(parse("[1,2]").is_none());
    }

    #[test]
    fn a_refused_command_is_told_from_an_accepted_one() {
        let yes = json!({"response":{"id":"m-1","type":"response","command":"abort","success":true,"data":{"queueKept":2}}});
        assert_eq!(command_outcome(&yes), Ok(json!({"queueKept":2})));
        let no = json!({"response":{"id":"m-1","type":"response","command":"prompt","success":false,"error":"No model is set"}});
        assert_eq!(command_outcome(&no), Err(WireError::Refused { code: "pi_error".into(), message: "No model is set".into() }));
    }

    #[test]
    fn errors_read_as_one_plain_line() {
        assert_eq!(WireError::Offline.plain(), "Not connected");
        assert_eq!(WireError::Refused { code: "not_found".into(), message: "no such session".into() }.plain(), "This chat is no longer on the server");
        assert_eq!(WireError::Refused { code: "unavailable".into(), message: "The server is busy. Try again.".into() }.plain(), "The server is busy. Try again.");
    }
}
