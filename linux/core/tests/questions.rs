//! Questions against the pretend server: asked in every profile, answered exactly once.

mod common;

use hearth_core::api::{Api, ApiError};
use hearth_core::projects::Features;
use hearth_core::questions::{Asked, Outcome, Questions, GONE, OFFLINE};
use hearth_core::ServerUrl;
use hearth_fakehost::{FakeHost, TOKEN};

fn api(host: &FakeHost) -> Api {
    Api::new(ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned())
}

async fn all(api: &Api) -> (Vec<Asked>, std::collections::HashSet<String>) {
    api.all_questions(&["personal".to_owned(), "work".to_owned()]).await.unwrap()
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_answer_is_taken_once_and_goes_into_the_chat() {
    let host = FakeHost::start().await;
    let api = api(&host);
    assert!(Features::from_json(&api.check().await.unwrap()).questions);
    host.ask_person("chat-beds", "q1", "What goes there?", &["Peas", "Beans"]);
    host.ask_person("chat-work", "q2", "Today?", &["Yes", "No"]);
    let (waiting, snoozed) = all(&api).await;
    assert_eq!(waiting.iter().map(|a| (a.profile.as_str(), a.q.id.as_str())).collect::<Vec<_>>(), [("personal", "q1"), ("work", "q2")]);
    assert!(snoozed.is_empty());
    let row = api.inbox("personal").await.unwrap().items.into_iter().find(|i| i.question.is_some()).unwrap();
    assert_eq!((row.chat.id.as_str(), row.question.unwrap().id.as_str()), ("chat-beds", "q1"));

    // Settle is refused, snooze is not.
    assert!(matches!(api.put_away("personal", "chat-beds", None).await, Err(ApiError::Server { status: 409, .. })));
    api.put_away("personal", "chat-beds", Some(Some(4_000_000_000_000))).await.unwrap();
    assert!(all(&api).await.1.contains("chat-beds"));

    // Refused for now: it still waits, and the server's words say why.
    host.refuse_answer(None);
    assert_eq!(api.answer_question(&waiting[0], "Peas").await, Outcome::Failed("The project is being shipped. Try again in a moment.".into()));
    assert_eq!(api.answer_question(&waiting[0], "Peas").await, Outcome::Taken);
    // The same answer again is the same call; another answer is too late.
    assert_eq!(api.answer_question(&waiting[0], "Peas").await, Outcome::Taken);
    assert_eq!(api.answer_question(&waiting[0], "Beans").await, Outcome::Settled { message: "This question was already answered.".into(), answer: Some("Peas".into()) });
    let mut other = waiting[1].clone();
    other.profile = "personal".into();
    assert_eq!(api.answer_question(&other, "Yes").await, Outcome::Settled { message: GONE.into(), answer: None });

    let list = api.questions("personal", Some("chat-beds")).await.unwrap();
    assert_eq!((list[0].waits(), list[0].answer.as_deref()), (false, Some("Peas")));
    let mut known = Questions::default();
    known.read_chat("chat-beds", "personal", list);
    assert!(known.cards("chat-beds").is_empty());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_answer_that_never_arrives_says_so() {
    let host = FakeHost::start().await;
    let api = api(&host);
    host.ask_person("chat-beds", "q1", "What goes there?", &["Peas", "Beans"]);
    let waiting = all(&api).await.0;
    drop(host);
    assert_eq!(api.answer_question(&waiting[0], "Peas").await, Outcome::Failed(OFFLINE.into()));
}
