//! Files on a message, against the pretend server.

mod common;

use std::path::{Path, PathBuf};
use std::time::Duration;

use common::*;
use hearth_core::api::Api;
use hearth_core::attach::{self, BoxFile, Limits, SentFile};
use hearth_core::chat::{OutState, Source};
use hearth_core::projects::Features;
use hearth_core::transcript::Block;
use hearth_core::ServerUrl;
use hearth_fakehost::{FakeHost, TOKEN};

const FAST: [u64; 3] = [5, 5, 5];

fn dir(name: &str) -> PathBuf {
    let d = std::env::temp_dir().join(format!("hearth-attach-{name}-{}", std::process::id()));
    std::fs::create_dir_all(&d).unwrap();
    d
}

fn write(dir: &Path, name: &str, size: usize) -> (PathBuf, Vec<u8>) {
    let bytes: Vec<u8> = (0..size).map(|i| (i * 7 % 251) as u8).collect();
    let path = dir.join(name);
    std::fs::write(&path, &bytes).unwrap();
    (path, bytes)
}

fn api(host: &FakeHost) -> Api {
    Api::new(ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned())
}

async fn send_up(api: &Api, f: BoxFile) -> (BoxFile, Vec<u64>) {
    let (mut last, mut steps) = (f.clone(), Vec::new());
    api.attach_waiting(f, &FAST, |f| {
        steps.push(f.received);
        last = f.clone();
    })
    .await;
    (last, steps)
}

#[tokio::test]
async fn a_file_goes_up_in_parts_and_on_from_a_break() {
    let (host, d) = (FakeHost::start().await, dir("parts"));
    let (path, bytes) = write(&d, "Trail map.pdf", 2_500_000);
    let f = attach::take(&path, 3_000_000, "personal").unwrap();
    assert_eq!((f.name.as_str(), f.size), ("Trail map.pdf", 2_500_000));
    host.break_next_parts(2);
    let (f, steps) = send_up(&api(&host), f).await;
    assert!(f.ready && f.problem.is_none(), "{f:?}");
    assert_eq!(steps, [0, 0, 1_000_000, 1_750_000, 2_500_000], "what arrived before a break is not sent again");
    assert_eq!(f.sent.as_ref().unwrap().kind, "application/pdf");
    assert!(host.uploads() == vec![("Trail map.pdf".to_owned(), bytes, None)], "whole and in order");
    // Taken out of the message: the server need not keep it.
    api(&host).unattach(&f).await;
    assert_eq!(host.upload_calls().1, [f.sent.unwrap().id]);
    std::fs::remove_dir_all(d).unwrap();
}

#[tokio::test]
async fn an_upload_that_gets_nowhere_stops_and_can_be_tried_again() {
    let (host, d) = (FakeHost::start().await, dir("stops"));
    let (path, _) = write(&d, "a.csv", 1000);
    let f = attach::take(&path, 3_000_000, "personal").unwrap();
    host.stick_parts(true);
    let (f, _) = send_up(&api(&host), f).await;
    assert_eq!((f.problem.as_deref(), f.again), (Some(attach::STOPPED), true));
    assert_eq!(host.upload_calls().0, 1, "a server that takes nothing is not asked for ever");
    host.stick_parts(false);
    host.break_next_parts(20);
    let (f, _) = send_up(&api(&host), f).await;
    assert_eq!((f.problem.as_deref(), f.again), (Some(attach::STOPPED), true));
    assert_eq!(host.upload_calls().0, 5, "three more tries");
    host.break_next_parts(0);
    let (f, _) = send_up(&api(&host), f).await;
    assert!(f.ready);
    assert_eq!(host.uploads().len(), 1, "one file under one id");
    std::fs::remove_dir_all(d).unwrap();
}

