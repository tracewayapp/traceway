pub mod histogram;
use super::*;
use std::collections::{BTreeMap, BTreeSet};
use telemetry::params_from_iter;

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Item {
    name: String,
    aggregation: String,
    threshold: Option<f64>,
    tag_filters: Option<Query>,
    group_by: String,
    r#type: String,
    query: String,
    instant: bool,
}
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct RequestBody {
    queries: Vec<Item>,
    from: DateTime<Utc>,
    to: DateTime<Utc>,
    #[serde(default)]
    interval_minutes: i64,
    #[serde(default)]
    whole_range: bool,
}
pub const MAX_GROUPS: usize = 200;
const TIMEOUT: Duration = Duration::from_secs(30);

fn too_slow() -> Error {
    err(
        504,
        "metric query timed out after 30s; narrow the time range or send fewer queries",
    )
}
fn timed_out(deadline: Instant) -> Result<()> {
    if Instant::now() > deadline {
        return Err(too_slow());
    }
    Ok(())
}

/// The ClickHouse table a chart over this many seconds reads: raw points up to 6
/// hours, then the minute, hour and day rollups.
fn rollup_table(seconds: i64) -> &'static str {
    if seconds <= 21600 {
        "metric_points"
    } else if seconds <= 259200 {
        "metric_points_1m"
    } else if seconds <= 2592000 {
        "metric_points_1h"
    } else {
        "metric_points_1d"
    }
}

/// rate never reads the day rollup, and buckets no finer than the rollup it reads.
fn rate_source(table: &'static str, minutes: i64) -> (&'static str, i64, i64) {
    let table = if table == "metric_points_1d" {
        "metric_points_1h"
    } else {
        table
    };
    let step = match table {
        "metric_points_1m" => 1,
        "metric_points_1h" => 60,
        _ => 0,
    };
    (table, minutes.max(step), 10 + step)
}

