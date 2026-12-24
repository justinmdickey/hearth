//! Dictation against the pretend server, with a microphone made of numbers (the phone's
//! `DictationWordsTest`).

use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::Duration;

use hearth_core::api::Api;
use hearth_core::dictation::{again, Dictation, Heard, Mic, Phase, Setup, Waits};
use hearth_core::recordings::Recordings;
use hearth_core::speech::Choice;
use hearth_core::ServerUrl;
use hearth_fakehost::voice::{FIRST, RECORDED, SECOND};
use hearth_fakehost::{FakeHost, TOKEN};

/// Hands out `most` pieces, one each 5 ms, then breaks, or goes on being silent.
struct Numbers {
    most: usize,
    breaks: bool,
    given: AtomicUsize,
}

impl Mic for Numbers {
    fn listen(&self, heard: &mut dyn FnMut(&[u8]) -> bool) -> Result<(), String> {
        loop {
            std::thread::sleep(Duration::from_millis(5));
            let n = self.given.load(Ordering::Relaxed);
            if n >= self.most {
                if self.breaks {
                    return Err("unplugged".into());
                }
                if !heard(&[]) {
                    return Ok(());
                }
                continue;
            }
            self.given.store(n + 1, Ordering::Relaxed);
            if !heard(&[n as u8 + 1; 3_200]) {
                return Ok(());
            }
        }
    }
}

fn mic(most: usize) -> Arc<Numbers> {
    Arc::new(Numbers { most, breaks: false, given: AtomicUsize::new(0) })
}

struct Test {
    host: FakeHost,
    recordings: Recordings,
    _dir: tempfile::TempDir,
}

impl Test {
    async fn new() -> Test {
        let dir = tempfile::tempdir().unwrap();
        Test { host: FakeHost::start().await, recordings: Recordings::at(dir.path()), _dir: dir }
    }

    fn api(&self) -> Api {
        Api::new(ServerUrl::normalize(&self.host.url()).unwrap(), TOKEN.to_owned())
    }

    fn start(&self, choice: Choice, mic: Arc<Numbers>) -> Dictation {
        let waits = Waits { last: Duration::from_millis(400), end: Duration::from_millis(200) };
        let s = Setup { api: self.api(), profile: "personal".into(), choice, chat: "c1".into(), recordings: self.recordings.clone(), mic, waits };
        Dictation::start(&tokio::runtime::Handle::current(), s)
    }
}

fn live(id: &str) -> Choice {
    Choice::Model { id: id.into(), label: id.into(), provider: "Example".into(), live: true }
}

fn recorded(id: &str) -> Choice {
    Choice::Model { id: id.into(), label: id.into(), provider: "Example".into(), live: false }
}

async fn until(d: &Dictation, what: impl FnMut(&Heard) -> bool) -> Heard {
    let mut heard = d.heard.clone();
    tokio::time::timeout(Duration::from_secs(5), heard.wait_for(what)).await.expect("in time").expect("a state");
    let h = heard.borrow().clone();
    drop(heard);
    h
}

async fn end(d: &Dictation) -> Heard {
    until(d, |h| h.done).await
}

#[tokio::test]
async fn words_come_while_one_speaks_and_the_last_sound_goes_before_the_stop() {
    let t = Test::new().await;
    let m = mic(40);
    let d = t.start(Choice::Default, m.clone());
    until(&d, |h| h.settled == FIRST && !h.partial.is_empty()).await;
    d.stop();
    let h = end(&d).await;
    assert_eq!((h.settled, h.error, h.level), (format!("{FIRST} {SECOND}"), None, 0.0));
    let told = t.host.dictated().remove(0);
    assert_eq!(told.model, None, "the server chooses");
    assert_eq!(told.stopped_at, Some(m.given.load(Ordering::Relaxed) * 3_200));
    assert!(t.recordings.chats().is_empty(), "a live one is not recorded");
}

