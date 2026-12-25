//! A `ui` block is trimmed, never refused, for length, count and depth. This pass runs on the
//! tree as the model wrote it, before `rich_ui` checks it. The server and the phone run the same
//! pass (`hearth-ui-trim.ts`, `UiTrim.kt`); `app/src/test/resources/fixtures/ui-parity.json`
//! holds the limits and the cases all three must read alike, and `tests/rich_parity.rs` fails
//! when a limit here differs from that file.
//!
//! Cut: words that are shown (titles, labels, cells). Never cut: what an answer is made of
//! (choice options, form fields), addresses, file paths and what a button sends. A part that
//! breaks a rule there falls back to its words ([`fallback_text`]) while the rest is drawn.

use serde_json::{json, Map, Value};

pub const VERSION: usize = 2;
/// Said in `hello` (`capabilities.features`): this app reads version 2 of the block (formulas, drawings, lanes, marks, timers).
pub const FEATURE: &str = "ui2";
pub const CHARS: usize = 12_000;
pub const TITLE: usize = 80;
pub const NODES: usize = 80;
pub const DEPTH: usize = 6;
pub const CHILDREN: usize = 12;
pub const FORM_CHILDREN: usize = 16;
pub const FORMS: usize = 3;
pub const TABS: usize = 8;
pub const TAB_TITLE: usize = 24;
pub const FALLBACK: usize = 600;
pub const MORE: &str = "More";

type Table = &'static [(&'static str, &'static [(&'static str, usize)])];

/// Per node type: where shown words are, and how long they may be. `a[]` is every item of the list `a`.
pub const WORDS: Table = &[
    ("card", &[("title", 100)]),
    ("section", &[("title", 100)]),
    ("text", &[("text", 600)]),
    ("stat", &[("label", 40), ("value", 30), ("unit", 40), ("delta", 30)]),
    ("meter", &[("label", 80), ("unit", 40)]),
    ("notice", &[("title", 100), ("text", 300)]),
    ("tags", &[("items[]", 40)]),
    ("pairs", &[("items[].label", 40), ("items[].value", 120), ("total.label", 40), ("total.value", 120)]),
    ("list", &[("items[]", 160), ("items[].text", 160), ("items[].detail", 200)]),
    ("sources", &[("items[].title", 100), ("items[].note", 160)]),
    ("image", &[("alt", 120), ("caption", 120)]),
    ("chart", &[("title", 100), ("unit", 40), ("labels[]", 30), ("series[].name", 60)]),
    ("table", &[("title", 100), ("columns[]", 60), ("rows[][]", 80), ("rows[][].text", 80)]),
    ("timeline", &[("title", 80), ("events[].when", 30), ("events[].title", 80), ("events[].detail", 200)]),
    ("board", &[("title", 80), ("footer", 160), ("rows[].title", 80), ("rows[].detail", 200), ("rows[].version", 40)]),
    ("choices", &[("prompt", 200)]),
    ("button", &[("label", 40)]),
    ("form", &[("title", 80), ("submit", 30)]),
    ("field", &[("label", 60), ("placeholder", 60)]),
    ("slider", &[("label", 60), ("unit", 40)]),
    ("pick", &[("label", 60), ("unit", 40)]),
    ("toggle", &[("label", 60)]),
    ("timer", &[("label", 60)]),
    ("draw", &[("caption", 120), ("alt", 200), ("shapes[].text", 60), ("shapes[].label", 60)]),
    ("lanes", &[("title", 80), ("labels[]", 20), ("rows[].label", 30), ("rows[].items[].label", 40)]),
];

/// Per node type: lists that are shown, and how many items of each are kept.
pub const LISTS: Table = &[
    ("tags", &[("items", 40)]),
    ("pairs", &[("items", 40)]),
    ("list", &[("items", 40)]),
    ("sources", &[("items", 8)]),
    ("chart", &[("labels", 40), ("series", 6)]),
    ("table", &[("columns", 8), ("rows", 60)]),
    ("timeline", &[("events", 20)]),
    ("board", &[("rows", 12)]),
    ("pick", &[("options", 8)]),
    ("draw", &[("shapes", 60)]),
    ("lanes", &[("labels", 31), ("rows", 12)]),
];

