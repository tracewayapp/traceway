//! The query sources of dashboard widgets.

use super::{
    variables::{expand, parse_dashboard},
    *,
};

pub struct Widget<'a> {
    pub from: i64,
    pub to: i64,
    pub minutes: i64,
    pub instant: bool,
    pub log: bool,
    pub filters: &'a Query,
    pub registry: &'a Registry,
    pub hidden: bool,
    pub timeout: Duration,
}

fn legacy_name(name: &str) -> bool {
    let mut chars = name.chars();
    chars
        .next()
        .is_some_and(|c| c == '_' || c.is_ascii_alphabetic())
        && chars.all(|c| c == '_' || c.is_ascii_alphanumeric())
}

pub fn series_key(labels: &Labels) -> String {
    if labels.is_empty() {
        return "__all__".into();
    }
    format!(
        "{{{}}}",
        labels
            .iter()
            .map(|(k, v)| {
                if legacy_name(k) {
                    format!("{k}={v:?}")
                } else {
                    format!("{k:?}={v:?}")
                }
            })
            .collect::<Vec<_>>()
            .join(", ")
    )
}

pub fn widget(db: &telemetry::Connection, id: &str, query: &str, options: Widget<'_>) -> Result {
    let Widget {
        from,
        to,
        minutes,
        instant,
        log,
        filters,
        registry,
        hidden,
        timeout,
    } = options;
    let step = minutes * 60000;
    if log && (to - from) * 1_000_000 > loki::MAX_RANGE {
        return Err(validation("LogQL: the query range exceeds 721 hours"));
    }
    // LogQL samples look backwards: end at the requested time so the latest
    // logs appear before the next aligned chart tick.
    let w = Window {
        instant,
        lookback: 300000,
        timeout,
        start: if instant {
            to
        } else if log {
            to - (to - from) / step * step
        } else {
            from.div_euclid(step) * step
        },
        end: to,
        step,
    };
    if !log {
        let expr = parse_dashboard(query, step, to - from)
            .map_err(|e| validation(&format!("PromQL: {}", e.message())))?;
        charted(&expr)?;
    }
    let text = if log {
        let interval = if instant { to - from } else { step };
        expand(&loki::expand_auto(query), interval, to - from)
    } else {
        expand(query, step, to - from)
    };
    // The Prometheus engine names the statement it evaluates on the caller's span.
    let statement = if log {
        loki::parse_metric(&text, true).ok().map(|m| m.promql())
    } else {
        parse_expr(&text).ok().map(|e| e.to_string())
    };
    if let Some(statement) = statement {
        crate::monitoring::attr("query", &format!("EVAL {statement}"));
    }
    let until = Instant::now() + timeout;
    let (data, hist, _) = execute(db, id, &text, log, &w, filters, registry)
        .map_err(|e| {
            let reason = if log { loki::TIMED_OUT } else { TIMED_OUT };
            e.or_overdue(until, err(504, reason))
        })
        .map_err(|e| match e.status() {
            400 if log => validation(&format!("LogQL: {}", e.message())),
            400 | 422 if !log && !e.message().starts_with("PromQL: ") => {
                validation(&format!("PromQL: {}", e.message()))
            }
            _ => e,
        })?;
    if !hist.is_empty() {
        return Err(validation(
            "the query returns native histograms; reduce them to numbers, for example with histogram_quantile(0.95, sum(rate(metric[$__rate_interval])))",
        ));
    }
    let name = match (hidden, log) {
        (true, true) => "LogQL",
        (true, false) => "PromQL",
        _ => query,
    };
    let truncate = if log && !instant { step } else { 0 };
    widget_result(data, truncate, hidden, name)
}

/// The response of a query source: finite points only, timestamps cut to
/// `truncate` milliseconds when it is set, at most `MAX_GROUPS` series, and
/// on a shared dashboard keyed by the labels that differ between them.
fn widget_result(
    data: impl IntoIterator<Item = (Labels, Vec<(i64, f64)>)>,
    truncate: i64,
    hidden: bool,
    name: &str,
) -> Result {
    let mut rows = BTreeMap::new();
    for (labels, values) in data {
        let points = values
            .into_iter()
            .filter(|(_, v)| v.is_finite())
            .map(|(t, v)| {
                let t = if truncate > 0 {
                    t / truncate * truncate
                } else {
                    t
                };
                Ok(json!({"timestamp":display_date(timestamp(t)?),"value":v}))
            })
            .collect::<Result<Vec<_>>>()?;
        if !points.is_empty() {
            rows.insert(series_key(&labels), (labels, points));
        }
    }
    let truncated = rows.len() > metrics::MAX_GROUPS;
    let rows: Vec<_> = rows.into_values().take(metrics::MAX_GROUPS).collect();
    let mut common = Labels::new();
    if hidden && let Some(first) = rows.first() {
        common = first.0.clone();
        for row in &rows {
            common.retain(|k, v| row.0.get(k) == Some(v))
        }
    }
    let mut series = BTreeMap::new();
    for (mut labels, points) in rows {
        labels.retain(|k, _| !common.contains_key(k));
        series.insert(series_key(&labels), points);
    }
    let mut result = json!({"name":name,"unit":"","series":series});
    if truncated {
        result["truncatedGroups"] = json!(true)
    }
    Ok(result)
}

