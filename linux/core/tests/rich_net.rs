//! What cards ask the server for, against the pretend server.

use hearth_core::api::Api;
use hearth_core::rich::{self, Block};
use hearth_core::rich_net::*;
use hearth_core::ServerUrl;
use hearth_fakehost::{rich::REPLIES, FakeHost, TOKEN};
use pretty_assertions::assert_eq;
use serde_json::json;

fn api(host: &FakeHost) -> Api {
    Api::new(ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned())
}

#[test]
fn every_invented_reply_reads_as_what_it_shows() {
    let mut wrong = Vec::new();
    for (name, text) in REPLIES {
        let blocks = rich::parse(text);
        let failed = blocks.iter().filter(|b| matches!(b, Block::UiFailed(_))).count();
        let partial = blocks.iter().any(|b| matches!(b, Block::Ui { block, .. } if block.partial));
        let code = blocks.iter().find(|b| matches!(b, Block::Md(hearth_core::markdown::MdBlock::Code { .. })));
        if failed != usize::from(*name == "broken") || partial || code.is_some() {
            wrong.push(format!("{name}: failed {failed}, partial {partial}, {code:?}"));
        }
    }
    assert!(wrong.is_empty(), "{}", wrong.join("\n"));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_file_comes_from_the_server_whole_or_not_at_all() {
    let host = FakeHost::start().await;
    let api = api(&host);
    assert_eq!(api.file("notes/walk.txt", FILE_MAX).await.unwrap(), b"Out at nine, back by noon.\n");
    assert_eq!(api.file("notes/a b#1.txt", FILE_MAX).await.unwrap(), b"odd name");
    assert_eq!(api.file("pictures/none.png", FILE_MAX).await, Err(FileError::Missing));
    assert_eq!(api.file("sound/gone.wav", FILE_MAX).await, Err(FileError::Deleted));
    assert_eq!(api.file("pictures/garden.png", 1000).await, Err(FileError::Other), "over the limit");
    let asked = host.files_asked().len();
    for bad in ["../secret", "a/../../secret", "", "http://example.com/x.png", "a\\b"] {
        assert_eq!(api.file(bad, FILE_MAX).await, Err(FileError::Other), "{bad}");
    }
    assert_eq!(host.files_asked().len(), asked, "a bad path is never asked for");
    assert_eq!(api.file("pictures/moved.png", FILE_MAX).await, Err(FileError::Other), "no redirect is followed");
    assert_eq!(host.files_asked().len(), asked + 1);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_device_reads_and_acts_with_the_phones_words() {
    let host = FakeHost::start().await;
    let api = api(&host);
    let lamp = api.device("light.desk").await.unwrap();
    assert_eq!((lamp.name.as_str(), lamp.display.as_str(), lamp.readonly), ("Desk lamp", "On, 60%", false));
    assert_eq!(lamp.controls[0], Control::Toggle(true));
    let after = api.device_act("light.desk", "turn_off", None, Some("s-1")).await.unwrap();
    assert_eq!(after.controls[0], Control::Toggle(false));
    api.device_act("light.desk", "set_brightness", Some(("brightness_pct", 35.0)), None).await.unwrap();
    api.device_act("climate.hall", "set_temperature", Some(("temperature", 21.5)), Some("s-1")).await.unwrap();
    assert_eq!(
        host.device_acts(),
        vec![
            ("light.desk".to_owned(), json!({"action":"turn_off","session":"s-1"})),
            ("light.desk".to_owned(), json!({"action":"set_brightness","data":{"brightness_pct":35}})),
            ("climate.hall".to_owned(), json!({"action":"set_temperature","data":{"temperature":21.5},"session":"s-1"})),
        ]
    );
    let door = api.device("lock.front").await.unwrap();
    assert!(door.readonly && door.controls.is_empty());
    assert_eq!(api.device("light.none").await, Err(DeviceError("No such device".to_owned())));
    host.fail_devices(1);
    assert_eq!(api.device("light.desk").await, Err(DeviceError("The home server does not answer".to_owned())));
    host.fail_devices(1);
    assert_eq!(api.device_act("light.desk", "turn_on", None, None).await, Err(DeviceError("The server said no (502)".to_owned())));
    host.stop().await;
    assert_eq!(api.device("light.desk").await, Err(DeviceError("Can't reach the server".to_owned())));
}

#[test]
fn device_words_are_read_with_care() {
    let read = |v| DeviceState::from_json(&v);
    assert_eq!(read(json!({"name": "x"})), None);
    let odd = read(json!({"entity_id":"a.b","available":false,"readonly_reason":"safety","controls":[{"type":"toggle"}],"details":[{"value":"1"},{"label":"L"}]})).unwrap();
    assert_eq!((odd.name.as_str(), odd.available, odd.readonly, odd.controls.len()), ("a.b", false, true, 0));
    assert_eq!(odd.details, vec![("L".to_owned(), String::new())]);
    let odd = read(json!({"entity_id":"a.b","controls":[{"type":"slider"},{"type":"dial"},7,{"type":"button","label":"Go","action":"go"}]})).unwrap();
    assert_eq!(odd.controls, vec![Control::Buttons(vec![("Go".to_owned(), "go".to_owned())])]);
}

#[test]
fn a_slider_sends_whole_steps_inside_its_range() {
    assert_eq!(on_step(33.0, 0.0, 100.0, 5.0), 35.0);
    assert_eq!(on_step(20.26, 15.0, 25.0, 0.1), 20.3);
    assert_eq!(on_step(99.0, 0.0, 97.0, 5.0), 97.0);
    assert_eq!(on_step(7.3, 0.0, 10.0, 0.0), 7.3);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn ticks_are_kept_by_the_server() {
    let host = FakeHost::start().await;
    let api = api(&host);
    assert!(api.ticks("s-1").await.unwrap().is_empty());
    api.set_tick("s-1", "e2", 0, 1, true).await.unwrap();
    assert_eq!(api.ticks("s-1").await.unwrap()["e2:0"], vec![false, true]);
    assert!(api.ticks("s-2").await.unwrap().is_empty());
}

#[test]
fn a_saved_file_never_replaces_another_or_leaves_the_folder() {
    let dir = tempfile::tempdir().unwrap();
    let name = |p: std::path::PathBuf| p.strip_prefix(dir.path()).unwrap().to_str().unwrap().to_owned();
    assert_eq!(name(save_beside(dir.path(), "walk.txt", b"1").unwrap()), "walk.txt");
    assert_eq!(name(save_beside(dir.path(), "walk.txt", b"2").unwrap()), "walk (2).txt");
    assert_eq!(std::fs::read(dir.path().join("walk.txt")).unwrap(), b"1");
    assert_eq!(name(save_beside(dir.path(), "../../x/.hidden", b"3").unwrap()), "hidden");
    assert_eq!(name(save_beside(dir.path(), "..", b"3").unwrap()), "file");
}

#[test]
fn a_tick_that_did_not_reach_the_server_is_kept_and_wins() {
    let tick = |index, checked| Tick { entry: "e2".into(), list: 0, index, checked };
    let mut t = Ticks::default();
    assert!(t.is_on("e2", 0, 0, true) && !t.is_on("e2", 0, 1, false));
    t.set(tick(1, true), &[true, false, false]);
    assert_eq!([0, 1, 2].map(|i| t.is_on("e2", 0, i, false)), [true, true, false], "the lines written as done stay done");
    t.read([("e2:0".to_owned(), vec![false, false, true])].into());
    assert_eq!([0, 1, 2].map(|i| t.is_on("e2", 0, i, false)), [false, true, true]);
    let first = t.next().unwrap();
    t.set(tick(1, false), &[true, false, false]);
    t.taken(&first);
    assert_eq!(t.next(), Some(tick(1, false)), "changed again while it was on its way");
    t.taken(&tick(1, false));
    assert_eq!(t.next(), None);
}
