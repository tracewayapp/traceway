//! Series of metrics that are stored as distributions.

use std::collections::BTreeMap;

use chrono::DateTime;

use super::{Aggregation, MAX_GROUPS, Point, Reader, Series, Source};
use crate::{
    client_metrics,
    error::{Result, invalid, validation},
    models::histogram::{self, Histogram, Points},
    repositories::telemetry::metric_histograms,
};

pub(super) fn read(
    reader: &Reader,
    source: &Source,
    aggregation: Aggregation,
    mut unit: String,
) -> Result<Series> {
    if unit.is_empty() {
        let listed = client_metrics::catalog(&source.name);
        unit = listed.map_or("", |(unit, _)| unit).into();
    }
    let good = source
        .threshold
        .or_else(|| client_metrics::good(&source.name));
    let unit = match aggregation {
        Aggregation::Count => "count".into(),
        Aggregation::Rate => "count/s".into(),
        Aggregation::GoodRatio if good.is_none() => {
            let message = "good_ratio needs a threshold: the share of observations at or under it";
            return Err(validation(message));
        }
        Aggregation::GoodRatio => "1".into(),
        Aggregation::Last => {
            return Err(validation(&format!(
                "{} is a distribution; last does not apply to it. Use a percentile, avg, min, max, sum, count or rate",
                source.name
            )));
        }
        _ => unit,
    };
    let step = reader.interval * 60;
    let (groups, truncated_groups) = metric_histograms::groups(
        reader.db,
        reader.project,
        &source.name,
        (reader.from, reader.to),
        step,
        MAX_GROUPS,
        |dims| {
            reader.check_time()?;
            let mut filters = source.tag_filters.iter();
            if !filters.all(|(key, value)| histogram::matches(dims, key, value)) {
                return Ok(None);
            }
            if source.group_by.is_empty() {
                return Ok(Some("__all__".to_owned()));
            }
            let value = dims.get(&source.group_by).filter(|v| !v.is_empty());
            Ok(Some(value.map_or("(empty)", String::as_str).to_owned()))
        },
    )?;
    let value = |h: &Histogram| match aggregation {
        Aggregation::Rate => h.count / step as f64,
        _ => h.aggregate(&source.aggregation, good.unwrap_or_default()),
    };
    let mut series = BTreeMap::new();
    for (label, points) in groups {
        let points = if reader.whole_range {
            vec![Point {
                timestamp: reader.from,
                value: value(&whole(points)),
            }]
        } else {
            let (from, to) = (reader.from.timestamp(), reader.to.timestamp());
            let points = histogram::spread(points, step, from, to).into_iter();
            let points = points.map(|(at, h)| {
                Ok(Point {
                    timestamp: DateTime::from_timestamp(at, 0).ok_or_else(invalid)?,
                    value: value(&h),
                })
            });
            points.collect::<Result<_>>()?
        };
        series.insert(label, points);
    }
    Ok(Series {
        name: source.name.clone(),
        unit,
        series,
        truncated_groups,
    })
}

fn whole(points: Points) -> Histogram {
    let mut all = Histogram::default();
    for (h, _) in points.into_values() {
        all.merge(h);
    }
    all
}
