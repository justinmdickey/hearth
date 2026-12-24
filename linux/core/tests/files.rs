//! Files against the pretend server: the lists in their parts, what is in a file, a new name, a
//! pin and a delete.

mod common;

use hearth_core::api::{Api, ApiError};
use hearth_core::files::{Item, Kind};
use hearth_core::ServerUrl;
use hearth_fakehost::{FakeHost, TOKEN};

fn api(host: &FakeHost) -> Api {
    Api::new(ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned())
}

async fn named(api: &Api, name: &str) -> Item {
    let mut all = api.library("personal", Kind::File).await.unwrap();
    all.extend(api.library("personal", Kind::Page).await.unwrap());
    all.into_iter().find(|i| i.name == name).unwrap_or_else(|| panic!("no {name}"))
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn every_part_of_a_list_is_read_and_only_of_its_profile() {
    let host = FakeHost::start().await;
    let api = api(&host);
    let files = api.library("personal", Kind::File).await.unwrap();
    let pages = api.library("personal", Kind::Page).await.unwrap();
    // The pretend server gives four at a time.
    assert_eq!((files.len(), pages.len()), (6, 2));
    assert!(files.iter().all(|f| f.name != "minutes.md"));
    let work = api.library("work", Kind::File).await.unwrap();
    assert_eq!(work.iter().map(|f| f.name.as_str()).collect::<Vec<_>>(), ["minutes.md"]);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_name_with_a_space_is_found_and_opened() {
    let host = FakeHost::start().await;
    let api = api(&host);
    host.add_file("a+b/50% off #1?.txt", b"kept");
    for (name, start) in [("bed plan.png", &b"\x89PNG"[..]), ("beds this year.md", b"# Beds"), ("50% off #1?.txt", b"kept"), ("Seed table", b"<!doctype html>")] {
        let item = named(&api, name).await;
        assert!(api.item_bytes(&item).await.unwrap().starts_with(start), "{name}");
    }
    assert!(api.item_thumb(&named(&api, "bed plan.png").await, 80).await.unwrap().is_some());
    assert_eq!(api.item_thumb(&named(&api, "labels.pdf").await, 80).await.unwrap(), None);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_file_moves_with_its_new_name_and_a_taken_one_is_refused() {
    let host = FakeHost::start().await;
    let api = api(&host);
    let beds = named(&api, "beds.csv").await;
    let now = api.change_item(&beds, Some("all beds.csv"), None).await.unwrap();
    assert_eq!((now.name.as_str(), now.key.as_str()), ("all beds.csv", "garden/all beds.csv"));
    assert!(api.change_item(&now, None, Some(true)).await.unwrap().pinned);
    assert!(matches!(api.change_item(&now, Some("bed plan.png"), None).await, Err(ApiError::Server { status: 409, .. })));
    let page = named(&api, "Seed table").await;
    assert_eq!(api.change_item(&page, Some("Seeds / beds"), None).await.unwrap().name, "Seeds / beds");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_delete_is_done_once_and_a_second_one_is_no_problem() {
    let host = FakeHost::start().await;
    let api = api(&host);
    let beds = named(&api, "beds.csv").await;
    host.fail_next_file_changes(1);
    assert!(api.delete_item(&beds).await.is_err());
    assert!(host.library_names("personal").contains(&"beds.csv".to_owned()));
    api.delete_item(&beds).await.unwrap();
    api.delete_item(&beds).await.unwrap();
    assert!(!host.library_names("personal").contains(&"beds.csv".to_owned()));
    assert!(matches!(api.item_bytes(&beds).await, Err(ApiError::Server { status: 410, .. })));
}
