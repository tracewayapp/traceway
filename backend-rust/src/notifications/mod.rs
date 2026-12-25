//! Monitors, alert rules and what they set off: notifications, on-call pages, status pages.

pub mod adapters;
pub mod delivery;
pub mod events;
pub mod message;
pub mod rules;
mod worker;

use std::{
    sync::{Condvar, Mutex, PoisonError},
    time::Duration,
};

use crate::unwind::Lock;

pub use crate::synthetics::lifecycle::Executor;
pub use events::Events;
pub use worker::start;

/// Wakes the threads that sleep between two looks at the database.
#[derive(Default)]
pub struct Signal {
    notified: Mutex<bool>,
    waiting: Condvar,
}

/// Something may be due in the outbox.
pub static OUTBOX: Signal = Signal::new();
/// A page may be due.
pub static ESCALATOR: Signal = Signal::new();

impl Signal {
    const fn new() -> Self {
        Self {
            notified: Mutex::new(false),
            waiting: Condvar::new(),
        }
    }

    pub fn notify(&self) {
        *self.notified.guard() = true;
        self.waiting.notify_all();
    }

    pub fn wait(&self, timeout: Duration) {
        let (mut notified, _) = self
            .waiting
            .wait_timeout_while(self.notified.guard(), timeout, |notified| !*notified)
            .unwrap_or_else(PoisonError::into_inner);
        *notified = false;
    }
}

/// Sends at once what a transaction queued, after its commit.
pub fn wake() {
    OUTBOX.notify();
    ESCALATOR.notify();
}

#[cfg(test)]
mod tests {
    use std::time::Instant;

    use super::*;

    #[test]
    fn a_notified_worker_stops_waiting() {
        let signal = Signal::default();
        signal.notify();
        let start = Instant::now();
        signal.wait(Duration::from_secs(30));
        assert!(start.elapsed() < Duration::from_secs(5));
        let start = Instant::now();
        signal.wait(Duration::from_millis(50));
        assert!(start.elapsed() >= Duration::from_millis(50));
    }
}
