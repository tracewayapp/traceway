//! The points of SQLite and DuckDB, which keep them only as they were sent.

use crate::{db::telemetry, models::metric::Aggregation};

/// The label of a series, whose tag is bound.
pub fn label() -> String {
    format!("coalesce({},'__all__')", telemetry::json_string("tags"))
}

/// Where points are read from.
#[derive(Clone, Copy)]
pub struct Table;

impl Table {
    pub fn to_read(_: Aggregation, _: i64) -> Self {
        Self
    }

    pub fn name(self) -> &'static str {
        "metric_points"
    }

    /// The minutes a row stands for.
    pub fn step(self) -> i64 {
        0
    }

    /// The aggregation of rows that are aggregates themselves, which none is.
    pub fn merged(self, _: Aggregation) -> Option<&'static str> {
        None
    }

    /// The increase of each series of a counter since its point before, from the stored `points`.
    pub fn increases(self, points: &str) -> String {
        format!(
            "(SELECT recorded_at,tags,
                    value-lag(value) OVER (PARTITION BY tags ORDER BY recorded_at) AS delta
                FROM {points}) WHERE recorded_at>=? AND delta IS NOT NULL"
        )
    }
}
