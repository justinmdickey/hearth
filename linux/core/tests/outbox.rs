//! The rule for the person's messages (review findings 1, 2, 5, 10, 13): from Send until the
//! server has answered for it, a message is on disk and somebody will send it, whatever is
//! closed, switched or killed; and it never runs twice by guess.

mod common;

use std::time::Duration;

use common::*;
use hearth_core::cache::Cache;
use hearth_core::chat::{ChatOptions, OutState, Source};
use hearth_core::link::{Link, LinkState};
use hearth_core::ServerUrl;
use hearth_fakehost::{FakeHost, TOKEN};

fn cache_in(dir: &tempfile::TempDir) -> Cache {
    Cache::at(dir.path().join("chats"))
}

fn ran(host: &FakeHost) -> Vec<(String, String)> {
    host.prompts_run().into_iter().map(|(chat, _, text)| (chat, text)).collect()
}

// Finding 1, trigger A: Send on a connection that has stalled, then look at another chat.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_message_on_its_way_survives_closing_the_chat() {
    let host = FakeHost::start().await;
    let dir = tempfile::tempdir().unwrap();
    let cache = cache_in(&dir);
    let link = link_to(&host, TOKEN);
    // Longer than a slow machine needs for the steps between Send and closing the chat.
    let options = ChatOptions { send_timeout: Duration::from_millis(1500), ..ChatOptions::default() };
    let hub = hearth_core::hub::Hub::new(&tokio::runtime::Handle::current(), link.clone(), &host.url(), Some(cache.clone()), options);
    let session = host.session_of("chat-week");
    let chat = hub.open(&session, "chat-week");
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;

    // Only the first try: a server that is silent twice gets it no more, however long that took here.
    host.lose_next_prompts(1);
    chat.send("Do not lose me");
    until(&mut view, "it to be on its way", |v| v.outbox.len() == 1 && v.outbox[0].state == OutState::Sending).await;
    let kept = cache.load_queue(&host.url(), &session);
    assert_eq!(kept.iter().map(|k| (k.text.as_str(), k.tried)).collect::<Vec<_>>(), vec![("Do not lose me", true)], "on disk while it is on its way");

    // The person clicks another chat. The server never answers the first try.
    chat.close();
    let other = hub.open(&host.session_of("chat-lens"), "chat-lens");
    until(&mut other.view(), "the other chat", |v| v.source == Source::Server).await;
    assert!(chat.is_alive() || !host.prompts_run().is_empty(), "the closed chat keeps running for its message");
    eventually("the message to run", || ran(&host) == vec![("chat-week".to_owned(), "Do not lose me".to_owned())]).await;
    eventually("the chat to finish unseen", || !chat.is_alive()).await;
    assert!(cache.load_queue(&host.url(), &session).is_empty(), "off the disk once the server has it");
    tokio::time::sleep(Duration::from_millis(200)).await;
    assert_eq!(host.prompts_run().len(), 1, "once");
}

// Finding 1, trigger B, and finding 13: the app is killed between sending and the answer. The
// server took the message; its memory of ids is gone too (it restarted).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_message_the_server_took_is_not_run_again_after_a_restart() {
    let host = FakeHost::start().await;
    host.set_chunk_ms(5);
    let dir = tempfile::tempdir().unwrap();
    let cache = cache_in(&dir);
    let session = host.session_of("chat-week");
    {
        let link = link_to(&host, TOKEN);
        let hub = hub(&link, &host, &cache);
        let chat = hub.open(&session, "chat-week");
        let mut view = chat.view();
        until(&mut view, "attached", |v| v.source == Source::Server).await;
        host.mute_prompt_answers(true);
        chat.send("Only once please");
        eventually("the server to take it", || host.prompts_run().len() == 1).await;
        link_until(&link, "offline", |s| !s.is_online()).await;
        let kept = cache.load_queue(&host.url(), &session);
        assert_eq!(kept.iter().map(|k| (k.text.as_str(), k.tried)).collect::<Vec<_>>(), vec![("Only once please", true)], "still on disk: no answer was seen");
        // Killed: no close, no save.
        link.shutdown();
    }
    host.mute_prompt_answers(false);
    host.forget_command_ids();
    host.set_paused(false);
    tokio::time::sleep(Duration::from_millis(300)).await;

    let link = link_to(&host, TOKEN);
    let hub = hub(&link, &host, &cache);
    link_until(&link, "online", LinkState::is_online).await;
    assert_eq!(hub.send_waiting(&[("chat-week".to_owned(), session.clone())]).await, 1);
    eventually("the kept message to be settled", || cache.load_queue(&host.url(), &session).is_empty()).await;
    tokio::time::sleep(Duration::from_millis(300)).await;
    assert_eq!(host.prompts_run().len(), 1, "it is in the conversation, so it is not sent again");
}

