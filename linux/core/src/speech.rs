//! Speech to text: which models the server knows, which one a profile dictates with, and the words
//! for it (hearth-server `docs/voice.md`; the phone's `SttModels.kt` and `SpeechPage.kt`).

use std::collections::HashSet;

use serde_json::{json, Value};

use crate::json::JsonExt;

/// The name the server gives its own models.
const OWN_SERVER: &str = "This server";
const HEARTH: &str = "Hearth";
pub const DEFAULT_MODEL: &str = "Default";
/// More rows than this and the picker has a search field.
pub const SEARCH_FROM: usize = 12;

/// A model the server knows. `live`: words appear while the person speaks. `transcribes`: it
/// writes down a finished recording.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Model {
    pub id: String,
    pub label: String,
    pub provider: String,
    pub live: bool,
    pub transcribes: bool,
}

impl Model {
    fn usable(&self) -> bool {
        self.live || self.transcribes
    }

    fn choice(&self) -> Choice {
        Choice::Model { id: self.id.clone(), label: self.label.clone(), provider: self.provider.clone(), live: self.live }
    }
}

/// `unreachable`: providers that could not be asked now; their models may be missing. `unknown`:
/// models whose provider does not say what they are for.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Models {
    pub models: Vec<Model>,
    pub unknown: Vec<Model>,
    pub unreachable: Vec<String>,
}

impl Models {
    pub fn from_json(v: &Value) -> Models {
        let list = |key: &str| {
            let mut seen = HashSet::new();
            let text = |m: &Value, k: &str| m.str_at(k).filter(|s| !s.trim().is_empty()).map(str::to_owned);
            let one = |m: &Value| {
                let id = text(m, "id")?;
                Some(Model {
                    label: text(m, "label").unwrap_or_else(|| id.clone()),
                    provider: text(m, "provider").unwrap_or_else(|| "Other".into()),
                    live: m.bool_at("live") == Some(true),
                    transcribes: m.bool_at("transcribes") == Some(true),
                    id,
                })
            };
            v.val_at(key).and_then(Value::as_array).into_iter().flatten().filter_map(one).filter(|m| seen.insert(m.id.clone())).collect()
        };
        let unreachable = v.val_at("unreachable").and_then(Value::as_array).into_iter().flatten().filter_map(Value::as_str).filter(|n| !n.trim().is_empty()).map(str::to_owned).collect();
        Models { models: list("models"), unknown: list("unknown"), unreachable }
    }

    fn find(&self, id: &str) -> Option<&Model> {
        self.models.iter().chain(&self.unknown).find(|m| m.id == id)
    }

    /// "Can’t reach Example right now."
    pub fn unreachable_line(&self) -> Option<String> {
        (!self.unreachable.is_empty()).then(|| format!("Can’t reach {} right now.", self.unreachable.join(", ")))
    }
}

/// What a profile dictates with. Its name and provider are kept so that it can be shown without a
/// connection, and named when it is gone.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub enum Choice {
    /// The server chooses.
    #[default]
    Default,
    /// `live`: over the socket, else one finished recording.
    Model { id: String, label: String, provider: String, live: bool },
}

impl Choice {
    pub fn to_json(&self) -> Value {
        match self {
            Choice::Default => Value::Null,
            Choice::Model { id, label, provider, live } => json!({"id": id, "label": label, "provider": provider, "live": live}),
        }
    }

    pub fn from_json(v: &Value) -> Choice {
        let Some(id) = v.str_at("id").filter(|s| !s.trim().is_empty()) else { return Choice::Default };
        let text = |k: &str| v.str_at(k).unwrap_or("").to_owned();
        Choice::Model { id: id.to_owned(), label: Some(text("label")).filter(|l| !l.is_empty()).unwrap_or_else(|| id.to_owned()), provider: text("provider"), live: v.bool_at("live") != Some(false) }
    }

    pub fn id(&self) -> Option<&str> {
        match self {
            Choice::Default => None,
            Choice::Model { id, .. } => Some(id),
        }
    }

    pub fn label(&self) -> &str {
        match self {
            Choice::Default => DEFAULT_MODEL,
            Choice::Model { label, .. } => label,
        }
    }

    pub fn is_live(&self) -> bool {
        matches!(self, Choice::Model { live: true, .. })
    }

    /// What is really used: a model that needs a finished recording can't be, on a server that
    /// takes none.
    pub fn effective(&self, recordings: bool) -> Choice {
        match self {
            Choice::Model { live: false, .. } if !recordings => Choice::Default,
            c => c.clone(),
        }
    }

