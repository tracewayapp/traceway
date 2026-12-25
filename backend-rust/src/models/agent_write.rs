//! What agents changed, for the members of the organization to look up.

use serde::Serialize;

/// A change an agent made, or tried to.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AgentWrite {
    pub id: String,
    pub organization_id: i64,
    pub project_id: String,
    pub project_name: String,
    pub user_id: i64,
    pub user_email: String,
    pub credential_kind: String,
    pub credential_ref: String,
    pub credential_name: String,
    pub method: String,
    pub route: String,
    pub path: String,
    pub status_code: u16,
    pub created_at: String,
}