/// Makes the next write of a session's kept messages hang until somebody reads the returned path:
/// the disk as slow as it can be.
fn hold_the_disk(cache: &Cache, dir: &tempfile::TempDir, host: &FakeHost, session: &str) -> std::path::PathBuf {
    if cache.load_queue(&host.url(), session).is_empty() {
        let some = hearth_core::cache::Kept { id: "x".into(), text: "x".into(), ..Default::default() };
        cache.save_queue(&host.url(), session, "chat-week", &[some]);
    }
    let files = std::fs::read_dir(dir.path().join("chats")).unwrap().map(|f| f.unwrap().path());
    let mut beside = files.into_iter().find(|p| p.extension().is_some_and(|e| e == "queue")).unwrap().into_os_string();
    beside.push(".tmp");
    assert!(std::process::Command::new("mkfifo").arg(&beside).status().unwrap().success());
    beside.into()
}

// An app killed right after the message went out finds it on disk, and finds that it went out:
// only then is the chat asked about it before it is sent again. So it goes out after the write.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn a_message_goes_out_only_when_it_is_written_down_as_sent() {
    // The connection has threads of its own: the hanging write must not hold it up as well.
    let threads = tokio::runtime::Builder::new_multi_thread().worker_threads(1).enable_all().build().unwrap();
    let mut early = Vec::new();
    for waits_first in [false, true] {
        let host = FakeHost::start().await;
        let dir = tempfile::tempdir().unwrap();
        let cache = cache_in(&dir);
        let session = host.session_of("chat-week");
        let link = Link::start(threads.handle(), ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned(), fast());
        let hub = hub(&link, &host, &cache);
        let chat = hub.open(&session, "chat-week");
        until(&mut chat.view(), "attached", |v| v.source == Source::Server).await;
        if waits_first {
            host.set_paused(true);
            host.close_all(1012);
            link_until(&link, "offline", |s| !s.is_online()).await;
            chat.send("Written down first");
            eventually("it to wait on disk", || cache.load_queue(&host.url(), &session).iter().any(|k| !k.tried)).await;
        }
        let disk = hold_the_disk(&cache, &dir, &host, &session);
        if waits_first {
            host.set_paused(false);
            link_until(&link, "online", LinkState::is_online).await;
        } else {
            chat.send("Written down first");
        }
        tokio::time::sleep(Duration::from_millis(700)).await;
        if !host.prompts_run().is_empty() {
            early.push(if waits_first { "one that waited for a connection" } else { "one just typed" });
        }
        let free = disk.clone();
        tokio::task::spawn_blocking(move || std::fs::read(free)).await.unwrap().unwrap();
        eventually("it to go out after that", || host.prompts_run().len() == 1).await;
        link.shutdown();
    }
    threads.shutdown_background();
    assert!(early.is_empty(), "at the server before it was on disk: {early:?}");
}

// The same kill, but the message never reached the server: it goes out after the restart,
// with nobody opening its chat.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_message_the_server_never_got_goes_out_after_a_restart() {
    let host = FakeHost::start().await;
    let dir = tempfile::tempdir().unwrap();
    let cache = cache_in(&dir);
    let session = host.session_of("chat-week");
    {
        let link = link_to(&host, TOKEN);
        let hub = hub(&link, &host, &cache);
        let chat = hub.open(&session, "chat-week");
        until(&mut chat.view(), "attached", |v| v.source == Source::Server).await;
        host.set_silent_prompts(true);
        chat.send("Lost on the way");
        eventually("it to be on disk", || cache.load_queue(&host.url(), &session).len() == 1).await;
        link.shutdown();
    }
    host.set_silent_prompts(false);
    tokio::time::sleep(Duration::from_millis(300)).await;
    let link = link_to(&host, TOKEN);
    let hub = hub(&link, &host, &cache);
    assert_eq!(hub.send_waiting(&[]).await, 1);
    eventually("it to run", || ran(&host) == vec![("chat-week".to_owned(), "Lost on the way".to_owned())]).await;
    eventually("the disk to be clear", || cache.load_queue(&host.url(), &session).is_empty()).await;
}

