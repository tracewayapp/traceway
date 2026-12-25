//! Metrics queries: how many spans a query selects over time, and what their attributes come to.

mod compare;
mod series;
mod store;

#[cfg(test)]
mod tests;

use std::time::Duration;

use chrono::{DateTime, TimeDelta, Utc};
use uuid::Uuid;

use super::{
    Deadline, MAX_RANGE,
    ast::{Attribute, Function, Metrics, Query},
    eval::{Selected, View},
    read, timed_out,
    tree::Trace,
    value::{Value, seconds},
};
use crate::{
    db::telemetry::Connection,
    error::{Error, Result, err},
    models::traceql::{MARGIN, Scan, nanoseconds},
    query::units::duration_text,
};
use compare::Sides;
use series::{Label, Sample, Series, ranked};
use store::{Cell, Group, Store};

const MAX_STEPS: i64 = 11_000;
const QUANTILE: &str = "p";
const BUCKET: &str = "__bucket";

/// A query over a range has a sample at `start` and after every `step` up to `end`, each of the
/// spans that started in the step before it. Without a step it has one sample, at `end`, of the
/// whole range.
#[derive(Clone, Copy, Debug)]
pub struct MetricsRequest<'a> {
    pub project: Uuid,
    pub query: &'a Query,
    pub start: DateTime<Utc>,
    pub end: DateTime<Utc>,
    pub step: TimeDelta,
}

/// Runs a metrics query over the stored spans.
pub fn evaluate(
    db: &Connection,
    timeout: Duration,
    request: &MetricsRequest<'_>,
) -> Result<Vec<Series>> {
    let deadline = Deadline::after(timeout);
    let mut run = Run::new(request)?;
    let scan = Scan {
        project: request.project,
        after: run.after,
        until: request.end,
        predicate: request.query.predicate(),
        whole_traces: !request.query.reads_single_spans(),
    };
    read::traces(db, deadline, &scan, &request.query.tags, |trace| {
        run.observe(deadline, trace)
    })
    .map_err(|e| e.or_overdue(deadline.0, timed_out()))?;
    run.finish(deadline)
}

fn refused(reason: &str) -> Error {
    err(400, reason)
}

/// Refuses ranges that are too long, and those whose bounds, with the step before them and the
/// margin around them, nanoseconds cannot hold.
fn check_range(start: DateTime<Utc>, end: DateTime<Utc>) -> Result<()> {
    if end < start {
        return Err(refused("the end must not be before the start"));
    }
    if end - start > MAX_RANGE {
        return Err(refused(
            "the range is longer than the 721h a query may read",
        ));
    }
    if start < DateTime::from_timestamp_nanos(i64::MIN) + MAX_RANGE + MARGIN
        || end > DateTime::from_timestamp_nanos(i64::MAX) - MARGIN
    {
        return Err(refused(
            "the range is outside the years nanoseconds can count",
        ));
    }
    Ok(())
}

/// A metrics query that is being run.
struct Run<'a> {
    metrics: &'a Metrics,
    request: &'a MetricsRequest<'a>,
    /// The spans that started after this count.
    after: DateTime<Utc>,
    steps: usize,
    /// How long one sample looks back, in nanoseconds.
    width: i64,
    store: Store,
    sides: Sides,
}

impl<'a> Run<'a> {
    fn new(request: &'a MetricsRequest<'a>) -> Result<Self> {
        let Some(metrics) = &request.query.metrics else {
            return Err(refused(
                "the query has no metrics function such as rate() or count_over_time()",
            ));
        };
        check_range(request.start, request.end)?;
        if request.step < TimeDelta::zero() || request.step > MAX_RANGE {
            return Err(refused("the step must be between 0 and 721h"));
        }
        let nanoseconds = |delta: TimeDelta| delta.num_nanoseconds().unwrap_or(i64::MAX);
        let (range, step) = (
            nanoseconds(request.end - request.start),
            nanoseconds(request.step),
        );
        let steps = if step == 0 { 0 } else { range / step };
        if steps >= MAX_STEPS {
            return Err(refused(&format!(
                "a step of {} makes more than {MAX_STEPS} points per series; increase it",
                duration_text(step)
            )));
        }
        let steps = steps as usize + 1;
        let lines = match &metrics.function {
            Function::Quantiles(_, quantiles) => quantiles.len(),
            _ => 1,
        };
        Ok(Self {
            metrics,
            request,
            after: request.start - request.step,
            steps,
            width: if step == 0 { range } else { step },
            store: Store::new(steps, lines),
            sides: Sides::default(),
        })
    }

    /// Counts the spans of a trace that the query selects. No stage puts a span in two spansets.
    fn observe(&mut self, deadline: Deadline, trace: &Trace) -> Result<()> {
        let sets = self.request.query.pipeline.select(deadline, trace)?;
        for selected in sets.into_iter().flatten() {
            deadline.check()?;
            if let Some(step) = self.step_of(trace.spans[selected.span].start()) {
                self.count(deadline, trace, selected, step)?;
            }
        }
        Ok(())
    }

