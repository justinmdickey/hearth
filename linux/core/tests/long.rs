//! A long chat arrives whole, however much its pictures weigh.

mod common;

use common::*;
use hearth_core::chat::Source;
use hearth_fakehost::{FakeHost, TOKEN};

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_chat_with_many_pictures_arrives() {
    let host = FakeHost::start().await;
    // About 20 MB in one message.
    host.add_mixed_chat(500);
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-long", None);
    let v = until(&mut chat.view(), "the whole chat", |v| v.source == Source::Server && v.items.len() >= 500).await;
    assert_eq!(v.items.len(), 500);
}
