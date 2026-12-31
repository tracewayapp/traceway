//! Pages: the alerts that wait for a person, and who took them.

use std::{collections::BTreeSet, sync::Arc};

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{get, post},
};
use serde::Deserialize;
use serde_json::{Value, json};

use crate::{
    Connection,
    app::App,
    error::{Error, Result, err, validation},
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::{self, Body, Raw},
    },
    models::{oncall_page::Page, project::Project},
    oncall,
    repositories::{
        telemetry::issues,
        transactional::{organizations, page_notifications, pages},
    },
    time::now,
};

const MAX_BULK: usize = 100;

pub fn routes() -> Router<Arc<App>> {
    use Role::Project;
    Router::new()
        .route(
            "/api/pages/open-count",
            get(allow(Project, open_count).agents_read()),
        )
        .route(
            "/api/pages/for-issues",
            post(allow(Project, for_issues).agents_read()),
        )
        .route(
            "/api/pages/bulk-acknowledge",
            post(allow(Project, bulk_acknowledge)),
        )
        .route(
            "/api/pages/bulk-resolve",
            post(allow(Project, bulk_resolve)),
        )
        .route("/api/pages/{id}", get(allow(Project, show).agents_read()))
        .route(
            "/api/pages/{id}/acknowledge",
            post(allow(Project, acknowledge).agents_write()),
        )
        .route(
            "/api/pages/{id}/resolve",
            post(allow(Project, resolve_page).agents_write()),
        )
}

fn find(db: &Connection, project: &str, id: i64) -> Result<Page> {
    pages::find(db, project, id)?.ok_or_else(missing)
}

fn open_count(State(app): State<Arc<App>>, project: Project) -> Result<Json<Value>> {
    let count = pages::open(&*app.read()?, &project.id)?;
    Ok(Json(json!({"count": count})))
}

#[derive(Deserialize)]
struct Issues {
    hashes: Vec<String>,
}

fn for_issues(
    State(app): State<Arc<App>>,
    project: Project,
    Body(input): Body<Issues>,
) -> Result<Json<Value>> {
    if input.hashes.len() > MAX_BULK {
        return Err(validation("a maximum of 100 issues can be checked at once"));
    }
    let db = app.read()?;
    let pages = pages::count_for_issues(&db, &project.id, &BTreeSet::from_iter(&input.hashes))?;
    Ok(Json(json!({"count": pages})))
}

fn show(State(app): State<Arc<App>>, project: Project, Path(id): Path<i64>) -> Result<Json<Value>> {
    let db = app.read()?;
    let page = find(&db, &project.id, id)?;
    let users = organizations::member_names(&db, project.org)?;
    let notifications = page_notifications::list(&db, id)?;
    Ok(Json(json!({
        "page": page.named(&users),
        "notifications": notifications,
        "users": users,
    })))
}

pub fn missing() -> Error {
    err(404, "Page not found")
}

fn conflict(message: &str, status: &str) -> Error {
    let body = json!({"error": message, "status": status});
    Error::json(StatusCode::CONFLICT, body)
}

fn acknowledge(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    Path(id): Path<i64>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let page = find(&tx, &project.id, id)?;
    if !oncall::acknowledge(&tx, id, Some(user.id), "dashboard")? {
        return Err(conflict("Page is not open", &page.status));
    }
    tx.commit()?;
    Ok(Json(json!({"message": "Page acknowledged"})))
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Resolve {
    archive_issue: bool,
}

/// The body is optional.
fn resolve_page(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    Path(id): Path<i64>,
    Raw(body): Raw,
) -> Result<Json<Value>> {
    let input: Resolve = if body.trim_ascii().is_empty() {
        Resolve::default()
    } else {
        extract::json(&body)?
    };
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let page = find(&tx, &project.id, id)?;
    if !oncall::resolve_by(&tx, id, Some(user.id))? {
        return Err(conflict("Page is already resolved", "resolved"));
    }
    if input.archive_issue {
        if page.issue_hash.is_empty() {
            return Err(validation("This page is not linked to an issue"));
        }
        if project.readonly {
            return Err(err(
                403,
                "Your role in this project is read-only, so archiving the issue is not permitted.",
            ));
        }
        archive(&app, &project.id, &BTreeSet::from([page.issue_hash]))?;
    }
    tx.commit()?;
    Ok(Json(
        json!({"message": "Page resolved", "archivedIssue": input.archive_issue}),
    ))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Bulk {
    ids: Vec<i64>,
    #[serde(default)]
    archive_issues: bool,
}

impl Bulk {
    /// The pages in the order in which everybody locks them.
    fn checked(mut self, done: &str) -> Result<Self> {
        if self.ids.is_empty() {
            return Err(err(400, "ids array is required"));
        }
        if self.ids.len() > MAX_BULK {
            return Err(validation(&format!(
                "a maximum of 100 pages can be {done} at once"
            )));
        }
        self.ids.sort_unstable();
        Ok(self)
    }
}

fn bulk_acknowledge(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    Body(input): Body<Bulk>,
) -> Result<Json<Value>> {
    let input = input.checked("acknowledged")?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let mut count = 0;
    for id in input.ids {
        let found = pages::find(&tx, &project.id, id)?.is_some();
        count += usize::from(found && oncall::acknowledge(&tx, id, Some(user.id), "dashboard")?);
    }
    tx.commit()?;
    Ok(Json(json!({"acknowledged": count})))
}

fn bulk_resolve(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    Body(input): Body<Bulk>,
) -> Result<Json<Value>> {
    let input = input.checked("resolved")?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let mut count = 0;
    let mut issues = BTreeSet::new();
    for id in input.ids {
        let Some(page) = pages::find(&tx, &project.id, id)? else {
            continue;
        };
        // The issue of a page that somebody else resolved first is archived all the same.
        if input.archive_issues && !page.issue_hash.is_empty() {
            issues.insert(page.issue_hash);
        }
        count += usize::from(oncall::resolve_by(&tx, id, Some(user.id))?);
    }
    if !issues.is_empty() {
        if project.readonly {
            return Err(err(
                403,
                "Your role in this project is read-only, so archiving the issues is not permitted.",
            ));
        }
        archive(&app, &project.id, &issues)?;
    }
    tx.commit()?;
    Ok(Json(
        json!({"resolved": count, "archivedIssues": issues.len()}),
    ))
}

fn archive(app: &App, project: &str, hashes: &BTreeSet<String>) -> Result<()> {
    let mut store = app.store()?;
    let tx = store.transaction()?;
    let at = now();
    for hash in hashes {
        issues::archive(&tx, project, hash, &at)?;
    }
    tx.commit()?;
    Ok(())
}
