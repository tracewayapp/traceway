//! What charts ask for: series of metric points, of distributions and of query expressions.

mod distributions;
mod points;

use std::{
    collections::{BTreeMap, HashMap},
    time::{Duration, Instant},
};

use axum::http::StatusCode;
use chrono::{DateTime, TimeDelta, Utc};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use crate::{
    app::App,
    client_metrics,
    db::telemetry,
    error::{Error, Result, err, invalid, validation},
    json,
    models::metric::{Aggregation, Point, Registry},
    monitoring,
    query::{self, MAX_GROUPS},
    repositories::transactional::{metric_registry, projects},
};

const MAX_FILTERS: usize = 20;
const MAX_QUERIES: usize = 50;
const MAX_POINTS: i64 = 2000;
/// The longest interval of a chart in minutes, a leap year.
const MAX_INTERVAL: i64 = 366 * 24 * 60;
const TIMEOUT: Duration = Duration::from_secs(30);

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Request {
    queries: Vec<Source>,
    from: DateTime<Utc>,
    to: DateTime<Utc>,
    #[serde(default)]
    interval_minutes: i64,
    /// One value for each series instead of a chart.
    #[serde(default)]
    whole_range: bool,
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Source {
    /// The language of `query`. A source without one names a metric.
    r#type: String,
    query: String,
    instant: bool,
    pub name: String,
    pub aggregation: String,
    pub threshold: Option<f64>,
    pub group_by: String,
    #[serde(deserialize_with = "crate::json::or_default")]
    pub tag_filters: HashMap<String, String>,
}

const AGGREGATIONS: [(&str, Aggregation); 13] = [
    ("avg", Aggregation::Avg),
    ("min", Aggregation::Min),
    ("max", Aggregation::Max),
    ("sum", Aggregation::Sum),
    ("count", Aggregation::Count),
    ("last", Aggregation::Last),
    ("rate", Aggregation::Rate),
    ("p50", Aggregation::Percentile),
    ("p75", Aggregation::Percentile),
    ("p90", Aggregation::Percentile),
    ("p95", Aggregation::Percentile),
    ("p99", Aggregation::Percentile),
    ("good_ratio", Aggregation::GoodRatio),
];

impl Source {
    fn aggregation(&self) -> Result<Aggregation> {
        if self.aggregation.is_empty() {
            return Ok(Aggregation::Avg);
        }
        let known = AGGREGATIONS
            .iter()
            .find(|(name, _)| *name == self.aggregation);
        known.map(|(_, aggregation)| *aggregation).ok_or_else(|| {
            let names = AGGREGATIONS.map(|(name, _)| name).join(", ");
            let unknown = &self.aggregation;
            validation(&format!(
                "unknown aggregation {unknown:?}; use one of {names}"
            ))
        })
    }

    fn span(&self) -> String {
        let mut span = format!("query metric: {} agg=", self.name);
        span += match self.aggregation.as_str() {
            "" => "avg",
            aggregation => aggregation,
        };
        if !self.group_by.is_empty() {
            span += &format!(" group={}", self.group_by);
        }
        if !self.tag_filters.is_empty() {
            span += &format!(" filters={}", self.tag_filters.len());
        }
        span
    }
}

impl Request {
    /// The minutes between two points of an answer: what is asked for, as long as no series gets
    /// more than `MAX_POINTS`.
    fn interval(&self) -> Result<i64> {
        let seconds = (self.to - self.from).num_seconds();
        let asked = if self.whole_range {
            (seconds / 60 + 1).min(MAX_INTERVAL)
        } else {
            self.interval_minutes
        };
        if asked > MAX_INTERVAL {
            let message = format!("intervalMinutes must be at most {MAX_INTERVAL}");
            return Err(validation(&message));
        }
        let chosen = match seconds / 3600 {
            _ if asked > 0 => asked,
            0..2 => 1,
            2..12 => 5,
            12..48 => 15,
            48..168 => 60,
            _ => 240,
        };
        // A range that starts inside an interval has one point more.
        let longest = 60 * (MAX_POINTS - 1);
        Ok(chosen.max((seconds + longest - 1) / longest))
    }
}

/// What all sources of a request are read with.
pub struct Reader<'a> {
    pub db: &'a telemetry::Connection,
    pub project: &'a str,
    pub from: DateTime<Utc>,
    pub to: DateTime<Utc>,
    /// In minutes.
    pub interval: i64,
    pub whole_range: bool,
    pub deadline: Instant,
}

impl Reader<'_> {
    pub fn check_time(&self) -> Result<()> {
        if Instant::now() > self.deadline {
            return Err(too_slow());
        }
        Ok(())
    }

    /// Names a failure that came after the deadline by its cause.
    pub fn overdue(&self, error: Error) -> Error {
        error.or_overdue(self.deadline, too_slow())
    }
}

