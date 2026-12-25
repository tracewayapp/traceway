use crate::{
    db::telemetry::{self, params_from_iter},
    error::Result,
};

/// A percentile of the durations in `rows` in milliseconds, or `None` without any.
pub fn percentile(
    db: &telemetry::Connection,
    rows: &str,
    values: &[String],
    quantile: f64,
) -> Result<Option<f64>> {
    Ok(db.query_row(
        &format!(
            "SELECT {} FROM {rows}",
            telemetry::quantile("duration/1e6", quantile)
        ),
        params_from_iter(values),
        |row| row.get(0),
    )?)
}
