//! The distributions of ClickHouse, which adds minutes up to hours and days by itself.

use std::sync::LazyLock;

use chrono::{DateTime, TimeDelta, Utc};
use serde_json::json;

use crate::models::histogram::{Dims, Histogram};

/// The dimensions ClickHouse keeps in columns of their own; the others stay in the tags map.
const COLUMNS: [(&str, &str); 11] = [
    ("service.version", "release"),
    ("deployment.environment.name", "env"),
    ("os.name", "os"),
    ("os.major", "os_major"),
    ("browser.name", "client"),
    ("browser.major", "client_major"),
    ("device.form_factor", "form_factor"),
    ("device.class", "device_class"),
    ("network.type", "network"),
    ("country", "country"),
    ("url.path", "view"),
];

/// The dimensions of a row as one map.
pub fn dimensions() -> &'static str {
    static MAP: LazyLock<String> = LazyLock::new(|| {
        let columns = COLUMNS.map(|(key, column)| format!("'{key}',{column}"));
        format!(
            "mapUpdate(tags,CAST(mapFilter((k,v)->v!='',map({})) AS Map(LowCardinality(String),String)))",
            columns.join(",")
        )
    });
    &MAP
}

/// The dimensions in one order, which tells series apart.
pub fn series_key() -> String {
    format!("mapSort({})", dimensions())
}

/// Finds the rows of every grain.
pub const ANY_GRAIN: &str = "";

/// The finest ClickHouse table that still holds a range, and the seconds a row of it covers.
fn table(from: DateTime<Utc>, to: DateTime<Utc>) -> (&'static str, i64) {
    let day = TimeDelta::days;
    let (span, age) = (to - from, Utc::now() - from);
    if span <= day(3) && age < day(7) {
        ("metric_histograms", 60)
    } else if span <= day(60) && age < day(90) {
        ("metric_histograms_1h", 3600)
    } else {
        ("metric_histograms_1d", 86400)
    }
}

/// The table to read a range from, the seconds a row of it covers, and its buckets as JSON.
pub fn source(from: DateTime<Utc>, to: DateTime<Utc>) -> (&'static str, String, &'static str) {
    let (table, grain) = table(from, to);
    let buckets = "toJSONString(mapFromArrays(tupleElement(buckets,1),tupleElement(buckets,2)))";
    (table, grain.to_string(), buckets)
}

/// Where to look up which distributions and dimensions a range has.
pub fn discovery(from: DateTime<Utc>) -> (&'static str, DateTime<Utc>) {
    let hour = from.timestamp().div_euclid(3600) * 3600;
    let from = DateTime::from_timestamp(hour, 0).unwrap_or(from);
    ("metric_histograms_1h", from)
}

/// The columns a row is inserted with.
pub fn fields() -> &'static str {
    static LIST: LazyLock<String> = LazyLock::new(|| {
        let dims = format!("{},tags", COLUMNS.map(|(_, column)| column).join(","));
        format!(
            "project_id,name,recorded_at,{dims},buckets,cnt,total,min_val,max_val,zero_cnt,weight_squares"
        )
    });
    &LIST
}

/// The values of a new row from its time to its buckets.
pub fn row(at: DateTime<Utc>, tags: &Dims, h: &Histogram) -> Vec<String> {
    let mut values = vec![at.format("%Y-%m-%d %H:%M:%S").to_string()];
    let mut tags = tags.clone();
    values.extend(COLUMNS.map(|(key, _)| tags.remove(key).unwrap_or_default()));
    values.push(json!(tags).to_string());
    let places: Vec<_> = h.buckets.keys().collect();
    // As texts, because a number may lose its last digit when it is read from JSON.
    let counts: Vec<_> = h.buckets.values().map(f64::to_string).collect();
    values.push(json!([places, counts]).to_string());
    values
}