    /// It can't be used any more. A provider that could not be asked proves nothing about its models.
    pub fn is_gone(&self, l: &Models) -> bool {
        let Choice::Model { id, provider, .. } = self else { return false };
        match l.find(id) {
            Some(m) => !m.usable(),
            None => l.unreachable.is_empty() || (!provider.is_empty() && !l.unreachable.contains(provider)),
        }
    }

    /// The list says it is used in the other way now.
    pub fn moved(&self, l: &Models) -> Option<Choice> {
        let Choice::Model { id, label, provider, live } = self else { return None };
        let now = l.find(id).filter(|m| m.usable() && m.live != *live)?;
        Some(Choice::Model { id: id.clone(), label: label.clone(), provider: provider.clone(), live: now.live })
    }

    pub fn gone_line(&self) -> String {
        format!("{} is gone. Dictation uses Hearth’s default.", self.label())
    }

    /// Whose model it is.
    pub fn service(&self) -> String {
        match self {
            Choice::Model { provider, .. } if !provider.trim().is_empty() && provider != OWN_SERVER => provider.clone(),
            _ => HEARTH.to_owned(),
        }
    }
}

/// One line of a picker.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Pick<T> {
    pub value: T,
    pub label: String,
    pub second: String,
}

fn of<'a>(l: &'a [Model], service: &'a str) -> impl Iterator<Item = &'a Model> {
    l.iter().filter(move |m| m.usable() && if service == HEARTH { m.provider == OWN_SERVER } else { m.provider == service })
}

fn providers(l: &[Model]) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for m in l.iter().filter(|m| m.usable() && m.provider != OWN_SERVER) {
        if !out.contains(&m.provider) {
            out.push(m.provider.clone());
        }
    }
    out
}

/// The services to choose from, and those behind "Show all services": they do not say which of
/// their models are for speech. The chosen one is always there, also when the list could not be read.
pub fn services(l: &Models, chosen: &Choice) -> (Vec<Pick<String>>, Vec<Pick<String>>) {
    let known: Vec<String> = std::iter::once(HEARTH.to_owned()).chain(providers(&l.models)).collect();
    let more: Vec<String> = providers(&l.unknown).into_iter().filter(|p| !known.contains(p)).collect();
    let mut known = known;
    let now = chosen.service();
    if !known.contains(&now) && !more.contains(&now) {
        known.push(now);
    }
    let pick = |l: Vec<String>| l.into_iter().map(|p| Pick { value: p.clone(), label: p, second: String::new() }).collect();
    (pick(known), pick(more))
}

/// The models of `service` to choose from, and those behind "Show all models". The second line:
/// "Live" when words show while one speaks, and the whole id where names are alike.
pub fn models(l: &Models, service: &str, chosen: &Choice) -> (Vec<Pick<Choice>>, Vec<Pick<Choice>>) {
    let (known, rest): (Vec<_>, Vec<_>) = (of(&l.models, service).collect(), of(&l.unknown, service).collect());
    let twice = |label: &str| known.iter().chain(&rest).filter(|m| m.label == label).count() > 1;
    let pick = |m: &&Model| {
        let mut second: Vec<&str> = Vec::new();
        if m.live {
            second.push("Live");
        }
        if twice(&m.label) {
            second.push(&m.id);
        }
        Pick { value: m.choice(), label: m.label.clone(), second: second.join(" · ") }
    };
    let mut first: Vec<Pick<Choice>> = Vec::new();
    if service == HEARTH {
        first.push(Pick { value: Choice::Default, label: DEFAULT_MODEL.into(), second: String::new() });
    }
    // Without a connection the chosen one still shows.
    if chosen.id().is_some_and(|id| !known.iter().chain(&rest).any(|m| m.id == id)) && chosen.service() == service {
        first.push(Pick { value: chosen.clone(), label: chosen.label().to_owned(), second: String::new() });
    }
    first.extend(known.iter().map(pick));
    (first, rest.iter().map(pick).collect())
}

/// Whether there is a model to choose for the service that is in use.
pub fn has_models(l: &Models, chosen: &Choice) -> bool {
    let service = chosen.service();
    chosen.id().is_some() || service != HEARTH || of(&l.models, &service).next().is_some()
}

/// What picking a service means: the choice, or `None` when one of its models has to be chosen.
pub fn picked(service: &str, l: &Models) -> Option<Choice> {
    if service == HEARTH {
        return Some(Choice::Default);
    }
    let mut all = of(&l.models, service);
    all.next().filter(|_| all.next().is_none()).map(Model::choice)
}

