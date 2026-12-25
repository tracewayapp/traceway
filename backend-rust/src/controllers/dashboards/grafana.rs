//! Importing dashboards that Grafana exported.

use std::sync::Arc;

use axum::{Json, extract::State, http::StatusCode};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use uuid::Uuid;

use super::open_project;
use crate::{
    app::App,
    error::Result,
    middleware::{
        auth::Identity,
        extract::{Body, Query},
    },
    models::dashboard::{Draft, Summary},
    services::{
        dashboards::{self, access::Destination, cut_name, free_name, name_taken},
        grafana,
    },
};

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Import {
    organization_id: Option<i64>,
    apply_to_project_ids: Option<Vec<Uuid>>,
    grafana: Value,
}

#[derive(Serialize)]
pub struct Imported {
    dashboard: Summary,
    /// What the dashboard lost on the way.
    warnings: Vec<String>,
}

pub fn import(
    State(app): State<Arc<App>>,
    user: Identity,
    query: Query,
    Body(input): Body<Import>,
) -> Result<(StatusCode, Json<Imported>)> {
    let project = open_project(&app, &query, &user)?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let destination = Destination::new(
        &tx,
        user.id,
        input.organization_id,
        input.apply_to_project_ids,
        project,
    )?;
    let exported = grafana::dashboard(&input.grafana)?;
    let (definition, warnings) = grafana::convert(exported)?;
    let name = match cut_name(grafana::text(exported, "title")).as_str() {
        "" => "Imported dashboard".to_owned(),
        title => title.to_owned(),
    };
    let organization = destination.organization;
    let draft = Draft {
        organization,
        name: free_name(&tx, organization, &name, " (imported)")?.ok_or_else(name_taken)?,
        description: grafana::text(exported, "description").trim().to_owned(),
        template_key: None,
        definition,
    };
    let board = dashboards::create(&tx, draft, Some(user.id))?;
    dashboards::apply(&tx, &board, user.id, &destination.projects)?;
    tx.commit()?;
    let imported = Imported {
        dashboard: board.summary(),
        warnings,
    };
    Ok((StatusCode::CREATED, Json(imported)))
}

