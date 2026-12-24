//! LogQL over the logs of a project: Grafana Loki's HTTP API, dashboard widgets and objectives.

mod api;
mod ast;
mod extract;
mod hints;
mod lex;
mod limits;
mod line;
mod metadata;
mod metric;
mod parse;
mod pattern;
mod pipeline;
mod plan;
mod read;
mod streams;
mod template;
mod windows;

use std::sync::LazyLock;

use regex::Regex;

pub use api::routes;
pub use ast::MetricQuery;
pub use limits::{MAX_RANGE, Stats, TIMED_OUT};
pub use metric::evaluate;

use super::{size, variables::expand};
use crate::error::{Result, validation};

/// Reads the query of a widget or an objective, with its variables standing for an interval and a
/// range in milliseconds.
pub fn parse_dashboard(query: &str, interval: i64, range: i64) -> Result<MetricQuery> {
    // Loki has a variable for the interval of its own.
    static AUTO: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"\$(__auto\b|\{__auto\})").unwrap());
    size::check(query)?;
    let query = AUTO.replace_all(query, "$$__interval");
    parse::parse_dashboard(&expand(&query, interval, range))
}

/// Checks the query of a widget before it is saved.
pub fn validate_widget(query: &str) -> Result<()> {
    if query.trim().is_empty() {
        return Err(validation("a LogQL source needs a query"));
    }
    match parse_dashboard(query, 60_000, 3_600_000) {
        Ok(_) => Ok(()),
        Err(e) => Err(validation(&format!("LogQL: {}", e.message()))),
    }
}
