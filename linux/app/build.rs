//! Writes `licenses.json` for the Licenses page: every library in the program, with its texts.

#[path = "licenses/find.rs"]
mod licenses;

use std::path::PathBuf;
use std::process::Command;
use std::{env, fs};

fn main() {
    let app = PathBuf::from(env::var("CARGO_MANIFEST_DIR").unwrap());
    for f in ["build.rs", "licenses", "Cargo.toml", "../Cargo.lock", "../core/Cargo.toml", "../installer/Cargo.toml"] {
        println!("cargo::rerun-if-changed={f}");
    }
    let out = Command::new(env::var("CARGO").unwrap())
        .args(["metadata", "--locked", "--format-version", "1", "--filter-platform", &env::var("TARGET").unwrap(), "--manifest-path"])
        .arg(app.join("Cargo.toml"))
        .output()
        .expect("cargo metadata does not start");
    assert!(out.status.success(), "cargo metadata: {}", String::from_utf8_lossy(&out.stderr));
    let metadata = serde_json::from_slice(&out.stdout).expect("cargo metadata is no JSON");
    match licenses::collect(&metadata, &["hearth", "hearth-install"], &app.join("licenses")) {
        Ok(all) => fs::write(PathBuf::from(env::var("OUT_DIR").unwrap()).join("licenses.json"), all.to_string()).unwrap(),
        Err(faults) => {
            for f in faults {
                println!("cargo::error={f}");
            }
        }
    }
}
