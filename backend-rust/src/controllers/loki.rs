//! The read side of Grafana Loki's HTTP API over one project's logs.

use std::{collections::BTreeSet, sync::Arc, time::Instant};

use axum::{
    Json, Router,
    extract::{Path, State},
    http::HeaderMap,
    middleware::{from_fn, map_response},
    routing::get,
};

use chrono::Utc;
use promql_parser::parser::value::ValueType;
use serde::Serialize;
use serde_json::{Value, json};

use super::{
    query_params::{self as params, Form},
    query_protocol::{basic_auth, loki_errors, read, reads},
};
use crate::{
    app::App,
    db::telemetry::Connection,
    error::{Error, Result, err},
    middleware::extract::text,
    models::project::Project,
    monitoring,
    query::{
        Labels, Series, TagFilters, Window,
        loki::{
            ast::{LogQuery, MetricQuery},
            limits::{MAX_RANGE, Stats, Summary, TIMED_OUT, TIMEOUT},
            metadata::{Fields, IndexStats, Metadata},
            metric,
            parse::{Parsed, parse, parse_selector},
            read::Reader,
            streams::{self, Request, Stream},
        },
        sample,
        units::duration_text,
    },
};

const SECOND: i64 = 1_000_000_000;
const MILLISECOND: i64 = 1_000_000;
const DEFAULT_METADATA_RANGE: i64 = 6 * 3600 * SECOND;
const DEFAULT_QUERY_RANGE: i64 = 3600 * SECOND;
const MAX_SELECTORS: usize = 16;
const DEFAULT_LIMIT: usize = 100;
const MAX_LIMIT: usize = 5_000;

pub fn routes() -> Router<Arc<App>> {
    let api = |path: &str| format!("/api/loki/{{projectId}}/loki/api/v1/{path}");
    let router = Router::new()
        .route(&api("query"), reads!(query))
        .route(&api("query_range"), reads!(query_range))
        .route(&api("series"), reads!(series))
        .route(&api("labels"), reads!(labels))
        .route(&api("label"), get(read(labels)))
        .route(&api("label/{name}/values"), get(read(label_values)))
        .route(&api("index/stats"), reads!(stats))
        .route(&api("detected_fields"), get(read(detected_fields)))
        .route(&api("detected_labels"), get(read(detected_labels)))
        .route(&api("patterns"), get(read(patterns)))
        .route(&api("index/volume"), get(read(volume)))
        .route(&api("index/volume_range"), get(read(volume_range)))
        .route(&api("status/buildinfo"), get(read(build)));
    router
        .layer(from_fn(basic_auth))
        .layer(map_response(loki_errors))
}

/// How Loki wraps what it answers.
#[derive(Serialize)]
struct Success<T> {
    status: &'static str,
    data: T,
}

type Answer<T> = Result<Json<Success<T>>>;

fn success<T>(data: T) -> Answer<T> {
    let status = "success";
    Ok(Json(Success { status, data }))
}

