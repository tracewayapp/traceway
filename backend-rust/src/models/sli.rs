//! What an objective measures: its service level indicator, as the API and the database spell it.

use std::collections::BTreeMap;

use serde::{Deserialize, Serialize, de::DeserializeOwned};
use serde_json::Value;

use crate::{
    error::{Result, validation},
    json,
};

/// The kind a query source is stored under. A worker from before query sources fails on a kind it
/// does not know, where it would score the query as an empty named metric.
const STORED_QUERY_KIND: &str = "metric_query";

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(untagged)]
pub enum Sli {
    Endpoint(Endpoint),
    Span(Span),
    Task(Task),
    Monitor(Monitor),
    Metric(Metric),
    Session(Session),
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Endpoint {
    pub endpoint: String,
    #[serde(flatten)]
    pub good: Condition,
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Span {
    pub service_name: String,
    pub name: String,
    pub kind: Option<i64>,
    pub attributes: Vec<Attribute>,
    #[serde(flatten)]
    pub good: Condition,
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct Attribute {
    pub key: String,
    pub value: String,
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Task {
    pub task_name: String,
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Monitor {
    pub check_ids: Vec<i64>,
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Session {
    pub app_version: String,
    pub include_messages: bool,
}

/// A named metric, or a query when there is a `language`.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Metric {
    #[serde(rename = "type", skip_serializing_if = "Option::is_none")]
    pub language: Option<Language>,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub query: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub metric_name: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub aggregation: Option<Aggregation>,
    pub tags: BTreeMap<String, String>,
    pub operator: Operator,
    pub threshold: Option<f64>,
    pub missing_is_bad: bool,
}

/// What makes a request or span a good one.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Condition {
    pub good: Good,
    pub latency_threshold_ms: f64,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Good {
    Availability,
    Latency,
    #[default]
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Language {
    Promql,
    Logql,
    #[serde(alias = "")]
    Metric,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Aggregation {
    Avg,
    Min,
    Max,
    Sum,
    Last,
    /// Every observation of a client metric counts, instead of one value per slice.
    Distribution,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Operator {
    Gt,
    Gte,
    Lt,
    Lte,
    #[default]
    #[serde(other)]
    Unknown,
}

impl Operator {
    pub fn holds(self, value: f64, threshold: f64) -> bool {
        match self {
            Self::Gt => value > threshold,
            Self::Gte => value >= threshold,
            Self::Lt => value < threshold,
            Self::Lte => value <= threshold,
            Self::Unknown => false,
        }
    }
}

impl Condition {
    /// The longest a good request takes in nanoseconds, or none when it only has to succeed.
    pub fn slowest(&self) -> Option<i64> {
        (self.good == Good::Latency).then_some((self.latency_threshold_ms * 1e6) as i64)
    }
}

impl Sli {
    /// Reads a configuration without judging it, which `checked` does.
    pub fn read(kind: &str, config: &Value) -> Result<Self> {
        fn read<T: DeserializeOwned>(config: &Value) -> Result<T> {
            json::object(config).map_err(|_| validation("The SLI configuration is not valid JSON."))
        }
        Ok(match kind {
            "endpoint" => Self::Endpoint(read(config)?),
            "span" => Self::Span(read(config)?),
            "task" => Self::Task(read(config)?),
            "monitor" => Self::Monitor(read(config)?),
            "metric" => Self::Metric(read(config)?),
            "session" => Self::Session(read(config)?),
            _ => {
                return Err(validation(
                    "SLI kind must be one of: endpoint, span, task, monitor, metric, session.",
                ));
            }
        })
    }

    pub fn kind(&self) -> &'static str {
        match self {
            Self::Endpoint(_) => "endpoint",
            Self::Span(_) => "span",
            Self::Task(_) => "task",
            Self::Monitor(_) => "monitor",
            Self::Metric(_) => "metric",
            Self::Session(_) => "session",
        }
    }

    pub fn stored_kind(&self) -> &'static str {
        match self {
            Self::Metric(metric) if metric.language.is_some() => STORED_QUERY_KIND,
            _ => self.kind(),
        }
    }

    pub fn kind_of(stored: String) -> String {
        if stored == STORED_QUERY_KIND {
            "metric".into()
        } else {
            stored
        }
    }
}