    /// The step a span that started then belongs to. A step does not include the time it begins at,
    /// but does include the one it ends at.
    fn step_of(&self, start: i64) -> Option<usize> {
        let after = nanoseconds(self.after);
        if start <= after || start > nanoseconds(self.request.end) {
            return None;
        }
        let step = ((start - after - 1) / self.width) as usize;
        (step < self.steps).then_some(step)
    }

    fn count(
        &mut self,
        deadline: Deadline,
        trace: &Trace,
        selected: Selected,
        step: usize,
    ) -> Result<()> {
        let metrics = self.metrics;
        let function = &metrics.function;
        if let Function::Compare(selection) = function {
            return self
                .sides
                .observe(deadline, selection, &mut self.store, trace, selected, step);
        }
        let view = View::new(trace, selected);
        let label = |attribute: &Attribute| Label {
            key: attribute.text.clone(),
            value: view.attribute(attribute),
        };
        let mut labels: Vec<Label> = metrics.by.iter().map(label).collect();
        let measure = match function.measured() {
            None => 0.,
            Some(attribute) => {
                let measure = view.attribute(attribute).measure();
                let Some(measure) = measure.filter(|measure| measure.is_finite()) else {
                    return Ok(());
                };
                measure
            }
        };
        if matches!(function, Function::Histogram(_)) {
            labels.push(Label {
                key: BUCKET.into(),
                value: Value::Float(bucket(measure)),
            });
        }
        self.store.cell(labels, step)?.add(function, measure);
        Ok(())
    }

    fn finish(mut self, deadline: Deadline) -> Result<Vec<Series>> {
        let function = &self.metrics.function;
        if let Function::Compare(selection) = function {
            self.sides.keep_top(selection.top, &mut self.store);
        }
        let width = seconds(self.width);
        let mut out = vec![];
        for (_, mut group) in std::mem::take(&mut self.store.groups) {
            deadline.check()?;
            match function {
                Function::Rate => {
                    let samples = self.samples(&group, Some(0.), |cell| cell.count as f64 / width);
                    out.push(Series::new(group.labels, samples));
                }
                Function::Count | Function::Histogram(_) | Function::Compare(_) => {
                    let samples = self.samples(&group, Some(0.), |cell| cell.count as f64);
                    out.push(Series::new(group.labels, samples));
                }
                Function::Minimum(_)
                | Function::Maximum(_)
                | Function::Sum(_)
                | Function::Average(_) => {
                    let samples = self.samples(&group, None, |cell| cell.value);
                    out.push(Series::new(group.labels, samples));
                }
                Function::Quantiles(_, quantiles) => {
                    for cell in group.cells.values_mut() {
                        cell.values.sort_by(f64::total_cmp);
                    }
                    for &q in quantiles {
                        deadline.check()?;
                        let samples = self.samples(&group, None, |cell| quantile(&cell.values, q));
                        let mut labels = group.labels.clone();
                        labels.push(Label {
                            key: QUANTILE.into(),
                            value: Value::Float(q),
                        });
                        out.push(Series::new(labels, samples));
                    }
                }
            }
        }
        out.retain(|series| !series.samples.is_empty());
        Ok(match &self.request.query.rank {
            Some(rank) => ranked(rank, out),
            None => out,
        })
    }

    /// A sample of each step with a cell, or else with what `absent` says.
    fn samples(
        &self,
        group: &Group,
        absent: Option<f64>,
        value: impl Fn(&Cell) -> f64,
    ) -> Vec<Sample> {
        let request = self.request;
        let sample = |step: usize| {
            let value = group.cells.get(&step).map(&value).or(absent)?;
            let time = if request.step.is_zero() {
                request.end
            } else {
                request.start + request.step * step as i32
            };
            // JSON has neither NaN nor infinity.
            value.is_finite().then_some(Sample { time, value })
        };
        (0..self.steps).filter_map(sample).collect()
    }
}

/// The power of two that ends the bucket of a value, as in Tempo's `histogram_over_time`.
fn bucket(value: f64) -> f64 {
    const FRACTION_BITS: u32 = f64::MANTISSA_DIGITS - 1;
    if value <= 0. {
        return 0.;
    }
    let bits = value.to_bits();
    let (exponent, fraction) = (bits >> FRACTION_BITS, bits & ((1 << FRACTION_BITS) - 1));
    match (exponent, fraction) {
        (0, _) => f64::from_bits(fraction.next_power_of_two()),
        (_, 0) => value,
        _ => f64::from_bits((exponent + 1) << FRACTION_BITS),
    }
}

/// The quantile of sorted values, between the two closest ones as in PromQL.
fn quantile(sorted: &[f64], q: f64) -> f64 {
    let rank = q * (sorted.len() - 1) as f64;
    let (lower, upper) = (sorted[rank.floor() as usize], sorted[rank.ceil() as usize]);
    let weight = rank.fract();
    if weight == 0. {
        return lower;
    }
    lower * (1. - weight) + upper * weight
}
