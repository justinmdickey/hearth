//! Measuring, not checking: a chat of 2,000 stored messages, then a long answer streaming in
//! as fast as the pretend server can send it. Run with
//! `cargo test -p hearth-core --test load -- --ignored --nocapture`.

mod common;

use std::time::Instant;

use common::*;
use hearth_core::chat::Source;
use hearth_fakehost::{FakeHost, TOKEN};

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
#[ignore]
async fn a_long_chat_and_a_long_answer() {
    let host = FakeHost::start().await;
    host.set_chunk_ms(0);
    host.add_long_chat(2000);
    let dir = tempfile::tempdir().unwrap();
    let cache = hearth_core::cache::Cache::at(dir.path().join("chats"));
    let link = link_to(&host, TOKEN);
    let began = Instant::now();
    let chat = open(&link, &host, "chat-long", Some(cache));
    let mut view = chat.view();
    let v = until(&mut view, "the long chat", |v| v.source == Source::Server && v.items.len() >= 2000).await;
    println!("load open: {} blocks in {:.0} ms", v.items.len(), began.elapsed().as_secs_f64() * 1000.0);

    let began = Instant::now();
    chat.send("Write me an essay");
    let mut views = 0u32;
    loop {
        tokio::time::timeout(std::time::Duration::from_secs(120), view.changed()).await.expect("the answer").unwrap();
        views += 1;
        let v = view.borrow_and_update().clone();
        if !v.running && v.outbox.is_empty() && v.items.len() > 2001 {
            break;
        }
    }
    println!("load stream: {:.0} ms, {views} views seen", began.elapsed().as_secs_f64() * 1000.0);
}
