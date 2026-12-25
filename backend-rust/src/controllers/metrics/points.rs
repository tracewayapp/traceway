//! Series of plain metric points.

use std::collections::BTreeMap;

use chrono::{DateTime, TimeDelta};
use serde_json::json;

use super::query::{Aggregation, MAX_GROUPS, Point, Reader, Series, Source};
use crate::{
    db::telemetry,
    error::{Result, invalid, validation},
    time::stamp,
};

pub(super) const NEEDS_DISTRIBUTION: &str = " needs a distribution metric, and ";

/// Minutes before a range in which the points are that its first increase counts from.
const LOOKBACK: i64 = 10;

/// Where points are read from. ClickHouse also keeps the sum, count, least and most of each series
/// in every minute, hour and day.
#[derive(Clone, Copy, Debug, PartialEq)]
enum Table {
    Raw,
    Minutes,
    Hours,
    Days,
}

const SIX_HOURS: i64 = 6 * 3600;
const THREE_DAYS: i64 = 72 * 3600;
const THIRTY_DAYS: i64 = 720 * 3600;

impl Table {
    /// The table for a chart over some seconds.
    fn of(seconds: i64) -> Self {
        if seconds <= SIX_HOURS {
            Self::Raw
        } else if seconds <= THREE_DAYS {
            Self::Minutes
        } else if seconds <= THIRTY_DAYS {
            Self::Hours
        } else {
            Self::Days
        }
    }

    /// The table for the increase of a counter, which a day is too coarse for.
    fn of_increase(seconds: i64) -> Self {
        match Self::of(seconds) {
            Self::Days => Self::Hours,
            table => table,
        }
    }

    fn name(self) -> &'static str {
        match self {
            Self::Raw => "metric_points",
            Self::Minutes => "metric_points_1m",
            Self::Hours => "metric_points_1h",
            Self::Days => "metric_points_1d",
        }
    }

    /// The minutes a row stands for.
    fn step(self) -> i64 {
        match self {
            Self::Raw => 0,
            Self::Minutes => 1,
            Self::Hours => 60,
            Self::Days => 24 * 60,
        }
    }

    fn aggregate(self, aggregation: Aggregation) -> &'static str {
        let is_raw = self == Self::Raw;
        match aggregation {
            Aggregation::Avg if is_raw => "avg(value)",
            Aggregation::Avg => "sumMerge(sum_val)/countMerge(count_val)",
            Aggregation::Sum if is_raw => "sum(value)",
            Aggregation::Sum => "sumMerge(sum_val)",
            Aggregation::Max if is_raw => "max(value)",
            Aggregation::Max => "maxMerge(max_val)",
            Aggregation::Min if is_raw => "min(value)",
            Aggregation::Min => "minMerge(min_val)",
            Aggregation::Count if is_raw => "count(*)",
            Aggregation::Count => "toFloat64(countMerge(count_val))",
            Aggregation::Last if cfg!(feature = "pgch") => "argMax(value,recorded_at)",
            Aggregation::Last if cfg!(feature = "duckdb") => "arg_max(value,recorded_at)",
            Aggregation::Last => "value,max(recorded_at)",
            // A counter that starts over counts as no increase, and its interval is kept.
            Aggregation::Rate => "sum(CASE WHEN delta>0 THEN delta ELSE 0 END)",
            Aggregation::Percentile | Aggregation::GoodRatio => "NULL",
        }
    }

    /// The increase of each series of a counter since its point before, from the stored `points`.
    fn increases(self, points: &str) -> String {
        if !cfg!(feature = "pgch") {
            return format!(
                "(SELECT recorded_at,tags,
                    value-lag(value) OVER (PARTITION BY tags ORDER BY recorded_at) AS delta
                FROM {points}) WHERE recorded_at>=? AND delta IS NOT NULL"
            );
        }
        // A series is its sorted tags; the last value of a counter is its largest.
        let (value, group) = match self {
            Self::Raw => ("value", ""),
            _ => ("maxMerge(max_val)", " GROUP BY recorded_at,series"),
        };
        format!(
            "(SELECT recorded_at,series AS tags,value-lagInFrame(value) OVER w AS delta,row_number() OVER w AS rn
            FROM (SELECT recorded_at,mapSort(tags) AS series,{value} AS value FROM {points}{group})
            WINDOW w AS (PARTITION BY series ORDER BY recorded_at
                ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW)) WHERE rn>1 AND recorded_at>=?"
        )
    }
}

