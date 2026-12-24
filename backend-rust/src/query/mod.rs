use super::*;
use promql_parser::parser::{self, Expr, LabelModifier, VectorSelector};
use std::collections::{BTreeMap, BTreeSet};

mod binary;
mod engine;
pub(crate) mod go_regex;
mod loki;
mod modifiers;
pub(crate) mod params;
mod pretty;
mod promql;
pub mod protocol;
mod trace;
pub use loki::validate_widget as validate_logql_widget;

type Registry = BTreeMap<String, (String, String)>;
type Labels = BTreeMap<String, String>;
type Series = indexmap::IndexMap<Labels, Vec<(i64, f64)>>;
type Vector = Vec<(Labels, f64)>;

pub fn route(path: &str) -> Option<(&str, bool, &str)> {
    let (id, log, endpoint) = if let Some(p) = path.strip_prefix("prometheus/") {
        let (id, endpoint) = p.split_once("/api/v1/")?;
        (id, false, endpoint)
    } else {
        let (id, endpoint) = path.strip_prefix("loki/")?.split_once("/loki/api/v1/")?;
        (id, true, endpoint)
    };
    (!id.contains('/')).then_some((id, log, endpoint))
}

fn timestamp(ms: i64) -> Result<String> {
    Ok(stamp(
        DateTime::from_timestamp_millis(ms).ok_or(err(400, "invalid timestamp"))?,
    ))
}
fn seconds(ms: i64) -> Value {
    if ms % 1000 == 0 {
        json!(ms / 1000)
    } else {
        json!(ms as f64 / 1000.)
    }
}
fn number(x: f64) -> String {
    if x.is_infinite() {
        if x > 0. { "+Inf".into() } else { "-Inf".into() }
    } else {
        x.to_string()
    }
}
fn sample(t: i64, x: f64) -> Value {
    json!([seconds(t), number(x)])
}
fn escaped(s: &str) -> String {
    s.chars()
        .enumerate()
        .map(|(i, c)| {
            if c.is_ascii_alphabetic() || i > 0 && c.is_ascii_digit() {
                c
            } else {
                '_'
            }
        })
        .collect()
}
fn matches(v: &VectorSelector, m: &Labels) -> bool {
    v.name
        .as_ref()
        .is_none_or(|name| m.get("__name__") == Some(name))
        && v.matchers
            .matchers
            .iter()
            .all(|f| f.is_match(m.get(&f.name).map_or("", String::as_str)))
}

#[derive(Clone)]
struct Window {
    instant: bool,
    lookback: i64,
    timeout: Duration,
    start: i64,
    end: i64,
    step: i64,
}
impl Window {
    fn check(&self) -> Result<()> {
        if self.end < self.start
            || self.end - self.start > 63_158_400_000
            || self.step < 1
            || (self.end - self.start) / self.step >= 11000
        {
            return Err(err(400, "invalid query range or step"));
        }
        Ok(())
    }
}

fn parse_expr(s: &str) -> Result<Expr> {
    if s.len() > 16384 {
        return Err(err(400, "query too long"));
    }
    modifiers::parse(s)
}

fn selector(q: &str) -> Result<VectorSelector> {
    if let Expr::VectorSelector(v) = parse_expr(q)? {
        Ok(v)
    } else {
        Err(err(400, "expected selector"))
    }
}

fn execute(
    db: &telemetry::Connection,
    id: &str,
    q: &str,
    log: bool,
    window: &Window,
    filters: &Query,
    registry: &Registry,
) -> Result<(Series, engine::hist::Histograms, parser::value::ValueType)> {
    if log {
        let (data, scalar) =
            loki::evaluate(db, id, q, window, filters, true, &mut Default::default())?;
        return Ok((data, engine::hist::Histograms::new(), scalar));
    }
    window.check()?;
    let expression = parse_expr(q)?;
    let scalar = expression.value_type();
    let (data, hist, _) = engine::evaluate(db, id, &expression, None, window, filters, registry)?;
    Ok((data, hist, scalar))
}

