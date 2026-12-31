//! The samples of SQLite and DuckDB, which keep them only as they were sent.

use crate::repositories::telemetry::store::metric_series::{VALUE, bucket, like};

/// The tags of a series, which are stored in one order.
pub const SERIES: &str = "tags";

/// The finest step at least as long as `step` at which samples are still kept, which is any.
pub fn retained(_: i64, step: i64) -> i64 {
    step
}

/// The table that knows every series with samples from `start` on.
pub fn discovery(start: i64) -> (&'static str, i64) {
    ("metric_points", start)
}

/// Reads the average, the least and the most of each series in every step.
pub fn samples_sql(step: i64, filter: &str, limit: usize) -> String {
    let bucket = bucket(step / 1000);
    format!(
        "SELECT name,tags,{bucket}*{step} AS bucket,avg(value),min(value),max(value) FROM metric_points {filter} GROUP BY name,tags,bucket ORDER BY bucket LIMIT {limit}"
    )
}

/// Narrows the rows to those with a tag. An underscore in the name may stand for any character,
/// so SQL compares it with a pattern, and the labels are checked again once they are read.
pub fn tag_filter(name: &str, value: &str, args: &mut Vec<String>) -> String {
    let is_exact = !name.contains('_');
    let (comparison, pattern) = if is_exact {
        ("= ?", name.to_owned())
    } else {
        like(name)
    };
    args.extend([pattern, value.to_owned()]);
    format!(
        " AND EXISTS (SELECT 1 FROM json_each(metric_points.tags) AS j WHERE j.key {comparison} AND {VALUE}=?)"
    )
}
