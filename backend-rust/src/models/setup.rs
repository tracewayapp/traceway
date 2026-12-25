//! Setting up projects from a terminal.

use serde_json::Value;

/// Whoever holds a setup token.
pub struct Session {
    pub user: i64,
    pub organization: i64,
    pub organization_name: String,
    pub email: String,
}

/// What was decided on a plan.
pub struct PlanOutcome {
    pub status: String,
    pub reject_reason: Option<String>,
    /// What became of its projects, as JSON.
    pub result: Option<String>,
}

/// What a setup program wants to create.
pub struct SetupPlan {
    pub id: String,
    pub status: String,
    pub payload: Value,
    pub created_at: String,
    pub requested_by_email: String,
    pub reject_reason: Option<String>,
    /// What became of its projects, as JSON.
    pub result: Option<String>,
}
