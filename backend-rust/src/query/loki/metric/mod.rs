//! Runs metric queries: makes series of the range aggregations and lets the PromQL engine evaluate
//! what stands around them.

use std::{ops::ControlFlow, time::Instant};

use indexmap::IndexMap;
use promql_parser::label::MatchOp;

use super::{
    ast::{Grouping, LogQuery, MetricQuery, RangeAggregation, RangeFunction, placeholder},
    hints::Hints,
    limits::{MAX_BYTES, MAX_POINTS, MAX_RANGE, MAX_SERIES, MAX_STEPS, Stats, TIMED_OUT},
    line::{ERROR, ERROR_DETAILS, Kind, Line, UNKNOWN_SERVICE},
    pipeline::Pipeline,
    plan::{Condition, Field, Plan},
    read::{Count, Order, Reader, Scan},
    windows,
};
use crate::{
    error::{Error, Result, err},
    query::TagFilters,
    query::{
        Labels, Series, Window,
        engine::{self, Source},
    },
    telemetry::Connection,
};

const MILLISECOND: i64 = 1_000_000;
/// The most labels SQL groups by.
const MAX_KEYS: usize = 8;

/// The samples of each series, in nanoseconds.
type Samples = IndexMap<Labels, Vec<(i64, f64)>>;

/// Evaluates the query over the logs that have every tag of `tags`, a filter of the dashboard.
pub fn evaluate(
    db: &Connection,
    project: &str,
    query: &MetricQuery,
    window: &Window,
    tags: &TagFilters,
    stats: &mut Stats,
) -> Result<Series> {
    Evaluator::new(db, project, query, window, tags, stats)?.run(query, window)
}

struct Evaluator<'a> {
    reader: Reader<'a>,
    tags: &'a TagFilters,
    /// The evaluation times, in milliseconds.
    times: Vec<i64>,
    hints: Hints,
    stats: &'a mut Stats,
    points: usize,
    label_bytes: usize,
    /// Off in tests that compare with counting line by line.
    counts_in_sql: bool,
}

impl<'a> Evaluator<'a> {
    fn new(
        db: &'a Connection,
        project: &'a str,
        query: &MetricQuery,
        window: &Window,
        tags: &'a TagFilters,
        stats: &'a mut Stats,
    ) -> Result<Self> {
        let times = if window.instant {
            vec![window.end]
        } else {
            let range = window.end - window.start;
            if window.step < 1 || !(0..=MAX_RANGE / MILLISECOND).contains(&range) {
                return Err(err(400, "invalid LogQL time range or step"));
            }
            if range / window.step >= MAX_STEPS {
                return Err(err(
                    400,
                    &format!("exceeded maximum resolution of {MAX_STEPS} points per timeseries"),
                ));
            }
            let steps = 0..=range / window.step;
            steps.map(|i| window.start + i * window.step).collect()
        };
        Ok(Self {
            reader: Reader {
                db,
                project,
                until: Instant::now() + window.timeout,
            },
            tags,
            times,
            hints: Hints::of(&query.expr),
            stats,
            points: 0,
            label_bytes: 0,
            counts_in_sql: true,
        })
    }

    fn run(mut self, query: &MetricQuery, window: &Window) -> Result<Series> {
        let mut series = Series::new();
        for (index, range) in query.ranges.iter().enumerate() {
            for (mut labels, points) in self.range(index, range)? {
                labels.insert("__name__".into(), placeholder(index));
                series.insert(labels, points);
            }
        }
        // The series have a sample at each evaluation time, and one of the time before is no
        // substitute for a missing one.
        let window = Window {
            lookback: 1,
            start: self.times[0],
            step: if window.instant { 1 } else { window.step },
            timeout: self.reader.until.saturating_duration_since(Instant::now()),
            ..window.clone()
        };
        let found = engine::evaluate(&query.expr, Source::Logs(&series), &window).map_err(|e| {
            match e.status() {
                503 => err(504, TIMED_OUT),
                422 => err(400, e.message()),
                _ => e,
            }
        })?;
        let mut result = Series::new();
        for (mut labels, points) in found.series {
            labels.remove("__name__");
            result.entry(labels).or_default().extend(points);
        }
        Ok(result)
    }

