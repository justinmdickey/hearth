//! The scale of a chart with lines or columns. Pure; the phone's is `ChartAxis.kt`, and both are
//! tested against `chart-axis.json`.

use crate::rich_blocks::{text_with_unit, Chart, ChartKind};
use crate::rich_pieces::axis_unit;

/// A line whose smallest value is at least this part of its largest leaves zero out: from zero it
/// would keep to the upper part of the plot.
const NEAR: f64 = 0.6;
/// What such a scale shows at least, as a part of the level: less is noise and must look like it.
const LEAST: f64 = 0.02;
/// A value closer to an end of such a scale than this part of a step gets one more step of room.
const EDGE: f64 = 0.1;

/// Round numbers from at or under `lo` to at or over `hi`, about four steps apart, a step being at
/// least `least`.
pub fn ticks(lo: f64, hi: f64, least: f64) -> Vec<f64> {
    let raw = (hi - lo).max(f64::MIN_POSITIVE) / 4.0;
    let ten = 10f64.powf(raw.log10().floor());
    let step = [1.0, 2.0, 2.5, 5.0, 10.0].iter().map(|m| m * ten).find(|s| *s >= raw * 0.999).unwrap_or(raw).max(least);
    let (first, last) = ((lo / step + 1e-9).floor(), (hi / step - 1e-9).ceil());
    if !step.is_finite() || step <= 0.0 || last - first > 20.0 {
        return vec![lo, hi];
    }
    // Written with the digits the step has: no tail of 0.1 + 0.2.
    (0..=(last - first) as i32).map(|i| ((first + f64::from(i)) * step * 1e9).round() / 1e9).collect()
}

/// The scale of a chart: every value and the reference are on it, and 0 unless it is a line chart
/// far from it ([`close`]).
pub fn scale(c: &Chart) -> Vec<f64> {
    let said: Vec<f64> = c.series.iter().flat_map(|s| s.values.iter().flatten().copied()).chain(c.reference.iter().map(|r| r.0)).collect();
    if c.kind == ChartKind::Line && !said.is_empty() {
        if said.iter().all(|v| *v > 0.0) {
            if let Some(t) = close(&said, c.unit.trim().starts_with('%')) {
                return t;
            }
        } else if said.iter().all(|v| *v < 0.0) {
            if let Some(t) = close(&said.iter().map(|v| -v).collect::<Vec<_>>(), false) {
                return t.iter().rev().map(|v| -v).collect();
            }
        }
    }
    let (lo, hi) = said.iter().fold((0f64, 0f64), |(lo, hi), v| (lo.min(*v), hi.max(*v)));
    ticks(lo, if hi <= lo { lo + 1.0 } else { hi }, 0.0)
}

/// A scale without zero for values over zero that lie close together. `share`: percentages, which
/// do not pass 100 when no value does.
fn close(all: &[f64], share: bool) -> Option<Vec<f64>> {
    let (lo, hi) = all.iter().fold((f64::INFINITY, 0f64), |(lo, hi), v| (lo.min(*v), hi.max(*v)));
    if lo < hi * NEAR {
        return None;
    }
    let more = (hi * LEAST - (hi - lo)).max(0.0) / 2.0;
    let full = share && hi <= 100.0;
    let over = if full { (hi + more - 100.0).max(0.0) } else { 0.0 };
    // Between whole numbers there is nothing to read.
    let whole = all.iter().all(|v| *v == v.floor());
    let mut t = ticks(lo - more - over, hi + more - over, if whole { 1.0 } else { 0.0 });
    let (first, last, step) = (t[0], t[t.len() - 1], t[1] - t[0]);
    if last - hi < step * EDGE && !(full && last + step > 100.0) {
        t.push(last + step);
    }
    if lo - first < step * EDGE {
        t.insert(0, first - step);
    }
    Some(t.iter().map(|v| (v * 1e9).round() / 1e9).collect())
}

/// What stands at each tick: all with as many decimals as the one that needs the most.
pub fn labels(c: &Chart, ticks: &[f64]) -> Vec<String> {
    let near = (ticks[ticks.len() - 1] - ticks[0]) * 1e-6;
    let fits = |d: &usize| {
        let ten = 10f64.powi(*d as i32);
        ticks.iter().all(|v| ((v * ten).round() / ten - v).abs() <= near)
    };
    let digits = (0..9).find(fits).unwrap_or(9);
    let unit = axis_unit(&c.unit).0;
    ticks.iter().map(|v| text_with_unit(&grouped(*v, digits), unit)).collect()
}

/// 1234.5 with two decimals is "1,234.50".
fn grouped(v: f64, digits: usize) -> String {
    let text = format!("{:.digits$}", v.abs());
    let whole = text.find('.').unwrap_or(text.len());
    let mut out = String::from(if v < 0.0 { "-" } else { "" });
    for (i, c) in text.chars().enumerate() {
        if i > 0 && i < whole && (whole - i) % 3 == 0 {
            out.push(',');
        }
        out.push(c);
    }
    out
}

/// The series that are hidden after a press on number `i` of `n` in the legend. The last one that is
/// shown cannot be hidden: a press on it brings them all back, so there is always something to see
/// and always a way back.
pub fn hide(hidden: &[usize], i: usize, n: usize) -> Vec<usize> {
    let mut next: Vec<usize> = hidden.iter().copied().filter(|h| *h != i).collect();
    if next.len() == hidden.len() {
        next.push(i);
        next.sort_unstable();
    }
    if next.len() >= n {
        next.clear();
    }
    next
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ticks_are_round_and_hold_every_value() {
        assert_eq!(ticks(0.0, 41.0, 0.0), vec![0.0, 20.0, 40.0, 60.0]);
        assert_eq!(ticks(-1.0, 21.5, 0.0), vec![-10.0, 0.0, 10.0, 20.0, 30.0]);
        assert_eq!(ticks(0.0, 0.3, 0.0), vec![0.0, 0.1, 0.2, 0.3]);
        for (lo, hi) in [(0.0, 1e-9), (-5e8, 3.0), (0.0, 7.0), (-0.2, 0.0), (0.0, 1e15)] {
            let t = ticks(lo, hi, 0.0);
            assert!(t[0] <= lo && *t.last().unwrap() >= hi * 0.999_999 && t.len() <= 21 && t.len() > 1, "{lo} {hi} {t:?}");
        }
    }
}
