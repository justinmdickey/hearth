//! Reminders against the pretend server: they wait in the Inbox until seen, settled or put away.

mod common;

use hearth_core::api::Api;
use hearth_core::inbox::{Inbox, Kind};
use hearth_core::projects::Features;
use hearth_core::questions::Noted;
use hearth_core::reminders::Reminders;
use hearth_core::ServerUrl;
use hearth_fakehost::{FakeHost, TOKEN};

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn one_that_came_while_the_app_was_away_is_found_and_goes_once_seen() {
    let host = FakeHost::start().await;
    let api = Api::new(ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned());
    assert!(Features::from_json(&api.check().await.unwrap()).reminders);
    let profiles = ["work".to_owned(), "personal".to_owned()];
    let (mut r, mut noted) = (Reminders::default(), Noted::default());

    host.remind("Call the bank", 0);
    r.reading();
    r.read(&api.inbox_chats(&profiles).await.unwrap());
    let up = r.say(&mut noted).1;
    assert_eq!(up.iter().map(|w| (w.chat.title.as_str(), w.reminder.text.as_str())).collect::<Vec<_>>(), [("Reminders", "Call the bank")]);
    let chat = up[0].chat.id.clone();
    let mut inbox = Inbox::of("personal");
    inbox.read(api.inbox("personal").await.unwrap(), 0);
    assert!(inbox.rows(&[], 0, &|_| 0).iter().any(|r| r.kind == Kind::Reminder && r.second == "Call the bank"));

    // Put away it is not said; the snooze's end brings the same one back.
    api.put_away("personal", &chat, Some(Some(4_000_000_000_000))).await.unwrap();
    r.reading();
    r.read(&api.inbox_chats(&profiles).await.unwrap());
    assert_eq!(r.say(&mut noted), (vec![chat.clone()], vec![]));
    api.put_away("personal", &chat, Some(None)).await.unwrap();
    r.reading();
    r.read(&api.inbox_chats(&profiles).await.unwrap());
    assert_eq!(r.say(&mut noted).1.len(), 1);

    api.mark_read(&chat).await.unwrap();
    r.reading();
    r.read(&api.inbox_chats(&profiles).await.unwrap());
    assert_eq!(r.say(&mut noted), (vec![chat], vec![]));
}
