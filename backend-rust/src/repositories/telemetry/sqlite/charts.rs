//! Charts for SQLite, which is built without floor() and log10() and has no quantiles.

pub use crate::repositories::telemetry::embedded::charts::bounded;
use crate::{
    db::telemetry::{self, params_from_iter},
    repositories::telemetry::charts::{QUANTILES, Stats, bins::Bins, finite},
};

/// The value without what is behind its point.
pub const WHOLE: &str = "CAST(v AS INTEGER)";

/// The text `raw` as a number, or NULL when it is not a JSON number a float can hold, which is at
/// most `limit`.
pub fn number(_: &str, limit: &str) -> String {
    format!(
        "CASE WHEN raw NOT GLOB '*[^0-9eE.+-]*' AND json_valid(raw) AND json_type(raw) IN ('integer','real') AND abs(CAST(raw AS REAL))<={limit} THEN CAST(raw AS REAL) END"
    )
}

/// Reads the quantiles that the statement for `stats` selected 0 for.
pub fn add_quantiles(
    db: &telemetry::Connection,
    values: &str,
    args: &[String],
    stats: &mut [Stats],
) -> telemetry::Result<()> {
    let mut quantiles = telemetry::quantiles::<i64>(db, values, args, &QUANTILES)?;
    for stats in stats {
        if let Some(&[p50, p95, p99]) = quantiles.remove(&stats.bucket).as_deref() {
            let summary = &mut stats.summary;
            [summary.p50, summary.p95, summary.p99] = [p50, p95, p99].map(finite);
        }
    }
    Ok(())
}

/// How many of the values fall into each bin; those outside count in the nearest.
pub fn counts(
    bins: &Bins,
    db: &telemetry::Connection,
    values: &str,
    args: &[String],
    _: &str,
) -> telemetry::Result<Vec<i64>> {
    let mut counts = vec![0; bins.count];
    let mut statement = db.prepare(&format!("SELECT v FROM ({values}) WHERE v IS NOT NULL"))?;
    let mut rows = statement.query(params_from_iter(args))?;
    while let Some(row) = rows.next()? {
        let value: f64 = row.get(0)?;
        let value = if bins.log {
            value.max(bins.edge(0)).log10()
        } else {
            value
        };
        let at = ((value - bins.start) / bins.width).floor() as usize;
        counts[at.min(bins.count - 1)] += 1;
    }
    Ok(counts)
}
