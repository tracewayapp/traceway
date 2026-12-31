//! Which payloads already came, so that one a client sends again is not counted twice.

use std::hash::{BuildHasher, BuildHasherDefault, DefaultHasher};

use super::{DAY, setting};

/// The payloads of the last 24 to 48 hours: a Bloom filter in two generations of a day each, so its
/// memory is fixed. Only a resend is checked against it, so a false positive never drops a first upload.
#[derive(Default)]
pub(super) struct Seen {
    current: Vec<u64>,
    old: Vec<u64>,
    rotated: i64,
}

impl Seen {
    /// Whether the payload was already there.
    pub fn insert(&mut self, project: &str, id: &str, now: i64) -> bool {
        if now - self.rotated >= DAY {
            let words = setting("CLIENT_METRICS_DEDUP_MB", 16) << 16;
            self.old = std::mem::replace(&mut self.current, vec![0; words]);
            self.rotated = now;
        }
        let hash = |seed: u8| {
            let hasher = BuildHasherDefault::<DefaultHasher>::default();
            hasher.hash_one((seed, project, id))
        };
        let (a, b, bits) = (hash(0), hash(1) | 1, self.current.len() as u64 * 64);
        let places = [0, 1, 2, 3].map(|i: u64| a.wrapping_add(i.wrapping_mul(b)) % bits);
        let has = |words: &[u64], p: u64| {
            let word = words.get(p as usize / 64);
            word.is_some_and(|w| w >> (p % 64) & 1 == 1)
        };
        let seen = [&self.current, &self.old].map(|words| places.iter().all(|p| has(words, *p)));
        for p in places {
            self.current[p as usize / 64] |= 1 << (p % 64);
        }
        seen[0] || seen[1]
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn a_resend_is_known_for_a_day_and_forgotten_after_two() {
        let mut seen = super::Seen::default();
        let at = |hours: i64| 1_800_000_000_000 + hours * 3_600_000;
        assert!(!seen.insert("p", "one", at(0)));
        assert!(seen.insert("p", "one", at(1)));
        assert!(!seen.insert("q", "one", at(1)));
        assert!(seen.insert("p", "one", at(25)));
        assert!(!seen.insert("p", "two", at(26)));
        assert!(!seen.insert("p", "three", at(50)));
        assert!(!seen.insert("p", "one", at(75)));
        let fresh = (0..100_000).filter(|i| seen.insert("p", &i.to_string(), at(76)));
        assert_eq!(fresh.count(), 0);
    }
}
