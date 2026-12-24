//! The read side of the Prometheus HTTP API over one project.

use axum::{
    Router,
    extract::{Path, State},
    middleware::{from_fn, map_response},
    routing::get,
};
use promql_parser::label::Matcher;
use serde::Serialize;

use super::{
    engine::store,
    params::{self, Form},
    protocol::{basic_auth, prometheus_errors, read, reads},
    *,
};
use crate::account::Project;

const MAX_RANGE: i64 = 731 * 86_400_000;
const TRUNCATED: &str = "results truncated due to limit";
const MAX_SELECTORS: usize = 100;
const MAX_POINTS: i64 = 11_000;

pub fn routes() -> Router<Arc<App>> {
    let api = |path: &str| format!("/api/prometheus/{{projectId}}/api/v1/{path}");
    let router = Router::new()
        .route(&api("query"), reads!(instant))
        .route(&api("query_range"), reads!(range))
        .route(&api("series"), reads!(series))
        .route(&api("labels"), reads!(labels))
        .route(&api("label/{name}/values"), get(read(label_values)))
        .route(&api("metadata"), get(read(metadata)))
        .route(&api("format_query"), reads!(format_query))
        .route(&api("query_exemplars"), reads!(exemplars))
        .route(&api("status/buildinfo"), get(read(build)));
    router
        .layer(from_fn(basic_auth))
        .layer(map_response(prometheus_errors))
}

/// What every successful request answers.
#[derive(Serialize)]
struct Reply {
    status: &'static str,
    data: Value,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    warnings: Vec<String>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    infos: Vec<String>,
}

type Answer = Result<Json<Reply>>;

fn answer(data: impl Serialize, warnings: Vec<String>, infos: Vec<String>) -> Answer {
    Ok(Json(Reply {
        status: "success",
        data: serde_json::to_value(data).map_err(internal)?,
        warnings,
        infos,
    }))
}

fn parameter(name: &str, e: impl std::fmt::Display) -> Error {
    err(400, &format!("invalid parameter \"{name}\": {e}"))
}

fn moment(form: &Form, name: &str) -> Result<Option<i64>> {
    match form.get(name) {
        "" => Ok(None),
        raw => params::timestamp(raw)
            .map(Some)
            .map_err(|e| parameter(name, e.message())),
    }
}

fn duration(form: &Form, name: &str) -> Result<Option<i64>> {
    match form.get(name) {
        "" => Ok(None),
        raw => params::duration(raw)
            .map(Some)
            .map_err(|e| parameter(name, e.message())),
    }
}

/// The most rows an answer may hold.
fn limit(form: &Form) -> Result<usize> {
    let limit = match form.get("limit") {
        "" => 0,
        raw => raw
            .parse()
            .map_err(|_| err(400, "limit must be a non-negative number"))?,
    };
    Ok(if limit == 0 { usize::MAX } else { limit })
}

