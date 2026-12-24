//! The phone's own cases (HonestApprovalsTest, ReplyExtrasTest, Release161Test) for a page the
//! assistant wrote, and what the desktop adds.

use hearth_core::rich_page::*;

fn gold() -> Colors {
    Colors { bg: "#000000".into(), surface: "#0E0E0F".into(), text: "#FFFFFF".into(), muted: "#AAAAAA".into(), accent: "#E9B949".into(), hairline: "#222222".into() }
}

#[test]
fn a_page_may_load_only_data_and_about_blank() {
    assert!(allowed("data:text/html;base64,AAAA") && allowed("about:blank"));
    for u in ["https://evil.example/x.js", "http://127.0.0.1/", "file:///etc/hosts", "content://x/y", "ftp://a", "javascript:alert(1)", "intent://x#Intent;end", "blob:https://a/b", "about:srcdoc", ""] {
        assert!(!allowed(u), "{u}");
    }
}

#[test]
fn the_policy_stands_before_the_pages_own_content() {
    let a = build("<!doctype html><html><head><title>x</title></head><body><script>1</script></body></html>", &gold());
    assert!(a.find("Content-Security-Policy").unwrap() < a.find("<title>").unwrap());
    for rule in ["connect-src 'none'", "default-src 'none'", "form-action 'none'", "frame-src 'none'", "object-src 'none'", "base-uri 'none'"] {
        assert!(POLICY.contains(rule), "{rule}");
    }
    assert!(a.contains("--accent:#E9B949") && a.contains("--bg:#000000"));
    let bare = build("<p>hello</p>", &gold());
    assert!(bare.starts_with("<!doctype html><html><head><meta http-equiv=\"Content-Security-Policy\"") && bare.contains("<p>hello</p>"));
    let no_head = build("<html lang=\"en\"><body>x</body></html>", &gold());
    assert!(no_head.find("Content-Security-Policy").unwrap() < no_head.find("<body>").unwrap() && no_head.starts_with("<html lang=\"en\"><head>"));
    // Letters that change length in lower case must not move the cut.
    assert!(build("İİ<HTML><HEAD><p>é</p>", &gold()).starts_with("İİ<HTML><HEAD><meta"));
}

#[test]
fn the_base_sheet_comes_before_the_pages_own() {
    let doc = build("<!doctype html><html><head><style>body{padding:0}</style></head><body><input type=range></body></html>", &gold());
    for s in ["width=device-width,initial-scale=1", "box-sizing:border-box", "overflow-x:hidden", "max-width:100%", "padding:12px 16px", "input[type=range],img,svg,canvas,table,pre{max-width:100%}"] {
        assert!(doc.contains(s), "{s}");
    }
    assert!(doc.find("box-sizing").unwrap() < doc.find("body{padding:0}").unwrap());
}

#[test]
fn the_site_shown_is_the_one_a_browser_would_open() {
    for (url, site) in [
        ("https://example.com/a?b=c", Some("example.com")),
        ("https://good.example@evil.example/x", Some("evil.example")),
        ("https://good.example:pw@evil.example:8443/x", Some("evil.example")),
        ("https://evil.example\\@good.example/", Some("evil.example")),
        ("HTTP://EXAMPLE.com", Some("example.com")),
        ("http://[2001:db8::1]:8080/x", Some("[2001:db8::1]")),
        ("intent://x#Intent;end", None),
        ("https:///nohost", None),
        ("https://exa mple.com/", None),
        ("javascript:alert(1)", None),
        ("https://[half", None),
        ("é", None),
    ] {
        assert_eq!(host(url).as_deref(), site, "{url}");
    }
}

#[test]
fn a_long_address_is_called_out() {
    assert_eq!(long_note("https://example.com/docs/page?id=42#top"), None);
    let leak = format!("https://ok-looking.example/a?{}&data={}", "x".repeat(200), "s".repeat(900));
    assert_eq!(long_note(&leak).unwrap(), "Long address · 1,135 characters");
    assert!(long_note(&format!("https://example.com/{}", "p/".repeat(300))).is_some());
}

#[test]
fn a_page_cannot_raise_the_question_by_itself() {
    let mut g = LinkGate::default();
    assert!(!g.offer("https://example.com/", false, 0), "no click");
    g.touched();
    assert!(!g.offer("https://example.com/", false, 0), "a click on the page is not enough without the gesture");
    for other in ["intent://x", "http://example.com/", "file:///etc/hosts", "mailto:a@example.com", "javascript:1"] {
        assert!(!g.offer(other, true, 0), "{other}");
    }
    assert!(g.offer("https://example.com/", true, 0));
}

#[test]
fn one_question_per_click_and_not_again_and_again() {
    let mut g = LinkGate::default();
    g.touched();
    assert!(g.offer("https://example.com/1", true, 0));
    assert!(!g.offer("https://example.com/2", true, 0), "a second one behind the first");
    g.closed(0);
    assert!(!g.offer("https://example.com/3", true, 500), "again right after Cancel, on the credit of the same click");
    assert!(!g.offer("https://example.com/4", true, 4500));
    g.touched();
    assert!(g.offer("https://example.com/5", true, 4500), "a new click asks again");
    g.closed(4500);
    assert!(g.offer("https://example.com/6", true, 4500 + QUIET_MS), "the keyboard follows a link without a click");
}

#[test]
fn a_page_says_its_height_but_does_not_decide_it() {
    assert_eq!([0.0, 200.2, 1e12, -5.0, f64::NAN, f64::INFINITY].map(height), [56, 201, 480, 56, TALL_FIRST, TALL_FIRST]);
}

#[test]
fn only_a_few_pages_run_and_the_nearest_first() {
    let far = [(900.0, true), (0.0, false), (0.0, true), (50.0, false), (200.0, true)];
    assert_eq!(runners(&far, 3, 600.0), [false, true, true, true, false]);
    assert_eq!(runners(&[(0.0, false), (0.0, true)], 1, 600.0), [false, true], "the one that runs goes on");
    assert_eq!(runners(&[(700.0, true)], 3, 600.0), [false]);
}

#[test]
fn the_phones_diagram_script_is_found_in_its_page() {
    let page = include_str!("../../../app/src/main/assets/mermaid/index.html");
    let script = diagram_script(page).unwrap();
    assert!(script.contains("async function renderDiagram(id, src, dark, fg)") && script.contains("Hearth.done(id") && !script.contains("</"));
    assert_eq!(diagram_script("nothing"), None);
}
