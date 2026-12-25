//! The connectors of a profile, against the pretend server.

use hearth_core::api::Api;
use hearth_core::cache::Cache;
use hearth_core::connectors::{Fix, Page, State};
use hearth_core::ServerUrl;
use hearth_fakehost::{FakeHost, TOKEN};
use serde_json::json;

fn api(host: &FakeHost) -> Api {
    Api::new(ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned())
}

async fn load(api: &Api, p: &mut Page, profile: &str, refresh: bool) {
    let asked = p.load();
    p.loaded(asked, api.connectors(profile, refresh).await);
}

#[tokio::test]
async fn each_switch_and_permission_reaches_the_server_as_it_was_meant() {
    let host = FakeHost::start().await;
    let api = api(&host);
    let mut p = Page::default();
    load(&api, &mut p, "personal", false).await;
    assert_eq!(host.asked_claude(), 0, "looking does not ask Claude");
    load(&api, &mut p, "personal", true).await;
    assert_eq!(host.asked_claude(), 1);
    assert!(p.used() && p.new_on() == Some(false));

    assert!(p.switch("Example_Notes", true));
    assert!(p.switched("Example_Notes", api.set_connector("personal", "Example_Notes", true).await), "from the next message");
    assert!(p.switch("Example_Notes", false));
    assert!(!p.switched("Example_Notes", api.set_connector("personal", "Example_Notes", false).await), "off counts at once");

    // Back to the default, which is off: a choice that said on is gone, and the default counts again.
    assert!(p.follow("Example_Chat"));
    assert!(!p.switched("Example_Chat", api.follow_default("personal", "Example_Chat").await));
    assert_eq!((p.one("Example_Chat").unwrap().on, p.one("Example_Chat").unwrap().follows_default), (false, Some(true)));

    let asked = p.load();
    p.opened("Example_Mail", asked, api.connector("personal", "Example_Mail").await);
    let tools = |p: &Page| p.one("Example_Mail").unwrap().tools.clone().unwrap();
    assert_eq!(tools(&p).iter().filter(|t| t.chooses()).map(|t| t.name.clone()).collect::<Vec<_>>(), ["create_draft", "send_message"]);
    assert!(p.begin("Example_Mail"));
    p.always_set("Example_Mail", api.set_tool_always("personal", "Example_Mail", "send_message", true).await);
    assert!(tools(&p).iter().any(|t| t.name == "send_message" && t.always));
    assert_eq!(host.always(), [("personal".to_owned(), "Example_Mail".to_owned(), "send_message".to_owned())]);
    p.begin("Example_Mail");
    p.always_set("Example_Mail", api.set_tool_always("personal", "Example_Mail", "send_message", false).await);
    assert!(host.always().is_empty());

    let asked = p.set_new(true).unwrap();
    assert!(p.new_set(asked, api.set_new_connectors("personal", true).await));
    let on = |p: &Page, id: &str| p.list.as_ref().unwrap().connectors.iter().any(|c| c.id == id && c.on);
    assert!(on(&p, "Example_Drive") && on(&p, "Example_Chat") && !on(&p, "Example_Notes"), "one switched by hand stays");

    assert!(p.set_used(false) && p.used_set(api.use_connectors("personal", false).await));
    load(&api, &mut p, "personal", false).await;
    p.use_settled();
    assert_eq!(p.list.as_ref().unwrap().empty().1, Fix::TurnOn);
    let sent: Vec<_> = host.connector_calls().into_iter().map(|(m, path, body)| (format!("{m} {path}"), body)).collect();
    let as_meant = [
        ("PATCH Example_Notes", json!({"on": true})),
        ("PATCH Example_Notes", json!({"on": false})),
        ("PATCH Example_Chat", json!({"followsDefault": true})),
        ("PUT Example_Mail/always", json!({"tool": "send_message", "allow": true})),
        ("PUT Example_Mail/always", json!({"tool": "send_message", "allow": false})),
        ("PATCH ", json!({"newConnectors": "on"})),
        ("PATCH access", json!({"accountConnectors": false})),
    ];
    assert_eq!(sent, as_meant.map(|(p, b)| (p.to_owned(), b)));
}

#[tokio::test]
async fn a_sign_in_a_refusal_and_another_profile() {
    let host = FakeHost::start().await;
    let api = api(&host);
    let mut p = Page::default();
    load(&api, &mut p, "personal", false).await;
    let id = "Example_Calendar";
    assert!(p.one(id).unwrap().waits());
    p.switch(id, true);
    p.switched(id, api.set_connector("personal", id, true).await);
    assert_eq!(p.one(id).unwrap().state, State::NeedsSignIn);
    p.begin(id);
    assert!(p.sign_in(id, api.sign_in_connector("personal", id).await).is_some_and(|u| u.starts_with("https://claude.ai/")));
    p.begin(id);
    assert_eq!(p.checked(id, api.check_connector("personal", id).await).as_deref(), Some("Example Calendar is ready, with 2 tools."));
    host.sign_in_leads_to("https://claude.ai.example.com/");
    p.begin("Example_Drive");
    assert_eq!(p.sign_in("Example_Drive", api.sign_in_connector("personal", "Example_Drive").await), None);

    host.fail_connector();
    p.switch(id, false);
    p.switched(id, api.set_connector("personal", id, false).await);
    assert_eq!((p.is_on(p.one(id).unwrap()), p.problem.as_deref()), (true, Some("Claude is busy. Try again soon.")));

    let mut other = Page::default();
    load(&api, &mut other, "work", false).await;
    assert!(other.list.as_ref().unwrap().connectors.iter().all(|c| !c.on), "each profile has its own");
    host.no_connectors(Some(("not_signed_in", "Sign in to Claude on the server.")));
    load(&api, &mut other, "work", false).await;
    assert_eq!(other.list.as_ref().unwrap().empty().0, "Sign in to Claude on the server.");

    // The copy on this computer, one for each profile.
    let dir = std::env::temp_dir().join(format!("hearth-connectors-{}", std::process::id()));
    let cache = Cache::at(&dir);
    cache.save_connectors(&host.url(), "personal", &p.to_json().unwrap());
    assert!(cache.load_connectors(&host.url(), "work").is_none());
    let mut again = Page::default();
    again.saved(&cache.load_connectors(&host.url(), "personal").unwrap());
    assert!(again.one(id).unwrap().tools.is_some() && !again.live);
    cache.clear();
    assert!(cache.load_connectors(&host.url(), "personal").is_none(), "gone with everything that was saved");
    let _ = std::fs::remove_dir(&dir);
}
