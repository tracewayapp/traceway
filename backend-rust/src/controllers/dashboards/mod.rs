//! Dashboards: tabs of widgets that an organization owns and any of its projects can show.

pub mod access;
pub mod board;
pub mod definition;
mod embed;
mod home;
mod import;
mod templates;
mod widgets;

use std::{collections::HashSet, sync::Arc};

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{delete, get, post, put},
};
use rusqlite::params;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use uuid::Uuid;

use access::{Destination, check_member, check_writer, no_organization};
use board::{Board, Draft, Summary, check_name, cut_name, free_name, name_taken};
pub use definition::{Definition, Widget};
pub use templates::{add as add_template, populate};

use crate::{
    Connection,
    app::App,
    controllers::account,
    error::{Result, err},
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::{Body, Query},
    },
    models::project::Project,
};

const MAX_BODY: usize = 5 << 20;

pub fn routes() -> Router<Arc<App>> {
    use Role::{Project, ProjectWriter, User};
    Router::new()
        .route(
            "/api/dashboards",
            get(allow(Project, list).agents_read()).post(allow(User, create).body_limit(MAX_BODY)),
        )
        .route(
            "/api/dashboards/library",
            get(allow(User, library).agents_read()),
        )
        .route("/api/dashboards/export", get(allow(User, export_all)))
        .route(
            "/api/dashboards/import",
            post(
                allow(User, import::import)
                    .agents_write()
                    .body_limit(MAX_BODY),
            ),
        )
        .route(
            "/api/dashboards/import/grafana",
            post(allow(User, crate::services::grafana::import).body_limit(MAX_BODY)),
        )
        .route(
            "/api/dashboards/populate-defaults",
            post(allow(ProjectWriter, templates::populate_defaults)),
        )
        .route(
            "/api/dashboards/reorder",
            put(allow(ProjectWriter, home::reorder_dashboards)),
        )
        .route(
            "/api/dashboards/starred",
            get(allow(Project, home::starred).agents_read()),
        )
        .route(
            "/api/dashboards/{id}",
            get(allow(User, show).agents_read())
                .put(allow(User, update).body_limit(MAX_BODY))
                .delete(allow(User, remove)),
        )
        .route(
            "/api/dashboards/{id}/export",
            get(allow(User, export).agents_read()),
        )
        .route("/api/dashboards/{id}/apply", put(allow(User, apply)))
        .route(
            "/api/dashboards/{id}/apply/{projectId}",
            delete(allow(User, withdraw)),
        )
        .route("/api/dashboards/{id}/copy", post(allow(User, copy)))
        .route(
            "/api/dashboards/{id}/widgets",
            post(allow(User, widgets::add)),
        )
        .route(
            "/api/dashboards/{id}/widgets/reorder",
            put(allow(User, widgets::reorder)),
        )
        .route(
            "/api/dashboards/{id}/widgets/{wid}",
            put(allow(User, widgets::update)).delete(allow(User, widgets::remove)),
        )
        .route(
            "/api/dashboards/{id}/widgets/{wid}/star",
            put(allow(ProjectWriter, home::star)),
        )
        .route(
            "/api/starred-widgets/reorder",
            put(allow(ProjectWriter, home::reorder_starred)),
        )
        .route(
            "/api/starred-widgets/{id}",
            put(allow(ProjectWriter, home::resize)),
        )
        .route(
            "/api/dashboard-templates",
            get(allow(User, templates::list).agents_read()),
        )
        .route(
            "/api/dashboard-templates/{key}/install",
            post(allow(User, templates::install)),
        )
        .merge(embed::routes())
}

/// The project the dashboard has open, which it names in every request. On a route about the
/// dashboards of an organization, one the user cannot reach is as good as none.
pub fn open_project(app: &App, query: &Query, user: &Identity) -> Result<Option<Project>> {
    let project = query.get("projectId").map(String::as_str);
    match account::access(app, project, user.id) {
        Ok(project) => Ok(Some(project)),
        Err(refused) if matches!(refused.status(), 400 | 403) => Ok(None),
        Err(failed) => Err(failed),
    }
}

