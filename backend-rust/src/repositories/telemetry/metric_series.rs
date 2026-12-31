//! The samples and the stored series of metric points, as PromQL reads them.

use indexmap::IndexMap;

pub use super::store::metric_series::retained;
use super::store::metric_series::{SERIES, discovery, samples_sql, tag_filter};
use crate::{
    db::telemetry::{Connection, Row, params, params_from_iter},
    error::Result,
    models::metric::Pick,
    time::{date, display_date, timestamp},
};

/// Samples with their times in milliseconds.
pub type Points = Vec<(i64, f64)>;

/// Which rows of some metrics to read, from and to a time in milliseconds.
pub struct Selection<'a> {
    pub project: &'a str,
    pub metrics: &'a [&'a str],
    /// Tags a series must have. An underscore in a name may stand for any character, so what is
    /// read has to be checked again.
    pub tags: &'a [(&'a str, &'a str)],
    pub from: i64,
    pub to: i64,
}

impl Selection<'_> {
    /// The condition on the rows of the metrics from `from` on, and its parameters.
    fn filter(&self, from: i64) -> Result<(String, Vec<String>)> {
        let mut args = vec![self.project.to_owned()];
        args.extend(self.metrics.iter().map(|metric| (*metric).to_owned()));
        args.extend([timestamp(from)?, timestamp(self.to)?]);
        let mut sql = format!(
            "WHERE project_id=? AND name IN ({}) AND recorded_at BETWEEN ? AND ?",
            vec!["?"; self.metrics.len()].join(",")
        );
        for (name, value) in self.tags {
            sql += &tag_filter(name, value, &mut args);
        }
        Ok((sql, args))
    }
}

/// Hands the metric and the tags of each stored series to `each`, at most `limit` of them, and
/// answers how many there were.
pub fn series(
    db: &Connection,
    selection: &Selection,
    limit: usize,
    mut each: impl FnMut(String, String) -> Result<()>,
) -> Result<usize> {
    let (table, from) = discovery(selection.from);
    let (filter, args) = selection.filter(from)?;
    let mut statement = db.prepare(&format!(
        "SELECT name,{SERIES} AS series FROM {table} {filter} GROUP BY name,series LIMIT {limit}"
    ))?;
    let mut rows = statement.query(params_from_iter(args))?;
    let mut read = 0;
    while let Some(row) = rows.next()? {
        read += 1;
        each(row.get(0)?, row.get(1)?)?;
    }
    Ok(read)
}

/// The samples of each stored series, by its metric and tags.
pub type Stored = IndexMap<(String, String), Points>;

/// The samples and how many rows were read for them, or none when that are `limit` or more. `step`
/// is how many milliseconds a sample stands for, or 0 for the samples as they were sent.
pub fn samples(
    db: &Connection,
    selection: &Selection,
    step: i64,
    pick: Pick,
    is_counter: impl Fn(&str) -> bool,
    limit: usize,
) -> Result<Option<(Stored, usize)>> {
    let from = if step == 0 {
        selection.from
    } else {
        selection.from.div_euclid(step) * step - step
    };
    let (filter, args) = selection.filter(from)?;
    let sql = if step == 0 {
        format!(
            "SELECT name,{SERIES} AS series,recorded_at,value FROM metric_points {filter} ORDER BY recorded_at LIMIT {limit}"
        )
    } else {
        samples_sql(step, &filter, limit)
    };
    let mut statement = db.prepare(&sql)?;
    let mut rows = statement.query(params_from_iter(args))?;
    let mut stored = Stored::new();
    let mut read = 0;
    while let Some(row) = rows.next()? {
        read += 1;
        if read >= limit {
            return Ok(None);
        }
        let metric: String = row.get(0)?;
        let is_counter = is_counter(&metric);
        let points = stored.entry((metric, row.get(1)?)).or_default();
        if step == 0 {
            let at = date(&display_date(row.get(2)?))?;
            points.push((at.timestamp_millis(), number(row, 3)?));
            continue;
        }
        // A bucket counts from its end on, when its last sample is known.
        let end = row.get::<_, i64>(2)? + step;
        if end <= selection.to {
            // The largest value of a counter is its last one.
            let value = match pick {
                Pick::Minimum => number(row, 4)?,
                Pick::Maximum => number(row, 5)?,
                Pick::Average if is_counter => number(row, 5)?,
                Pick::Average => number(row, 3)?,
            };
            points.push((end, value));
        }
    }
    Ok(Some((stored, read)))
}

/// ClickHouse answers `null` for a value that is no number or infinite, which Go stores.
fn number(row: &Row, column: usize) -> Result<f64> {
    Ok(row.get::<_, Option<f64>>(column)?.unwrap_or(f64::NAN))
}

/// Hands the tags of each series of a metric to `each`, as they were sent between two times in
/// milliseconds.
pub fn tags(
    db: &Connection,
    project: &str,
    metric: &str,
    (from, to): (i64, i64),
    mut each: impl FnMut(String) -> Result<()>,
) -> Result<()> {
    let mut statement = db.prepare(&format!(
        "SELECT DISTINCT {SERIES} FROM metric_points WHERE project_id=? AND name=? AND recorded_at BETWEEN ? AND ?"
    ))?;
    let from = timestamp(from)?;
    let mut rows = statement.query(params![project, metric, from, timestamp(to)?])?;
    while let Some(row) = rows.next()? {
        each(row.get(0)?)?;
    }
    Ok(())
}
