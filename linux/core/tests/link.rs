//! The connection, against the pretend server.

mod common;

use common::*;
use hearth_core::api::{Api, ApiError};
use hearth_core::link::{Link, LinkOptions, LinkState, StopReason};
use hearth_core::wire::{Push, WireError};
use hearth_core::ServerUrl;
use hearth_fakehost::{FakeHost, TOKEN};
use serde_json::json;
use std::time::Duration;

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn it_connects_says_hello_and_gets_answers() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let state = link_until(&link, "online", LinkState::is_online).await;
    match state {
        LinkState::Online(hello) => assert_eq!(hello["features"]["chats"], json!(true)),
        other => panic!("{other:?}"),
    }
    let snapshot = link.request("sessions.attach", Some("s-chat-lens"), json!({})).await.unwrap();
    assert_eq!(snapshot["entries"].as_array().unwrap().len(), 2);
    assert_eq!(snapshot["replacedHistory"], json!(false));
    assert_eq!(host.hello_count(), 1);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_refusal_comes_back_as_the_servers_code() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    link_until(&link, "online", LinkState::is_online).await;
    let gone = link.request("sessions.attach", Some("no-such-chat"), json!({})).await;
    assert_eq!(gone, Err(WireError::Refused { code: "not_found".into(), message: "no such session".into() }));
    let early = link.request("pi.command", Some("s-chat-lens"), json!({"command": {"id": "c1", "type": "abort"}})).await;
    assert!(matches!(early, Err(WireError::Refused { ref code, .. }) if code == "not_attached"), "{early:?}");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_wrong_token_stops_the_retries_until_asked() {
    let host = FakeHost::start().await;
    let link = link_to(&host, "not-the-token");
    link_until(&link, "stopped", |s| *s == LinkState::Stopped(StopReason::Unauthorized)).await;
    tokio::time::sleep(std::time::Duration::from_millis(300)).await;
    assert_eq!(host.hello_count(), 0, "it must not keep knocking with a refused token");
    assert_eq!(*link.state().borrow(), LinkState::Stopped(StopReason::Unauthorized));
    assert_eq!(link.request("sessions.list", None, json!({})).await, Err(WireError::Offline));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_socket_closed_as_unauthorized_also_stops() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    link_until(&link, "online", LinkState::is_online).await;
    host.close_all(4401);
    link_until(&link, "stopped", |s| *s == LinkState::Stopped(StopReason::Unauthorized)).await;
    // Asking again connects again (the fake still accepts the token).
    link.retry();
    link_until(&link, "online again", LinkState::is_online).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn it_reconnects_by_itself_after_a_restart() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    link_until(&link, "online", LinkState::is_online).await;

    host.set_paused(true);
    host.close_all(1012);
    link_until(&link, "offline", |s| !s.is_online()).await;
    assert_eq!(link.request("sessions.list", None, json!({})).await, Err(WireError::Offline));
    tokio::time::sleep(std::time::Duration::from_millis(250)).await;
    assert!(!link.state().borrow().is_online(), "the server is still down");

    host.set_paused(false);
    link_until(&link, "online again", LinkState::is_online).await;
    assert_eq!(host.hello_count(), 2);
    assert!(link.request("sessions.list", None, json!({})).await.is_ok());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_request_in_flight_fails_when_the_connection_drops() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    link_until(&link, "online", LinkState::is_online).await;
    link.request("sessions.attach", Some("s-chat-lens"), json!({})).await.unwrap();
    host.set_silent_prompts(true);
    let l2 = link.clone();
    let waiting = tokio::spawn(async move { l2.command("s-chat-lens", json!({"id": "m-x", "type": "prompt", "message": "hello"}), std::time::Duration::from_secs(5)).await });
    tokio::time::sleep(std::time::Duration::from_millis(100)).await;
    host.close_all(1012);
    assert_eq!(waiting.await.unwrap(), Err(WireError::Offline));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_request_with_no_answer_times_out() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    link_until(&link, "online", LinkState::is_online).await;
    link.request("sessions.attach", Some("s-chat-lens"), json!({})).await.unwrap();
    host.set_silent_prompts(true);
    let r = link.command("s-chat-lens", json!({"id": "m-y", "type": "prompt", "message": "hello"}), std::time::Duration::from_millis(300)).await;
    assert_eq!(r, Err(WireError::Timeout));
    // The connection itself is fine.
    assert!(link.state().borrow().is_online());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn pushes_reach_subscribers() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    link_until(&link, "online", LinkState::is_online).await;
    let mut pushes = link.subscribe();
    link.request("sessions.attach", Some("s-chat-lens"), json!({})).await.unwrap();
    link.command("s-chat-lens", json!({"id": "m-1", "type": "prompt", "message": "hello"}), WAIT).await.unwrap();
    let mut saw_delta = false;
    let mut saw_settled = false;
    let mut saw_list_change = false;
    let end = tokio::time::Instant::now() + WAIT;
    while !(saw_settled && saw_list_change) {
        match tokio::time::timeout_at(end, pushes.recv()).await.expect("the run should settle").unwrap() {
            Push::Event { session, event } => {
                assert_eq!(session, "s-chat-lens");
                saw_delta |= event["type"] == "message_update";
                saw_settled |= event["type"] == "agent_settled";
            }
            Push::ChatsChanged(_) => saw_list_change = true,
            _ => {}
        }
    }
    assert!(saw_delta);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_rest_calls_list_chats_and_check_the_token() {
    let host = FakeHost::start().await;
    let server = ServerUrl::normalize(&host.url()).unwrap();
    let api = Api::new(server.clone(), TOKEN.to_owned());
    assert!(api.check().await.is_ok());
    let chats = api.chats("personal").await.unwrap();
    assert_eq!(chats.len(), 7);
    assert!(chats.iter().all(|c| c.profile == "personal"));
    assert!(chats.iter().any(|c| c.title == "Sourdough timings"));
    assert_eq!(api.chats("").await.unwrap().len(), 8);
    let (profiles, active) = api.profiles().await.unwrap();
    assert_eq!(profiles.len(), 2);
    assert_eq!(active, "personal");
    assert_eq!(profiles.iter().map(|p| (p.template.as_str(), p.accent())).collect::<Vec<_>>(), [("personal", None), ("work", Some("Blue"))]);
    let new = api.create_chat("work", None, None, None).await.unwrap();
    assert_eq!(new.profile, "work");
    assert_eq!(new.display_title(), "New chat");

    let wrong = Api::new(server, "not-the-token".to_owned());
    assert_eq!(wrong.check().await, Err(ApiError::Unauthorized));
    let nowhere = Api::new(ServerUrl::normalize("http://127.0.0.1:9").unwrap(), TOKEN.to_owned());
    assert_eq!(nowhere.check().await, Err(ApiError::Unreachable));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn search_finds_titles_and_messages_of_one_profile() {
    let host = FakeHost::start().await;
    let api = Api::new(ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned());
    let hits = api.search("personal", "LENS").await.unwrap();
    assert!(hits.len() >= 2, "the title and at least one message: {hits:?}");
    assert!(hits[0].title_match && hits[0].chat_id == "chat-lens");
    assert_eq!(hits[0].snippet_markup(), "Camera <b>lens</b> research");
    assert!(hits.iter().any(|h| !h.title_match && h.snippet_markup().contains("<b>lens</b>")));
    assert!(api.search("work", "lens").await.unwrap().is_empty(), "another profile's chats are not searched");
    assert!(api.search("personal", "zzzz").await.unwrap().is_empty());
}

// Review finding 14: a server that takes the hello and drops again (restarting in a loop) is
// asked less and less often; only a connection that lasted makes the wait small again.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_flapping_server_is_asked_less_often_until_a_connection_lasts() {
    let host = FakeHost::start().await;
    let options = LinkOptions { backoff_base_ms: 40, backoff_max_ms: 5_000, stable_after: Duration::from_millis(400), ..fast() };
    let link = Link::start(&tokio::runtime::Handle::current(), ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned(), options);
    let flap_for = |ms: u64| {
        let (link, host) = (link.clone(), &host);
        async move {
            let end = tokio::time::Instant::now() + Duration::from_millis(ms);
            while tokio::time::Instant::now() < end {
                if link.state().borrow().is_online() {
                    host.close_all(1012);
                }
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
        }
    };
    flap_for(1_300).await;
    // Waits of 40, 80, 160, 320, 640 ms fit in that time; a wait that started over each time
    // would have fitted thirty connections.
    let flapping = host.connects();
    assert!((3..=8).contains(&flapping), "{flapping} connections while flapping");

    // It stays up long enough to count as good: the next drop is followed by a quick return.
    link_until(&link, "online", LinkState::is_online).await;
    tokio::time::sleep(Duration::from_millis(600)).await;
    let before = host.connects();
    host.close_all(1012);
    let began = tokio::time::Instant::now();
    common::eventually("the quick return", || host.connects() > before).await;
    assert!(began.elapsed() < Duration::from_millis(400), "returned after {:?}", began.elapsed());
}
