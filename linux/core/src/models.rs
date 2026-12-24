//! What the model picker lists: the ones used last, then a group for each provider.

use std::collections::HashMap;

use crate::api::{filter_models, ModelInfo, ModelRef};

/// How many of the models used last are kept.
pub const RECENT: usize = 5;

#[derive(Clone, Debug, PartialEq)]
pub enum PickRow {
    Head(String),
    /// Used lately: it stands in its group too.
    Recent(ModelInfo),
    Model(ModelInfo),
    /// A provider that cannot answer: its name and why, in place of its models.
    Blocked(String, String),
}

impl PickRow {
    /// The model a press on the row picks.
    pub fn model(&self) -> Option<&ModelInfo> {
        match self {
            PickRow::Recent(m) | PickRow::Model(m) => Some(m).filter(|m| m.usable),
            _ => None,
        }
    }
}

fn heading(provider: &str, names: &HashMap<String, String>) -> String {
    match provider {
        "claude-code" => "Claude".to_owned(),
        "llm-collective" => format!("{} · on your server", names.get(provider).map_or("LLM Collective", String::as_str)),
        "" => "Other models".to_owned(),
        _ => names.get(provider).cloned().unwrap_or_else(|| provider.to_owned()),
    }
}

fn rank(provider: &str) -> u8 {
    match provider {
        "claude-code" => 0,
        "llm-collective" => 1,
        _ => 2,
    }
}

fn blocked(m: &ModelInfo) -> String {
    match m.reason_code.as_str() {
        "not_signed_in" => "Not signed in on this server",
        "no_key" => "No key saved",
        "unreachable" => "Not answering right now",
        _ if !m.reason.trim().is_empty() => m.reason.trim(),
        _ => "Can’t be used right now",
    }
    .to_owned()
}

/// The rows for `query`: Claude first, then the server's own models, then the rest by name. What is
/// switched off for the profile is left out. `recent` holds `key`s, the last one used first.
pub fn rows(models: &[ModelInfo], names: &HashMap<String, String>, recent: &[String], query: &str) -> Vec<PickRow> {
    let found: Vec<&ModelInfo> = filter_models(models, query).into_iter().filter(|m| m.usable || m.reason_code != "off_for_profile").collect();
    let mut rows = Vec::new();
    if query.trim().is_empty() {
        let last: Vec<PickRow> = recent.iter().filter_map(|r| found.iter().find(|m| m.usable && key(&m.model_ref()) == *r)).map(|m| PickRow::Recent((*m).clone())).collect();
        if !last.is_empty() {
            rows.push(PickRow::Head("Recent".to_owned()));
            rows.extend(last);
        }
    }
    let mut providers: Vec<&str> = Vec::new();
    for m in &found {
        if !providers.contains(&m.provider.as_str()) {
            providers.push(&m.provider);
        }
    }
    providers.sort_by_key(|p| (rank(p), heading(p, names).to_lowercase()));
    for p in providers {
        let mine: Vec<&&ModelInfo> = found.iter().filter(|m| m.provider == p).collect();
        let title = heading(p, names);
        if mine.iter().any(|m| m.usable) {
            rows.push(PickRow::Head(title));
            rows.extend(mine.into_iter().map(|m| PickRow::Model((*m).clone())));
        } else {
            rows.push(PickRow::Blocked(title.split(" · ").next().unwrap_or_default().to_owned(), blocked(mine[0])));
        }
    }
    rows
}

pub fn key(m: &ModelRef) -> String {
    format!("{}|{}", m.provider, m.id)
}

/// `recent` with `m` first.
pub fn used(recent: &[String], m: &ModelRef) -> Vec<String> {
    let k = key(m);
    std::iter::once(k.clone()).chain(recent.iter().filter(|r| **r != k).cloned()).take(RECENT).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn model(provider: &str, id: &str, usable: bool, code: &str) -> ModelInfo {
        ModelInfo { provider: provider.into(), id: id.into(), name: id.into(), usable, reason_code: code.into(), ..Default::default() }
    }

    fn words(rows: &[PickRow]) -> Vec<String> {
        rows.iter()
            .map(|r| match r {
                PickRow::Head(t) => format!("# {t}"),
                PickRow::Recent(m) => format!("r {}", m.id),
                PickRow::Model(m) => m.id.clone(),
                PickRow::Blocked(t, why) => format!("- {t}: {why}"),
            })
            .collect()
    }

    #[test]
    fn groups_stand_in_order_and_what_is_off_is_left_out() {
        let all = [
            model("zeta", "z", true, ""),
            model("Alpha", "a", false, "no_key"),
            model("off", "o", false, "off_for_profile"),
            model("llm-collective", "q", true, ""),
            model("zeta", "y", false, "limit"),
            model("claude-code", "opus", true, ""),
        ];
        let names = HashMap::from([("zeta".to_owned(), "Zeta AI".to_owned())]);
        let recent = ["claude-code|opus".to_owned(), "gone|x".to_owned(), "Alpha|a".to_owned()];
        assert_eq!(words(&rows(&all, &names, &recent, "")), ["# Recent", "r opus", "# Claude", "opus", "# LLM Collective · on your server", "q", "- Alpha: No key saved", "# Zeta AI", "z", "y"]);
        assert_eq!(words(&rows(&all, &names, &recent, "opus")), ["# Claude", "opus"], "a search has no Recent");
        assert!(rows(&all, &names, &[], "").iter().filter_map(PickRow::model).all(|m| m.usable));
    }

    #[test]
    fn the_last_used_comes_first_and_five_are_kept() {
        let m = |id: &str| ModelRef { provider: "p".into(), id: id.into(), name: String::new() };
        let all = ["a", "b", "c", "d", "e", "f", "b"].iter().fold(Vec::new(), |r, id| used(&r, &m(id)));
        assert_eq!(all, ["p|b", "p|f", "p|e", "p|d", "p|c"]);
    }
}
