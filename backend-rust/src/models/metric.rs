//! What is known about metrics and read of them.

use std::collections::BTreeMap;

use chrono::{DateTime, Utc};
use serde::Serialize;
use serde_json::Value;

/// The type and the unit of each registered metric, by its name.
pub type Registry = BTreeMap<String, (String, String)>;

/// How the values of an interval become one.
#[derive(Clone, Copy, PartialEq)]
pub enum Aggregation {
    Avg,
    Min,
    Max,
    Sum,
    Count,
    Last,
    Rate,
    Percentile,
    GoodRatio,
}

/// Which value of a rollup bucket is the sample.
#[derive(Clone, Copy, PartialEq, Eq, Hash)]
pub enum Pick {
    Average,
    Minimum,
    Maximum,
}

#[derive(Serialize)]
pub struct Point {
    pub timestamp: DateTime<Utc>,
    pub value: f64,
}

/// A session behind a value of a metric.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Exemplar {
    pub name: String,
    pub recorded_at: DateTime<Utc>,
    pub dims: Value,
    pub value: f64,
    pub session_id: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub target: String,
}

/// A metric as the registry has it.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Registered {
    pub id: i64,
    pub project_id: String,
    pub name: String,
    pub metric_type: String,
    pub unit: String,
    pub description: String,
    pub created_at: String,
}
