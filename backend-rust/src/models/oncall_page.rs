//! Pages: the alerts that wait for a person, and who took them.

use std::collections::BTreeMap;

use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};
use serde_json::Value;

#[derive(Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Page {
    pub id: i64,
    pub organization_id: i64,
    pub project_id: String,
    pub policy_id: Option<i64>,
    pub policy_snapshot: Value,
    pub rule_id: Option<i64>,
    pub rule_name: String,
    pub rule_type: String,
    pub subject: String,
    pub body: String,
    pub url: String,
    pub severity: String,
    pub urgency: String,
    pub status: String,
    pub event_count: i64,
    pub last_event_at: Option<String>,
    /// The step that was notified last, from 0. It is -1 before the first one.
    pub escalation_level: i64,
    pub repeat_iteration: i64,
    pub next_escalation_at: Option<String>,
    pub last_escalated_at: Option<String>,
    pub acknowledged_by: Option<i64>,
    pub acknowledged_via: String,
    pub acknowledged_at: Option<String>,
    pub resolved_by: Option<i64>,
    pub resolved_at: Option<String>,
    pub created_at: Option<String>,
    pub updated_at: Option<String>,
    pub issue_hash: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub acknowledged_by_name: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub resolved_by_name: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub project_name: Option<String>,
}

impl Page {
    /// With the names of the people who acknowledged and resolved it.
    pub fn named(mut self, users: &BTreeMap<i64, String>) -> Self {
        let name = |user: Option<i64>| {
            let name = users.get(&user?).filter(|name| !name.is_empty());
            name.cloned()
        };
        self.acknowledged_by_name = name(self.acknowledged_by);
        self.resolved_by_name = name(self.resolved_by);
        self
    }
}

#[derive(Clone, Copy, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Status {
    /// Open or acknowledged.
    Active,
    Open,
    Acknowledged,
    Resolved,
    #[serde(rename = "")]
    Any,
}

/// Which pages of an organization a list shows.
pub struct PageFilter<'a> {
    pub organization: i64,
    pub project: Option<&'a str>,
    /// In lower case.
    pub search: &'a str,
    pub from: Option<DateTime<Utc>>,
    pub to: Option<DateTime<Utc>>,
    pub status: Status,
}

/// An entry of the delivery log of a page.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Notification {
    pub id: i64,
    pub page_id: i64,
    pub level: i64,
    pub iteration: i64,
    pub user_id: Option<i64>,
    pub target_desc: String,
    pub method_type: String,
    pub status: String,
    pub error_msg: String,
    pub scheduled_for: Option<String>,
    pub created_at: String,
    pub sent_at: Option<String>,
}
