//! Reads distributions.

use std::collections::BTreeSet;

use promql_parser::label::Matcher;

use super::{MAX_METADATA_SERIES, MAX_SERIES, Store, fits, marks, too_many_samples};
use crate::{
    db::telemetry::params_from_iter,
    error::{Result, internal},
    models::histogram::{self, Histogram},
    query::{Labels, timestamp},
    repositories::telemetry::metric_histograms,
    time::{date, stamp},
};

/// The most intervals a series is read in.
const MAX_INTERVALS: i64 = 2000;

impl Store<'_> {
    pub(super) fn histogram_series(
        &self,
        metrics: &[&str],
        matchers: &[Matcher],
    ) -> Result<BTreeSet<Labels>> {
        let from = date(&timestamp(self.reading.from)?)?;
        let (table, from) = metric_histograms::discovery(from);
        let mut args = vec![self.project.to_owned()];
        args.extend(metrics.iter().map(|metric| (*metric).to_owned()));
        args.extend([stamp(from), timestamp(self.reading.to)?]);
        let mut statement = self.db.prepare(&format!(
            "SELECT DISTINCT name,{} FROM {table} WHERE project_id=? AND name IN ({}) AND recorded_at BETWEEN ? AND ? LIMIT {}",
            &metric_histograms::DIMENSIONS[..],
            marks(metrics),
            MAX_METADATA_SERIES + 1
        ))?;
        let mut rows = statement.query(params_from_iter(args))?;
        let mut series = BTreeSet::new();
        while let Some(row) = rows.next()? {
            let tags: Labels = serde_json::from_value(row.get(1)?).map_err(internal)?;
            let metric: String = row.get(0)?;
            let labels = self.reading.names.labels(&metric, &tags);
            if fits(matchers, &labels) {
                series.insert(labels);
            }
        }
        Ok(series)
    }

    /// The running total of each series of a metric at the end of each interval.
    pub(super) fn histograms(
        &self,
        metric: &str,
        matchers: &[Matcher],
    ) -> Result<Vec<super::HistogramSeries>> {
        let step = self.interval();
        let most = MAX_SERIES.min(self.left.get() / self.intervals(step).max(1) as usize);
        if most == 0 {
            return Err(too_many_samples());
        }
        let (after, until) = (self.reading.from, self.reading.to);
        let from = date(&timestamp(after - step * 1000)?)?;
        let to = date(&timestamp(until)?)?;
        let (groups, truncated) = metric_histograms::groups(
            self.db,
            self.project,
            metric,
            (from, to),
            step,
            most,
            |tags| {
                let labels = self.reading.names.labels(metric, tags);
                Ok(fits(matchers, &labels).then_some(labels))
            },
        )?;
        if truncated {
            self.warnings.borrow_mut().insert(format!(
                "PromQL warning: {metric} has more than {most} series; only the busiest are read"
            ));
        }
        let mut series = vec![];
        for (labels, increments) in groups {
            let mut points = vec![];
            let mut total = Histogram::default();
            for (at, increment) in
                histogram::spread(increments, step, from.timestamp(), to.timestamp())
            {
                total.merge(increment);
                self.spend(total.buckets.len().max(1))?;
                let end = (at + step) * 1000;
                if end > after && end <= until {
                    points.push((end, total.clone()));
                }
            }
            series.push((labels, points));
        }
        Ok(series)
    }

    /// How many seconds each interval has: whole minutes, and as many as a long range needs.
    fn interval(&self) -> i64 {
        let mut step = (self.reading.step / 1000).max(60);
        while self.intervals(step) > MAX_INTERVALS {
            let wider = step / 60 * self.intervals(step) / MAX_INTERVALS;
            step = wider.max(step / 60 + 1) * 60;
        }
        step
    }

    fn intervals(&self, step: i64) -> i64 {
        (self.reading.to - self.reading.from) / (step * 1000) + 2
    }
}