pub const TIMEOUT: Duration = Duration::from_secs(30);
const TIMED_OUT: &str = "the query timed out after 30s; shorten the range or add label matchers";
const MAX_RANGE: i64 = 731 * 86_400_000;
const TRUNCATED: &str = "results truncated due to limit";

fn answer(data: Value, warnings: Vec<String>) -> Result {
    let mut reply = json!({"status":"success","data":data});
    if !warnings.is_empty() {
        reply["warnings"] = json!(warnings);
    }
    Ok(reply)
}
fn annotated(data: Value, warnings: Vec<String>, infos: Vec<String>) -> Result {
    let mut reply = answer(data, warnings)?;
    if !infos.is_empty() {
        reply["infos"] = json!(infos);
    }
    Ok(reply)
}
fn parameter(name: &str, e: impl std::fmt::Display) -> Error {
    err(400, &format!("invalid parameter \"{name}\": {e}"))
}

fn moment(form: &params::Form, name: &str, fallback: Option<i64>) -> Result<i64> {
    match (form.get(name), fallback) {
        ("", Some(fallback)) => Ok(fallback),
        ("", None) => Err(parameter(name, "missing")),
        (raw, _) => params::timestamp(raw).map_err(|e| parameter(name, e)),
    }
}

fn limit(form: &params::Form) -> Result<usize> {
    params::limit(form.get("limit")).ok_or_else(|| err(400, "limit must be a non-negative number"))
}

// A duration option of a query: lookback_delta may be zero, timeout may not.
fn option(form: &params::Form, name: &str, least: i64) -> Result<Option<i64>> {
    match form.get(name) {
        "" => Ok(None),
        raw => match params::duration(raw) {
            Ok(d) if d >= least => Ok(Some(d)),
            Ok(_) => Err(parameter(name, "must be positive")),
            Err(e) => Err(parameter(name, e)),
        },
    }
}

fn expression(query: &str) -> Result<Expr> {
    if query.len() > 16384 {
        return Err(err(
            400,
            &format!(
                "the query is {} bytes long; a query may be at most 16384",
                query.len()
            ),
        ));
    }
    promql::evaluable(query).map_err(|e| err(400, &e))?;
    parse_expr(query)
}

/// The label a client means. Grafana asks for a name that is not a classic one in Prometheus' value encoding:
/// `U__` and the name, each such character as `_<hex>_` and an underscore doubled.
fn label_name(name: &str) -> String {
    let decode = |text: &str| {
        let mut out = String::new();
        let mut rest = text;
        while let Some((plain, coded)) = rest.split_once('_') {
            out.push_str(plain);
            rest = if let Some(after) = coded.strip_prefix('_') {
                out.push('_');
                after
            } else {
                let (hex, after) = coded.split_once('_')?;
                if hex.len() > 5 || !hex.bytes().all(|b| b.is_ascii_hexdigit()) {
                    return None;
                }
                out.push(char::from_u32(u32::from_str_radix(hex, 16).ok()?)?);
                after
            };
        }
        out.push_str(rest);
        Some(out)
    };
    name.strip_prefix("U__")
        .and_then(decode)
        .unwrap_or_else(|| name.to_owned())
}

pub fn api(app: &App, c: &Call, project: &str, log: bool, endpoint: &str) -> Result {
    if log {
        return loki::api(app, c, project, endpoint);
    }
    if c.method == "POST"
        && !matches!(
            endpoint,
            "query_range" | "query" | "series" | "labels" | "format_query" | "query_exemplars"
        )
    {
        return Err(err(404, ""));
    }
    let asked = endpoint
        .strip_prefix("label/")
        .and_then(|e| e.strip_suffix("/values"));
    match endpoint {
        "status/buildinfo" => {
            return answer(
                json!({"branch":"","buildDate":"","buildUser":"","goVersion":"","revision":"traceway","version":"3.16.0"}),
                vec![],
            );
        }
        "query_exemplars" => return answer(json!([]), vec![]),
        "format_query" | "metadata" | "query" | "query_range" | "series" | "labels" => {}
        _ if asked.is_some() => {}
        _ => return Err(err(404, "")),
    }
    let form = params::Form::read(c).map_err(|e| err(400, &format!("invalid parameters: {e}")))?;
    let asked = asked.map(label_name);
    let result = match endpoint {
        "format_query" => format_query(form.get("query")),
        "metadata" => metadata(app, project, &form),
        "query" | "query_range" => run(app, project, &form, endpoint == "query"),
        _ => series(app, project, &form, endpoint, asked.as_deref()),
    };
    result.map_err(|e| match e.status() {
        503 => err(503, TIMED_OUT),
        500 if e.message().is_empty() => err(500, "the metrics could not be read"),
        _ => e,
    })
}