/// The result of a query, by its kind.
#[derive(Serialize)]
#[serde(tag = "resultType", content = "result", rename_all = "lowercase")]
enum Found {
    Streams(Vec<Stream>),
    Scalar(Value),
    Vector(Vec<Value>),
    Matrix(Vec<Value>),
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Data {
    #[serde(flatten)]
    found: Found,
    stats: Summary,
    #[serde(skip_serializing_if = "Option::is_none")]
    encoding_flags: Option<[&'static str; 1]>,
}

fn build() -> Json<Value> {
    Json(json!({
        "branch": "", "buildDate": "", "buildUser": "", "goVersion": "",
        "revision": "traceway", "version": "3.4.0",
    }))
}

// Grafana's Logs Drilldown asks for these. Empty answers keep it working without them.

fn detected_labels() -> Json<Value> {
    Json(json!({"detectedLabels": []}))
}

fn patterns() -> Answer<[(); 0]> {
    success([])
}

fn volume() -> Answer<Data> {
    no_volume(Found::Vector(vec![]))
}

fn volume_range() -> Answer<Data> {
    no_volume(Found::Matrix(vec![]))
}

fn no_volume(found: Found) -> Answer<Data> {
    success(Data {
        found,
        stats: Default::default(),
        encoding_flags: None,
    })
}

fn time(form: &Form, key: &str, fallback: i64) -> Result<i64> {
    match form.get(key) {
        "" => Ok(fallback),
        raw => params::nanoseconds(raw)
            .map_err(|e| err(400, &format!("invalid {key}: {}", e.message()))),
    }
}

/// A duration that is not negative.
fn duration(form: &Form, key: &str) -> Result<Option<i64>> {
    match form.get(key) {
        "" => Ok(None),
        raw => match params::duration(raw) {
            Ok(duration) if duration >= 0 => Ok(Some(duration)),
            _ => Err(err(400, &format!("invalid {key}: {raw}"))),
        },
    }
}

fn bounds(form: &Form, default_range: i64) -> Result<(i64, i64)> {
    let now = Utc::now().timestamp_nanos_opt().unwrap_or(i64::MAX);
    let end = time(form, "end", now)?;
    let range = match form.get("start") {
        "" => duration(form, "since")?.unwrap_or(default_range),
        _ => default_range,
    };
    let start = time(form, "start", end.saturating_sub(range))?;
    if end < start {
        return Err(err(
            400,
            "the end timestamp must not be before the start time",
        ));
    }
    if start == i64::MIN {
        return Err(err(400, "start outside nanosecond range"));
    }
    Ok((start, end))
}

fn parsed(form: &Form) -> Result<Parsed> {
    let query = form.get("query");
    if query.trim().is_empty() {
        return Err(err(400, "query parameter is required"));
    }
    parse(query)
}

/// What failed, in the terms of a query API: a client only ever sees that its query was wrong, that
/// it took too long or that the logs could not be read.
fn explained(until: Instant) -> impl Fn(Error) -> Error {
    move |e| {
        let e = e.or_overdue(until, err(504, TIMED_OUT));
        match e.status() {
            422 => err(400, e.message()),
            503 => err(504, TIMED_OUT),
            _ => e,
        }
    }
}

fn query_range(
    State(app): State<Arc<App>>,
    project: Project,
    headers: HeaderMap,
    form: Form,
) -> Answer<Data> {
    let until = Instant::now() + TIMEOUT;
    let (start, end) = bounds(&form, DEFAULT_QUERY_RANGE)?;
    let range = end.saturating_sub(start);
    if range > MAX_RANGE {
        return Err(err(
            400,
            &format!(
                "the query time range exceeds the limit (query length: {}, limit: {})",
                duration_text(range),
                duration_text(MAX_RANGE)
            ),
        ));
    }
    match parsed(&form)? {
        Parsed::Log(query) => {
            let request = log_request(&form, start, end)?;
            // Grafana asks for the labels of a line by their kind.
            let categorize = text(&headers, "x-loki-response-encoding-flags")
                .split(',')
                .any(|flag| flag.trim() == "categorize-labels");
            app.view(Some(until))
                .and_then(|db| run_logs(&db, &project, &query, &request, categorize))
        }
        Parsed::Metric(query) => {
            let window = Window {
                instant: false,
                lookback: 1,
                timeout: TIMEOUT,
                start: start.div_euclid(MILLISECOND),
                end: end.div_euclid(MILLISECOND),
                step: step(&form, range)? / MILLISECOND,
            };
            app.view(Some(until))
                .and_then(|db| run_metric(&db, &project, &query, &window))
        }
    }
    .map_err(explained(until))
    .and_then(success)
}

fn query(State(app): State<Arc<App>>, project: Project, form: Form) -> Answer<Data> {
    let until = Instant::now() + TIMEOUT;
    let now = Utc::now().timestamp_nanos_opt().unwrap_or(i64::MAX);
    let at = time(&form, "time", now)?.div_euclid(MILLISECOND);
    let Parsed::Metric(query) = parsed(&form)? else {
        return Err(err(
            400,
            "log queries are not supported as an instant query type, please change your query to a range query type",
        ));
    };
    let window = Window {
        instant: true,
        lookback: 1,
        timeout: TIMEOUT,
        start: at,
        end: at,
        step: 1,
    };
    app.view(Some(until))
        .and_then(|db| run_metric(&db, &project, &query, &window))
        .map_err(explained(until))
        .and_then(success)
}

fn log_request(form: &Form, start: i64, end: i64) -> Result<Request> {
    let limit = match form.get("limit") {
        "" => DEFAULT_LIMIT,
        raw => match raw.parse::<usize>() {
            Ok(limit) if limit > 0 => limit,
            _ => return Err(err(400, "limit must be a positive number")),
        },
    };
    if limit > MAX_LIMIT {
        return Err(err(
            400,
            &format!(
                "max entries limit per query exceeded, limit > max_entries_limit_per_query ({limit} > {MAX_LIMIT})"
            ),
        ));
    }
    let direction = form.get("direction");
    let oldest_first = match direction.to_lowercase().as_str() {
        "" | "backward" => false,
        "forward" => true,
        _ => {
            return Err(err(
                400,
                &format!("invalid direction {direction:?}: must be forward or backward"),
            ));
        }
    };
    Ok(Request {
        start,
        end,
        limit,
        oldest_first,
        interval: duration(form, "interval")?.unwrap_or(0),
    })
}

/// The nanoseconds between two points. By default there are about 250 of them.
fn step(form: &Form, range: i64) -> Result<i64> {
    let step = match form.get("step") {
        "" => (range / 250 / SECOND).max(1) * SECOND,
        raw => params::duration(raw)
            .map_err(|e| err(400, &format!("invalid step: {}", e.message())))?,
    };
    match step {
        ..=0 => Err(err(
            400,
            "zero or negative query resolution step widths are not accepted. Try a positive integer",
        )),
        1..MILLISECOND => Err(err(400, "the query resolution step must be at least 1ms")),
        _ => Ok(step),
    }
}

fn run_logs(
    db: &Connection,
    project: &Project,
    query: &LogQuery,
    request: &Request,
    categorize: bool,
) -> Result<Data> {
    let started = Instant::now();
    let mut stats = Stats::default();
    let reader = reader(db, project);
    let lines = monitoring::spanned("logql log query", &[], || {
        streams::run(&reader, query, request, &mut stats)
    })?;
    let stats = stats.summary(started, lines.len());
    Ok(Data {
        found: Found::Streams(streams::streams(lines, categorize)),
        stats,
        encoding_flags: categorize.then_some(["categorize-labels"]),
    })
}

fn reader<'a>(db: &'a Connection, project: &'a Project) -> Reader<'a> {
    Reader {
        db,
        project: &project.id,
        until: Instant::now() + TIMEOUT,
    }
}

fn run_metric(
    db: &Connection,
    project: &Project,
    query: &MetricQuery,
    window: &Window,
) -> Result<Data> {
    let started = Instant::now();
    let mut stats = Stats::default();
    let _span = monitoring::span("logql metric query");
    monitoring::attr("query", &format!("EVAL {}", query.expr));
    let series = metric::evaluate(
        db,
        &project.id,
        query,
        window,
        &TagFilters::new(),
        &mut stats,
    )?;
    let is_scalar = query.expr.value_type() == ValueType::Scalar;
    let returned = if is_scalar { 0 } else { series.len() };
    Ok(Data {
        found: found(series, is_scalar, window),
        stats: stats.summary(started, returned),
        encoding_flags: None,
    })
}

fn found(series: Series, is_scalar: bool, window: &Window) -> Found {
    if !window.instant {
        let mut series: Vec<_> = series.into_iter().collect();
        series.sort_by(|a, b| a.0.cmp(&b.0));
        let series = series.into_iter().map(|(metric, points)| {
            let values: Vec<Value> = points.into_iter().map(|(t, v)| sample(t, v)).collect();
            json!({"metric": metric, "values": values})
        });
        return Found::Matrix(series.collect());
    }
    let mut last = series
        .into_iter()
        .filter_map(|(metric, points)| Some((metric, points.first()?.1)));
    if is_scalar {
        let value = last.next().map_or(f64::NAN, |(_, value)| value);
        return Found::Scalar(sample(window.end, value));
    }
    let vector =
        last.map(|(metric, value)| json!({"metric": metric, "value": sample(window.end, value)}));
    Found::Vector(vector.collect())
}

/// The selectors a metadata request sends in any of `names`, blank ones left out. Without any it is
/// about all lines.
fn selectors(form: &Form, names: &[&str]) -> Result<Vec<LogQuery>> {
    let sent = || {
        names
            .iter()
            .flat_map(|name| form.all(name).map(move |text| (*name, text)))
    };
    let count = sent().count();
    if count > MAX_SELECTORS {
        return Err(err(
            400,
            &format!("{count} selectors were sent; send at most {MAX_SELECTORS}"),
        ));
    }
    let mut selectors = vec![];
    for (name, text) in sent() {
        let read = parse_selector(text);
        selectors.extend(read.map_err(|e| err(400, &format!("invalid {name}: {}", e.message())))?);
    }
    if selectors.is_empty() {
        selectors.push(LogQuery::default());
    }
    Ok(selectors)
}

/// Reads what the logs of the request's range and selectors look like.
fn describe<T>(
    app: &App,
    project: &Project,
    form: &Form,
    names: &[&str],
    read: impl FnOnce(&Metadata) -> Result<T>,
) -> Result<T> {
    let until = Instant::now() + TIMEOUT;
    let (start, end) = bounds(form, DEFAULT_METADATA_RANGE)?;
    let start = start.max(end.saturating_sub(MAX_RANGE));
    let selectors = selectors(form, names)?;
    let describe = |db: &Connection| {
        read(&Metadata {
            reader: reader(db, project),
            selectors,
            start,
            end,
        })
    };
    app.view(Some(until))
        .and_then(|db| describe(&db))
        .map_err(explained(until))
}

fn series(State(app): State<Arc<App>>, project: Project, form: Form) -> Answer<BTreeSet<Labels>> {
    let names = ["match[]", "match"];
    success(describe(&app, &project, &form, &names, |logs| {
        logs.streams()
    })?)
}

fn labels(State(app): State<Arc<App>>, project: Project, form: Form) -> Answer<BTreeSet<String>> {
    let names = ["query"];
    success(describe(&app, &project, &form, &names, |logs| {
        logs.labels()
    })?)
}

fn label_values(
    State(app): State<Arc<App>>,
    project: Project,
    Path((_, name)): Path<(String, String)>,
    form: Form,
) -> Answer<BTreeSet<String>> {
    let found = describe(&app, &project, &form, &["query"], |logs| logs.values(&name))?;
    success(found)
}

fn detected_fields(
    State(app): State<Arc<App>>,
    project: Project,
    form: Form,
) -> Result<Json<Fields>> {
    describe(&app, &project, &form, &["query"], |logs| logs.fields()).map(Json)
}

fn stats(State(app): State<Arc<App>>, project: Project, form: Form) -> Result<Json<IndexStats>> {
    describe(&app, &project, &form, &["query"], |logs| logs.stats()).map(Json)
}