// Finding 2: messages typed without a connection in two chats; another chat is the open one
// when the connection returns.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn waiting_messages_of_chats_that_are_not_open_go_out_on_reconnect() {
    let host = FakeHost::start().await;
    host.set_chunk_ms(5);
    let dir = tempfile::tempdir().unwrap();
    let cache = cache_in(&dir);
    let link = link_to(&host, TOKEN);
    let hub = hub(&link, &host, &cache);
    link_until(&link, "online", LinkState::is_online).await;
    host.set_paused(true);
    host.close_all(1012);
    link_until(&link, "offline", |s| !s.is_online()).await;

    for (name, words) in [("chat-week", vec!["Week one", "Week two"]), ("chat-bike", vec!["Bike one"])] {
        let chat = hub.open(&host.session_of(name), name);
        let mut view = chat.view();
        for w in &words {
            chat.send(w);
        }
        until(&mut view, "them to wait", |v| v.outbox.len() == words.len()).await;
        chat.close();
    }
    let open = hub.open(&host.session_of("chat-lens"), "chat-lens");
    host.set_paused(false);
    until(&mut open.view(), "the open chat", |v| v.source == Source::Server).await;
    eventually("all three to run", || host.prompts_run().len() == 3).await;
    let week: Vec<String> = ran(&host).into_iter().filter(|(c, _)| c == "chat-week").map(|(_, t)| t).collect();
    assert_eq!(week, vec!["Week one".to_owned(), "Week two".to_owned()], "in the order typed");
    assert!(ran(&host).contains(&("chat-bike".to_owned(), "Bike one".to_owned())));
    eventually("the unseen chats to finish", || hub.running() == 1).await;
    assert!(cache.queues(&host.url()).is_empty());
}

// Finding 5: the chat moves to another session (a model on another engine was picked on
// another device) while a message waits.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_waiting_message_follows_its_chat_to_a_new_session() {
    let host = FakeHost::start().await;
    host.set_chunk_ms(5);
    let dir = tempfile::tempdir().unwrap();
    let cache = cache_in(&dir);
    let link = link_to(&host, TOKEN);
    let hub = hub(&link, &host, &cache);
    let old = host.session_of("chat-week");
    let chat = hub.open(&old, "chat-week");
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;
    host.set_paused(true);
    host.close_all(1012);
    link_until(&link, "offline", |s| !s.is_online()).await;
    chat.send("Carry me over");
    until(&mut view, "it to wait", |v| v.outbox.len() == 1).await;

    host.move_chat("chat-week");
    let new = host.session_of("chat-week");
    assert_ne!(old, new);
    host.set_paused(false);
    // What the app does when the chat's summary names another session.
    hub.moved(&old, &new, "chat-week").await;
    assert!(!chat.is_alive(), "the task of the old session has stopped");
    let chat = hub.open(&new, "chat-week");
    let mut view = chat.view();
    until(&mut view, "it to be stored in the new session", |v| v.source == Source::Server && v.outbox.is_empty() && count(v, "U:Carry me over") == 1).await;
    assert_eq!(ran(&host), vec![("chat-week".to_owned(), "Carry me over".to_owned())]);
    assert!(host.attach_log().iter().any(|(s, _)| *s == new));
    assert!(cache.queues(&host.url()).is_empty());
}