fn format_query(query: &str) -> Result {
    let parsed = if query.len() > 16384 {
        expression(query)
    } else {
        promql::expression(query)
            .map_err(|e| err(400, &e))
            .and_then(|_| parse_expr(query))
    };
    let expr = parsed.map_err(|e| match e.status() {
        400 => parameter("query", e.message()),
        _ => e,
    })?;
    answer(json!(pretty::format(&expr, query)), vec![])
}

fn metadata(app: &App, project: &str, form: &params::Form) -> Result {
    let limit = limit(form)?;
    let mut metadata = app.read()?.prepare_cached("SELECT name,metric_type,COALESCE(unit,''),COALESCE(description,'') FROM metric_registry WHERE project_id=?")?.query_map([project],|r|{
        let ty:String=r.get(1)?;
        let ty=match ty.as_str(){"histogram"|"gauge"|"counter"=>ty.as_str(),_=>"unknown"};
        Ok((r.get::<_,String>(0)?,json!([{"type":ty,"help":r.get::<_,String>(3)?,"unit":r.get::<_,String>(2)?}])))
    })?.collect::<rusqlite::Result<BTreeMap<_,_>>>()?;
    let name = form.get("metric");
    if !name.is_empty() {
        let found = metadata.remove(name).or_else(|| {
            let other = metadata.iter().find(|(k, _)| escaped(k) == name);
            other.map(|(_, v)| v.clone())
        });
        metadata = found.map(|v| (name.to_owned(), v)).into_iter().collect();
    } else if limit > 0 {
        metadata = metadata.into_iter().take(limit).collect();
    }
    answer(json!(metadata), vec![])
}

