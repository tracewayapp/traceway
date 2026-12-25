//! Remote configuration of SDKs: the rules of a project, and its captures.

use serde::Serialize;
use serde_json::Value;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Rule {
    pub id: i64,
    pub project_id: String,
    pub name: String,
    pub position: i64,
    pub enabled: bool,
    pub conditions: Value,
    pub settings: Value,
    pub created_by: Option<i64>,
    pub created_at: String,
    pub updated_at: String,
}

/// A rule's fields as they are stored.
pub struct RuleFields<'a> {
    pub name: &'a str,
    pub enabled: bool,
    pub conditions: &'a str,
    pub settings: &'a str,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Capture {
    pub delivered_at: Option<String>,
    pub applied_at: Option<String>,
    pub received_at: Option<String>,
    pub id: String,
    pub project_id: String,
    pub label: String,
    pub conditions: Value,
    pub actions: Value,
    pub expires_at: String,
    pub cancelled_at: Option<String>,
    pub created_by: Option<i64>,
    pub created_at: String,
    pub active: bool,
    pub status: &'static str,
}

impl Capture {
    /// How far the capture got, as the dashboard shows it.
    pub fn status(&self) -> &'static str {
        if self.cancelled_at.is_some() {
            return "Cancelled";
        }
        let received = self.received_at.is_some();
        match self.active {
            true if received => "Collecting",
            true if self.applied_at.is_some() => "Applied · awaiting data",
            true if self.delivered_at.is_some() => "Delivered · awaiting acknowledgement",
            true => "Waiting for client",
            false if received => "Completed",
            false => "Expired · no data received",
        }
    }
}

pub struct NewCapture<'a> {
    pub id: &'a str,
    pub project: &'a str,
    pub label: &'a str,
    pub conditions: &'a str,
    pub actions: &'a str,
    pub expires_at: &'a str,
    pub created_by: i64,
}

/// How far a capture got on a client it matched.
#[derive(Clone, Copy, Hash, PartialEq, Eq)]
pub enum Stage {
    Delivered,
    Applied,
    Received,
}
