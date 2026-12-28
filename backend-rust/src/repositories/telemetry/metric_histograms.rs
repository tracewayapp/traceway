//! Distributions of metrics by the minute, the hour or the day.

use std::collections::BTreeMap;

use chrono::{DateTime, Utc};
use serde::de::DeserializeOwned;

use super::store::metric_histograms::{ANY_GRAIN, fields, row, series_key, source};
pub use super::store::metric_histograms::{dimensions, discovery};
use crate::{
    db::telemetry,
    error::{Result, internal, invalid},
    models::histogram::{Dims, Histogram, Points},
    time::{stamp, timestamp},
};

/// The stored series of the metrics that have at least `least` of them since `from`, by project and name.
pub fn busy(
    db: &telemetry::Connection,
    from: DateTime<Utc>,
    least: usize,
    limit: usize,
) -> Result<Vec<(String, String, Vec<Dims>)>> {
    let (table, from) = discovery(from);
    let (series, grain) = (series_key(), ANY_GRAIN);
    let sql = format!(
        "SELECT CAST(project_id AS TEXT),name FROM {table} WHERE {grain}recorded_at>=?
        GROUP BY project_id,name HAVING COUNT(DISTINCT {series})>={least} LIMIT 200"
    );
    let from = stamp(from);
    let metrics = telemetry::collect(db, &sql, [&from], |row| {
        Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
    })?;
    let sql = format!(
        "SELECT DISTINCT {series} FROM {table} WHERE project_id=? AND name=? AND recorded_at>=?
        LIMIT {limit}"
    );
    let metrics = metrics.into_iter().map(|(project, name)| {
        let dims = telemetry::collect(db, &sql, [&project, &name, &from], |row| {
            read_json(row.get(0)?)
        })?;
        Ok((project, name, dims))
    });
    metrics.collect()
}

fn read_json<T: DeserializeOwned>(stored: String) -> Result<T> {
    serde_json::from_str(&stored).map_err(internal)
}

struct Row {
    at: i64,
    /// The seconds the row covers: the embedded stores fold old minutes into hours.
    grain: i64,
    dims: Dims,
    h: Histogram,
}

fn rows(
    db: &telemetry::Connection,
    id: &str,
    name: &str,
    (from, to): (DateTime<Utc>, DateTime<Utc>),
    mut each: impl FnMut(Row) -> Result<()>,
) -> Result<()> {
    let (table, grain, buckets) = source(from, to);
    let sql = format!(
        "SELECT {},{grain},{},cnt,total,min_val,max_val,zero_cnt,
            CASE WHEN weight_squares>0 THEN weight_squares ELSE cnt*1000 END,{buckets}
        FROM {table} WHERE project_id=? AND name=? AND recorded_at BETWEEN ? AND ?",
        telemetry::epoch("recorded_at"),
        dimensions()
    );
    let args = [id.to_owned(), name.to_owned(), stamp(from), stamp(to)];
    telemetry::collect(db, &sql, args, |row| {
        let h = Histogram {
            count: row.get(3)?,
            total: row.get(4)?,
            min: row.get(5)?,
            max: row.get(6)?,
            zero: row.get(7)?,
            squares: row.get(8)?,
            buckets: read_json(row.get(9)?)?,
        };
        if h.count <= 0. {
            return Ok(());
        }
        each(Row {
            at: row.get(0)?,
            grain: row.get(1)?,
            dims: read_json(row.get(2)?)?,
            h,
        })
    })?;
    Ok(())
}

/// Hands the metric and the dimensions of each stored series to `each`, at most `limit` of them. The
/// range ends at a time in milliseconds.
pub fn series(
    db: &telemetry::Connection,
    project: &str,
    metrics: &[&str],
    (from, to): (DateTime<Utc>, i64),
    limit: usize,
    mut each: impl FnMut(&str, &Dims),
) -> Result<()> {
    let (table, from) = discovery(from);
    let mut args = vec![project.to_owned()];
    args.extend(metrics.iter().map(|metric| (*metric).to_owned()));
    args.extend([stamp(from), timestamp(to)?]);
    let mut statement = db.prepare(&format!(
        "SELECT DISTINCT name,{} FROM {table} WHERE project_id=? AND name IN ({}) AND recorded_at BETWEEN ? AND ? LIMIT {}",
        dimensions(),
        vec!["?"; metrics.len()].join(","),
        limit
    ))?;
    let mut rows = statement.query(telemetry::params_from_iter(args))?;
    while let Some(row) = rows.next()? {
        let tags: Dims = serde_json::from_value(row.get(1)?).map_err(internal)?;
        let metric: String = row.get(0)?;
        each(&metric, &tags);
    }
    Ok(())
}

/// Merges rows by group and step. `group` names a row's group, or leaves the row out. Past `max`
/// groups the busiest are kept, and the answer says so.
pub fn groups<K: Ord>(
    db: &telemetry::Connection,
    id: &str,
    name: &str,
    range: (DateTime<Utc>, DateTime<Utc>),
    step: i64,
    max: usize,
    mut group: impl FnMut(&Dims) -> Result<Option<K>>,
) -> Result<(BTreeMap<K, Points>, bool)> {
    let mut groups = BTreeMap::<K, (f64, Points)>::new();
    let mut truncated = false;
    rows(db, id, name, range, |row| {
        let Some(key) = group(&row.dims)? else {
            return Ok(());
        };
        if groups.len() >= max.saturating_mul(2).max(max.saturating_add(2000))
            && !groups.contains_key(&key)
        {
            truncated = true;
            return Ok(());
        }
        let (count, points) = groups.entry(key).or_default();
        *count += row.h.count;
        let point = points.entry(row.at.div_euclid(step) * step).or_default();
        point.0.merge(row.h);
        point.1 = point.1.max(row.grain);
        Ok(())
    })?;
    let mut busiest: Vec<_> = groups.into_iter().collect();
    if busiest.len() > max {
        truncated = true;
        busiest.sort_by(|a, b| b.1.0.total_cmp(&a.1.0));
        busiest.truncate(max);
    }
    let groups = busiest.into_iter().map(|(key, (_, points))| (key, points));
    Ok((groups.collect(), truncated))
}

pub struct Writer<'a>(telemetry::Inserter<'a>);

impl<'a> Writer<'a> {
    pub fn new(target: impl Into<telemetry::Target<'a>>) -> Self {
        Self(telemetry::Inserter::new(
            target,
            "metric_histograms",
            fields(),
        ))
    }

    pub fn add(
        &mut self,
        project: &str,
        name: &str,
        tags: &Dims,
        time: u64,
        h: Histogram,
    ) -> Result<()> {
        let seconds = if time == 0 {
            Utc::now().timestamp()
        } else {
            (time / 1_000_000_000) as i64
        };
        let at = DateTime::from_timestamp(seconds.div_euclid(60) * 60, 0).ok_or_else(invalid)?;
        let mut values = vec![project.to_owned(), name.to_owned()];
        values.extend(row(at, tags, &h));
        let numbers = [h.count, h.total, h.min, h.max, h.zero, h.squares];
        let row = values.iter().map(|v| v as &dyn telemetry::ToSql);
        let row = row.chain(numbers.iter().map(|n| n as &dyn telemetry::ToSql));
        Ok(self.0.add(&row.collect::<Vec<_>>())?)
    }

    pub fn finish(self) -> Result<()> {
        Ok(self.0.finish()?)
    }
}
