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
        .db()?
        .prepare_cached(
            "SELECT name,metric_type,coalesce(unit,'') FROM metric_registry WHERE project_id=?",
        )?
        .query_map([id], |r| Ok((r.get(0)?, (r.get(1)?, r.get(2)?))))?
        .collect::<rusqlite::Result<_>>()?)
}
pub fn query(app: &App, c: &Call, id: &str) -> Result {
    execute(app, id, &c.body, false)
}
pub fn execute(app: &App, id: &str, body: &[u8], hidden: bool) -> Result {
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
    let db = app.store()?;
    let mut results = vec![];
    for item in &q.queries {
        let filters = item.tag_filters.clone().unwrap_or_default();
        if filters.len() > 20 {
            return Err(validation(
                "a maximum of 20 tag filters can be applied per query",
            ));
        }
        if matches!(item.r#type.as_str(), "promql" | "logql") {
            results.push(
                query::widget(
                    &db,
                    id,
                    &item.query,
                    query::Widget {
                        from: q.from.timestamp_millis(),
                        to: q.to.timestamp_millis(),
                        minutes: interval,
                        instant: q.whole_range,
                        hidden,
                        log: item.r#type == "logql",
                        filters: &filters,
                        registry: &meta,
                    },
                )
                .map_err(|e| {
                    if hidden {
                        validation("Unable to run the query")
                    } else {
                        e
                    }
                })?,
            );
            continue;
        }
        if item.name.is_empty() {
            return Err(validation("every query needs a metric name"));
        }
        let (kind, mut unit) = meta.get(&item.name).cloned().unwrap_or_default();
        if kind == "histogram" {
            results.push(histogram::query(&db, id, &q, item, interval, &unit)?);
            continue;
        }
        let mut args = vec![];
        let step = interval * 60;
        let bucket = if q.whole_range {
            "0.0".to_string()
        } else {
            telemetry::bucket(step)
        };
        let group = if item.group_by.is_empty() {
            "'__all__'".to_string()
        } else {
            args.push(format!("$.{}", json!(item.group_by)));
            format!("coalesce({},'__all__')", telemetry::json_string("tags"))
        };
        let mut source =
            "metric_points WHERE project_id=? AND name=? AND recorded_at BETWEEN ? AND ?"
                .to_string();
        args.extend([id.into(), item.name.clone()]);
        let agg = match item.aggregation.as_str() {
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
                source = format!(
                    "(SELECT recorded_at,tags,value-lag(value) OVER (PARTITION BY tags ORDER BY recorded_at) AS delta FROM {source}) WHERE recorded_at>=? AND delta>=0"
                );
                args.push(stamp(q.from - chrono::Duration::minutes(10)));
                unit = match unit.as_str() {
                    "s" => "1".into(),
                    "" => "count/s".into(),
                    _ => format!("{unit}/s"),
                };
                "sum(delta)"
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
            source += &format!(" AND {}=?", telemetry::json_string("tags"));
            args.extend([format!("$.{}", json!(k)), v]);
        }
        let sql = format!(
            "SELECT {bucket} AS bucket,{group} AS label,{agg} FROM {source} GROUP BY label,bucket ORDER BY label,bucket LIMIT 402000"
        );
        let mut stmt = db.prepare_cached(&sql)?;
        let mut rows = stmt.query(params_from_iter(args))?;
        let mut series: BTreeMap<String, Vec<Value>> = BTreeMap::new();
        let mut truncated = false;
        while let Some(row) = rows.next()? {
            let mut label: String = row.get(1)?;
            if label.is_empty() {
                label = "(empty)".into()
            }
            if series.len() >= 200 && !series.contains_key(&label) {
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
    let to = date(get(&c.query, "to")).unwrap_or_else(|_| Utc::now());
    let from =
        date(get(&c.query, "from")).unwrap_or_else(|_| Utc::now() - chrono::Duration::days(7));
    validate(from, to)?;
    let meta = registry(app, id)?;
    let db = app.store()?;
    let mut names: BTreeMap<String, BTreeSet<String>> = BTreeMap::new();
    let mut values = BTreeSet::new();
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
    for (table, col) in [
        ("metric_points", "tags"),
        ("metric_histograms", histogram::dimensions()),
    ] {
        let mut stmt=db.prepare(&format!("SELECT DISTINCT name,{col} FROM {table} WHERE project_id=? AND recorded_at BETWEEN ? AND ?"))?;
        let mut rows = stmt.query(telemetry::params![id, stamp(from), stamp(to)])?;
        while let Some(row) = rows.next()? {
            let metric: String = row.get(0)?;
            let fields: Value = row.get(1)?;
            if tags || instances {
                if (instances || name == metric)
                    && let Some(v) = fields[key].as_str()
                    && !v.is_empty()
                {
                    values.insert(v.to_string());
                }
            } else if let Some(fields) = fields.as_object() {
                names
                    .entry(metric)
                    .or_default()
                    .extend(fields.keys().cloned())
            }
        }
    }
    if instances {
        return Ok(json!({"instances":values}));
    }
    if tags {
        return Ok(json!({"values":values}));
    }
    let metrics = names
        .into_iter()
        .map(|(name, keys)| {
            let (kind, unit) = meta
                .get(&name)
                .cloned()
                .unwrap_or(("gauge".into(), String::new()));
            json!({"name":name,"tagKeys":keys,"metricType":kind,"unit":unit})
        })
        .collect::<Vec<_>>();
    Ok(json!({"metrics":metrics}))
}

pub fn organization(app: &App, c: &Call, user: i64) -> Result {
    let org = get(&c.query, "organizationId")
        .parse::<i64>()
        .map_err(|_| err(400, "organizationId query param is required"))?;
    let ids = {
        let db = app.db()?;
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
    let mut merged = BTreeMap::new();
    for id in ids.iter().take(25) {
        let response = discover(app, c, id)?;
        for m in response["metrics"].as_array().into_iter().flatten() {
            let name = m["name"].as_str().unwrap_or_default();
            let entry = merged
                .entry(name.to_string())
                .or_insert_with(|| json!({"name":name,"tagKeys":m["tagKeys"],"projectIds":[]}));
            entry["projectIds"].as_array_mut().unwrap().push(json!(id));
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
        "id":r.get::<_,i64>(0)?,"projectId":project.id,"name":u.name,"metricType":r.get::<_,String>(1)?,"unit":r.get::<_,Option<String>>(2)?.unwrap_or_default(),"createdAt":display_date(r.get(3)?),"description":u.description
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
        sql += &format!(" AND {}=?", telemetry::json_string("dims"));
        args.extend([format!("$.{}", json!(k)), v]);
    }
    sql += " ORDER BY value DESC LIMIT 20";
    let db = app.store()?;
    let mut stmt = db.prepare(&sql)?;
    let mut rows = stmt.query(params_from_iter(args))?;
    let mut items = vec![];
    while let Some(row) = rows.next()? {
        let mut item = json!({"name":req.name,"recordedAt":display_date(row.get(0)?),"dims":row.get::<_,Value>(1)?,"value":row.get::<_,f64>(2)?,"sessionId":row.get::<_,String>(3)?});
        let target: String = row.get(4)?;
        if !target.is_empty() {
            item["target"] = json!(target)
        }
        items.push(item)
    }
    Ok(json!({"exemplars":items}))
}
