//! The read side of Grafana Loki's HTTP API over one project's logs.
use super::*;

const DEFAULT_METADATA_RANGE: i64 = 6 * 3_600_000_000_000;
const DEFAULT_QUERY_RANGE: i64 = 3_600_000_000_000;
const MAX_SELECTORS: usize = 16;
const DEFAULT_LIMIT: usize = 100;
const MAX_LIMIT: usize = 5_000;

/// A duration as Go's time.Duration prints it.
pub(in crate::query) fn go_duration(ns: i64) -> String {
    if ns == 0 {
        return "0s".into();
    }
    let sign = if ns < 0 { "-" } else { "" };
    let u = ns.unsigned_abs();
    let fraction = |value: u64, digits: u32| {
        let scale = 10u64.pow(digits);
        let frac = format!("{:0width$}", value % scale, width = digits as usize);
        let frac = frac.trim_end_matches('0');
        if frac.is_empty() {
            format!("{}", value / scale)
        } else {
            format!("{}.{frac}", value / scale)
        }
    };
    if u < 1_000 {
        return format!("{sign}{u}ns");
    }
    if u < 1_000_000 {
        return format!("{sign}{}µs", fraction(u, 3));
    }
    if u < 1_000_000_000 {
        return format!("{sign}{}ms", fraction(u, 6));
    }
    let secs = u % 60_000_000_000;
    let minutes = u / 60_000_000_000;
    let mut out = format!("{}s", fraction(secs, 9));
    if minutes > 0 {
        out = format!("{}m{out}", minutes % 60);
        if minutes >= 60 {
            out = format!("{}h{out}", minutes / 60);
        }
    }
    format!("{sign}{out}")
}

/// Reads a duration as Prometheus clients send one: seconds, or 5m, in nanoseconds.
fn duration_ns(raw: &str) -> Result<i64> {
    if let Ok(f) = raw.parse::<f64>() {
        let ns = f * 1e9;
        if ns.is_nan() || ns >= i64::MAX as f64 || ns <= i64::MIN as f64 {
            return Err(err(
                400,
                &format!("cannot parse {raw:?} to a valid duration: it overflows int64"),
            ));
        }
        return Ok(ns as i64);
    }
    super::parse_duration(raw)
        .ok()
        .and_then(|d| i64::try_from(d.as_nanos()).ok())
        .ok_or_else(|| err(400, &format!("cannot parse {raw:?} to a valid duration")))
}

