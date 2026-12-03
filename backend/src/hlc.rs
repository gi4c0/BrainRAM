//! Hybrid logical clocks for per-field last-writer-wins.
//!
//! Wire format: `{wall_ms:015}-{counter:05}-{node}` where `node` is the writing
//! device's UUID in lowercase hyphenated form. The fixed width makes plain
//! string comparison equal to HLC order, with ties broken by node, so clients
//! can compare HLCs as strings.

use std::{
    fmt,
    sync::Mutex,
    time::{SystemTime, UNIX_EPOCH},
};

use uuid::Uuid;

const MAX_COUNTER: u32 = 99_999;
const MAX_WALL_MS: u64 = 999_999_999_999_999;

/// Node id used for writes the server makes on its own (merges, enrichment).
pub const SERVER_NODE: Uuid = Uuid::nil();

#[derive(Clone, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub struct Hlc {
    pub wall_ms: u64,
    pub counter: u32,
    pub node: Uuid,
}

impl Hlc {
    pub fn parse(s: &str) -> Option<Self> {
        let (wall, rest) = s.split_once('-')?;
        let (counter, node) = rest.split_once('-')?;
        let digits = |p: &str, n: usize| p.len() == n && p.bytes().all(|b| b.is_ascii_digit());
        if !digits(wall, 15) || !digits(counter, 5) {
            return None;
        }
        let node_id = Uuid::try_parse(node).ok()?;
        // Only the canonical spelling, so string order and struct order agree.
        if node_id.hyphenated().to_string() != node {
            return None;
        }
        Some(Self {
            wall_ms: wall.parse().ok()?,
            counter: counter.parse().ok()?,
            node: node_id,
        })
    }
}

impl fmt::Display for Hlc {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(
            f,
            "{:015}-{:05}-{}",
            self.wall_ms,
            self.counter,
            self.node.hyphenated()
        )
    }
}

pub fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

/// The server's own clock. It observes every HLC it reads so that a server
/// write always beats the values it overwrites.
pub struct Clock {
    last: Mutex<(u64, u32)>,
}

impl Default for Clock {
    fn default() -> Self {
        Self {
            last: Mutex::new((0, 0)),
        }
    }
}

impl Clock {
    pub fn observe(&self, h: &Hlc) {
        let mut last = self.last.lock().unwrap();
        if (h.wall_ms, h.counter) > *last {
            *last = (h.wall_ms, h.counter);
        }
    }

    pub fn now(&self) -> Hlc {
        let phys = now_ms().min(MAX_WALL_MS);
        let mut last = self.last.lock().unwrap();
        let next = if phys > last.0 {
            (phys, 0)
        } else if last.1 < MAX_COUNTER {
            (last.0, last.1 + 1)
        } else {
            (last.0 + 1, 0)
        };
        *last = next;
        Hlc {
            wall_ms: next.0,
            counter: next.1,
            node: SERVER_NODE,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip_and_order() {
        let node = Uuid::now_v7();
        let a = Hlc {
            wall_ms: 1_700_000_000_000,
            counter: 3,
            node,
        };
        let s = a.to_string();
        assert_eq!(Hlc::parse(&s), Some(a.clone()));
        let b = Hlc {
            counter: 4,
            ..a.clone()
        };
        assert!(b > a);
        assert!(b.to_string() > s, "string order must match HLC order");
    }

    #[test]
    fn rejects_non_canonical() {
        let node = Uuid::now_v7();
        assert!(Hlc::parse(&format!("1-00000-{node}")).is_none());
        let upper = format!(
            "{:015}-{:05}-{}",
            1,
            0,
            node.hyphenated().to_string().to_uppercase()
        );
        assert!(Hlc::parse(&upper).is_none());
    }

    #[test]
    fn clock_beats_observed() {
        let clock = Clock::default();
        let future = Hlc {
            wall_ms: now_ms() + 60_000,
            counter: 7,
            node: Uuid::now_v7(),
        };
        clock.observe(&future);
        assert!(clock.now() > future);
    }
}
