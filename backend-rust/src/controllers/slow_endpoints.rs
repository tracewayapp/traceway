//! Endpoints that are expected to be slow, and by how much.

use std::sync::Arc;

use axum::{Json, Router, extract::State, routing::get};
#[cfg(feature = "duckdb")]
use duckdb::OptionalExt;
use percent_encoding::percent_decode_str;
#[cfg(not(feature = "duckdb"))]
use rusqlite::OptionalExtension;
use serde::Deserialize;
use serde_json::{Value, json};

use crate::models::project::Project;
use crate::{
    app::App,
    db::telemetry,
    error::{Result, err},
    middleware::{
        endpoint::{Role, allow},
        extract::{Body, Query},
    },
};

pub fn routes() -> Router<Arc<App>> {
    Router::new().route(
        "/api/endpoints/slow",
        get(allow(Role::Project, show).agents_read())
            .post(allow(Role::ProjectWriter, mark).agents_write()),
    )
}

fn show(State(app): State<Arc<App>>, project: Project, query: Query) -> Result<Json<Value>> {
    // The dashboard escapes the name it took from its own address, where it was escaped already.
    let endpoint = percent_decode_str(query.text("endpoint")).decode_utf8_lossy();
    if endpoint.is_empty() {
        return Err(err(400, "endpoint is required"));
    }
    let marked = app
        .view(None)?
        .query_row(
            "SELECT offset_ms,reason FROM slow_endpoints WHERE project_id=? AND endpoint=?",
            [project.id.as_str(), &endpoint],
            |row| Ok((row.get::<_, u32>(0)?, row.get::<_, String>(1)?)),
        )
        .optional()?;
    let (offset, reason) = marked.unwrap_or_default();
    Ok(Json(json!({"offsetMs": offset, "reason": reason})))
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Mark {
    endpoint: String,
    offset_ms: u32,
    reason: String,
}

fn mark(
    State(app): State<Arc<App>>,
    project: Project,
    Body(input): Body<Mark>,
) -> Result<Json<Value>> {
    if input.endpoint.is_empty() {
        return Err(err(400, "endpoint is required"));
    }
    app.store()?.execute(
        "INSERT OR REPLACE INTO slow_endpoints(project_id,endpoint,offset_ms,reason) VALUES(?,?,?,?)",
        telemetry::params![project.id, input.endpoint, input.offset_ms, input.reason],
    )?;
    Ok(Json(json!({"offsetMs": input.offset_ms})))
}
