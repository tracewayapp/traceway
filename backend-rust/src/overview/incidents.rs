//! The incidents of an organization: those of its monitors, and those recorded on its status pages.

use std::sync::Arc;

use axum::{
    Json,
    extract::{Path, State},
};
use chrono::{DateTime, Utc};
use rusqlite::params;
use serde::{Deserialize, Serialize};

use super::check_range;
use crate::{
    Row,
    app::App,
    display_date,
    error::Result,
    http::{
        extract::Body,
        page::{Page, Paginated},
    },
    stamp,
};

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Search {
    from_date: Option<DateTime<Utc>>,
    to_date: Option<DateTime<Utc>>,
    #[serde(default)]
    search: String,
    pagination: Page,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Incident {
    id: i64,
    check_id: Option<i64>,
    project_id: Option<String>,
    status_page_id: Option<i64>,
    title: String,
    started_at: String,
    resolved_at: Option<String>,
    error_message: String,
    check_name: Option<String>,
    status_page_name: Option<String>,
    updates_count: i64,
    post_mortem_id: Option<i64>,
}

impl Incident {
    fn read(row: &Row) -> rusqlite::Result<Self> {
        Ok(Self {
            id: row.get(0)?,
            check_id: row.get(1)?,
            project_id: row.get(2)?,
            status_page_id: row.get(3)?,
            title: row.get(4)?,
            started_at: display_date(row.get(5)?),
            resolved_at: row.get::<_, Option<String>>(6)?.map(display_date),
            error_message: row.get(7)?,
            check_name: row.get(8)?,
            status_page_name: row.get(9)?,
            updates_count: row.get(10)?,
            post_mortem_id: row.get(11)?,
        })
    }

    fn contains(&self, lowercase: &str) -> bool {
        let names = [&self.check_name, &self.status_page_name];
        [&self.title, &self.error_message]
            .into_iter()
            .chain(names.into_iter().flatten())
            .any(|text| text.to_lowercase().contains(lowercase))
    }
}

/// The incidents that lasted into the range, the latest first.
pub(super) fn list(
    State(app): State<Arc<App>>,
    Path(organization): Path<i64>,
    Body(search): Body<Search>,
) -> Result<Json<Paginated<Incident>>> {
    let page = search.pagination.check()?;
    if let (Some(from), Some(to)) = (search.from_date, search.to_date) {
        check_range(from, to)?;
    }
    let from = stamp(search.from_date.unwrap_or_default());
    let to = search.to_date.map_or("9999-12-31T23:59:59Z".into(), stamp);
    let db = app.read()?;
    let mut statement = db.prepare(
        "SELECT i.id,i.check_id,i.project_id,i.status_page_id,i.title,i.started_at,i.resolved_at,
            i.error_message,c.name,s.name,
            (SELECT count(*) FROM incident_updates u WHERE u.incident_id=i.id),
            (SELECT m.id FROM post_mortems m WHERE m.incident_id=i.id)
        FROM check_incidents i LEFT JOIN synthetic_checks c ON c.id=i.check_id
        LEFT JOIN projects p ON p.id=c.project_id LEFT JOIN status_pages s ON s.id=i.status_page_id
        WHERE coalesce(s.organization_id,p.organization_id)=?
            AND (i.resolved_at IS NULL OR i.resolved_at>=?) AND i.started_at<=?
        ORDER BY i.started_at DESC,i.id DESC",
    )?;
    let mut incidents = statement
        .query_map(params![organization, from, to], Incident::read)?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    // SQLite only knows the case of ASCII.
    let wanted = search.search.to_lowercase();
    incidents.retain(|incident| incident.contains(&wanted));
    let pagination = page.of(incidents.len());
    let data = incidents.into_iter().skip(page.offset()).take(page.size());
    Ok(Json(Paginated {
        data: data.collect(),
        pagination,
    }))
}
