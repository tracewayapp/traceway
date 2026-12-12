use super::*;
use promql_parser::parser::{self, Expr, LabelModifier, VectorSelector};
use std::collections::{BTreeMap, BTreeSet};

mod binary;
mod engine;
mod loki;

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

fn duration(s: &str) -> Result<i64> {
    let ms = if let Ok(seconds) = s.parse::<f64>() {
        seconds * 1000.0
    } else {
        promql_parser::util::parse_duration(s)
            .map_err(|e| err(400, &e))?
            .as_millis() as f64
    };
    if !(1.0..=63158400000.).contains(&ms) {
        return Err(err(400, "invalid duration"));
    }
    Ok(ms as i64)
}

fn time(q: &Query, k: &str, default: i64, log: bool) -> Result<i64> {
    let Some(s) = q.get(k) else {
        return Ok(default);
    };
    if let Ok(n) = s.parse::<f64>() {
        let ms = if log && n > 1e15 { n / 1e6 } else { n * 1000. };
        if !ms.is_finite() || ms.abs() > 9e12 {
            return Err(err(400, "invalid time"));
        }
        Ok(ms.round() as i64)
    } else {
        Ok(date(s)?.timestamp_millis())
    }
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

struct Window {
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
    if s.bytes().filter(|b| *b == b'(').count() > 256 {
        return Err(err(400, "expression too complex"));
    }
    parser::parse(s).map_err(|e| err(400, &e))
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
) -> Result<(Series, engine::hist::Histograms, parser::value::ValueType)> {
    window.check()?;
    let (expression, lines) = if log {
        let (expression, lines) = loki::metric(db, id, q, window)?;
        (expression, Some(lines))
    } else {
        (parse_expr(q)?, None)
    };
    let scalar = expression.value_type();
    let (data, hist) = engine::evaluate(db, id, &expression, lines, window, filters)?;
    Ok((data, hist, scalar))
}

pub fn api(app: &App, c: &Call, project: &str, log: bool, endpoint: &str) -> Result {
    let mut q = c.query.clone();
    if c.form {
        q.extend(url::form_urlencoded::parse(&c.body).into_owned());
    }
    let instant = endpoint == "query";
    let now = Utc::now().timestamp_millis();
    let end = if instant {
        time(&q, "time", now, log)?
    } else {
        time(&q, "end", now, log)?
    };
    let start = if instant {
        end
    } else {
        time(
            &q,
            "start",
            end - if log { 3600000 } else { 63158400000 },
            log,
        )?
    };
    let query = get(&q, "query");
    if query.len() > 16384 {
        return Err(err(400, "query too long"));
    }
    let success = |v: Value| Ok(json!({"status":"success","data":v}));
    if c.method == "POST"
        && !matches!(
            endpoint,
            "query_range"
                | "query"
                | "series"
                | "labels"
                | "format_query"
                | "query_exemplars"
                | "label"
                | "index/stats"
        )
    {
        return Err(err(404, ""));
    }
    match endpoint {
        "status/buildinfo" => {
            let value = json!({"branch":"","buildDate":"","buildUser":"","goVersion":"","revision":"traceway","version":if log{"3.4.0"}else{"3.16.0"}});
            if log {
                return Ok(value);
            }
            return success(value);
        }
        "query_exemplars" if !log => return success(json!([])),
        "format_query" if !log => return success(json!(parse_expr(query)?.to_string())),
        "metadata" if !log => {
            let metadata: BTreeMap<_, _> = metrics::registry(app, project)?
                .into_iter()
                .filter(|(k, _)| q.get("metric").is_none_or(|m| m == k))
                .map(|(k, (ty, unit))| (k, json!([{"type":ty,"unit":unit,"help":""}])))
                .collect();
            return success(json!(metadata));
        }
        "query" | "query_range" => {}
        "series" | "labels" | "label" if endpoint != "label" || log => {}
        x if x.starts_with("label/") && x.ends_with("/values") => {}
        _ => return Err(err(404, "")),
    }
    let db = app.store()?;
    if !matches!(endpoint, "query" | "query_range") {
        if endpoint == "series" && !log && !q.contains_key("match[]") {
            return Err(err(400, "match[] is required"));
        }
        let selector = q.get("match[]").map(|s| selector(s)).transpose()?;
        let mut sets = BTreeSet::new();
        let mut vals = BTreeSet::new();
        let mut visit = |labels: Labels, full: &Labels| {
            if selector.as_ref().is_some_and(|s| !matches(s, full)) {
                return;
            }
            match endpoint {
                "series" => {
                    sets.insert(labels);
                }
                "labels" | "label" => {
                    vals.extend(labels.into_keys());
                    if log {
                        vals.insert("detected_level".into());
                    }
                }
                _ => {
                    if let Some(v) = full.get(endpoint.split('/').nth(1).unwrap_or_default()) {
                        vals.insert(v.clone());
                    }
                }
            }
        };
        if log {
            for row in loki::read(&db, project, start, end)? {
                visit(row.stream, &row.labels);
            }
        } else {
            for labels in
                engine::hist::load(&db, project, start, end, &Query::new(), true)?.into_keys()
            {
                visit(labels.clone(), &labels);
            }
            for labels in engine::points(&db, project, start, end, &Query::new(), true)?.into_keys()
            {
                visit(labels.clone(), &labels);
            }
        }
        return success(if endpoint == "series" {
            json!(sets)
        } else {
            json!(vals)
        });
    }
    if log && query.trim().starts_with('{') {
        if instant {
            return Err(err(
                400,
                "log queries are not supported as an instant query type, please change your query to a range query type",
            ));
        }
        return success(loki::streams(
            &db,
            project,
            query,
            start,
            end,
            &q,
            c.categorize,
        )?);
    }
    let step = if instant {
        1
    } else if let Some(s) = q.get("step") {
        duration(s)?
    } else if log {
        ((end - start) / 250).max(1000)
    } else {
        return Err(err(400, "step is required"));
    };
    let w = Window { start, end, step };
    if !log {
        let expr = parse_expr(query)?;
        if let Expr::StringLiteral(s) = &expr
            && instant
        {
            return success(json!({"resultType":"string","result":[seconds(end),s.val]}));
        }
        if !instant
            && matches!(
                expr.value_type(),
                parser::value::ValueType::Matrix | parser::value::ValueType::String
            )
        {
            return Err(err(400, "invalid expression type for range query"));
        }
    }
    let (data, hist, scalar) = execute(&db, project, query, log, &w, &Query::new())?;
    if instant
        && scalar == parser::value::ValueType::Scalar
        && let Some(&(_, v)) = data.values().flatten().next()
    {
        return success(json!({"resultType":"scalar","result":sample(end,v)}));
    }
    let instant = instant && scalar != parser::value::ValueType::Matrix;
    let mut result: Vec<_>=data.into_iter().map(|(labels,values)|{
        if instant{json!({"metric":labels,"value":sample(end,values[0].1)})}
        else {json!({"metric":labels,"values":values.into_iter().map(|(t,v)|sample(t,v)).collect::<Vec<_>>()})}
    }).collect();
    for (m, values) in hist {
        if instant {
            result.push(json!({"metric":m,"histogram":engine::hist::sample(end,&values[0].1)}));
        } else {
            result.push(json!({"metric":m,"histograms":values.iter().map(|(t,h)|engine::hist::sample(*t,h)).collect::<Vec<_>>()}));
        }
    }
    success(json!({"resultType":if instant{"vector"}else{"matrix"},"result":result}))
}

pub struct Widget<'a> {
    pub from: i64,
    pub to: i64,
    pub minutes: i64,
    pub instant: bool,
    pub log: bool,
    pub filters: &'a Query,
    pub hidden: bool,
}
pub fn widget(db: &telemetry::Connection, id: &str, query: &str, options: Widget<'_>) -> Result {
    let Widget {
        from,
        to,
        minutes,
        instant,
        log,
        filters,
        hidden,
    } = options;
    let step = minutes * 60000;
    let w = Window {
        start: if instant {
            to
        } else {
            from.div_euclid(step) * step
        },
        end: to,
        step,
    };
    let text = expand(query, step, to - from);
    let (data, hist, ty) = execute(db, id, &text, log, &w, filters)
        .map_err(|e| if e.0 == 400 { validation(&e.1) } else { e })?;
    if !hist.is_empty() {
        return Err(validation(
            "PromQL returned histograms. Use histogram_quantile or histogram_avg to return numbers.",
        ));
    }
    if ty == parser::value::ValueType::Matrix {
        return Err(validation("expected scalar or instant vector"));
    }
    let mut series = BTreeMap::new();
    let mut common = Labels::new();
    if hidden && let Some(first) = data.keys().next() {
        common = first.clone();
        for row in data.keys() {
            common.retain(|k, v| row.get(k) == Some(v))
        }
    }
    for (mut labels, values) in data {
        labels.retain(|k, _| !common.contains_key(k));
        let key = if labels.is_empty() {
            "__all__".into()
        } else {
            format!(
                "{{{}}}",
                labels
                    .iter()
                    .map(|(k, v)| format!("{k}={}", json!(v)))
                    .collect::<Vec<_>>()
                    .join(", ")
            )
        };
        let points = values
            .into_iter()
            .filter(|(_, v)| v.is_finite())
            .map(|(t, v)| Ok(json!({"timestamp":display_date(timestamp(t)?),"value":v})))
            .collect::<Result<Vec<_>>>()?;
        if !points.is_empty() {
            series.insert(key, points);
        }
    }
    let name = if hidden { "PromQL" } else { query };
    Ok(json!({"name":name,"unit":"","series":series}))
}

