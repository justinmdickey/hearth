//! A model of the person's own provider in a chat that runs on Claude Code: which engine a chat
//! has, what goes with it, and who wrote an answer.

use std::collections::HashMap;

use crate::api::{ModelInfo, ModelRef};
use crate::transcript::{Block, ItemRef};

pub const CLAUDE: &str = "claude-code";

/// Under "Connectors" while an own model is chosen.
pub const CONNECTORS_OFF: &str = "Off while this model answers";

/// Whether a chat runs on Claude Code. `engine` is what the server says of the chat, on a server
/// that lets it answer with other models; empty on any other, where the model says it.
pub fn on_claude(engine: &str, model: Option<&ModelRef>) -> bool {
    engine == CLAUDE || model.is_some_and(|m| m.provider == CLAUDE)
}

/// Whether an own model answers in a Claude Code chat: no effort, no connectors, no plan limits.
pub fn answers(engine: &str, model: Option<&ModelRef>) -> bool {
    engine == CLAUDE && model.is_some_and(|m| m.provider != CLAUDE)
}

/// Who wrote each answer: the last text of every turn, by its key. Empty until one of them came
/// from an own model, so that a chat only Claude answered looks as it always did. `by` knows the
/// messages by the first part of their blocks' keys.
pub(crate) fn authors(items: &[ItemRef], by: &HashMap<String, ModelRef>) -> HashMap<String, ModelRef> {
    let mut out = HashMap::new();
    if by.values().all(|m| m.provider == CLAUDE) {
        return out;
    }
    let mut open = true;
    for item in items.iter().rev() {
        match &item.block {
            Block::User { .. } | Block::Automation(_) | Block::Compacted { .. } => open = true,
            Block::Text { .. } if open => {
                open = false;
                if let Some(m) = item.key.rsplit_once(':').and_then(|(message, _)| by.get(message)) {
                    out.insert(item.key.clone(), m.clone());
                }
            }
            _ => {}
        }
    }
    out
}

/// The name of the model that wrote an answer: as it is listed, else read from a full Claude id
/// (`claude-opus-5-6` is "Opus 5.6"), else its id.
pub fn author_name(m: &ModelRef, models: &[ModelInfo]) -> String {
    if let Some(listed) = models.iter().find(|l| l.model_ref().same(m)) {
        return listed.label().to_owned();
    }
    let version = || {
        let mut parts = m.id.strip_suffix("[1m]").unwrap_or(&m.id).strip_prefix("claude-")?.split('-');
        let family = parts.next().filter(|f| f.len() > 2 && f.chars().all(|c| c.is_ascii_lowercase()))?;
        let numbers: Vec<&str> = parts.take_while(|n| n.len() <= 2 && !n.is_empty() && n.chars().all(|c| c.is_ascii_digit())).collect();
        (1..=2).contains(&numbers.len()).then(|| format!("{}{} {}", family[..1].to_uppercase(), &family[1..], numbers.join(".")))
    };
    Some(m).filter(|m| m.provider == CLAUDE).and_then(|_| version()).unwrap_or_else(|| m.id.clone())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::transcript::Transcript;
    use pretty_assertions::assert_eq;
    use serde_json::{json, Value};

    fn model(provider: &str, id: &str) -> ModelRef {
        ModelRef { provider: provider.into(), id: id.into(), name: String::new() }
    }

    #[test]
    fn the_engine_of_the_chat_decides_and_not_the_model() {
        let (own, claude) = (model("my-models", "lake"), model(CLAUDE, "opus"));
        assert_eq!((on_claude(CLAUDE, Some(&own)), answers(CLAUDE, Some(&own))), (true, true));
        assert_eq!((on_claude(CLAUDE, Some(&claude)), answers(CLAUDE, Some(&claude))), (true, false));
        assert_eq!((on_claude("durable", Some(&own)), answers("durable", Some(&own))), (false, false));
        // A server that cannot do it: as it always was.
        assert_eq!((on_claude("", Some(&own)), on_claude("", Some(&claude)), answers("", Some(&own))), (false, true, false));
    }

    #[test]
    fn the_server_says_which_models_can_answer_in_a_claude_chat() {
        let sent: Value = serde_json::from_str(include_str!("../../../docs/fixtures/models-own-in-claude.json")).unwrap();
        let models: Vec<ModelInfo> = sent["models"].as_array().unwrap().iter().filter_map(ModelInfo::from_json).collect();
        assert_eq!(models.iter().map(|m| (m.label(), m.in_claude_chat)).collect::<Vec<_>>(), [("Opus", false), ("Magnum 7B", true), ("Far Away", false)]);
        let on = |v: Value| crate::projects::Features::from_json(&v).own_models;
        assert_eq!((on(json!({"claudeOwnModels": 1})), on(json!({}))), (true, false));
    }

    #[test]
    fn an_answer_names_its_model_once_an_own_one_took_a_turn() {
        let said = |n: i64, role: &str, text: &str, provider: &str, id: &str| -> Value {
            let message = json!({"role": role, "timestamp": n, "provider": provider, "model": id, "content": [{"type": "text", "text": text}]});
            json!({"type": "message", "id": format!("e{n}"), "message": message})
        };
        let mut all = vec![said(1, "user", "Plan it", "", ""), said(2, "assistant", "Let me look.", CLAUDE, "claude-opus-5-6"), said(3, "assistant", "Done.", CLAUDE, "claude-opus-5-6")];
        assert!(Transcript::from_entries(all.clone()).authors().is_empty(), "only Claude answered");
        all.extend([said(4, "user", "And food?", "", ""), said(5, "assistant", "Soup.", "my-models", "lake")]);
        let t = Transcript::from_entries(all);
        let mut named: Vec<(String, String)> = t.authors().iter().map(|(k, m)| (k.clone(), author_name(m, &[]))).collect();
        named.sort();
        assert_eq!(named, [("assistant:3:0".to_owned(), "Opus 5.6".to_owned()), ("assistant:5:0".to_owned(), "lake".to_owned())]);
        let listed = [ModelInfo { provider: "my-models".into(), id: "lake".into(), name: "Lake 35B".into(), ..ModelInfo::default() }];
        assert_eq!(author_name(&model("my-models", "lake"), &listed), "Lake 35B");
    }
}
