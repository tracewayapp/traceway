//! Monitors, alert rules and what they set off: notifications, on-call pages, status pages.

pub mod adapters;
pub mod delivery;
pub mod events;
pub mod message;
pub mod rules;
mod worker;

use std::{
    sync::{Arc, Condvar, Mutex, PoisonError},
    time::Duration,
};

use axum::Router;
use serde::Deserialize;
use serde_json::Value;

use crate::{
    app::App,
    error::{Result, validation},
    unwind::Lock,
};

pub use crate::synthetics::lifecycle::Executor;
pub use events::Events;
pub use worker::start;

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .merge(crate::controllers::notification_channels::routes())
        .merge(crate::controllers::checks::routes())
        .merge(crate::controllers::notification_history::routes())
        .merge(crate::controllers::email_preview::routes())
        .merge(crate::oncall::routes())
        .merge(crate::controllers::check_results::routes())
        .merge(crate::controllers::notification_rules::routes())
        .merge(crate::controllers::runners::routes())
        .merge(crate::controllers::status::routes())
}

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

/// Makes a read of a row wait for the transactions that change it. SQLite has a single writer anyway.
pub const EDIT_LOCK: &str = if cfg!(feature = "pgch") {
    " FOR NO KEY UPDATE"
} else {
    ""
};

/// The name of a monitor, a channel, a rule or a status page.
#[derive(Default, Deserialize)]
#[serde(from = "String")]
pub struct Name(String);

impl From<String> for Name {
    fn from(name: String) -> Self {
        Self(name.trim().into())
    }
}

impl Name {
    pub fn check(&self) -> Result<()> {
        if self.0.is_empty() {
            return Err(validation("Name is required."));
        }
        if self.0.len() > 200 {
            return Err(validation("Name must be 200 characters or fewer."));
        }
        Ok(())
    }

    pub fn as_str(&self) -> &str {
        &self.0
    }
}

/// The settings of a channel or a rule for their column. SQLite has always stored them as bytes.
#[cfg(not(feature = "pgch"))]
pub fn config_column(config: &Value) -> Vec<u8> {
    config.to_string().into_bytes()
}

/// They are text here, because `null` bound as JSON would be an SQL one, which the column refuses.
#[cfg(feature = "pgch")]
pub fn config_column(config: &Value) -> String {
    config.to_string()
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