pub(super) fn read(
    reader: &Reader,
    source: &Source,
    aggregation: Aggregation,
    unit: String,
) -> Result<Series> {
    if matches!(
        aggregation,
        Aggregation::Percentile | Aggregation::GoodRatio
    ) {
        let (asked, name) = (&source.aggregation, &source.name);
        let message = format!("{asked}{NEEDS_DISTRIBUTION}{name} is not one");
        return Err(validation(&message));
    }
    let seconds = (reader.to - reader.from).num_seconds();
    let is_rate = aggregation == Aggregation::Rate;
    let table = match aggregation {
        _ if !cfg!(feature = "pgch") => Table::Raw,
        Aggregation::Last => Table::Raw,
        Aggregation::Rate => Table::of_increase(seconds),
        _ => Table::of(seconds),
    };
    let step = 60
        * if is_rate {
            reader.interval.max(table.step())
        } else {
            reader.interval
        };
    let bucket = if reader.whole_range {
        // A whole number would be the number of a column to group by.
        "0.0".to_owned()
    } else {
        telemetry::bucket(step)
    };
    let mut args = Vec::new();
    let group = if source.group_by.is_empty() {
        "'__all__'".to_owned()
    } else {
        args.push(path(&source.group_by));
        if cfg!(feature = "pgch") {
            telemetry::json_value("tags")
        } else {
            format!("coalesce({},'__all__')", telemetry::json_string("tags"))
        }
    };
    args.extend([reader.project.to_owned(), source.name.clone()]);
    let mut from = format!(
        "{} WHERE project_id=? AND name=? AND recorded_at BETWEEN ? AND ?",
        table.name()
    );
    if is_rate {
        from = table.increases(&from);
        let before = TimeDelta::minutes(LOOKBACK + table.step());
        args.push(stamp(reader.from - before));
        args.extend([stamp(reader.to), stamp(reader.from)]);
    } else {
        args.extend([stamp(reader.from), stamp(reader.to)]);
    }
    for (key, value) in &source.tag_filters {
        from += &format!(" AND {}=?", telemetry::json_value("tags"));
        args.extend([path(key), value.clone()]);
    }
    let value = table.aggregate(aggregation);
    let sql = format!(
        "SELECT {bucket} AS bucket,{group} AS label,{value} FROM {from}
        GROUP BY label,bucket ORDER BY label,bucket LIMIT 402000"
    );

    let per_second = match aggregation {
        Aggregation::Rate if reader.whole_range => seconds.max(1) as f64,
        Aggregation::Rate => step as f64,
        _ => 1.,
    };
    let mut series = BTreeMap::<String, Vec<Point>>::new();
    let mut truncated_groups = false;
    telemetry::collect(reader.db, &sql, args, |row| {
        reader.check_time()?;
        let mut label: String = row.get(1)?;
        if label.is_empty() {
            label = "(empty)".into();
        }
        if series.len() >= MAX_GROUPS && !series.contains_key(&label) {
            truncated_groups = true;
            return Ok(());
        }
        let timestamp = if reader.whole_range {
            reader.from
        } else {
            DateTime::from_timestamp(row.get(0)?, 0).ok_or_else(invalid)?
        };
        let value = row.get::<_, f64>(2)? / per_second;
        series
            .entry(label)
            .or_default()
            .push(Point { timestamp, value });
        Ok(())
    })?;
    Ok(Series {
        name: source.name.clone(),
        unit: match (aggregation, unit.as_str()) {
            (Aggregation::Count, _) => "count".into(),
            // Seconds a second are a share.
            (Aggregation::Rate, "s") => "1".into(),
            (Aggregation::Rate, "") => "count/s".into(),
            (Aggregation::Rate, unit) => format!("{unit}/s"),
            _ => unit,
        },
        series,
        truncated_groups,
    })
}

fn path(key: &str) -> String {
    format!("$.{}", json!(key))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn long_ranges_read_rollups() {
        assert_eq!(Table::of(SIX_HOURS), Table::Raw);
        assert_eq!(Table::of(SIX_HOURS + 1), Table::Minutes);
        assert_eq!(Table::of(THREE_DAYS + 1), Table::Hours);
        assert_eq!(Table::of(THIRTY_DAYS + 1), Table::Days);
        assert_eq!(Table::of_increase(SIX_HOURS + 1), Table::Minutes);
        assert_eq!(Table::of_increase(THIRTY_DAYS + 1), Table::Hours);
    }
}
