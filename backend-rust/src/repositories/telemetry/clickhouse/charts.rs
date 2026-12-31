//! Charts for ClickHouse.

use crate::{
    db::telemetry,
    repositories::telemetry::charts::{
        Stats,
        bins::{Bins, count_by_place},
    },
};

/// `number` as one that JSON can hold: an infinite sum or percentile is none, and reads NULL.
pub fn bounded(number: String) -> String {
    format!(
        "if(isNaN({number}),0,greatest(-1.7976931348623157e308,least(1.7976931348623157e308,{number})))"
    )
}

/// The value without what is behind its point.
pub const WHOLE: &str = "floor(v)";

/// The text `raw` as a number, or NULL when it is not a JSON number, which `pattern` matches, that
/// a float can hold.
pub fn number(pattern: &str, _: &str) -> String {
    format!(
        "if(match(raw,'{pattern}') AND isFinite(toFloat64OrZero(raw)),toFloat64OrZero(raw),NULL)"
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
        format!("toInt64(greatest(0,least({at},{last})))")
    })
}
