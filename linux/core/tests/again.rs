//! Changing a message and trying it again, and questions on the side, against the pretend server.

mod common;

use common::*;
use hearth_core::again::{Again, Next, LOST};
use hearth_core::api::{Api, ApiError};
use hearth_core::attach::ChatCan;
use hearth_core::chat::{ChatView, Source};
use hearth_core::side::{Side, State};
use hearth_core::transcript::Block;
use hearth_core::ServerUrl;
use hearth_fakehost::{FakeHost, TOKEN};

fn api(host: &FakeHost) -> Api {
    Api::new(ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned())
}

/// What the person said, as it stands in the chat, with the entry of each.
fn said(v: &ChatView) -> Vec<(String, String)> {
    v.items.iter().filter_map(|i| if let Block::User { text, .. } = &i.block { Some((i.entry.clone(), text.clone())) } else { None }).collect()
}

/// Opens `message`, types `text` if there is some, and sends it as the app does.
async fn go(api: &Api, again: &mut Again, message: &str, text: Option<&str>) -> Result<(), ApiError> {
    if again.begin(message, text.is_some()) {
        let ask = api.again_ask("chat-week", "personal", message).await.unwrap();
        assert_ne!(again.asked(message, ask), Next::Nothing);
    }
    text.iter().for_each(|t| again.typed(t));
    let request = again.send().unwrap();
    let went = api.again("chat-week", "personal", &request).await;
    match &went {
        Ok(()) => again.sent(message),
        Err(e) => {
            again.failed(message, e);
        }
    }
    went
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_changed_message_stands_where_the_old_one_was() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-week", None);
    let mut view = chat.view();
    let v = until(&mut view, "attached", |v| v.source == Source::Server).await;
    let (first, was) = said(&v)[0].clone();
    let answers = v.items.len();
    let (api, mut again) = (api(&host), Again::default());

    let ask = api.again_ask("chat-week", "personal", &first).await.unwrap();
    assert!(ask.ok && !ask.changed);
    assert_eq!(ask.text, was);

    go(&api, &mut again, &first, Some("Plan only Monday.")).await.unwrap();
    let v = until(&mut view, "the new one is answered", |v| !v.running && said(v).iter().any(|s| s.1 == "Plan only Monday.") && v.items.len() == 2).await;
    let now = said(&v);
    assert_eq!(now.len(), 1, "the old one is out: {now:?}");
    assert_eq!(v.versions.number(&now[0].0), Some(2));
    let older = v.versions.older(&now[0].0);
    assert_eq!((older.len(), older[0].len()), (1, answers), "the old one is there to look at, with its answer");
    assert!(matches!(&older[0][0].block, Block::User { text, .. } if *text == was));

    // And once more, as it is: a third version, and the words are not sent along.
    go(&api, &mut again, &now[0].0, None).await.unwrap();
    let v = until(&mut view, "version 3", |v| !v.running && said(v).first().is_some_and(|s| v.versions.number(&s.0) == Some(3)) && v.items.len() == 2).await;
    let entry = said(&v)[0].0.clone();
    assert_eq!(v.versions.older(&entry).len(), 2);
    assert_eq!(host.again_calls().last().unwrap().2, None);

    // Opened afresh, the chat reads the same.
    let chat = open(&link, &host, "chat-week", None);
    let mut fresh = chat.view();
    let f = until(&mut fresh, "attached again", |v| v.source == Source::Server).await;
    assert_eq!((said(&f), f.items.len(), f.versions.older(&entry).len()), (said(&v), 2, 2));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_change_whose_answer_was_lost_goes_once() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-week", None);
    let mut view = chat.view();
    let v = until(&mut view, "attached", |v| v.source == Source::Server).await;
    let first = said(&v)[0].0.clone();
    let (api, mut again) = (api(&host), Again::default());
    host.lose_again(1);
    assert_eq!(go(&api, &mut again, &first, Some("Plan Tuesday")).await, Err(ApiError::Unreachable));
    let open = again.open().unwrap();
    assert_eq!((open.problem.as_deref(), open.text.as_str(), open.sending), (Some(LOST), "Plan Tuesday", false));

    go(&api, &mut again, &first, Some("Plan Tuesday")).await.unwrap();
    assert!(again.open().is_none());
    let calls = host.again_calls();
    assert_eq!((calls.len(), &calls[0].1), (2, &calls[1].1), "the same request");
    assert_eq!(host.said("chat-week").iter().filter(|s| s.1 == "Plan Tuesday").count(), 1);

    // Or the new version comes in by itself: that is the answer.
    let v = until(&mut view, "the new one", |v| !v.running && said(v).iter().any(|s| s.1 == "Plan Tuesday")).await;
    assert!(again.begin(&first, true));
    assert!(again.arrived(&v.versions), "what was open went already");
    assert!(again.open().is_none());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn while_the_chat_works_or_cannot_nothing_goes_back() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-week", None);
    let mut view = chat.view();
    let v = until(&mut view, "attached", |v| v.source == Source::Server).await;
    let first = said(&v)[0].0.clone();
    let api = api(&host);
    let can = api.can("chat-week", "personal").await.unwrap();
    assert!(v.versions.may(&first, &can, true, false));
    assert!(!v.versions.may(&first, &can, false, false), "offline");
    assert!(!v.versions.may(&first, &can, true, true), "while it works");
    assert!(!v.versions.may("", &can, true, false), "not stored yet");
    assert!(!v.versions.may(&first, &ChatCan::default(), true, false), "an older server");

    host.set_chunk_ms(40);
    chat.send("Tell me a long story");
    until(&mut view, "a run", |v| v.running && v.outbox.is_empty()).await;
    let ask = api.again_ask("chat-week", "personal", &first).await.unwrap();
    let mut again = Again::default();
    again.begin(&first, true);
    assert_eq!(again.asked(&first, ask), Next::Say("Stop the chat first".into()));
    assert!(again.open().is_none());

    host.never_again("This chat can\u{2019}t go back");
    let can = api.can("chat-week", "personal").await.unwrap();
    assert!(!v.versions.may(&first, &can, true, false));
}

