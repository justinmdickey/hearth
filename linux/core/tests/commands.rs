//! "/" against the pretend server: the list of a chat, and a chat that is shrunk.

mod common;

use common::*;
use hearth_core::api::Api;
use hearth_core::chat::Source;
use hearth_core::commands::{builtin, Run};
use hearth_core::transcript::Block;
use hearth_fakehost::{FakeHost, TOKEN};

fn api(host: &FakeHost) -> Api {
    Api::new(hearth_core::ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned())
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_chat_has_the_commands_of_its_engine() {
    let host = FakeHost::start().await;
    let api = api(&host);
    let all = api.commands_for_chat("personal", "chat-week").await.unwrap();
    assert_eq!(all.iter().map(|c| c.run).collect::<Vec<_>>(), [Run::Model, Run::Usage, Run::Context, Run::Compact, Run::New]);
    let models = api.models_for_chat("chat-week").await.unwrap();
    api.set_chat_model("chat-week", &models[4].model_ref()).await.unwrap();
    let all = api.commands_for_chat("personal", "chat-week").await.unwrap();
    assert_eq!((all.len(), all[8].name.as_str(), all[8].run), (11, "garden-plan", Run::Prompt));
    // A server from before the list.
    host.set_no_commands(true);
    assert_eq!(api.commands_for_chat("personal", "chat-week").await.unwrap(), builtin());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_chat_is_shrunk_and_says_so_where_it_happened() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-sourdough", None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;
    chat.compact("  the times ");
    let v = until(&mut view, "it is going on", |v| v.compacting).await;
    assert!(v.running, "Stop makes sense meanwhile");
    let v = until(&mut view, "it is over", |v| !v.compacting).await;
    assert!(!v.running);
    assert_eq!((lines(&v).len(), lines(&v).last().unwrap().as_str()), (3, "C:48210"));
    assert!(matches!(&v.items[2].block, Block::Compacted { summary, .. } if summary.starts_with("The person bakes")));
    assert_eq!(v.notice, None);
    chat.compact("");
    until(&mut view, "a second mark", |v| lines(v).len() == 4).await;
    assert_eq!(host.compacted(), [Some("the times".to_owned()), None]);
    // What is said after it stands below it.
    chat.send("And now?");
    let v = until(&mut view, "an answer", |v| v.items.len() == 6 && !v.running).await;
    assert_eq!(lines(&v)[4], "U:And now?");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_chat_that_cannot_be_shrunk_says_why() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-sourdough", None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;
    chat.compact("fail");
    let v = until(&mut view, "the reason", |v| v.notice.is_some()).await;
    assert_eq!((v.notice.as_deref(), v.compacting, v.running, lines(&v).len()), (Some("The model did not answer"), false, false, 2));
    let new = api(&host).create_chat("personal", None, None, None).await.unwrap();
    let chat = open(&link, &host, &new.id, None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;
    chat.compact("");
    let v = until(&mut view, "the reason", |v| v.notice.is_some()).await;
    assert_eq!(v.notice.as_deref(), Some("Nothing to compact yet"));
}
