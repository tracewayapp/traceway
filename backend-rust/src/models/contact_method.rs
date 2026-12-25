//! How a person wants to be paged: their contact methods, and the order in which those are tried.

use serde::Serialize;
use serde_json::Value;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ContactMethod {
    pub id: i64,
    pub user_id: i64,
    pub method_type: String,
    pub config: Value,
    pub enabled: bool,
    pub verified: bool,
    pub created_at: String,
}

/// How far proving a phone number has come.
pub struct Verification {
    pub verified: bool,
    /// Whether the code can still be used.
    pub valid: bool,
    pub attempts: i64,
    pub code_hash: String,
}

/// A step of a chain: which method, and how long after the page.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ChainStep {
    pub id: i64,
    pub contact_method_id: i64,
    pub delay_minutes: i64,
}
