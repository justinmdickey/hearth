//! Controls against the pretend server: the switches, Home Assistant, and past answers.

mod common;

use hearth_core::api::Api;
use hearth_core::controls::Tool;
use hearth_core::ServerUrl;
use hearth_fakehost::{FakeHost, HOME_TOKEN, TOKEN};

fn api(host: &FakeHost) -> Api {
    Api::new(ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned())
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn one_switch_is_changed_and_the_others_stay() {
    let host = FakeHost::start().await;
    let api = api(&host);
    assert_eq!(api.access().await.unwrap().get(Tool::Shell.key()), Some(&true));
    let now = api.set_access(Tool::Shell.key(), false).await.unwrap();
    assert_eq!((now.get("shell"), now.get("web"), now.len()), (Some(&false), Some(&true), 5));
    assert!(!host.allows("shell") && host.allows("web") && !host.allows("homelab_admin"));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn home_assistant_is_connected_with_a_token_that_never_comes_back() {
    let host = FakeHost::start().await;
    let api = api(&host);
    assert!(!api.home().await.unwrap().connected);
    let wrong = api.connect_home("http://home.example.com:8123", "wrong").await.unwrap_err();
    assert!(wrong.plain().contains("token") && !wrong.plain().contains("wrong"), "{}", wrong.plain());
    let on = api.connect_home("http://home.example.com:8123", HOME_TOKEN).await.unwrap();
    assert_eq!((on.connected, on.url.as_str(), on.line().as_str()), (true, "http://home.example.com:8123", "Connected as Hearth"));
    assert!(!format!("{on:?}").contains(HOME_TOKEN));
    assert!(!api.disconnect_home().await.unwrap().connected);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_answers_leave_out_what_still_waits() {
    let host = FakeHost::start().await;
    let past = api(&host).answered("personal").await.unwrap();
    assert_eq!(past.iter().map(|a| a.result.as_str()).collect::<Vec<_>>(), ["allow", "deny", "timeout"]);
}
