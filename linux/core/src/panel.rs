//! The panel beside the chat: how many tabs it holds, and how wide it can be pulled.

/// So many tabs at most.
pub const MOST: usize = 6;
/// The least and the most the panel can be pulled to.
pub const WIDTH: (f64, f64) = (320.0, 900.0);
pub const WIDTH_FIRST: f64 = 480.0;

/// Which tab goes for a new one: that not looked at for the longest. `seen` counts up with each
/// look.
pub fn makes_room(seen: &[u64]) -> Option<usize> {
    if seen.len() < MOST {
        return None;
    }
    (0..seen.len()).min_by_key(|&i| seen[i])
}

/// A saved width, or the first one when it is none.
pub fn width(saved: u32) -> f64 {
    if saved == 0 {
        WIDTH_FIRST
    } else {
        f64::from(saved).clamp(WIDTH.0, WIDTH.1)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_tab_not_looked_at_for_the_longest_makes_room() {
        assert_eq!(makes_room(&[5, 1, 2]), None);
        assert_eq!(makes_room(&[5, 9, 2, 8, 3, 7]), Some(2));
    }

    #[test]
    fn a_width_is_one_that_fits() {
        assert_eq!((width(0), width(10), width(600), width(9999)), (480.0, 320.0, 600.0, 900.0));
    }
}
