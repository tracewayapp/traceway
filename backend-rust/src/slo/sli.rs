//! What an objective measures: its service level indicator, as the API and the database spell it.

use std::collections::BTreeMap;

use serde::{Deserialize, Serialize, de::DeserializeOwned};
use serde_json::Value;

use crate::{
    client_metrics,
    error::{Result, validation},
    json, query,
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
    good: Good,
    latency_threshold_ms: f64,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
enum Good {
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

    fn checked(self) -> Result<Self> {
        match self.good {
            Good::Availability => Ok(Self {
                latency_threshold_ms: 0.,
                ..self
            }),
            Good::Latency if self.latency_threshold_ms > 0. => Ok(self),
            Good::Latency => Err(validation("Latency threshold must be above 0 ms.")),
            Good::Unknown => Err(validation(
                "Good condition must be availability or latency.",
            )),
        }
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

    /// The indicator in the one spelling that is stored, or why it cannot be measured.
    pub fn checked(self) -> Result<Self> {
        Ok(match self {
            Self::Endpoint(endpoint) => Self::Endpoint(Endpoint {
                endpoint: trimmed(endpoint.endpoint),
                good: endpoint.good.checked()?,
            }),
            Self::Span(span) => Self::Span(span.checked()?),
            Self::Task(task) => Self::Task(Task {
                task_name: trimmed(task.task_name),
            }),
            Self::Monitor(monitor) => Self::Monitor(monitor.checked()?),
            Self::Metric(metric) => Self::Metric(metric.checked()?),
            Self::Session(session) => Self::Session(Session {
                app_version: trimmed(session.app_version),
                ..session
            }),
        })
    }
}

fn trimmed(text: String) -> String {
    text.trim().to_owned()
}

impl Span {
    fn checked(self) -> Result<Self> {
        if self.kind.is_some_and(|kind| !(0..=5).contains(&kind)) {
            return Err(validation("Span kind must be between 0 and 5."));
        }
        if self.attributes.len() > 10 {
            return Err(validation("At most 10 attribute filters are allowed."));
        }
        let attributes = self
            .attributes
            .into_iter()
            .map(Attribute::checked)
            .collect::<Result<_>>()?;
        Ok(Self {
            service_name: trimmed(self.service_name),
            name: trimmed(self.name),
            kind: self.kind,
            attributes,
            good: self.good.checked()?,
        })
    }
}

impl Attribute {
    fn checked(self) -> Result<Self> {
        let key = trimmed(self.key);
        if key.is_empty() {
            return Err(validation("Attribute filters need a key."));
        }
        if key.contains(['"', '\\']) || key.len() > 256 {
            return Err(validation(
                "Attribute keys cannot contain quotes or backslashes.",
            ));
        }
        if self.value.is_empty() {
            return Err(validation("An attribute filter needs a value."));
        }
        Ok(Self { key, ..self })
    }
}

impl Monitor {
    fn checked(self) -> Result<Self> {
        if self.check_ids.len() > 50 {
            return Err(validation("At most 50 monitors are allowed."));
        }
        let mut check_ids = vec![];
        for id in self.check_ids {
            if id > 0 && !check_ids.contains(&id) {
                check_ids.push(id);
            }
        }
        if check_ids.is_empty() {
            return Err(validation("Select at least one monitor."));
        }
        Ok(Self { check_ids })
    }
}

impl Metric {
    fn checked(self) -> Result<Self> {
        let metric = Self {
            language: self.language.filter(|l| *l != Language::Metric),
            query: trimmed(self.query),
            metric_name: trimmed(self.metric_name),
            ..self
        };
        if metric.language.is_some() || !metric.query.is_empty() {
            metric.check_query()?;
        } else {
            metric.check_named()?;
        }
        if metric.operator == Operator::Unknown {
            return Err(validation("Operator must be one of: gt, gte, lt, lte."));
        }
        if metric.threshold.is_none() {
            return Err(validation("Threshold is required."));
        }
        if metric.tags.len() > 20 {
            return Err(validation("At most 20 tag filters are allowed."));
        }
        Ok(metric)
    }

    fn check_query(&self) -> Result<()> {
        if !matches!(self.language, Some(Language::Promql | Language::Logql)) {
            return Err(validation("Choose promql or logql for a query source."));
        }
        if !self.metric_name.is_empty() || self.aggregation.is_some() || !self.tags.is_empty() {
            return Err(validation(
                "Put metric names, filters and aggregations in the query.",
            ));
        }
        if self.query.is_empty() {
            return Err(validation("Query is required."));
        }
        Ok(())
    }

    fn check_named(&self) -> Result<()> {
        if self.metric_name.is_empty() {
            return Err(validation("Metric name is required."));
        }
        let distribution = match self.aggregation {
            None | Some(Aggregation::Unknown) => {
                return Err(validation(
                    "Aggregation must be one of: avg, min, max, sum, last, distribution.",
                ));
            }
            Some(aggregation) => aggregation == Aggregation::Distribution,
        };
        if client_metrics::catalog(&self.metric_name).is_some() {
            match (
                client_metrics::distribution(&self.metric_name),
                distribution,
            ) {
                (true, false) => {
                    return Err(validation(
                        "Use Every observation for a client distribution metric.",
                    ));
                }
                (false, true) => {
                    return Err(validation(
                        "Every observation requires a distribution metric, not a counter.",
                    ));
                }
                _ => {}
            }
        }
        if distribution && self.missing_is_bad {
            return Err(validation(
                "Missing data cannot be counted as bad observations for a distribution.",
            ));
        }
        Ok(())
    }
}

/// An indicator and the length of the slices it is counted in.
#[derive(Debug, Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Definition {
    sli_kind: String,
    sli_config: Option<Value>,
    bucket_minutes: i64,
}

impl Definition {
    pub fn checked(&self) -> Result<(Sli, i64)> {
        let Some(config) = &self.sli_config else {
            return Err(validation("SLI configuration is required."));
        };
        let sli = Sli::read(&self.sli_kind, config)?.checked()?;
        let Sli::Metric(metric) = &sli else {
            return Ok((sli, 1));
        };
        let minutes = self.bucket_minutes;
        if !matches!(minutes, 1 | 5 | 15 | 60) {
            return Err(validation("Slice length must be 1, 5, 15 or 60 minutes."));
        }
        if let Some(language) = metric.language {
            let logs = language == Language::Logql;
            query::validate_slo(&metric.query, logs, minutes * 60_000)?;
        }
        Ok((sli, minutes))
    }
}

#[cfg(test)]
mod tests {
    use serde_json::json;

    use super::*;

    fn checked(kind: &str, config: Value) -> Result<Value> {
        let sli = Sli::read(kind, &config)?.checked()?;
        Ok(serde_json::to_value(sli).unwrap())
    }

    #[test]
    fn a_configuration_is_stored_in_one_spelling() {
        let endpoint =
            json!({"endpoint": " GET / ", "good": "availability", "latencyThresholdMs": 5});
        assert_eq!(
            checked("endpoint", endpoint).unwrap(),
            json!({"endpoint": "GET /", "good": "availability", "latencyThresholdMs": 0.0})
        );
        let query = json!({"type": "promql", "query": "up ", "tags": null, "operator": "lt", "threshold": 1});
        assert_eq!(
            checked("metric", query).unwrap(),
            json!({"type": "promql", "query": "up", "tags": {}, "operator": "lt",
                "threshold": 1.0, "missingIsBad": false})
        );
        assert_eq!(
            checked("monitor", json!({"checkIds": [3, 0, 3, 1]})).unwrap(),
            json!({"checkIds": [3, 1]})
        );
    }

    #[test]
    fn a_query_source_is_stored_under_its_own_kind() {
        let kind = |config| Sli::read("metric", &config).unwrap().stored_kind();
        assert_eq!(kind(json!({"type": "logql", "query": "x"})), "metric_query");
        assert_eq!(kind(json!({"metricName": "cpu"})), "metric");
        assert_eq!(Sli::kind_of("metric_query".into()), "metric");
    }

    #[test]
    fn a_configuration_that_cannot_be_measured_says_why() {
        let refused = |kind, config| checked(kind, config).unwrap_err().message().to_owned();
        assert_eq!(
            refused("endpoint", json!({"good": 5})),
            "The SLI configuration is not valid JSON."
        );
        assert_eq!(
            refused("span", json!({"good": "fast"})),
            "Good condition must be availability or latency."
        );
        assert_eq!(
            refused("metric", json!({"type": "sql", "query": "x"})),
            "Choose promql or logql for a query source."
        );
    }
}
