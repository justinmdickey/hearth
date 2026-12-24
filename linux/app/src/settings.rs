//! What the app remembers between runs, apart from the token (which lives in the keyring).

use std::collections::BTreeMap;
use std::path::PathBuf;

use hearth_core::aloud::Voice;
use serde_json::{json, Value};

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
    /// The size of the interface in percent (`ui::scale`). 0 = the default.
    pub size: u32,
    /// How wide the panel beside a chat was pulled. 0 = as it comes.
    pub panel: u32,
    /// How the Files page is sorted (`files::Sort`). Empty = newest first.
    pub files_sort: String,
    /// What each profile dictates with (`hearth_core::speech::Choice`).
    pub speech: BTreeMap<String, Value>,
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
            size: number("size"),
            panel: number("panel"),
            files_sort: text("files_sort"),
            speech: v.get("speech").and_then(Value::as_object).map(|m| m.clone().into_iter().collect()).unwrap_or_default(),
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
            json!({"server": self.server, "theme": self.theme, "profile": self.profile, "accent": self.accent, "size": self.size, "panel": self.panel, "files_sort": self.files_sort, "speech": self.speech, "aloud": self.aloud.to_json()})
                .to_string(),
        );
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
            server: "https://hearth.example.com".into(),
            theme: "light".into(),
            profile: "work".into(),
            accent: "Teal".into(),
            size: 150,
            panel: 520,
            files_sort: "Size".into(),
            speech: [("work".to_owned(), json!({"id": "example:quill"}))].into(),
            aloud: Voice { address: "https://speech.example.com".into(), model: "kokoro".into(), voice: "Ada".into(), keyed: true },
        };
        s.save_to(&path);
        assert_eq!(Settings::load_from(&path), s);
        std::fs::write(&path, "not json").unwrap();
        assert_eq!(Settings::load_from(&path), Settings::default());
    }

    #[test]
    fn dark_is_the_default_and_system_follows_the_desktop() {
        assert!(Settings::default().dark(false));
        assert!(!Settings { theme: "light".into(), ..Default::default() }.dark(true));
        let system = Settings { theme: "system".into(), ..Default::default() };
        assert!(system.dark(true) && !system.dark(false));
    }
}
