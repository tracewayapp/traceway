use super::metric_points::LAST;
use crate::{
    db::telemetry::{self, Connection, Result},
    repositories::telemetry::metric_samples::{Points, Samples, expression},
};

pub fn samples(
    db: &Connection,
    points: &Points,
    aggregation: &str,
    quantile: Option<f64>,
) -> Result<Samples> {
    let sample = match (aggregation, quantile) {
        ("last", _) => LAST.into(),
        (_, Some(quantile)) => telemetry::quantile("value", quantile),
        _ => expression(aggregation),
    };
    points.aggregate(db, &sample)
}
