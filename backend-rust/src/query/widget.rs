//! The query sources of dashboard widgets.

use std::{
    collections::BTreeMap,
    time::{Duration, Instant},
};

use chrono::{DateTime, TimeDelta, Utc};
use promql_parser::parser::{Expr, value::ValueType};
use serde::Serialize;
use serde_json::Value;
use uuid::Uuid;

use super::{
    Labels, Registry, TIMED_OUT, Window, display_labels,
    engine::{self, Source},
    loki,
    promql::text,
    trace,
    variables::parse_dashboard,
};
use crate::{
    db::telemetry::Connection,
    error::{Error, Result, err, internal, validation},
    monitoring,
    query::TagFilters,
    time::{display_date, timestamp},
};

/// Series a query answers with.
pub const MAX_GROUPS: usize = 200;
const MINUTE: i64 = 60_000;

/// What a widget shows of its query. The times are in milliseconds.
pub struct Widget<'a> {
    pub from: i64,
    pub to: i64,
    /// Between two points of a chart.
    pub minutes: i64,
    /// One value for each series instead of a chart.
    pub instant: bool,
    pub log: bool,
    pub filters: &'a TagFilters,
    pub registry: &'a Registry,
    /// Whether the viewer may not see the query, as on a shared dashboard.
    pub hidden: bool,
    pub timeout: Duration,
}

impl Widget<'_> {
    fn step(&self) -> i64 {
        self.minutes * MINUTE
    }

    /// The times the query is evaluated at.
    fn window(&self) -> Window {
        let step = self.step();
        let start = if self.instant {
            self.to
        } else if self.log {
            // A log sample looks back, so the last one is at the end of the range: the latest logs
            // show before the next aligned time.
            self.to - (self.to - self.from) / step * step
        } else {
            self.from.div_euclid(step) * step
        };
        Window {
            instant: self.instant,
            lookback: 5 * MINUTE,
            timeout: self.timeout,
            start,
            end: self.to,
            step,
        }
    }
}

/// Runs the PromQL or LogQL query of a widget.
pub fn widget(db: &Connection, project: &str, query: &str, options: Widget<'_>) -> Result<Value> {
    let (language, read): (_, fn(_, _, _, &_) -> _) = if options.log {
        ("LogQL", logql)
    } else {
        ("PromQL", promql)
    };
    let series = read(db, project, query, &options).map_err(|e| prefixed(language, e))?;
    let name = if options.hidden { language } else { query };
    let step = (options.log && !options.instant).then(|| options.step());
    chart(series, step, options.hidden, name)
}

/// Says which language a refused query is in.
fn prefixed(language: &str, e: Error) -> Error {
    match e.status() {
        400 | 422 => validation(&format!("{language}: {}", e.message())),
        _ => e,
    }
}

type Points = Vec<(i64, f64)>;

fn promql(
    db: &Connection,
    project: &str,
    query: &str,
    widget: &Widget<'_>,
) -> Result<Vec<(Labels, Points)>> {
    let expr = parse_dashboard(query, widget.step(), widget.to - widget.from)?;
    check_charted(&expr)?;
    let window = widget.window();
    window.check()?;
    monitoring::attr("query", &format!("EVAL {}", text(&expr, Expr::to_string)));
    let until = Instant::now() + widget.timeout;
    let source = Source::Metrics {
        db,
        project,
        registry: widget.registry,
        tags: widget.filters,
    };
    let found = engine::evaluate(&expr, source, &window)
        .map_err(|e| e.or_overdue(until, err(504, TIMED_OUT)))?;
    if !found.histograms.is_empty() {
        return Err(validation(
            "the query returns native histograms; reduce them to numbers, for example with histogram_quantile(0.95, sum(rate(metric[$__rate_interval])))",
        ));
    }
    Ok(found.series.into_iter().collect())
}

fn logql(
    db: &Connection,
    project: &str,
    query: &str,
    widget: &Widget<'_>,
) -> Result<Vec<(Labels, Points)>> {
    let range = widget.to - widget.from;
    if range * 1_000_000 > loki::MAX_RANGE {
        return Err(validation("the query range exceeds 721 hours"));
    }
    let interval = if widget.instant { range } else { widget.step() };
    let query = loki::parse_dashboard(query, interval, range)?;
    monitoring::attr("query", &format!("EVAL {}", query.expr));
    let until = Instant::now() + widget.timeout;
    let mut stats = loki::Stats::default();
    let window = widget.window();
    let series = loki::evaluate(db, project, &query, &window, widget.filters, &mut stats)
        .map_err(|e| e.or_overdue(until, err(504, loki::TIMED_OUT)))?;
    Ok(series.into_iter().collect())
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Chart<'a> {
    name: &'a str,
    unit: &'static str,
    series: BTreeMap<String, Vec<Point>>,
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    truncated_groups: bool,
}

#[derive(Serialize)]
struct Point {
    timestamp: String,
    value: f64,
}