#[tokio::test]
async fn a_chosen_model_is_named_and_what_is_said_while_it_gets_ready_is_not_lost() {
    let t = Test::new().await;
    let m = mic(12);
    let d = t.start(live("house-accurate"), m.clone());
    assert_eq!(d.heard.borrow().phase, Phase::Connecting);
    until(&d, |h| h.phase == Phase::Live && h.settled == FIRST).await;
    d.stop();
    end(&d).await;
    let told = t.host.dictated().remove(0);
    assert_eq!((told.model.as_deref(), told.bytes), (Some("house-accurate"), 12 * 3_200));
}

#[tokio::test]
async fn a_model_that_is_gone_is_replaced_and_gets_every_sound() {
    let t = Test::new().await;
    let d = t.start(live("gone"), mic(12));
    until(&d, |h| h.gone && h.settled == FIRST).await;
    d.stop();
    let h = end(&d).await;
    assert!(h.gone && h.error.is_none());
    let told = t.host.dictated();
    assert_eq!((told.len(), told[1].model.clone(), told[1].bytes), (2, None, 12 * 3_200));
}

#[tokio::test]
async fn a_model_that_stops_answering_keeps_the_words() {
    let t = Test::new().await;
    let h = end(&t.start(live("drops"), mic(40))).await;
    assert_eq!((h.settled.as_str(), h.error.as_deref()), ("Move the.", Some("House live stopped answering. What it heard so far is kept.")));
    assert_eq!(t.host.dictated()[0].stopped_at, None, "nothing is stopped that has failed");
    // The server's last word does not come.
    let h = end(&t.start(live("drops-silent"), mic(40))).await;
    assert!(h.settled.starts_with("move the") && h.error.is_some(), "{h:?}");
    let h = end(&t.start(live("down"), mic(40))).await;
    assert_eq!((h.settled.as_str(), h.error.as_deref()), ("", Some("House live isn't answering right now. Try again, or choose another model.")));
}

#[tokio::test]
async fn a_connection_that_ends_says_so() {
    let t = Test::new().await;
    let h = end(&t.start(live("breaks"), mic(40))).await;
    assert_eq!((h.settled.starts_with("move"), h.error.as_deref()), (true, Some("The connection dropped. What was heard so far is kept.")));
    let h = end(&t.start(live("cuts"), mic(40))).await;
    assert_eq!(h.error.as_deref(), Some("The connection dropped. Try again."));
    let h = end(&t.start(live("refuses"), mic(40))).await;
    assert_eq!(h.error.as_deref(), Some("Not today."));
}

#[tokio::test]
async fn a_stop_that_is_never_answered_ends() {
    let t = Test::new().await;
    let d = t.start(live("silent"), mic(3));
    until(&d, |h| h.partial.starts_with("move the lesson")).await;
    d.stop();
    let h = end(&d).await;
    assert_eq!((h.settled.as_str(), h.error.as_deref()), ("move the lesson", Some("The last words didn’t arrive. What was heard so far is kept.")));
}

#[tokio::test]
async fn when_the_server_falls_back_it_goes_on_and_all_words_come_after_the_stop() {
    let t = Test::new().await;
    let m = mic(40);
    let d = t.start(live("falls-back"), m.clone());
    let h = until(&d, |h| h.fallback).await;
    assert_eq!((h.phase, h.error), (Phase::AfterStop, None));
    while m.given.load(Ordering::Relaxed) < 20 {
        tokio::time::sleep(Duration::from_millis(5)).await;
    }
    d.stop();
    assert_eq!(end(&d).await.settled, format!("{FIRST} {SECOND}"));
}

#[tokio::test]
async fn one_that_is_stopped_before_the_server_answered_still_gets_its_words() {
    let t = Test::new().await;
    let d = t.start(Choice::Default, mic(40));
    d.stop();
    let h = end(&d).await;
    assert_eq!(h.error, None, "{h:?}");
    assert!(t.host.dictated()[0].stopped_at.is_some());
}

