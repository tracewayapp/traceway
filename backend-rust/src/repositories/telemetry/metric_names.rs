//! Which metrics a project has, and the tags they come with.

use std::collections::{BTreeMap, BTreeSet};

use chrono::{DateTime, Utc};
use serde_json::{Value, json};

use super::{
    metric_histograms::{self, DIMENSIONS},
    store::metric_names::{point_names, tag_keys},
};
use crate::{
    db::telemetry::{self, Connection, params},
    error::Result,
    time::{stamp, timestamp},
};

type Range = (DateTime<Utc>, DateTime<Utc>);

/// The tags of the metrics a store has, by the name of the metric.
pub type Tags = BTreeMap<String, BTreeSet<String>>;

fn stored(
    db: &Connection,
    project: &str,
    table: &str,
    tags: &str,
    (from, to): Range,
) -> Result<Tags> {
    let within = "WHERE project_id=? AND recorded_at BETWEEN ? AND ?";
    let sql = tag_keys(table, tags, within);
    let args = [project.to_owned(), stamp(from), stamp(to)];
    let mut found = Tags::new();
    telemetry::collect(db, &sql, args, |row| {
        let keys = match row.get(1)? {
            Value::Object(tags) => tags.into_iter().map(|(key, _)| key).collect(),
            keys => serde_json::from_value(keys).unwrap_or_else(|_| Vec::new()),
        };
        found.entry(row.get(0)?).or_default().extend(keys);
        Ok(())
    })?;
    Ok(found)
}

/// The metrics that are stored as points.
pub fn points(db: &Connection, project: &str, range: Range) -> Result<Tags> {
    stored(db, project, "metric_points", "tags", range)
}

/// The metrics that are stored as distributions.
pub fn distributions(db: &Connection, project: &str, (from, to): Range) -> Result<Tags> {
    let (table, from) = metric_histograms::discovery(from);
    stored(db, project, table, &DIMENSIONS, (from, to))
}

/// The values of a tag, in one metric or in all.
pub fn values(
    db: &Connection,
    project: &str,
    metric: Option<&str>,
    tag: &str,
    (from, to): Range,
) -> Result<BTreeSet<String>> {
    let (table, start) = metric_histograms::discovery(from);
    let mut values = BTreeSet::new();
    for (table, tags, from) in [
        ("metric_points", "tags", from),
        (table, &DIMENSIONS[..], start),
    ] {
        let mut args = vec![
            format!("$.{}", json!(tag)),
            project.to_owned(),
            stamp(from),
            stamp(to),
        ];
        args.extend(metric.map(str::to_owned));
        let of_metric = metric.map_or("", |_| " AND name=?");
        let sql = format!(
            "SELECT DISTINCT {} FROM (SELECT {tags} AS found FROM {table}
                WHERE project_id=? AND recorded_at BETWEEN ? AND ?{of_metric}) AS metrics",
            telemetry::json_string("found")
        );
        let stored =
            telemetry::collect(db, &sql, args, |row| Ok(row.get::<_, Option<String>>(0)?))?;
        values.extend(stored.into_iter().flatten().filter(|v| !v.is_empty()));
    }
    Ok(values)
}

/// The names of the metrics with points between two times in milliseconds.
pub fn with_points(db: &Connection, project: &str, (from, to): (i64, i64)) -> Result<Vec<String>> {
    let (table, from) = point_names(from);
    names(db, table, project, (from, to))
}

/// The names of the metrics with distributions from a time up to another in milliseconds.
pub fn with_distributions(
    db: &Connection,
    project: &str,
    from: DateTime<Utc>,
    to: i64,
) -> Result<Vec<String>> {
    let (table, from) = metric_histograms::discovery(from);
    names(db, table, project, (from.timestamp_millis(), to))
}

fn names(
    db: &Connection,
    table: &str,
    project: &str,
    (from, to): (i64, i64),
) -> Result<Vec<String>> {
    let mut statement = db.prepare(&format!(
        "SELECT DISTINCT name FROM {table} WHERE project_id=? AND recorded_at BETWEEN ? AND ?"
    ))?;
    let mut rows = statement.query(params![project, timestamp(from)?, timestamp(to)?])?;
    let mut names = vec![];
    while let Some(row) = rows.next()? {
        names.push(row.get(0)?);
    }
    Ok(names)
}
