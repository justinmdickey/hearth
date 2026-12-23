//! The server address as the person types it, tidied into one form.

use url::Url;

/// A normalised server address: `scheme://host[:port]`, nothing after it.
///
/// Made by [`ServerUrl::normalize`]. The address is never compiled in; it always comes from the person.
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct ServerUrl(String);

impl ServerUrl {
    /// Tidies what was typed. `None` when it cannot be an address.
    ///
    /// - blanks are trimmed; nothing typed is `None`
    /// - no scheme means `https://`
    /// - `wss://` becomes `https://`, `ws://` becomes `http://`
    /// - any other scheme is refused
    /// - a path, query or trailing slash is dropped
    pub fn normalize(input: &str) -> Option<ServerUrl> {
        let raw = input.trim();
        if raw.is_empty() || raw.chars().any(char::is_whitespace) {
            return None;
        }
        let lower = raw.to_ascii_lowercase();
        let with_scheme = if lower.starts_with("https://") || lower.starts_with("http://") {
            raw.to_owned()
        } else if lower.starts_with("wss://") {
            format!("https://{}", &raw[6..])
        } else if lower.starts_with("ws://") {
            format!("http://{}", &raw[5..])
        } else if raw.contains("://") {
            return None;
        } else {
            format!("https://{raw}")
        };
        let url = Url::parse(&with_scheme).ok()?;
        let host = url.host_str().filter(|h| !h.is_empty())?;
        let mut out = format!("{}://{}", url.scheme(), host);
        if let Some(port) = url.port() {
            out.push_str(&format!(":{port}"));
        }
        Some(ServerUrl(out))
    }

    /// The address as text, e.g. `https://hearth.example.com`.
    pub fn as_str(&self) -> &str {
        &self.0
    }

    /// The WebSocket address: `wss://…/ws` for https, `ws://…/ws` for http.
    pub fn ws_url(&self) -> String {
        let rest = self.0.strip_prefix("https://").map(|r| format!("wss://{r}"));
        let rest = rest.or_else(|| self.0.strip_prefix("http://").map(|r| format!("ws://{r}")));
        format!("{}/ws", rest.unwrap_or_else(|| self.0.clone()))
    }

    /// A REST address under this server: `path` starts with `/`.
    pub fn rest(&self, path: &str) -> String {
        format!("{}{}", self.0, path)
    }

    /// The host part, without scheme or port.
    pub fn host(&self) -> String {
        Url::parse(&self.0).ok().and_then(|u| u.host_str().map(str::to_owned)).unwrap_or_default()
    }

    /// True when the address is plain `http://` (no encryption).
    pub fn is_plain_http(&self) -> bool {
        self.0.starts_with("http://")
    }

    /// True when the host is this machine or a private network address, where plain http is acceptable.
    pub fn is_local(&self) -> bool {
        let host = self.host();
        if host == "localhost" || host.ends_with(".local") || host.ends_with(".localhost") {
            return true;
        }
        match host.trim_matches(|c| c == '[' || c == ']').parse::<std::net::IpAddr>() {
            Ok(std::net::IpAddr::V4(ip)) => ip.is_loopback() || ip.is_private() || ip.is_link_local(),
            Ok(std::net::IpAddr::V6(ip)) => ip.is_loopback() || (ip.segments()[0] & 0xfe00) == 0xfc00,
            Err(_) => !host.contains('.'),
        }
    }
}

impl std::fmt::Display for ServerUrl {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.0)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn n(s: &str) -> Option<String> {
        ServerUrl::normalize(s).map(|u| u.as_str().to_owned())
    }

    #[test]
    fn a_bare_host_gets_https() {
        assert_eq!(n("hearth.example.com").as_deref(), Some("https://hearth.example.com"));
        assert_eq!(n("  hearth.example.com:8443  ").as_deref(), Some("https://hearth.example.com:8443"));
    }

    #[test]
    fn socket_schemes_become_web_schemes() {
        assert_eq!(n("wss://hearth.example.com/ws").as_deref(), Some("https://hearth.example.com"));
        assert_eq!(n("ws://127.0.0.1:8787").as_deref(), Some("http://127.0.0.1:8787"));
        assert_eq!(n("HTTP://Hearth.Example.com/").as_deref(), Some("http://hearth.example.com"));
    }

    #[test]
    fn paths_and_queries_are_dropped() {
        assert_eq!(n("https://hearth.example.com/some/path?x=1").as_deref(), Some("https://hearth.example.com"));
    }

    #[test]
    fn nonsense_is_refused() {
        assert_eq!(n(""), None);
        assert_eq!(n("   "), None);
        assert_eq!(n("ftp://hearth.example.com"), None);
        assert_eq!(n("two words"), None);
        assert_eq!(n("https://"), None);
    }

    #[test]
    fn the_socket_address_follows_the_scheme() {
        let s = ServerUrl::normalize("hearth.example.com").unwrap();
        assert_eq!(s.ws_url(), "wss://hearth.example.com/ws");
        assert_eq!(s.host(), "hearth.example.com");
        assert!(!s.is_plain_http());
        let p = ServerUrl::normalize("http://127.0.0.1:9000").unwrap();
        assert_eq!(p.ws_url(), "ws://127.0.0.1:9000/ws");
        assert_eq!(p.rest("/api/chats"), "http://127.0.0.1:9000/api/chats");
        assert!(p.is_plain_http());
    }

    #[test]
    fn local_addresses_are_told_from_public_ones() {
        assert!(ServerUrl::normalize("http://127.0.0.1:1").unwrap().is_local());
        assert!(ServerUrl::normalize("http://localhost:1").unwrap().is_local());
        assert!(ServerUrl::normalize("http://shed.local").unwrap().is_local());
        assert!(ServerUrl::normalize("http://shed").unwrap().is_local());
        assert!(!ServerUrl::normalize("http://hearth.example.com").unwrap().is_local());
    }
}