/// The words of a part that cannot be drawn, in this order: its own, then those of what it holds.
pub const FALLBACK_WORDS: &[&str] = &["when", "title", "label", "prompt", "text", "value", "unit", "detail", "note", "caption", "alt", "footer"];
pub const FALLBACK_LISTS: &[&str] = &["items", "options", "columns", "rows", "events", "total", "children", "tabs", "content", "shapes"];

pub const KNOWN: &[&str] = &[
    "stack", "grid", "card", "section", "tabs", "text", "stat", "meter", "notice", "tags", "pairs", "list", "sources", "image", "chart", "table", "timeline", "board", "map", "weather", "audio", "device", "choices", "field", "button",
    "form", "slider", "pick", "toggle", "timer", "draw", "lanes",
];
const BOXES: &[&str] = &["stack", "grid", "card", "section", "form"];
// Named here and not written into each `get`: the contract test (fakehost) takes a name in a `get` for one read off the wire.
const LABELS: &str = "labels";
const COLUMNS: &str = "columns";
const CHILDREN_KEY: &str = "children";
const TABS_KEY: &str = "tabs";

/// The limits as the shared file writes them, for the test that compares the two.
pub fn spec() -> Value {
    let table = |t: Table| Value::Object(t.iter().map(|(k, v)| ((*k).to_owned(), json!(v.iter().map(|(p, n)| json!([p, n])).collect::<Vec<_>>()))).collect());
    json!({
        "version": VERSION, "chars": CHARS, "title": TITLE, "nodes": NODES, "depth": DEPTH, "children": CHILDREN, "formChildren": FORM_CHILDREN, "forms": FORMS,
        "tabs": TABS, "tabTitle": TAB_TITLE, "fallback": FALLBACK, "more": MORE, "words": table(WORDS), "lists": table(LISTS),
        "fallbackWords": FALLBACK_WORDS, "fallbackLists": FALLBACK_LISTS,
    })
}

fn row(t: Table, kind: &str) -> &'static [(&'static str, usize)] {
    t.iter().find(|(k, _)| *k == kind).map_or(&[], |(_, v)| *v)
}

/// The name a part is counted under: its type when the app knows it, else `unknown` (never what the model wrote).
pub fn kind(v: &Value) -> &'static str {
    if v.is_string() {
        return "text";
    }
    let t = match v.get("type").and_then(Value::as_str) {
        Some("gauge" | "progress") => "meter",
        Some("metric") => "stat",
        Some(t) => t,
        None => return "unknown",
    };
    KNOWN.iter().find(|k| **k == t).copied().unwrap_or("unknown")
}

/// At most `max` UTF-16 units: the first `max - 1`, never half of a pair, then an ellipsis. Short enough: as it was.
pub fn cut(s: &str, max: usize) -> String {
    let units: Vec<u16> = s.trim().encode_utf16().collect();
    if units.len() <= max {
        return s.to_owned();
    }
    let mut end = max - 1;
    if (0xD800..=0xDBFF).contains(&units[end - 1]) {
        end -= 1;
    }
    format!("{}…", String::from_utf16_lossy(&units[..end]).trim_end())
}

/// A number as every app writes it: whole numbers plainly, others with up to six places.
pub(crate) fn number_words(d: f64) -> String {
    if !d.is_finite() {
        return String::new();
    }
    if d.fract() == 0.0 && d.abs() < 1e15 {
        return format!("{}", d as i64);
    }
    let s = format!("{d:.6}");
    let s = s.trim_end_matches('0').trim_end_matches('.');
    if s == "-0" {
        "0".to_owned()
    } else {
        s.to_owned()
    }
}

fn scalar(v: &Value) -> bool {
    v.is_string() || v.is_number()
}
fn scalar_words(v: Option<&Value>) -> String {
    match v {
        Some(Value::String(s)) => s.trim().to_owned(),
        Some(Value::Number(n)) => n.as_f64().map(number_words).unwrap_or_default(),
        _ => String::new(),
    }
}

