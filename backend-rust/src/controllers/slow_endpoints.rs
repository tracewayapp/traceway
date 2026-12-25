//! Endpoints that are expected to be slow, and by how much.

use std::sync::Arc;

use axum::{Json, Router, extract::State, routing::get};
use percent_encoding::percent_decode_str;
use serde::Deserialize;
use serde_json::{Value, json};

use crate::{
    app::App,
    error::{Result, err},
    middleware::{
        endpoint::{Role, allow},
        extract::{Body, Query},
    },
    models::project::Project,
    repositories::telemetry::slow_endpoints,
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
    let marked = slow_endpoints::find(&*app.view(None)?, &project.id, &endpoint)?;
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
    slow_endpoints::save(
        &*app.store()?,
        &project.id,
        &input.endpoint,
        input.offset_ms,
        &input.reason,
    )?;
    Ok(Json(json!({"offsetMs": input.offset_ms})))
}
