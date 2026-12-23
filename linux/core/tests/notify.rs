//! Questions read and answered from outside their chat, as a notification does it.

mod common;

use common::*;
use hearth_core::api::ChatSummary;
use hearth_core::notify;
use hearth_fakehost::{FakeHost, TOKEN};

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_question_in_a_chat_that_is_not_open_is_read_and_denied() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let dir = tempfile::tempdir().unwrap();
    let cache = hearth_core::cache::Cache::at(dir.path());
    let hub = hub(&link, &host, &cache);
    link_until(&link, "online", |s| s.is_online()).await;
    let work = host.session_of("chat-work");
    host.ask("chat-work", "q-1", "Hearth wants to: run a command", "ls -la notes");

    let asked = hub.pending(&work).await.unwrap();
    assert_eq!(asked.len(), 1);
    let chat = ChatSummary { id: "chat-work".into(), profile: "work".into(), ..ChatSummary::default() };
    let note = notify::approval_note("work", &chat, &work, None, &asked[0]);
    assert!(note.allow, "a whole one-line shell command");
    assert_eq!(note.body, "ls -la notes");
    assert_eq!(notify::Note { body: "a <b> & c".into(), ..note.clone() }.for_desktop(), "a &lt;b&gt; &amp; c");
    assert_eq!(hub.running(), 0, "reading it opened no chat");

    hub.answer(&work, "q-1", false).await.unwrap();
    let answers = host.answers();
    assert_eq!(answers.len(), 1);
    assert_eq!((answers[0].0.as_str(), &answers[0].1["confirmed"]), ("q-1", &serde_json::json!(false)));
    // It is answered: nothing is pending, and a second press changes nothing.
    assert!(hub.pending(&work).await.unwrap().is_empty());
    assert!(hub.answer(&work, "q-1", true).await.is_err());
    assert_eq!(host.answers().len(), 1);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_open_chat_is_read_from_its_own_task_and_stays_attached() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let dir = tempfile::tempdir().unwrap();
    let cache = hearth_core::cache::Cache::at(dir.path());
    let hub = hub(&link, &host, &cache);
    let week = host.session_of("chat-week");
    let chat = hub.open(&week, "chat-week");
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == hearth_core::chat::Source::Server).await;
    let attaches = host.attach_log().len();

    host.ask_with("chat-week", serde_json::json!({"type":"extension_ui_request","id":"q-2","method":"confirm","title":"Hearth wants to: write a file","message":"notes.txt","truncated":false,"detailLength":9,"tool":"write"}));
    let asked = hub.pending(&week).await.unwrap();
    assert_eq!(asked.len(), 1);
    let summary = ChatSummary { id: "chat-week".into(), ..ChatSummary::default() };
    let note = notify::approval_note("personal", &summary, &week, None, &asked[0]);
    assert!(!note.allow, "not a shell command: Open and Deny only");
    assert_eq!(host.attach_log().len(), attaches, "no second attach for a chat that is open");

    hub.answer(&week, "q-2", true).await.unwrap();
    until(&mut view, "its question to be answered", |v| v.approvals.is_empty()).await;
    assert_eq!(host.answers().len(), 1);
    // Still attached: a message goes out as before.
    chat.send("hello");
    eventually("the open chat still works", || host.prompts_run().len() == 1).await;
}

// The chat asks already, so its status says nothing new when a second question comes.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_second_question_in_the_same_chat_is_waited_for_by_its_id() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let dir = tempfile::tempdir().unwrap();
    let cache = hearth_core::cache::Cache::at(dir.path());
    let hub = hub(&link, &host, &cache);
    let week = host.session_of("chat-week");
    let chat = hub.open(&week, "chat-week");
    until(&mut chat.view(), "attached", |v| v.source == hearth_core::chat::Source::Server).await;
    host.ask("chat-week", "q-1", "Hearth wants to: run a command", "ls notes");
    until(&mut chat.view(), "the first question", |v| v.approvals.len() == 1).await;
    host.ask("chat-week", "q-2", "Hearth wants to: run a command", "ls plans");
    let asked = hub.pending_with(&week, Some("q-2")).await.unwrap();
    assert_eq!(asked.iter().map(|a| a.id.as_str()).collect::<Vec<_>>(), vec!["q-1", "q-2"]);
}
