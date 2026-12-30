//! Alert rules: as the dashboard edits them, and as the server looks at them.

use std::fmt;

use chrono::{DateTime, Utc};
use serde::{
    Deserialize, Serialize,
    de::{IntoDeserializer, value::StrDeserializer},
};
use serde_json::Value;

use super::message::Severity;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Kind {
    AiConversationCost,
    AiFlaggedContent,
    AiTraceCost,
    ApdexDrop,
    CheckDown,
    EndpointErrorRate,
    EndpointP95Threshold,
    EndpointP99Threshold,
    ErrorCountThreshold,
    ErrorRateThreshold,
    ErrorRegression,
    ImpactScoreCritical,
    ImpactScoreHigh,
    ImpactScoreMedium,
    MetricReleaseRegression,
    MetricThreshold,
    NewError,
    NoData,
    SloBudgetConsumed,
    SloBurnRate,
    TaskDurationThreshold,
    TaskFailureRate,
    ThroughputDrop,
}

impl Kind {
    pub fn parse(name: &str) -> Option<Self> {
        let name: StrDeserializer<serde::de::value::Error> = name.into_deserializer();
        Self::deserialize(name).ok()
    }

    pub fn about_ai(self) -> bool {
        matches!(
            self,
            Self::AiConversationCost | Self::AiFlaggedContent | Self::AiTraceCost
        )
    }

    /// Whether the rule waits for something to be reported instead of looking for it.
    pub fn is_event(self) -> bool {
        self.about_ai()
            || matches!(
                self,
                Self::CheckDown | Self::NewError | Self::ErrorRegression
            )
    }

    /// Whether the rule stays in its state until it recovers, and tells of each change once.
    pub fn has_state(self) -> bool {
        matches!(self, Self::SloBudgetConsumed | Self::SloBurnRate)
    }
}

impl fmt::Display for Kind {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        self.serialize(f)
    }
}

/// Where a rule sends its messages.
#[derive(Clone, Debug, PartialEq)]
pub struct Channel {
    pub id: i64,
    pub kind: String,
    pub config: String,
    pub name: String,
}

/// An enabled rule with everything a message of it needs.
#[derive(Clone, Debug)]
pub struct Rule {
    pub id: i64,
    pub project: String,
    pub project_name: String,
    pub kind: Kind,
    pub name: String,
    /// Replaces the severity the rule would choose.
    pub severity: Severity,
    pub cooldown_minutes: i64,
    pub config: Value,
    pub channel: Channel,
}

/// What a rule remembers between two looks.
pub struct State {
    pub id: i64,
    pub firing: bool,
    /// What it noted about its reports.
    pub detail: String,
    /// Changes with every write, as it is stored.
    pub revision: String,
}

/// A rule as it is stored and edited.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct NotificationRule {
    pub id: i64,
    pub project_id: String,
    pub channel_id: i64,
    pub name: String,
    pub rule_type: String,
    pub config: Value,
    pub enabled: bool,
    pub cooldown_minutes: i64,
    pub severity: String,
    pub snoozed_until: Option<String>,
    pub created_by: Option<i64>,
    pub created_at: String,
    pub updated_at: String,
    /// Only in lists.
    #[serde(flatten)]
    pub channel: Option<RuleChannel>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RuleChannel {
    pub channel_name: String,
    pub channel_type: String,
}

/// An alert about one of the series of a rule that has not been closed.
pub struct Firing {
    pub token: String,
    pub notified_at: DateTime<Utc>,
    pub silent_since: Option<DateTime<Utc>>,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_kind_is_spelled_as_it_is_stored() {
        let kind = Kind::EndpointP95Threshold;
        assert_eq!(kind.to_string(), "endpoint_p95_threshold");
        assert_eq!(Kind::parse("endpoint_p95_threshold"), Some(kind));
        assert_eq!(Kind::parse("nope"), None);
    }
}