/// The project a new dashboard is for, if the request names one.
fn target_project(app: &App, query: &Query, user: &Identity) -> Result<Option<Project>> {
    query
        .get("projectId")
        .map(|project| account::access(app, Some(project), user.id))
        .transpose()
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ProjectDashboards {
    can_populate_defaults: bool,
    dashboards: Vec<Summary>,
    framework: String,
}

fn list(State(app): State<Arc<App>>, project: Project) -> Result<Json<ProjectDashboards>> {
    let db = app.read()?;
    let framework: String = db.query_row(
        "SELECT framework FROM projects WHERE id=?",
        [&project.id],
        |row| row.get(0),
    )?;
    let dashboards = summaries(Board::of_project(&db, &project.id)?);
    Ok(Json(ProjectDashboards {
        can_populate_defaults: dashboards.is_empty()
            && templates::default_key(&framework).is_some(),
        dashboards,
        framework,
    }))
}

fn summaries(boards: Vec<Board>) -> Vec<Summary> {
    boards.into_iter().map(Board::summary).collect()
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct LibraryEntry {
    id: i64,
    name: String,
    description: String,
    template_key: Option<String>,
    widget_count: usize,
    applied_project_ids: Vec<String>,
    updated_at: String,
}

/// Every dashboard of every organization the user is in.
fn library(State(app): State<Arc<App>>, user: Identity) -> Result<Json<Value>> {
    let db = app.read()?;
    let organizations = db
        .prepare(
            "SELECT o.id,o.name,m.role FROM organizations o
            JOIN organization_users m ON m.organization_id=o.id WHERE m.user_id=? ORDER BY o.id",
        )?
        .query_map([user.id], |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)))?
        .collect::<rusqlite::Result<Vec<(i64, String, String)>>>()?;
    let organizations = organizations
        .into_iter()
        .map(|(id, name, role)| {
            let entry = |board: Board| {
                Ok(LibraryEntry {
                    applied_project_ids: board.projects(&db)?,
                    id: board.id,
                    name: board.name,
                    description: board.description,
                    template_key: board.template_key,
                    widget_count: board.definition.widgets.len(),
                    updated_at: board.updated_at,
                })
            };
            let boards = Board::of_organization(&db, id)?.into_iter().map(entry);
            let dashboards = boards.collect::<Result<Vec<_>>>()?;
            Ok(json!({"id": id, "name": name, "role": role, "dashboards": dashboards}))
        })
        .collect::<Result<Vec<_>>>()?;
    Ok(Json(json!({"organizations": organizations})))
}

/// Every dashboard of an organization as one file.
fn export_all(State(app): State<Arc<App>>, user: Identity, query: Query) -> Result<Json<Value>> {
    let organization = query
        .text("organizationId")
        .parse()
        .map_err(|_| err(400, "organizationId query param is required"))?;
    let db = app.read()?;
    check_member(&db, organization, user.id, no_organization)?;
    let dashboards: Vec<_> = Board::of_organization(&db, organization)?
        .into_iter()
        .map(Board::export)
        .collect();
    Ok(Json(json!({"schemaVersion": 1, "dashboards": dashboards})))
}

