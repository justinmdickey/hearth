//! A page the assistant wrote. It is treated as hostile: this file says what it may load, what
//! stands before its own content, and when a link in it may ask to be opened.

/// Nothing from outside the page: only what is written in it, and `data:`.
pub const POLICY: &str =
    "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:; font-src data:; media-src data:; connect-src 'none'; form-action 'none'; base-uri 'none'; frame-src 'none'; object-src 'none'";

/// The same rule for the web engine's own filter, which stands behind the policy.
pub const FILTER: &str =
    r#"[{"trigger":{"url-filter":".*"},"action":{"type":"block"}},{"trigger":{"url-filter":"^data:"},"action":{"type":"ignore-previous-rules"}},{"trigger":{"url-filter":"^about:blank$"},"action":{"type":"ignore-previous-rules"}}]"#;

/// Hearth's colours, as CSS colours, which the page's own style may override.
#[derive(Debug, Clone, PartialEq)]
pub struct Colors {
    pub bg: String,
    pub surface: String,
    pub text: String,
    pub muted: String,
    pub accent: String,
    pub hairline: String,
}

/// The sheet under the page's own style.
pub fn css(c: &Colors) -> String {
    format!(":root{{--bg:{};--surface:{};--text:{};--muted:{};--accent:{};--hairline:{};--font:system-ui,sans-serif}}", c.bg, c.surface, c.text, c.muted, c.accent, c.hairline)
        + "*,*::before,*::after{box-sizing:border-box}html,body{margin:0;background:var(--bg);color:var(--text);font:16px/1.5 var(--font);overflow-x:hidden;max-width:100%}body{padding:12px 16px}"
        + "input[type=range],img,svg,canvas,table,pre{max-width:100%}a{color:var(--accent)}input,button,select,textarea{font:inherit;color:var(--text);background:var(--surface);border:1px solid var(--hairline);border-radius:8px;padding:8px}button{background:var(--accent);color:#000;border:0}"
}

/// The page with the policy first and the sheet after it, before anything of its own.
pub fn build(html: &str, c: &Colors) -> String {
    let head = format!(r#"<meta http-equiv="Content-Security-Policy" content="{POLICY}"><meta name="viewport" content="width=device-width,initial-scale=1"><style>{}</style>"#, css(c));
    // ASCII only, so that a place in it is the same place in the page.
    let lower = html.to_ascii_lowercase();
    if let Some(at) = lower.find("<head>").map(|i| i + 6) {
        return format!("{}{head}{}", &html[..at], &html[at..]);
    }
    let end = lower.find("<html").and_then(|h| lower[h..].find('>').map(|i| h + i + 1));
    match end {
        Some(at) => format!("{}<head>{head}</head>{}", &html[..at], &html[at..]),
        None => format!("<!doctype html><html><head>{head}</head><body>{html}</body></html>"),
    }
}

/// True only for what a page may load.
pub fn allowed(url: &str) -> bool {
    url.starts_with("data:") || url == "about:blank"
}

/// More than this after the "?" or "#", or an address this long overall, is called out: it can
/// carry data away.
const LONG_TAIL: usize = 200;
const LONG_ALL: usize = 500;

/// The site an http(s) address really goes to, the way a browser reads it: what follows the last
/// "@" of the part before the first "/", "?" or "#", without the port. None when there is none, or
/// when it holds anything that is not a plain host name: such an address is not offered at all.
pub fn host(url: &str) -> Option<String> {
    let starts = |s: &str| url.get(..s.len()).is_some_and(|u| u.eq_ignore_ascii_case(s)).then(|| &url[s.len()..]);
    let rest = starts("https://").or_else(|| starts("http://"))?;
    let authority = rest.split(['/', '?', '#', '\\']).next().unwrap_or_default();
    let host_port = authority.rsplit('@').next().unwrap_or_default();
    let host = if host_port.starts_with('[') { &host_port[..=host_port.find(']')?] } else { host_port.split(':').next().unwrap_or_default() };
    let host = host.to_lowercase();
    (!host.is_empty() && host.chars().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || ".-_[]:".contains(c))).then_some(host)
}

/// The line that calls out a long address.
pub fn long_note(url: &str) -> Option<String> {
    let all = url.chars().count();
    let tail = url.chars().position(|c| c == '?' || c == '#').map_or(0, |i| all - i - 1);
    (tail > LONG_TAIL || all > LONG_ALL).then(|| {
        let digits = all.to_string();
        let grouped: Vec<&str> = digits.as_bytes().rchunks(3).rev().map(|c| std::str::from_utf8(c).unwrap_or_default()).collect();
        format!("Long address · {} characters", grouped.join(","))
    })
}

/// Decides whether a page may raise "Open in browser?". It takes a real click, one question per
/// click: a page cannot raise it by itself, raise a second one behind the first, or raise it again
/// after Cancel without a new click. Times are in milliseconds.
#[derive(Debug, Default)]
pub struct LinkGate {
    armed: bool,
    open: bool,
    closed_at: Option<i64>,
}

/// As long as a page keeps the credit of one click, and longer.
pub const QUIET_MS: i64 = 6000;

impl LinkGate {
    /// The page was clicked.
    pub fn touched(&mut self) {
        self.armed = true;
    }

    /// True when the question may be shown for `url`; it then counts as open until `closed`.
    /// Only https leaves this app from a page.
    pub fn offer(&mut self, url: &str, gesture: bool, now: i64) -> bool {
        let https = url.get(..8).is_some_and(|s| s.eq_ignore_ascii_case("https://"));
        if !gesture || self.open || !https || host(url).is_none() {
            return false;
        }
        // A link pressed with the keyboard comes without a click: allowed, never soon after the
        // last question closed.
        if !self.armed && self.closed_at.is_some_and(|t| now - t < QUIET_MS) {
            return false;
        }
        self.armed = false;
        self.open = true;
        true
    }

    pub fn closed(&mut self, now: i64) {
        self.open = false;
        self.closed_at = Some(now);
    }
}

/// How tall a page stands in the chat: its own height between these, the rest is for "Open".
pub const TALL: (i32, i32) = (56, 480);
/// Before its height is known.
pub const TALL_FIRST: i32 = 320;

/// The height in the chat for what the page says of itself, which can be anything.
pub fn height(said: f64) -> i32 {
    if said.is_finite() {
        said.ceil().clamp(f64::from(TALL.0), f64::from(TALL.1)) as i32
    } else {
        TALL_FIRST
    }
}

/// Which pages run, by their distance from what is seen (0: on the screen). `running` first in a
/// tie, so that two pages at the same distance do not take turns.
pub fn runners(pages: &[(f64, bool)], most: usize, near: f64) -> Vec<bool> {
    let mut order: Vec<usize> = (0..pages.len()).filter(|&i| pages[i].0 <= near).collect();
    order.sort_by(|&a, &b| pages[a].0.total_cmp(&pages[b].0).then(pages[b].1.cmp(&pages[a].1)));
    let mut out = vec![false; pages.len()];
    order.into_iter().take(most).for_each(|i| out[i] = true);
    out
}

/// The phone's script that draws a diagram, out of its page: one source for both apps.
pub fn diagram_script(page: &str) -> Option<&str> {
    let from = page.rfind("<script>")? + "<script>".len();
    let to = page[from..].find("</script>")? + from;
    Some(&page[from..to])
}
