//! A chat that changes engine: what it left can be read, and what the next one was given.
mod common;

use common::*;
use hearth_core::api::{Api, Switch};
use hearth_core::cache::Cache;
use hearth_core::chat::Source;
use hearth_core::transcript::Transcript;
use hearth_core::ServerUrl;
use hearth_fakehost::{FakeHost, TOKEN};

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_part_a_chat_left_can_be_read() {
    let host = FakeHost::start().await;
    host.split_chats();
    let dir = tempfile::tempdir().unwrap();
    let cache = Cache::at(dir.path());
    let link = link_to(&host, TOKEN);
    let api = Api::new(ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned());
    let hub = hub(&link, &host, &cache);
    let old = host.session_of("chat-week");
    let chat = hub.open(&old, "chat-week");
    let said = until(&mut chat.view(), "attached", |v| v.source == Source::Server && !v.items.is_empty()).await.items.len();
    assert!(api.chat_parts("chat-week").await.unwrap().handoffs.is_empty());

    let models = api.models_for_chat("chat-week").await.unwrap();
    let other = models.iter().find(|m| m.id == "kindle-code").unwrap();
    let Switch { chat: summary, moved, handoff } = api.set_chat_model("chat-week", &other.model_ref()).await.unwrap();
    assert!(moved && summary.switches == 1 && summary.session_id != old);
    let parts = api.chat_parts("chat-week").await.unwrap();
    assert_eq!(parts.current(&summary.session_id), handoff.as_ref());
    assert_eq!(parts.earlier(&summary.session_id), [old.as_str()]);

    hub.moved(&old, &summary.session_id, "chat-week").await;
    let now = hub.open(&summary.session_id, "chat-week");
    let view = until(&mut now.view(), "the new part", |v| v.source == Source::Server).await;
    assert!(view.items.is_empty(), "it begins empty");
    assert_eq!(Transcript::from_entries(hub.read(&old).await.unwrap()).shared_items().len(), said);

    // Without the server, as last saved here; and nothing at all for one never seen.
    link.shutdown();
    assert_eq!(hub.read("never-seen").await, None);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_own_model_answers_in_a_claude_chat_and_the_chat_stays_one() {
    let host = FakeHost::start().await;
    host.own_models();
    let dir = tempfile::tempdir().unwrap();
    let cache = Cache::at(dir.path());
    let link = link_to(&host, TOKEN);
    let api = Api::new(ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned());
    let hub = hub(&link, &host, &cache);
    let models = api.models_for_chat("chat-week").await.unwrap();
    let pick = |id: &str| models.iter().find(|m| m.id == id).unwrap().model_ref();
    let claude = api.set_chat_model("chat-week", &pick("kindle-code")).await.unwrap().chat;
    host.set_limit("chat-week", serde_json::json!({"status": "allowed_warning", "rateLimitType": "seven_day", "utilization": 0.92}));
    let chat = hub.open(&claude.session_id, "chat-week");
    chat.know_engine(&claude.engine);
    let mut seen = chat.view();
    until(&mut seen, "Claude and its plan", |v| v.source == Source::Server && v.limit.is_some() && !v.own).await;

    let Switch { chat: own, moved, handoff } = api.set_chat_model("chat-week", &pick("ember-large")).await.unwrap();
    assert_eq!((moved, handoff, own.engine.as_str(), &own.session_id), (false, None, "claude-code", &claude.session_id));
    chat.know_model(own.model.unwrap());
    until(&mut seen, "the own model, without the plan", |v| v.own && v.limit.is_none()).await;

    let Switch { chat: back, moved, .. } = api.set_chat_model("chat-week", &pick("kindle-code")).await.unwrap();
    assert_eq!((moved, back.session_id), (false, claude.session_id));
    chat.know_model(back.model.unwrap());
    until(&mut seen, "Claude again", |v| !v.own && v.limit.is_some()).await;
    link.shutdown();
}