// Finding 10: two messages refused back to back both come back.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn every_refused_message_comes_back_until_the_screen_has_it() {
    let host = FakeHost::start().await;
    let dir = tempfile::tempdir().unwrap();
    let cache = cache_in(&dir);
    let link = link_to(&host, TOKEN);
    let hub = hub(&link, &host, &cache);
    let chat = hub.open(&host.session_of("chat-week"), "chat-week");
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;
    host.refuse_next_prompts(2);
    chat.send("First refused");
    chat.send("Second refused");
    let v = until(&mut view, "both to come back", |v| v.returned.len() == 2).await;
    assert_eq!(v.returned.iter().map(|r| r.text.as_str()).collect::<Vec<_>>(), vec!["First refused", "Second refused"]);
    // Until the screen says it has them, they are on disk: a crash here loses neither.
    let kept = || cache.load_queue(&host.url(), &host.session_of("chat-week")).iter().map(|k| (k.text.clone(), k.unsent)).collect::<Vec<_>>();
    assert_eq!(kept(), vec![("First refused".to_owned(), true), ("Second refused".to_owned(), true)]);
    chat.took_back(v.returned[0].serial);
    let v = until(&mut view, "the first to be taken", |v| v.returned.len() == 1).await;
    assert_eq!(v.returned[0].text, "Second refused");
    assert_eq!(kept(), vec![("Second refused".to_owned(), true)]);
}

// A message refused while nobody looks stays in the chat as not sent, and on disk.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_message_refused_unseen_waits_in_its_chat_as_not_sent() {
    let host = FakeHost::start().await;
    let dir = tempfile::tempdir().unwrap();
    let cache = cache_in(&dir);
    let link = link_to(&host, TOKEN);
    let hub = hub(&link, &host, &cache);
    let session = host.session_of("chat-week");
    link_until(&link, "online", LinkState::is_online).await;
    host.set_paused(true);
    host.close_all(1012);
    link_until(&link, "offline", |s| !s.is_online()).await;
    let chat = hub.open(&session, "chat-week");
    chat.send("Refuse me later");
    until(&mut chat.view(), "it to wait", |v| v.outbox.len() == 1).await;
    chat.close();
    host.refuse_next_prompts(1);
    host.set_paused(false);
    eventually("the unseen chat to finish", || !chat.is_alive()).await;
    assert_eq!(cache.load_queue(&host.url(), &session).iter().map(|k| (k.text.as_str(), k.unsent)).collect::<Vec<_>>(), vec![("Refuse me later", true)]);
    assert!(host.prompts_run().is_empty());

    let chat = hub.open(&session, "chat-week");
    let mut view = chat.view();
    let v = until(&mut view, "it to show as not sent", |v| v.source == Source::Server && v.outbox.len() == 1).await;
    assert_eq!(v.outbox[0].state, OutState::NotSent);
    assert!(v.returned.is_empty());
    chat.retry(&v.outbox[0].id);
    until(&mut view, "it to be stored", |v| v.outbox.is_empty() && count(v, "U:Refuse me later") == 1).await;
}

// The same words twice: the first waits behind a run, the second goes out and the app is
// killed before any answer. The first is stored later. One stored copy says nothing about the
// second, so it must not vanish: it shows as not sent, and is not sent again by guess.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_same_words_twice_are_not_taken_for_one_message_after_a_restart() {
    let host = FakeHost::start().await;
    host.set_chunk_ms(20);
    let dir = tempfile::tempdir().unwrap();
    let cache = cache_in(&dir);
    let session = host.session_of("chat-week");
    {
        let link = link_to(&host, TOKEN);
        let hub = hub(&link, &host, &cache);
        let chat = hub.open(&session, "chat-week");
        let mut view = chat.view();
        until(&mut view, "attached", |v| v.source == Source::Server).await;
        chat.send("Start something long");
        until(&mut view, "a run", |v| v.running && v.outbox.is_empty()).await;
        chat.send("Again");
        until(&mut view, "the first to wait behind the run", |v| v.outbox.len() == 1 && v.outbox[0].state == OutState::Waiting).await;
        host.set_silent_prompts(true);
        chat.send("Again");
        eventually("the second to be on disk as gone out", || cache.load_queue(&host.url(), &session).iter().any(|k| k.tried && k.ahead == 1)).await;
        eventually("the second to reach the server", || host.swallowed_prompts() == 1).await;
        let kept = cache.load_queue(&host.url(), &session);
        assert_eq!(kept.iter().map(|k| (k.text.as_str(), k.tried, k.ahead)).collect::<Vec<_>>(), vec![("Again", true, 1)], "it knows one with the same words was on its way before it");
        // Killed: no close, no save.
        link.shutdown();
    }
    host.set_silent_prompts(false);
    host.set_chunk_ms(1);
    assert_eq!(host.prompts_run().len(), 2);

    let link = link_to(&host, TOKEN);
    let hub = hub(&link, &host, &cache);
    let chat = hub.open(&session, "chat-week");
    let mut view = chat.view();
    // The long answer ends, then the first "Again" is run and stored.
    until(&mut view, "the long answer to end", |v| count(v, "U:Again") == 1 || !v.running).await;
    until(&mut view, "the first to be stored", |v| count(v, "U:Again") == 1).await;
    let v = until(&mut view, "the second to show as not sent", |v| v.source == Source::Server && !v.running && v.outbox.iter().any(|o| o.state == OutState::NotSent)).await;
    assert_eq!(count(&v, "U:Again"), 1, "only the first is in the conversation");
    assert_eq!(v.outbox.len(), 1);
    assert_eq!(host.prompts_run().len(), 2, "not sent again by guess");
    assert!(cache.load_queue(&host.url(), &session).iter().any(|k| k.text == "Again" && k.unsent), "and it stays on disk");
    // Send again: now it runs, once.
    chat.retry(&v.outbox[0].id);
    until(&mut view, "both to be stored", |v| v.outbox.is_empty() && count(v, "U:Again") == 2).await;
    assert_eq!(host.prompts_run().len(), 3);
}

