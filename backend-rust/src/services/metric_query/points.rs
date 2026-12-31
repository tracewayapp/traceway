//! Series of plain metric points.

use super::{Aggregation, MAX_GROUPS, Reader, Series, Source};
use crate::{
    error::{Result, validation},
    repositories::telemetry::metric_points::{self, Selection},
};

pub(super) const NEEDS_DISTRIBUTION: &str = " needs a distribution metric, and ";

pub(super) fn read(
    reader: &Reader,
    source: &Source,
    aggregation: Aggregation,
    unit: String,
) -> Result<Series> {
    if matches!(
        aggregation,
        Aggregation::Percentile | Aggregation::GoodRatio
    ) {
        let (asked, name) = (&source.aggregation, &source.name);
        let message = format!("{asked}{NEEDS_DISTRIBUTION}{name} is not one");
        return Err(validation(&message));
    }
    let selection = Selection {
        project: reader.project,
        name: &source.name,
        aggregation,
        from: reader.from,
        to: reader.to,
        interval: reader.interval,
        whole_range: reader.whole_range,
        group_by: &source.group_by,
        tag_filters: &source.tag_filters,
    };
    let (series, truncated_groups) =
        metric_points::series(reader.db, &selection, MAX_GROUPS, || reader.check_time())?;
    Ok(Series {
        name: source.name.clone(),
        unit: match (aggregation, unit.as_str()) {
            (Aggregation::Count, _) => "count".into(),
            // Seconds a second are a share.
            (Aggregation::Rate, "s") => "1".into(),
            (Aggregation::Rate, "") => "count/s".into(),
            (Aggregation::Rate, unit) => format!("{unit}/s"),
            _ => unit,
        },
        series,
        truncated_groups,
    })
}
