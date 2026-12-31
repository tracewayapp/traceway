//! The distributions of SQLite and DuckDB. Old minutes are folded into hours in the same table.

use chrono::{DateTime, Utc};
use serde_json::json;

use crate::{
    models::histogram::{Dims, Histogram},
    time::stamp,
};

/// The dimensions of a row as one map.
pub fn dimensions() -> &'static str {
    "dims"
}

/// The dimensions in one order, which tells series apart.
pub fn series_key() -> String {
    dimensions().into()
}

/// Finds the rows of every grain, and lets SQLite use its (grain_seconds, recorded_at) index.
pub const ANY_GRAIN: &str = "grain_seconds IN (60,3600) AND ";

/// The table to read a range from, the seconds a row of it covers, and its buckets as JSON.
pub fn source(_: DateTime<Utc>, _: DateTime<Utc>) -> (&'static str, String, &'static str) {
    ("metric_histograms", "grain_seconds".into(), "buckets")
}

/// Where to look up which distributions and dimensions a range has.
pub fn discovery(from: DateTime<Utc>) -> (&'static str, DateTime<Utc>) {
    ("metric_histograms", from)
}

/// The columns a row is inserted with.
pub fn fields() -> &'static str {
    "project_id,name,recorded_at,dims,buckets,cnt,total,min_val,max_val,zero_cnt,weight_squares"
}

/// The values of a new row from its time to its buckets.
pub fn row(at: DateTime<Utc>, tags: &Dims, h: &Histogram) -> Vec<String> {
    vec![
        stamp(at),
        json!(tags).to_string(),
        json!(h.buckets).to_string(),
    ]
}
