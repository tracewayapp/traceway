//! Post-mortems: what a project's members write about an incident.

use serde::Serialize;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PostMortem {
    pub id: i64,
    pub organization_id: i64,
    pub project_id: String,
    pub incident_id: Option<i64>,
    pub title: String,
    /// Left out of lists.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub content_md: Option<String>,
    pub tags: Vec<String>,
    pub created_by: Option<i64>,
    pub updated_by: Option<i64>,
    pub created_at: String,
    pub updated_at: String,
    #[serde(flatten)]
    pub authors: Option<Authors>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Authors {
    pub created_by_name: Option<String>,
    pub updated_by_name: Option<String>,
}

/// Which post-mortems a list is about.
pub struct PostMortemFilter<'a> {
    pub search: &'a str,
    /// Those with every one of these.
    pub tags: Vec<&'a str>,
}

/// A line of the log of who changed what.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Event {
    pub id: i64,
    pub post_mortem_id: i64,
    pub user_id: Option<i64>,
    pub action: String,
    pub changes: Vec<String>,
    pub created_at: String,
    pub user_name: Option<String>,
}
