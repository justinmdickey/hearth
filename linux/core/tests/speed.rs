//! How fast the model writes. The cases are the phone's too (`SpeedMeterTest.kt`): in
//! `docs/fixtures/speed.json` a pretend model writes at a known speed (`true`).

use hearth_core::json::JsonExt;
use hearth_core::speed::{live_line, LastRun, SpeedMeter};
use serde_json::{json, Value};

const CASES: &str = include_str!("../../../docs/fixtures/speed.json");

#[test]
fn what_is_shown_is_what_both_apps_show() {
    let cases: Vec<Value> = serde_json::from_str(CASES).unwrap();
    assert!(cases.len() > 10);
    for case in &cases {
        let mut meter = SpeedMeter::default();
        for (i, step) in case.arr_at("steps").iter().enumerate() {
            let (at, place) = (step.i64_at("at").unwrap(), format!("{}, step {i}", case.str_at("name").unwrap()));
            if let Some(event) = step.get("event") {
                meter.event(event, at);
            } else if let Some(said) = step.str_at("say") {
                let kind = step.str_at("kind").unwrap_or("text");
                let event = json!({"type":"message_update","assistantMessageEvent":{"type":format!("{kind}_delta"),"contentIndex":step.i64_at("index").unwrap_or(0),"delta":said}});
                meter.event(&event, at);
            } else if let Some(j) = step.get("joined") {
                meter.joined(at, j.bool_at("running").unwrap(), j.arr_at("entries"), j.arr_at("entries"));
            } else if let Some(live) = step.get("live") {
                assert_eq!(meter.live(at), live.as_i64(), "{place}");
            } else {
                assert_eq!(meter.last().map(|r| r.line()).as_deref(), step["last"].as_str(), "{place}");
                // The average is made of counts and times: it is right to one or two in a hundred.
                if let (Some(run), Some(real)) = (meter.last(), step.f64_at("true")) {
                    assert!((run.per_second as f64 - real).abs() <= real * 0.03, "{place}: {run:?}");
                }
            }
        }
    }
}

#[test]
fn the_words() {
    let run = |per_second, tokens, tenths| LastRun { per_second, tokens, tenths }.line();
    assert_eq!(run(42, 1240, 295), "42 tok/s · 1,240 tokens in 30s");
    assert_eq!(run(64, 96, 15), "64 tok/s · 96 tokens in 1.5s");
    assert_eq!(live_line(42), "~42 tok/s");
}
