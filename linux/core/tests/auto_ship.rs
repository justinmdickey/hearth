//! Auto ship against the pretend server: a yes counts only for the release files that were seen.

mod common;

use hearth_core::api::{Api, ApiError};
use hearth_core::auto_ship::{offered, paused, Answer, Wish};
use hearth_core::projects::{Features, Project};
use hearth_core::ServerUrl;
use hearth_fakehost::{FakeHost, TOKEN};

const RECIPES: &str = "proj-recipes";

async fn read(api: &Api) -> Project {
    api.project(RECIPES).await.unwrap().project
}

fn seen(p: &Project) -> Wish {
    Wish::On(p.release_files.as_ref().unwrap().version.clone())
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn auto_ship_goes_on_pauses_at_a_change_and_resumes_only_for_what_was_seen() {
    let host = FakeHost::start().await;
    let api = Api::new(ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned());
    let features = Features::from_json(&api.check().await.unwrap());
    let first = read(&api).await;
    assert!(offered(&first, &features) && !first.auto_ship);

    // The files change between the look and the yes: nothing is switched, and the change is named.
    host.change_release_file(RECIPES, "release.yml");
    let Answer::Changed(files) = api.set_auto_ship(RECIPES, &seen(&first)).await.unwrap() else { panic!("a yes to old files counted") };
    assert_eq!(files.changed, ["release.yml"]);
    assert!(!read(&api).await.auto_ship);

    let Answer::Done(on) = api.set_auto_ship(RECIPES, &Wish::On(files.version)).await.unwrap() else { panic!("the files did not change") };
    assert!(on.auto_ship && !paused(&on));

    host.change_release_file(RECIPES, "build.sh");
    let held = read(&api).await;
    assert!(paused(&held));
    assert_eq!(held.release_files.as_ref().unwrap().changed, ["build.sh"]);
    let Answer::Done(again) = api.set_auto_ship(RECIPES, &seen(&held)).await.unwrap() else { panic!("resumed with what was seen") };
    assert!(again.auto_ship && !paused(&again));

    // Off needs no look at anything.
    host.change_release_file(RECIPES, "build.sh");
    let Answer::Done(off) = api.set_auto_ship(RECIPES, &Wish::Off).await.unwrap() else { panic!("off is always possible") };
    assert!(!off.auto_ship);

    assert!(matches!(api.set_auto_ship("proj-none", &Wish::Off).await, Err(ApiError::Server { status: 404, .. })));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_older_server_offers_no_auto_ship() {
    let host = FakeHost::start().await;
    host.set_old_ship(true);
    let api = Api::new(ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned());
    let features = Features::from_json(&api.check().await.unwrap());
    assert!(!features.ship_chat && !offered(&read(&api).await, &features));
}
