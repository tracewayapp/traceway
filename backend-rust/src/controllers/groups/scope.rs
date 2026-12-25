//! The runs a list or a statistic is about, and the SQL to measure them on each store.

use chrono::{DateTime, Utc};

use crate::{
    db::telemetry::{self, params_from_iter},
    error::Result,
    time::stamp,
};

/// What a server runs and the dashboard lists by name.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Kind {
    Endpoint,
    Task,
}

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

/// `column` contains the bound text, whatever its case.
pub fn contains(column: &str) -> String {
    if cfg!(feature = "pgch") {
        format!("positionCaseInsensitive({column},?)>0")
    } else {
        format!("instr(lower({column}),lower(?))>0")
    }
}

/// How many rows pass `test`.
pub fn tally(test: &str) -> String {
    format!("CAST(sum(CASE WHEN {test} THEN 1 ELSE 0 END) AS BIGINT)")
}

/// Whether the store computes quantiles.
pub const QUANTILES: bool = cfg!(any(feature = "duckdb", feature = "pgch"));

/// SQLite has no quantile function: it selects 0 here and `runs` reads the durations.
pub fn quantile(column: &str, q: f64) -> String {
    if cfg!(feature = "pgch") {
        format!("quantile({q})({column})")
    } else if cfg!(feature = "duckdb") {
        format!("quantile_cont({column},{q})")
    } else {
        "0".into()
    }
}

/// The quantile of sorted values, interpolated as the stores that have the function do.
pub fn percentile(sorted: &[i64], q: f64) -> f64 {
    let Some(last) = sorted.len().checked_sub(1) else {
        return 0.;
    };
    let position = last as f64 * q;
    let low = sorted[position.floor() as usize] as f64;
    let high = sorted[position.ceil() as usize] as f64;
    low * (1. - position.fract()) + high * position.fract()
}

/// Reads (number, name, duration) rows, holding one group's durations at a time: `each` gets them
/// sorted.
pub fn runs(
    db: &telemetry::Connection,
    sql: &str,
    args: &[String],
    mut each: impl FnMut(i64, String, &[i64]),
) -> Result<()> {
    let mut statement = db.prepare(&format!("{sql} ORDER BY 1,2,3"))?;
    let mut rows = statement.query(params_from_iter(args.iter()))?;
    let mut group = None;
    let mut durations = vec![];
    while let Some(row) = rows.next()? {
        let key = (row.get(0)?, row.get::<_, String>(1)?);
        if group.as_ref() != Some(&key)
            && let Some((number, name)) = group.replace(key)
        {
            each(number, name, &durations);
            durations.clear();
        }
        durations.push(row.get(2)?);
    }
    if let Some((number, name)) = group {
        each(number, name, &durations);
    }
    Ok(())
}
