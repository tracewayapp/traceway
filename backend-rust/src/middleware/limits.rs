//! Fixed-window rate limits, counted in memory.

use std::{
    collections::{HashMap, hash_map::Entry},
    sync::Mutex,
    time::{Duration, Instant},
};

use crate::{
    error::{Result, err},
    unwind::Lock,
};

/// How often the windows that are over are dropped.
const SWEEP: Duration = Duration::from_secs(10);
const MAX_KEYS: usize = 65_536;

#[derive(Default)]
pub struct Limits(Mutex<Windows>);

#[derive(Default)]
struct Windows {
    by_key: HashMap<String, Window>,
    next_sweep: Option<Instant>,
}

struct Window {
    end: Instant,
    used: u32,
}

impl Limits {
    /// Counts one use of `key`, refused past `max` in the window that its first use opened.
    pub fn check(&self, key: String, max: u32, window: Duration) -> Result<()> {
        let now = Instant::now();
        let mut windows = self.0.guard();
        if windows.next_sweep.is_none_or(|due| due <= now) {
            windows.by_key.retain(|_, window| window.end > now);
            let target = (windows.by_key.len() * 2).max(256);
            if windows.by_key.capacity() > target * 2 {
                windows.by_key.shrink_to(target);
            }
            windows.next_sweep = Some(now + SWEEP);
        }
        if !windows.by_key.contains_key(&key) && windows.by_key.len() >= MAX_KEYS {
            windows.by_key.retain(|_, window| window.end > now);
            if windows.by_key.len() >= MAX_KEYS {
                return Err(err(429, "Too many requests, try again shortly").retry_after(1));
            }
        }
        let opened = Window {
            end: now + window.max(Duration::from_secs(1)),
            used: 0,
        };
        let window = match windows.by_key.entry(key) {
            Entry::Occupied(known) if known.get().end > now => known.into_mut(),
            entry => entry.insert_entry(opened).into_mut(),
        };
        if window.used >= max {
            let wait = (window.end - now).as_secs_f64().ceil().max(1.) as u64;
            let message = format!("Too many requests, try again in {wait}s");
            return Err(err(429, &message).retry_after(wait));
        }
        window.used += 1;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_key_is_refused_past_its_maximum() {
        let limits = Limits::default();
        let check = |key: &str| limits.check(key.into(), 2, Duration::from_secs(60));
        assert!(check("a").is_ok() && check("a").is_ok());
        let refused = check("a").unwrap_err();
        assert_eq!((refused.status(), refused.is_transient()), (429, true));
        assert!(check("b").is_ok());
    }

    #[test]
    fn a_window_that_is_over_starts_again() {
        let limits = Limits::default();
        let check = || limits.check("a".into(), 1, Duration::ZERO);
        assert!(check().is_ok() && check().is_err());
        // Before the next sweep.
        limits.0.guard().by_key.get_mut("a").unwrap().end = Instant::now();
        assert!(check().is_ok() && check().is_err());
    }
}
