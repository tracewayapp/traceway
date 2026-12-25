//! Status pages: what an organization shows of its monitors.

use serde::Serialize;
use serde_json::Value;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct StatusPage {
    pub id: i64,
    pub organization_id: i64,
    pub slug: String,
    pub name: String,
    pub is_public: bool,
    pub check_ids: Value,
    pub description: String,
    pub logo_key: String,
    pub custom_domain: String,
    pub created_at: String,
    pub updated_at: String,
}

impl StatusPage {
    /// The monitors on the page, in their order.
    pub fn checks(&self) -> impl Iterator<Item = i64> {
        let ids = self.check_ids.as_array();
        ids.into_iter().flatten().filter_map(Value::as_i64)
    }
}

/// What a visitor of a page's own domain is told before the page loads.
pub struct Shown {
    pub name: String,
    pub slug: String,
    pub description: String,
}