fn cut<T>(rows: &mut Vec<T>, limit: usize, warnings: &mut Vec<String>) {
    if rows.len() > limit {
        rows.truncate(limit);
        warnings.push(TRUNCATED.into());
    }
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

fn build() -> Answer {
    let build = json!({
        "branch": "", "buildDate": "", "buildUser": "", "goVersion": "",
        "revision": "traceway", "version": "3.16.0",
    });
    answer(build, vec![], vec![])
}

fn exemplars() -> Answer {
    answer(json!([]), vec![], vec![])
}

fn format_query(form: Form) -> Answer {
    let query = parse_expr(form.get("query")).map_err(|e| parameter("query", e.message()))?;
    answer(query.prettify(), vec![], vec![])
}

fn metadata(State(app): State<Arc<App>>, project: Project, form: Form) -> Answer {
    let limit = limit(&form)?;
    let mut metadata = app
        .read()?
        .prepare_cached(
            "SELECT name,metric_type,COALESCE(unit,'') AS unit,COALESCE(description,'') AS help
            FROM metric_registry WHERE project_id=?",
        )?
        .query_map([&project.id], |row| {
            let kind: String = row.get("metric_type")?;
            let kind = match kind.as_str() {
                "histogram" | "gauge" | "counter" => kind.as_str(),
                _ => "unknown",
            };
            let help: String = row.get("help")?;
            let unit: String = row.get("unit")?;
            Ok((
                row.get("name")?,
                json!([{"type": kind, "help": help, "unit": unit}]),
            ))
        })?
        .collect::<rusqlite::Result<BTreeMap<String, Value>>>()?;
    let asked = form.get("metric");
    if asked.is_empty() {
        metadata = metadata.into_iter().take(limit).collect();
    } else {
        // The exact name wins over one that is the same only once it is escaped.
        let found = metadata.remove(asked).or_else(|| {
            let mut others = metadata.into_iter();
            others.find(|(name, _)| escaped(name) == asked).map(|m| m.1)
        });
        metadata = found.map(|m| (asked.to_owned(), m)).into_iter().collect();
    }
    answer(metadata, vec![], vec![])
}

fn series(State(app): State<Arc<App>>, project: Project, form: Form) -> Answer {
    if form.all("match[]").next().is_none() {
        return Err(err(400, "no match[] parameter provided"));
    }
    let Found { series, warnings } = Found::read(&app, &project, &form, None)?;
    list(series, warnings, &form)
}

fn labels(State(app): State<Arc<App>>, project: Project, form: Form) -> Answer {
    let Found { series, warnings } = Found::read(&app, &project, &form, None)?;
    let names: BTreeSet<_> = series.iter().flat_map(|labels| labels.keys()).collect();
    list(names, warnings, &form)
}

fn label_values(
    State(app): State<Arc<App>>,
    project: Project,
    Path((_, name)): Path<(String, String)>,
    form: Form,
) -> Answer {
    let name = label_name(&name);
    let Found { series, warnings } = Found::read(&app, &project, &form, Some(&name))?;
    let values = series.iter().filter_map(|labels| labels.get(&name));
    let values: BTreeSet<_> = values.filter(|value| !value.is_empty()).collect();
    list(values, warnings, &form)
}

fn list(
    rows: impl IntoIterator<Item: Serialize>,
    mut warnings: Vec<String>,
    form: &Form,
) -> Answer {
    let mut rows: Vec<_> = rows.into_iter().collect();
    cut(&mut rows, limit(form)?, &mut warnings);
    answer(rows, warnings, vec![])
}

/// The series a metadata request selects.
struct Found {
    series: BTreeSet<Labels>,
    warnings: Vec<String>,
}

impl Found {
    /// `label` is the one whose values the request asks for.
    fn read(app: &App, project: &Project, form: &Form, label: Option<&str>) -> Result<Self> {
        limit(form)?;
        let end = moment(form, "end")?.unwrap_or_else(|| Utc::now().timestamp_millis());
        let start = moment(form, "start")?.unwrap_or(i64::MIN);
        if end < start {
            return Err(err(400, "end timestamp must not be before start time"));
        }
        let start = start.max(end.saturating_sub(MAX_RANGE));
        let mut selected = selectors(form)?;
        let mut names = store::Names::default();
        for matchers in &selected {
            names.add(matchers);
        }
        names.labels.extend(label.map(String::from));
        if selected.is_empty() {
            selected.push(store::matchers(&selector(r#"{__name__=~".+"}"#)?));
        }
        let deadline = Instant::now() + TIMEOUT;
        let late = |e: Error| e.or_overdue(deadline, err(503, TIMED_OUT));
        let db = app.view(Some(deadline))?;
        let none = Registry::new();
        let store =
            store::Store::new(&db, &project.id, start, end, 0, &none, names, true).map_err(late)?;
        let mut series = BTreeSet::new();
        let mut warnings = BTreeSet::new();
        for matchers in &selected {
            let found = store.select(matchers, "").map_err(late)?;
            if Instant::now() > deadline {
                return Err(err(503, TIMED_OUT));
            }
            warnings.extend(found.warnings.iter().cloned());
            series.extend(found.floats.iter().map(|(labels, _)| labels.clone()));
            series.extend(found.hists.iter().map(|(labels, _)| labels.clone()));
            if series.len() > store::MAX_METADATA_SERIES {
                warnings.insert(format!(
                    "PromQL warning: more than {0} series match; the answer covers the first {0}",
                    store::MAX_METADATA_SERIES
                ));
            }
            while series.len() > store::MAX_METADATA_SERIES {
                series.pop_last();
            }
        }
        Ok(Self {
            series,
            warnings: warnings.into_iter().collect(),
        })
    }
}

fn selectors(form: &Form) -> Result<Vec<Vec<Matcher>>> {
    let sent = form.all("match[]").count();
    if sent > MAX_SELECTORS {
        return Err(err(
            400,
            &format!("{sent} match[] selectors were sent; send at most {MAX_SELECTORS}"),
        ));
    }
    form.all("match[]")
        .map(|text| Ok(store::matchers(&selector(text)?)))
        .collect()
}

fn instant(State(app): State<Arc<App>>, project: Project, form: Form) -> Answer {
    let at = moment(&form, "time")?.unwrap_or_else(|| Utc::now().timestamp_millis());
    run(&app, &project, &form, None, (at, at))
}

fn range(State(app): State<Arc<App>>, project: Project, form: Form) -> Answer {
    let bound = |name| moment(&form, name)?.ok_or_else(|| parameter(name, "missing"));
    let (start, end) = (bound("start")?, bound("end")?);
    if end < start {
        return Err(err(400, "end timestamp must not be before start time"));
    }
    if end.saturating_sub(start) > MAX_RANGE {
        return Err(err(400, "the time range must be at most 731 days"));
    }
    let step = duration(&form, "step")?.ok_or_else(|| parameter("step", "missing"))?;
    if step <= 0 {
        return Err(err(
            400,
            "zero or negative query resolution step widths are not accepted. Try a positive integer",
        ));
    }
    if step < 1_000_000 {
        return Err(err(400, "the query resolution step must be at least 1ms"));
    }
    if (end - start) as i128 * 1_000_000 / step as i128 > MAX_POINTS as i128 {
        return Err(err(
            400,
            "exceeded maximum resolution of 11000 points per timeseries. Try decreasing the query resolution (?step=XX)",
        ));
    }
    run(&app, &project, &form, Some(step / 1_000_000), (start, end))
}

/// Evaluates the query at every `step` between the bounds, or once when there is no step.
fn run(
    app: &App,
    project: &Project,
    form: &Form,
    step: Option<i64>,
    (start, end): (i64, i64),
) -> Answer {
    let instant = step.is_none();
    let query = form.get("query");
    if query.trim().is_empty() {
        return Err(parameter("query", "empty query"));
    }
    let limit = limit(form)?;
    let lookback = match duration(form, "lookback_delta")? {
        None | Some(0) => 300_000,
        Some(d) if d < 0 => return Err(parameter("lookback_delta", "must be positive")),
        Some(d) => (d / 1_000_000).max(1),
    };
    let timeout = match duration(form, "timeout")? {
        None => TIMEOUT,
        Some(d) if d <= 0 => return Err(parameter("timeout", "must be positive")),
        Some(d) => Duration::from_nanos(d as u64).min(TIMEOUT),
    };
    let deadline = Instant::now() + timeout;
    let registry = metrics::registry(app, &project.id)?;
    let left = deadline.saturating_duration_since(Instant::now());
    if left.is_zero() {
        return Err(err(503, TIMED_OUT));
    }
    let expr = parse_expr(query)?;
    let kind = expr.value_type();
    use parser::value::ValueType;
    if let Expr::StringLiteral(s) = &expr
        && instant
    {
        return answer(
            json!({"resultType":"string","result":[seconds(end),s.val]}),
            vec![],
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
        step: step.unwrap_or(1),
        lookback,
        timeout: left,
    };
    let db = app.view(Some(deadline))?;
    let span = crate::monitoring::span("promql query");
    crate::monitoring::attr("query", &format!("EVAL {expr}"));
    let (data, hist, notes) =
        engine::evaluate(&db, &project.id, &expr, None, &w, &Query::new(), &registry)
            .map_err(|e| e.or_overdue(deadline, err(503, TIMED_OUT)))?;
    drop(span);
    let (mut warnings, infos) = notes.into_texts();
    if instant
        && kind == ValueType::Scalar
        && let Some(&(_, v)) = data.values().flatten().next()
    {
        return answer(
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
    cut(&mut result, limit, &mut warnings);
    answer(
        json!({"resultType":if instant{"vector"}else{"matrix"},"result":result}),
        warnings,
        infos,
    )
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
}