    /// The series of one range aggregation.
    fn range(&mut self, index: usize, range: &RangeAggregation) -> Result<Series> {
        let before = |time: i64, back: i64| {
            let time = time.checked_mul(MILLISECOND)?.checked_sub(range.offset)?;
            time.checked_sub(back)
        };
        let bounds = (
            before(self.times[0], range.range),
            before(self.times[self.times.len() - 1], 0),
        );
        let (Some(after), Some(until)) = bounds else {
            return Err(err(
                400,
                "the log window is outside the nanosecond timestamp range",
            ));
        };
        let plan = self.plan(&range.query);
        plan.check_text_search(until - after)?;
        let counted = self.counted(index, range, &plan);
        let mut samples = match counted {
            Some((labels, fields)) => {
                let count = Count {
                    filter: &plan.filter,
                    origin: after,
                    until,
                    width: gcd(range.range, self.step()),
                    by: &fields,
                    limit: self.stats.left(),
                };
                self.count(range.function, &count, &labels)?
            }
            None => None,
        };
        if samples.is_none() {
            let scan = Scan {
                filter: &plan.filter,
                after,
                until,
                order: Order::Any,
                limit: Some(self.stats.left()),
            };
            samples = Some(self.read(index, range, &scan)?);
        }
        self.points_of(range, samples.unwrap_or_default())
    }

    /// The nanoseconds between two evaluation times, or 0 when there is only one.
    fn step(&self) -> i64 {
        match self.times[..] {
            [first, second, ..] => (second - first) * MILLISECOND,
            _ => 0,
        }
    }

    fn plan(&self, query: &LogQuery) -> Plan {
        let mut plan = Plan::new(query);
        for (key, value) in self.tags {
            if key == "server_name" && !value.is_empty() && value != UNKNOWN_SERVICE {
                plan.filter.conditions.push(Condition {
                    field: Field::Service,
                    values: vec![value.clone()],
                    negate: false,
                });
            } else {
                plan.exact = false;
            }
        }
        plan
    }

    /// The labels of the series and where SQL reads them, when it can count the lines of the
    /// windows. It counts whole buckets, so the windows must not have gaps between them.
    fn counted(
        &self,
        index: usize,
        range: &RangeAggregation,
        plan: &Plan,
    ) -> Option<(Vec<String>, Vec<Field>)> {
        let labels = self.hints.sums.get(&index)?;
        let possible = self.counts_in_sql
            && plan.exact
            && range.function.counts_lines()
            && range.grouping.is_none()
            && labels.len() <= MAX_KEYS
            && self.step() <= range.range;
        let fields = labels.iter().map(|label| Field::of(label));
        possible.then_some(())?;
        Some((labels.clone(), fields.collect::<Option<_>>()?))
    }

    /// Counts the lines or their bytes in SQL. There are no samples when it finds too many groups.
    fn count(
        &mut self,
        function: RangeFunction,
        count: &Count<'_>,
        labels: &[String],
    ) -> Result<Option<Samples>> {
        let Some(groups) = self.reader.count(count)? else {
            return Ok(None);
        };
        let mut samples = Samples::new();
        for group in groups {
            self.stats.add(group.lines, group.bytes)?;
            let labels = labels.iter().cloned().zip(group.values);
            let labels = labels.filter(|(_, value)| !value.is_empty()).collect();
            let counted = if function.counts_bytes() {
                group.bytes
            } else {
                group.lines
            };
            self.add(&mut samples, labels, (group.at, counted as f64))?;
        }
        Ok(Some(samples))
    }

    /// Makes a sample of each line that passes the query.
    fn read(&mut self, index: usize, range: &RangeAggregation, scan: &Scan) -> Result<Samples> {
        let mut pipeline = Pipeline::new(&range.query.stages);
        let unwrapped = range.query.unwrapped();
        let step = self.step();
        let mut samples = Samples::new();
        let reader = Reader { ..self.reader };
        reader.scan(scan, |record| {
            self.stats.add(1, record.body.len())?;
            let between_windows =
                step > range.range && (record.at - scan.after - 1).rem_euclid(step) >= range.range;
            if between_windows || !record.has_tags(self.tags) {
                return Ok(ControlFlow::Continue(()));
            }
            let mut line = record.into_line();
            if !line.fits(&range.query.selector) || !pipeline.run(&mut line)? {
                return Ok(ControlFlow::Continue(()));
            }
            if line.failed() {
                return Err(failure(&line));
            }
            let value = if let Some(label) = unwrapped {
                line.labels.remove(label);
                line.value
            } else if range.function.counts_bytes() {
                line.body.len() as f64
            } else {
                1.
            };
            let labels = self.labels(index, range, &line);
            self.add(&mut samples, labels, (line.at, value))?;
            Ok(ControlFlow::Continue(()))
        })?;
        Ok(samples)
    }

