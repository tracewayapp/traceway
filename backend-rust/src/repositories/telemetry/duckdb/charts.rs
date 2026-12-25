//! Charts for DuckDB.

pub use crate::repositories::telemetry::embedded::charts::bounded;
use crate::{
    db::telemetry,
    repositories::telemetry::charts::{
        Stats,
        bins::{Bins, count_by_place},
    },
};

/// The value without what is behind its point.
pub const WHOLE: &str = "floor(v)";

/// The text `raw` as a number, or NULL when it is not a JSON number, which `pattern` matches, that
/// a float can hold, which is at most `limit`.
pub fn number(pattern: &str, limit: &str) -> String {
    format!(
        "CASE WHEN regexp_full_match(raw,'{pattern}') AND abs(TRY_CAST(raw AS DOUBLE))<={limit} THEN TRY_CAST(raw AS DOUBLE) END"
    )
}

/// Nothing: the statement for `stats` read the quantiles too.
pub fn add_quantiles(
    _: &telemetry::Connection,
    _: &str,
    _: &[String],
    _: &mut [Stats],
) -> telemetry::Result<()> {
    Ok(())
}

/// How many of the values fall into each bin; those outside count in the nearest.
pub fn counts(
    bins: &Bins,
    db: &telemetry::Connection,
    values: &str,
    args: &[String],
    settings: &str,
) -> telemetry::Result<Vec<i64>> {
    count_by_place(bins, db, values, args, settings, |at, last| {
        format!("CAST(greatest(0,least({at},{last})) AS BIGINT)")
    })
}
