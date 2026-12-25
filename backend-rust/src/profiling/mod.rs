//! Profiles: where a program spends its time and memory, as samples of its stacks.

pub mod batch;
pub mod graph;
mod ingest;
pub mod legacy;
pub mod otlp;
pub mod parse;
pub mod pprof;

use std::collections::BTreeSet;

use serde_json::Value;

pub use ingest::ingest;

use crate::{app::App, config, error::Result, repositories::transactional::projects};

/// Whether the original upload of a pprof profile is kept beside its rows.
pub fn archives() -> bool {
    config::flag("PROFILE_ARCHIVE_RAW").unwrap_or_default()
}

/// The name of a project, and the labels its profiles keep.
pub fn project(app: &App, id: &str) -> Result<(String, BTreeSet<String>)> {
    let (name, extra): (String, Value) = app
        .known
        .profiles
        .or_last(id, || Ok(projects::profile_labels(&*app.lookup()?, id)?))?;
    let extra = extra.as_array().into_iter().flatten();
    let labels = extra
        .filter_map(|label| Some(label.as_str()?.trim().to_owned()))
        .chain(["endpoint".to_owned()])
        .collect();
    Ok((name, labels))
}
