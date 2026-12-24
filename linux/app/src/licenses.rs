//! What is in the program besides our own code, with every license text. The list of the Rust
//! libraries is made by the build (`licenses/find.rs`).

use std::sync::OnceLock;

use hearth_core::json::JsonExt;
use serde_json::Value;

#[cfg(test)]
#[path = "../licenses/find.rs"]
mod made;

pub struct Library {
    pub name: String,
    pub version: String,
    pub license: String,
    pub source: String,
    pub texts: Vec<String>,
}

/// Hearth and Mermaid first, then the Rust libraries by name.
pub fn all() -> &'static [Library] {
    static ALL: OnceLock<Vec<Library>> = OnceLock::new();
    ALL.get_or_init(|| {
        let own = |name: &str, source: &str, text: &str| Library { name: name.into(), version: String::new(), license: "MIT".into(), source: source.into(), texts: vec![text.trim().into()] };
        let mut all = vec![own("Hearth", hearth_core::update::SOURCE_PAGE, include_str!("../../../LICENSE")), own("Mermaid", "https://github.com/mermaid-js/mermaid", include_str!("../../../app/src/main/assets/mermaid/LICENSE.txt"))];
        let made: Value = serde_json::from_str(include_str!(concat!(env!("OUT_DIR"), "/licenses.json"))).unwrap_or_default();
        let list = |v: &Value| v.as_array().cloned().unwrap_or_default();
        for l in list(&made["libraries"]) {
            let text = |k: &str| l.str_at(k).unwrap_or("").to_owned();
            let texts = list(&l["texts"]).iter().filter_map(|at| made["texts"][at.as_u64()? as usize].as_str().map(str::to_owned)).collect();
            all.push(Library { name: text("name"), version: text("version"), license: text("license"), source: text("source"), texts });
        }
        all
    })
}

/// Everything as one text, for the package (`hearth --licenses`).
pub fn plain() -> String {
    let mut out = String::new();
    for l in all() {
        let line = "=".repeat(72);
        out += &format!("{line}\n{} {}\n{}\n{}\n{line}\n\n", l.name, l.version, l.license, l.source);
        for t in &l.texts {
            out += &format!("{t}\n\n");
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn every_library_has_its_text() {
        let all = all();
        assert!(all.len() > 100, "{}", all.len());
        for l in all {
            assert!(l.texts.iter().any(|t| t.len() > 200) && l.source.starts_with("https://") && !l.license.is_empty(), "{} {}", l.name, l.version);
        }
        for name in ["Hearth", "Mermaid", "gtk4", "webkit6", "tokio", "ring", "Rust standard library"] {
            assert!(all.iter().any(|l| l.name == name), "{name}");
        }
        // What only tests the program is not in it.
        assert!(!all.iter().any(|l| l.name == "pretty_assertions" || l.name == "axum"));
        assert!(plain().contains("Permission is hereby granted"));
    }

    #[test]
    fn terms_are_read_as_written() {
        for good in ["MIT", "MIT OR Apache-2.0", "MIT/Apache-2.0", "GPL-3.0 OR MIT", "(MIT OR GPL-3.0) AND ISC", "Apache-2.0 WITH LLVM-exception"] {
            assert!(made::allowed(good), "{good}");
        }
        for bad in ["", "GPL-3.0", "MIT AND GPL-3.0", "(MIT", "MIT Apache-2.0", "MIT OR", "GPL-2.0 WITH Classpath-exception-2.0"] {
            assert!(!made::allowed(bad), "{bad}");
        }
        assert!(made::is_text("LICENSE-MIT") && made::is_text("COPYING") && !made::is_text("license.rs") && !made::is_text("README.md"));
    }

    #[test]
    fn a_library_without_a_text_or_with_other_terms_stops_the_build() {
        let dir = tempfile::tempdir().unwrap();
        let long = "Do as you like. ".repeat(20);
        for (name, text) in [("good", Some(&long)), ("bare", None), ("odd", Some(&long)), ("points", Some(&"MIT".to_owned()))] {
            std::fs::create_dir(dir.path().join(name)).unwrap();
            if let Some(text) = text {
                std::fs::write(dir.path().join(name).join("LICENSE"), text).unwrap();
            }
        }
        std::fs::write(dir.path().join("rust-std"), "Rust's text").unwrap();
        let package = |name: &str, source: Value, license: &str| json!({"id": name, "name": name, "version": "1.0.0", "source": source, "license": license, "repository": null, "manifest_path": dir.path().join(name).join("Cargo.toml")});
        let with = |deps: &[(&str, Value)]| {
            let deps: Vec<Value> = deps.iter().map(|(n, kind)| json!({"pkg": n, "dep_kinds": [{"kind": kind}]})).collect();
            json!({"packages": [package("app", Value::Null, "MIT"), package("good", json!("registry"), "MIT"), package("bare", json!("registry"), "MIT"), package("odd", json!("registry"), "Paid-1.0"), package("points", json!("registry"), "MIT")],
                "resolve": {"nodes": [{"id": "app", "deps": deps}, {"id": "good", "deps": []}, {"id": "bare", "deps": []}, {"id": "odd", "deps": []}, {"id": "points", "deps": []}]}})
        };
        let made = |m: Value| made::collect(&m, &["app"], dir.path());
        let fine = made(with(&[("good", Value::Null), ("bare", json!("dev")), ("odd", json!("build"))])).unwrap();
        assert_eq!((fine["libraries"].as_array().unwrap().len(), fine["texts"][0].as_str()), (2, Some(long.as_str())));
        let faults = made(with(&[("good", Value::Null), ("bare", Value::Null), ("odd", Value::Null), ("points", Value::Null)])).unwrap_err();
        assert_eq!(faults.len(), 3, "{faults:?}");
        assert!(faults[0].starts_with("bare 1.0.0 comes without") && faults[1].starts_with("odd 1.0.0 is under “Paid-1.0”") && faults[2].starts_with("points 1.0.0 comes without"));
        assert!(made::collect(&with(&[]), &["other"], dir.path()).is_err());
    }
}
