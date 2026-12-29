//! Log records, and what selects them.

use std::borrow::Cow;

use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize, de::IgnoredAny};
use serde_json::value::RawValue;

use super::filter::{FieldFilter, Operator};

/// Which log records a request is about.
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Selection {
    /// The beginning, when it is left out.
    #[serde(default)]
    pub from_date: DateTime<Utc>,
    pub to_date: DateTime<Utc>,
    #[serde(default)]
    pub service_name: String,
    #[serde(default)]
    pub service_op: Operator,
    #[serde(default)]
    pub scope_name: String,
    #[serde(default)]
    pub scope_op: Operator,
    #[serde(default)]
    pub trace_id: String,
    #[serde(default)]
    pub trace_id_op: Operator,
    #[serde(default)]
    pub span_id: String,
    #[serde(default)]
    pub span_id_op: Operator,
    /// Whether to read the trace in every project of the organization.
    #[serde(default)]
    pub whole_trace: bool,
    #[serde(default)]
    pub min_severity: u8,
    /// The whole body of a record.
    #[serde(default)]
    pub body: String,
    #[serde(default)]
    pub body_op: Operator,
    #[serde(default)]
    pub field_filters: Vec<FieldFilter>,
    #[serde(default)]
    pub attribute_filters: Vec<AttributeFilter>,
    #[serde(default)]
    pub search: String,
    #[serde(default)]
    pub search_type: String,
    #[serde(default)]
    pub distributed_trace_id: Option<IgnoredAny>,
    #[serde(default)]
    pub exclude_trace_id: Option<IgnoredAny>,
}

/// A condition on the attributes of one `scope`.
#[derive(Default, Deserialize)]
#[serde(default)]
pub struct AttributeFilter {
    pub scope: String,
    pub key: String,
    pub value: String,
    pub exclude: bool,
    pub contains: bool,
    pub exists: bool,
}

/// What a column of `log_records` has to be.
pub struct Condition {
    pub column: &'static str,
    pub operator: Operator,
    pub value: String,
}

impl Selection {
    pub fn has_trace(&self) -> bool {
        !self.trace_id.is_empty()
    }

    pub fn searches_body(&self) -> bool {
        !self.search.is_empty() && matches!(self.search_type.as_str(), "" | "body")
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Record<'a> {
    pub id: &'a str,
    pub project_id: &'a str,
    pub timestamp: String,
    pub trace_id: &'a str,
    pub span_id: &'a str,
    pub trace_flags: u8,
    pub severity_text: &'a str,
    pub severity_number: u8,
    pub service_name: &'a str,
    pub body: &'a str,
    pub resource_schema_url: &'a str,
    pub resource_attributes: Cow<'a, RawValue>,
    pub scope_schema_url: &'a str,
    pub scope_name: &'a str,
    pub scope_version: &'a str,
    pub scope_attributes: Cow<'a, RawValue>,
    pub log_attributes: Cow<'a, RawValue>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Histogram {
    pub interval_seconds: i64,
    pub total: i64,
    pub buckets: Vec<Bucket>,
}

/// How many records of each level there are in one interval.
#[derive(Default, Serialize)]
pub struct Bucket {
    pub start: Option<DateTime<Utc>>,
    pub fatal: i64,
    pub error: i64,
    pub warn: i64,
    pub info: i64,
    pub debug: i64,
    pub trace: i64,
    pub unknown: i64,
}

impl Bucket {
    /// The count of a level as `LEVEL_SQL` numbers them.
    pub fn level(&mut self, level: i64) -> &mut i64 {
        match level {
            6 => &mut self.fatal,
            5 => &mut self.error,
            4 => &mut self.warn,
            3 => &mut self.info,
            2 => &mut self.debug,
            1 => &mut self.trace,
            _ => &mut self.unknown,
        }
    }
}
