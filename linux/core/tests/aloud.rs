//! Text to speech against the pretend address: what Connect settles on, and an answer read aloud.

use std::sync::{Arc, Mutex};
use std::time::Duration;

use hearth_core::aloud::{Connected, Draft, Line, Sound, Speaker};
use hearth_fakehost::aloud::{Said, VOICE_KEY};
use hearth_fakehost::{FakeHost, TOKEN};
use tokio::sync::watch;

/// Notes what it is given, and takes `ms` for each.
#[derive(Default)]
struct Ear {
    heard: Mutex<Vec<usize>>,
    ms: u64,
    broken: bool,
}

impl Speaker for Ear {
    fn play(&self, sound: &Sound, off: &dyn Fn() -> bool) -> Result<(), String> {
        if self.broken {
            return Err("no speaker".into());
        }
        self.heard.lock().unwrap().push(sound.data.len());
        for _ in 0..self.ms / 5 {
            if off() {
                break;
            }
            std::thread::sleep(Duration::from_millis(5));
        }
        Ok(())
    }
}

fn at(host: &FakeHost) -> Draft {
    Draft { address: host.url(), key: VOICE_KEY.into(), ..Draft::default() }
}

fn long() -> String {
    "It is a fine day for a walk by the lake. ".repeat(30)
}

#[tokio::test]
async fn connect_settles_on_a_model_and_a_voice_and_tries_them() {
    let host = FakeHost::start().await;
    let line = Line::default();
    // Two models that speak: the person chooses, nothing is said yet.
    let Connected::Choose(o) = line.connect(&at(&host)).await else { panic!("not asked") };
    assert_eq!(o.models.unwrap().fit, ["kokoro", "chatterbox"]);
    assert!(host.spoken().is_empty());
    let Connected::Works(d, o) = line.connect(&Draft { model: "kokoro".into(), ..at(&host) }).await else { panic!("does not work") };
    assert_eq!((d.model.as_str(), d.voice.as_str(), o.voices.unwrap().len()), ("kokoro", "Ada", 2));
    assert_eq!(host.spoken(), [Said { model: "kokoro".into(), voice: "Ada".into(), text: "Hello.".into() }]);
    // Another model does not have that voice.
    let Connected::Works(d, _) = line.connect(&Draft { model: "chatterbox".into(), ..d }).await else { panic!("does not work") };
    assert_eq!(d.voice, "Clay");
    // The server's token never goes to the address that speaks.
    assert!(host.voice_keys().iter().all(|k| k != TOKEN));
}

#[tokio::test]
async fn an_address_without_lists_works_with_typed_names() {
    let host = FakeHost::start().await;
    host.voice_has_no_lists();
    let Connected::Works(d, o) = Line::default().connect(&at(&host)).await else { panic!("does not work") };
    assert_eq!((d.model.as_str(), d.voice.as_str(), o.models, o.voices), ("tts-1", "alloy", None, None));
    let Connected::Works(d, _) = Line::default().connect(&Draft { model: "mine".into(), voice: "me".into(), ..at(&host) }).await else { panic!("does not work") };
    assert_eq!((d.model.as_str(), d.voice.as_str()), ("mine", "me"));
}

#[tokio::test]
async fn what_is_wrong_is_said() {
    let host = FakeHost::start().await;
    async fn fails(d: Draft) -> (String, bool) {
        match Line::default().connect(&d).await {
            Connected::Failed { line, reached, .. } => (line, reached),
            other => panic!("{other:?}"),
        }
    }
    assert_eq!(fails(Draft::default()).await, ("Enter an address.".into(), false));
    assert_eq!(fails(Draft { address: "ftp://x".into(), ..Draft::default() }).await, ("Can’t connect. Check the address.".into(), false));
    assert_eq!(fails(Draft { address: "http://127.0.0.1:1".into(), ..Draft::default() }).await, ("Can’t connect. Check the address.".into(), false));
    assert_eq!(fails(Draft { key: "wrong".into(), ..at(&host) }).await, ("That key was refused.".into(), false));
    host.voice_sends_mp3();
    assert_eq!(fails(Draft { model: "kokoro".into(), ..at(&host) }).await, ("It sent no sound Hearth can play.".into(), true));
}

#[tokio::test]
async fn an_answer_is_read_piece_by_piece_in_order() {
    let host = FakeHost::start().await;
    let ear = Arc::new(Ear::default());
    let (_on, off) = watch::channel(false);
    let d = Draft { model: "kokoro".into(), voice: "Bea".into(), ..at(&host) };
    Line::default().read(&d, &long(), ear.clone(), off).await.unwrap();
    let said = host.spoken();
    assert!(said.len() > 3 && said.iter().all(|s| s.voice == "Bea"));
    assert_eq!(said.iter().map(|s| s.text.as_str()).collect::<Vec<_>>().join(" "), long().trim());
    assert_eq!(*ear.heard.lock().unwrap(), said.iter().map(|s| s.text.len() * 960).collect::<Vec<_>>());
}

#[tokio::test]
async fn stop_stops_the_sound_and_asks_for_no_more() {
    let host = FakeHost::start().await;
    let ear = Arc::new(Ear { ms: 60_000, ..Ear::default() });
    let (on, off) = watch::channel(false);
    let (line, d, e) = (Line::default(), at(&host), ear.clone());
    let going = tokio::spawn(async move { line.read(&d, &long(), e, off).await });
    while ear.heard.lock().unwrap().is_empty() || host.spoken().len() < 2 {
        tokio::time::sleep(Duration::from_millis(5)).await;
    }
    on.send(true).unwrap();
    assert_eq!(tokio::time::timeout(Duration::from_secs(2), going).await.expect("it goes on").unwrap(), Ok(()));
    tokio::time::sleep(Duration::from_millis(150)).await;
    // The player has let go of the sound as well.
    assert_eq!(Arc::strong_count(&ear), 1);
    assert_eq!((ear.heard.lock().unwrap().len(), host.spoken().len()), (1, 2));
}

#[tokio::test]
async fn what_was_made_is_heard_before_a_failure_is_said() {
    let host = FakeHost::start().await;
    host.voice_fails_from(3);
    let ear = Arc::new(Ear::default());
    let (_on, off) = watch::channel(false);
    let r = Line::default().read(&at(&host), &long(), ear.clone(), off.clone()).await;
    assert_eq!((r, ear.heard.lock().unwrap().len()), (Err("Couldn’t speak".into()), 2));
    let r = Line::default().read(&at(&host), "```\nlet a = 1;\n```", ear.clone(), off.clone()).await;
    assert_eq!(r, Err("There is nothing to read aloud".into()));
    let host = FakeHost::start().await;
    let r = Line::default().read(&at(&host), "Hello.", Arc::new(Ear { broken: true, ..Ear::default() }), off).await;
    assert_eq!(r, Err("Can’t play sound on this computer".into()));
}
