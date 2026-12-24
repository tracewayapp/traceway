//! The read side of Grafana Loki's HTTP API over one project's logs.

use axum::{
    Router,
    extract::{Path, State},
    http::HeaderMap,
    middleware::{from_fn, map_response},
    routing::get,
};

use super::*;
use crate::{
    account::Project,
    http::extract::text,
    query::{
        params::{self, Form},
        protocol::{basic_auth, loki_errors, read, reads},
        units::duration_text,
    },
};

const DEFAULT_METADATA_RANGE: i64 = 6 * 3_600_000_000_000;
const DEFAULT_QUERY_RANGE: i64 = 3_600_000_000_000;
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

type Answer = Result<Json<Value>>;

fn success(data: Value) -> Answer {
    Ok(Json(json!({"status": "success", "data": data})))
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

fn patterns() -> Answer {
    success(json!([]))
}

fn volume() -> Answer {
    no_volume("vector")
}

fn volume_range() -> Answer {
    no_volume("matrix")
}

fn no_volume(kind: &str) -> Answer {
    success(
        json!({"resultType": kind, "result": [], "stats": {"summary": {
            "bytesProcessedPerSecond": 0, "linesProcessedPerSecond": 0, "totalBytesProcessed": 0,
            "totalLinesProcessed": 0, "execTime": 0, "totalEntriesReturned": 0,
        }}}),
    )
}

fn time(form: &Form, key: &str, fallback: i64) -> Result<i64> {
    match form.get(key) {
        "" => Ok(fallback),
        raw => nanos(raw).map_err(|e| err(400, &format!("invalid {key}: {}", e.message()))),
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

/// The query, and whether it is a log query rather than a metric query.
fn parsed(form: &Form) -> Result<(&str, bool)> {
    let query = form.get("query");
    if query.trim().is_empty() {
        return Err(err(400, "query parameter is required"));
    }
    Ok((query, syntax::check(query)?))
}

/// What failed, in the terms of a query API: a client only ever sees that its query was wrong, that
/// it took too long or that the logs could not be read.
fn explained(until: Instant) -> impl Fn(Error) -> Error {
    move |e| {
        let e = e.or_overdue(until, err(504, TIMED_OUT));
        match e.status() {
            422 => err(400, &e.message()),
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
) -> Answer {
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
    let (query, log) = parsed(&form)?;
    let db = app.view(Some(until)).map_err(explained(until))?;
    let started = Instant::now();
    let mut stats = Stats::default();
    if log {
        let limit = match form.get("limit") {
            "" => DEFAULT_LIMIT,
            raw => match raw.parse::<i64>() {
                Ok(n) if n > 0 => n as usize,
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
        let forward = match form.get("direction").to_lowercase().as_str() {
            "" | "backward" => false,
            "forward" => true,
            _ => {
                return Err(err(
                    400,
                    &format!(
                        "invalid direction {:?}: must be forward or backward",
                        form.get("direction")
                    ),
                ));
            }
        };
        let interval = duration(&form, "interval")?.unwrap_or(0);
        let request = LogRequest {
            query,
            start,
            end,
            limit,
            forward,
            interval,
        };
        let entries = crate::monitoring::spanned("logql log query", &[], || {
            run_logs(&db, &project.id, &request, &mut stats)
        })
        .map_err(explained(until))?;
        let returned = entries.len();
        // Grafana asks for the labels of a line by their kind.
        let categorize = text(&headers, "x-loki-response-encoding-flags")
            .split(',')
            .any(|flag| flag.trim() == "categorize-labels");
        let mut data = json!({
            "resultType": "streams",
            "result": streams(entries, categorize),
            "stats": stats.summary(started, returned),
        });
        if categorize {
            data["encodingFlags"] = json!(["categorize-labels"]);
        }
        return success(data);
    }
    let step = match form.get("step") {
        "" => (range / 250 / 1_000_000_000 * 1_000_000_000).max(1_000_000_000),
        raw => params::duration(raw)
            .map_err(|e| err(400, &format!("invalid step: {}", e.message())))?,
    };
    if step <= 0 {
        return Err(err(
            400,
            "zero or negative query resolution step widths are not accepted. Try a positive integer",
        ));
    }
    if step < MS {
        return Err(err(400, "the query resolution step must be at least 1ms"));
    }
    metric(&db, &project, query, start, end, step, started, &mut stats).map_err(explained(until))
}

fn query(State(app): State<Arc<App>>, project: Project, form: Form) -> Answer {
    let until = Instant::now() + TIMEOUT;
    let now = Utc::now().timestamp_nanos_opt().unwrap_or(i64::MAX);
    let at = time(&form, "time", now)?;
    let (query, log) = parsed(&form)?;
    if log {
        return Err(err(
            400,
            "log queries are not supported as an instant query type, please change your query to a range query type",
        ));
    }
    let db = app.view(Some(until)).map_err(explained(until))?;
    let mut stats = Stats::default();
    metric(&db, &project, query, at, at, 0, Instant::now(), &mut stats).map_err(explained(until))
}

#[allow(clippy::too_many_arguments)]
fn metric(
    db: &telemetry::Connection,
    project: &Project,
    query: &str,
    start: i64,
    end: i64,
    step: i64,
    started: Instant,
    stats: &mut Stats,
) -> Answer {
    let instant = step == 0;
    if !instant && end.saturating_sub(start) > MAX_RANGE {
        return Err(err(400, "invalid LogQL time range or step"));
    }
    let (start, end) = (start.div_euclid(MS), end.div_euclid(MS));
    let w = Window {
        instant,
        lookback: 1,
        timeout: TIMEOUT,
        start: if instant { end } else { start },
        end,
        step: if instant { 1 } else { step / MS },
    };
    let _span = crate::monitoring::span("logql metric query");
    if let Ok(m) = parse_metric(query, false) {
        crate::monitoring::attr("query", &format!("EVAL {}", m.promql()));
    }
    let (data, ty) = evaluate(db, &project.id, query, &w, &Query::new(), false, stats)?;
    let returned = if ty == parser::value::ValueType::Scalar {
        0
    } else {
        data.len()
    };
    let summary = stats.summary(started, returned);
    let data = if instant && ty == parser::value::ValueType::Scalar {
        let v = data.values().flatten().next().map_or(f64::NAN, |p| p.1);
        json!({"resultType":"scalar","result":sample(end,v),"stats":summary})
    } else if instant {
        let result: Vec<_> = data
            .into_iter()
            .filter_map(|(labels, values)| {
                values
                    .first()
                    .map(|p| json!({"metric":labels,"value":sample(end,p.1)}))
            })
            .collect();
        json!({"resultType":"vector","result":result,"stats":summary})
    } else {
        let mut data: Vec<_> = data.into_iter().collect();
        data.sort_by(|a, b| a.0.cmp(&b.0));
        let result: Vec<_> = data
            .into_iter()
            .map(|(labels, values)| {
                json!({"metric":labels,"values":values.into_iter().map(|(t,v)|sample(t,v)).collect::<Vec<_>>()})
            })
            .collect();
        json!({"resultType":"matrix","result":result,"stats":summary})
    };
    success(data)
}

/// The selectors a metadata request sends in any of `names`. A blank one selects nothing.
fn selectors(form: &Form, names: &[&str]) -> Result<Vec<VectorSelector>> {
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
        let read = || {
            if !syntax::check_selector(text)? {
                return Ok(None);
            }
            let (select, _) = split_selector(text.trim())?;
            selector(select).map(Some)
        };
        let read: Result<_> = read();
        selectors.extend(read.map_err(|e| err(400, &format!("invalid {name}: {}", e.message())))?);
    }
    Ok(selectors)
}

/// Reads what the logs of the request's range and selectors look like.
fn describe<T>(
    app: &App,
    project: &Project,
    form: &Form,
    names: &[&str],
    read: impl FnOnce(&Metadata, &telemetry::Connection) -> Result<T>,
) -> Result<T> {
    let until = Instant::now() + TIMEOUT;
    let (start, end) = bounds(form, DEFAULT_METADATA_RANGE)?;
    let metadata = Metadata {
        selectors: selectors(form, names)?,
        start: start.max(end.saturating_sub(MAX_RANGE)),
        end,
        id: &project.id,
    };
    app.view(Some(until))
        .and_then(|db| read(&metadata, &db))
        .map_err(explained(until))
}

fn series(State(app): State<Arc<App>>, project: Project, form: Form) -> Answer {
    let names = ["match[]", "match"];
    let found = describe(&app, &project, &form, &names, |logs, db| logs.streams(db))?;
    success(json!(found))
}

fn labels(State(app): State<Arc<App>>, project: Project, form: Form) -> Answer {
    let found = describe(&app, &project, &form, &["query"], |logs, db| {
        logs.labels(db)
    })?;
    success(json!(found))
}

fn label_values(
    State(app): State<Arc<App>>,
    project: Project,
    Path((_, name)): Path<(String, String)>,
    form: Form,
) -> Answer {
    let found = describe(&app, &project, &form, &["query"], |logs, db| {
        logs.values(db, &name)
    })?;
    success(json!(found))
}

fn detected_fields(State(app): State<Arc<App>>, project: Project, form: Form) -> Answer {
    describe(&app, &project, &form, &["query"], |logs, db| {
        logs.fields(db)
    })
    .map(Json)
}

fn stats(State(app): State<Arc<App>>, project: Project, form: Form) -> Answer {
    describe(&app, &project, &form, &["query"], |logs, db| logs.stats(db)).map(Json)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn loki_times() {
        assert_eq!(nanos("1.5").unwrap(), 1_500_000_000);
        assert_eq!(nanos("-1.5").unwrap(), -1_500_000_000);
        assert_eq!(
            nanos("1700000000.123456789").unwrap(),
            1_700_000_000_123_456_789
        );
        assert_eq!(nanos("-1700000000").unwrap(), -1_700_000_000_000_000_000);
        assert_eq!(nanos("+1700000000").unwrap(), 1_700_000_000_000_000_000);
        assert_eq!(nanos("17000000001").unwrap(), 17_000_000_001);
        assert!(nanos("1.1234567891").is_err());
        assert!(nanos("1.").is_err());
        assert_eq!(
            nanos("2024-01-01T00:00:00.000000001Z").unwrap(),
            1_704_067_200_000_000_001
        );
    }
}
