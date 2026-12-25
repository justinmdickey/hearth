//! The scale of a chart, the same in both apps. The file is the phone's test fixture. Invented data only.

use hearth_core::rich_axis;
use hearth_core::rich_blocks::{Chart, ChartKind, Series};
use serde_json::Value;

#[test]
fn the_scale_is_the_phones() {
    let file: Value = serde_json::from_str(include_str!("../../../app/src/test/resources/fixtures/chart-axis.json")).expect("the cases are JSON");
    for c in file["cases"].as_array().expect("cases") {
        let name = &c["name"];
        let series: Vec<Series> = c["series"].as_array().unwrap().iter().map(|s| Series { name: String::new(), values: s.as_array().unwrap().iter().map(Value::as_f64).collect() }).collect();
        let chart = Chart {
            kind: if c["kind"] == "bar" { ChartKind::Bar } else { ChartKind::Line },
            labels: series[0].values.iter().map(|_| String::new()).collect(),
            series,
            unit: c["unit"].as_str().unwrap().to_owned(),
            stacked: false,
            reference: c["ref"].as_f64().map(|v| (v, String::new())),
        };
        let ticks = rich_axis::scale(&chart);
        assert_eq!(serde_json::json!(rich_axis::labels(&chart, &ticks)), c["labels"], "{name}");
        let want: Vec<f64> = c["ticks"].as_array().unwrap().iter().filter_map(Value::as_f64).collect();
        assert!(want.len() == ticks.len() && want.iter().zip(&ticks).all(|(a, b)| (a - b).abs() < 1e-9), "{name}: {ticks:?}");
    }
}
