//! Which libraries are in the program, and under what terms. A library without a text, or with
//! terms that nobody looked at, stops the build.

use std::collections::{BTreeSet, HashMap, HashSet};
use std::fs;
use std::path::{Path, PathBuf};

use serde_json::{json, Value};

/// Terms this program can be handed on under. A new one is read by a person before it goes in here.
const KNOWN: [&str; 10] = ["MIT", "MIT-0", "Apache-2.0", "Apache-2.0 WITH LLVM-exception", "BSD-2-Clause", "BSD-3-Clause", "ISC", "Unicode-3.0", "Zlib", "MPL-2.0"];

/// Libraries that are published without their text: the text is in `app/licenses`.
const KEPT: [(&str, &str); 4] = [("webkit6", "webkit6-rs"), ("webkit6-sys", "webkit6-rs"), ("javascriptcore6", "webkit6-rs"), ("javascriptcore6-sys", "webkit6-rs")];

/// The shortest license there is has more than this many letters.
const SHORTEST: usize = 200;

/// Whether an SPDX expression can be met with the known terms: one side of an OR, both of an AND.
pub fn allowed(expression: &str) -> bool {
    let spaced = expression.replace('(', " ( ").replace(')', " ) ").replace('/', " OR ");
    let words: Vec<&str> = spaced.split_whitespace().collect();
    let mut at = 0;
    let fine = any(&words, &mut at);
    fine == Some(true) && at == words.len()
}

fn any(words: &[&str], at: &mut usize) -> Option<bool> {
    let mut fine = all(words, at)?;
    while words.get(*at) == Some(&"OR") {
        *at += 1;
        fine |= all(words, at)?;
    }
    Some(fine)
}

fn all(words: &[&str], at: &mut usize) -> Option<bool> {
    let mut fine = one(words, at)?;
    while words.get(*at) == Some(&"AND") {
        *at += 1;
        fine &= one(words, at)?;
    }
    Some(fine)
}

fn one(words: &[&str], at: &mut usize) -> Option<bool> {
    let word = *words.get(*at)?;
    *at += 1;
    if word == "(" {
        let fine = any(words, at)?;
        *at += 1;
        return (words.get(*at - 1) == Some(&")")).then_some(fine);
    }
    if words.get(*at) == Some(&"WITH") {
        let name = format!("{word} WITH {}", words.get(*at + 1)?);
        *at += 2;
        return Some(KNOWN.contains(&name.as_str()));
    }
    (!["OR", "AND", "WITH", ")"].contains(&word)).then(|| KNOWN.contains(&word))
}

/// A file with a license in it, by its name.
pub fn is_text(name: &str) -> bool {
    let name = name.to_lowercase();
    let begins = ["license", "licence", "copying", "copyright", "notice", "unlicense"].iter().any(|b| name.starts_with(b));
    begins && ![".rs", ".toml", ".html", ".json", ".py", ".sh"].iter().any(|e| name.ends_with(e))
}

/// The texts of a library, those of code it took over from others included.
fn texts(dir: &Path, deep: usize, found: &mut Vec<PathBuf>) {
    let mut inside: Vec<_> = fs::read_dir(dir).into_iter().flatten().flatten().collect();
    inside.sort_by_key(|f| f.file_name());
    for f in inside {
        let name = f.file_name().to_string_lossy().into_owned();
        match f.file_type() {
            Ok(t) if t.is_file() && is_text(&name) => found.push(f.path()),
            Ok(t) if t.is_dir() && deep > 0 && name != "target" => texts(&f.path(), deep - 1, found),
            _ => {}
        }
    }
}

/// `{libraries: [{name, version, license, source, texts: [place in texts]}], texts}`, or everything
/// that is wrong.
pub fn collect(metadata: &Value, programs: &[&str], kept: &Path) -> Result<Value, Vec<String>> {
    let list = |v: &Value| v.as_array().cloned().unwrap_or_default();
    let by_id = |v: &Value| -> HashMap<String, Value> { list(v).into_iter().map(|p| (p["id"].as_str().unwrap_or("").to_owned(), p)).collect() };
    let (packages, nodes) = (by_id(&metadata["packages"]), by_id(&metadata["resolve"]["nodes"]));
    let mut todo: Vec<String> = packages.iter().filter(|(_, p)| p["source"].is_null() && programs.contains(&p["name"].as_str().unwrap_or(""))).map(|(id, _)| id.clone()).collect();
    if todo.len() != programs.len() {
        return Err(vec![format!("not all of {programs:?} are in the workspace")]);
    }
    let mut seen = HashSet::new();
    let mut found = BTreeSet::new();
    while let Some(id) = todo.pop() {
        if !seen.insert(id.clone()) {
            continue;
        }
        let p = &packages[&id];
        if !p["source"].is_null() {
            found.insert((p["name"].as_str().unwrap_or("").to_owned(), p["version"].as_str().unwrap_or("").to_owned(), id.clone()));
        }
        // What only builds or tests the program is not in it.
        for d in list(&nodes[&id]["deps"]) {
            if list(&d["dep_kinds"]).iter().any(|k| k["kind"].is_null()) {
                todo.push(d["pkg"].as_str().unwrap_or("").to_owned());
            }
        }
    }

    let (mut libraries, mut all, mut faults) = (Vec::new(), Vec::<String>::new(), Vec::new());
    let mut place = |text: String| match all.iter().position(|t| *t == text) {
        Some(at) => at,
        None => {
            all.push(text);
            all.len() - 1
        }
    };
    for (name, version, id) in found {
        let p = &packages[&id];
        let license = p["license"].as_str().unwrap_or("");
        if !allowed(license) {
            faults.push(format!("{name} {version} is under “{license}”, which is not among the known licenses (app/licenses/find.rs)"));
        }
        let mut files = Vec::new();
        texts(Path::new(p["manifest_path"].as_str().unwrap_or("")).parent().unwrap_or(Path::new("")), 4, &mut files);
        if let (true, Some((_, file))) = (files.is_empty(), KEPT.iter().find(|k| k.0 == name)) {
            files.push(kept.join(file));
        }
        let (mut places, mut longest): (Vec<usize>, usize) = (Vec::new(), 0);
        for text in files.iter().filter_map(|f| fs::read(f).ok()).map(|t| String::from_utf8_lossy(&t).replace("\r\n", "\n").trim_matches('\n').to_owned()) {
            if text.trim().is_empty() {
                continue;
            }
            longest = longest.max(text.len());
            let at = place(text);
            if !places.contains(&at) {
                places.push(at);
            }
        }
        // A file that only names the terms is not their text.
        if longest < SHORTEST {
            faults.push(format!("{name} {version} comes without a license text: put it into app/licenses and name it in app/licenses/find.rs"));
        }
        let source = p["repository"].as_str().map_or_else(|| format!("https://crates.io/crates/{name}"), str::to_owned);
        libraries.push(json!({"name": name, "version": version, "license": license, "source": source, "texts": places}));
    }
    match fs::read_to_string(kept.join("rust-std")) {
        Ok(text) => libraries.push(json!({"name": "Rust standard library", "version": "", "license": "MIT OR Apache-2.0", "source": "https://github.com/rust-lang/rust", "texts": [place(text.trim().to_owned())]})),
        Err(e) => faults.push(format!("app/licenses/rust-std: {e}")),
    }
    if faults.is_empty() {
        Ok(json!({"libraries": libraries, "texts": all}))
    } else {
        Err(faults)
    }
}
