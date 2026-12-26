//! A chat's numbers against the pretend server: how full it is, its last run, the plan's limits
//! and the `/usage` panel.

mod common;

use common::*;
use hearth_core::api::Api;
use hearth_core::chat::Source;
use hearth_core::usage::{why, Full};
use hearth_fakehost::{FakeHost, TOKEN};
use serde_json::json;

async fn until_some<T>(what: &str, get: impl Fn() -> Option<T>) -> T {
    for _ in 0..200 {
        if let Some(it) = get() {
            return it;
        }
        tokio::time::sleep(std::time::Duration::from_millis(20)).await;
    }
    panic!("never came: {what}");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_chat_says_how_full_it_is_and_what_its_run_did() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-sourdough", None);
    let mut view = chat.view();
    let v = until(&mut view, "the numbers", |v| v.context.is_some()).await;
    let (before, last) = (v.context.clone().unwrap(), v.last_run);
    assert_eq!((before.full(), before.max, last), (Full::Calm, Some(262_144), None));
    chat.send("Tell me a long story");
    let v = until(&mut view, "the run", |v| v.running).await;
    assert_eq!(v.last_run, None);
    let v = until(&mut view, "its numbers", |v| !v.running && v.context.as_ref() != Some(&before)).await;
    assert!(v.context.as_ref().unwrap().tokens > before.tokens);
    if let Some(run) = v.last_run {
        assert!(run.tokens > 0 && run.tenths >= 10);
    }
    // Shrunk: nobody knows until the next answer.
    chat.compact("");
    let v = until(&mut view, "the numbers after it", |v| v.context.as_ref().is_some_and(|c| c.full() == Full::Unknown)).await;
    assert_eq!(v.context.as_ref().unwrap().line(), "Not known yet");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_run_of_some_seconds_has_its_speed() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-sourdough", None);
    let mut view = chat.view();
    until(&mut view, "the numbers", |v| v.context.is_some()).await;
    host.set_chunk_ms(200);
    assert_eq!(chat.speed(), None);
    chat.send("How is the dough?");
    until_some("the speed while it writes", || chat.speed()).await;
    let v = until(&mut view, "its speed", |v| v.last_run.is_some()).await;
    let run = v.last_run.unwrap();
    assert_eq!(chat.speed(), None);
    assert!(!v.running && run.tokens > 0 && run.tenths >= 10 && run.per_second >= 1);
    // The next one takes the line away at once.
    chat.send("Another one");
    until(&mut view, "the next run", |v| v.running && v.last_run.is_none()).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_speed_of_thinking_comes_from_the_server_and_draws_nothing() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-sourdough", None);
    let mut view = chat.view();
    until(&mut view, "the numbers", |v| v.context.is_some()).await;
    let event = |e: serde_json::Value| host.push_frame(json!({"v":1,"type":"pi.event","sessionId":"chat-sourdough","event":e}));
    let count = |ms: i64, per_second: i64| event(json!({"type":"message_progress","chars":20 + ms * per_second * 4 / 1000,"ms":ms}));
    event(json!({"type":"agent_start"}));
    event(json!({"type":"message_start","message":{"role":"assistant","timestamp":8,"content":[{"type":"thinking","thinking":"Flour."}]}}));
    until(&mut view, "the run", |v| v.running).await;
    (0..4).for_each(|i| count(i * 300, 50));
    until_some("the speed of the thinking", || chat.speed().filter(|n| *n == 50)).await;
    view.borrow_and_update();
    (4..20).for_each(|i| count(i * 300, 70));
    until_some("a faster one", || chat.speed().filter(|n| *n == 70)).await;
    assert!(!view.has_changed().unwrap());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_warning_of_the_plan_comes_at_once_and_with_the_numbers() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-sourdough", None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server && v.context.is_some()).await;
    host.set_limit("chat-sourdough", json!({"status":"allowed_warning","rateLimitType":"five_hour","utilization":0.9,"resetsAt":4_000_000_000i64}));
    let v = until(&mut view, "the warning", |v| v.limit.is_some()).await;
    assert!(v.limit.as_ref().unwrap().line(1_795_608_000_000, &|_| 0).unwrap().starts_with("5-hour limit 90% · resets "));
    // Opened again: it is part of the numbers.
    let again = open(&link, &host, "chat-sourdough", None);
    until(&mut again.view(), "the warning there too", |v| v.limit.is_some()).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_usage_panel_or_why_there_is_none() {
    let host = FakeHost::start().await;
    let api = Api::new(hearth_core::ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned());
    let p = api.usage_panel("personal", "chat-week", "Europe/Paris").await.unwrap();
    assert!(p.title == "Usage" && p.ui.is_some());
    assert_eq!(why(&api.usage_panel("personal", "nowhere", "Europe/Paris").await.unwrap_err()), "Usage isn't available for this chat");
    host.set_no_panels(true);
    assert_eq!(why(&api.usage_panel("personal", "chat-week", "Europe/Paris").await.unwrap_err()), "This server has no usage panel");
    let gone = Api::new(hearth_core::ServerUrl::normalize("http://127.0.0.1:9").unwrap(), TOKEN.to_owned());
    assert_eq!(why(&gone.usage_panel("personal", "chat-week", "Europe/Paris").await.unwrap_err()), "Offline");
}