fn gather(v: &Value, out: &mut Vec<String>, depth: usize) {
    if depth > 12 || out.len() > 200 {
        return;
    }
    if scalar(v) {
        let t = scalar_words(Some(v));
        if !t.is_empty() {
            out.push(t);
        }
        return;
    }
    if let Some(list) = v.as_array() {
        if !list.is_empty() && list.iter().all(|x| !x.is_array() && !x.is_object()) {
            let line = list.iter().map(|x| scalar_words(Some(x))).filter(|t| !t.is_empty()).collect::<Vec<_>>().join(" · ");
            if !line.is_empty() {
                out.push(line);
            }
            return;
        }
        list.iter().for_each(|x| gather(x, out, depth + 1));
        return;
    }
    let Some(o) = v.as_object() else { return };
    let own: Vec<String> = FALLBACK_WORDS
        .iter()
        .map(|k| match scalar_words(o.get(*k)) {
            // A figure that counts down is the moment it counts to.
            t if t.is_empty() && *k == "value" => o.get("until").and_then(Value::as_str).and_then(crate::rich_time::words).unwrap_or_default(),
            t => t,
        })
        .filter(|t| !t.is_empty())
        .collect();
    if !own.is_empty() {
        out.push(own.join(" · "));
    }
    for k in FALLBACK_LISTS {
        if let Some(x) = o.get(*k).filter(|x| x.is_array() || x.is_object()) {
            gather(x, out, depth + 1);
        }
    }
}

/// The words of a part that cannot be drawn, one paragraph for each thing in it; empty when it has none.
pub fn fallback_text(v: &Value) -> String {
    let mut out = Vec::new();
    gather(v, &mut out, 0);
    cut(&out.join("\n\n"), FALLBACK)
}

/// The part as words, or `None` when it has none.
pub fn fallback_node(v: &Value) -> Option<Value> {
    let text = fallback_text(v);
    (!text.is_empty()).then(|| json!({ "type": "text", "text": text }))
}

fn segments(path: &str) -> Vec<&str> {
    let mut out = Vec::new();
    for p in path.split('.') {
        let key = p.trim_end_matches("[]");
        out.push(key);
        out.extend(std::iter::repeat_n("[]", (p.len() - key.len()) / 2));
    }
    out
}

/// `f` on every string at `path` (`a`, `a[]`, `a[][]`, `a[].b`, `a.b`); everything else stays as it was.
fn map_path(v: &mut Value, path: &[&str], f: &mut dyn FnMut(&str) -> String) {
    let Some((head, rest)) = path.split_first() else {
        if let Value::String(s) = v {
            *s = f(s);
        }
        return;
    };
    if *head == "[]" {
        if let Value::Array(list) = v {
            list.iter_mut().for_each(|x| map_path(x, rest, f));
        }
    } else if let Some(x) = v.as_object_mut().and_then(|o| o.get_mut(*head)) {
        map_path(x, rest, f);
    }
}

struct Trim {
    trims: Vec<String>,
    nodes: usize,
    forms: usize,
    full: bool,
}

impl Trim {
    fn kids(&mut self, list: &[Value], max: usize, kind: &str, depth: usize) -> Vec<Value> {
        if list.len() > max {
            self.trims.push(format!("{kind}:count"));
        }
        let mut out = Vec::new();
        for c in list.iter().take(max) {
            if self.full {
                break;
            }
            out.extend(self.node(c, depth + 1));
        }
        out
    }

