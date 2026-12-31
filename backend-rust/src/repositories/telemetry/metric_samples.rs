//! What a metric of points was over a period, for the rules about it.

use std::collections::BTreeMap;

use chrono::{DateTime, Utc};

use super::store::metric_samples;
use crate::{
    db::telemetry::{self, params_from_iter},
    error::Result,
    time::stamp,
};

/// The most series a rule looks at.
pub const MAX_SERIES: usize = 5000;
/// Between the tag values of a series, none of which contains it.
pub const SEPARATOR: &str = "\u{1f}";

/// Which points to aggregate, and how.
pub struct Selection<'a> {
    pub project: &'a str,
    pub metric: &'a str,
    pub from: DateTime<Utc>,
    pub to: DateTime<Utc>,
    pub tags: &'a BTreeMap<String, String>,
    /// The tags whose values tell the series apart.
    pub group_by: &'a [String],
    pub aggregation: &'a str,
    /// What a percentile aggregates to.
    pub quantile: Option<f64>,
}

/// The value of each series, by the values of its tags. `SEPARATOR` comes before each of them.
pub type Samples = Vec<(String, Option<f64>)>;

/// A selection in SQL.
pub struct Points {
    pub group: String,
    pub rows: String,
    pub values: Vec<String>,
}

pub fn samples(db: &telemetry::Connection, selection: &Selection) -> Result<Samples> {
    let path = |key: &str| format!("$.{}", serde_json::Value::from(key));
    let tag = format!("coalesce({},'')", telemetry::json_value("tags"));
    // One column per tag of the rule, after a constant that keeps this a list when there is none.
    let mut group = "''".to_owned();
    let mut values = vec![];
    for key in selection.group_by {
        group += &format!("||'{SEPARATOR}'||{tag}");
        values.push(path(key));
    }
    let mut rows =
        "metric_points WHERE project_id=? AND name=? AND recorded_at BETWEEN ? AND ?".to_owned();
    values.extend([
        selection.project.to_owned(),
        selection.metric.to_owned(),
        stamp(selection.from),
        stamp(selection.to),
    ]);
    for (key, value) in selection.tags {
        rows += &format!(" AND {tag}=?");
        values.extend([path(key), value.clone()]);
    }
    let points = Points {
        group,
        rows,
        values,
    };
    Ok(metric_samples::samples(
        db,
        &points,
        selection.aggregation,
        selection.quantile,
    )?)
}

impl Points {
    pub fn read(&self, db: &telemetry::Connection, sql: &str) -> telemetry::Result<Samples> {
        db.prepare_cached(sql)?
            .query_map(params_from_iter(&self.values), |row| {
                Ok((row.get(0)?, row.get(1)?))
            })?
            .collect()
    }

    /// Reads the expression `sample` of each series.
    pub fn aggregate(
        &self,
        db: &telemetry::Connection,
        sample: &str,
    ) -> telemetry::Result<Samples> {
        let Self { group, rows, .. } = self;
        self.read(
            db,
            &format!(
                "SELECT {group} AS k,{sample} FROM {rows} GROUP BY k ORDER BY k LIMIT {MAX_SERIES}"
            ),
        )
    }
}

/// The expression of an aggregation that every store spells the same.
pub fn expression(aggregation: &str) -> String {
    match aggregation {
        "count" => "CAST(count(*) AS DOUBLE)".into(),
        "sum" | "min" | "max" => format!("{aggregation}(value)"),
        _ => "avg(value)".into(),
    }
}
