//! What the app remembers between runs, apart from the token (which lives in the keyring).

use std::collections::BTreeMap;
use std::path::PathBuf;

use hearth_core::aloud::Voice;
use serde_json::{json, Value};

/// What a notification is about, as Settings switches them.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum About {
    /// An answer is there, or a run failed.
    Reply,
    /// The assistant asks: an approval or a question.
    Approval,
    /// An automation's chat has something, or a reminder is due.
    Automation,
}

impl About {
    pub const ALL: [(About, &'static str); 3] = [(About::Reply, "Reply finished"), (About::Approval, "Approval needed"), (About::Automation, "Automation result")];

    fn key(self) -> &'static str {
        match self {
            About::Reply => "reply",
            About::Approval => "approval",
            About::Automation => "automation",
        }
    }
}

/// The saved settings. Unknown or missing values read as their defaults.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Settings {
    /// The server address, normalised. Empty before the first connection.
    pub server: String,
    /// `dark` (default), `light` or `system`.
    pub theme: String,
    /// The profile shown last. Empty = the server's active one.
    pub profile: String,
    /// The accent color's name (`style::ACCENTS`). Empty or unknown = Gold.
    pub accent: String,
    /// The accent each profile wears on this machine, by profile id. Absent = its automatic color.
    pub profile_accents: BTreeMap<String, String>,
    /// The size of the interface in percent (`ui::scale`). 0 = the default.
    pub size: u32,
    /// How wide the panel beside a chat was pulled. 0 = as it comes.
    pub panel: u32,
    /// How the Files page is sorted (`files::Sort`). Empty = newest first.
    pub files_sort: String,
    /// What each profile dictates with (`hearth_core::speech::Choice`).
    pub speech: BTreeMap<String, Value>,
    /// The notifications that were switched off (`About`). All are on at first.
    pub notes_off: Vec<String>,
    /// The models each profile used last (`hearth_core::models::key`).
    pub recent: BTreeMap<String, Vec<String>>,
    /// What reads aloud. Its key is in the keyring.
    pub aloud: Voice,
}

fn default_path() -> Option<PathBuf> {
    dirs::config_dir().map(|d| d.join("hearth").join("config.json"))
}

impl Settings {
    /// Reads the settings from the usual place.
    pub fn load() -> Settings {
        default_path().map(|p| Settings::load_from(&p)).unwrap_or_default()
    }

    /// Reads the settings from `path`; anything unreadable gives the defaults.
    pub fn load_from(path: &std::path::Path) -> Settings {
        let v: Value = std::fs::read_to_string(path).ok().and_then(|t| serde_json::from_str(&t).ok()).unwrap_or(Value::Null);
        let text = |k: &str| v.get(k).and_then(Value::as_str).unwrap_or("").to_owned();
        let number = |k: &str| v.get(k).and_then(Value::as_u64).and_then(|n| u32::try_from(n).ok()).unwrap_or(0);
        Settings {
            server: text("server"),
            theme: text("theme"),
            profile: text("profile"),
            accent: text("accent"),
            profile_accents: v.get("profile_accents").and_then(Value::as_object).into_iter().flatten().filter_map(|(k, v)| Some((k.clone(), v.as_str()?.to_owned()))).filter(|(_, v)| crate::style::accent_name(v) == v.as_str()).collect(),
            size: number("size"),
            panel: number("panel"),
            files_sort: text("files_sort"),
            speech: v.get("speech").and_then(Value::as_object).map(|m| m.clone().into_iter().collect()).unwrap_or_default(),
            notes_off: v.get("notes_off").and_then(Value::as_array).map(|a| a.iter().filter_map(Value::as_str).map(str::to_owned).collect()).unwrap_or_default(),
            recent: v.get("recent").and_then(Value::as_object).map(|m| m.iter().map(|(k, v)| (k.clone(), v.as_array().into_iter().flatten().filter_map(Value::as_str).map(str::to_owned).collect())).collect()).unwrap_or_default(),
            aloud: v.get("aloud").map(Voice::from_json).unwrap_or_default(),
        }
    }

    /// Writes the settings to the usual place. Failures are silent.
    pub fn save(&self) {
        if let Some(p) = default_path() {
            self.save_to(&p);
        }
    }

    /// Writes the settings to `path`.
    pub fn save_to(&self, path: &std::path::Path) {
        if let Some(dir) = path.parent() {
            let _ = std::fs::create_dir_all(dir);
        }
        let _ = std::fs::write(
            path,
            json!({"server": self.server, "theme": self.theme, "profile": self.profile, "accent": self.accent, "profile_accents": self.profile_accents, "size": self.size, "panel": self.panel, "files_sort": self.files_sort, "speech": self.speech, "notes_off": self.notes_off, "recent": self.recent, "aloud": self.aloud.to_json()})
                .to_string(),
        );
    }

