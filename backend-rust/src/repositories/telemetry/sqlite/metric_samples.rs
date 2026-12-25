use crate::{
    db::telemetry::{Connection, Result, quantiles},
    repositories::telemetry::metric_samples::{MAX_SERIES, Points, Samples, expression},
};

pub fn samples(
    db: &Connection,
    points: &Points,
    aggregation: &str,
    quantile: Option<f64>,
) -> Result<Samples> {
    let Points {
        group,
        rows,
        values,
    } = points;
    if let Some(quantile) = quantile {
        let samples = quantiles::<String>(
            db,
            &format!("SELECT {group} AS k,value AS v FROM {rows}"),
            values,
            &[quantile],
        )?;
        return Ok(samples
            .into_iter()
            .take(MAX_SERIES)
            .map(|(key, quantiles)| (key, Some(quantiles[0])))
            .collect());
    }
    if aggregation == "last" {
        // SQLite takes the value from the row that holds the maximum.
        return points.read(
            db,
            &format!(
                "SELECT k,value FROM (SELECT {group} AS k,value,max(recorded_at) FROM {rows}
                GROUP BY k ORDER BY k LIMIT {MAX_SERIES})"
            ),
        );
    }
    points.aggregate(db, &expression(aggregation))
}
