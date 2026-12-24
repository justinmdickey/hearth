//! "Clear" for messages that wait behind a run: they come back whole, and none gets lost.

mod common;

use common::*;
use hearth_core::chat::{Chat, ChatView, OutState, Source};
use hearth_core::pictures::Picture;
use hearth_fakehost::{FakeHost, TOKEN};
use std::sync::Arc;
use tokio::sync::watch;

fn waits(v: &ChatView) -> usize {
    v.outbox.iter().filter(|o| o.state == OutState::Waiting).count()
}

/// A run that goes on, with "First" (and a picture) and "Second" waiting behind it.
async fn two_wait(host: &FakeHost) -> (Chat, watch::Receiver<Arc<ChatView>>) {
    host.set_chunk_ms(60);
    let link = link_to(host, TOKEN);
    let chat = open(&link, host, "chat-week", None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;
    chat.send("Give me a long answer");
    until(&mut view, "a live answer", |v| v.items.iter().any(|i| i.live)).await;
    chat.send_with("First", vec![Picture::new("image/png", "QUJD")]);
    chat.send("Second");
    until(&mut view, "both wait", |v| waits(v) == 2).await;
    (chat, view)
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn cleared_messages_come_back_as_one_and_can_go_again() {
    let host = FakeHost::start().await;
    let (chat, mut view) = two_wait(&host).await;
    chat.clear_queue();
    let v = until(&mut view, "them back", |v| !v.returned.is_empty()).await;
    assert!(v.outbox.is_empty(), "nothing waits any more: {:?}", v.outbox);
    let back = v.returned[0].clone();
    assert_eq!((back.text.as_str(), back.images.len(), back.same), ("First\n\nSecond", 1, false));
    assert_eq!(back.each.iter().map(|m| (m.text.as_str(), m.images.len())).collect::<Vec<_>>(), [("First", 1), ("Second", 0)]);
    chat.took_back(back.serial);
    // Undo: each goes again as it was, under a new id.
    for m in back.each {
        assert!(chat.send_all(&m.text, m.images, m.files));
    }
    let v = until(&mut view, "both wait again", |v| waits(v) == 2).await;
    assert!(v.returned.is_empty());
    host.set_chunk_ms(1);
    chat.stop();
    let done = until(&mut view, "all ran", |v| !v.running && v.outbox.is_empty() && count(v, "U:Second") == 1).await;
    assert_eq!(count(&done, "U:Second"), 1);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_older_server_gives_words_and_the_picture_is_ours() {
    let host = FakeHost::start().await;
    host.old_queue();
    let (chat, mut view) = two_wait(&host).await;
    chat.clear_queue();
    let v = until(&mut view, "them back", |v| !v.returned.is_empty()).await;
    assert_eq!((v.returned[0].text.as_str(), v.returned[0].images.len()), ("First\n\nSecond", 1));
    assert!(v.outbox.is_empty());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn one_that_may_be_read_already_has_no_undo() {
    let host = FakeHost::start().await;
    let (chat, mut view) = two_wait(&host).await;
    chat.send("This one may be read");
    until(&mut view, "three wait", |v| waits(v) == 3).await;
    chat.clear_queue();
    let v = until(&mut view, "them back", |v| !v.returned.is_empty()).await;
    assert!(v.returned[0].text.ends_with("This one may be read"));
    assert!(v.returned[0].each.is_empty());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn when_the_answer_gets_lost_they_show_as_not_sent() {
    let host = FakeHost::start().await;
    let (chat, mut view) = two_wait(&host).await;
    host.mute_prompt_answers(true);
    chat.clear_queue();
    let v = until(&mut view, "a word about it", |v| v.notice.is_some()).await;
    assert_eq!(v.notice.as_deref(), Some("Couldn\u{2019}t clear the queue"));
    host.mute_prompt_answers(false);
    host.set_paused(false);
    let v = until(&mut view, "both as not sent", |v| v.outbox.iter().filter(|o| o.state == OutState::NotSent).count() == 2).await;
    assert_eq!(v.outbox.iter().map(|o| (o.text.as_str(), o.images.len())).collect::<Vec<_>>(), [("First", 1), ("Second", 0)]);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn nothing_to_clear_is_quiet() {
    let host = FakeHost::start().await;
    let (chat, mut view) = two_wait(&host).await;
    host.set_chunk_ms(1);
    chat.stop();
    until(&mut view, "all ran", |v| !v.running && v.outbox.is_empty() && count(v, "U:Second") == 1).await;
    chat.clear_queue();
    chat.set_effort("low");
    let v = until(&mut view, "the answer", |v| v.effort == "low").await;
    assert!(v.returned.is_empty() && v.notice.is_none());
}
