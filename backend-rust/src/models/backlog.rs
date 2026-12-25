//! How far behind the workers of the server are.

use serde::Serialize;

/// Notifications to send.
pub struct Outbox {
    pub pending: i64,
    pub sending: i64,
    /// In seconds.
    pub oldest_pending: i64,
    pub failed: i64,
}

/// Runs of synthetic checks, and who can execute them.
pub struct Checks {
    pub queued: i64,
    pub claimed: i64,
    /// In seconds.
    pub oldest_queued: i64,
    pub down: i64,
    pub runners_online: i64,
}

/// How far behind the SLOs are, and how many do not cover their whole window yet.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Freshness {
    pub enabled: i64,
    pub stale: i64,
    pub max_staleness_sec: f64,
    pub backfill_pending: i64,
}