#[tokio::test]
async fn a_question_on_the_side_stays_out_of_the_chat() {
    let host = FakeHost::start().await;
    let (api, mut side) = (api(&host), Side::default());
    assert!(api.can("chat-week", "personal").await.unwrap().side.unwrap().ok);
    let before = host.said("chat-week");
    side.ask_page("Which day is free?");
    let (words, id) = side.ask().unwrap();
    assert_eq!(side.ask(), None, "once");
    let q = api.ask_side("chat-week", "personal", &words, &id).await.unwrap();
    let same = api.ask_side("chat-week", "personal", &words, &id).await.unwrap();
    assert_eq!(q.id, same.id);
    side.asked(&words, q.clone());
    assert_eq!(side.one().unwrap().state, State::Running);
    let busy = api.ask_side("chat-week", "personal", "And another?", "request-2").await.unwrap_err();
    assert_eq!(busy.plain(), "One question at a time. Wait for the answer.");
    let answered = loop {
        let q = api.side_question(&q.id, "personal").await.unwrap();
        if q.state != State::Running {
            break q;
        }
        tokio::time::sleep(std::time::Duration::from_millis(5)).await;
    };
    assert!(answered.answer.contains("It stays out of the chat."));
    side.keep(answered);
    assert_eq!(host.said("chat-week"), before);
    assert_eq!(api.sides("chat-week", "personal").await.unwrap().len(), 1);

    // A chat of its own, and the same one when asked again; then it is let go.
    let chat = api.side_to_chat(&q.id, "personal").await.unwrap();
    assert_eq!(api.side_to_chat(&q.id, "personal").await.unwrap(), chat);
    api.discard_side(&q.id, "personal").await.unwrap();
    assert!(matches!(api.side_question(&q.id, "personal").await, Err(ApiError::Server { status: 404, .. })));
    assert_eq!(api.sides("chat-week", "personal").await.unwrap(), Vec::new());
}
