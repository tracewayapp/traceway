//! Charts of a number that records carry: over time, and how its values are spread.

use chrono::{DateTime, Utc};
use serde::Serialize;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Series {
    pub buckets: Vec<Bucket>,
    pub interval_seconds: i64,
    pub present: i64,
    pub numeric: i64,
}

#[derive(Serialize)]
pub struct Bucket {
    pub start: Option<DateTime<Utc>>,
    pub count: i64,
    #[serde(flatten)]
    pub summary: Summary,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Distribution {
    #[serde(flatten)]
    pub summary: Summary,
    pub scale: Scale,
    pub integral: bool,
    pub bin_width: f64,
    pub bins: Vec<Bin>,
    pub present: i64,
    pub numeric: i64,
}

#[derive(Clone, Copy, PartialEq, Eq, Debug, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum Scale {
    Linear,
    Log,
}

#[derive(Serialize)]
pub struct Bin {
    pub start: f64,
    pub end: f64,
    pub count: i64,
}

#[derive(Clone, Copy, Default, Serialize)]
pub struct Summary {
    pub sum: f64,
    pub min: f64,
    pub max: f64,
    pub avg: f64,
    pub p50: f64,
    pub p95: f64,
    pub p99: f64,
}