// The same, but the first is stored before the app is back: the chat it opens has it already.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_same_words_twice_stay_two_messages_when_the_first_was_stored_while_the_app_was_gone() {
    let host = FakeHost::start().await;
    host.set_chunk_ms(20);
    let dir = tempfile::tempdir().unwrap();
    let cache = cache_in(&dir);
    let session = host.session_of("chat-week");
    {
        let link = link_to(&host, TOKEN);
        let hub = hub(&link, &host, &cache);
        let chat = hub.open(&session, "chat-week");
        let mut view = chat.view();
        until(&mut view, "attached", |v| v.source == Source::Server).await;
        chat.send("Start something long");
        until(&mut view, "a run", |v| v.running && v.outbox.is_empty()).await;
        chat.send("Again");
        until(&mut view, "the first to wait behind the run", |v| v.outbox.len() == 1 && v.outbox[0].state == OutState::Waiting).await;
        host.set_silent_prompts(true);
        chat.send("Again");
        // The first can still be on disk for a moment, as gone out: it is the second that counts.
        eventually("the second to be on disk as gone out", || cache.load_queue(&host.url(), &session).iter().any(|k| k.tried && k.ahead == 1)).await;
        eventually("the second to reach the server", || host.swallowed_prompts() == 1).await;
        link.shutdown();
    }
    host.set_silent_prompts(false);
    host.set_chunk_ms(1);
    {
        // Somebody else's app sees the first one stored and answered.
        let other = tempfile::tempdir().unwrap();
        let link = link_to(&host, TOKEN);
        let hub = hub(&link, &host, &cache_in(&other));
        let chat = hub.open(&session, "chat-week");
        until(&mut chat.view(), "the first to be stored", |v| !v.running && count(v, "U:Again") == 1).await;
        link.shutdown();
    }

    let link = link_to(&host, TOKEN);
    let hub = hub(&link, &host, &cache);
    let chat = hub.open(&session, "chat-week");
    let v = until(&mut chat.view(), "the second to show as not sent", |v| v.source == Source::Server && v.outbox.iter().any(|o| o.state == OutState::NotSent)).await;
    assert_eq!((count(&v, "U:Again"), v.outbox.len()), (1, 1));
    assert_eq!(host.prompts_run().len(), 2, "not sent again by guess");
}

fn now_ms() -> i64 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_millis() as i64
}

