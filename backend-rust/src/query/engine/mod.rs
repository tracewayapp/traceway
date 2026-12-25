//! Evaluates PromQL over the metrics of a project, or over the series LogQL made of logs.

mod aggregate;
mod binary;
mod eval;
mod functions;
mod growth;
mod histogram;
mod notes;
mod ranges;
mod rewrite;
mod rollup;
mod statistics;
pub mod store;
mod times;

use std::time::Instant;

use promql_parser::parser::Expr;

pub use histogram::{Histograms, sample as histogram_sample};
pub use notes::Notes;

use eval::{Eval, Samples};
use store::{Names, Reading, Store};

use super::{Registry, Series, Window};
use crate::{
    db::telemetry::Connection,
    error::{Result, err},
    query::TagFilters,
};

/// What a query reads.
pub enum Source<'a> {
    Metrics {
        db: &'a Connection,
        project: &'a str,
        registry: &'a Registry,
        /// The tags every selector is restricted to, such as those of a dashboard.
        tags: &'a TagFilters,
    },
    /// Series that are named by the selectors of the query.
    Logs(&'a Series),
}

#[derive(Default)]
pub struct Outcome {
    pub series: Series,
    pub histograms: Histograms,
    pub notes: Notes,
}

pub fn evaluate(expr: &Expr, source: Source<'_>, window: &Window) -> Result<Outcome> {
    let (db, project, registry, tags) = match source {
        Source::Logs(series) => return Eval::new(Samples::Given(series), window).run(expr),
        Source::Metrics {
            db,
            project,
            registry,
            tags,
        } => (db, project, registry, tags),
    };
    if tags.contains_key("__name__") {
        return Err(err(400, "a tag filter cannot be named __name__"));
    }
    let mut expr = expr.clone();
    rewrite::restrict(&mut expr, tags);
    rewrite::flip_negated_extremes(&mut expr);
    let mut window = window.clone();
    let (step, note) = rollup::resolution(&expr, &mut window)?;
    let deadline = Instant::now() + window.timeout;
    let samples = match times::read(&expr, &window)? {
        Some((from, to)) => Samples::Stored(Box::new(Store::new(
            db,
            project,
            registry,
            Reading {
                from,
                to,
                step,
                names: Names::of(&expr),
                series_only: false,
            },
        )?)),
        None => Samples::None,
    };
    window.timeout = deadline.saturating_duration_since(Instant::now());
    let mut outcome = Eval::new(samples, &window).run(&expr)?;
    outcome.notes.add_warnings(note);
    Ok(outcome)
}
