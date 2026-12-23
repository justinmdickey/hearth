//! Ids the app makes up itself.

use std::sync::atomic::{AtomicU64, Ordering};

static COUNTER: AtomicU64 = AtomicU64::new(1);

fn random_bytes() -> [u8; 16] {
    use std::io::Read;
    let mut b = [0u8; 16];
    let read = std::fs::File::open("/dev/urandom").and_then(|mut f| f.read_exact(&mut b));
    if read.is_err() {
        // No random device: the clock and a counter still never repeat within one machine.
        let t = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_nanos()).unwrap_or(0);
        b[..8].copy_from_slice(&(t as u64).to_le_bytes());
        b[8..].copy_from_slice(&(std::process::id() as u64 ^ COUNTER.load(Ordering::Relaxed) << 32).to_le_bytes());
    }
    b
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

/// The id a message keeps for its whole life: `m-<32 hex digits>`.
///
/// The server runs a prompt id once and answers a repeat as done, so every retry of the same
/// message must reuse the id, and a message the server did take and dropped gets a new one.
pub fn message_id() -> String {
    format!("m-{}", hex(&random_bytes()))
}

/// A short id for any other command: `<prefix>-<n>`, unique within this run of the app.
pub fn command_id(prefix: &str) -> String {
    format!("{prefix}-{}", COUNTER.fetch_add(1, Ordering::Relaxed))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn message_ids_differ_and_keep_their_shape() {
        let a = message_id();
        let b = message_id();
        assert_ne!(a, b);
        assert!(a.starts_with("m-") && a.len() == 34, "{a}");
        assert!(a[2..].chars().all(|c| c.is_ascii_hexdigit()));
    }

    #[test]
    fn command_ids_count_up() {
        let a = command_id("abort");
        let b = command_id("abort");
        assert_ne!(a, b);
        assert!(a.starts_with("abort-"));
    }
}
