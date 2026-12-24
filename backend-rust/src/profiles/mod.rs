//! Profiles: where a program spends its time and memory, as samples of its stacks.

mod batch;
mod graph;
mod gunzip;
mod ingest;
mod legacy;
mod otlp;
mod parse;
mod pprof;
mod read;
mod series;

use std::{
    collections::{BTreeMap, BTreeSet},
    env,
    sync::Arc,
};

use axum::{Router, routing::post};
use serde_json::Value;

pub use gunzip::{read_all as gunzip, zlib};
pub use ingest::ingest;

use crate::{
    app::App,
    error::Result,
    http::endpoint::{Role::Project, allow},
    moveover,
};

type Labels = BTreeMap<String, String>;

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route(
            "/api/profiles/grouped",
            post(allow(Project, read::grouped).agents_read()),
        )
        .route(
            "/api/profiles/types",
            post(allow(Project, read::types).agents_read()),
        )
        .route(
            "/api/profiles/dimensions",
            post(allow(Project, read::dimensions).agents_read()),
        )
        .route(
            "/api/profiles/labels",
            post(allow(Project, read::labels).agents_read()),
        )
        .route(
            "/api/profiles/flamegraph",
            post(allow(Project, graph::flame).agents_read()),
        )
        .route(
            "/api/profiles/top",
            post(allow(Project, graph::top).agents_read()),
        )
        .route("/api/profiles/pprof", post(allow(Project, graph::download)))
        .route(
            "/api/profiles/series",
            post(allow(Project, series::read).agents_read()),
        )
        .route(
            "/api/profiles/series/breakdown",
            post(allow(Project, series::breakdown).agents_read()),
        )
}

/// Whether the original upload of a pprof profile is kept beside its rows.
pub fn archives() -> bool {
    env::var("PROFILE_ARCHIVE_RAW")
        .is_ok_and(|v| moveover::parse_bool(v.trim()).unwrap_or_default())
}

/// The name of a project, and the labels its profiles keep.
fn project(app: &App, id: &str) -> Result<(String, BTreeSet<String>)> {
    let (name, extra): (String, Value) = app.known.profiles.or_last(id, || {
        Ok(app.lookup()?.query_row(
            "SELECT name,profile_label_allowlist FROM projects WHERE id=?",
            [id],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )?)
    })?;
    let extra = extra.as_array().into_iter().flatten();
    let labels = extra
        .filter_map(|label| Some(label.as_str()?.trim().to_owned()))
        .chain(["endpoint".to_owned()])
        .collect();
    Ok((name, labels))
}
