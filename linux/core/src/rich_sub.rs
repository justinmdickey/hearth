//! A subagent at work, from the server's `subagent_status` events: read as the phone reads them.
//! What cannot be read takes the status away, and the plain step line stands there again.

use std::collections::HashMap;

use serde_json::Value;

use crate::json::JsonExt;

#[derive(Clone, Copy, Debug, PartialEq)]
pub enum SubState {
    Queued,
    Running,
    Done,
    Failed,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Subagent {
    pub description: String,
    pub state: SubState,
    pub elapsed_ms: Option<i64>,
    pub step: Option<String>,
    pub result: Option<String>,
    pub error: Option<String>,
}

impl Subagent {
    /// The words on the right: "2:14", "Done · 6:32", "Queued".
    pub fn meta(&self) -> String {
        let time = self.elapsed_ms.map(|ms| (ms / 1000).max(0)).map(|s| format!("{}:{:02}", s / 60, s % 60));
        match (self.state, time) {
            (SubState::Queued, _) => "Queued".to_owned(),
            (SubState::Running, t) => t.unwrap_or_else(|| "Running".to_owned()),
            (SubState::Done, t) => t.map_or("Done".to_owned(), |t| format!("Done · {t}")),
            (SubState::Failed, t) => t.map_or("Failed".to_owned(), |t| format!("Failed · {t}")),
        }
    }
}

/// The statuses of a chat by the call they belong to.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Subagents(HashMap<String, Subagent>);

impl Subagents {
    pub fn get(&self, call: &str) -> Option<&Subagent> {
        self.0.get(call)
    }

    pub fn apply(&mut self, event: &Value) {
        let word = |k: &str| event.str_at(k).map(str::trim).filter(|s| !s.is_empty()).map(str::to_owned);
        let Some(call) = word("callId") else { return };
        let state = match event.str_at("state") {
            Some("queued") => Some(SubState::Queued),
            Some("running") => Some(SubState::Running),
            Some("done") => Some(SubState::Done),
            Some("failed") => Some(SubState::Failed),
            _ => None,
        };
        match (state, word("description")) {
            (Some(state), Some(description)) => {
                self.0.insert(call, Subagent { description, state, elapsed_ms: event.i64_at("elapsedMs"), step: word("step"), result: word("result"), error: word("error") });
            }
            _ => {
                self.0.remove(&call);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use crate::transcript::{Block, Transcript};
    use serde_json::json;

    fn shown(t: &Transcript) -> String {
        match &t.items().last().unwrap().block {
            Block::Subagent(s) => format!("{} | {}", s.description, s.meta()),
            Block::Step(s) => format!("step {}", s.name),
            other => format!("{other:?}"),
        }
    }

    #[test]
    fn a_status_makes_the_step_a_card_and_an_unreadable_one_takes_it_away() {
        let mut t = Transcript::new();
        t.apply_event(&json!({"type":"agent_start"}));
        t.apply_event(&json!({"type":"tool_execution_start","toolCallId":"c1","toolName":"task","args":{}}));
        assert_eq!(shown(&t), "step task");
        let status = |state: &str, ms: i64| json!({"type":"subagent_status","callId":"c1","description":" Read the logs ","state":state,"elapsedMs":ms,"step":" ","result":"Two warnings"});
        t.apply_event(&status("queued", 0));
        assert_eq!(shown(&t), "Read the logs | Queued");
        t.apply_event(&status("running", 134_900));
        assert_eq!(shown(&t), "Read the logs | 2:14");
        t.apply_event(&status("done", 392_000));
        assert_eq!(shown(&t), "Read the logs | Done · 6:32");
        t.apply_event(&status("failed", 1_000));
        assert_eq!(shown(&t), "Read the logs | Failed · 0:01");
        t.apply_event(&status("dreaming", 1_000));
        assert_eq!(shown(&t), "step task");
        t.apply_event(&json!({"type":"subagent_status","callId":"c1","state":"done"}));
        t.apply_event(&json!({"type":"subagent_status","description":"Nobody","state":"done"}));
        assert_eq!(shown(&t), "step task");
    }
}
