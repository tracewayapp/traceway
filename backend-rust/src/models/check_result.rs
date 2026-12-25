//! What the runs of the monitors found.

use chrono::{DateTime, TimeDelta, Utc};
use serde::{Deserialize, Serialize};

use super::synthetic_check::Check;
use crate::time::stamp;

/// The last day unless a request says otherwise.
#[derive(Clone, Copy, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Range {
    from_date: Option<DateTime<Utc>>,
    to_date: Option<DateTime<Utc>>,
}

impl Range {
    pub fn last(days: i64) -> Self {
        Self {
            from_date: Some(Utc::now() - TimeDelta::days(days)),
            to_date: None,
        }
    }

    pub fn bounds(self) -> (String, String) {
        let now = Utc::now();
        let from = self.from_date.unwrap_or(now - TimeDelta::days(1));
        (stamp(from), stamp(self.to_date.unwrap_or(now)))
    }
}

/// Which runs a history shows.
#[derive(Clone, Copy, Default, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Status {
    #[default]
    #[serde(rename = "")]
    Any,
    Up,
    Down,
    Missed,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Run {
    pub run_id: i64,
    pub check_type: String,
    pub recorded_at: String,
    pub executed_at: String,
    pub status: String,
    pub latency_ms: f64,
    pub status_code: i64,
    pub error_message: String,
    pub executed_by: String,
    pub screenshot_key: String,
    pub output_key: String,
    pub tls_days_remaining: i64,
}

/// The runs that started within one step of a chart.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Bucket {
    pub bucket: DateTime<Utc>,
    pub total: i64,
    pub up: i64,
    pub missed: i64,
    pub avg_latency_ms: f64,
    pub max_latency_ms: f64,
}

/// The runs of a monitor in a range.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Aggregates {
    pub total: i64,
    pub up: i64,
    pub down: i64,
    pub missed: i64,
    pub avg_latency_ms: f64,
}

/// A monitor with the results of a range, or without any if it did not run then.
#[derive(Serialize)]
pub struct Summary {
    #[serde(flatten)]
    pub check: Check,
    pub aggregates: Option<Aggregates>,
}
