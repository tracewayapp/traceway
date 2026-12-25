//! The monitors of a project with what their runs found.

use crate::{
    app::App,
    error::Result,
    models::{
        check_result::{Range, Summary},
        synthetic_check::Check,
    },
    repositories::{telemetry::check_results, transactional::synthetic_checks},
};

pub fn summaries(app: &App, project: &str, range: Range) -> Result<Vec<Summary>> {
    let (from, to) = range.bounds();
    let mut aggregates = check_results::aggregates(&*app.view(None)?, project, (&from, &to))?;
    let checks = synthetic_checks::list(&*app.read()?, project)?;
    let summary = |check: Check| Summary {
        aggregates: aggregates.remove(&check.id),
        check,
    };
    Ok(checks.into_iter().map(summary).collect())
}

/// When the results cannot be read.
pub fn without_results(app: &App, project: &str) -> Result<Vec<Summary>> {
    let checks = synthetic_checks::list(&*app.read()?, project)?;
    let summary = |check| Summary {
        check,
        aggregates: None,
    };
    Ok(checks.into_iter().map(summary).collect())
}