pub fn validate(from: DateTime<Utc>, to: DateTime<Utc>) -> Result<()> {
    if to < from {
        return Err(validation("to must not be before from"));
    }
    if to - from > chrono::Duration::days(731) {
        return Err(validation("the time range must be at most 731 days"));
    }
    Ok(())
}
pub(super) fn registry(app: &App, id: &str) -> Result<BTreeMap<String, (String, String)>> {
    Ok(app
        .read()?
        .prepare_cached(
            "SELECT name,metric_type,coalesce(unit,'') FROM metric_registry WHERE project_id=?",
        )?
        .query_map([id], |r| Ok((r.get(0)?, (r.get(1)?, r.get(2)?))))?
        .collect::<rusqlite::Result<_>>()?)
}
pub fn query(app: &App, c: &Call, id: &str) -> Result {
    execute(app, id, &c.body, false)
}
/// A shared dashboard hides why a stored query was refused, except for a metric that is not a
/// distribution, as Go does.
pub fn execute(app: &App, id: &str, body: &[u8], hidden: bool) -> Result {
    run(app, id, body, hidden).map_err(|e| {
        if hidden
            && e.status() == 422
            && !e.message().contains(" needs a distribution metric, and ")
        {
            validation("This widget's query could not be evaluated.")
        } else {
            e
        }
    })
}
fn run(app: &App, id: &str, body: &[u8], hidden: bool) -> Result {
    let deadline = Instant::now() + TIMEOUT;
    let q: RequestBody = parse(body)?;
    if q.queries.is_empty() {
        return Err(invalid());
    }
    if q.queries.len() > 50 {
        return Err(validation(
            "a maximum of 50 queries can be requested at once",
        ));
    }
    validate(q.from, q.to)?;
    let seconds = (q.to - q.from).num_seconds();
    let mut interval = if q.whole_range {
        (seconds / 60 + 1).min(527040)
    } else {
        q.interval_minutes
    };
    if interval > 527040 {
        return Err(validation("intervalMinutes must be at most 527040"));
    }
    if interval <= 0 {
        interval = match seconds / 3600 {
            0..2 => 1,
            2..12 => 5,
            12..48 => 15,
            48..168 => 60,
            _ => 240,
        }
    }
    interval = interval.max((seconds + 119939) / 119940);
    let meta = registry(app, id)?;
    // The release before distributions registered them as gauges, and only the next client that
    // reports one upgrades its row.
    let stale = |i: &Item| {
        client_metrics::distribution(&i.name)
            && meta.get(&i.name).is_some_and(|m| m.0 != "histogram")
    };
    let client = q.queries.iter().any(stale)
        && app.read()?.query_row(
            "SELECT framework IN ('react','svelte','vuejs','jquery','react-native','flutter','ios','android') FROM projects WHERE id=?",
            [id],
            |r| r.get::<_, bool>(0),
        )?;
    let db = app.view(Some(deadline))?;
    let mut results = vec![];
    for item in &q.queries {
        timed_out(deadline)?;
        let filters = item.tag_filters.clone().unwrap_or_default();
        if filters.len() > 20 {
            return Err(validation(
                "a maximum of 20 tag filters can be applied per query",
            ));
        }
        if matches!(item.r#type.as_str(), "promql" | "logql" | "traceql") {
            let _span = monitoring::span(&format!("query {}", item.r#type));
            let options = query::Widget {
                from: q.from.timestamp_millis(),
                to: q.to.timestamp_millis(),
                minutes: interval,
                instant: q.whole_range,
                hidden,
                log: item.r#type == "logql",
                filters: &filters,
                registry: &meta,
                timeout: deadline.saturating_duration_since(Instant::now()),
            };
            if item.r#type == "traceql" {
                results.push(query::traceql_widget(
                    &db,
                    id,
                    &item.query,
                    (q.from, q.to),
                    query::Widget {
                        instant: q.whole_range || item.instant,
                        ..options
                    },
                )?);
                continue;
            }
            results.push(query::widget(&db, id, &item.query, options).map_err(
                |e| match e.status() {
                    503 => e.with_status(StatusCode::GATEWAY_TIMEOUT),
                    _ => e,
                },
            )?);
            continue;
        }
        if item.name.is_empty() {
            return Err(validation("every query needs a metric name"));
        }
        let mut name = format!(
            "query metric: {} agg={}",
            item.name,
            if item.aggregation.is_empty() {
                "avg"
            } else {
                &item.aggregation
            }
        );
        if !item.group_by.is_empty() {
            name += &format!(" group={}", item.group_by);
        }
        if !filters.is_empty() {
            name += &format!(" filters={}", filters.len());
        }
        let _span = monitoring::span(&name);
        let known = client_metrics::distribution(&item.name);
        let registered = meta.get(&item.name);
        let (kind, mut unit) = registered.cloned().unwrap_or_default();
        // A percentile of a metric nothing has reported yet is an empty chart, not a mistake: a
        // dashboard is installed before its data.
        let percentile = matches!(
            item.aggregation.as_str(),
            "p50" | "p75" | "p90" | "p95" | "p99" | "good_ratio"
        );
        if kind == "histogram"
            || known && (client || registered.is_none())
            || percentile && registered.is_none()
        {
            if unit.is_empty() {
                unit = client_metrics::catalog(&item.name)
                    .map_or("", |m| m.0)
                    .into()
            }
            results.push(
                histogram::query(&db, id, &q, item, interval, &unit, deadline)
                    .map_err(|e| e.or_overdue(deadline, too_slow()))?,
            );
            continue;
        }
        let mut args = vec![];
        let mut table = if cfg!(feature = "pgch") && item.aggregation != "last" {
            rollup_table(seconds)
        } else {
            "metric_points"
        };
        let mut minutes = interval;
        let mut lookback = 10;
        if item.aggregation == "rate" {
            (table, minutes, lookback) = rate_source(table, interval);
        }
        let step = minutes * 60;
        let bucket = if q.whole_range {
            "0.0".to_string()
        } else {
            telemetry::bucket(step)
        };
        let group = if item.group_by.is_empty() {
            "'__all__'".to_string()
        } else {
            args.push(format!("$.{}", json!(item.group_by)));
            // ClickHouse reads a missing tag as an empty one, which is named "(empty)" below.
            if cfg!(feature = "pgch") {
                telemetry::json_value("tags")
            } else {
                format!("coalesce({},'__all__')", telemetry::json_string("tags"))
            }
        };
        let mut source =
            format!("{table} WHERE project_id=? AND name=? AND recorded_at BETWEEN ? AND ?");
        args.extend([id.into(), item.name.clone()]);
        let rollup = table != "metric_points";
        let agg = match item.aggregation.as_str() {
            "avg" | "" if rollup => "sumMerge(sum_val)/countMerge(count_val)",
            "sum" if rollup => "sumMerge(sum_val)",
            "max" if rollup => "maxMerge(max_val)",
            "min" if rollup => "minMerge(min_val)",
            "count" if rollup => {
                unit = "count".into();
                "toFloat64(countMerge(count_val))"
            }
            "avg" | "" => "avg(value)",
            "sum" => "sum(value)",
            "max" => "max(value)",
            "min" => "min(value)",
            "last" if cfg!(feature = "pgch") => "argMax(value,recorded_at)",
            "last" if cfg!(feature = "duckdb") => "arg_max(value,recorded_at)",
            "last" => "value,max(recorded_at)",
            "count" => {
                unit = "count".into();
                "count(*)"
            }
            "rate" => {
                source = if cfg!(feature = "pgch") {
                    // A series is its sorted tags; a counter's rollup value is its largest.
                    let (value, group) = if rollup {
                        ("maxMerge(max_val)", " GROUP BY recorded_at,series")
                    } else {
                        ("value", "")
                    };
                    format!(
                        "(SELECT recorded_at,series AS tags,value-lagInFrame(value) OVER w AS delta,row_number() OVER w AS rn FROM (SELECT recorded_at,mapSort(tags) AS series,{value} AS value FROM {source}{group}) WINDOW w AS (PARTITION BY series ORDER BY recorded_at ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW)) WHERE rn>1 AND recorded_at>=?"
                    )
                } else {
                    format!(
                        "(SELECT recorded_at,tags,value-lag(value) OVER (PARTITION BY tags ORDER BY recorded_at) AS delta FROM {source}) WHERE recorded_at>=? AND delta IS NOT NULL"
                    )
                };
                args.push(stamp(q.from - chrono::Duration::minutes(lookback)));
                unit = match unit.as_str() {
                    "s" => "1".into(),
                    "" => "count/s".into(),
                    _ => format!("{unit}/s"),
                };
                // A counter reset counts as no increase, and its bucket is kept.
                "sum(CASE WHEN delta>0 THEN delta ELSE 0 END)"
            }
            "p50" | "p75" | "p90" | "p95" | "p99" | "good_ratio" => {
                return Err(validation(&format!(
                    "{} needs a distribution metric, and {} is not one",
                    item.aggregation, item.name
                )));
            }
            other => {
                return Err(validation(&format!(
                    "unknown aggregation {other:?}; use one of avg, min, max, sum, count, last, rate, p50, p75, p90, p95, p99, good_ratio"
                )));
            }
        };
        if item.aggregation == "rate" {
            args.extend([stamp(q.to), stamp(q.from)])
        } else {
            args.extend([stamp(q.from), stamp(q.to)])
        }
        for (k, v) in filters {
            source += &format!(" AND {}=?", telemetry::json_value("tags"));
            args.extend([format!("$.{}", json!(k)), v]);
        }
        let sql = format!(
            "SELECT {bucket} AS bucket,{group} AS label,{agg} FROM {source} GROUP BY label,bucket ORDER BY label,bucket LIMIT 402000"
        );
        let unread = |e: telemetry::Error| Error::from(e).or_overdue(deadline, too_slow());
        let mut stmt = db.prepare_cached(&sql).map_err(unread)?;
        let mut rows = stmt.query(params_from_iter(args)).map_err(unread)?;
        let mut series: BTreeMap<String, Vec<Value>> = BTreeMap::new();
        let mut truncated = false;
        while let Some(row) = rows.next().map_err(unread)? {
            timed_out(deadline)?;
            let mut label: String = row.get(1)?;
            if label.is_empty() {
                label = "(empty)".into()
            }
            if series.len() >= MAX_GROUPS && !series.contains_key(&label) {
                truncated = true;
                break;
            }
            let timestamp = if q.whole_range {
                q.from
            } else {
                DateTime::from_timestamp(row.get(0)?, 0).ok_or_else(invalid)?
            };
            let mut value: f64 = row.get(2)?;
            if item.aggregation == "rate" {
                value /= if q.whole_range { seconds.max(1) } else { step } as f64
            }
            series
                .entry(label)
                .or_default()
                .push(json!({"timestamp":timestamp,"value":value}));
        }
        let mut result = json!({"name":item.name,"unit":unit,"series":series});
        if truncated {
            result["truncatedGroups"] = json!(true)
        }
        results.push(result)
    }
    Ok(json!({"results":results,"intervalMinutes":interval}))
}
pub fn discover(app: &App, c: &Call, id: &str) -> Result {
    let instances = c.path.ends_with("/instances");
    let tags = c.path.ends_with("/tags");
    let key = if instances {
        "server_name"
    } else {
        get(&c.query, "key")
    };
    let name = get(&c.query, "name");
    if tags && (name.is_empty() || key.is_empty()) {
        return Err(err(400, "name and key query params are required"));
    }
    let (from, to) = if tags {
        (Utc::now() - chrono::Duration::days(7), Utc::now())
    } else {
        let to = date(get(&c.query, "to")).unwrap_or_else(|_| Utc::now());
        let from =
            date(get(&c.query, "from")).unwrap_or_else(|_| Utc::now() - chrono::Duration::days(7));
        validate(from, to)?;
        (from, to)
    };
    let meta = registry(app, id)?;
    let db = app.view(None)?;
    let _failing = monitoring::error_context(if tags {
        "failed to discover tag values"
    } else if instances {
        "failed to discover instances"
    } else {
        "failed to discover metrics"
    });
    let discovering = monitoring::span(&if tags {
        format!("discover tag values: {name}.{key}")
    } else if instances {
        "discover instances".into()
    } else if c.path == "metrics/discover/org" {
        format!("discover metrics: project {id}")
    } else {
        "discover metrics".into()
    });
    let mut names: BTreeMap<String, (bool, Vec<String>)> = BTreeMap::new();
    let mut values = BTreeSet::new();
    // ClickHouse lists a point metric's keys in groupUniqArrayArray's order, as Go reads them.
    let store_order = cfg!(feature = "pgch") && !tags && !instances;
    if store_order {
        let mut stmt = db.prepare("SELECT name,groupUniqArrayArray(mapKeys(tags)) FROM metric_points WHERE project_id=? AND recorded_at>=? AND recorded_at<=? GROUP BY name")?;
        let mut rows = stmt.query(telemetry::params![id, stamp(from), stamp(to)])?;
        while let Some(row) = rows.next()? {
            let keys: Value = row.get::<_, Value>(1)?;
            let keys = keys.as_array().into_iter().flatten();
            names.insert(
                row.get(0)?,
                (
                    false,
                    keys.filter_map(|k| k.as_str().map(String::from)).collect(),
                ),
            );
        }
    }
    let mut read = |table: &str, col: &str, from: DateTime<Utc>, histogram: bool| -> Result<()> {
        let mut stmt=db.prepare(&format!("SELECT DISTINCT name,{col} FROM {table} WHERE project_id=? AND recorded_at BETWEEN ? AND ?"))?;
        let mut rows = stmt.query(telemetry::params![id, stamp(from), stamp(to)])?;
        while let Some(row) = rows.next()? {
            let metric: String = row.get(0)?;
            let fields: Value = row.get::<_, Value>(1)?;
            if tags || instances {
                if (instances || name == metric)
                    && let Some(v) = fields[key].as_str()
                    && !v.is_empty()
                {
                    values.insert(v.to_string());
                }
            } else if let Some(fields) = fields.as_object() {
                let entry = names.entry(metric).or_default();
                // mergeDiscovered: a distribution replaces a point metric of the same name.
                if histogram && !entry.0 {
                    *entry = (true, vec![]);
                }
                if histogram == entry.0 {
                    for k in fields.keys() {
                        if !entry.1.contains(k) {
                            entry.1.push(k.clone())
                        }
                    }
                }
            }
        }
        Ok(())
    };
    if !store_order {
        read("metric_points", "tags", from, false)?
    }
    let (table, start) = histogram::discovery(from);
    if let Err(e) = read(table, &histogram::DIMENSIONS, start, true) {
        if c.path != "metrics/discover/org" {
            return Err(e);
        }
        monitoring::capture_error(
            &format!("failed to discover distribution metrics for project {id}"),
            &e.message(),
        )
    }
    drop(discovering);
    if instances {
        return Ok(json!({"instances":values}));
    }
    if tags {
        return Ok(json!({"values":go_list(values.into_iter().map(Value::from).collect())}));
    }
    let metrics = names
        .into_iter()
        .map(|(name, (histogram, mut keys))| {
            if histogram || !store_order {
                keys.sort()
            }
            let found = if histogram { "histogram" } else { "" };
            let (kind, unit) = meta
                .get(&name)
                .cloned()
                .unwrap_or((found.into(), String::new()));
            let mut metric = json!({"name":name,"tagKeys":keys});
            if !kind.is_empty() {
                metric["metricType"] = json!(kind)
            }
            if !unit.is_empty() {
                metric["unit"] = json!(unit)
            }
            metric
        })
        .collect::<Vec<_>>();
    Ok(json!({"metrics":go_list(metrics)}))
}

pub fn organization(app: &App, c: &Call, user: i64) -> Result {
    let org = get(&c.query, "organizationId")
        .parse::<i64>()
        .map_err(|_| err(400, "organizationId query param is required"))?;
    let ids = {
        let db = app.read()?;
        if !db
            .prepare("SELECT 1 FROM organization_users WHERE organization_id=? AND user_id=?")?
            .exists([org, user])?
        {
            return Err(err(404, "Organization not found"));
        }
        db.prepare("SELECT id FROM projects WHERE organization_id=? ORDER BY created_at LIMIT 26")?
            .query_map([org], |r| r.get::<_, String>(0))?
            .collect::<rusqlite::Result<Vec<_>>>()?
    };
    let mut merged = indexmap::IndexMap::<String, Value>::new();
    for id in ids.iter().take(25) {
        let response = match discover(app, c, id) {
            Ok(response) => response,
            Err(e) => {
                let context = format!("failed to discover metrics for project {id}");
                monitoring::capture_error(&context, &e.message());
                continue;
            }
        };
        for m in response["metrics"].as_array().into_iter().flatten() {
            let name = m["name"].as_str().unwrap_or_default();
            let entry = merged
                .entry(name.to_string())
                .or_insert_with(|| json!({"name":name,"tagKeys":m["tagKeys"],"projectIds":[]}));
            entry["projectIds"].as_array_mut().unwrap().push(json!(id));
            // Go reads the stores here, not the registry: only a distribution has a type.
            if m["metricType"] == "histogram" {
                entry["metricType"] = json!("histogram");
            }
        }
    }
    Ok(json!({"metrics":merged.into_values().collect::<Vec<_>>(),"truncated":ids.len()>25}))
}

pub fn update(app: &App, c: &Call, project: &account::Project) -> Result {
    if project.readonly {
        return Err(err(403, "Access denied"));
    }
    #[derive(Deserialize, Default)]
    #[serde(default, rename_all = "camelCase")]
    struct Update {
        name: String,
        metric_type: String,
        unit: String,
        description: String,
    }
    let u: Update = parse(&c.body)?;
    if u.name.is_empty() {
        return Err(invalid());
    }
    if !matches!(u.metric_type.as_str(), "" | "gauge" | "counter") {
        return Err(err(400, "metricType must be 'gauge' or 'counter'"));
    }
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let row=tx.query_row("UPDATE metric_registry SET metric_type=CASE WHEN metric_type='histogram' OR ?='' THEN metric_type ELSE ? END,unit=coalesce(nullif(?,''),unit),description=? WHERE project_id=? AND name=? RETURNING id,metric_type,unit,created_at",params![u.metric_type,u.metric_type,u.unit,u.description,project.id,u.name],|r|Ok(json!({
        "id":r.get::<_,i64>(0)?,"projectId":project.id,"name":u.name,"metricType":r.get::<_,String>(1)?,"unit":r.get::<_,Option<String>>(2)?.unwrap_or_default(),"description":u.description,"createdAt":display_date(r.get(3)?)
    }))).optional()?.ok_or(err(404,"metric not found in registry"))?;
    tx.commit()?;
    Ok(row)
}

pub fn exemplars(app: &App, c: &Call, id: &str) -> Result {
    #[derive(Deserialize)]
    #[serde(rename_all = "camelCase")]
    struct Request {
        name: String,
        from: DateTime<Utc>,
        to: DateTime<Utc>,
        tag_filters: Option<Query>,
    }
    let req: Request = parse(&c.body)?;
    if req.name.is_empty() {
        return Err(invalid());
    }
    validate(req.from, req.to)?;
    let tags = req.tag_filters.unwrap_or_default();
    if tags.len() > 20 {
        return Err(validation(
            "a maximum of 20 tag filters can be applied per query",
        ));
    }
    let mut args = vec![
        id.to_string(),
        req.name.clone(),
        stamp(req.from),
        stamp(req.to),
    ];
    let mut sql="SELECT recorded_at,dims,value,session_id,target FROM metric_exemplars WHERE project_id=? AND name=? AND recorded_at BETWEEN ? AND ?".to_string();
    for (k, v) in tags {
        sql += &format!(" AND {}=?", telemetry::json_value("dims"));
        args.extend([format!("$.{}", json!(k)), v]);
    }
    sql += " ORDER BY value DESC LIMIT 20";
    let db = app.view(None)?;
    let mut stmt = db.prepare(&sql)?;
    let mut rows = stmt.query(params_from_iter(args))?;
    let mut items = vec![];
    while let Some(row) = rows.next()? {
        let mut item = json!({"name":req.name,"recordedAt":display_date(row.get(0)?),"dims":row.get::<_, Value>(1)?,"value":row.get::<_,f64>(2)?,"sessionId":row.get::<_,String>(3)?});
        let target: String = row.get(4)?;
        if !target.is_empty() {
            item["target"] = json!(target)
        }
        items.push(item)
    }
    Ok(json!({"exemplars":items}))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_rollups_past_six_hours() {
        assert_eq!(rollup_table(6 * 3600), "metric_points");
        assert_eq!(rollup_table(6 * 3600 + 1), "metric_points_1m");
        assert_eq!(rollup_table(72 * 3600 + 1), "metric_points_1h");
        assert_eq!(rollup_table(720 * 3600 + 1), "metric_points_1d");
        assert_eq!(rate_source("metric_points", 1), ("metric_points", 1, 10));
        assert_eq!(
            rate_source("metric_points_1m", 5),
            ("metric_points_1m", 5, 11)
        );
        assert_eq!(
            rate_source("metric_points_1d", 15),
            ("metric_points_1h", 60, 70)
        );
        assert!(timed_out(Instant::now() + TIMEOUT).is_ok());
        let late = timed_out(Instant::now() - Duration::from_secs(1)).unwrap_err();
        assert_eq!(late.status(), 504);
        let failed = |until| err(500, "code: 159").or_overdue(until, too_slow());
        assert_eq!(
            failed(Instant::now() - Duration::from_secs(1)).message(),
            late.message()
        );
        assert_eq!(failed(Instant::now() + TIMEOUT).status(), 500);
    }
}
