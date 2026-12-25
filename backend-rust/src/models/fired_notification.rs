//! The history of the notifications that were sent.

use chrono::{DateTime, Utc};
use serde::Serialize;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct FiredNotification {
    pub rule_id: i64,
    pub rule_type: String,
    pub rule_name: String,
    pub channel_type: String,
    pub channel_name: String,
    pub severity: String,
    pub subject: String,
    pub body: String,
    pub status: String,
    pub error_message: String,
    pub url: String,
    pub created_at: String,
}

/// Which notifications a list is about.
pub struct FiredFilter {
    pub from: Option<DateTime<Utc>>,
    pub to: Option<DateTime<Utc>>,
    /// In the name of the rule or the channel, or in the subject.
    pub search: String,
}
