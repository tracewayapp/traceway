use crate::{
    db::telemetry::{self, quantiles},
    error::Result,
};

/// A percentile of the durations in `rows` in milliseconds, or `None` without any.
pub fn percentile(
    db: &telemetry::Connection,
    rows: &str,
    values: &[String],
    quantile: f64,
) -> Result<Option<f64>> {
    Ok(quantiles::<i64>(
        db,
        &format!("SELECT 0 AS k,duration/1e6 AS v FROM {rows}"),
        values,
        &[quantile],
    )?
    .into_values()
    .next()
    .map(|quantiles| quantiles[0]))
}
