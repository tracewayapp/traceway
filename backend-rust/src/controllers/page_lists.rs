//! The pages of a project or an organization, a list page at a time.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    routing::post,
};
use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};

use crate::{
    Connection,
    app::App,
    error::{Result, validation},
    middleware::{
        endpoint::{Role, allow},
        extract::Body,
    },
    models::{
        oncall_page::{Page, PageFilter, Status},
        page::{self, Paginated, Pagination},
        project::Project,
    },
    repositories::transactional::{organizations, pages},
};

pub fn routes() -> Router<Arc<App>> {
    use Role::{Member, Project};
    Router::new()
        .route("/api/pages", post(allow(Project, list).agents_read()))
        .route(
            "/api/organizations/{organizationId}/overview/pages",
            post(allow(Member, of_organization).agents_read()),
        )
}

fn read(db: &Connection, filter: &PageFilter, page: page::Page) -> Result<Paginated<Page>> {
    let (data, total) = pages::list(db, filter, page)?;
    Ok(Paginated {
        data,
        pagination: page.of(total),
    })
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
    let filter = PageFilter {
        organization: project.org,
        project: Some(&project.id),
        search: "",
        from: None,
        to: None,
        status: input.status.unwrap_or(Status::Any),
    };
    let db = app.read()?;
    let mut pages = read(&db, &filter, page)?;
    let users = organizations::member_names(&db, project.org)?;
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
    let search = input.search.to_lowercase();
    let filter = PageFilter {
        organization: org,
        project: None,
        search: &search,
        from: input.from_date,
        to: input.to_date,
        status: match input.status {
            None | Some(Status::Any) => Status::Active,
            Some(status) => status,
        },
    };
    let db = app.read()?;
    let Paginated { data, pagination } = read(&db, &filter, page)?;
    let users = organizations::member_names(&db, org)?;
    let data = data.into_iter().map(|page| page.named(&users)).collect();
    Ok(Json(OrganizationPages {
        data,
        pagination,
        open_pages_count: pages::open_in_organization(&db, org)?,
    }))
}