fn too_slow() -> Error {
    let message = "metric query timed out after 30s; narrow the time range or send fewer queries";
    err(504, message)
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Series {
    pub name: String,
    pub unit: String,
    pub series: BTreeMap<String, Vec<Point>>,
    /// Whether there are more than `MAX_GROUPS` of them.
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub truncated_groups: bool,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Answer {
    results: Vec<Found>,
    interval_minutes: i64,
}

#[derive(Serialize)]
#[serde(untagged)]
enum Found {
    Metric(Series),
    /// What a query expression evaluates to.
    Expression(Value),
}

/// Answers a request for the server itself. A shared dashboard is `hidden`: whoever looks at it is
/// not told why a stored query was refused, except for a metric that is not a distribution.
pub fn execute(app: &App, project: &str, request: &Value, hidden: bool) -> Result<Value> {
    let request = json::object::<Request>(request)
        .map_err(|error| err(400, &format!("Invalid request body: {error}")));
    let answer = request.and_then(|request| answer(app, project, &request, hidden));
    answer.map(|answer| json!(answer)).map_err(|e| {
        let refused = hidden && e.status() == 422;
        if refused && !e.message().contains(points::NEEDS_DISTRIBUTION) {
            validation("This widget's query could not be evaluated.")
        } else {
            e
        }
    })
}

/// Refuses a range that is reversed or longer than two years.
pub fn validate(from: DateTime<Utc>, to: DateTime<Utc>) -> Result<()> {
    if to < from {
        return Err(validation("to must not be before from"));
    }
    if to - from > TimeDelta::days(731) {
        return Err(validation("the time range must be at most 731 days"));
    }
    Ok(())
}

pub fn check_filters(count: usize) -> Result<()> {
    if count > MAX_FILTERS {
        let message = format!("a maximum of {MAX_FILTERS} tag filters can be applied per query");
        return Err(validation(&message));
    }
    Ok(())
}

pub fn answer(app: &App, project: &str, request: &Request, hidden: bool) -> Result<Answer> {
    let deadline = Instant::now() + TIMEOUT;
    if request.queries.is_empty() {
        return Err(invalid());
    }
    if request.queries.len() > MAX_QUERIES {
        let message = format!("a maximum of {MAX_QUERIES} queries can be requested at once");
        return Err(validation(&message));
    }
    validate(request.from, request.to)?;
    let interval = request.interval()?;
    let registry = metric_registry::list(&*app.read()?, project)?;
    let sources = Sources {
        registry: &registry,
        client: reads_unregistered(app, project, request, &registry)?,
        hidden,
        reader: Reader {
            db: &*app.view(Some(deadline))?,
            project,
            from: request.from,
            to: request.to,
            interval,
            whole_range: request.whole_range,
            deadline,
        },
    };
    let results = request.queries.iter().map(|source| sources.read(source));
    Ok(Answer {
        results: results.collect::<Result<_>>()?,
        interval_minutes: interval,
    })
}

/// Whether a client's distributions may be registered as something else. The release before
/// distributions registered them as gauges, and only the next client that reports one corrects it.
fn reads_unregistered(
    app: &App,
    project: &str,
    request: &Request,
    registry: &Registry,
) -> Result<bool> {
    let outdated = |source: &Source| {
        let registered = registry.get(&source.name);
        client_metrics::distribution(&source.name)
            && registered.is_some_and(|(kind, _)| kind != "histogram")
    };
    if !request.queries.iter().any(outdated) {
        return Ok(false);
    }
    Ok(projects::is_client(&*app.read()?, project)?)
}

struct Sources<'a> {
    reader: Reader<'a>,
    registry: &'a Registry,
    client: bool,
    hidden: bool,
}

impl Sources<'_> {
    fn read(&self, source: &Source) -> Result<Found> {
        self.reader.check_time()?;
        check_filters(source.tag_filters.len())?;
        if matches!(source.r#type.as_str(), "promql" | "logql" | "traceql") {
            return self.expression(source).map(Found::Expression);
        }
        if source.name.is_empty() {
            return Err(validation("every query needs a metric name"));
        }
        let _reading = monitoring::span(&source.span());
        let aggregation = source.aggregation()?;
        let registered = self.registry.get(&source.name);
        let (kind, unit) = registered.cloned().unwrap_or_default();
        let listed = client_metrics::distribution(&source.name);
        // A dashboard is installed before its data: a percentile of a metric that nothing has
        // reported yet is an empty chart.
        let percentile = matches!(
            aggregation,
            Aggregation::Percentile | Aggregation::GoodRatio
        );
        let is_distribution = kind == "histogram"
            || listed && (self.client || registered.is_none())
            || percentile && registered.is_none();
        let series = if is_distribution {
            distributions::read(&self.reader, source, aggregation, unit)
        } else {
            points::read(&self.reader, source, aggregation, unit)
        };
        series
            .map(Found::Metric)
            .map_err(|e| self.reader.overdue(e))
    }

    fn expression(&self, source: &Source) -> Result<Value> {
        let _reading = monitoring::span(&format!("query {}", source.r#type));
        let reader = &self.reader;
        let is_trace = source.r#type == "traceql";
        let options = query::Widget {
            from: reader.from.timestamp_millis(),
            to: reader.to.timestamp_millis(),
            minutes: reader.interval,
            instant: reader.whole_range || is_trace && source.instant,
            hidden: self.hidden,
            log: source.r#type == "logql",
            filters: &source.tag_filters,
            registry: self.registry,
            timeout: reader.deadline.saturating_duration_since(Instant::now()),
        };
        let (db, project, query) = (reader.db, reader.project, &source.query);
        if is_trace {
            let range = (reader.from, reader.to);
            return query::traceql_widget(db, project, query, range, options);
        }
        query::widget(db, project, query, options).map_err(|e| match e.status() {
            503 => e.with_status(StatusCode::GATEWAY_TIMEOUT),
            _ => e,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn no_series_gets_more_points_than_a_chart_shows() {
        let interval = |hours: i64, minutes: i64| {
            let request = Request {
                queries: Vec::new(),
                from: DateTime::UNIX_EPOCH,
                to: DateTime::UNIX_EPOCH + chrono::TimeDelta::hours(hours),
                interval_minutes: minutes,
                whole_range: false,
            };
            request.interval().map_err(|e| e.status())
        };
        assert_eq!(interval(1, 0), Ok(1));
        assert_eq!(interval(24, 0), Ok(15));
        assert_eq!(interval(24 * 7, 0), Ok(240));
        assert_eq!(interval(100, 1), Ok(4));
        assert_eq!(interval(1, MAX_INTERVAL + 1), Err(422));
    }
}
