//! What the span explorer searches for.

use chrono::{DateTime, Utc};
use serde::Deserialize;

use super::filter::Operator;

/// The spans of a project in a time range that meet every condition.
pub struct SpanFilter {
    pub project: String,
    pub from: DateTime<Utc>,
    pub to: DateTime<Utc>,
    pub conditions: Vec<Condition>,
    /// A part of the name.
    pub name: String,
    /// In milliseconds, and 0 for no limit.
    pub shortest: f64,
    pub longest: f64,
    pub attributes: Vec<SpanAttribute>,
}

/// What a built-in field has to be.
pub struct Condition {
    pub field: Field,
    pub operator: Operator,
    pub value: String,
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Field {
    Service,
    Trace,
    Kind,
    Status,
}

/// What an attribute has to be.
#[derive(Clone, Default, Deserialize)]
#[serde(default)]
pub struct SpanAttribute {
    pub key: String,
    pub value: String,
    pub exclude: bool,
    pub contains: bool,
    pub exists: bool,
}
