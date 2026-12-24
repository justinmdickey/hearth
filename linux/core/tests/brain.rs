//! The brain against the pretend server: what is kept in a profile, saving it without writing
//! over somebody else's text, and the automations.

mod common;

use hearth_core::api::{Api, ApiError};
use hearth_core::brain::{Automation, Item, Kind, Saved, Schedule};
use hearth_core::ServerUrl;
use hearth_fakehost::{FakeHost, TOKEN};

fn api(host: &FakeHost) -> Api {
    Api::new(ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned())
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn each_profile_has_its_own() {
    let host = FakeHost::start().await;
    let api = api(&host);
    assert_eq!(api.brain("personal", Kind::Memory).await.unwrap().len(), 5);
    let work = api.brain("work", Kind::Memory).await.unwrap();
    assert_eq!(work.iter().map(|m| m.text.as_str()).collect::<Vec<_>>(), ["Minutes go out on the same day."]);
    let skills = api.brain("personal", Kind::Skills).await.unwrap();
    assert_eq!(skills.iter().map(|s| (s.name.as_str(), s.on)).collect::<Vec<_>>(), [("Plant labels", true), ("Bread baker", false)]);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_text_changed_elsewhere_is_not_overwritten() {
    let host = FakeHost::start().await;
    let api = api(&host);
    let (note, version) = api.brain_item("personal", Kind::Knowledge, "tools").await.unwrap();
    host.change_brain("knowledge", "tools", "body", "Moved to the garage");
    let mine = Item { text: "Mine".into(), ..note.clone() };
    let Saved::Changed { text, version: theirs } = api.save_brain_item("personal", Kind::Knowledge, &mine, Some(&note), Some(&version)).await.unwrap() else { panic!("it was written over") };
    assert_eq!((text.as_str(), host.brain_item("knowledge", "tools").unwrap()["body"].as_str()), ("Moved to the garage", Some("Moved to the garage")));
    // Seen and chosen: now it may be written.
    assert_eq!(api.save_brain_item("personal", Kind::Knowledge, &mine, Some(&note), Some(&theirs)).await.unwrap(), Saved::Done(mine.clone()));
    assert_eq!(host.brain_item("knowledge", "tools").unwrap()["body"], "Mine");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_new_memory_can_be_forgotten_and_brought_back() {
    let host = FakeHost::start().await;
    let api = api(&host);
    let new = Item { text: "The ladder is at the neighbors’".into(), ..Item::default() };
    let Saved::Done(made) = api.save_brain_item("personal", Kind::Memory, &new, None, None).await.unwrap() else { panic!() };
    assert!(!made.id.is_empty() && made.group == "fact" && made.text == new.text);
    host.fail_next_brain_changes(1);
    assert!(api.delete_from_brain("personal", "memory", &made.id).await.is_err());
    api.delete_from_brain("personal", "memory", &made.id).await.unwrap();
    api.delete_from_brain("personal", "memory", &made.id).await.unwrap();
    assert_eq!(api.save_brain_item("personal", Kind::Memory, &made, Some(&made), None).await.unwrap(), Saved::Done(made.clone()));
    assert_eq!(api.brain("personal", Kind::Memory).await.unwrap().last(), Some(&made));
    let nameless = api.save_brain_item("personal", Kind::Skills, &Item::default(), None, None).await;
    assert!(matches!(nameless, Err(ApiError::Server { status: 400, .. })));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_automation_is_made_changed_and_run() {
    let host = FakeHost::start().await;
    let api = api(&host);
    let all = api.automations("personal").await.unwrap();
    assert_eq!(all.iter().map(Automation::when_line).collect::<Vec<_>>(), ["Sunday · 6:00 PM", "Failed · Day 1 of the month at 7:00 AM", "Friday, March 6 at 9:00 AM", "Done · Monday, March 2 at 6:00 PM"]);
    let bank = &all[2];
    let changed = api.change_automation("personal", &Automation { prompt: "Call them".into(), on: false, ..bank.clone() }, bank).await.unwrap();
    assert_eq!((changed.prompt.as_str(), changed.once.as_deref(), changed.remind, changed.on), ("Call them", Some("2026-03-06T09:00"), true, false), "one that runs once keeps its time");
    let seeds = &all[1];
    let on = api.change_automation("personal", &Automation { on: true, ..seeds.clone() }, seeds).await.unwrap();
    assert!(on.on);
    assert_eq!(host.brain_item("automations", "seed-stock").unwrap()["schedule"], "0 7 1 * *", "its own time stays");
    let new = Automation { name: "Water".into(), prompt: "Say which beds are dry".into(), schedule: Schedule::default().cron(), only_problems: true, ..Automation::default() };
    let made = api.create_automation("personal", &new).await.unwrap();
    assert_eq!((made.on, made.only_problems, made.when_line().as_str(), made.chat.clone()), (false, true, "Every day · 8:00 AM", None));
    assert_eq!(api.run_automation("personal", &made.id).await.unwrap().as_deref(), Some("chat-week"));
    api.delete_from_brain("personal", "automations", &made.id).await.unwrap();
    assert_eq!(api.automations("personal").await.unwrap().len(), 4);
}
