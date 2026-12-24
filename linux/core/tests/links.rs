//! Links to older chats and search hits against the pretend server.

mod common;

use hearth_core::api::Api;
use hearth_core::links::chat_link;
use hearth_core::ServerUrl;
use hearth_fakehost::{FakeHost, TOKEN};

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_linked_chat_is_there_gone_or_in_another_profile() {
    let host = FakeHost::start().await;
    let api = Api::new(ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned());
    let link = chat_link("hearth://chat/chat-work/chat-work-e2").unwrap();
    let chat = api.chat(&link.chat).await.unwrap().expect("it is there");
    assert_eq!((chat.id.as_str(), chat.profile.as_str()), ("chat-work", "work"));
    assert!(!chat.session_id.is_empty());
    assert!(api.chat("chat-none").await.unwrap().is_none());
    api.delete_chat("chat-work").await.unwrap();
    assert!(api.chat("chat-work").await.unwrap().is_none(), "a deleted chat is gone");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_search_says_which_message_it_found() {
    let host = FakeHost::start().await;
    host.add_long_chat(60);
    let api = Api::new(ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned());
    let hits = api.search("personal", "Answer 41").await.unwrap();
    assert!(hits.iter().any(|h| h.chat_id == "chat-long" && h.message.as_deref() == Some("chat-long-e42")), "{hits:?}");
}
