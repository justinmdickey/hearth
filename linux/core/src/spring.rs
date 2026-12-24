//! How a page gives a little past its end: it follows the fingers with growing resistance and
//! comes back without swinging. Plain numbers, in pixels and seconds; the widget is `Rubber`.

/// The furthest a page moves past its end.
pub const MOST: f64 = 40.0;
/// The furthest a fling carries it.
const FLING: f64 = 20.0;
/// How much of its speed a fling keeps at the end.
const KEEPS: f64 = 0.35;
/// How stiff the spring is: back from all the way out in about 0.29 s.
const STIFF: f64 = 22.0;
/// How far the page follows the first pixel of a pull.
const FOLLOWS: f64 = 0.55;

/// Where the page stands when it was pulled `by` pixels past its end (either way).
pub fn stretched(by: f64) -> f64 {
    let x = by.abs() * FOLLOWS / MOST;
    MOST * x / (x + 1.0) * by.signum()
}

/// The pull that puts the page at `offset`: the other way round, to catch it as it comes back.
pub fn pull_for(offset: f64) -> f64 {
    let part = (offset.abs() / MOST).min(0.98);
    part / (1.0 - part) * MOST / FOLLOWS * offset.signum()
}

/// The way back to 0: critically damped, so it never passes it when it is let go.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Spring {
    from: f64,
    speed: f64,
}

impl Spring {
    /// Let go at `offset`.
    pub fn back(offset: f64) -> Spring {
        Spring { from: offset, speed: 0.0 }
    }

    /// A fling that reaches the end with `speed` pixels a second.
    pub fn fling(speed: f64) -> Spring {
        let most = FLING * STIFF * std::f64::consts::E;
        Spring { from: 0.0, speed: (speed * KEEPS).clamp(-most, most) }
    }

    /// Where the page is after `t` seconds; `None` once it is at rest.
    pub fn at(&self, t: f64) -> Option<f64> {
        let t = t.max(0.0);
        let x = (self.from + (self.speed + STIFF * self.from) * t) * (-STIFF * t).exp();
        (x.abs() >= 0.5 || t < 1.0 / STIFF).then_some(x)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn run(s: Spring) -> (f64, f64, bool) {
        let (mut t, mut far, mut turned) = (0.0, 0.0f64, false);
        let sign = if s.from + s.speed < 0.0 { -1.0 } else { 1.0 };
        while let Some(x) = s.at(t) {
            far = far.max(x * sign);
            turned |= x * sign < 0.0;
            t += 0.001;
            assert!(t < 2.0, "it never rests");
        }
        (t, far, turned)
    }

    #[test]
    fn the_page_follows_with_growing_resistance_and_never_further_than_the_most() {
        assert_eq!(stretched(0.0), 0.0);
        let steps: Vec<f64> = (0..50).map(|i| stretched(f64::from(i) * 20.0 + 20.0) - stretched(f64::from(i) * 20.0)).collect();
        assert!(steps.iter().all(|s| *s > 0.0) && steps.windows(2).all(|w| w[1] < w[0]), "{steps:?}");
        assert!(steps[0] < 20.0 * FOLLOWS && stretched(1e9) <= MOST);
        assert_eq!(stretched(-30.0), -stretched(30.0));
    }

    #[test]
    fn a_page_on_its_way_back_can_be_caught_where_it_is() {
        for offset in [-35.0, -3.0, 0.0, 0.4, 12.0, 39.0] {
            assert!((stretched(pull_for(offset)) - offset).abs() < 0.01, "{offset}");
        }
        assert!(pull_for(MOST).is_finite());
    }

    #[test]
    fn let_go_it_is_back_in_a_quarter_second_or_so_and_does_not_swing() {
        for from in [MOST, -MOST, 25.0] {
            let (t, far, turned) = run(Spring::back(from));
            assert!((0.2..=0.3).contains(&t), "{from}: {t} s");
            assert!(far <= from.abs() && !turned);
        }
        assert_eq!(Spring::back(0.0).at(1.0), None);
    }

    #[test]
    fn a_fling_goes_a_little_past_the_end_by_its_speed() {
        let (_, slow, _) = run(Spring::fling(400.0));
        let (t, fast, turned) = run(Spring::fling(-20_000.0));
        assert!(slow > 1.0 && slow < fast && fast <= FLING + 0.01, "{slow} {fast}");
        assert!(t < 0.35 && !turned, "{t}");
    }
}