// The phone's 1.30.0 rule: a message typed more than 30 minutes ago never goes out by itself.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_message_older_than_thirty_minutes_does_not_go_out_by_itself() {
    use hearth_core::cache::Kept;
    let host = FakeHost::start().await;
    host.set_chunk_ms(1);
    let dir = tempfile::tempdir().unwrap();
    let cache = cache_in(&dir);
    let session = host.session_of("chat-week");
    let kept = |id: &str, text: &str, at: i64| Kept { id: id.into(), text: text.into(), at, ..Kept::default() };
    cache.save_queue(
        &host.url(),
        &session,
        "chat-week",
        &[
            kept("m-old", "Typed long ago", now_ms() - 31 * 60_000),
            kept("m-future", "Typed by a clock that went back", now_ms() + 5 * 60_000),
            kept("m-undated", "Typed nobody knows when", 0),
            kept("m-fresh", "Typed just now", now_ms() - 5 * 60_000),
        ],
    );
    let link = link_to(&host, TOKEN);
    let hub = hub(&link, &host, &cache);
    let chat = hub.open(&session, "chat-week");
    let mut view = chat.view();
    let v = until(&mut view, "the fresh one to be stored", |v| count(v, "U:Typed just now") == 1 && !v.running && v.outbox.len() == 3).await;
    assert!(v.outbox.iter().all(|o| o.state == OutState::NotSent), "{:?}", v.outbox);
    assert_eq!(ran(&host), vec![("chat-week".to_owned(), "Typed just now".to_owned())]);
    assert_eq!(cache.load_queue(&host.url(), &session).iter().filter(|k| k.unsent).count(), 3, "they stay on disk as not sent");
    // The person sends one: it goes, once, whatever its age.
    let old = v.outbox.iter().find(|o| o.text == "Typed long ago").unwrap().id.clone();
    chat.retry(&old);
    until(&mut view, "the old one to be stored", |v| count(v, "U:Typed long ago") == 1 && v.outbox.len() == 2).await;
    assert_eq!(host.prompts_run().len(), 2);
    assert!(hearth_core::chat::too_old(now_ms() - 30 * 60_000 - 1_000, now_ms()) && !hearth_core::chat::too_old(now_ms() - 29 * 60_000, now_ms()));
}

// The phone's 1.30.0 rule: Send again on a message that went out once asks the chat first.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn send_again_asks_the_chat_first_and_sends_nothing_the_server_has() {
    let host = FakeHost::start().await;
    host.set_chunk_ms(1);
    let dir = tempfile::tempdir().unwrap();
    let cache = cache_in(&dir);
    let session = host.session_of("chat-week");
    {
        let link = link_to(&host, TOKEN);
        let hub = hub(&link, &host, &cache);
        let chat = hub.open(&session, "chat-week");
        let mut view = chat.view();
        until(&mut view, "attached", |v| v.source == Source::Server).await;
        // The server takes it and runs it; its answer never reaches this machine.
        host.mute_prompt_answers(true);
        chat.send("Did this arrive");
        eventually("the server to take it", || host.prompts_run().len() == 1).await;
        eventually("it to be on disk as gone out", || cache.load_queue(&host.url(), &session).iter().any(|k| k.tried)).await;
        link.shutdown();
    }
    host.mute_prompt_answers(false);
    // It stands in the chat as not sent (as after a doubt nobody could settle), and the
    // server no longer knows the id it came under.
    let mut kept = cache.load_queue(&host.url(), &session);
    assert_eq!(kept.len(), 1);
    kept[0].unsent = true;
    cache.save_queue(&host.url(), &session, "chat-week", &kept);
    host.forget_command_ids();
    host.set_paused(false);
    tokio::time::sleep(Duration::from_millis(300)).await;

    let link = link_to(&host, TOKEN);
    let hub = hub(&link, &host, &cache);
    let chat = hub.open(&session, "chat-week");
    let mut view = chat.view();
    let v = until(&mut view, "it to show as not sent", |v| v.source == Source::Server && !v.running && v.outbox.len() == 1 && v.outbox[0].state == OutState::NotSent).await;
    assert_eq!(count(&v, "U:Did this arrive"), 1, "the conversation has it");
    let attaches = host.attach_log().len();
    chat.retry(&v.outbox[0].id);
    until(&mut view, "Send again to find it in the chat", |v| v.outbox.is_empty()).await;
    assert!(host.attach_log().len() > attaches, "the chat was asked");
    tokio::time::sleep(Duration::from_millis(300)).await;
    assert_eq!(host.prompts_run().len(), 1, "nothing was sent a second time");
    assert!(cache.load_queue(&host.url(), &session).is_empty());
}

