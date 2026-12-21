use super::*;
use telemetry::params_from_iter;

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Filter {
    scope: String,
    key: String,
    value: String,
    exclude: bool,
    contains: bool,
    exists: bool,
}
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Page {
    page: i64,
    page_size: i64,
}
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Search {
    from_date: String,
    to_date: String,
    service_name: String,
    scope_name: String,
    span_id: String,
    trace_id: String,
    whole_trace: bool,
    min_severity: u8,
    body: String,
    attribute_filters: Vec<Filter>,
    search: String,
    search_type: String,
    order_by: String,
    sort_direction: String,
    pagination: Page,
    max_buckets: i64,
    #[serde(flatten)]
    extra: HashMap<String, Value>,
}
fn log_row(r: &telemetry::Row) -> telemetry::Result<Value> {
    let s = |name: &str| r.get::<_, String>(name);
    let attrs = |name: &str| -> telemetry::Result<Value> {
        let v: Value = r.get(name)?;
        Ok(if v == json!({}) { Value::Null } else { v })
    };
    Ok(
        json!({"id":s("id")?,"projectId":s("project_id")?,"timestamp":display_date(s("timestamp")?),
        "traceId":s("trace_id")?,"spanId":s("span_id")?,"traceFlags":r.get::<_,u8>("trace_flags")?,
        "severityText":s("severity_text")?,"severityNumber":r.get::<_,u8>("severity_number")?,
        "serviceName":s("service_name")?,"body":s("body")?,"scopeName":s("scope_name")?,"scopeVersion":s("scope_version")?,
        "resourceSchemaUrl":s("resource_schema_url")?,"scopeSchemaUrl":s("scope_schema_url")?,
        "logAttributes":attrs("log_attributes")?,"scopeAttributes":attrs("scope_attributes")?,"resourceAttributes":attrs("resource_attributes")?}),
    )
}
pub fn query(app: &App, c: &Call, p: &account::Project) -> Result {
    let mut q: Search = parse(&c.body)?;
    let chart = c.path.starts_with("logs/attribute-");
    let histogram = c.path.ends_with("/histogram");
    for key in ["distributedTraceId", "excludeTraceId"] {
        if q.extra.contains_key(key) {
            return Err(err(
                400,
                &format!("{key} is no longer supported; use traceId to select one trace"),
            ));
        }
    }
    let Page { page, page_size } = q.pagination;
    if !histogram && !chart && (page < 1 || !(1..=500).contains(&page_size)) {
        return Err(invalid());
    }
    let from = date(&q.from_date)?;
    let to = date(&q.to_date)?;
    if (histogram || chart) && to < from {
        return Err(validation("toDate must not be before fromDate"));
    }
    if !q.trace_id.is_empty() {
        q.trace_id = Uuid::parse_str(&q.trace_id)
            .ok()
            .filter(|v| !v.is_nil())
            .ok_or(err(400, "invalid traceId"))?
            .simple()
            .to_string();
    }
    if q.whole_trace && q.trace_id.is_empty() {
        return Err(err(400, "wholeTrace requires a traceId"));
    }
    let projects = if q.whole_trace {
        app.db()?
            .prepare("SELECT id FROM projects WHERE organization_id=?")?
            .query_map([p.org], |r| r.get(0))?
            .collect::<rusqlite::Result<Vec<String>>>()?
    } else {
        vec![p.id.clone()]
    };
    let mut sql = format!(
        "project_id IN ({}) AND timestamp>=? AND timestamp<=?",
        vec!["?"; projects.len()].join(",")
    );
    let mut args = projects;
    args.extend([stamp(from), stamp(to)]);
    if q.min_severity > 0 {
        sql += " AND severity_number>=?";
        args.push(q.min_severity.to_string());
    }
    for (col, val) in [
        ("service_name", q.service_name),
        ("scope_name", q.scope_name),
        ("trace_id", q.trace_id.clone()),
        ("span_id", q.span_id),
        ("body", q.body),
    ] {
        if !val.is_empty() {
            sql += &format!(" AND {col}=?");
            args.push(val);
        }
    }
    for f in q.attribute_filters {
        if f.key.is_empty() {
            continue;
        }
        let col = match f.scope.as_str() {
            "resource" => "resource_attributes",
            "scope" => "scope_attributes",
            "log" => "log_attributes",
            _ => continue,
        };
        let expr = telemetry::json_string(col);
        args.push(format!("$.{}", json!(f.key)));
        if f.exists {
            sql += &format!(" AND {expr} IS {}NULL", if f.exclude { "" } else { "NOT " });
        } else {
            args.push(f.value);
            sql += &match (f.contains, f.exclude) {
                (true, exclude) => format!(
                    " AND instr(lower(coalesce({expr},'')),lower(?)) {} 0",
                    if exclude { "=" } else { ">" }
                ),
                (false, true) => format!(" AND coalesce({expr},'')<>?"),
                _ => format!(" AND {expr}=?"),
            };
        }
    }
    if !q.search.is_empty() && !(q.search_type == "trace" && !q.trace_id.is_empty()) {
        let token = q.search.bytes().all(|b| b.is_ascii_alphanumeric());
        let mut search = q.search;
        let mut like = |column: &str| {
            if cfg!(feature = "pgch") {
                search = telemetry::like_pattern(&search);
                format!(" AND {column} ILIKE ?")
            } else {
                format!(" AND instr(lower({column}),lower(?))>0")
            }
        };
        match q.search_type.as_str() {
            "trace" => sql += " AND trace_id=?",
            "service" => sql += &like("service_name"),
            _ => {
                if args.len() == 3 && to - from > chrono::Duration::minutes(1445) {
                    return Err(validation(
                        "Body search over more than 24 hours requires a filter (service, severity, trace, or attribute). Narrow the time range or add a filter to continue.",
                    ));
                }
                sql += &if cfg!(feature = "pgch") && token {
                    " AND hasToken(body, ?)".into()
                } else {
                    like("body")
                };
            }
        }
        args.push(search);
    }
    let db = app.store()?;
    if chart {
        return charts::query(&db, c, &format!("log_records WHERE {sql}"), args, from, to);
    }
    if histogram {
        return distribution(
            &db,
            &sql,
            &args,
            from.timestamp(),
            to.timestamp(),
            q.max_buckets,
        );
    }
    let count: i64 = db.query_row(
        &format!("SELECT count(*) FROM log_records WHERE {sql}"),
        params_from_iter(&args),
        |r| r.get(0),
    )?;
    let order = match q.order_by.as_str() {
        "severity_number" | "service_name" => &q.order_by,
        _ => "timestamp",
    };
    let dir = if q.sort_direction.eq_ignore_ascii_case("asc") {
        "ASC"
    } else {
        "DESC"
    };
    let offset = (page - 1).checked_mul(page_size).ok_or_else(invalid)?;
    let data = if count == 0 {
        Value::Null
    } else {
        Value::Array(
            db.prepare_cached(&format!(
                "SELECT * FROM log_records WHERE {sql} ORDER BY {order} {dir},id LIMIT ? OFFSET ?"
            ))?
            .query_map(
                params_from_iter(
                    args.into_iter()
                        .chain([page_size.to_string(), offset.to_string()]),
                ),
                log_row,
            )?
            .collect::<telemetry::Result<_>>()?,
        )
    };
    Ok(
        json!({"data":data,"pagination":{"page":page,"pageSize":page_size,"total":count,"totalPages":(count+page_size-1)/page_size}}),
    )
}
fn distribution(
    db: &telemetry::Connection,
    sql: &str,
    args: &[String],
    from: i64,
    to: i64,
    max: i64,
) -> Result {
    let step = interval(from, to, max);
    let first = from.div_euclid(step);
    let mut buckets=(first..=to.div_euclid(step)).map(|n|json!({
        "start":DateTime::from_timestamp(n*step,0),"fatal":0,"error":0,"warn":0,"info":0,"debug":0,"trace":0,"unknown":0
    })).collect::<Vec<_>>();
    let mut total = 0;
    let mut stmt = db.prepare(&format!(
        "SELECT {},severity_text,severity_number FROM log_records WHERE {sql}",
        telemetry::epoch("timestamp")
    ))?;
    let mut rows = stmt.query(params_from_iter(args))?;
    while let Some(row) = rows.next()? {
        let bucket = row.get::<_, i64>(0)?.div_euclid(step) - first;
        let level = match row.get::<_, String>(1)?.to_ascii_lowercase().as_str() {
            "critical" | "fatal" => "fatal",
            "error" => "error",
            "warning" | "warn" => "warn",
            "info" => "info",
            "debug" => "debug",
            "trace" => "trace",
            _ => [
                "unknown", "trace", "debug", "info", "warn", "error", "fatal",
            ][row.get::<_, u8>(2)?.div_ceil(4).min(6) as usize],
        };
        if let Some(b) = buckets.get_mut(bucket as usize) {
            b[level] = json!(b[level].as_i64().unwrap_or(0) + 1);
            total += 1;
        }
    }
    Ok(json!({"total":total,"intervalSeconds":step,"buckets":buckets}))
}

pub fn interval(from: i64, to: i64, max: i64) -> i64 {
    let max = if max == 0 { 80 } else { max.clamp(10, 200) };
    let fits = |step: &i64| to.div_euclid(*step) - from.div_euclid(*step) < max;
    [
        1, 2, 5, 10, 15, 30, 60, 120, 300, 600, 900, 1800, 3600, 7200, 10800, 21600, 43200, 86400,
        172800, 604800,
    ]
    .into_iter()
    .find(fits)
    .unwrap_or_else(|| {
        let mut s = ((to - from) / 86400 / max + 1) * 86400;
        while !fits(&s) {
            s += 86400
        }
        s
    })
}
