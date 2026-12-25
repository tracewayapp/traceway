//! Escalation policies: whom a page goes to, step by step, until somebody takes it.

use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::json::or_default;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Policy {
    pub id: i64,
    pub organization_id: i64,
    pub name: String,
    pub definition: Value,
    pub created_by: Option<i64>,
    pub created_at: String,
    pub updated_at: String,
}

/// The document a policy is stored as.
#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Definition {
    pub schema_version: i64,
    #[serde(deserialize_with = "or_default")]
    pub steps: Vec<Step>,
    /// How often the steps start over when nobody took the page.
    pub repeat_count: i64,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub urgency: String,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Step {
    #[serde(deserialize_with = "or_default")]
    pub targets: Vec<Target>,
    pub delay_minutes: i64,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default)]
pub struct Target {
    #[serde(rename = "type")]
    pub kind: String,
    pub id: i64,
}

impl Definition {
    /// Whether a step goes to one of these teams, schedules or whatever `kind` is.
    pub fn targets(&self, kind: &str, ids: &[i64]) -> bool {
        let mut targets = self.steps.iter().flat_map(|step| &step.targets);
        targets.any(|target| target.kind == kind && ids.contains(&target.id))
    }
}
