//! The points of ClickHouse, which also keeps the sum, count, least and most of each series in
//! every minute, hour and day.

use crate::{db::telemetry, models::metric::Aggregation};

/// The last value of a group.
pub const LAST: &str = "argMax(value,recorded_at)";

/// The buckets of a metric that is not grouped are read as those of others.
pub fn by_bucket(_: &str, _: &str, _: i64) -> Option<String> {
    None
}

/// The label of a series, whose tag is bound.
pub fn label() -> String {
    telemetry::json_value("tags")
}

/// Where points are read from.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Table {
    Raw,
    Minutes,
    Hours,
    Days,
}

const SIX_HOURS: i64 = 6 * 3600;
const THREE_DAYS: i64 = 72 * 3600;
const THIRTY_DAYS: i64 = 720 * 3600;

impl Table {
    pub fn to_read(aggregation: Aggregation, seconds: i64) -> Self {
        match aggregation {
            Aggregation::Last => Self::Raw,
            Aggregation::Rate => Self::of_increase(seconds),
            _ => Self::of(seconds),
        }
    }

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

    pub fn name(self) -> &'static str {
        match self {
            Self::Raw => "metric_points",
            Self::Minutes => "metric_points_1m",
            Self::Hours => "metric_points_1h",
            Self::Days => "metric_points_1d",
        }
    }

    /// The minutes a row stands for.
    pub fn step(self) -> i64 {
        match self {
            Self::Raw => 0,
            Self::Minutes => 1,
            Self::Hours => 60,
            Self::Days => 24 * 60,
        }
    }

    /// The aggregation of rows that are aggregates themselves.
    pub fn merged(self, aggregation: Aggregation) -> Option<&'static str> {
        if self == Self::Raw {
            return None;
        }
        match aggregation {
            Aggregation::Avg => Some("sumMerge(sum_val)/countMerge(count_val)"),
            Aggregation::Sum => Some("sumMerge(sum_val)"),
            Aggregation::Max => Some("maxMerge(max_val)"),
            Aggregation::Min => Some("minMerge(min_val)"),
            Aggregation::Count => Some("toFloat64(countMerge(count_val))"),
            _ => None,
        }
    }

    /// The increase of each series of a counter since its point before, from the stored `points`.
    pub fn increases(self, points: &str) -> String {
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