pub fn search<T: Clone>(all: &[Pick<T>], words: &str) -> Vec<Pick<T>> {
    let words = words.trim().to_lowercase();
    all.iter().filter(|p| p.label.to_lowercase().contains(&words) || p.second.to_lowercase().contains(&words)).cloned().collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn m(id: &str, label: &str, provider: &str, live: bool, transcribes: bool) -> Model {
        Model { id: id.into(), label: label.into(), provider: provider.into(), live, transcribes }
    }

    fn list() -> Models {
        Models {
            models: vec![
                m("house", "House", OWN_SERVER, true, false),
                m("x:a", "Scribe", "Example", false, true),
                m("x:b", "Scribe", "Example", false, true),
                m("y:c", "Quill", "Other box", false, true),
                m("z", "Nothing", "Idle", false, false),
            ],
            unknown: vec![m("w:d", "d", "My box", false, true)],
            unreachable: Vec::new(),
        }
    }

    #[test]
    fn a_list_is_read_with_careful_defaults() {
        let l = Models::from_json(
            &json!({"models": [{"id": "a"}, {"id": "a", "label": "twice"}, {"label": "no id"}, {"id": "b", "label": "B", "provider": "Example", "live": true}], "unknown": [{"id": "c", "transcribes": true}], "unreachable": ["Far", ""]}),
        );
        assert_eq!(l.models, [m("a", "a", "Other", false, false), m("b", "B", "Example", true, false)]);
        assert_eq!((l.unknown.len(), l.unreachable_line().as_deref()), (1, Some("Can’t reach Far right now.")));
        assert_eq!(Models::from_json(&json!({})), Models::default());
    }

    #[test]
    fn a_choice_is_kept_and_read_again() {
        for c in [Choice::Default, m("x:a", "Scribe", "Example", false, true).choice(), m("house", "House", OWN_SERVER, true, false).choice()] {
            assert_eq!(Choice::from_json(&c.to_json()), c);
        }
        assert_eq!(Choice::from_json(&json!({"id": "a"})), Choice::Model { id: "a".into(), label: "a".into(), provider: String::new(), live: true });
        let recorded = m("x:a", "Scribe", "Example", false, true).choice();
        assert_eq!((recorded.effective(false), recorded.effective(true)), (Choice::Default, recorded.clone()));
    }

    #[test]
    fn a_model_is_gone_only_when_its_provider_could_be_asked() {
        let c = m("x:old", "Old", "Example", true, false).choice();
        assert!(c.is_gone(&list()));
        assert_eq!(c.gone_line(), "Old is gone. Dictation uses Hearth’s default.");
        assert!(!c.is_gone(&Models { unreachable: vec!["Example".into()], ..list() }));
        assert!(c.is_gone(&Models { unreachable: vec!["Other box".into()], ..list() }));
        assert!(m("z", "Nothing", "Idle", true, false).choice().is_gone(&list()), "it is listed and can do nothing");
        assert!(!m("w:d", "d", "My box", false, true).choice().is_gone(&list()) && !Choice::Default.is_gone(&list()));
        assert!(m("x:a", "Scribe", "Example", true, false).choice().moved(&list()).is_some_and(|c| !c.is_live()));
        assert_eq!(m("house", "House", OWN_SERVER, true, false).choice().moved(&list()), None);
    }

    #[test]
    fn a_service_then_one_of_its_models() {
        let l = list();
        let names = |p: &[Pick<String>]| p.iter().map(|p| p.label.clone()).collect::<Vec<_>>();
        let (known, more) = services(&l, &Choice::Default);
        assert_eq!((names(&known), names(&more)), (vec!["Hearth".into(), "Example".into(), "Other box".into()], vec!["My box".to_owned()]));
        assert_eq!((picked("Hearth", &l), picked("Example", &l)), (Some(Choice::Default), None));
        assert_eq!(picked("Other box", &l).and_then(|c| c.id().map(str::to_owned)).as_deref(), Some("y:c"), "the only one is taken");
        let (known, _) = models(&l, "Hearth", &Choice::Default);
        assert_eq!(known.iter().map(|p| (p.label.as_str(), p.second.as_str())).collect::<Vec<_>>(), [("Default", ""), ("House", "Live")]);
        let (known, _) = models(&l, "Example", &Choice::Default);
        assert_eq!(known.iter().map(|p| p.second.as_str()).collect::<Vec<_>>(), ["x:a", "x:b"], "two alike show their id");
        assert_eq!(search(&known, "X:B ").len(), 1);
        // Nothing could be read: what was chosen is still there.
        let far = m("f", "Far", "Away", false, true).choice();
        assert_eq!(names(&services(&Models::default(), &far).0), ["Hearth", "Away"]);
        assert_eq!(models(&Models::default(), "Away", &far).0[0].value, far);
        assert!(has_models(&Models::default(), &far) && !has_models(&Models::default(), &Choice::Default));
    }
}
