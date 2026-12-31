//! The stacks of a profile, added up: as a flame graph, by function, or as a file for pprof.

use std::sync::Arc;

use axum::{Json, extract::State, response::IntoResponse};
use serde::Deserialize;

use crate::{
    app::App,
    error::{Result, err, internal},
    middleware::extract::Body,
    models::{
        profile::{Samples, Stacks},
        project::Project,
    },
    profiling::{
        graph::{self, Flame, Function},
        pprof,
    },
    repositories::telemetry::profiles,
};

fn stacks(app: &App, project: &str, samples: &Samples) -> Result<Stacks> {
    samples.check(app, project)?;
    profiles::stacks(&*app.view(None)?, project, samples)
}

pub fn flame(
    State(app): State<Arc<App>>,
    project: Project,
    Body(samples): Body<Samples>,
) -> Result<Json<Flame>> {
    let stacks = stacks(&app, &project.id, &samples)?;
    Ok(Json(graph::flame(&stacks)))
}

#[derive(Deserialize)]
pub struct Top {
    #[serde(flatten)]
    samples: Samples,
    #[serde(default)]
    limit: i64,
}

pub fn top(
    State(app): State<Arc<App>>,
    project: Project,
    Body(Top { samples, limit }): Body<Top>,
) -> Result<Json<Vec<Function>>> {
    let limit = if limit < 1 { 25 } else { limit.min(200) };
    let stacks = stacks(&app, &project.id, &samples)?;
    let mut functions = graph::functions(&stacks);
    functions.truncate(limit as usize);
    Ok(Json(functions))
}

#[derive(Deserialize)]
pub struct Download {
    #[serde(flatten)]
    samples: Samples,
    #[serde(default)]
    unit: String,
}

pub fn download(
    State(app): State<Arc<App>>,
    project: Project,
    Body(Download { samples, unit }): Body<Download>,
) -> Result<impl IntoResponse> {
    let stacks = stacks(&app, &project.id, &samples)?;
    if stacks.is_empty() {
        return Err(err(404, "no profile data for the selected range"));
    }
    let file = pprof::write(&samples.of.kind, &unit, &stacks).map_err(internal)?;
    let name = format!("{}-{}", samples.of.service_name, samples.of.kind);
    let name = name.replace(|c: char| !c.is_ascii_alphanumeric() && c != '-', "_");
    let disposition = format!("attachment; filename=\"{name}.pprof\"");
    let headers = [
        ("content-disposition", disposition),
        ("content-type", "application/octet-stream".to_owned()),
    ];
    Ok((headers, file))
}