// The chat leaves its session at the very moment of Send: either Send says no and the words
// stay in the box, or they are on disk for the session the chat goes to.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_message_sent_as_the_chat_leaves_is_kept_or_refused_never_lost() {
    let host = FakeHost::start().await;
    let dir = tempfile::tempdir().unwrap();
    let cache = cache_in(&dir);
    let link = link_to(&host, TOKEN);
    let hub = hub(&link, &host, &cache);
    let session = host.session_of("chat-week");
    let chat = hub.open(&session, "chat-week");
    until(&mut chat.view(), "attached", |v| v.source == Source::Server).await;
    chat.abandon();
    let taken = chat.send("Just in time");
    chat.stopped().await;
    let kept = cache.load_queue(&host.url(), &session);
    assert_eq!(kept.iter().map(|k| (k.text.as_str(), k.unsent)).collect::<Vec<_>>(), if taken { vec![("Just in time", false)] } else { vec![] });
    assert!(!chat.send("Too late"), "a chat that has ended takes nothing");
    assert!(ran(&host).is_empty());
}

// Words that came back, sent again after a restart, are the same message to the server.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_message_that_came_back_keeps_its_id_through_a_restart() {
    let host = FakeHost::start().await;
    let dir = tempfile::tempdir().unwrap();
    let cache = cache_in(&dir);
    let link = link_to(&host, TOKEN);
    let session = host.session_of("chat-week");
    let first = hub(&link, &host, &cache);
    let chat = first.open(&session, "chat-week");
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;
    host.refuse_next_prompts(1);
    chat.send("Try me twice");
    let back = until(&mut view, "it to come back", |v| v.returned.len() == 1).await.returned[0].clone();
    assert!(back.same);
    chat.took_back(back.serial);
    chat.close();
    chat.stopped().await;
    assert!(cache.load_queue(&host.url(), &session).is_empty(), "the box has it now");

    let chat = hub(&link, &host, &cache).open(&session, "chat-week");
    chat.came_back(&back.text, &back.id);
    chat.send("Try me twice");
    eventually("it to run", || host.prompts_run().len() == 1).await;
    assert_eq!(host.prompts_run()[0].1, back.id);
}

/// The goodbye of a closed chat must reach the server before the hello of the same chat opened
/// again: the other way round the open chat hears nothing more and its messages are refused.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn a_chat_opened_again_at_once_stays_attached() {
    let host = FakeHost::start().await;
    let dir = tempfile::tempdir().unwrap();
    let cache = cache_in(&dir);
    let link = link_to(&host, TOKEN);
    let session = host.session_of("chat-week");
    let hub = hub(&link, &host, &cache);
    for round in 0..150 {
        let chat = hub.open(&session, "chat-week");
        until(&mut chat.view(), "attached", |v| v.source == Source::Server).await;
        chat.close();
        while chat.is_alive() {
            tokio::task::yield_now().await;
        }
        let again = hub.open(&session, "chat-week");
        until(&mut again.view(), "attached again", |v| v.source == Source::Server).await;
        // One more round trip: whatever was sent before it has been handled.
        let _ = link.request("sessions.list", None, serde_json::json!({})).await;
        assert!(host.is_attached(&session), "cut off in round {round}");
        again.close();
        again.stopped().await;
    }
}

/// The same, forced: the hello goes into the line the moment the chat counts as gone, from a
/// thread that does nothing but wait for that. Red on an idle machine too when the goodbye comes
/// any later than that moment.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn the_goodbye_is_in_the_line_before_a_chat_counts_as_gone() {
    let host = FakeHost::start().await;
    let dir = tempfile::tempdir().unwrap();
    let cache = cache_in(&dir);
    let link = link_to(&host, TOKEN);
    let session = host.session_of("chat-week");
    for round in 0..20 {
        let chat = hub(&link, &host, &cache).open(&session, "chat-week");
        until(&mut chat.view(), "attached", |v| v.source == Source::Server).await;
        let (link2, session2, chat2) = (link.clone(), session.clone(), chat.clone());
        let hello = std::thread::spawn(move || {
            while chat2.is_alive() {
                std::hint::spin_loop();
            }
            link2.request_ordered("sessions.attach", Some(&session2), serde_json::json!({}), WAIT);
        });
        chat.close();
        tokio::task::spawn_blocking(move || hello.join().unwrap()).await.unwrap();
        chat.stopped().await;
        tokio::time::sleep(Duration::from_millis(5)).await;
        let _ = link.request("sessions.list", None, serde_json::json!({})).await;
        assert!(host.is_attached(&session), "cut off in round {round}");
    }
}
