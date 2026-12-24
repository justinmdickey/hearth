//! One open chat, against the pretend server: open, stream, send, Stop, approve, catch up.

mod common;

use std::time::Duration;

use common::*;
use hearth_core::cache::Cache;
use hearth_core::chat::{Answer, ChatOptions, OutState, Source};
use hearth_core::draft::{merge_returned, retract_returned};
use hearth_core::link::LinkState;
use hearth_core::transcript::{Block, Ending, Status, StepState};
use hearth_fakehost::{FakeHost, TOKEN};

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn opening_a_chat_shows_its_history() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-sourdough", None);
    let mut view = chat.view();
    let v = until(&mut view, "the server's copy", |v| v.source == Source::Server).await;
    assert_eq!(lines(&v).len(), 2);
    assert!(lines(&v)[0].starts_with("U:My kitchen is cold"));
    assert_eq!(v.status, Status::Idle);
    assert!(!v.running);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_message_is_sent_streamed_and_stored_once() {
    let host = FakeHost::start().await;
    host.set_chunk_ms(20);
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-week", None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;

    chat.send("What about Tuesday?");
    // While it streams there is a live block that grows.
    let live = until(&mut view, "a live answer", |v| v.items.iter().any(|i| i.live)).await;
    assert!(live.running);
    assert_eq!(count(&live, "U:What about Tuesday?"), 1);

    let done = until(&mut view, "the run to settle", |v| !v.running && v.outbox.is_empty() && v.items.len() == 4).await;
    assert_eq!(count(&done, "U:What about Tuesday?"), 1, "the message is shown once");
    let last = done.items.last().unwrap();
    assert!(!last.live);
    match &last.block {
        Block::Text { text, ending } => {
            assert!(text.contains("What about Tuesday?") && text.contains("**one bold word**"), "{text}");
            assert_eq!(*ending, Ending::End);
        }
        other => panic!("{other:?}"),
    }
    assert_eq!(host.prompts_run().len(), 1);
    assert!(host.prompts_run()[0].1.starts_with("m-"));
    // Nothing more arrives that would double a block.
    tokio::time::sleep(Duration::from_millis(200)).await;
    assert_eq!(view.borrow().items.len(), 4);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn stop_ends_the_run_and_says_stopped() {
    let host = FakeHost::start().await;
    host.set_chunk_ms(30);
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-week", None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;

    chat.send("Give me a long answer");
    until(&mut view, "a live answer", |v| v.items.iter().any(|i| i.live)).await;
    chat.stop();
    let v = until(&mut view, "the run to stop", |v| !v.running && v.items.iter().all(|i| !i.live) && v.items.len() == 4).await;
    match &v.items.last().unwrap().block {
        Block::Text { text, ending } => {
            assert_eq!(*ending, Ending::Stopped);
            assert!(text.len() < 40 * 56, "it stopped early");
        }
        other => panic!("{other:?}"),
    }
    assert_eq!(v.notice, None);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_message_sent_during_a_run_waits_and_then_runs_once() {
    let host = FakeHost::start().await;
    host.set_chunk_ms(20);
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-week", None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;

    chat.send("Give me a long answer");
    until(&mut view, "a live answer", |v| v.items.iter().any(|i| i.live)).await;
    chat.send("And then a short one");
    let waiting = until(&mut view, "the second message to wait", |v| v.outbox.iter().any(|o| o.state == OutState::Waiting)).await;
    assert_eq!(count(&waiting, "U:And then a short one"), 0, "a waiting message is not in the conversation yet");
    assert!(waiting.queued_elsewhere.is_empty(), "our own waiting message is not listed a second time");

    // Stop keeps the waiting message: the server sends it on as the next turn.
    chat.stop();
    let v = until(&mut view, "both turns to finish", |v| !v.running && v.outbox.is_empty() && v.items.len() == 6).await;
    assert_eq!(count(&v, "U:And then a short one"), 1);
    let ids: Vec<String> = host.prompts_run().into_iter().map(|p| p.1).collect();
    assert_eq!(ids.len(), 2);
    assert_ne!(ids[0], ids[1]);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_refused_message_comes_back_for_the_box_and_keeps_its_id() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-week", None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;

    host.refuse_next_prompts(1);
    chat.send("Book the dentist");
    let v = until(&mut view, "the message to come back", |v| !v.returned.is_empty()).await;
    let returned = v.returned[0].text.clone();
    assert_eq!(returned, "Book the dentist");
    assert!(v.outbox.is_empty(), "a refused message is not shown as sent");
    assert_eq!(count(&v, "U:Book the dentist"), 0);
    assert_eq!(v.notice.as_deref(), Some("The server is busy. Try again."));
    assert!(host.prompts_run().is_empty());

    // Meanwhile the person typed something else: the returned words go above it, nothing is lost.
    let the_box = merge_returned("and the optician", &returned);
    assert_eq!(the_box, "Book the dentist\nand the optician");

    // Sending the same words again reuses the id (the server runs an id once).
    chat.send("Book the dentist");
    let v = until(&mut view, "the resend to be stored", |v| count(v, "U:Book the dentist") == 1 && !v.running && v.outbox.is_empty()).await;
    assert_eq!(v.notice, None);
    assert_eq!(host.prompts_run().len(), 1);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_message_with_no_answer_comes_back_and_a_resend_is_not_run_twice() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open_with(&link, &host, "chat-week", None, ChatOptions { send_timeout: Duration::from_millis(300), ..ChatOptions::default() });
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;

    host.set_silent_prompts(true);
    chat.send("Order the cake");
    let v = until(&mut view, "the message to come back", |v| !v.returned.is_empty()).await;
    assert_eq!(v.notice.as_deref(), Some("The server did not answer"));
    assert!(v.outbox.is_empty());
    let first_serial = v.returned[0].serial;
    chat.took_back(first_serial);

    // It comes back a second time when it fails again: a new serial, so the screen sees a new event.
    chat.send("Order the cake");
    let v = until(&mut view, "it to come back again", |v| v.returned.first().is_some_and(|r| r.serial != first_serial)).await;
    assert_eq!(v.returned[0].text.clone(), "Order the cake");

    host.set_silent_prompts(false);
    chat.send("Order the cake");
    until(&mut view, "the message to be stored", |v| count(v, "U:Order the cake") == 1 && !v.running && v.outbox.is_empty()).await;
    let runs = host.prompts_run();
    assert_eq!(runs.len(), 1, "one message, one run: {runs:?}");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_returned_message_that_arrived_after_all_leaves_the_box_again() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open_with(&link, &host, "chat-week", None, ChatOptions { send_timeout: Duration::from_millis(200), ..ChatOptions::default() });
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;

    host.set_silent_prompts(true);
    chat.send("Feed the cat");
    let v = until(&mut view, "the message to come back", |v| !v.returned.is_empty()).await;
    let the_box = merge_returned("", &v.returned[0].text.clone());

    // The server had taken it after all: it shows up from another route (here: stored quietly, seen on catch-up).
    host.add_quiet_entry("chat-week", "user", "Feed the cat");
    host.close_all(1012);
    let v = until(&mut view, "the retraction", |v| v.retracted.is_some()).await;
    assert_eq!(count(&v, "U:Feed the cat"), 1);
    assert_eq!(retract_returned(&the_box, &v.retracted.clone().unwrap().1), "", "the box is emptied so it is not sent twice");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_message_typed_offline_waits_and_goes_out_once_on_reconnect() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-week", None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;
    host.set_paused(true);
    host.close_all(1012);
    link_until(&link, "offline", |s| !s.is_online()).await;

    chat.send("Are you there?");
    chat.send("And a second one");
    let v = until(&mut view, "both to wait in the chat", |v| v.outbox.len() == 2).await;
    assert!(v.outbox.iter().all(|o| o.state == OutState::Offline));
    assert!(v.returned.is_empty() && v.notice.is_none(), "nothing comes back to the box, nothing is an error");
    let ids: Vec<String> = v.outbox.iter().map(|o| o.id.clone()).collect();

    host.set_paused(false);
    link_until(&link, "online again", LinkState::is_online).await;
    let v = until(&mut view, "both stored and answered", |v| !v.running && v.outbox.is_empty() && count(v, "U:And a second one") == 1 && v.status == Status::Idle).await;
    assert_eq!(count(&v, "U:Are you there?"), 1);
    let ran: Vec<(String, String)> = host.prompts_run().into_iter().map(|(_, id, text)| (id, text)).collect();
    assert_eq!(ran, vec![(ids[0].clone(), "Are you there?".to_owned()), (ids[1].clone(), "And a second one".to_owned())], "in the order typed, each under the id it got then");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_waiting_message_can_be_canceled_and_its_words_come_back() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-week", None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;
    host.set_paused(true);
    host.close_all(1012);
    link_until(&link, "offline", |s| !s.is_online()).await;

    chat.send("Never mind this");
    let v = until(&mut view, "it to wait", |v| v.outbox.len() == 1).await;
    let id = v.outbox[0].id.clone();
    chat.cancel(&id);
    let v = until(&mut view, "it to leave the chat", |v| v.outbox.is_empty()).await;
    assert_eq!(v.returned.first().map(|r| r.text.as_str()), Some("Never mind this"));
    assert!(v.notice.is_none());

    host.set_paused(false);
    link_until(&link, "online again", LinkState::is_online).await;
    until(&mut view, "caught up", |v| v.source == Source::Server).await;
    tokio::time::sleep(Duration::from_millis(300)).await;
    assert!(host.prompts_run().is_empty(), "a canceled message is never sent");

    // Sent again by hand, the same words keep their id.
    chat.send("Never mind this");
    until(&mut view, "it to be stored", |v| !v.running && v.outbox.is_empty() && count(v, "U:Never mind this") == 1).await;
    assert_eq!(host.prompts_run()[0].1, id);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn waiting_messages_survive_a_restart_with_their_ids() {
    let host = FakeHost::start().await;
    let dir = tempfile::tempdir().unwrap();
    let cache = Cache::at(dir.path().join("chats"));
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-week", Some(cache.clone()));
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;
    host.set_paused(true);
    host.close_all(1012);
    link_until(&link, "offline", |s| !s.is_online()).await;
    chat.send("Remember me");
    let v = until(&mut view, "it to wait", |v| v.outbox.len() == 1).await;
    let id = v.outbox[0].id.clone();
    chat.close();
    link.shutdown();
    tokio::time::sleep(Duration::from_millis(100)).await;

    // The app starts again, still without a connection, then finds one.
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-week", Some(cache.clone()));
    let mut view = chat.view();
    let v = until(&mut view, "it to wait again", |v| v.outbox.len() == 1).await;
    assert_eq!((v.outbox[0].id.as_str(), v.outbox[0].state), (id.as_str(), OutState::Offline));
    host.set_paused(false);
    until(&mut view, "it to be stored", |v| !v.running && v.outbox.is_empty() && count(v, "U:Remember me") == 1).await;
    assert_eq!(host.prompts_run().iter().map(|p| p.1.clone()).collect::<Vec<_>>(), vec![id]);
    assert!(cache.load_queue(&host.url(), &host.session_of("chat-week")).is_empty(), "nothing waits on disk once it went out");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_approval_is_asked_answered_and_the_run_goes_on() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-week", None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;

    chat.send("Please delete the old draft");
    let asked = until(&mut view, "the question", |v| !v.approvals.is_empty() && v.status == Status::NeedsInput).await;
    assert_eq!(asked.status, Status::NeedsInput);
    assert!(asked.running);
    assert_eq!(asked.approvals[0].title, "Hearth wants to: run a command");
    assert_eq!(asked.approvals[0].message, "rm notes/old-draft.txt");
    assert_eq!((asked.approvals[0].truncated, asked.approvals[0].detail_length, asked.approvals[0].tool.as_deref()), (false, Some(22), Some("bash")));
    assert!(lines(&asked).contains(&"S:bash:Running".to_owned()));

    chat.answer(&asked.approvals[0].id, Answer::Confirm(true));
    let v = until(&mut view, "the run to finish", |v| !v.running && v.approvals.is_empty() && v.outbox.is_empty() && v.items.iter().any(|i| matches!(&i.block, Block::Text { text, .. } if text.starts_with("Done.")))).await;
    assert_eq!(v.status, Status::Idle);
    assert_eq!(host.answers().len(), 1);
    assert_eq!(host.answers()[0].1["confirmed"], serde_json::json!(true));
    let step = v.items.iter().find_map(|i| match &i.block {
        Block::Step(s) => Some(s.clone()),
        _ => None,
    });
    assert_eq!(step.map(|s| s.state), Some(StepState::Done));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn saying_no_leaves_things_alone_and_a_second_answer_is_harmless() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-week", None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;

    chat.send("Please delete the old draft");
    let asked = until(&mut view, "the question", |v| !v.approvals.is_empty() && v.status == Status::NeedsInput).await;
    let id = asked.approvals[0].id.clone();
    chat.answer(&id, Answer::Confirm(false));
    until(&mut view, "the question to go", |v| v.approvals.is_empty()).await;
    // A late second answer for the same question (another device was first) is refused quietly.
    chat.answer(&id, Answer::Confirm(true));
    let v = until(&mut view, "the run to finish", |v| !v.running && v.approvals.is_empty() && v.items.iter().any(|i| matches!(&i.block, Block::Text { text, .. } if text == "I left it alone."))).await;
    assert_eq!(v.notice, None);
    assert_eq!(host.answers().len(), 1);
    assert_eq!(host.answers()[0].1["confirmed"], serde_json::json!(false));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_question_that_was_already_waiting_is_there_on_open() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    link_until(&link, "online", LinkState::is_online).await;
    host.ask("chat-bike", "q-early", "Allow the calendar?", "Add “Bike service” on Saturday");
    let chat = open(&link, &host, "chat-bike", None);
    let mut view = chat.view();
    let v = until(&mut view, "the waiting question", |v| !v.approvals.is_empty()).await;
    assert_eq!(v.approvals[0].id, "q-early");
    assert_eq!(v.status, Status::NeedsInput);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn after_a_drop_it_catches_up_from_the_last_entry_only() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-lens", None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;
    assert_eq!(host.attach_log(), vec![(host.session_of("chat-lens"), None)]);

    host.set_paused(true);
    host.close_all(1012);
    link_until(&link, "offline", |s| !s.is_online()).await;
    host.add_quiet_entry("chat-lens", "user", "And for the moon?");
    host.add_quiet_entry("chat-lens", "assistant", "For the moon take the longest lens you have.");
    host.set_paused(false);

    let v = until(&mut view, "the missed messages", |v| v.items.len() == 4).await;
    assert_eq!(lines(&v)[2], "U:And for the moon?");
    let log = host.attach_log();
    assert_eq!(log.len(), 2);
    assert_eq!(log[1].1.as_deref(), Some("chat-lens-e2"), "the second attach asks only for what is new");
    assert_eq!(count(&v, "U:Which lens is better for night sky photos, a 14mm or a 24mm?"), 1, "what was there is kept, not doubled");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_replaced_history_replaces_what_was_shown() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-lens", None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;

    host.rewrite_history("chat-lens", &[("user", "A fresh start"), ("assistant", "Gladly.")]);
    host.close_all(1012);
    let v = until(&mut view, "the new history", |v| lines(v) == vec!["U:A fresh start".to_owned(), "A:Gladly.".to_owned()]).await;
    assert_eq!(v.source, Source::Server);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn reconnecting_mid_answer_shows_the_answer_from_its_start_and_once() {
    let host = FakeHost::start().await;
    host.set_chunk_ms(40);
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-week", None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;

    chat.send("Give me a long answer");
    until(&mut view, "a live answer", |v| v.items.iter().any(|i| i.live)).await;
    host.close_all(1012);
    let end = tokio::time::Instant::now() + WAIT;
    while host.attach_log().len() < 2 {
        assert!(tokio::time::Instant::now() < end, "it should attach again after the drop");
        tokio::time::sleep(Duration::from_millis(10)).await;
    }
    tokio::time::sleep(Duration::from_millis(150)).await;
    // After the re-attach the live text starts at the beginning of the answer, not in the middle.
    let v = until(&mut view, "the live answer again", |v| v.source == Source::Server && v.items.iter().any(|i| i.live && matches!(&i.block, Block::Text { text, .. } if text.starts_with("This is a long answer")))).await;
    assert_eq!(count(&v, "U:Give me a long answer"), 1);

    let done = until(&mut view, "the run to settle", |v| !v.running && v.items.iter().all(|i| !i.live) && v.items.len() == 4).await;
    assert_eq!(done.items.iter().filter(|i| matches!(&i.block, Block::Text { text, .. } if text.starts_with("This is a long answer"))).count(), 1);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_saved_copy_is_shown_first_and_says_so() {
    let host = FakeHost::start().await;
    let dir = tempfile::tempdir().unwrap();
    let cache = Cache::at(dir.path());

    // First visit: the server's copy is saved.
    {
        let link = link_to(&host, TOKEN);
        let chat = open(&link, &host, "chat-bike", Some(cache.clone()));
        let mut view = chat.view();
        until(&mut view, "attached", |v| v.source == Source::Server).await;
        chat.close();
        tokio::time::sleep(Duration::from_millis(200)).await;
        link.shutdown();
    }
    let saved = cache.load(&host.url(), &host.session_of("chat-bike")).expect("a saved copy");
    assert_eq!(saved.entries.len(), 2);
    assert_eq!(saved.last_entry_id.as_deref(), Some("chat-bike-e2"));

    // Second visit with the server down: the saved copy, marked as one.
    host.set_paused(true);
    host.add_quiet_entry("chat-bike", "user", "Also the lights");
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-bike", Some(cache.clone()));
    let mut view = chat.view();
    let v = until(&mut view, "the saved copy", |v| matches!(v.source, Source::SavedCopy { .. })).await;
    assert_eq!(v.items.len(), 2);
    match v.source {
        Source::SavedCopy { saved_at } => assert_eq!(saved_at, saved.saved_at),
        other => panic!("{other:?}"),
    }

    // The server comes back: only the new entry is fetched, and the label goes.
    host.set_paused(false);
    let v = until(&mut view, "the server's copy", |v| v.source == Source::Server).await;
    assert_eq!(v.items.len(), 3);
    assert_eq!(host.attach_log().last().unwrap().1.as_deref(), Some("chat-bike-e2"));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_chat_that_is_gone_says_so() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-deleted-elsewhere", None);
    let mut view = chat.view();
    let v = until(&mut view, "the notice", |v| v.notice.is_some()).await;
    assert_eq!(v.notice.as_deref(), Some("This chat is no longer on the server"));
    assert_eq!(v.source, Source::Loading);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn two_windows_on_one_chat_see_the_same_run() {
    let host = FakeHost::start().await;
    let link_a = link_to(&host, TOKEN);
    let link_b = link_to(&host, TOKEN);
    let a = open(&link_a, &host, "chat-week", None);
    let b = open(&link_b, &host, "chat-week", None);
    let (mut va, mut vb) = (a.view(), b.view());
    until(&mut va, "a attached", |v| v.source == Source::Server).await;
    until(&mut vb, "b attached", |v| v.source == Source::Server).await;

    a.send("Hello from the first window");
    let done_a = until(&mut va, "a settled", |v| !v.running && v.outbox.is_empty() && v.items.len() == 4).await;
    let done_b = until(&mut vb, "b settled", |v| !v.running && v.items.len() == 4).await;
    assert_eq!(lines(&done_a), lines(&done_b));
    assert!(done_b.outbox.is_empty());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_chat_knows_its_model_and_effort_and_can_change_both() {
    use hearth_core::api::Api;
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let api = Api::new(hearth_core::ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned());
    let chat = open(&link, &host, "chat-sourdough", None);
    let mut view = chat.view();
    let v = until(&mut view, "the server's copy", |v| v.source == Source::Server).await;
    assert_eq!(v.model.as_ref().map(|m| m.id.as_str()), Some("ember-large"));
    assert_eq!(v.effort, "medium");

    let models = api.models_for_chat("chat-sourdough").await.unwrap();
    assert_eq!(models.len(), 5);
    assert!(models[2].thinking_levels.is_empty(), "a model that does not think offers no levels");
    assert!(!models[3].usable && !models[3].reason.is_empty());

    chat.set_effort("high");
    until(&mut view, "the new effort", |v| v.effort == "high").await;

    // The server refuses a model this profile cannot use, in a sentence.
    let refused = api.set_chat_model("chat-sourdough", &models[3].model_ref()).await;
    assert!(matches!(refused, Err(hearth_core::api::ApiError::Server { status: 409, ref message, .. }) if message.starts_with("Sign in")));

    let hearth_core::api::Switch { chat: summary, moved, .. } = api.set_chat_model("chat-sourdough", &models[1].model_ref()).await.unwrap();
    assert!(!moved);
    assert_eq!(summary.model.as_ref().map(|m| m.name.as_str()), Some("Ember Medium"));
    assert_eq!(summary.session_id, host.session_of("chat-sourdough"));
    chat.know_model(summary.model.unwrap());
    until(&mut view, "the new model", |v| v.model.as_ref().is_some_and(|m| m.id == "ember-medium")).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_effort_the_model_does_not_take_goes_back_with_a_reason() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-sourdough", None);
    let mut view = chat.view();
    until(&mut view, "the server's copy", |v| v.source == Source::Server).await;
    chat.set_effort("max");
    let v = until(&mut view, "the refusal", |v| v.notice.is_some()).await;
    assert_eq!(v.effort, "medium");
    assert_eq!(v.notice.as_deref(), Some("This model does not take that level"));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn pictures_go_with_the_message_and_come_back_stored() {
    use hearth_core::pictures::Picture;
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-week", None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;

    let pictures = vec![Picture::new("image/jpeg", "QUJD"), Picture::new("image/jpeg", "REVG")];
    chat.send_with("What are these?", pictures.clone());
    let v = until(&mut view, "stored and answered", |v| !v.running && v.outbox.is_empty() && v.items.len() == 4).await;
    let Block::User { text, images, .. } = &v.items[2].block else { panic!("the person's message") };
    assert_eq!(text, "What are these?");
    assert_eq!(images, &pictures, "both pictures, in order");
    let Block::Text { text: answer, .. } = &v.items[3].block else { panic!("the answer") };
    assert!(answer.contains("[2 pictures]"), "the server saw them: {answer}");

    // A picture alone is a message too.
    chat.send_with("", vec![Picture::new("image/png", "R0hJ")]);
    let v = until(&mut view, "the second one stored", |v| !v.running && v.outbox.is_empty() && v.items.len() == 6).await;
    assert!(matches!(&v.items[4].block, Block::User { text, images, .. } if text.is_empty() && images.len() == 1));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_refused_message_gives_its_pictures_back_too() {
    use hearth_core::pictures::Picture;
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-week", None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;
    host.refuse_next_prompts(1);
    chat.send_with("Look at this", vec![Picture::new("image/jpeg", "QUJD")]);
    let v = until(&mut view, "it to come back", |v| !v.returned.is_empty()).await;
    assert_eq!(v.returned[0].images, vec![Picture::new("image/jpeg", "QUJD")]);
    assert!(v.outbox.is_empty());
}

// Review finding 4: the server answers a prompt before it says a run began, so the next message
// must already go as one that joins the run; a bare one is refused.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn two_quick_messages_both_run_in_order() {
    let host = FakeHost::start().await;
    host.set_chunk_ms(30);
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-week", None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;

    chat.send("First of two");
    chat.send("Second of two");
    let v = until(&mut view, "both stored and answered", |v| !v.running && v.outbox.is_empty() && count(v, "U:Second of two") == 1 && v.status == Status::Idle).await;
    assert!(v.returned.is_empty() && v.notice.is_none(), "nothing bounced: {:?}", v.notice);
    let ran: Vec<String> = host.prompts_run().into_iter().map(|p| p.2).collect();
    assert_eq!(ran, vec!["First of two".to_owned(), "Second of two".to_owned()]);
}

// Review finding 7: the attach answer and the pushes behind it are applied in the order the
// server sent them, so a run that ended right after the snapshot was taken reads as ended.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_run_that_ended_right_after_the_snapshot_reads_as_ended() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-lens", None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;
    for round in 0..40 {
        let before = host.attach_log().len();
        host.stale_snapshots(1);
        host.close_all(1012);
        let end = tokio::time::Instant::now() + WAIT;
        while host.attach_log().len() == before {
            assert!(tokio::time::Instant::now() < end, "it should attach again");
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
        tokio::time::sleep(Duration::from_millis(60)).await;
        let v = view.borrow().clone();
        assert!(!v.running && v.status == Status::Idle, "round {round}: the chat shows a run that is over ({:?})", v.status);
    }
}

// Review finding 6: an answer that did not reach the server is said, and counted, so the
// screen can offer the buttons again; the second try goes through.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_failed_answer_can_be_given_again() {
    let host = FakeHost::start().await;
    host.set_chunk_ms(5);
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-bike", None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;
    host.ask("chat-bike", "q-twice", "Allow the calendar?", "Add an entry on Saturday");
    let asked = until(&mut view, "the question", |v| v.approvals.len() == 1).await;
    assert_eq!(asked.answers_failed, 0);
    host.fail_next_answers(1);
    chat.answer(&asked.approvals[0].id, Answer::Confirm(true));
    let v = until(&mut view, "the failure to be said", |v| v.answers_failed == 1).await;
    assert_eq!(v.approvals.len(), 1, "the question is still open");
    assert!(v.notice.as_deref().is_some_and(|n| n.starts_with("Your answer did not go through")), "{:?}", v.notice);
    chat.answer(&asked.approvals[0].id, Answer::Confirm(true));
    let v = until(&mut view, "the question to go", |v| v.approvals.is_empty()).await;
    assert_eq!(v.answers_failed, 1);
}

// Review finding 14: a burst of lost frames is one catch-up, not one per frame, and nothing
// of the answer is missing afterwards.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_burst_of_lost_frames_is_one_catch_up() {
    let host = FakeHost::start().await;
    host.set_chunk_ms(3);
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-week", None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;
    let attaches_before = host.attach_log().len();
    chat.send("Tell me something long");
    until(&mut view, "the answer to begin", |v| v.items.iter().any(|i| i.live)).await;
    host.skip_numbers(40);
    until(&mut view, "the run to finish", |v| !v.running && v.outbox.is_empty() && v.items.iter().any(|i| matches!(&i.block, Block::Text { ending: Ending::End, .. }) && i.key != v.items[1].key)).await;
    tokio::time::sleep(Duration::from_millis(400)).await;
    let attaches = host.attach_log().len() - attaches_before;
    assert!((1..=4).contains(&attaches), "{attaches} catch-ups for 40 lost frames");
    let v = view.borrow().clone();
    let last = v
        .items
        .iter()
        .rev()
        .find_map(|i| match &i.block {
            Block::Text { text, .. } => Some(text.clone()),
            _ => None,
        })
        .unwrap();
    assert_eq!(last.trim(), "This is a long answer so that there is time to stop it. ".repeat(40).trim(), "the whole answer is there");
}

// What the server says about the text of an approval reaches the screen's rules: text it cut,
// and text from a server that says nothing, cannot be allowed.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_approval_says_whether_its_text_is_whole() {
    use hearth_core::approval;
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-week", None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;

    chat.send("Please delete the cut one");
    let v = until(&mut view, "the question", |v| !v.approvals.is_empty()).await;
    assert!(v.approvals[0].truncated);
    assert_eq!(v.approvals[0].detail_length, Some(12000));
    assert!(!approval::may_allow(&v.approvals[0]));
    chat.answer(&v.approvals[0].id, Answer::Confirm(false));
    until(&mut view, "the run to finish", |v| !v.running && v.approvals.is_empty()).await;

    chat.send("Please delete the older one");
    let v = until(&mut view, "the question", |v| !v.approvals.is_empty()).await;
    assert_eq!(approval::length(&v.approvals[0].message), 2000);
    assert!(v.approvals[0].truncated, "a server that says nothing may have cut it");
    assert!(!approval::may_allow(&v.approvals[0]));
    chat.answer(&v.approvals[0].id, Answer::Confirm(false));
    until(&mut view, "the run to finish", |v| !v.running && v.approvals.is_empty()).await;

    chat.send("Please delete everything old");
    let v = until(&mut view, "the question", |v| !v.approvals.is_empty()).await;
    assert!(!v.approvals[0].truncated);
    assert!(approval::length(&v.approvals[0].message) < 2000 && v.approvals[0].message.lines().count() == 60);
    assert!(approval::may_allow(&v.approvals[0]) && approval::hold(&v.approvals[0]).is_none());
}
