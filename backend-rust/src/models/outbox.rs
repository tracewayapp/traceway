//! The outbox: notifications that wait for a sender.

use serde_json::Value;

/// An entry of the outbox that a sender claimed.
pub struct Entry {
    pub id: i64,
    pub claimed_at: String,
    pub adapter: String,
    pub config: Value,
    pub message: Value,
    pub attempt: usize,
    pub project: Option<String>,
    pub rule: Option<i64>,
    pub channel: String,
    pub page_notification: Option<i64>,
}
