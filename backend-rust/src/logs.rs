use super::*;
use gobind::Go;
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
    from_date: DateTime<Utc>,
    to_date: DateTime<Utc>,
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
}
macro_rules! filter {
    ($($more:expr),*) => {
        &[
            ("fromDate", Go::Time),
            ("toDate", Go::Time),
            ("search", Go::Text),
            ("searchType", Go::Text),
            ("minSeverity", Go::Byte),
            ("serviceName", Go::Text),
            ("traceId", Go::Text),
            ("wholeTrace", Go::Flag),
            ("spanId", Go::Text),
            ("scopeName", Go::Text),
            ("body", Go::Text),
            (
                "attributeFilters",
                Go::Rows(
                    "LogAttributeFilterRequest",
                    &[
                        ("scope", Go::Text),
                        ("key", Go::Text),
                        ("value", Go::Text),
                        ("exclude", Go::Flag),
                        ("contains", Go::Flag),
                        ("exists", Go::Flag),
                    ],
                ),
            ),
            $($more),*
        ]
    };
}
const SEARCH: gobind::Fields = filter![
    ("orderBy", Go::Text),
    ("sortDirection", Go::Text),
    ("pagination", Go::Page("LogPaginationParams", 500))
];
const HISTOGRAM: gobind::Fields = filter![("maxBuckets", Go::Int)];
const CHART: gobind::Fields = filter![
    (
        "attribute",
        Go::Nested("LogAttributeRef", &[("scope", Go::Text), ("key", Go::Text)])
    ),
    ("maxBuckets", Go::Int),
    ("bins", Go::Int)
];
fn log_row(r: &telemetry::Row) -> telemetry::Result<Value> {
    let s = |name: &str| r.get::<_, String>(name);
    let attrs = |name: &str| -> telemetry::Result<Value> {
        let v: Value = r.get::<_, crate::go_json::Column>(name)?.0;
        // clickhouse-go scans an empty Map into an empty Go map, never nil.
        Ok(if v == json!({}) && !cfg!(feature = "pgch") {
            Value::Null
        } else {
            v
        })
    };
    Ok(
        json!({"id":s("id")?,"projectId":s("project_id")?,"timestamp":display_date(s("timestamp")?),
        "traceId":s("trace_id")?,"spanId":s("span_id")?,"traceFlags":r.get::<_,u8>("trace_flags")?,
        "severityText":s("severity_text")?,"severityNumber":r.get::<_,u8>("severity_number")?,
        "serviceName":s("service_name")?,"body":s("body")?,
        "resourceSchemaUrl":s("resource_schema_url")?,"resourceAttributes":attrs("resource_attributes")?,
        "scopeSchemaUrl":s("scope_schema_url")?,"scopeName":s("scope_name")?,"scopeVersion":s("scope_version")?,
        "scopeAttributes":attrs("scope_attributes")?,"logAttributes":attrs("log_attributes")?}),
    )
}
pub fn query(app: &App, c: &Call, p: &account::Project) -> Result {
    let chart = c.path.starts_with("logs/attribute-");
    let histogram = c.path.ends_with("/histogram");
    if let Ok(Value::Object(body)) = decode(&c.body) {
        for key in ["distributedTraceId", "excludeTraceId"] {
            if body.contains_key(key) {
                return Err(err(
                    400,
                    &format!("{key} is no longer supported; use traceId to select one trace"),
                ));
            }
        }
    }
    let (name, fields) = if chart {
        ("LogAttributeChartRequest", CHART)
    } else if histogram {
        ("LogHistogramRequest", HISTOGRAM)
    } else {
        ("LogSearchRequest", SEARCH)
    };
    let top = "map[string]jsontext.Value";
    let req = gobind::bind_as(&c.body, name, "request", top, fields)?;
    let mut q: Search = serde_json::from_value(req.clone()).map_err(|_| invalid())?;
    let Page { page, page_size } = q.pagination;
    let (from, to) = (q.from_date, q.to_date);
    if (histogram || chart) && to < from {
        return Err(validation("toDate must not be before fromDate"));
    }
    if chart {
        charts::target(&req)?;
    }
    if !q.trace_id.is_empty() {
        q.trace_id = q.trace_id.trim().replace('-', "").to_lowercase();
        if !spans::valid_trace(&q.trace_id) {
            return Err(err(400, "invalid traceId"));
        }
    }
    let range = format!("{:.0}", (to - from).num_milliseconds() as f64 / 1000.);
    let filters = q.attribute_filters.len().to_string();
    let body_search = !q.search.is_empty() && matches!(q.search_type.as_str(), "" | "body");
    let trace_filter = !q.trace_id.is_empty();
    let selector = q.min_severity > 0
        || !q.attribute_filters.is_empty()
        || [
            &q.service_name,
            &q.trace_id,
            &q.span_id,
            &q.scope_name,
            &q.body,
        ]
        .iter()
        .any(|s| !s.is_empty());
    if !q.search.is_empty()
        && matches!(q.search_type.as_str(), "" | "body")
        && !selector
        && to - from > chrono::Duration::minutes(1445)
    {
        return Err(validation(
            "Body search over more than 24 hours requires a filter (service, severity, trace, or attribute). Narrow the time range or add a filter to continue.",
        ));
    }
    if q.whole_trace && q.trace_id.is_empty() {
        return Err(err(400, "wholeTrace requires a traceId"));
    }
    let projects = if q.whole_trace {
        app.read()?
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
        let expr = telemetry::json_value(col);
        args.push(format!("$.{}", json!(f.key)));
        if f.exists {
            let not = if f.exclude { "NOT " } else { "" };
            sql += &format!(" AND {not}{}", telemetry::json_has(col));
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
                sql += &if cfg!(feature = "pgch") && token {
                    " AND hasToken(body, ?)".into()
                } else {
                    like("body")
                };
            }
        }
        args.push(search);
    }
    let until = Instant::now() + charts::LIMIT;
    let db = app.view(chart.then_some(until))?;
    if chart {
        let source = format!("log_records WHERE {sql}");
        let _failing = monitoring::error_context("error charting log attribute");
        if c.path.ends_with("series") {
            let step = interval(
                from.timestamp(),
                to.timestamp(),
                req["maxBuckets"].as_i64().unwrap_or_default(),
            );
            return monitoring::spanned(
                "charting log attribute",
                &[
                    ("logs.range_seconds", &range),
                    ("logs.chart_step_seconds", &step.to_string()),
                    ("logs.attribute_filter_count", &filters),
                ],
                || charts::query(&db, c, &req, &source, args, (from, to), until),
            );
        }
        return monitoring::spanned(
            "charting log attribute distribution",
            &[
                ("logs.range_seconds", &range),
                ("logs.attribute_filter_count", &filters),
            ],
            || charts::query(&db, c, &req, &source, args, (from, to), until),
        );
    }
    if histogram {
        let _failing = monitoring::error_context("error loading log histogram");
        let step = interval(from.timestamp(), to.timestamp(), q.max_buckets);
        return monitoring::spanned(
            "loading log histogram",
            &[
                ("logs.range_seconds", &range),
                ("logs.histogram_step_seconds", &step.to_string()),
                ("logs.attribute_filter_count", &filters),
            ],
            || {
                distribution(
                    &db,
                    &sql,
                    &args,
                    from.timestamp(),
                    to.timestamp(),
                    q.max_buckets,
                )
            },
        );
    }
    let _loading = monitoring::span("loading logs");
    let _failing = monitoring::error_context("error loading logs");
    for (key, value) in [
        ("logs.range_seconds", range),
        ("logs.trace_filter", trace_filter.to_string()),
        ("logs.body_search", body_search.to_string()),
        ("logs.attribute_filter_count", filters),
        ("logs.page", page.to_string()),
        ("logs.page_size", page_size.to_string()),
    ] {
        monitoring::attr(key, &value);
    }
    // Go's repositories name their reads per store: SQLite and ClickHouse count, then fetch; DuckDB
    // reads both in one windowed query.
    let (count_span, fetch_span) = if cfg!(feature = "duckdb") {
        ("", "")
    } else {
        ("logs.count", "logs.fetch")
    };
    let both = cfg!(feature = "duckdb").then(|| monitoring::span("logs.fetch_and_count"));
    let count: i64 = monitoring::spanned(count_span, &[], || {
        db.query_row(
            &format!("SELECT count(*) FROM log_records WHERE {sql}"),
            params_from_iter(&args),
            |r| r.get(0),
        )
    })?;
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
    let rows: Vec<Value> = if count == 0 {
        vec![]
    } else {
        monitoring::spanned(fetch_span, &[], || {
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
            .collect::<telemetry::Result<_>>()
        })?
    };
    drop(both);
    let _decode = ((count > 0 || cfg!(feature = "duckdb")) && !cfg!(feature = "pgch"))
        .then(|| monitoring::span("logs.decode_rows"));
    // SQLite returns nothing when nothing matched, ClickHouse an empty page as nil, DuckDB always a list.
    let data = if rows.is_empty()
        && (cfg!(feature = "pgch") || (count == 0 && !cfg!(feature = "duckdb")))
    {
        Value::Null
    } else {
        Value::Array(rows)
    };
    Ok(
        json!({"data":data,"pagination":{"page":page,"pageSize":page_size,"total":count,"totalPages":(count+page_size-1)/page_size}}),
    )
}
/// The level the dashboard's badge shows: the severity text when it names one, else the number's range.
pub const LEVEL_SQL: &str = "CASE WHEN UPPER(severity_text) IN ('FATAL','CRITICAL') THEN 6 WHEN UPPER(severity_text)='ERROR' THEN 5 WHEN UPPER(severity_text) IN ('WARN','WARNING') THEN 4 WHEN UPPER(severity_text)='INFO' THEN 3 WHEN UPPER(severity_text)='DEBUG' THEN 2 WHEN UPPER(severity_text)='TRACE' THEN 1 WHEN severity_number>=21 THEN 6 WHEN severity_number>=17 THEN 5 WHEN severity_number>=13 THEN 4 WHEN severity_number>=9 THEN 3 WHEN severity_number>=5 THEN 2 WHEN severity_number>=1 THEN 1 ELSE 0 END";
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
    let seconds = telemetry::epoch("timestamp");
    // Dividing integers rounds down in SQLite alone.
    let slot = if cfg!(any(feature = "duckdb", feature = "pgch")) {
        format!("CAST(floor({seconds}/{step}) AS BIGINT)")
    } else {
        format!("{seconds}/{step}")
    };
    let mut stmt = db.prepare(&format!(
        "SELECT {slot} AS slot,{LEVEL_SQL} AS level,count(*) FROM log_records WHERE {sql} GROUP BY slot,level"
    ))?;
    let mut rows = stmt.query(params_from_iter(args))?;
    while let Some(row) = rows.next()? {
        let level = [
            "unknown", "trace", "debug", "info", "warn", "error", "fatal",
        ][row.get::<_, usize>(1)?];
        let n: i64 = row.get(2)?;
        if let Some(b) = buckets.get_mut((row.get::<_, i64>(0)? - first) as usize) {
            b[level] = json!(n);
            total += n;
        }
    }
    Ok(json!({"intervalSeconds":step,"total":total,"buckets":buckets}))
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
