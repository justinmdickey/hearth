//! New chats against the pretend server: where they land, what goes along, what is cleaned up.

mod common;

use hearth_core::api::{Api, ApiError, ModelRef};
use hearth_core::ServerUrl;
use hearth_fakehost::{FakeHost, TOKEN};

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_chat_lands_where_it_was_asked_for_with_what_was_picked() {
    let host = FakeHost::start().await;
    let api = Api::new(ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned());
    let own = api.create_chat("personal", None, None, None).await.unwrap();
    assert_eq!(own.project_id, None);
    let all = api.models_for_profile("personal").await.unwrap();
    let other = all.iter().filter(|m| m.usable).map(|m| m.model_ref()).find(|m| own.model.as_ref().is_none_or(|o| !o.same(m))).unwrap();
    let moved = api.create_chat("personal", Some("proj-recipes"), Some(&other), Some("high")).await.unwrap();
    assert_eq!(moved.project_id.as_deref(), Some("proj-recipes"));
    assert!(moved.model.unwrap().same(&other));
    let nowhere = ModelRef { provider: "example".into(), id: "none".into(), name: String::new() };
    assert!(matches!(api.create_chat("personal", None, Some(&nowhere), None).await, Err(ApiError::Server { status: 400, .. })));

    // The empty one that was left goes; one with a message never does.
    let count = || async { api.project("proj-recipes").await.unwrap().chats.len() };
    let before = count().await;
    assert!(api.drop_empty_chat(&moved.id).await.unwrap());
    assert_eq!(count().await, before - 1);
    assert!(!api.drop_empty_chat("chat-shopping").await.unwrap());
    assert_eq!(count().await, before - 1);
    assert!(matches!(api.drop_empty_chat("chat-nowhere").await, Err(ApiError::Server { status: 404, .. })));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_deleted_chat_is_in_no_list_and_comes_back_whole() {
    let host = FakeHost::start().await;
    let api = Api::new(ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned());
    let find = || async { api.chats("personal").await.unwrap().into_iter().find(|c| c.id == "chat-lens") };
    api.change_chat("chat-lens", serde_json::json!({ "pinned": true })).await.unwrap();
    api.change_chat("chat-lens", serde_json::json!({ "title": "Which lens" })).await.unwrap();
    let was = find().await.unwrap();
    assert_eq!((was.title.as_str(), was.pinned), ("Which lens", true));
    api.delete_chat("chat-lens").await.unwrap();
    assert_eq!(find().await, None);
    let gone = api.deleted_chats("personal").await.unwrap();
    assert_eq!(gone.iter().map(|g| (g.chat.id.as_str(), g.chat.title.as_str(), g.at > 0)).collect::<Vec<_>>(), [("chat-lens", "Which lens", true)]);
    assert_eq!(api.deleted_chats("work").await.unwrap(), [], "each profile has its own");
    api.restore_chat("chat-lens").await.unwrap();
    assert_eq!(find().await, Some(was));
    assert_eq!(api.deleted_chats("personal").await.unwrap(), []);
}
