//! Ready-made dashboards, which an organization installs as its own.

use std::sync::Arc;

use axum::{
    Json,
    extract::{Path, State},
    http::StatusCode,
};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use uuid::Uuid;

use super::target_project;
use crate::{
    app::App,
    error::{Result, validation},
    middleware::{
        auth::Identity,
        extract::{Body, Query},
    },
    models::{dashboard::Summary, project::Project},
    repositories::transactional::{self as repositories, dashboard_templates, projects},
    services::dashboards::{
        self,
        access::{Destination, check_writer, no_organization},
        templates,
    },
};

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Listed {
    key: String,
    name: String,
    description: String,
    category: String,
    widget_count: usize,
}

pub fn list(State(app): State<Arc<App>>, query: Query) -> Result<Json<Value>> {
    let search = query.text("search").trim().to_lowercase();
    let category = query.text("category").trim();
    let templates = dashboard_templates::list(&*app.read()?)?;
    let templates = templates
        .into_iter()
        .filter(|template| {
            let texts = [
                &template.key,
                &template.name,
                &template.description,
                &template.category,
            ];
            (category.is_empty() || category.eq_ignore_ascii_case(&template.category))
                && texts
                    .iter()
                    .any(|text| text.to_lowercase().contains(&search))
        })
        .map(|template| {
            Ok(Listed {
                widget_count: templates::definition(&template)?.widgets.len(),
                key: template.key,
                name: template.name,
                description: template.description,
                category: template.category,
            })
        })
        .collect::<Result<Vec<_>>>()?;
    Ok(Json(json!({"templates": templates})))
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Install {
    organization_id: Option<i64>,
    project_ids: Option<Vec<Uuid>>,
}

pub fn install(
    State(app): State<Arc<App>>,
    user: Identity,
    query: Query,
    Path(key): Path<String>,
    Body(input): Body<Install>,
) -> Result<(StatusCode, Json<Summary>)> {
    let project = target_project(&app, &query, &user)?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let template = templates::find(&tx, &key)?;
    let destination = Destination::new(
        &tx,
        user.id,
        input.organization_id,
        input.project_ids,
        project,
    )?;
    let board = templates::install(&tx, template, destination.organization, Some(user.id), "")?;
    dashboards::apply(&tx, &board, user.id, &destination.projects)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(board.summary())))
}

pub fn populate_defaults(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
) -> Result<(StatusCode, Json<Value>)> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    repositories::dashboards::lock_names(&tx, project.org)?;
    if repositories::dashboards::any_applied(&tx, &project.id)? {
        return Err(validation("Project already has dashboards."));
    }
    check_writer(&tx, project.org, user.id, no_organization)?;
    let (name, framework) = projects::name_and_framework(&tx, &project.id)?;
    let dashboards =
        templates::populate(&tx, project.org, user.id, &project.id, &name, &framework)?;
    if dashboards.is_empty() {
        return Err(validation(
            "No default dashboards are available for this project's framework.",
        ));
    }
    tx.commit()?;
    let dashboards = json!({"dashboards": dashboards});
    Ok((StatusCode::CREATED, Json(dashboards)))
}