fn expand(query: &str, step: i64, range: i64) -> String {
    let mut text = query.to_string();
    for (name, ms) in [
        ("__rate_interval", step.max(60000) * 4),
        ("__interval", step),
        ("__range", range),
    ] {
        for (suffix, val) in [
            ("_ms", ms.to_string()),
            ("_s", (ms / 1000).to_string()),
            ("", format!("{}s", ms / 1000)),
        ] {
            text = text
                .replace(&format!("${{{name}{suffix}}}"), &val)
                .replace(&format!("${name}{suffix}"), &val);
        }
    }
    text
}
pub fn unsupported_variable(query: &str) -> bool {
    static VARIABLE: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| {
        regex::Regex::new(r"\$(?:\{)?[a-zA-Z_][a-zA-Z0-9_]*\}?|\[\[[^\]]+\]\]").unwrap()
    });
    VARIABLE.find_iter(query).any(|m| {
        let v = m.as_str();
        let key = v
            .trim_start_matches('$')
            .trim_start_matches('{')
            .trim_end_matches('}');
        let base = key
            .strip_suffix("_ms")
            .or_else(|| key.strip_suffix("_s"))
            .unwrap_or(key);
        !matches!(base, "__interval" | "__range" | "__rate_interval")
    })
}
pub fn validate_widget(query: &str) -> Result<()> {
    if query.len() > 16384 {
        return Err(validation("query too long"));
    }
    if !query.contains("label_replace") && unsupported_variable(query) {
        return Err(validation("Unsupported dashboard variable"));
    }
    let expr = parse_expr(&expand(query, 60000, 3600000)).map_err(|e| validation(&e.1))?;
    if matches!(
        expr,
        Expr::StringLiteral(_) | Expr::MatrixSelector(_) | Expr::Subquery(_)
    ) {
        return Err(validation("Expected an instant vector or scalar"));
    }
    Ok(())
}