#[tokio::test]
async fn a_file_that_changed_is_not_sent_as_a_mix() {
    let (host, d) = (FakeHost::start().await, dir("changed"));
    let (path, _) = write(&d, "log.txt", 2_500_000);
    let f = attach::take(&path, 3_000_000, "personal").unwrap();
    let mut wrote = false;
    let mut last = None;
    api(&host)
        .attach_waiting(f, &FAST, |f| {
            if f.received > 0 && !wrote {
                wrote = true;
                std::fs::write(&path, vec![1u8; 2_400_000]).unwrap();
            }
            last = Some(f.clone());
        })
        .await;
    let f = last.unwrap();
    assert!(!f.ready && !f.again, "{f:?}");
    assert_eq!(f.problem.as_deref(), Some("log.txt changed. Attach it again."));
    // As long as before, but written again since.
    let (same, _) = write(&d, "same.txt", 900);
    let g = attach::take(&same, 3_000_000, "personal").unwrap();
    std::fs::File::open(&same).unwrap().set_modified(std::time::SystemTime::now() + Duration::from_secs(5)).unwrap();
    let (g, _) = send_up(&api(&host), g).await;
    assert_eq!((g.ready, g.problem.as_deref()), (false, Some("same.txt changed. Attach it again.")));
    std::fs::remove_file(&path).unwrap();
    let (f, _) = send_up(&api(&host), BoxFile { received: 0, ..f }).await;
    assert_eq!(f.problem.as_deref(), Some("Couldn\u{2019}t read log.txt"));
    std::fs::remove_dir_all(d).unwrap();
}

#[test]
fn what_cannot_come_says_why() {
    let d = dir("no");
    let (big, _) = write(&d, "big.bin", 3000);
    let no = |p: &Path| attach::take(p, 2000, "personal").unwrap_err();
    assert_eq!(no(&big), "big.bin is 3 KB. The limit is 2 KB.");
    assert_eq!(no(&d.join("gone.txt")), "Couldn\u{2019}t read gone.txt");
    std::fs::create_dir_all(d.join("Photos")).unwrap();
    assert_eq!(no(&d.join("Photos")), "Photos is a folder");
    assert_eq!(no(Path::new("/dev/zero")), "Couldn\u{2019}t read zero", "something that never ends is not a file");
    std::fs::remove_dir_all(d).unwrap();
}

#[tokio::test]
async fn the_server_says_what_it_takes() {
    let host = FakeHost::start().await;
    let features = Features::from_json(&api(&host).check().await.unwrap());
    assert_eq!(features.files, Some(Limits { bytes: 3_000_000, files: 3 }));
    assert_eq!(api(&host).can("chat-week", "personal").await.unwrap().no_files(), None);
    host.no_files_because("This profile has no files");
    assert_eq!(api(&host).can("chat-week", "personal").await.unwrap().no_files().as_deref(), Some("This profile has no files"));
    host.without_files();
    assert_eq!(Features::from_json(&api(&host).check().await.unwrap()).files, None);
}

