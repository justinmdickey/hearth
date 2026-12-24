License texts that the build cannot find by itself. `find.rs`, run by `build.rs`, reads the others out of
the libraries' own packages.

- `webkit6-rs`: the four WebKitGTK bindings are published without their text; this is the
  `LICENSE` of <https://gitlab.gnome.org/World/Rust/webkit6-rs>.
- `rust-std`: Rust's standard library, which is in every Rust program; `LICENSE-MIT` of
  <https://github.com/rust-lang/rust>.