    /// The labels of the series a line belongs to.
    fn labels(&self, index: usize, range: &RangeAggregation, line: &Line) -> Labels {
        let shown = |name: &str, kind| kind != Kind::Metadata || self.hints.named.contains(name);
        match &range.grouping {
            _ if range.function == RangeFunction::Absent => Labels::new(),
            Some(Grouping::By(names)) => line.labels(|name, _| contains(names, name)),
            Some(Grouping::Without(names)) => {
                line.labels(|name, kind| shown(name, kind) && !contains(names, name))
            }
            None => match self.hints.sums.get(&index) {
                Some(names) if range.function.is_additive() => {
                    line.labels(|name, _| contains(names, name))
                }
                _ => line.labels(shown),
            },
        }
    }

    fn add(&mut self, samples: &mut Samples, labels: Labels, sample: (i64, f64)) -> Result<()> {
        if let Some(samples) = samples.get_mut(&labels) {
            samples.push(sample);
            return Ok(());
        }
        if samples.len() >= MAX_SERIES {
            return Err(err(
                400,
                &format!(
                    "the range aggregation produces more than {MAX_SERIES} series; aggregate it with sum by (service_name)"
                ),
            ));
        }
        let bytes = labels.iter().map(|(k, v)| k.len() + v.len() + 2);
        self.label_bytes += bytes.sum::<usize>();
        if self.label_bytes > MAX_BYTES {
            return Err(err(
                400,
                "metric labels exceed the query budget; aggregate with sum by (service_name) or drop unused labels",
            ));
        }
        samples.insert(labels, vec![sample]);
        Ok(())
    }

    /// Evaluates the windows of each series.
    fn points_of(&mut self, range: &RangeAggregation, samples: Samples) -> Result<Series> {
        let (length, offset) = (range.range, range.offset);
        let mut series = Series::new();
        if range.function == RangeFunction::Absent {
            let mut at: Vec<i64> = samples.values().flatten().map(|sample| sample.0).collect();
            at.sort_unstable();
            let empty = windows::empty(length, offset, &self.times, &at);
            let points = empty.into_iter().map(|time| (time, 1.)).collect();
            self.keep(&mut series, equalities(&range.query), points)?;
            return Ok(series);
        }
        for (labels, mut samples) in samples {
            self.reader.check_time()?;
            samples.sort_by_key(|sample| sample.0);
            let points = windows::evaluate(range.function, length, offset, &self.times, &samples);
            self.keep(&mut series, labels, points)?;
        }
        Ok(series)
    }

    fn keep(&mut self, series: &mut Series, labels: Labels, points: Vec<(i64, f64)>) -> Result<()> {
        self.points += points.len();
        if self.points > MAX_POINTS {
            return Err(err(
                400,
                &format!(
                    "the range aggregations produce more than {MAX_POINTS} samples; shorten the range, raise the step or aggregate with sum by (...)"
                ),
            ));
        }
        if !points.is_empty() {
            series.insert(labels, points);
        }
        Ok(())
    }
}

fn contains(names: &[String], name: &str) -> bool {
    names.iter().any(|known| known == name)
}

/// The labels a selector gives one value, which is all that is known of lines that are not there.
fn equalities(query: &LogQuery) -> Labels {
    let matchers = query.selector.iter();
    matchers
        .filter(|m| m.op == MatchOp::Equal && !m.value.is_empty())
        .map(|m| (m.name.clone(), m.value.clone()))
        .collect()
}

/// A line some stage could not read fails the whole query, since leaving it out would make the
/// numbers wrong.
fn failure(line: &Line) -> Error {
    let details = match line.get(ERROR_DETAILS) {
        "" => String::new(),
        details => format!(" ({details})"),
    };
    let labels = line.labels_of(Kind::Stream);
    let labels: Vec<String> = labels.iter().map(|(k, v)| format!("{k}={v:?}")).collect();
    err(
        400,
        &format!(
            "pipeline error: '{}'{details} for series: '{{{}}}'. Use a label filter to skip this error, as in | {ERROR}=\"\"",
            line.get(ERROR),
            labels.join(", ")
        ),
    )
}

fn gcd(a: i64, b: i64) -> i64 {
    if b == 0 { a } else { gcd(b, a % b) }
}

#[cfg(all(test, not(any(feature = "duckdb", feature = "pgch"))))]
mod tests;
