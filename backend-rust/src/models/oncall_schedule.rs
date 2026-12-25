//! On-call schedules: the calendar of a team, and who stands in for whom.

use serde::Serialize;
use serde_json::Value;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Schedule {
    pub id: i64,
    pub organization_id: i64,
    pub team_id: i64,
    pub name: String,
    pub description: String,
    pub timezone: String,
    pub definition: Value,
    pub created_by: Option<i64>,
    pub created_at: String,
    pub updated_at: String,
}

/// Somebody who stands in for whoever the schedule names.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Override {
    pub id: i64,
    pub schedule_id: i64,
    pub user_id: i64,
    pub start_at: String,
    pub end_at: String,
    pub created_by: Option<i64>,
    pub created_at: String,
}
