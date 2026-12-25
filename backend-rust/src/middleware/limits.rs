//! Fixed-window rate limits, counted in memory.

use std::{
    collections::HashMap,
    sync::Mutex,
    time::{Duration, Instant},
};

use crate::{
    error::{Result, err},
    unwind::Lock,
};

#[derive(Default)]
pub struct Limits(Mutex<HashMap<String, Window>>);

struct Window {
    pub end: Instant,
    used: u32,
}

impl Limits {
    /// Counts one use of `key`, refused past `max` in the window that its first use opened.
    pub fn check(&self, key: String, max: u32, window: Duration) -> Result<()> {
        let now = Instant::now();
        let mut windows = self.0.guard();
        windows.retain(|_, window| window.end > now);
        let window = windows.entry(key).or_insert(Window {
            end: now + window.max(Duration::from_secs(1)),
            used: 0,
        });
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
}
