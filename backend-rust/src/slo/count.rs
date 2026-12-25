//! Counts the good and the total events of an indicator, slice by slice, in the telemetry.

use std::{collections::BTreeMap, time::Instant};

use chrono::Duration;
use serde_json::{Value, json};

use crate::{
    app::App,
    error::{Error, Result, err, internal, invalid, validation},
    models::{
        histogram,
        sli::{Aggregation, Language, Metric, Operator, Sli},
        slo::{Count, Slices, instant},
    },
    query,
    repositories::{
        telemetry::{metric_histograms, slo_counts},
        transactional::metric_registry,
    },
    services::metric_query,
    time::date,
};

/// How many slices of a metric are read at once.
const SLICES_AT_ONCE: i64 = 1440;

/// The slices of `step` seconds that start in `from..to`.
pub struct Window<'a> {
    pub project: &'a str,
    pub sli: &'a Sli,
    pub step: i64,
    pub from: i64,
    pub to: i64,
    /// When the indicator was defined: a slice before it that has no value is not a bad one.
    pub since: i64,
    pub until: Option<Instant>,
}

impl Window<'_> {
    pub fn count(&self, app: &App) -> Result<Slices> {
        match self.sli {
            Sli::Metric(metric) => self.count_metric(app, metric),
            sli => {
                let window = slo_counts::Window {
                    project: self.project,
                    step: self.step,
                    from: self.from,
                    to: self.to,
                };
                slo_counts::count(&*app.view(self.until)?, window, sli)
            }
        }
    }

    fn count_metric(&self, app: &App, metric: &Metric) -> Result<Slices> {
        if metric.aggregation == Some(Aggregation::Distribution) {
            return self.count_observations(app, metric);
        }
        let threshold = metric.threshold.ok_or_else(invalid)?;
        let values = match metric.language {
            Some(Language::Promql) => self.query(app, &metric.query, false)?,
            Some(Language::Logql) => self.query(app, &metric.query, true)?,
            _ => self.values(app, metric)?,
        };
        // A slice without a value is stored too, so that reading it again does not find a gap.
        let missing = |at| Count {
            good: 0,
            total: (metric.missing_is_bad && at >= self.since).into(),
        };
        Ok((self.from..self.to)
            .step_by(self.step as usize)
            .map(|at| {
                let count = values.get(&at).map_or_else(
                    || missing(at),
                    |value| Count::one(metric.operator.holds(*value, threshold)),
                );
                (at, count)
            })
            .collect())
    }

    /// The value of a named metric in each slice that has one.
    fn values(&self, app: &App, metric: &Metric) -> Result<BTreeMap<i64, f64>> {
        let mut values = BTreeMap::new();
        for (from, to) in self.parts() {
            let query = json!({
                "queries": [{
                    "name": metric.metric_name,
                    "tagFilters": metric.tags,
                    "aggregation": metric.aggregation,
                }],
                "intervalMinutes": self.step / 60,
                "from": instant(from),
                "to": instant(to) - Duration::nanoseconds(1),
            });
            let query = serde_json::to_vec(&query).map_err(internal)?;
            let answer = metric_query::execute(app, self.project, &query, false)?;
            let points = answer["results"]
                .as_array()
                .into_iter()
                .flatten()
                .filter_map(|result| result["series"].as_object())
                .flat_map(|series| series.values())
                .filter_map(Value::as_array)
                .flatten();
            for point in points {
                let at = date(point["timestamp"].as_str().unwrap_or_default())?.timestamp();
                if (from..to).contains(&at) {
                    values.insert(at, point["value"].as_f64().ok_or_else(invalid)?);
                }
            }
        }
        Ok(values)
    }

    /// The value of a query in each slice. It is evaluated at the end of a slice, which is stored
    /// under its start.
    fn query(&self, app: &App, text: &str, logs: bool) -> Result<BTreeMap<i64, f64>> {
        let registry = if logs {
            BTreeMap::new()
        } else {
            metric_registry::list(&*app.read()?, self.project)?
        };
        let mut values = BTreeMap::new();
        for (from, to) in self.parts() {
            let mut until = Instant::now() + query::TIMEOUT;
            if let Some(limit) = self.until {
                until = until.min(limit);
            }
            let series = query::slo(
                &*app.view(Some(until))?,
                self.project,
                text,
                logs,
                ((from + self.step) * 1000, to * 1000, self.step * 1000),
                &registry,
            )
            .map_err(|error| error.or_overdue(until, err(504, "the SLO query timed out")))
            .map_err(refusal)?;
            for (at, value) in series.into_iter().flatten() {
                let start = at.div_euclid(1000) - self.step;
                if values.insert(start, value).is_some() {
                    return Err(validation(
                        "the query returned multiple values in one slice; aggregate to one value with sum, avg, min or max",
                    ));
                }
            }
        }
        values.retain(|_, value: &mut f64| value.is_finite());
        Ok(values)
    }

    /// Counts the observations of a client metric that satisfy the threshold.
    fn count_observations(&self, app: &App, metric: &Metric) -> Result<Slices> {
        use Operator::{Gt, Gte, Lt};
        let mut threshold = metric.threshold.ok_or_else(invalid)?;
        if matches!(metric.operator, Lt | Gte) {
            // A histogram knows what is at most a value.
            threshold = threshold.next_down();
        }
        let above = matches!(metric.operator, Gt | Gte);
        let (groups, _) = metric_histograms::groups(
            &*app.view(self.until)?,
            self.project,
            &metric.metric_name,
            (instant(self.from), instant(self.to)),
            self.step,
            1,
            |dims| {
                let matches = metric
                    .tags
                    .iter()
                    .all(|(key, value)| histogram::matches(dims, key, value));
                Ok(matches.then(String::new))
            },
        )?;
        Ok(groups
            .into_values()
            .flatten()
            .filter(|(at, _)| (self.from..self.to).contains(at))
            .map(|(at, (histogram, _))| {
                let below = histogram.ratio(threshold) * histogram.count;
                let good = if above {
                    histogram.count - below
                } else {
                    below
                };
                let count = Count {
                    good: good.round() as i64,
                    total: histogram.count.round() as i64,
                };
                (at, count)
            })
            .collect())
    }

    /// The window in parts small enough for one read.
    fn parts(&self) -> impl Iterator<Item = (i64, i64)> {
        let (to, part) = (self.to, SLICES_AT_ONCE * self.step);
        (self.from..to)
            .step_by(part as usize)
            .map(move |from| (from, to.min(from + part)))
    }
}

/// What a query cannot do is wrong with the objective, not with the request.
fn refusal(error: Error) -> Error {
    if error.status() == 400 {
        validation(error.message())
    } else {
        error
    }
}
