//! Saved filters: named sets of filters of a page.

use serde::Serialize;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SavedFilter {
    pub id: i64,
    pub project_id: String,
    /// Who keeps it for themselves, or nobody when the project shares it.
    pub owner_id: Option<i64>,
    pub page: String,
    pub name: String,
    pub query: String,
    pub created_by: Option<i64>,
    pub created_at: String,
    pub updated_at: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ListedFilter {
    #[serde(flatten)]
    pub filter: SavedFilter,
    pub created_by_name: Option<String>,
}