fn export(
    State(app): State<Arc<App>>,
    user: Identity,
    Path(id): Path<i64>,
) -> Result<Json<board::Export>> {
    let board = Board::visible(&*app.read()?, id, user.id)?;
    Ok(Json(board.export()))
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Detail {
    id: i64,
    organization_id: i64,
    name: String,
    description: String,
    template_key: Option<String>,
    created_at: String,
    updated_at: String,
    applied_project_ids: Vec<String>,
    widgets: Vec<ShownWidget>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ShownWidget {
    #[serde(flatten)]
    widget: Widget,
    is_starred: bool,
}

fn show(
    State(app): State<Arc<App>>,
    user: Identity,
    query: Query,
    Path(id): Path<i64>,
) -> Result<Json<Detail>> {
    let project = open_project(&app, &query, &user)?;
    let db = app.read()?;
    let board = Board::visible(&db, id, user.id)?;
    let starred = match project {
        Some(project) => starred_widgets(&db, &project, id)?,
        None => HashSet::new(),
    };
    Ok(Json(Detail {
        applied_project_ids: board.projects(&db)?,
        id,
        organization_id: board.organization,
        name: board.name,
        description: board.description,
        template_key: board.template_key,
        created_at: board.created_at,
        updated_at: board.updated_at,
        widgets: board
            .definition
            .widgets
            .into_iter()
            .map(|widget| ShownWidget {
                is_starred: starred.contains(&widget.id),
                widget,
            })
            .collect(),
    }))
}

fn starred_widgets(db: &Connection, project: &Project, dashboard: i64) -> Result<HashSet<String>> {
    let starred = db
        .prepare(
            "SELECT widget_id FROM starred_dashboard_widgets WHERE dashboard_id=? AND project_id=?",
        )?
        .query_map(params![dashboard, project.id], |row| row.get(0))?
        .collect::<rusqlite::Result<_>>()?;
    Ok(starred)
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Create {
    organization_id: Option<i64>,
    name: String,
    description: String,
    definition: Option<Value>,
    apply_to_project_ids: Option<Vec<Uuid>>,
}

fn create(
    State(app): State<Arc<App>>,
    user: Identity,
    query: Query,
    Body(input): Body<Create>,
) -> Result<(StatusCode, Json<Summary>)> {
    let project = target_project(&app, &query, &user)?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let destination = Destination::new(
        &tx,
        user.id,
        input.organization_id,
        input.apply_to_project_ids,
        project,
    )?;
    let draft = Draft {
        organization: destination.organization,
        name: check_name(&input.name)?,
        description: input.description,
        template_key: None,
        definition: match input.definition {
            Some(definition) => Definition::read(definition)?,
            None => Definition::new(vec![]),
        },
    };
    let board = draft.create(&tx, Some(user.id))?;
    board.apply(&tx, user.id, &destination.projects)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(board.summary())))
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Update {
    name: Option<String>,
    description: Option<String>,
    definition: Option<Value>,
}

fn update(
    State(app): State<Arc<App>>,
    user: Identity,
    Path(id): Path<i64>,
    Body(input): Body<Update>,
) -> Result<Json<Summary>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let mut board = Board::editable(&tx, id, user.id)?;
    if let Some(name) = input.name {
        board.rename(&tx, &name)?;
    }
    if let Some(description) = input.description {
        board.description = description;
    }
    if let Some(definition) = input.definition {
        board.definition = Definition::read(definition)?;
    }
    board.save(&tx)?;
    tx.commit()?;
    Ok(Json(board.summary()))
}

/// Deleting what is gone, or what the user cannot see, is not an error.
fn remove(State(app): State<Arc<App>>, user: Identity, Path(id): Path<i64>) -> Result<Json<Value>> {
    let db = app.db()?;
    match Board::editable(&db, id, user.id) {
        Ok(_) => {
            db.execute("DELETE FROM dashboards WHERE id=?", [id])?;
        }
        Err(missing) if missing.status() == 404 => {}
        Err(refused) => return Err(refused),
    }
    Ok(Json(json!({"deleted": true})))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Apply {
    project_ids: Vec<Uuid>,
}

/// Sets which projects show the dashboard.
fn apply(
    State(app): State<Arc<App>>,
    user: Identity,
    Path(id): Path<i64>,
    Body(input): Body<Apply>,
) -> Result<Json<Value>> {
    let projects: Vec<_> = input.project_ids.iter().map(Uuid::to_string).collect();
    let mut db = app.db()?;
    let tx = db.transaction()?;
    Board::editable(&tx, id, user.id)?.apply_only(&tx, user.id, &projects)?;
    tx.commit()?;
    Ok(Json(json!({"applied": true})))
}

/// Takes the dashboard off one project, which its members decide even when they may only read the
/// organization's dashboards.
fn withdraw(
    State(app): State<Arc<App>>,
    user: Identity,
    Path((id, project)): Path<(i64, Uuid)>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    Board::visible(&tx, id, user.id)?.withdraw(&tx, user.id, &project.to_string())?;
    tx.commit()?;
    Ok(Json(json!({"removed": true})))
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Copy {
    organization_id: Option<i64>,
    name: String,
    apply_to_project_ids: Vec<Uuid>,
}

fn copy(
    State(app): State<Arc<App>>,
    user: Identity,
    Path(id): Path<i64>,
    Body(input): Body<Copy>,
) -> Result<(StatusCode, Json<Summary>)> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let source = Board::visible(&tx, id, user.id)?;
    let organization = input.organization_id.unwrap_or(source.organization);
    check_writer(&tx, organization, user.id, no_organization)?;
    let name = match input.name.trim() {
        "" => source.name,
        name => cut_name(name),
    };
    let draft = Draft {
        organization,
        name: free_name(&tx, organization, &name, " (copy)")?.ok_or_else(name_taken)?,
        description: source.description,
        template_key: source.template_key,
        definition: source.definition,
    };
    let board = draft.create(&tx, Some(user.id))?;
    let projects: Vec<_> = input
        .apply_to_project_ids
        .iter()
        .map(Uuid::to_string)
        .collect();
    board.apply(&tx, user.id, &projects)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(board.summary())))
}
