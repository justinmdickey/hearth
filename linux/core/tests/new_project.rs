//! Making projects against the pretend server: from a repo with a download that fails, out of
//! a chat, and the AGENTS.md two people write in at once.

mod common;

use common::*;
use hearth_core::api::{Api, ApiError, ModelRef};
use hearth_core::doc::{Edit, Kept, Saved};
use hearth_core::draft::Draft;
use hearth_core::new_project::{self, MakeWish};
use hearth_core::projects::State;
use hearth_core::ServerUrl;
use hearth_fakehost::{FakeHost, TOKEN};

fn api(host: &FakeHost) -> Api {
    Api::new(ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned())
}

async fn until_project(api: &Api, id: &str, what: &str, want: impl Fn(&hearth_core::projects::Project) -> bool) -> hearth_core::projects::Project {
    let end = tokio::time::Instant::now() + WAIT;
    loop {
        let p = api.project(id).await.unwrap().project;
        if want(&p) {
            return p;
        }
        assert!(tokio::time::Instant::now() < end, "timed out waiting for {what}");
        tokio::time::sleep(std::time::Duration::from_millis(10)).await;
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_repo_is_found_added_and_a_lost_download_tried_again() {
    let host = FakeHost::start().await;
    let api = api(&host);
    let all = api.repos("personal", "").await.unwrap();
    assert_eq!((all.repos.len(), all.searched().as_str(), all.notes().len()), (5, "GitHub and Forgejo", 0));
    assert_eq!(all.repos.iter().find(|r| r.name == "star-atlas").unwrap().project_id.as_deref(), Some("proj-atlas"));
    // Another profile has its own sign-ins.
    assert_eq!(api.repos("work", "").await.unwrap().notes(), ["Forgejo is not set up for this profile."]);

    // By its address: only the name is asked for.
    let typed = concat!("https://ada:secret", "@github.com/ada/kite-drawings.git");
    let found = api.repos("personal", &new_project::query_for(typed).unwrap()).await.unwrap().rows(typed).0;
    assert_eq!(host.repo_searches().last().unwrap(), "kite-drawings");
    assert_eq!(found.len(), 1);

    let p = api.add_repo("personal", &found[0].source, &found[0].full_name, "Kite drawings").await.unwrap();
    assert_eq!((p.name.as_str(), p.state, p.has_files()), ("Kite drawings", State::Cloning, false));
    let lost = until_project(&api, &p.id, "the download to fail", |p| p.download_failed()).await;
    assert_eq!(lost.download_note.as_deref(), Some("The connection to GitHub was lost."));
    api.retry_download(&p.id).await.unwrap();
    let done = until_project(&api, &p.id, "the second download", |p| p.has_files()).await;
    assert!(done.has_repo && done.agents.is_some());
    // Downloaded: it can no longer be removed this way.
    assert!(matches!(api.remove_failed_download(&p.id).await, Err(ApiError::Server { status: 409, .. })));

    let old = all.repos.iter().find(|r| r.name == "old-letters").unwrap();
    let e = api.add_repo("personal", &old.source, &old.full_name, "Old letters").await.unwrap_err();
    assert!(new_project::add_problem(&e, old, "Personal").starts_with("GitHub won’t open that repo for this profile’s sign-in. Nothing was added."));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_download_that_failed_can_be_removed() {
    let host = FakeHost::start().await;
    let api = api(&host);
    let p = api.add_repo("personal", "github", "ada/kite-drawings", "Kite drawings").await.unwrap();
    until_project(&api, &p.id, "the download to fail", |p| p.download_failed()).await;
    api.remove_failed_download(&p.id).await.unwrap();
    assert!(!api.projects("personal").await.unwrap().iter().any(|o| o.id == p.id));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_chat_becomes_a_project() {
    let host = FakeHost::start().await;
    let api = api(&host);
    let draft = api.project_draft("chat-lens").await.unwrap();
    assert!(draft.by_model && !draft.complete && draft.files == 3);
    assert_eq!(draft.skipped, [".env"]);
    let wish = MakeWish { chat: "chat-lens".into(), name: " Lens notes ".into(), agents_md: draft.agents_md, create_repo: true, copy_files: true };
    let made = api.project_from_chat("personal", &wish).await.unwrap();
    assert_eq!((made.project.name.as_str(), made.chat.as_ref().unwrap().project_id.as_deref()), ("Lens notes", Some(made.project.id.as_str())));
    assert_eq!(made.note().unwrap(), "The project was made, the GitHub repo was not. GitHub did not take the new repo.");
    // The repo is made later.
    assert!(api.create_repo(&made.project.id).await.unwrap().has_repo);
    // It is in a project now: not a second time.
    let e = api.project_from_chat("personal", &MakeWish { name: "Again".into(), ..wish }).await.unwrap_err();
    assert_eq!(new_project::make_problem(&e), "This chat is already in a project. Nothing was created.");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn two_people_write_in_agents_md() {
    let host = FakeHost::start().await;
    let api = api(&host);
    let mut e = Edit::open(&Draft::default());
    e.read(api.agents("proj-recipes").await.unwrap());
    e.typed("mine");
    host.write_agents("proj-recipes", "theirs");
    let (text, base) = e.save().unwrap();
    let answer = api.save_agents("proj-recipes", &text, &base).await;
    assert!(matches!(&answer, Ok(Saved::Changed(d)) if d.text == "theirs"));
    e.saved(&text, answer);
    assert_eq!(api.agents("proj-recipes").await.unwrap().text, "theirs", "nothing was overwritten");

    let (text, base) = e.keep_mine().unwrap();
    let answer = api.save_agents("proj-recipes", &text, &base).await;
    e.saved(&text, answer);
    assert_eq!(api.agents("proj-recipes").await.unwrap().text, "mine");
    assert_eq!(e.set_aside, Some(("theirs".into(), Kept::Mine)));

    // The first AGENTS.md of a project that has none.
    let none = api.agents("proj-kite").await.unwrap();
    assert_eq!((none.exists, none.version.as_str()), (false, "none"));
    let (draft, by_model) = api.agents_draft("proj-kite").await.unwrap();
    assert!(by_model && !api.agents("proj-kite").await.unwrap().exists, "a draft saves nothing");
    assert!(matches!(api.save_agents("proj-kite", &draft, "none").await, Ok(Saved::Done(d)) if d.exists));
    assert!(api.project("proj-kite").await.unwrap().project.agents.is_some());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_instructions_of_a_profile_are_saved_by_the_same_rule() {
    let host = FakeHost::start().await;
    let api = api(&host);
    let mut e = Edit::open(&Draft::default());
    e.read(api.instructions("work").await.unwrap());
    assert!(e.text.starts_with("Answer in plain words."));
    e.typed("Be brief.");
    host.write_instructions("work", "theirs");
    let (text, base) = e.save().unwrap();
    let answer = api.save_instructions("work", &text, &base).await;
    assert!(matches!(&answer, Ok(Saved::Changed(d)) if d.text == "theirs"));
    e.saved(&text, answer);
    let (text, base) = e.keep_mine().unwrap();
    let answer = api.save_instructions("work", &text, &base).await;
    e.saved(&text, answer);
    assert!(e.text == "Be brief." && !e.dirty(), "what was saved is what is known now");
    assert_eq!(api.instructions("work").await.unwrap().text, "Be brief.");
    assert!(api.instructions("personal").await.unwrap().text.starts_with("Answer in plain words."));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_project_has_a_model_of_its_own_or_the_profiles() {
    let host = FakeHost::start().await;
    let api = api(&host);
    let models = api.models_for_profile("personal").await.unwrap();
    let small = models.iter().find(|m| m.id == "ember-small").unwrap().model_ref();
    assert_eq!(api.set_project_model("proj-recipes", Some(&small)).await.unwrap().model.map(|m| m.id), Some("ember-small".into()));
    let off = ModelRef { provider: "example".into(), id: "spark-pro".into(), name: String::new() };
    assert!(api.set_project_model("proj-recipes", Some(&off)).await.is_err());
    assert_eq!(api.set_project_model("proj-recipes", None).await.unwrap().model, None);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_test_build_is_made_only_after_its_command_was_accepted() {
    let host = FakeHost::start().await;
    let api = api(&host);
    let before = api.project_checks("proj-recipes").await.unwrap().test_build;
    assert!(before.needs_accept() && before.line().is_none());
    assert!(api.accept_checks("proj-recipes", "testBuild", "make other").await.is_err());
    // The word for the kind is one of two; anything else is refused, as the real server does.
    assert!(matches!(api.accept_checks("proj-recipes", "command", "make test-build").await, Err(ApiError::Server { status: 400, .. })));
    let ready = api.accept_checks("proj-recipes", "testBuild", "make test-build").await.unwrap().test_build;
    assert_eq!((ready.line().unwrap().0.as_str(), ready.url.is_some()), ("Test build 1.1.1-test", true));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_project_turns_back_into_plain_chats() {
    let host = FakeHost::start().await;
    let api = api(&host);
    let mine = |chats: Vec<hearth_core::api::ChatSummary>| chats.iter().filter(|c| c.project_id.as_deref() == Some("proj-garden")).count();
    let before = mine(api.chats("personal").await.unwrap());
    assert!(before > 0);
    let (project, moved) = api.project_to_chats("proj-garden").await.unwrap();
    assert!(project.unwrap().archived && moved == before);
    assert_eq!(mine(api.chats("personal").await.unwrap()), 0);
    assert_eq!(api.project_to_chats("proj-garden").await.unwrap().1, 0, "a second time moves nothing");
}

#[test]
fn a_model_that_cannot_answer_says_why() {
    let model = |code: &str, reason: &str| hearth_core::api::ModelInfo::from_json(&serde_json::json!({"provider":"claude-code","id":"m","usable":false,"reasonCode":code,"reason":reason})).unwrap();
    let said = |code: &str, reason: &str| hearth_core::api::chat_blocked(&model(code, reason), None, "Personal");
    assert_eq!(said("off_for_profile", "").unwrap(), "Claude is switched off for Personal. Pick another model to carry on.");
    assert_eq!(said("limit", "This week’s limit is used up").unwrap(), "This week’s limit is used up. Pick another model to carry on.");
    assert_eq!(said("unreachable", "x"), None);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_profile_gets_a_default_model_and_the_models_are_read_again() {
    let host = FakeHost::start().await;
    let api = api(&host);
    assert_eq!(api.profiles().await.unwrap().0[0].model, None);
    let wanted = ModelRef { provider: "example".into(), id: "ember-small".into(), name: String::new() };
    api.set_profile_model("personal", &wanted).await.unwrap();
    api.refresh_models().await.unwrap();
    let (kept, refreshed) = host.profile("personal");
    assert_eq!((&kept["model"]["modelId"], &kept["engine"], refreshed), (&serde_json::json!("ember-small"), &serde_json::json!("durable"), 1));
    let claude = ModelRef { provider: "claude-code".into(), id: "kindle-code".into(), name: String::new() };
    api.set_profile_model("work", &claude).await.unwrap();
    assert_eq!(host.profile("work").0["engine"], "claude-code", "the engine follows the model");
    api.change_profile("work", hearth_core::access::default_model(None)).await.unwrap();
    let all = api.profiles().await.unwrap().0;
    assert!(all[0].model.as_ref().unwrap().same(&wanted) && all[1].model.is_none());
    assert_eq!(api.provider_names().await.unwrap()["example"], "Example AI");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn profiles_and_providers_are_made_changed_and_deleted() {
    let host = FakeHost::start().await;
    let api = api(&host);
    api.create_profile("Side work", "work").await.unwrap();
    api.change_profile("side-work", serde_json::json!({"permissionLevels": {"web": "ask"}, "notifications": {"quietHours": null}})).await.unwrap();
    let all = api.profile_details().await.unwrap();
    assert_eq!((all.len(), all[2].name.as_str(), all[2].levels["web"].as_str()), (3, "Side work", "ask"));
    assert_eq!(all[0].quiet_line(), "10 PM to 7 AM", "as the server writes them");
    api.delete_profile("side-work").await.unwrap();
    assert_eq!(api.profile_details().await.unwrap().len(), 2);

    let was = api.profile_access("personal", false).await.unwrap();
    assert!(was.providers[0].claude && was.providers[0].account.week.as_ref().unwrap().used == Some(62) && was.logins.len() == 2);
    let off = api.switch_provider("personal", "example", false).await.unwrap();
    assert_eq!((off.providers[1].on, off.chats["example"]), (false, 2));
    assert!(api.profile_access("work", false).await.unwrap().providers[1].on, "only in this profile");

    assert_eq!(api.add_source("Attic", "https://attic.example.com/v1", "").await.unwrap(), None);
    let why = api.add_source("Cellar", "https://cellar.example.com/v1", "bad").await.unwrap().unwrap();
    assert!(why.starts_with("Cellar didn’t accept this key.") && why.ends_with("Nothing was added."), "{why}");
    assert_eq!(host.sources(), ["Example AI", "Shed models", "Attic"], "one that was refused is taken away again");
    api.change_source("attic", serde_json::json!({"enabled": false})).await.unwrap();
    assert_eq!(api.sources().await.unwrap()[2].status_line(), "Off");
    api.delete_source("attic").await.unwrap();
    assert!(api.delete_source("example").await.is_err(), "one of the server's own stays");
}
