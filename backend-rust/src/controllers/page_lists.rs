//! The pages of a project or an organization, a list page at a time.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    routing::post,
};
use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};

use super::pages::{Page, users};
#[cfg(feature = "pgch")]
use crate::db::remote::params_from_iter;
use crate::{
    Connection,
    app::App,
    db::telemetry,
    error::{Result, validation},
    middleware::{
        endpoint::{Role, allow},
        extract::Body,
    },
    models::{
        page::{self, Paginated, Pagination},
        project::Project,
    },
    time::stamp,
};
#[cfg(not(feature = "pgch"))]
use rusqlite::params_from_iter;

pub fn routes() -> Router<Arc<App>> {
    use Role::{Member, Project};
    Router::new()
        .route("/api/pages", post(allow(Project, list).agents_read()))
        .route(
            "/api/organizations/{organizationId}/overview/pages",
            post(allow(Member, of_organization).agents_read()),
        )
}

#[derive(Clone, Copy, Deserialize)]
#[serde(rename_all = "lowercase")]
enum Status {
    /// Open or acknowledged.
    Active,
    Open,
    Acknowledged,
    Resolved,
    #[serde(rename = "")]
    Any,
}

/// Which pages of an organization a list shows.
struct Filter {
    conditions: String,
    values: Vec<String>,
}

impl Filter {
    fn of(org: i64) -> Self {
        Self {
            conditions: "p.organization_id=?1".into(),
            values: vec![org.to_string()],
        }
    }

    /// Adds a condition on `?`, which can refer to its value more than once.
    fn and(&mut self, condition: &str, value: String) {
        self.values.push(value);
        let place = format!("?{}", self.values.len());
        self.conditions += &format!(" AND {}", condition.replace('?', &place));
    }

    fn status(&mut self, status: Status) {
        match status {
            Status::Any => (),
            Status::Active => self.conditions += " AND p.status<>'resolved'",
            Status::Open => self.and("p.status=?", "open".into()),
            Status::Acknowledged => self.and("p.status=?", "acknowledged".into()),
            Status::Resolved => self.and("p.status=?", "resolved".into()),
        }
    }

    fn read(&self, db: &Connection, page: page::Page) -> Result<Paginated<Page>> {
        let rows = format!(
            "FROM pages p JOIN projects pr ON pr.id=p.project_id WHERE {}",
            self.conditions
        );
        let total = db.query_row(
            &format!("SELECT count(*) {rows}"),
            params_from_iter(self.values.iter()),
            |row| row.get(0),
        )?;
        let data = db
            .prepare(&format!(
                "SELECT p.*,pr.name AS project_name {rows} ORDER BY p.created_at DESC,p.id DESC
                LIMIT {} OFFSET {}",
                page.size(),
                page.offset()
            ))?
            .query_map(params_from_iter(self.values.iter()), |row| {
                let mut page = Page::read(row)?;
                page.project_name = row.get("project_name")?;
                Ok(page)
            })?
            .collect::<rusqlite::Result<_>>()?;
        Ok(Paginated {
            data,
            pagination: page.of(total),
        })
    }
}

#[derive(Deserialize)]
struct List {
    status: Option<Status>,
    pagination: page::Page,
}

fn list(
    State(app): State<Arc<App>>,
    project: Project,
    Body(input): Body<List>,
) -> Result<Json<Paginated<Page>>> {
    let page = input.pagination.check()?;
    let mut filter = Filter::of(project.org);
    filter.and("p.project_id=?", project.id);
    filter.status(input.status.unwrap_or(Status::Any));
    let db = app.read()?;
    let mut pages = filter.read(&db, page)?;
    let users = users(&db, project.org)?;
    let named = |page: Page| {
        let mut page = page.named(&users);
        // Everybody knows the project they are in.
        page.project_name = None;
        page
    };
    pages.data = pages.data.into_iter().map(named).collect();
    Ok(Json(pages))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct OrganizationList {
    status: Option<Status>,
    #[serde(default)]
    search: String,
    from_date: Option<DateTime<Utc>>,
    to_date: Option<DateTime<Utc>>,
    pagination: page::Page,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct OrganizationPages {
    data: Vec<Page>,
    pagination: Pagination,
    open_pages_count: i64,
}

fn of_organization(
    State(app): State<Arc<App>>,
    Path(org): Path<i64>,
    Body(input): Body<OrganizationList>,
) -> Result<Json<OrganizationPages>> {
    let page = input.pagination.check()?;
    if let (Some(from), Some(to)) = (input.from_date, input.to_date)
        && to < from
    {
        return Err(validation(
            "The end of the range must not be before its start",
        ));
    }
    let mut filter = Filter::of(org);
    let search = input.search.to_lowercase();
    if !search.is_empty() {
        filter.and(
            "(lower(p.subject) LIKE ? ESCAPE '\\' OR lower(p.rule_name) LIKE ? ESCAPE '\\')",
            telemetry::like_pattern(&search),
        );
    }
    if let Some(from) = input.from_date {
        filter.and("p.created_at>=?", stamp(from));
    }
    if let Some(to) = input.to_date {
        filter.and("p.created_at<=?", stamp(to));
    }
    filter.status(match input.status {
        None | Some(Status::Any) => Status::Active,
        Some(status) => status,
    });
    let db = app.read()?;
    let Paginated { data, pagination } = filter.read(&db, page)?;
    let users = users(&db, org)?;
    let data = data.into_iter().map(|page| page.named(&users)).collect();
    Ok(Json(OrganizationPages {
        data,
        pagination,
        open_pages_count: open_in_organization(&db, org)?,
    }))
}

pub fn open_in_organization(db: &Connection, org: i64) -> Result<i64> {
    Ok(db.query_row(
        "SELECT count(*) FROM pages WHERE organization_id=? AND status='open'",
        [org],
        |row| row.get(0),
    )?)
}
