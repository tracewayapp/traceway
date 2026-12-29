//! Points of metrics, as they were sent.

use std::collections::{BTreeMap, HashMap};

use chrono::{DateTime, TimeDelta, Utc};
use serde_json::json;

use super::store::metric_points::{LAST, Table, by_bucket, label};
use crate::{
    db::telemetry::{self, Common, Field, Map},
    error::{Result, invalid},
    models::metric::{Aggregation, Point},
    time::stamp,
};

/// Minutes before a range in which the points are that its first increase counts from.
const LOOKBACK: i64 = 10;

/// The label of the only series of a metric that is not grouped.
const ALL: &str = "__all__";

/// Which points of a metric to read, and how they are grouped.
pub struct Selection<'a> {
    pub project: &'a str,
    pub name: &'a str,
    pub aggregation: Aggregation,
    pub from: DateTime<Utc>,
    pub to: DateTime<Utc>,
    /// In minutes.
    pub interval: i64,
    /// One value for each series instead of one for each interval.
    pub whole_range: bool,
    /// The tag that tells the series apart, or nothing for a single one.
    pub group_by: &'a str,
    pub tag_filters: &'a HashMap<String, String>,
}

/// At most `max` series of a metric, and whether there are more. `check_time` can end a read that
/// takes too long.
pub fn series(
    db: &telemetry::Connection,
    selection: &Selection,
    max: usize,
    check_time: impl Fn() -> Result<()>,
) -> Result<(BTreeMap<String, Vec<Point>>, bool)> {
    let aggregation = selection.aggregation;
    let seconds = (selection.to - selection.from).num_seconds();
    let is_rate = aggregation == Aggregation::Rate;
    let table = Table::to_read(aggregation, seconds);
    let step = 60
        * if is_rate {
            selection.interval.max(table.step())
        } else {
            selection.interval
        };
    let bucket = if selection.whole_range {
        // A whole number would be the number of a column to group by.
        "0.0".to_owned()
    } else {
        telemetry::bucket(step)
    };
    let mut args = Vec::new();
    let grouped = !selection.group_by.is_empty();
    let (label, keys) = if grouped {
        args.push(path(selection.group_by));
        (format!("{} AS label,", label()), "label,bucket")
    } else {
        (String::new(), "bucket")
    };
    args.extend([selection.project.to_owned(), selection.name.to_owned()]);
    let mut from = format!(
        "{} WHERE project_id=? AND name=? AND recorded_at BETWEEN ? AND ?",
        table.name()
    );
    if is_rate {
        from = table.increases(&from);
        let before = TimeDelta::minutes(LOOKBACK + table.step());
        args.push(stamp(selection.from - before));
        args.extend([stamp(selection.to), stamp(selection.from)]);
    } else {
        args.extend([stamp(selection.from), stamp(selection.to)]);
    }
    let mut filters = String::new();
    for (key, value) in selection.tag_filters {
        filters += &format!(" AND {}=?", telemetry::json_value("tags"));
        args.extend([path(key), value.clone()]);
    }
    let value = aggregate(table, aggregation);
    let adds_up =
        !grouped && !selection.whole_range && !is_rate && aggregation != Aggregation::Last;
    let by_bucket = adds_up
        .then(|| by_bucket(value, &filters, step))
        .flatten()
        .filter(|_| selection.from >= DateTime::UNIX_EPOCH);
    let sql = by_bucket.unwrap_or_else(|| {
        format!(
            "SELECT {bucket} AS bucket,{label}{value} FROM {from}{filters}
            GROUP BY {keys} ORDER BY {keys} LIMIT 402000"
        )
    });

    let per_second = match aggregation {
        Aggregation::Rate if selection.whole_range => seconds.max(1) as f64,
        Aggregation::Rate => step as f64,
        _ => 1.,
    };
    let mut series = BTreeMap::<String, Vec<Point>>::new();
    let mut truncated = false;
    telemetry::collect(db, &sql, args, |row| {
        check_time()?;
        // ClickHouse answers `null` for a value that is no number or infinite, which Go stores.
        let Some(value) = row
            .get::<_, Option<f64>>(1 + usize::from(grouped))?
            .filter(|value| value.is_finite())
        else {
            return Ok(());
        };
        let mut label = if grouped { row.get(1)? } else { ALL.to_owned() };
        if label.is_empty() {
            label = "(empty)".into();
        }
        if series.len() >= max && !series.contains_key(&label) {
            truncated = true;
            return Ok(());
        }
        let timestamp = if selection.whole_range {
            selection.from
        } else {
            DateTime::from_timestamp(row.get(0)?, 0).ok_or_else(invalid)?
        };
        let value = value / per_second;
        series
            .entry(label)
            .or_default()
            .push(Point { timestamp, value });
        Ok(())
    })?;
    Ok((series, truncated))
}

fn aggregate(table: Table, aggregation: Aggregation) -> &'static str {
    if let Some(merged) = table.merged(aggregation) {
        return merged;
    }
    match aggregation {
        Aggregation::Avg => "avg(value)",
        Aggregation::Sum => "sum(value)",
        Aggregation::Max => "max(value)",
        Aggregation::Min => "min(value)",
        Aggregation::Count => "count(*)",
        Aggregation::Last => LAST,
        // A counter that starts over counts as no increase, and its interval is kept.
        Aggregation::Rate => "sum(CASE WHEN delta>0 THEN delta ELSE 0 END)",
        Aggregation::Percentile | Aggregation::GoodRatio => "NULL",
    }
}

fn path(key: &str) -> String {
    format!("$.{}", json!(key))
}

const COLUMNS: &str = "project_id,name,value,tags,recorded_at";

/// Stores a point among the rows of other tables.
pub fn insert(
    rows: &telemetry::Inserts,
    project: &str,
    name: &str,
    value: f64,
    tags: &BTreeMap<String, String>,
    at: String,
) -> Result<()> {
    let row = [
        Field::Text(project),
        Field::Text(name),
        Field::Real(value),
        Field::Map(&tags.into()),
        Field::Text(&at),
    ];
    Ok(rows.add_fields("metric_points", COLUMNS, &row)?)
}

pub struct Writer<'a>(telemetry::Inserter<'a>);

impl<'a> Writer<'a> {
    pub fn new(target: impl Into<telemetry::Target<'a>>) -> Self {
        Self(telemetry::Inserter::new(target, "metric_points", COLUMNS))
    }

    /// `at` is in nanoseconds since 1970.
    pub fn add(
        &mut self,
        project: &str,
        name: &str,
        value: f64,
        tags: &Map,
        at: i64,
    ) -> Result<()> {
        let project = Common::new(vec![Field::Text(project)]);
        self.add_among(&project, name, value, tags, at)
    }

    /// The same for one of many points, which have their project in common.
    pub fn add_among(
        &mut self,
        project: &Common,
        name: &str,
        value: f64,
        tags: &Map,
        at: i64,
    ) -> Result<()> {
        let own = [
            Field::Text(name),
            Field::Real(value),
            Field::Map(tags),
            Field::Time(at),
        ];
        Ok(self.0.add_among(project, &own)?)
    }

    pub fn finish(self) -> Result<()> {
        Ok(self.0.finish()?)
    }
}