/// The answer for a widget: only finite points, which JSON can hold, at most `MAX_GROUPS` series,
/// and times cut to multiples of `step` milliseconds. Of a hidden query the labels all series have
/// in common are left out, since they can come from its matchers.
fn chart(
    series: Vec<(Labels, Points)>,
    step: Option<i64>,
    hidden: bool,
    name: &str,
) -> Result<Value> {
    let mut named = BTreeMap::new();
    for (labels, points) in series {
        let points = points.into_iter().filter(|(_, value)| value.is_finite());
        let points = points.map(|(time, value)| {
            let time = step.map_or(time, |step| time / step * step);
            Ok(Point {
                timestamp: display_date(timestamp(time)?),
                value,
            })
        });
        let points: Vec<_> = points.collect::<Result<_>>()?;
        if !points.is_empty() {
            named.insert(series_name(&labels), (labels, points));
        }
    }
    let truncated_groups = named.len() > MAX_GROUPS;
    let shown: Vec<_> = named.into_values().take(MAX_GROUPS).collect();
    let mut common = Labels::new();
    if hidden && let Some((first, _)) = shown.first() {
        common = first.clone();
        for (labels, _) in &shown {
            common.retain(|name, value| labels.get(name) == Some(value));
        }
    }
    let series = shown.into_iter().map(|(mut labels, points)| {
        labels.retain(|name, _| !common.contains_key(name));
        (series_name(&labels), points)
    });
    let chart = Chart {
        name,
        unit: "",
        series: series.collect(),
        truncated_groups,
    };
    serde_json::to_value(chart).map_err(internal)
}

fn series_name(labels: &Labels) -> String {
    if labels.is_empty() {
        "__all__".into()
    } else {
        display_labels(labels)
    }
}

/// Checks the PromQL query of a widget before it is saved.
pub fn validate_widget(query: &str) -> Result<()> {
    if query.trim().is_empty() {
        return Err(validation("a PromQL source needs a query"));
    }
    let checked = parse_dashboard(query, MINUTE, 60 * MINUTE).and_then(|expr| check_charted(&expr));
    checked.map_err(|e| prefixed("PromQL", e))
}

fn check_charted(expr: &Expr) -> Result<()> {
    match expr.value_type() {
        ValueType::Matrix => Err(validation(
            "the query returns a range vector; a widget needs a number per series, for example rate(metric[5m]) instead of metric[5m]",
        )),
        ValueType::String => Err(validation(
            "the query returns a string; a widget needs a number per series",
        )),
        _ => Ok(()),
    }
}

/// Whether a TraceQL query is a metrics query, or why it does not parse.
pub fn traceql_metrics(query: &str) -> std::result::Result<bool, String> {
    trace::parse(query)
        .map(|query| query.metrics.is_some())
        .map_err(|e| e.message().to_owned())
}

/// Checks the TraceQL query of a widget before it is saved.
pub fn validate_traceql_widget(query: &str) -> Result<()> {
    parse_traceql(query).map(|_| ())
}

fn parse_traceql(query: &str) -> Result<trace::Query> {
    if query.trim().is_empty() {
        return Err(validation("a TraceQL source needs a query"));
    }
    let query = trace::parse(query).map_err(|e| prefixed("TraceQL", e))?;
    if query.metrics.is_none() {
        return Err(validation(
            "TraceQL: a widget needs a metrics query, such as { } | rate() by (resource.service.name)",
        ));
    }
    Ok(query)
}

/// Runs the TraceQL query of a widget between the exact times. The filters limit which spans of a
/// trace count.
pub fn traceql_widget(
    db: &Connection,
    project: &str,
    query: &str,
    (from, to): (DateTime<Utc>, DateTime<Utc>),
    options: Widget<'_>,
) -> Result<Value> {
    let mut parsed = parse_traceql(query)?;
    parsed.tags = options.filters.clone();
    let range = to - from;
    if range > trace::MAX_RANGE {
        return Err(validation("TraceQL: the query range exceeds 721 hours"));
    }
    let mut request = trace::MetricsRequest {
        project: Uuid::parse_str(project).map_err(internal)?,
        query: &parsed,
        start: from,
        end: to,
        step: TimeDelta::zero(),
    };
    if !options.instant {
        request.step = TimeDelta::minutes(options.minutes);
        // A sample looks back, so the last one is at the end of the range, as with logs.
        let steps = range.num_milliseconds() / options.step();
        request.start = to - request.step * steps as i32;
    }
    let result =
        trace::evaluate(db, options.timeout, &request).map_err(|e| prefixed("TraceQL", e))?;
    let series = result.iter().filter_map(|series| {
        let samples = if options.instant {
            &series.samples[series.samples.len().checked_sub(1)?..]
        } else {
            &series.samples[..]
        };
        let points = samples
            .iter()
            .map(|sample| (sample.time.timestamp_millis(), sample.value));
        let labels = series.labels().collect();
        Some((labels, points.collect()))
    });
    let step = (!options.instant).then(|| options.step());
    let name = if options.hidden { "TraceQL" } else { query };
    chart(series.collect(), step, options.hidden, name)
}
