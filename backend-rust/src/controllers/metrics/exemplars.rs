//! Sessions behind the worst values of a metric.

use std::{collections::HashMap, sync::Arc};

use axum::{Json, extract::State};
use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};

use crate::{
    app::App,
    error::{Result, invalid},
    json::or_default,
    middleware::extract::Body,
    models::{metric::Exemplar, project::Project},
    repositories::telemetry::metric_exemplars,
    services::metric_query::{check_filters, validate},
};

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Search {
    name: String,
    from: DateTime<Utc>,
    to: DateTime<Utc>,
    #[serde(default, deserialize_with = "or_default")]
    tag_filters: HashMap<String, String>,
}

#[derive(Serialize)]
pub(super) struct Exemplars {
    exemplars: Vec<Exemplar>,
}

pub(super) fn list(
    State(app): State<Arc<App>>,
    project: Project,
    Body(search): Body<Search>,
) -> Result<Json<Exemplars>> {
    if search.name.is_empty() {
        return Err(invalid());
    }
    validate(search.from, search.to)?;
    check_filters(search.tag_filters.len())?;
    let exemplars = metric_exemplars::highest(
        &*app.view(None)?,
        project.id,
        &search.name,
        (search.from, search.to),
        search.tag_filters,
    )?;
    Ok(Json(Exemplars { exemplars }))
}