fn series(
    app: &App,
    project: &str,
    form: &params::Form,
    endpoint: &str,
    asked: Option<&str>,
) -> Result {
    let end = moment(form, "end", Some(Utc::now().timestamp_millis()))?;
    let start = moment(form, "start", Some(end.saturating_sub(86_400_000)))?;
    if end < start {
        return Err(err(400, "end timestamp must not be before start time"));
    }
    let start = start.max(end.saturating_sub(MAX_RANGE));
    let selectors = form.all("match[]");
    if selectors.len() > 100 {
        return Err(err(
            400,
            &format!(
                "{} match[] selectors were sent; send at most 100",
                selectors.len()
            ),
        ));
    }
    let mut sets = vec![];
    for s in &selectors {
        if s.len() > 16384 {
            return Err(err(
                400,
                &format!(
                    "the selector is {} bytes long; a selector may be at most 16384",
                    s.len()
                ),
            ));
        }
        sets.push(promql::selector_matchers(s).map_err(|e| err(400, &e))?);
    }
    if endpoint == "series" && sets.is_empty() {
        return Err(err(400, "no match[] parameter provided"));
    }
    let limit = limit(form)?;
    let mut names = engine::store::Names::default();
    for ms in &sets {
        names.add(ms);
    }
    names.labels.extend(asked.map(String::from));
    if sets.is_empty() {
        sets.push(engine::store::matchers(&selector(r#"{__name__=~".+"}"#)?));
    }
    let deadline = Instant::now() + TIMEOUT;
    let late = |e: Error| e.or_overdue(deadline, err(503, TIMED_OUT));
    let db = app.view(Some(deadline))?;
    let store =
        engine::store::Store::new(&db, project, start, end, 0, &Registry::new(), names, true)
            .map_err(late)?;
    let mut series = BTreeSet::new();
    let mut warnings = BTreeSet::new();
    let mut cut = false;
    for ms in &sets {
        let found = store.select(ms, "").map_err(late)?;
        if Instant::now() > deadline {
            return Err(err(503, TIMED_OUT));
        }
        warnings.extend(found.warnings.iter().cloned());
        series.extend(found.floats.iter().map(|s| s.0.clone()));
        series.extend(found.hists.iter().map(|s| s.0.clone()));
        while series.len() > engine::store::MAX_METADATA_SERIES {
            series.pop_last();
            cut = true;
        }
    }
    if cut {
        warnings.insert(format!(
            "PromQL warning: more than {0} series match; the answer covers the first {0}",
            engine::store::MAX_METADATA_SERIES
        ));
    }
    let mut rows: Vec<Value> = match (endpoint, asked) {
        ("series", _) => series.iter().map(|s| json!(s)).collect(),
        (_, Some(name)) => {
            let values = series
                .iter()
                .filter_map(|s| s.get(name).filter(|v| !v.is_empty()));
            values
                .collect::<BTreeSet<_>>()
                .into_iter()
                .map(|v| json!(v))
                .collect()
        }
        _ => {
            let keys = series.iter().flat_map(|s| s.keys());
            keys.collect::<BTreeSet<_>>()
                .into_iter()
                .map(|v| json!(v))
                .collect()
        }
    };
    let mut warnings: Vec<String> = warnings.into_iter().collect();
    if limit > 0 && rows.len() > limit {
        rows.truncate(limit);
        warnings.push(TRUNCATED.into());
    }
    answer(json!(rows), warnings)
}

fn run(app: &App, project: &str, form: &params::Form, instant: bool) -> Result {
    let (start, end, step) = if instant {
        let at = moment(form, "time", Some(Utc::now().timestamp_millis()))?;
        (at, at, 1)
    } else {
        let start = moment(form, "start", None)?;
        let end = moment(form, "end", None)?;
        if end < start {
            return Err(err(400, "end timestamp must not be before start time"));
        }
        if end.saturating_sub(start) > MAX_RANGE {
            return Err(err(400, "the time range must be at most 731 days"));
        }
        let step = params::duration(form.get("step")).map_err(|e| parameter("step", e))?;
        if step <= 0 {
            return Err(err(
                400,
                "zero or negative query resolution step widths are not accepted. Try a positive integer",
            ));
        }
        if step < 1_000_000 {
            return Err(err(400, "the query resolution step must be at least 1ms"));
        }
        if (end - start) as i128 * 1_000_000 / step as i128 > 11000 {
            return Err(err(
                400,
                "exceeded maximum resolution of 11000 points per timeseries. Try decreasing the query resolution (?step=XX)",
            ));
        }
        (start, end, step / 1_000_000)
    };
    let query = form.get("query");
    if query.trim().is_empty() {
        return Err(parameter("query", "empty query"));
    }
    let limit = limit(form)?;
    let lookback = match option(form, "lookback_delta", 0)? {
        None | Some(0) => 300_000,
        Some(d) => (d / 1_000_000).max(1),
    };
    let timeout = option(form, "timeout", 1)?.map_or(30_000_000_000, |d| d.min(30_000_000_000));
    let deadline = Instant::now() + Duration::from_nanos(timeout as u64);
    let registry = metrics::registry(app, project)?;
    let left = deadline.saturating_duration_since(Instant::now());
    if left.is_zero() {
        return Err(err(503, TIMED_OUT));
    }
    let expr = expression(query)?;
    let kind = expr.value_type();
    use parser::value::ValueType;
    if let Expr::StringLiteral(s) = &expr
        && instant
    {
        return answer(
            json!({"resultType":"string","result":[seconds(end),s.val]}),
            vec![],
        );
    }
    if !instant && matches!(kind, ValueType::Matrix | ValueType::String) {
        let name = if kind == ValueType::Matrix {
            "range vector"
        } else {
            "string"
        };
        return Err(err(
            400,
            &format!(
                "invalid expression type \"{name}\" for range query, must be Scalar or instant Vector"
            ),
        ));
    }
    let w = Window {
        instant,
        start,
        end,
        step,
        lookback,
        timeout: left,
    };
    let db = app.view(Some(deadline))?;
    let span = crate::monitoring::span("promql query");
    crate::monitoring::attr("query", &format!("EVAL {expr}"));
    let (data, hist, notes) =
        engine::evaluate(&db, project, &expr, None, &w, &Query::new(), &registry)
            .map_err(|e| e.or_overdue(deadline, err(503, TIMED_OUT)))?;
    drop(span);
    let (mut warnings, infos) = notes.texts(query);
    if instant
        && kind == ValueType::Scalar
        && let Some(&(_, v)) = data.values().flatten().next()
    {
        return annotated(
            json!({"resultType":"scalar","result":sample(end,v)}),
            warnings,
            infos,
        );
    }
    let instant = instant && kind != ValueType::Matrix;
    let mut result: Vec<(Labels, Value)> = data
        .into_iter()
        .map(|(labels, values)| {
            let row = if instant {
                json!({"metric":labels,"value":sample(end,values[0].1)})
            } else {
                json!({"metric":labels,"values":values.into_iter().map(|(t,v)|sample(t,v)).collect::<Vec<_>>()})
            };
            (labels, row)
        })
        .collect();
    for (m, values) in hist {
        let row = if instant {
            json!({"metric":m,"histogram":engine::hist::sample(end,&values[0].1)})
        } else {
            json!({"metric":m,"histograms":values.iter().map(|(t,h)|engine::hist::sample(*t,h)).collect::<Vec<_>>()})
        };
        result.push((m, row));
    }
    // Prometheus sorts a matrix. A vector keeps the engine's order, which is what sort() and topk() set.
    if !instant {
        result.sort_by(|a, b| a.0.cmp(&b.0));
    }
    let mut result: Vec<Value> = result.into_iter().map(|(_, row)| row).collect();
    if limit > 0 && result.len() > limit {
        result.truncate(limit);
        warnings.push(TRUNCATED.into());
    }
    annotated(
        json!({"resultType":if instant{"vector"}else{"matrix"},"result":result}),
        warnings,
        infos,
    )
}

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
fn quoted(s: &str) -> String {
    let mut out = String::from('"');
    for c in s.chars() {
        match c {
            '"' => out += "\\\"",
            '\\' => out += "\\\\",
            '\n' => out += "\\n",
            '\t' => out += "\\t",
            '\r' => out += "\\r",
            c if c.is_control() => out += &format!("\\x{:02x}", c as u32),
            c => out.push(c),
        }
    }
    out + "\""
}
fn series_key(labels: &Labels) -> String {
    if labels.is_empty() {
        return "__all__".into();
    }
    format!(
        "{{{}}}",
        labels
            .iter()
            .map(|(k, v)| {
                let k = if legacy_name(k) { k.clone() } else { quoted(k) };
                format!("{k}={}", quoted(v))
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

/// Prometheus' duration format, to the millisecond: 90.5s is 1m30s500ms.
fn prom_duration(ms: i64) -> String {
    let mut ms = ms.max(1);
    let mut out = String::new();
    for (unit, mult, exact) in [
        ("y", 365 * 86_400_000, true),
        ("w", 7 * 86_400_000, true),
        ("d", 86_400_000, false),
        ("h", 3_600_000, false),
        ("m", 60_000, false),
        ("s", 1000, false),
        ("ms", 1, false),
    ] {
        if exact && ms % mult != 0 {
            continue;
        }
        if ms / mult > 0 {
            out += &format!("{}{unit}", ms / mult);
            ms %= mult;
        }
    }
    out
}

static VARIABLE_REF: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| {
    regex::Regex::new(r"\$(?:\{([0-9A-Za-z_]+)\}|([0-9A-Za-z_]+))").unwrap()
});
static VARIABLE: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| {
    regex::Regex::new(r"\$\{?[A-Za-z_][0-9A-Za-z_]*|\[\[[A-Za-z_][0-9A-Za-z_]*").unwrap()
});

/// Replaces the Grafana variables a dashboard has; a reference is matched by its
/// whole name, so $__range_ms_x is left as written.
fn expand(query: &str, step: i64, range: i64) -> String {
    let rate = (step + 60000).max(240000);
    VARIABLE_REF
        .replace_all(query, |c: &regex::Captures| {
            let name = c.get(1).or(c.get(2)).map_or("", |m| m.as_str());
            match name {
                "__rate_interval_ms" => rate.to_string(),
                "__rate_interval" => prom_duration(rate),
                "__interval_ms" => step.to_string(),
                "__interval" => prom_duration(step),
                "__range_ms" => range.to_string(),
                "__range_s" => (range / 1000).to_string(),
                "__range" => prom_duration(range),
                _ => c[0].to_string(),
            }
        })
        .into_owned()
}

fn variable_error(found: &str) -> Error {
    validation(&format!(
        "${} is not a variable a dashboard has; use $__interval, $__rate_interval or $__range",
        found.trim_start_matches(['$', '{', '['])
    ))
}

fn variable_in(e: &Expr, replacement: bool) -> Option<String> {
    let find = |s: &str| VARIABLE.find(s).map(|m| m.as_str().to_string());
    let selector = |v: &VectorSelector| {
        v.name.as_deref().and_then(find).or_else(|| {
            v.matchers
                .matchers
                .iter()
                .find_map(|m| find(&format!("{} {}", m.name, m.value)))
        })
    };
    match e {
        Expr::StringLiteral(s) if !replacement => find(&s.val),
        Expr::VectorSelector(v) => selector(v),
        Expr::MatrixSelector(m) => selector(&m.vs),
        Expr::Extension(_) => modifiers::extended(e).and_then(|m| selector(&m.selector.vs)),
        Expr::Aggregate(a) => a
            .param
            .as_deref()
            .and_then(|p| variable_in(p, false))
            .or_else(|| variable_in(&a.expr, false)),
        Expr::Call(f) => f
            .args
            .args
            .iter()
            .enumerate()
            .find_map(|(i, a)| variable_in(a, f.func.name == "label_replace" && i == 2)),
        Expr::Binary(b) => variable_in(&b.lhs, false).or_else(|| variable_in(&b.rhs, false)),
        Expr::Subquery(q) => variable_in(&q.expr, false),
        Expr::Unary(u) => variable_in(&u.expr, false),
        Expr::Paren(p) => variable_in(&p.expr, false),
        _ => None,
    }
}

/// Parses a dashboard query with its variables expanded. A variable a dashboard does
/// not have is an error, except in label_replace's replacement, where $1 and ${name}
/// name the groups of its regular expression.
fn parse_dashboard(query: &str, step: i64, range: i64) -> Result<Expr> {
    if query.len() > 16384 {
        return Err(validation(&format!(
            "the query is {} bytes long; a query may be at most 16384",
            query.len()
        )));
    }
    let expanded = expand(query, step, range);
    let expr = promql::evaluable(&expanded)
        .map_err(|e| err(400, &e))
        .and_then(|_| parse_expr(&expanded))
        .map_err(|e| match VARIABLE.find(&expanded) {
            Some(v) => variable_error(v.as_str()),
            None => validation(&e.message()),
        })?;
    if let Some(v) = variable_in(&expr, false) {
        return Err(variable_error(&v));
    }
    Ok(expr)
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

fn parse_log(query: &str, step: i64, range: i64) -> Result<loki::MetricQuery> {
    if query.len() > 16384 {
        return Err(err(400, "the query is too long"));
    }
    let text = expand(&loki::expand_auto(query), step, range);
    let open = text.trim_start().strip_prefix('{');
    if open.is_some_and(|s| s.trim().is_empty()) {
        return Err(err(
            400,
            &format!(
                "parse error at position {}: expected a label name, found end of query",
                text.len() + 1
            ),
        ));
    }
    loki::parse_metric(&text, true)
}

fn relative(e: &Expr) -> bool {
    let bad = |offset: &Option<parser::Offset>, at: &Option<parser::AtModifier>| {
        matches!(offset, Some(parser::Offset::Neg(_)))
            || matches!(
                at,
                Some(parser::AtModifier::Start | parser::AtModifier::End)
            )
    };
    match e {
        Expr::VectorSelector(v) => bad(&v.offset, &v.at),
        Expr::MatrixSelector(m) => bad(&m.vs.offset, &m.vs.at),
        Expr::Subquery(s) => bad(&s.offset, &s.at) || relative(&s.expr),
        Expr::Extension(_) => {
            modifiers::extended(e).is_some_and(|m| bad(&m.selector.vs.offset, &m.selector.vs.at))
        }
        Expr::Aggregate(a) => relative(&a.expr) || a.param.as_deref().is_some_and(relative),
        Expr::Call(f) => f.args.args.iter().any(|a| relative(a)),
        Expr::Binary(b) => relative(&b.lhs) || relative(&b.rhs),
        Expr::Unary(u) => relative(&u.expr),
        Expr::Paren(p) => relative(&p.expr),
        _ => false,
    }
}
/// Checks an SLO query the way it is evaluated: its macros come from the slice
/// alone, and nothing may refer to the boundaries of the chunk being read.
pub fn validate_slo(query: &str, log: bool, step: i64) -> Result<()> {
    if log {
        let parsed = parse_log(query, step, step)
            .map_err(|e| validation(&format!("LogQL: {}", e.message())))?;
        if parsed.looks_ahead() {
            return Err(validation(
                "SLO queries cannot look ahead with a negative offset",
            ));
        }
        return Ok(());
    }
    let expr = parse_dashboard(query, step, step).map_err(|e| {
        if e.message() != "unclosed left parenthesis" {
            return validation(&format!("PromQL: {}", e.message()));
        }
        let text = expand(query, step, step);
        let line = text.rsplit('\n').next().unwrap_or("");
        validation(&format!(
            "PromQL: {}:{}: parse error: {}",
            text.matches('\n').count() + 1,
            line.chars().count() + 1,
            e.message()
        ))
    })?;
    if !matches!(
        expr.value_type(),
        parser::value::ValueType::Vector | parser::value::ValueType::Scalar
    ) {
        return Err(validation("an SLO needs a number per slice"));
    }
    if relative(&expr) {
        return Err(validation(
            "SLO queries cannot use @ start(), @ end() or a negative offset",
        ));
    }
    Ok(())
}

fn selectors(e: &Expr, back: i64, out: &mut Vec<(String, i64)>) {
    let offset = |o: &Option<parser::Offset>| match o {
        Some(parser::Offset::Pos(d)) => d.as_millis() as i64,
        _ => 0,
    };
    let mut add = |v: &VectorSelector, range: i64| {
        let name = v.name.clone().or_else(|| {
            v.matchers
                .matchers
                .iter()
                .find(|m| m.name == "__name__" && m.op == promql_parser::label::MatchOp::Equal)
                .map(|m| m.value.clone())
        });
        if let Some(name) = name {
            out.push((name, back + range + offset(&v.offset)))
        }
    };
    match e {
        Expr::VectorSelector(v) => add(v, 0),
        Expr::MatrixSelector(m) => add(&m.vs, m.range.as_millis() as i64),
        Expr::Extension(_) => {
            if let Some(m) = modifiers::extended(e) {
                add(&m.selector.vs, m.selector.range.as_millis() as i64)
            }
        }
        Expr::Subquery(s) => selectors(
            &s.expr,
            back + s.range.as_millis() as i64 + offset(&s.offset),
            out,
        ),
        Expr::Aggregate(a) => {
            selectors(&a.expr, back, out);
            if let Some(p) = &a.param {
                selectors(p, back, out)
            }
        }
        Expr::Call(f) => f.args.args.iter().for_each(|a| selectors(a, back, out)),
        Expr::Binary(b) => {
            selectors(&b.lhs, back, out);
            selectors(&b.rhs, back, out)
        }
        Expr::Unary(u) => selectors(&u.expr, back, out),
        Expr::Paren(p) => selectors(&p.expr, back, out),
        _ => {}
    }
}
// Counters that collapse into one label set are added up from the start of the
// read, so an objective scored in chunks would depend on where a chunk begins.
fn distinct_counters(
    db: &telemetry::Connection,
    id: &str,
    e: &Expr,
    w: &Window,
    registry: &Registry,
) -> Result<()> {
    let mut read = vec![];
    selectors(e, w.lookback, &mut read);
    for (stored, (kind, _)) in registry {
        let Some(back) = read
            .iter()
            .filter(|(name, _)| name == stored || *name == escaped(stored))
            .map(|r| r.1)
            .max()
        else {
            continue;
        };
        if kind != "counter" {
            continue;
        }
        let mut statement = db.prepare(
            "SELECT DISTINCT tags FROM metric_points WHERE project_id=? AND name=? AND recorded_at BETWEEN ? AND ?",
        )?;
        let mut rows = statement.query(telemetry::params![
            id,
            stored,
            timestamp(w.start - back)?,
            timestamp(w.end)?
        ])?;
        let mut seen = BTreeSet::new();
        while let Some(row) = rows.next()? {
            let mut labels: Labels =
                serde_json::from_str(&row.get::<_, String>(0)?).map_err(internal)?;
            labels.retain(|_, v| !v.is_empty());
            if !seen.insert(labels) {
                return Err(validation(
                    "expanding series: multiple counters map to the same PromQL labels; use distinct, nonempty labels for each counter",
                ));
            }
        }
    }
    Ok(())
}
/// Evaluates an SLO query at the right edge of every slice from start to end.
pub fn slo(
    db: &telemetry::Connection,
    id: &str,
    query: &str,
    log: bool,
    (start, end, step): (i64, i64, i64),
    registry: &Registry,
) -> Result<Vec<Vec<(i64, f64)>>> {
    let w = Window {
        instant: false,
        lookback: 300000,
        timeout: TIMEOUT,
        start,
        end,
        step,
    };
    let text = if log {
        expand(&loki::expand_auto(query), step, step)
    } else {
        let text = expand(query, step, step);
        distinct_counters(db, id, &parse_expr(&text)?, &w, registry)?;
        text
    };
    let (data, hist, _) = execute(db, id, &text, log, &w, &Query::new(), registry)?;
    if !hist.is_empty() {
        return Err(validation(
            "reduce histograms to numbers with histogram_quantile or histogram_avg",
        ));
    }
    Ok(data.into_values().collect())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn label_names_decode_like_prometheus() {
        for (asked, name) in [
            ("U__host_2e_name", "host.name"),
            ("U__a__b_2603_", "a_b☃"),
            ("host_name", "host_name"),
            ("U__bad_zz_", "U__bad_zz_"),
            ("U__open_2e", "U__open_2e"),
            ("U___d800_", "U___d800_"),
        ] {
            assert_eq!(label_name(asked), name);
        }
    }

    #[test]
    fn expands_dashboard_variables() {
        assert_eq!(prom_duration(90_500), "1m30s500ms");
        assert_eq!(prom_duration(0), "1ms");
        assert_eq!(prom_duration(7 * 86_400_000), "1w");
        assert_eq!(prom_duration(8 * 86_400_000), "8d");
        assert_eq!(prom_duration(365 * 86_400_000), "1y");
        assert_eq!(
            expand("rate(x[$__rate_interval])", 300_000, 0),
            "rate(x[6m])"
        );
        assert_eq!(
            expand("rate(x[${__rate_interval}])", 60_000, 0),
            "rate(x[4m])"
        );
        assert_eq!(
            expand(
                "$__interval_ms $__range_s $__range_ms_x $__interval_s",
                90_500,
                3_600_000
            ),
            "90500 3600 $__range_ms_x $__interval_s"
        );
        assert!(validate_widget(r#"label_replace(up, "a", "$1", "b", "(.*)")"#).is_ok());
        assert!(
            validate_widget(r#"label_replace(up{job="$job"}, "a", "$1", "b", "(.*)")"#).is_err()
        );
        assert!(validate_widget(r#"label_replace(up, "$a", "$1", "b", "(.*)")"#).is_err());
        assert!(validate_widget("rate(up[$__range_ms_x])").is_err());
        assert!(validate_widget("rate(up[$__rate_interval])").is_ok());
        assert_eq!(
            series_key(&Labels::from([
                ("host.name".into(), "a\"b".into()),
                ("x".into(), "1".into())
            ])),
            r#"{"host.name"="a\"b", x="1"}"#
        );
    }
}
