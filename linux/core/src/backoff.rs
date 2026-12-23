//! How long to wait before the next reconnect.

use std::time::Duration;

/// Doubling waits from one second up to thirty, each with up to a fifth added at random
/// so that many clients do not all return at the same moment.
#[derive(Clone, Debug)]
pub struct Backoff {
    base_ms: u64,
    max_ms: u64,
    attempts: u32,
    seed: u64,
}

impl Default for Backoff {
    fn default() -> Self {
        Backoff::new(1_000, 30_000)
    }
}

impl Backoff {
    /// A backoff that starts at `base_ms` and never waits longer than `max_ms` (before the random part).
    pub fn new(base_ms: u64, max_ms: u64) -> Self {
        let seed = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos() as u64)
            .unwrap_or(0x9E37_79B9)
            | 1;
        Backoff { base_ms, max_ms, attempts: 0, seed }
    }

    /// How many waits have been handed out since the last [`reset`](Self::reset).
    pub fn attempts(&self) -> u32 {
        self.attempts
    }

    /// The wait without its random part, for attempt number `attempt` (0 = first).
    pub fn plain_delay_ms(&self, attempt: u32) -> u64 {
        let shift = attempt.min(10);
        self.base_ms.saturating_mul(1u64 << shift).min(self.max_ms)
    }

    /// The next wait. Each call counts as one attempt.
    pub fn next_delay(&mut self) -> Duration {
        let plain = self.plain_delay_ms(self.attempts);
        self.attempts = self.attempts.saturating_add(1);
        // xorshift: good enough for spreading reconnects, and no dependency.
        self.seed ^= self.seed << 13;
        self.seed ^= self.seed >> 7;
        self.seed ^= self.seed << 17;
        let jitter = if plain == 0 { 0 } else { self.seed % (plain / 5 + 1) };
        Duration::from_millis(plain + jitter)
    }

    /// Start again from the shortest wait (call it once a connection works).
    pub fn reset(&mut self) {
        self.attempts = 0;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn waits_double_and_stop_at_the_ceiling() {
        let b = Backoff::default();
        let plain: Vec<u64> = (0..8).map(|i| b.plain_delay_ms(i)).collect();
        assert_eq!(plain, vec![1_000, 2_000, 4_000, 8_000, 16_000, 30_000, 30_000, 30_000]);
        assert_eq!(b.plain_delay_ms(4_000), 30_000);
    }

    #[test]
    fn the_random_part_is_at_most_a_fifth() {
        let mut b = Backoff::default();
        for i in 0..40 {
            let plain = b.plain_delay_ms(i);
            let d = b.next_delay().as_millis() as u64;
            assert!(d >= plain && d <= plain + plain / 5, "attempt {i}: {d} outside {plain}..");
        }
        assert_eq!(b.attempts(), 40);
    }

    #[test]
    fn reset_starts_from_the_shortest_wait() {
        let mut b = Backoff::default();
        b.next_delay();
        b.next_delay();
        b.reset();
        assert_eq!(b.attempts(), 0);
        assert!(b.next_delay().as_millis() <= 1_200);
    }
}
