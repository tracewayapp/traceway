//! The spans of several projects.

use chrono::{DateTime, Utc};

use crate::time::stamp;

/// A test of `spans_v2` and what it binds.
pub struct Scope {
    pub sql: String,
    pub args: Vec<String>,
}

impl Scope {
    pub fn range(projects: &[String], from: DateTime<Utc>, to: DateTime<Utc>) -> Self {
        Self::between(projects, &stamp(from), &stamp(to))
    }

    fn between(projects: &[String], from: &str, to: &str) -> Self {
        let mut args = projects.to_vec();
        args.extend([from.to_owned(), to.to_owned()]);
        Self {
            sql: format!(
                "project_id IN ({}) AND recorded_at BETWEEN ? AND ?",
                marks(projects.len())
            ),
            args,
        }
    }

    pub fn traces<'a>(
        projects: &[String],
        from: &str,
        to: &str,
        traces: impl IntoIterator<Item = &'a str>,
    ) -> Self {
        let mut scope = Self::between(projects, from, to);
        let before = scope.args.len();
        scope.args.extend(traces.into_iter().map(str::to_owned));
        scope.sql += &format!(" AND trace_id IN ({})", marks(scope.args.len() - before));
        scope
    }
}

fn marks(count: usize) -> String {
    vec!["?"; count].join(",")
}
