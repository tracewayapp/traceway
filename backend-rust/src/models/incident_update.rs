//! What the public reads about the course of an incident.

use serde::Serialize;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct IncidentUpdate {
    pub id: i64,
    pub incident_id: i64,
    pub status: String,
    pub message: String,
    pub created_by: Option<i64>,
    pub created_at: String,
}
