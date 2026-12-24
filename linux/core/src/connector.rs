//! A question about a tool of a connector (hearth-server `docs/connectors.md` 5), and "Always
//! allow": from then on that one tool runs without a question in that profile. The same rules
//! as the phone's.

use serde_json::Value;

use crate::approval::visible;
use crate::json::JsonExt;

pub const ALWAYS: &str = "Always allow";
pub const DELETES: &str = "This can delete or overwrite things";
pub const NOT_ALWAYS: &str = "Not always allowed, and not answered. Try again.";
pub const STILL_ALWAYS: &str = "Still always allowed. Try again.";

/// Which connector and tool an approval is about. A part is empty when the server left it out.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Ask {
    pub id: String,
    pub name: String,
    pub tool: String,
    can_always: bool,
    pub destructive: bool,
}

impl Ask {
    /// From an approval: its `connector` object, or a `risk` that says so. `None`: not a connector's.
    pub fn from_json(approval: &Value) -> Option<Ask> {
        let c = approval.val_at("connector").filter(|c| c.is_object());
        let risk = approval.str_at("risk").unwrap_or("");
        if c.is_none() && !risk.starts_with("connector") {
            return None;
        }
        let of = |k: &str| c.and_then(|c| c.str_at(k)).unwrap_or("").to_owned();
        Some(Ask { id: of("id"), name: of("name"), tool: of("tool"), can_always: c.and_then(|c| c.bool_at("canAlwaysAllow")) == Some(true), destructive: risk == "connector_destructive" })
    }

    fn whole(&self) -> bool {
        [&self.id, &self.name, &self.tool].iter().all(|s| !s.trim().is_empty())
    }

    /// "Always allow" stands beside Allow and under its rule; only for a tool the server says it
    /// may be, and never for one that deletes.
    pub fn may_always(&self) -> bool {
        self.whole() && self.can_always && !self.destructive
    }

    /// "Example Mail: send message", or `None` when the server did not say both.
    pub fn title(&self) -> Option<String> {
        self.whole().then(|| format!("{}: {}", one_line(&self.name), words(&self.tool)))
    }

    pub fn always_said(&self) -> String {
        format!("Always allowed: {}", words(&self.tool))
    }
}

/// A name for a screen: one line, nothing hidden in it.
pub(crate) fn one_line(s: &str) -> String {
    visible(&s.replace(['\n', '\t'], " ")).trim().to_owned()
}

/// "send_message", "send-message" and "sendMessage" in words: "send message".
pub(crate) fn words(tool: &str) -> String {
    let mut apart = String::new();
    let mut before = ' ';
    for c in tool.chars() {
        if c.is_ascii_uppercase() && (before.is_ascii_lowercase() || before.is_ascii_digit()) {
            apart.push(' ');
        }
        apart.push(c);
        before = c;
    }
    let sign = |p: &str| p.len() > 1 && p.chars().all(|c| c.is_uppercase() || c.is_ascii_digit());
    let words: Vec<String> = apart.split(['_', '-', ' ']).filter(|p| !p.is_empty()).map(|p| if sign(p) { p.to_owned() } else { p.to_lowercase() }).collect();
    one_line(&if words.is_empty() { tool.to_owned() } else { words.join(" ") })
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn ask(risk: &str, connector: Value) -> Option<Ask> {
        Ask::from_json(&json!({"risk": risk, "connector": connector}))
    }

    #[test]
    fn always_allow_is_only_for_what_the_server_says_and_never_for_what_deletes() {
        let mail = |can: Value| json!({"id": "Example_Mail", "name": "Example Mail", "tool": "send_message", "canAlwaysAllow": can});
        let a = ask("connector", mail(json!(true))).unwrap();
        assert!(a.may_always());
        assert_eq!((a.title().as_deref(), a.always_said().as_str()), (Some("Example Mail: send message"), "Always allowed: send message"));
        assert!(!ask("connector", mail(json!(false))).unwrap().may_always());
        assert!(!ask("connector", mail(Value::Null)).unwrap().may_always());
        assert!(!ask("connector_destructive", mail(json!(true))).unwrap().may_always());
        assert_eq!(["sendMessage", "list-URL_items", "send"].map(words), ["send message", "list URL items", "send"]);
        let nameless = ask("connector", json!({"id": "x", "tool": "send", "canAlwaysAllow": true})).unwrap();
        assert!(!nameless.may_always() && nameless.title().is_none());
        assert!(!ask("connector", Value::Null).unwrap().may_always(), "the risk alone says that it is a connector's");
        assert_eq!(ask("high", Value::Null), None);
    }
}
