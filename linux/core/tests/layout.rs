//! The layout of a profile against the pretend server: read, pushed, taken back.

mod common;

use common::link_to;
use hearth_core::api::{Api, ApiError};
use hearth_core::layout::Layouts;
use hearth_core::projects::Features;
use hearth_core::wire::Push;
use hearth_core::ServerUrl;
use hearth_fakehost::{FakeHost, TOKEN};
use serde_json::json;

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_layout_is_read_reset_and_restored() {
    let host = FakeHost::start().await;
    let api = Api::new(ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned());
    assert_eq!(api.layout("personal").await.unwrap(), (0, None));
    let link = link_to(&host, TOKEN);
    let mut pushes = link.subscribe();
    common::link_until(&link, "online", |s| s.is_online()).await;
    let rev = host.lay_out("personal", json!({"v": 1, "accent": "teal", "home": [{"type": "chats"}]}));

    let mut l = Layouts::default();
    l.turn("personal");
    let pushed = tokio::time::timeout(std::time::Duration::from_secs(10), async {
        loop {
            if let Push::Layout(frame) = pushes.recv().await.unwrap() {
                return frame;
            }
        }
    });
    assert!(l.pushed(&pushed.await.unwrap()));
    assert_eq!((l.rev(), l.look().1), (rev, Some("Teal")));

    let (now, doc) = api.layout("personal").await.unwrap();
    l.accept(now, doc.as_ref());
    assert_eq!(l.reset(), Some(rev));
    assert!(l.owes_reset(now, doc.is_some()));
    let (now, doc) = api.reset_layout("personal").await.unwrap();
    assert_eq!((now, doc.is_none()), (0, true));
    let (now, doc) = api.restore_layout("personal", rev).await.unwrap();
    assert_eq!((now, doc.is_some()), (rev, true));
    assert!(matches!(api.restore_layout("personal", 99).await, Err(ApiError::Server { status: 409, .. })));
    assert_eq!(api.layout("work").await.unwrap().0, 0, "each profile has its own");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_server_without_layouts_does_not_name_them() {
    let host = FakeHost::start().await;
    let api = Api::new(ServerUrl::normalize(&host.url()).unwrap(), TOKEN.to_owned());
    assert!(Features::from_json(&api.check().await.unwrap()).layout);
    host.no_layouts();
    assert!(!Features::from_json(&api.check().await.unwrap()).layout);
}