struct Form {
    values: params::Form,
    categorize: bool,
}
impl Form {
    fn get(&self, key: &str) -> &str {
        self.values.get(key)
    }
    fn time(&self, key: &str, fallback: i64) -> Result<i64> {
        match self.get(key) {
            "" => Ok(fallback),
            raw => nanos(raw).map_err(|e| err(400, &format!("invalid {key}: {}", e.message()))),
        }
    }
    fn bounds(&self, default_range: i64) -> Result<(i64, i64)> {
        let now = Utc::now().timestamp_nanos_opt().unwrap_or(i64::MAX);
        let end = self.time("end", now)?;
        let mut range = default_range;
        let since = self.get("since");
        if !since.is_empty() && self.get("start").is_empty() {
            range = duration_ns(since)
                .ok()
                .filter(|d| *d >= 0)
                .ok_or_else(|| err(400, &format!("invalid since: {since}")))?;
        }
        let start = self.time("start", end.saturating_sub(range))?;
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
}

pub fn api(app: &App, c: &Call, project: &str, endpoint: &str) -> Result {
    let until = Instant::now() + TIMEOUT;
    let result = run(app, c, project, endpoint, until);
    let result = result.map_err(|e| e.or_overdue(until, err(504, TIMED_OUT)));
    result.map_err(|e| match e.status() {
        500 => err(500, "the logs could not be read"),
        422 => err(400, &e.message()),
        503 => err(504, TIMED_OUT),
        400 if e.message() == invalid().message() => err(400, "the query could not be read"),
        _ => e,
    })
}

fn run(app: &App, c: &Call, project: &str, endpoint: &str, until: Instant) -> Result {
    let values =
        params::Form::read(c).map_err(|e| err(400, &format!("invalid parameters: {e}")))?;
    let form = Form {
        values,
        categorize: c.categorize,
    };
    if c.method == "POST"
        && !matches!(
            endpoint,
            "query_range" | "query" | "series" | "labels" | "index/stats"
        )
    {
        return Err(err(404, ""));
    }
    match endpoint {
        "status/buildinfo" => Ok(
            json!({"branch":"","buildDate":"","buildUser":"","goVersion":"","revision":"traceway","version":"3.4.0"}),
        ),
        "detected_labels" => Ok(json!({"detectedLabels":[]})),
        "patterns" => Ok(json!({"data":[],"status":"success"})),
        "index/volume" | "index/volume_range" => {
            let kind = if endpoint.ends_with("_range") {
                "matrix"
            } else {
                "vector"
            };
            Ok(
                json!({"status":"success","data":{"resultType":kind,"result":[],"stats":{"summary":{"bytesProcessedPerSecond":0,"linesProcessedPerSecond":0,"totalBytesProcessed":0,"totalLinesProcessed":0,"execTime":0,"totalEntriesReturned":0}}}}),
            )
        }
        "query_range" => query_range(app, &form, project, until),
        "query" => query(app, &form, project, until),
        "series" | "labels" | "label" | "detected_fields" | "index/stats" => {
            metadata(app, &form, project, endpoint, until)
        }
        x if x.starts_with("label/") && x.ends_with("/values") => {
            metadata(app, &form, project, endpoint, until)
        }
        _ => Err(err(404, "")),
    }
}

/// The query once Go's parser accepts it, and whether it is a log query.
fn text(form: &Form) -> Result<(&str, bool)> {
    let query = form.get("query");
    if query.trim().is_empty() {
        return Err(err(400, "query parameter is required"));
    }
    Ok((query, syntax::check(query)?))
}

fn query_range(app: &App, form: &Form, project: &str, until: Instant) -> Result {
    let (start, end) = form.bounds(DEFAULT_QUERY_RANGE)?;
    let range = end.saturating_sub(start);
    if range > MAX_RANGE {
        return Err(err(
            400,
            &format!(
                "the query time range exceeds the limit (query length: {}, limit: {})",
                go_duration(range),
                go_duration(MAX_RANGE)
            ),
        ));
    }
    let (query, log) = text(form)?;
    let db = app.view(Some(until))?;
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
        let interval = match form.get("interval") {
            "" => 0,
            raw => duration_ns(raw)
                .ok()
                .filter(|d| *d >= 0)
                .ok_or_else(|| err(400, &format!("invalid interval: {raw}")))?,
        };
        let request = LogRequest {
            query,
            start,
            end,
            limit,
            forward,
            interval,
        };
        let entries = crate::monitoring::spanned("logql log query", &[], || {
            run_logs(&db, project, &request, &mut stats)
        })?;
        let returned = entries.len();
        let mut data = json!({});
        if form.categorize {
            data["encodingFlags"] = json!(["categorize-labels"]);
        }
        data["resultType"] = json!("streams");
        data["result"] = streams(entries, form.categorize);
        data["stats"] = stats.summary(started, returned);
        return Ok(json!({"status":"success","data":data}));
    }
    let step = match form.get("step") {
        "" => (range / 250 / 1_000_000_000 * 1_000_000_000).max(1_000_000_000),
        raw => duration_ns(raw).map_err(|e| err(400, &format!("invalid step: {}", e.message())))?,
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
    metric(&db, project, query, start, end, step, started, &mut stats)
}

fn query(app: &App, form: &Form, project: &str, until: Instant) -> Result {
    let now = Utc::now().timestamp_nanos_opt().unwrap_or(i64::MAX);
    let at = form.time("time", now)?;
    let (query, log) = text(form)?;
    if log {
        return Err(err(
            400,
            "log queries are not supported as an instant query type, please change your query to a range query type",
        ));
    }
    let db = app.view(Some(until))?;
    let mut stats = Stats::default();
    metric(&db, project, query, at, at, 0, Instant::now(), &mut stats)
}

#[allow(clippy::too_many_arguments)]
fn metric(
    db: &telemetry::Connection,
    project: &str,
    query: &str,
    start: i64,
    end: i64,
    step: i64,
    started: Instant,
    stats: &mut Stats,
) -> Result {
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
    let (data, ty) = evaluate(db, project, query, &w, &Query::new(), false, stats)?;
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
    Ok(json!({"status":"success","data":data}))
}

fn metadata(app: &App, form: &Form, project: &str, endpoint: &str, until: Instant) -> Result {
    let (mut start, end) = form.bounds(DEFAULT_METADATA_RANGE)?;
    if end.saturating_sub(start) > MAX_RANGE {
        start = end - MAX_RANGE;
    }
    let params: &[&str] = if endpoint == "series" {
        &["match[]", "match"]
    } else {
        &["query"]
    };
    let sent: Vec<(&str, String)> = params
        .iter()
        .flat_map(|p| form.values.all(p).into_iter().map(move |v| (*p, v)))
        .collect();
    if sent.len() > MAX_SELECTORS {
        return Err(err(
            400,
            &format!(
                "{} selectors were sent; send at most {MAX_SELECTORS}",
                sent.len()
            ),
        ));
    }
    let mut selectors = vec![];
    for (param, text) in &sent {
        let parsed = syntax::check_selector(text).and_then(|some| match some {
            true => split_selector(text.trim()).and_then(|(select, _)| selector(select).map(Some)),
            false => Ok(None),
        });
        selectors
            .extend(parsed.map_err(|e| err(400, &format!("invalid {param}: {}", e.message())))?);
    }
    let db = app.view(Some(until))?;
    Metadata {
        selectors,
        start,
        end,
        id: project,
    }
    .answer(&db, endpoint)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn go_durations() {
        assert_eq!(go_duration(721 * 3_600_000_000_000), "721h0m0s");
        assert_eq!(
            go_duration(744 * 3_600_000_000_000 + 1_500_000_000),
            "744h0m1.5s"
        );
        assert_eq!(go_duration(90_000_000_000), "1m30s");
        assert_eq!(go_duration(1_500_000), "1.5ms");
    }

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