async fn uploaded(host: &FakeHost, d: &Path, name: &str) -> SentFile {
    let (path, _) = write(d, name, 1200);
    send_up(&api(host), attach::take(&path, 3_000_000, "personal").unwrap()).await.0.sent.unwrap()
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn files_go_with_a_message_once_and_stand_on_it() {
    let (host, d) = (FakeHost::start().await, dir("send"));
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-week", None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;
    let file = uploaded(&host, &d, "Plan.pdf").await;
    assert!(chat.send_all("What is in here?", Vec::new(), vec![file.clone()]));
    let v = until(&mut view, "stored and answered", |v| !v.running && v.outbox.is_empty() && v.items.len() == 4).await;
    let Block::User { text, files, .. } = &v.items[2].block else { panic!("the person's message") };
    assert_eq!((text.as_str(), files), ("What is in here?", &vec![file.clone()]));
    assert_eq!(host.uploads()[0].2.as_deref(), Some("chat-week"));

    // A file alone is a message too, and one that waits behind a run is one message, not two.
    host.set_chunk_ms(40);
    chat.send("Tell me a long story");
    until(&mut view, "a run", |v| v.running && v.outbox.is_empty()).await;
    let second = uploaded(&host, &d, "Costs.csv").await;
    chat.send_all("", Vec::new(), vec![second.clone()]);
    let v = until(&mut view, "it waits", |v| v.outbox.iter().any(|o| o.state == OutState::Waiting)).await;
    assert_eq!(v.outbox[0].files, vec![second.clone()]);
    tokio::time::sleep(Duration::from_millis(100)).await;
    assert_eq!(view.borrow().queued_elsewhere, Vec::<String>::new(), "it is not shown a second time under its file's name");
    host.set_chunk_ms(1);
    let v = until(&mut view, "it is stored", |v| !v.running && v.outbox.is_empty()).await;
    assert!(v.items.iter().any(|i| matches!(&i.block, Block::User { text, files, .. } if text.is_empty() && *files == vec![second.clone()])));
    assert_eq!(host.prompts_run().len(), 3);
    std::fs::remove_dir_all(d).unwrap();
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_refused_message_gives_its_files_back() {
    let (host, d) = (FakeHost::start().await, dir("refused"));
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-week", None);
    let mut view = chat.view();
    until(&mut view, "attached", |v| v.source == Source::Server).await;
    let file = uploaded(&host, &d, "Plan.pdf").await;
    host.forget_uploads();
    chat.send_all("Read this", Vec::new(), vec![file.clone()]);
    let v = until(&mut view, "it to come back", |v| !v.returned.is_empty()).await;
    assert_eq!((v.returned[0].text.as_str(), &v.returned[0].files), ("Read this", &vec![file]));
    assert_eq!(v.notice.as_deref(), Some("A file is not on the server any more. Attach it again."));
    assert!(v.outbox.is_empty() && host.prompts_run().is_empty());
    std::fs::remove_dir_all(d).unwrap();
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn files_wait_for_the_connection_and_outlive_the_app() {
    let (host, d) = (FakeHost::start().await, dir("offline"));
    let cache = hearth_core::cache::Cache::at(d.join("cache"));
    let file = uploaded(&host, &d, "Plan.pdf").await;
    {
        host.set_paused(true);
        let link = link_to(&host, TOKEN);
        let chat = open(&link, &host, "chat-week", Some(cache.clone()));
        let mut view = chat.view();
        chat.send_all("", Vec::new(), vec![file.clone()]);
        until(&mut view, "it waits", |v| v.outbox.len() == 1).await;
        chat.close();
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    // Another start of the app, still offline: it is there, with its file.
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-week", Some(cache));
    let mut view = chat.view();
    let v = until(&mut view, "it was kept", |v| v.outbox.len() == 1).await;
    assert_eq!(v.outbox[0].files, vec![file.clone()]);
    host.set_paused(false);
    let v = until(&mut view, "it goes out in the next run of the app", |v| v.source == Source::Server && !v.running && v.outbox.is_empty() && v.items.len() == 4).await;
    assert!(matches!(&v.items[2].block, Block::User { files, .. } if *files == vec![file.clone()]));
    assert_eq!(host.prompts_run().len(), 1);
    std::fs::remove_dir_all(d).unwrap();
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_message_taken_back_before_it_went_gives_its_files_back() {
    let (host, d) = (FakeHost::start().await, dir("cancel"));
    let file = uploaded(&host, &d, "Plan.pdf").await;
    host.set_paused(true);
    let link = link_to(&host, TOKEN);
    let chat = open(&link, &host, "chat-week", None);
    let mut view = chat.view();
    chat.send_all("Look", Vec::new(), vec![file.clone()]);
    let v = until(&mut view, "it waits", |v| v.outbox.len() == 1).await;
    chat.cancel(&v.outbox[0].id);
    let v = until(&mut view, "it is back", |v| v.outbox.is_empty() && !v.returned.is_empty()).await;
    assert_eq!((v.returned[0].text.as_str(), &v.returned[0].files), ("Look", &vec![file]));
    std::fs::remove_dir_all(d).unwrap();
}