pub fn validate_widget(query: &str) -> Result<()> {
    if query.trim().is_empty() {
        return Err(validation("a PromQL source needs a query"));
    }
    let expr = parse_dashboard(query, 60000, 3600000)
        .map_err(|e| validation(&format!("PromQL: {}", e.message())))?;
    charted(&expr)
}

fn charted(expr: &Expr) -> Result<()> {
    use parser::value::ValueType;
    let problem = match expr.value_type() {
        ValueType::Matrix => {
            "a range vector; a widget needs a number per series, for example rate(metric[5m]) instead of metric[5m]"
        }
        ValueType::String => "a string; a widget needs a number per series",
        _ => return Ok(()),
    };
    Err(validation(&format!("PromQL: the query returns {problem}")))
}

/// Whether a TraceQL query parses into a metrics query, or why it does not parse.
pub fn traceql_metrics(query: &str) -> std::result::Result<bool, String> {
    trace::parse(query)
        .map(|q| q.metrics.is_some())
        .map_err(|e| e.message)
}

pub fn validate_traceql_widget(query: &str) -> Result<()> {
    if query.trim().is_empty() {
        return Err(validation("a TraceQL source needs a query"));
    }
    let q = trace::parse(query).map_err(|e| validation(&format!("TraceQL: {}", e.message)))?;
    if q.metrics.is_none() {
        return Err(validation(
            "TraceQL: a widget needs a metrics query, such as { } | rate() by (resource.service.name)",
        ));
    }
    Ok(())
}

/// A widget's TraceQL source. The tag filters limit which spans contribute to
/// a trace; `options.from` and `options.to` are ignored for the exact times.
pub fn traceql_widget(
    db: &telemetry::Connection,
    id: &str,
    query: &str,
    (from, to): (DateTime<Utc>, DateTime<Utc>),
    options: Widget<'_>,
) -> Result {
    validate_traceql_widget(query)?;
    let rng = to - from;
    if rng > trace::MAX_RANGE {
        return Err(validation("TraceQL: the query range exceeds 721 hours"));
    }
    let parsed = trace::parse(query)
        .map_err(|e| validation(&format!("TraceQL: {}", e.message)))?
        .with_tag_filters(options.filters);
    let project_id = uuid::Uuid::parse_str(id).map_err(internal)?;
    let interval = chrono::TimeDelta::minutes(options.minutes);
    let mut req = trace::MetricsRequest {
        project_id,
        query: &parsed,
        start: from,
        end: to,
        step: chrono::TimeDelta::zero(),
    };
    if !options.instant {
        req.step = interval;
        // Samples look backwards, as LogQL's do: end at the requested time so
        // the latest spans appear before the next aligned chart tick.
        let (rng_ns, step_ns) = (
            rng.num_nanoseconds().unwrap_or(i64::MAX),
            interval.num_nanoseconds().unwrap_or(i64::MAX),
        );
        req.start = to - chrono::TimeDelta::nanoseconds(rng_ns - rng_ns % step_ns);
    }
    let ctx = trace::Ctx::with_timeout(options.timeout.min(trace::QUERY_TIMEOUT));
    let result = trace::evaluate(db, &ctx, req, trace::MAX_SPANS_READ).map_err(|e| {
        use trace::ErrorType::*;
        let e = ctx
            .check()
            .err()
            .filter(|_| matches!(e.kind, Internal))
            .unwrap_or(e);
        match e.kind {
            BadData | Execution => validation(&format!("TraceQL: {}", e.message)),
            Timeout => err(504, &e.message),
            Canceled => err(499, "the request was canceled"),
            Internal => internal(e.message),
        }
    })?;
    let data = result.series.iter().filter_map(|s| {
        let labels: Labels = s.prom_labels().into_iter().collect();
        let points = if result.instant {
            let last = s.samples.last()?;
            vec![(last.t.timestamp_millis(), last.v)]
        } else {
            s.samples
                .iter()
                .map(|p| (p.t.timestamp_millis(), p.v))
                .collect()
        };
        Some((labels, points))
    });
    let truncate = if options.instant {
        0
    } else {
        options.minutes * 60000
    };
    let name = if options.hidden { "TraceQL" } else { query };
    widget_result(data, truncate, options.hidden, name)
}
