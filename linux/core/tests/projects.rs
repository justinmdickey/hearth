//! Projects against the pretend server: the list, a page, changes, checks and Ship, and the
//! refusals that keep Ship honest.

mod common;

use common::*;
use hearth_core::api::{Api, ApiError};
use hearth_core::link::LinkState;
use hearth_core::projects::{self, CheckStatus, DiffPiece, Features, Projects, State};
use hearth_core::wire::Push;
use hearth_core::ServerUrl;
use hearth_fakehost::{FakeHost, TOKEN};
use serde_json::json;

fn api(host: &FakeHost) -> Api {
    Api::new(ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned())
}

/// Feeds project pushes into `all` until `want` holds.
async fn pushed(pushes: &mut tokio::sync::broadcast::Receiver<Push>, all: &mut Projects, what: &str, want: impl Fn(&Projects) -> bool) {
    let end = tokio::time::Instant::now() + WAIT;
    while !want(all) {
        if let Push::Projects(frame) = tokio::time::timeout_at(end, pushes.recv()).await.unwrap_or_else(|_| panic!("timed out waiting for {what}")).unwrap() {
            let _ = all.on_push(&frame);
        }
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_list_is_one_profiles_projects_most_urgent_first() {
    let host = FakeHost::start().await;
    let api = api(&host);
    let features = Features::from_json(&api.check().await.unwrap());
    assert!(features.projects && features.ship && features.ready);
    let all = Projects::new("personal", api.projects("personal").await.unwrap());
    let names: Vec<&str> = all.list.iter().map(|p| p.name.as_str()).collect();
    assert_eq!(names[..5], ["Garden planner", "Recipe box", "Field guide", "Club site", "Star atlas"]);
    assert_eq!(all.list.len(), 8);
    assert!(all.list.iter().all(|p| p.profile.as_deref() == Some("personal")));
    assert_eq!(api.projects("work").await.unwrap().len(), 1);

    // A server from before projects says so, and the app shows none.
    host.set_no_projects(true);
    assert!(!Features::from_json(&api.check().await.unwrap()).projects);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_project_page_has_its_chats_and_a_new_chat_joins_them() {
    let host = FakeHost::start().await;
    let api = api(&host);
    let page = api.project("proj-recipes").await.unwrap();
    assert_eq!(page.project.name, "Recipe box");
    assert_eq!(page.chats.iter().map(|c| c.title.as_str()).collect::<Vec<_>>(), vec!["Cups to grams", "Add a shopping list"]);
    assert!(page.chats.iter().all(|c| c.project_id.as_deref() == Some("proj-recipes")));

    let new = api.create_chat("personal", Some("proj-recipes"), None, None).await.unwrap();
    assert_eq!(new.project_id.as_deref(), Some("proj-recipes"));
    let list = api.chats("personal").await.unwrap();
    assert!(!list.iter().any(|c| c.id == new.id), "a chat without a message is only on its project's page");
    let shown = projects::page_chats(&api.project("proj-recipes").await.unwrap().chats, &list, "proj-recipes", &Default::default());
    assert_eq!(shown.len(), 3);
    assert_eq!(api.project("proj-recipes").await.unwrap().project.chat_count, 3);

    // No chat in a project whose files are still downloading, and the app does not offer one.
    let atlas = api.project("proj-atlas").await.unwrap().project;
    assert!(!atlas.can_new_chat());
    assert!(matches!(api.create_chat("personal", Some("proj-atlas"), None, None).await, Err(ApiError::Server { status: 409, .. })));
    assert!(matches!(api.project("proj-nowhere").await, Err(ApiError::Server { status: 404, .. })));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_new_project_appears_in_the_list_by_push() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    link_until(&link, "online", LinkState::is_online).await;
    let mut pushes = link.subscribe();
    let api = api(&host);
    let mut all = Projects::new("personal", api.projects("personal").await.unwrap());
    let made = api.create_project("personal", "  Bird log ").await.unwrap();
    assert_eq!((made.name.as_str(), made.state), ("Bird log", State::Idle));
    pushed(&mut pushes, &mut all, "the new project", |a| a.by_id(&made.id).is_some()).await;
    assert_eq!(projects::state_line(all.by_id(&made.id).unwrap(), 0, 0).0, "New · no changes yet");
    // The same name twice and an empty name are refused in a sentence.
    assert!(matches!(api.create_project("personal", "bird log").await, Err(ApiError::Server { status: 409, ref message, .. }) if message.contains("already")));
    assert!(matches!(api.create_project("personal", "   ").await, Err(ApiError::Server { status: 400, .. })));
    // A project of another profile does not join this list.
    api.create_project("work", "Shift swaps").await.unwrap();
    api.create_project("personal", "Marker").await.unwrap();
    pushed(&mut pushes, &mut all, "the marker", |a| a.list.iter().any(|p| p.name == "Marker")).await;
    assert!(all.list.iter().all(|p| p.name != "Shift swaps"));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn changes_and_a_files_diff_are_read() {
    let host = FakeHost::start().await;
    let api = api(&host);
    let changes = api.project_changes("proj-recipes").await.unwrap();
    assert_eq!(changes.totals.files, 5);
    assert_eq!(changes.files[0].name(), "units.rs", "the most changed file is first");
    assert_eq!(changes.files.last().unwrap().tag(), Some("Not text"));
    let renamed = changes.files.iter().find(|f| f.status == "renamed").unwrap();
    assert_eq!(renamed.line(), "src/ · was store.rs");

    let diff = api.project_diff("proj-recipes", "src/list.rs").await.unwrap();
    let pieces = projects::diff_pieces(&diff.diff);
    assert_eq!(pieces[..2], [DiffPiece::Gap(3), DiffPiece::Place("Lines 4 to 12".into())]);
    assert!(pieces.contains(&DiffPiece::Line('-', "    pub unit: String,".into())));
    assert!(pieces.contains(&DiffPiece::Line('+', "    pub unit: Unit,".into())));
    assert!(pieces.iter().any(|p| matches!(p, DiffPiece::Gap(_))));
    assert!(api.project_diff("proj-recipes", "assets/icon.png").await.unwrap().binary);
    assert!(matches!(api.project_diff("proj-recipes", "no/such.rs").await, Err(ApiError::Server { status: 404, .. })));
    assert!(matches!(api.project_changes("proj-atlas").await, Err(ApiError::Server { status: 409, .. })));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_check_command_runs_only_after_it_was_accepted_as_written() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    link_until(&link, "online", LinkState::is_online).await;
    let mut pushes = link.subscribe();
    let api = api(&host);
    let mut all = Projects::new("personal", api.projects("personal").await.unwrap());

    let checks = api.project_checks("proj-notes").await.unwrap();
    assert!(checks.needs_accept() && !checks.can_run());
    assert_eq!(checks.command.as_deref(), Some("make test"));
    assert!(matches!(api.run_checks("proj-notes").await, Err(ApiError::Server { status: 409, .. })), "the server does not run a command nobody accepted");
    assert!(host.checks_runs().is_empty());
    // Accepting other words than the ones shown is refused.
    assert!(matches!(api.accept_checks("proj-notes", "checks", "make test && make install").await, Err(ApiError::Server { status: 409, .. })));
    let accepted = api.accept_checks("proj-notes", "checks", "make test").await.unwrap();
    assert!(!accepted.needs_accept() && accepted.can_run());

    api.run_checks("proj-notes").await.unwrap();
    pushed(&mut pushes, &mut all, "checks running", |a| a.by_id("proj-notes").unwrap().checks.status == CheckStatus::Running).await;
    assert_eq!(projects::ship_off_reason(all.by_id("proj-notes").unwrap()), Some("Ship is off while the checks run."));
    pushed(&mut pushes, &mut all, "checks passed", |a| a.by_id("proj-notes").unwrap().checks.status == CheckStatus::Passed).await;
    let p = all.by_id("proj-notes").unwrap();
    assert_eq!(p.state, State::ReadyToShip);
    assert!(projects::can_ask_to_ship(p));
    assert_eq!(host.checks_runs(), vec!["proj-notes"]);

    // Failed checks say what failed and keep Ship off.
    let failed = api.project_checks("proj-garden").await.unwrap();
    assert_eq!(failed.line().0, "Checks failed · 2 of 18 failed");
    assert_eq!(failed.failures.len(), 2);
    assert!(!projects::can_ask_to_ship(all.by_id("proj-garden").unwrap()));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn ship_runs_exactly_the_plan_that_was_shown() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    link_until(&link, "online", LinkState::is_online).await;
    let mut pushes = link.subscribe();
    let api = api(&host);
    let mut all = Projects::new("personal", api.projects("personal").await.unwrap());

    let plan = api.ship_plan("proj-recipes", None).await.unwrap();
    assert!(plan.can_ship);
    assert_eq!(plan.version.as_deref(), Some("1.1.1"));
    assert_eq!(plan.steps.len(), 4);
    assert_eq!(plan.steps[1].command.as_deref(), Some("git tag v1.1.1"));
    assert_eq!(plan.steps[0].files.len(), 5, "the save step lists exactly the files it puts in");
    assert_eq!((plan.steps[3].kind.as_str(), plan.steps[3].command.as_deref()), ("wait", None));

    host.set_chunk_ms(4);
    let run = api.ship_run("proj-recipes", &plan.plan_id).await.unwrap();
    assert!(run.running());
    pushed(&mut pushes, &mut all, "a step running", |a| a.by_id("proj-recipes").and_then(|p| p.ship.as_ref()).is_some_and(|s| s.steps.iter().any(|st| st.status == "running"))).await;
    assert!(projects::state_line(all.by_id("proj-recipes").unwrap(), 0, 0).0.starts_with("Shipping · step "));
    pushed(&mut pushes, &mut all, "shipped", |a| a.by_id("proj-recipes").is_some_and(|p| p.state == State::Idle && p.ship.as_ref().is_some_and(|s| s.done()))).await;
    let p = all.by_id("proj-recipes").unwrap();
    assert_eq!(p.last_shipped.as_ref().map(|s| s.0.as_str()), Some("1.1.1"));
    assert_eq!(p.changes.as_ref().map(|c| c.files), Some(0));
    assert_eq!(projects::ship_off_reason(p), Some("Nothing to ship yet."));
    assert!(p.ship.as_ref().unwrap().steps.iter().all(|s| s.word() == "Done"));

    // A plan is used once.
    let again = api.ship_run("proj-recipes", &plan.plan_id).await;
    assert!(matches!(again, Err(ApiError::Server { ref code, .. }) if code == "plan_expired"));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_plan_made_before_the_files_changed_ships_nothing() {
    let host = FakeHost::start().await;
    let api = api(&host);
    let plan = api.ship_plan("proj-recipes", None).await.unwrap();
    host.touch_project("proj-recipes");
    let refused = api.ship_run("proj-recipes", &plan.plan_id).await;
    let Err(ApiError::Server { code, .. }) = refused else { panic!("a stale plan must be refused") };
    assert_eq!(projects::stale_reason(&code), Some("Files changed after the plan was made, so nothing was shipped."));
    let p = api.project("proj-recipes").await.unwrap().project;
    assert!(p.ship.is_none() && p.last_shipped.as_ref().unwrap().0 == "1.1.0", "nothing ran");
    // The checks ran on other files: they no longer count as passed, and Ship is off.
    assert_eq!(api.project_checks("proj-recipes").await.unwrap().line().0, "Checks are out of date · files changed since");
    assert_eq!(projects::ship_off_reason(&p), Some("Ship is off until the checks have run."));
    let after = api.ship_plan("proj-recipes", None).await.unwrap();
    assert!(!after.can_ship && after.blockers.iter().any(|b| b.0 == "checks"));

    // A project with no exact ship steps says so; one that never shipped asks for a version.
    let none = api.ship_plan("proj-guide", None).await;
    assert!(matches!(none, Err(ApiError::Server { ref code, ref message, .. }) if code == "no_plan" && message.contains("AGENTS.md")));
    let first = api.ship_plan("proj-garden", None).await.unwrap();
    assert!(first.version_needed() && !first.can_ship && first.steps.is_empty());
    let named = api.ship_plan("proj-garden", Some("1.0.0")).await.unwrap();
    assert!(!named.version_needed() && !named.can_ship, "failed checks still block it");
    assert_eq!(named.steps[1].command.as_deref(), Some("git tag v1.0.0"));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_ship_can_be_stopped_between_steps() {
    let host = FakeHost::start().await;
    let link = link_to(&host, TOKEN);
    link_until(&link, "online", LinkState::is_online).await;
    let mut pushes = link.subscribe();
    let api = api(&host);
    let mut all = Projects::new("personal", api.projects("personal").await.unwrap());
    host.set_chunk_ms(10);
    let plan = api.ship_plan("proj-recipes", None).await.unwrap();
    api.ship_run("proj-recipes", &plan.plan_id).await.unwrap();
    api.ship_stop("proj-recipes").await.unwrap();
    pushed(&mut pushes, &mut all, "the stop", |a| a.by_id("proj-recipes").is_some_and(|p| p.state == State::NeedsYou)).await;
    let p = all.by_id("proj-recipes").unwrap();
    let run = p.ship.as_ref().unwrap();
    assert_eq!(projects::state_line(p, 0, 0).0, "Needs you · shipping stopped");
    assert_eq!(projects::ship_title(run, 0).0, "Ship stopped 1.1.1");
    assert!(projects::ship_next(run).unwrap().starts_with("You stopped it."));
    assert!(run.steps.iter().any(|s| s.word() == "Skipped") && run.steps.last().unwrap().word() != "Done");
    assert!(p.last_shipped.as_ref().unwrap().0 == "1.1.0");

    // The list has no steps; the ship itself has them.
    let listed = api.projects("personal").await.unwrap().into_iter().find(|p| p.id == "proj-recipes").unwrap();
    assert!(listed.ship.is_some_and(|s| s.steps.is_empty() && !s.running()));
    assert_eq!(api.ship("proj-recipes").await.unwrap().unwrap().steps.len(), 4);
    assert!(api.ship("proj-garden").await.unwrap().is_none());

    // A late frame from before the stop does not bring the run back.
    host.push_frame(json!({"v":1,"type":"projects.ship","projectId":"proj-recipes","ship":{"id": run.id, "status":"running","steps":[]}}));
    host.push_frame(json!({"v":1,"type":"projects.changed","project":{"id":"proj-marker","profile":"personal","name":"Marker","updatedAt":1}}));
    pushed(&mut pushes, &mut all, "the marker", |a| a.by_id("proj-marker").is_some()).await;
    assert!(!all.by_id("proj-recipes").unwrap().ship.as_ref().unwrap().running());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_project_is_renamed_archived_and_restored() {
    let host = FakeHost::start().await;
    let api = api(&host);
    let mut all = Projects::new("personal", api.projects("personal").await.unwrap());
    let before = all.list.len();
    assert!(api.archived_projects("personal").await.unwrap().is_empty());

    // Rename: the answer is the project as it is now; a name in use is refused in a sentence.
    let renamed = api.rename_project("proj-recipes", "  Cook book ").await.unwrap();
    assert_eq!(renamed.name, "Cook book");
    all.apply(renamed);
    assert_eq!(all.by_id("proj-recipes").unwrap().name, "Cook book");
    let taken = api.rename_project("proj-recipes", "garden planner").await.unwrap_err();
    assert_eq!(taken.plain(), "There is already a project with that name");
    assert!(api.rename_project("proj-recipes", "   ").await.is_err());
    assert_eq!(api.project("proj-recipes").await.unwrap().project.name, "Cook book");

    // Archive: it leaves the list and is found among the archived; its chats stay its own.
    let archived = api.set_project_archived("proj-recipes", true).await.unwrap();
    assert!(archived.archived && !projects::can_archive(&archived));
    all.apply(archived);
    assert_eq!(all.list.len(), before - 1);
    assert!(all.by_id("proj-recipes").is_none());
    assert!(api.projects("personal").await.unwrap().iter().all(|p| p.id != "proj-recipes"));
    let old = api.archived_projects("personal").await.unwrap();
    assert_eq!(old.iter().map(|p| p.name.as_str()).collect::<Vec<_>>(), ["Cook book"]);
    assert!(api.archived_projects("work").await.unwrap().is_empty(), "another profile's are not listed");
    let (live, found_old) = projects::search("cook", &all.list, &old);
    assert!(live.is_empty() && found_old.len() == 1);

    // Restore: back in the list.
    let back = api.set_project_archived("proj-recipes", false).await.unwrap();
    assert!(!back.archived);
    all.apply(back);
    assert_eq!(all.list.len(), before);
    assert!(api.archived_projects("personal").await.unwrap().is_empty());

    // A project at work is not archived.
    let busy = all.list.iter().find(|p| p.state == State::Working).expect("the pretend data has one at work").clone();
    assert!(!projects::can_archive(&busy));
    assert!(api.set_project_archived(&busy.id, true).await.is_err());
}
