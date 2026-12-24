//! Waiting messages the person took back with "Clear" (the `clear_queue` command).

use serde_json::Value;

use crate::attach::SentFile;
use crate::json::{strings, JsonExt};
use crate::pictures::Picture;

/// Stands where the count of waiting messages stood, with Undo.
pub const LINE: &str = "Back in the message box";

/// "2 messages waiting for the next step": sent while a run works, and not read by it yet.
pub fn queue_line(n: usize) -> String {
    if n == 1 {
        "1 message waiting for the next step".to_owned()
    } else {
        format!("{n} messages waiting for the next step")
    }
}

/// One message as it was sent.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Message {
    pub text: String,
    pub images: Vec<Picture>,
    pub files: Vec<SentFile>,
}

impl Message {
    fn is_empty(&self) -> bool {
        self.text.trim().is_empty() && self.images.is_empty() && self.files.is_empty()
    }
}

/// What the server gave back.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Cleared {
    /// Message by message: Undo sends them again as they were.
    pub each: Vec<Message>,
    /// The running assistant had one of them already: sent again it could be answered twice.
    pub may_be_read: bool,
}

impl Cleared {
    /// Reads the answer. An older server gives texts only: then `ours` (what was sent from here
    /// and waited) gives the pictures and files back to its own words. `None` when the server
    /// says nothing about what it took out.
    pub fn from_json(data: &Value, ours: &[Message]) -> Option<Cleared> {
        if let Some(messages) = data.get("messages").and_then(Value::as_array) {
            let each = messages
                .iter()
                .map(|m| Message { text: m.str_at("text").unwrap_or("").trim().to_owned(), images: m.arr_at("images").iter().filter_map(Picture::from_json).collect(), files: SentFile::of_message(m) })
                .filter(|m| !m.is_empty())
                .collect();
            return Some(Cleared { each, may_be_read: messages.iter().any(|m| m.get("mayBeRead") == Some(&Value::Bool(true))) });
        }
        let texts: Vec<String> = strings(data.arr_at("steering")).into_iter().chain(strings(data.arr_at("followUp"))).filter(|t| !t.trim().is_empty()).collect();
        if texts.is_empty() {
            return None;
        }
        let mut left = ours.to_vec();
        let each = texts
            .into_iter()
            .map(|t| match left.iter().position(|m| crate::attach::as_waiting(&m.text, &m.files) == t) {
                Some(i) => left.remove(i),
                None => Message { text: t, ..Message::default() },
            })
            .collect();
        Some(Cleared { each, may_be_read: false })
    }

    /// All of it as one message for the box: the texts under each other, then every picture and file.
    pub fn as_one(&self) -> Message {
        Message {
            text: self.each.iter().map(|m| m.text.as_str()).filter(|t| !t.trim().is_empty()).collect::<Vec<_>>().join("\n\n"),
            images: self.each.iter().flat_map(|m| m.images.clone()).collect(),
            files: self.each.iter().flat_map(|m| m.files.clone()).collect(),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn whole_messages_come_back_with_their_pictures_and_files() {
        let c = Cleared::from_json(
            &json!({"steering": ["One", "a.pdf"], "followUp": [], "messages": [
                {"mode": "steer", "text": "One", "images": [{"type": "image", "data": "QUJD", "mimeType": "image/png"}], "attachments": []},
                {"mode": "followUp", "text": "", "images": [], "attachments": [{"id": "att_1", "name": "a.pdf", "size": 3, "type": "application/pdf"}]},
                {"mode": "steer", "text": "Two", "images": [], "attachments": []},
                {"mode": "steer", "text": " ", "images": [], "attachments": []}]}),
            &[],
        )
        .unwrap();
        assert_eq!(c.each.len(), 3, "one that is empty is none");
        assert!(!c.may_be_read);
        let all = c.as_one();
        assert_eq!((all.text.as_str(), all.images.len(), all.files.len()), ("One\n\nTwo", 1, 1));
        assert!(Cleared::from_json(&json!({"messages": [{"text": "x", "mayBeRead": true}]}), &[]).unwrap().may_be_read);
        assert_eq!(Cleared::from_json(&json!({"messages": []}), &[]), Some(Cleared::default()));
    }

    #[test]
    fn an_older_server_gives_words_and_the_rest_is_ours() {
        let file = SentFile { id: "att_1".into(), name: "a.pdf".into(), ..SentFile::default() };
        let ours = [Message { files: vec![file], ..Message::default() }, Message { text: "Look".into(), images: vec![Picture::new("image/png", "QUJD")], ..Message::default() }];
        let c = Cleared::from_json(&json!({"steering": ["Look", "from the phone"], "followUp": ["a.pdf"]}), &ours).unwrap();
        assert_eq!(c.each, [ours[1].clone(), Message { text: "from the phone".into(), ..Message::default() }, ours[0].clone()]);
        assert_eq!(Cleared::from_json(&json!({"steering": [], "followUp": []}), &ours), None);
        assert_eq!(queue_line(1), "1 message waiting for the next step");
        assert_eq!(queue_line(3), "3 messages waiting for the next step");
    }
}
