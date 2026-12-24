//! The Inbox against the pretend server: its list, settle, snooze and wake, and answering a
//! question without its chat.

mod common;

use hearth_core::api::{Api, ApiError};
use hearth_core::inbox::{Entry, Inbox, Kind};
use hearth_core::projects::Features;
use hearth_core::ServerUrl;
use hearth_fakehost::{FakeHost, TOKEN};

fn api(host: &FakeHost) -> Api {
    Api::new(ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned())
}

async fn kinds(api: &Api, profile: &str) -> Vec<(String, Kind)> {
    let list = api.inbox(profile).await.unwrap();
    let now = list.at;
    let mut inbox = Inbox::of(profile);
    inbox.read(list, now);
    inbox
        .entries(inbox.rows(&[], now, &|_| 0))
        .into_iter()
        .filter_map(|e| match e {
            Entry::Line(r) => Some((r.chat, r.kind)),
            _ => None,
        })
        .collect()
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn settle_snooze_wake_and_an_answer_move_the_rows() {
    let host = FakeHost::start().await;
    let api = api(&host);
    assert!(Features::from_json(&api.check().await.unwrap()).inbox);
    host.fill_inbox();
    let of = |c: &str, k: Kind| (c.to_owned(), k);
    let rows = kinds(&api, "personal").await;
    for want in [of("chat-beds", Kind::Approval), of("chat-units", Kind::Approval), of("chat-week", Kind::Failed), of("chat-shopping", Kind::Working), of("chat-sourdough", Kind::Done), of("chat-bike", Kind::Snoozed)] {
        assert!(rows.contains(&want), "{want:?} is not in {rows:?}");
    }
    // Another profile's questions are not in this list.
    assert!(rows.iter().all(|(c, _)| c != "chat-work"));
    assert_eq!(api.inbox("work").await.unwrap().counts.needs_you, 1);

    api.put_away("personal", "chat-week", None).await.unwrap();
    api.put_away("personal", "chat-sourdough", Some(Some(4_000_000_000_000))).await.unwrap();
    api.put_away("personal", "chat-bike", Some(None)).await.unwrap();
    let rows = kinds(&api, "personal").await;
    assert!(!rows.iter().any(|(c, _)| c == "chat-week" || c == "chat-bike"));
    assert!(rows.contains(&of("chat-sourdough", Kind::Snoozed)));
    // A chat that asks can be neither settled nor snoozed; a chat of another profile is not found.
    assert!(matches!(api.put_away("personal", "chat-units", None).await, Err(ApiError::Server { status: 409, .. })));
    assert!(matches!(api.put_away("work", "chat-units", None).await, Err(ApiError::Server { status: 404, .. })));

    assert!(api.answer_approval("inb-3", false).await.unwrap());
    // The second answer finds nothing: it was answered already.
    assert!(!api.answer_approval("inb-3", true).await.unwrap());
    assert!(!kinds(&api, "personal").await.iter().any(|(c, _)| c == "chat-units"));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_chat_that_was_looked_at_leaves_done() {
    let host = FakeHost::start().await;
    let api = api(&host);
    host.fill_inbox();
    let done = ("chat-sourdough".to_owned(), Kind::Done);
    assert!(kinds(&api, "personal").await.contains(&done));
    api.mark_read("chat-sourdough").await.unwrap();
    assert!(!kinds(&api, "personal").await.contains(&done));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_older_server_has_no_inbox() {
    let host = FakeHost::start().await;
    host.set_no_inbox();
    let api = api(&host);
    assert!(!Features::from_json(&api.check().await.unwrap()).inbox);
    assert!(api.inbox("personal").await.is_err());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_connectors_tool_is_always_allowed_and_asked_about_again() {
    let host = FakeHost::start().await;
    let api = api(&host);
    host.connector_asks();
    let list = api.inbox("personal").await.unwrap();
    let asks: Vec<_> = list.items.iter().filter_map(|i| i.asked.as_ref()?.connector.clone()).collect();
    assert_eq!(asks.iter().map(|a| a.may_always()).collect::<Vec<_>>(), [true, false]);
    assert!(api.set_always("personal", &asks[0], true).await.is_err(), "the pretend server refuses the first");
    assert!(host.always().is_empty());
    api.set_always("personal", &asks[0], true).await.unwrap();
    assert_eq!(host.always(), [("personal".to_owned(), "Example_Mail".to_owned(), "send_message".to_owned())]);
    api.set_always("personal", &asks[0], false).await.unwrap();
    assert!(host.always().is_empty());
}
