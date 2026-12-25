//! Reading the graph of a trace.

use std::time::{Duration, Instant};

use crate::db::{telemetry, views};

/// What one trace read may cost on ClickHouse. Past it the read stops, and the graph answers
/// without what it could not read.
pub const SETTINGS: &str = "";

/// The ten seconds the reads of one trace share where the store has no settings to end them.
pub type Clock = views::Limit;

pub fn clock(db: &telemetry::Connection) -> Clock {
    Clock::new(Instant::now() + Duration::from_secs(10), db)
}
