//! Notification channels: the services a project's rules can send to.

use serde::Serialize;
use serde_json::Value;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct NotificationChannel {
    pub id: i64,
    pub project_id: String,
    pub name: String,
    pub channel_type: String,
    pub config: Value,
    pub enabled: bool,
    pub created_by: Option<i64>,
    pub created_at: String,
    pub updated_at: String,
}
