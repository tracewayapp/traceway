//! The runs a list or a statistic is about.

use chrono::{DateTime, Utc};

use crate::{
    db::telemetry::{self, contains, params_from_iter},
    models::run::Kind,
    time::stamp,
};

impl Kind {
    pub fn table(self) -> &'static str {
        match self {
            Self::Endpoint => "endpoints_v2",
            Self::Task => "tasks_v2",
        }
    }

    /// The column with its name, in a `Scope`.
    pub fn column(self) -> &'static str {
        match self {
            Self::Endpoint => "e.endpoint",
            Self::Task => "e.task_name",
        }
    }
}

/// The rows of one project and time range, as the end of a SELECT: `e` is their table.
#[derive(Clone)]
pub struct Scope {
    pub from: String,
    pub args: Vec<String>,
}

impl Scope {
    pub fn new(table: &str, project: &str, from: DateTime<Utc>, to: DateTime<Utc>) -> Self {
        Self {
            from: format!("FROM {table} e WHERE e.project_id=? AND e.recorded_at BETWEEN ? AND ?"),
            args: vec![project.into(), stamp(from), stamp(to)],
        }
    }

    pub fn and(&mut self, test: &str, args: impl IntoIterator<Item = String>) {
        self.from += " AND ";
        self.from += test;
        self.args.extend(args);
    }

    /// Applies the filters of a list; an empty one matches everything.
    pub fn filter(&mut self, column: &str, search: &str, root: &str, method: &str) {
        if !search.is_empty() {
            self.and(&contains(column), [search.into()]);
        }
        match root {
            "root" => self.and("e.is_root=1", []),
            "non_root" => self.and("e.is_root=0", []),
            _ => {}
        }
        if !method.is_empty() {
            let prefix = format!("{} ", method.to_uppercase());
            let test = format!("upper(substr({column},1,{}))=?", prefix.len());
            self.and(&test, [prefix]);
        }
    }

    pub fn count(&self, db: &telemetry::Connection, what: &str) -> telemetry::Result<usize> {
        db.prepare(&format!("SELECT {what} {}", self.from))?
            .query_row(params_from_iter(self.args.iter()), |row| row.get(0))
    }
}
