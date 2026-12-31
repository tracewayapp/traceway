//! The service map of one trace.

use std::{
    sync::Arc,
    time::{Duration, Instant},
};

use axum::{
    Json,
    extract::{Path, State},
};

use super::{trace, unread};
use crate::{
    app::App,
    error::Result,
    middleware::extract::Query,
    models::{
        project::Project,
        service_map::{ServiceMap, Source},
    },
    monitoring,
    repositories::telemetry::service_map,
};

const PATIENCE: Duration = Duration::from_secs(20);

/// The services one trace passed through and what they called.
pub fn of_trace(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<String>,
    query: Query,
) -> Result<Json<ServiceMap>> {
    let id = id.to_ascii_lowercase();
    let lookup = trace::requested(&project, &id, &query)?;
    let [_, _, from, to] = lookup.args();
    let projects: Vec<_> = trace::projects(&app, &project)?
        .into_iter()
        .map(|project| project.id)
        .collect();
    let until = Instant::now() + PATIENCE;
    let db = app.view(Some(until))?;
    let _drawing = monitoring::span("drawing trace service map");
    service_map::read(&db, &projects, &Source::Trace { id: &id, from, to })
        .map(Json)
        .map_err(|error| {
            let message = "The service map of this trace took too long to read.";
            unread(error, until, message)
        })
}