#[tokio::test]
async fn a_recording_is_written_down_after_the_stop_and_then_let_go() {
    let t = Test::new().await;
    let m = mic(12);
    let d = t.start(recorded("example:quill"), m.clone());
    let h = until(&d, |h| h.level > 0.0).await;
    assert_eq!(h.phase, Phase::AfterStop);
    while m.given.load(Ordering::Relaxed) < 12 {
        tokio::time::sleep(Duration::from_millis(5)).await;
    }
    assert_eq!(t.recordings.chats(), ["c1"], "it is on the disk from the first sound");
    d.stop();
    assert_eq!(end(&d).await.settled, RECORDED);
    assert_eq!(t.host.written_down(), [("example:quill".to_owned(), 12 * 3_200)]);
    assert!(t.recordings.chats().is_empty() && t.host.dictated().is_empty());
}

#[tokio::test]
async fn a_recording_that_could_not_be_written_down_waits_and_can_be_tried_again() {
    let t = Test::new().await;
    t.host.fail_recordings(1, "Example is busy.");
    let m = mic(12);
    let d = t.start(recorded("example:quill"), m.clone());
    while m.given.load(Ordering::Relaxed) < 12 {
        tokio::time::sleep(Duration::from_millis(5)).await;
    }
    d.stop();
    let h = end(&d).await;
    assert_eq!((h.settled.as_str(), h.error.as_deref()), ("", Some("Example is busy.")));
    assert_eq!(t.recordings.waiting_in("c1").unwrap().line(), "Example is busy. Your recording is kept.");
    let clip = t.recordings.take("c1").remove(0);
    assert!(again(&t.api(), "personal", &recorded("nobody"), &clip).await.unwrap_err().stale);
    assert_eq!(again(&t.api(), "personal", &recorded("example:quill"), &clip).await.as_deref(), Ok(RECORDED));
    // The profile dictates live by now: it is told the recording.
    assert_eq!(again(&t.api(), "personal", &Choice::Default, &clip).await, Ok(format!("{FIRST} {SECOND}")));
    let told = t.host.dictated().remove(0);
    assert_eq!((told.bytes, told.stopped_at), (12 * 3_200, Some(12 * 3_200)));
    assert!(again(&t.api(), "personal", &live("breaks"), &clip).await.is_err(), "half of it is not its text");
    clip.sent();
}

#[tokio::test]
async fn a_microphone_that_breaks_keeps_what_was_recorded() {
    let t = Test::new().await;
    let m = Arc::new(Numbers { most: 12, breaks: true, given: AtomicUsize::new(0) });
    let h = end(&t.start(recorded("example:quill"), m.clone())).await;
    assert_eq!(h.error.as_deref(), Some("Couldn’t hear you"));
    assert_eq!(t.recordings.waiting_in("c1").map(|w| w.count), Some(1));
    let m = Arc::new(Numbers { most: 0, breaks: true, given: AtomicUsize::new(0) });
    let h = end(&t.start(Choice::Default, m)).await;
    assert_eq!((h.error.as_deref(), h.done), (Some("Couldn’t hear you"), true));
}

#[tokio::test]
async fn one_that_is_let_go_stops_the_microphone() {
    let t = Test::new().await;
    let m = mic(10_000);
    let d = t.start(Choice::Default, m.clone());
    let mut heard = d.heard.clone();
    until(&d, |h| h.level > 0.0).await;
    drop(d);
    tokio::time::timeout(Duration::from_secs(5), heard.wait_for(|h| h.done)).await.unwrap().unwrap();
    let n = m.given.load(Ordering::Relaxed);
    tokio::time::sleep(Duration::from_millis(60)).await;
    assert!(m.given.load(Ordering::Relaxed) <= n + 1, "it still listens");
}

#[tokio::test]
async fn the_models_and_whether_a_chat_is_there() {
    let t = Test::new().await;
    let l = t.api().speech_models("personal", false).await.unwrap();
    assert_eq!((l.models.len(), l.unknown.len(), l.unreachable_line()), (6, 1, None));
    assert_eq!(t.api().chat_is_there("no-such-chat").await, Some(false));
    let chat = t.api().chats("personal").await.unwrap().remove(0).id;
    assert_eq!(t.api().chat_is_there(&chat).await, Some(true));
    t.host.set_paused(true);
    assert_eq!(t.api().chat_is_there(&chat).await, None, "nothing is known now");
}