    /// `None`: left out.
    fn node(&mut self, v: &Value, depth: usize) -> Option<Value> {
        self.nodes += 1;
        if self.nodes > NODES {
            if !self.full {
                self.trims.push("layout:nodes".to_owned());
            }
            self.full = true;
            return None;
        }
        if let Value::String(s) = v {
            let c = cut(s, 600);
            if c != *s {
                self.trims.push("text:length".to_owned());
            }
            return Some(Value::String(c));
        }
        if !v.is_object() {
            return Some(v.clone());
        }
        let kind = kind(v);
        if depth > DEPTH {
            if kind == "text" {
                return Some(v.clone()); // words may lie one level below the last
            }
            self.trims.push(format!("{kind}:depth"));
            return fallback_node(v);
        }
        if kind == "form" {
            self.forms += 1;
            if self.forms > FORMS {
                self.trims.push("form:forms".to_owned());
                return fallback_node(v);
            }
        }
        if kind == "unknown" {
            return Some(v.clone());
        }
        let mut out = v.clone();
        let mut shorter = false;
        for (path, max) in row(WORDS, kind) {
            map_path(&mut out, &segments(path), &mut |s: &str| {
                // Words that follow a value keep their formula whole.
                let c = cut(s, if crate::rich_pieces::has_formula(s) { (*max).max(460) } else { *max });
                shorter |= c != s;
                c
            });
        }
        if shorter {
            self.trims.push(format!("{kind}:length"));
        }
        let o = out.as_object_mut()?;
        let mut fewer = false;
        for (key, max) in row(LISTS, kind) {
            if let Some(Value::Array(a)) = o.get_mut(*key) {
                fewer |= a.len() > *max;
                a.truncate(*max);
            }
        }
        if kind == "chart" && fewer {
            // A series keeps one value for each label that is left.
            if let Some(n) = o.get(LABELS).and_then(Value::as_array).map(Vec::len) {
                for s in o.get_mut("series").and_then(Value::as_array_mut).into_iter().flatten() {
                    if let Some(Value::Array(values)) = s.as_object_mut().and_then(|s| s.get_mut("values")) {
                        values.truncate(n);
                    }
                }
            }
        }
        // Only when columns were cut: a row that is longer than an uncut heading is read by the reader, not cut here.
        if kind == "table" && v.get(COLUMNS).and_then(Value::as_array).map(Vec::len) > o.get(COLUMNS).and_then(Value::as_array).map(Vec::len) {
            if let Some(n) = o.get(COLUMNS).and_then(Value::as_array).map(Vec::len) {
                for r in o.get_mut("rows").and_then(Value::as_array_mut).into_iter().flatten() {
                    if let Value::Array(cells) = r {
                        cells.truncate(n);
                    }
                }
            }
        }
        if fewer {
            self.trims.push(format!("{kind}:count"));
        }
        if BOXES.contains(&kind) {
            if let Some(Value::Array(before)) = o.get(CHILDREN_KEY) {
                let after = self.kids(before, if kind == "form" { FORM_CHILDREN } else { CHILDREN }, kind, depth);
                if !before.is_empty() && after.is_empty() {
                    return None;
                }
                o.insert("children".to_owned(), Value::Array(after));
            }
        }
        if kind == "tabs" {
            if let Some(Value::Array(written)) = o.get(TABS_KEY) {
                let mut tabs: Vec<Value> = written.clone();
                if tabs.len() > TABS {
                    // The tabs past the limit become sections of one last tab.
                    let rest: Vec<Value> = tabs
                        .split_off(TABS - 1)
                        .into_iter()
                        .filter(|t| t.get(CHILDREN_KEY).is_some_and(Value::is_array) && t.is_object())
                        .map(|t| {
                            let title = t.get("title").and_then(Value::as_str).filter(|s| !s.trim().is_empty()).unwrap_or(MORE);
                            json!({ "type": "section", "title": title, "children": t["children"] })
                        })
                        .collect();
                    tabs.push(json!({ "title": MORE, "children": rest }));
                    self.trims.push("tabs:tabs".to_owned());
                }
                let mut kept = Vec::new();
                for mut tab in tabs {
                    let Some(t) = tab.as_object_mut() else {
                        kept.push(tab);
                        continue;
                    };
                    if let Some(Value::String(title)) = t.get_mut("title") {
                        let c = cut(title, TAB_TITLE);
                        if c != *title {
                            *title = c;
                            self.trims.push("tabs:length".to_owned());
                        }
                    }
                    if let Some(Value::Array(before)) = t.get(CHILDREN_KEY) {
                        if self.full {
                            continue;
                        }
                        let after = self.kids(before, CHILDREN, "tabs", depth);
                        if !before.is_empty() && after.is_empty() {
                            continue;
                        }
                        t.insert("children".to_owned(), Value::Array(after));
                    }
                    kept.push(tab);
                }
                if kept.is_empty() {
                    return None;
                }
                o.insert("tabs".to_owned(), Value::Array(kept));
            }
        }
        Some(out)
    }
}

/// The tree with everything over a limit cut back, and each cut named as `type:reason` (reasons:
/// `length`, `count`, `tabs`, `depth`, `nodes`, `forms`), never what was written. What it does
/// not understand it leaves alone. `None`: nothing is left.
pub fn trim(tree: &Value) -> (Option<Value>, Vec<String>) {
    let mut t = Trim { trims: Vec::new(), nodes: 0, forms: 0, full: false };
    let out = t.node(tree, 1);
    (out, t.trims)
}

/// A map with these entries, for the callers that build a node by hand.
pub fn text_node(text: &str) -> Map<String, Value> {
    Map::from_iter([("type".to_owned(), "text".into()), ("text".to_owned(), text.into())])
}