    /// The color picked for [id], when one of the eight was picked; else none.
    pub fn profile_accent(&self, id: &str) -> Option<&str> {
        self.profile_accents.get(id).map(String::as_str).filter(|v| crate::style::accent_name(v) == *v)
    }

    /// The accent the app wears now: the active profile's picked color, else the app-wide one.
    pub fn effective_accent(&self) -> &str {
        self.profile_accent(&self.profile).unwrap_or(&self.accent)
    }

    /// Pick a color for a profile, or clear it with `None` to go back to the automatic one.
    pub fn set_profile_accent(&mut self, id: &str, accent: Option<&str>) {
        match accent {
            Some(v) if crate::style::accent_name(v) == *v => {
                self.profile_accents.insert(id.to_owned(), v.to_owned());
            }
            None => {
                self.profile_accents.remove(id);
            }
            _ => {}
        }
    }

    /// Whether notifications of this kind are wanted.
    pub fn wants(&self, about: About) -> bool {
        !self.notes_off.iter().any(|k| k == about.key())
    }

    pub fn want(&mut self, about: About, on: bool) {
        self.notes_off.retain(|k| k != about.key());
        if !on {
            self.notes_off.push(about.key().to_owned());
        }
    }

    /// The theme's name, with the default spelled out.
    pub fn theme_name(&self) -> &str {
        match self.theme.as_str() {
            "light" => "light",
            "system" => "system",
            _ => "dark",
        }
    }

    /// True when the app should be dark, given what the desktop prefers.
    pub fn dark(&self, system_dark: bool) -> bool {
        match self.theme.as_str() {
            "light" => false,
            "system" => system_dark,
            _ => true,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn settings_read_back_and_bad_files_give_defaults() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("deep").join("config.json");
        assert_eq!(Settings::load_from(&path), Settings::default());
        let s = Settings {
            recent: BTreeMap::from([("work".into(), vec!["p|m".into()])]),
            server: "https://hearth.example.com".into(),
            theme: "light".into(),
            profile: "work".into(),
            accent: "Teal".into(),
            profile_accents: BTreeMap::from([("work".into(), "Purple".into())]),
            size: 150,
            panel: 520,
            files_sort: "Size".into(),
            speech: [("work".to_owned(), json!({"id": "example:quill"}))].into(),
            notes_off: vec!["reply".into()],
            aloud: Voice { address: "https://speech.example.com".into(), model: "kokoro".into(), voice: "Ada".into(), keyed: true },
        };
        s.save_to(&path);
        assert_eq!(Settings::load_from(&path), s);
        std::fs::write(&path, "not json").unwrap();
        assert_eq!(Settings::load_from(&path), Settings::default());
    }

    #[test]
    fn profile_colors_are_kept_per_profile_and_can_go_back_to_the_default() {
        let mut s = Settings::default();
        assert_eq!(s.effective_accent(), "");
        s.accent = "Teal".into();
        s.profile = "work".into();
        s.set_profile_accent("work", Some("Purple"));
        s.set_profile_accent("homelab", Some("Blue"));
        assert_eq!(s.effective_accent(), "Purple");
        assert_eq!(s.profile_accent("homelab"), Some("Blue"));
        s.set_profile_accent("work", Some("not-a-color"));
        assert_eq!(s.profile_accent("work"), Some("Purple"));
        s.set_profile_accent("work", None);
        assert_eq!(s.profile_accent("work"), None);
        assert_eq!(s.effective_accent(), "Teal");
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("config.json");
        s.save_to(&path);
        assert_eq!(Settings::load_from(&path), s);
    }

    #[test]
    fn every_notification_is_on_until_it_is_switched_off() {
        let mut s = Settings::default();
        assert!(About::ALL.iter().all(|(a, _)| s.wants(*a)));
        s.want(About::Approval, false);
        s.want(About::Approval, false);
        assert!(!s.wants(About::Approval) && s.wants(About::Reply) && s.wants(About::Automation));
        s.want(About::Approval, true);
        assert_eq!(s, Settings::default());
    }

    #[test]
    fn dark_is_the_default_and_system_follows_the_desktop() {
        assert!(Settings::default().dark(false));
        assert!(!Settings { theme: "light".into(), ..Default::default() }.dark(true));
        let system = Settings { theme: "system".into(), ..Default::default() };
        assert!(system.dark(true) && !system.dark(false));
    }
}
