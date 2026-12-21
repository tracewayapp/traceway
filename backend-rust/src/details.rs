use super::*;
pub mod graph;
use gobind::Go;
use std::collections::{BTreeMap, HashSet};

pub const FILTERS: Go = Go::Rows(
    "SessionAttributeFilter",
    &[
        ("key", Go::Text),
        ("value", Go::Text),
        ("exclude", Go::Flag),
        ("contains", Go::Flag),
    ],
);
pub const INSTANCES: gobind::Fields = &[
    ("fromDate", Go::Time),
    ("toDate", Go::Time),
    ("orderBy", Go::Text),
    ("sortDirection", Go::Text),
    ("pagination", gobind::PAGE),
];
const ENDPOINT: gobind::Fields = &[
    ("fromDate", Go::Time),
    ("toDate", Go::Time),
    ("orderBy", Go::Text),
    ("sortDirection", Go::Text),
    ("search", Go::Text),
    ("attributeFilters", FILTERS),
    ("pagination", gobind::PAGE),
];
const CHART: gobind::Fields = &[
    ("fromDate", Go::Time),
    ("toDate", Go::Time),
    ("metricType", Go::Text),
    ("intervalMinutes", Go::Int),
    ("search", Go::Text),
    ("rootFilter", Go::Text),
    ("methodFilter", Go::Text),
];
const METHODS: [&str; 9] = [
    "GET", "HEAD", "POST", "PUT", "DELETE", "CONNECT", "OPTIONS", "TRACE", "PATCH",
];
pub fn method(filter: &str) -> Result<String> {
    let method = filter.to_uppercase();
    if method.is_empty() || METHODS.contains(&method.as_str()) {
        return Ok(method);
    }
    Err(validation(
        "methodFilter must be an HTTP method such as GET or POST",
    ))
}

pub fn read(c: &Call) -> bool {
    if c.method != "POST" {
        return false;
    }
    match c.path.split('/').collect::<Vec<_>>().as_slice() {
        ["sessions" | "endpoints" | "tasks"]
        | ["endpoints", "chart" | "endpoint"]
        | ["tasks", "task"] => true,
        ["endpoints", "slow"] | [_, "grouped"] => false,
        ["endpoints" | "tasks", _] => true,
        ["sessions" | "distributed-traces", id] => Uuid::parse_str(id).is_ok(),
        _ => false,
    }
}
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Search {
    pub from_date: Option<DateTime<Utc>>,
    pub to_date: Option<DateTime<Utc>>,
    pub pagination: groups::Page,
    pub search: String,
    pub order_by: String,
    pub sort_direction: String,
    pub attribute_filters: Vec<Filter>,
    root_filter: String,
    method_filter: String,
    metric_type: String,
    interval_minutes: i64,
}
#[derive(Default, Deserialize)]
#[serde(default)]
pub struct Filter {
    key: String,
    value: String,
    exclude: bool,
    contains: bool,
}
impl Search {
    pub fn times(&self) -> Result<(DateTime<Utc>, DateTime<Utc>)> {
        Ok((
            self.from_date.ok_or_else(invalid)?,
            self.to_date.ok_or_else(invalid)?,
        ))
    }
    pub fn matching(&self, row: &Value, keys: &[&str]) -> bool {
        let term = self.search.to_lowercase();
        let found = |v: &Value| v.as_str().is_some_and(|s| s.to_lowercase().contains(&term));
        let attr = &row["attributes"];
        if !term.is_empty()
            && !keys.iter().any(|k| found(&row[k]))
            && !attr.as_object().is_some_and(|a| a.values().any(found))
        {
            return false;
        }
        self.attribute_filters.iter().all(|f| {
            f.key.is_empty()
                || f.exclude
                    != attr[&f.key].as_str().is_some_and(|v| {
                        if f.contains {
                            v.to_lowercase().contains(&f.value.to_lowercase())
                        } else {
                            v == f.value
                        }
                    })
        })
    }
    pub fn paginate(&self, mut data: Vec<Value>, order: &str) -> Result {
        let offset = self.pagination.offset()?;
        data.sort_by(|a, b| {
            let cmp = if a[order].is_number() {
                a[order].as_i64().cmp(&b[order].as_i64())
            } else {
                let time = |v: &Value| v[order].as_str().and_then(|s| date(s).ok());
                time(a).cmp(&time(b))
            };
            if self.sort_direction == "asc" {
                cmp
            } else {
                cmp.reverse()
            }
        });
        let pagination = self.pagination.response(data.len());
        let rows = data
            .into_iter()
            .skip(offset)
            .take(self.pagination.page_size)
            .collect::<Vec<_>>();
        Ok(json!({"data":go_list(rows),"pagination":pagination}))
    }
}
fn run(r: &telemetry::Row, task: bool, detail: bool) -> telemetry::Result<Value> {
    let s = |name: &str| r.get::<_, String>(name);
    let mut attrs: Value = r.get::<_, crate::go_json::Column>("attributes")?.0;
    if attrs == json!({}) {
        attrs = Value::Null
    }
    let mut row = json!({"id":s("id")?,"projectId":s("project_id")?});
    if task {
        row["taskName"] = json!(s("task_name")?)
    } else {
        row["endpoint"] = json!(s("endpoint")?)
    }
    row["duration"] = json!(r.get::<_, i64>("duration")?);
    row["recordedAt"] = json!(display_date(s("recorded_at")?));
    if !task {
        row["statusCode"] = json!(r.get::<_, i64>("status_code")?);
        row["bodySize"] = json!(r.get::<_, i64>("body_size")?);
    }
    row["clientIP"] = json!(s("client_ip")?);
    row["attributes"] = attrs;
    for (key, col) in [
        ("appVersion", "app_version"),
        ("serverName", "server_name"),
        ("traceId", "trace_id"),
        ("spanId", "span_id"),
    ] {
        row[key] = json!(s(col)?)
    }
    let parent = s("parent_span_id")?;
    if !parent.is_empty() {
        row["parentSpanId"] = json!(parent)
    }
    if !task {
        row["isStream"] = json!(detail && r.get::<_, bool>("is_stream")?);
    }
    row["isRoot"] = json!(detail && r.get::<_, bool>("is_root")?);
    Ok(row)
}
fn percentile(sorted: &[i64], q: f64) -> f64 {
    if sorted.is_empty() {
        return 0.;
    }
    let index = q * (sorted.len() - 1) as f64;
    let low = sorted[index.floor() as usize] as f64;
    let high = sorted[index.ceil() as usize] as f64;
    (low + (high - low) * index.fract()) / 1e6
}
/// Go's GetEndpointStats and GetTaskStats: every run of the name in the range, whatever the
/// list's filters; an endpoint that streams reports no durations or Apdex.
fn stats(rows: &[Value], task: bool, minutes: f64) -> Value {
    let mut durations = vec![];
    let mut errors = 0;
    let mut satisfied = 0.;
    let mut stream = false;
    for row in rows {
        let ns = row["duration"].as_i64().unwrap_or_default();
        stream |= row["isStream"] == true;
        durations.push(ns);
        if row["statusCode"].as_i64().unwrap_or_default() >= 500 {
            errors += 1
        } else if ns <= 500_000_000 {
            satisfied += 1.
        } else if ns <= 2_000_000_000 {
            satisfied += 0.5
        }
    }
    durations.sort_unstable();
    let n = rows.len().max(1) as f64;
    let quiet = stream && !task;
    let measure = |v: f64| if quiet { 0. } else { v };
    let mut out = json!({"count":rows.len(),"avgDuration":measure(durations.iter().map(|n|*n as f64).sum::<f64>()/n/1e6),"medianDuration":measure(percentile(&durations,0.5)),"p95Duration":measure(percentile(&durations,0.95)),"p99Duration":measure(percentile(&durations,0.99)),"throughput":rows.len() as f64/minutes.max(1.)});
    if !task {
        out["apdex"] = json!(measure(satisfied / n));
        out["errorRate"] = json!(errors as f64 * 100. / n);
        out["isStream"] = json!(stream);
        crate::go_json::order(
            &mut out,
            &[
                "count",
                "avgDuration",
                "medianDuration",
                "p95Duration",
                "p99Duration",
                "apdex",
                "errorRate",
                "throughput",
            ],
        );
    }
    out
}
fn chart(rows: Vec<Value>, q: &Search) -> Result {
    let mut buckets = BTreeMap::<(i64, String), Vec<i64>>::new();
    let step = if q.interval_minutes <= 0 {
        300
    } else {
        q.interval_minutes.checked_mul(60).ok_or_else(invalid)?
    };
    let mut totals = BTreeMap::<String, f64>::new();
    for row in rows {
        let name = row["endpoint"].as_str().unwrap_or_default().to_owned();
        let t = date(row["recordedAt"].as_str().ok_or_else(invalid)?)?
            .timestamp()
            .div_euclid(step)
            .checked_mul(step)
            .ok_or_else(invalid)?;
        let d = row["duration"].as_i64().unwrap_or_default();
        *totals.entry(name.clone()).or_default() += d as f64;
        buckets.entry((t, name)).or_default().push(d)
    }
    let mut names = totals.keys().collect::<Vec<_>>();
    names.sort_by(|a, b| totals[*b].total_cmp(&totals[*a]));
    let mut series = vec![];
    for ((t, name), mut durations) in buckets {
        durations.sort_unstable();
        let value = match q.metric_type.as_str() {
            "p50" => percentile(&durations, 0.5),
            "p95" => percentile(&durations, 0.95),
            "p99" => percentile(&durations, 0.99),
            _ => durations.iter().map(|n| *n as f64).sum::<f64>() / 1e6,
        };
        series
            .push(json!({"timestamp":DateTime::from_timestamp(t,0),"endpoint":name,"value":value}))
    }
    Ok(json!({"endpoints":names,"series":series}))
}
pub fn handle(app: &App, c: &Call, p: &str) -> Result {
    let (base, tail) = c.path.split_once('/').unwrap_or((&c.path, ""));
    let task = base == "tasks";
    let table = if task { "tasks_v2" } else { "endpoints_v2" };
    let db = app.store()?;
    let key = if task { "task" } else { "endpoint" };
    if !(tail.is_empty() || tail == key || (tail == "chart" && !task)) {
        let id = Uuid::parse_str(&gobind::unescape(tail))
            .map_err(|_| err(400, &format!("Invalid {key}Id")))?
            .to_string();
        let bounds = bounds(c).unwrap_or_default();
        let sql = format!(
            "SELECT * FROM {table} WHERE project_id=? AND id=? {bounds} ORDER BY recorded_at DESC LIMIT 1"
        );
        let loading = monitoring::span(if task {
            "loading task"
        } else {
            "loading endpoint"
        });
        let failing = monitoring::error_context(if task {
            "error loading task"
        } else {
            "error loading endpoint"
        });
        let mut stmt = db.prepare(&sql)?;
        let mut rows = stmt.query(telemetry::params![p, id])?;
        let row = run(
            rows.next()?.ok_or(err(
                404,
                if task {
                    "Task not found"
                } else {
                    "Endpoint not found"
                },
            ))?,
            task,
            true,
        )?;
        drop(rows);
        drop(stmt);
        drop(loading);
        drop(failing);
        return detail(&db, row, task, true);
    }
    let field = if task { "taskName" } else { "endpoint" };
    let name = gobind::unescape(get(&c.query, key));
    if tail == key && name.is_empty() {
        return Err(err(400, &format!("{key} is required")));
    }
    let (kind, fields) = match (tail, task) {
        ("", true) => ("TaskSearchRequest", &groups::SEARCH[..7]),
        ("", false) => ("EndpointSearchRequest", groups::SEARCH),
        ("chart", _) => ("EndpointStackedChartRequest", CHART),
        (_, true) => ("TaskInstancesRequest", INSTANCES),
        _ => ("EndpointInstancesRequest", ENDPOINT),
    };
    let mut q: Search = gobind::read(&c.body, kind, fields)?;
    if tail == "chart" {
        q.method_filter = method(&q.method_filter)?
    }
    let (from, to) = q.times()?;
    let _failing = monitoring::error_context(match (tail, task) {
        ("", true) => "error loading tasks",
        ("", false) => "error loading endpoints",
        ("chart", _) => "error loading stacked chart data",
        (_, true) => "error loading tasks by name",
        _ => "error loading endpoints",
    });
    let loading = monitoring::span(match (tail, task) {
        ("", true) => "loading tasks",
        ("", false) => "loading endpoints",
        ("chart", _) => "loading stacked chart",
        (_, true) => "loading task instances",
        _ => "loading endpoint instances",
    });
    let mut stmt=db.prepare(&format!("SELECT * FROM {table} WHERE project_id=? AND recorded_at BETWEEN ? AND ? ORDER BY recorded_at DESC"))?;
    let mut rows = stmt.query(telemetry::params![p, stamp(from), stamp(to)])?;
    let mut data = vec![];
    let mut every = vec![];
    while let Some(r) = rows.next()? {
        let mut item = run(r, task, true)?;
        if tail == key && item[field] == name.as_str() {
            every.push(item.clone());
        }
        // FindAll pages every run in the range: no search, filter or root choice applies.
        let listing = tail.is_empty();
        let root = item["isRoot"] == true;
        if !listing
            && ((tail == key && item[field] != name.as_str())
                || (q.root_filter == "root" && !root)
                || (q.root_filter == "non_root" && root)
                || (!q.method_filter.is_empty()
                    && !item[field]
                        .as_str()
                        .unwrap_or_default()
                        .starts_with(&format!("{} ", q.method_filter.to_uppercase()))))
        {
            continue;
        }
        if !listing
            && !q.matching(
                &item,
                if tail == key {
                    &[]
                } else {
                    std::slice::from_ref(&field)
                },
            )
        {
            continue;
        }
        if tail == "chart" && item["isStream"] == true {
            continue;
        }
        if !cfg!(feature = "pgch") {
            item["isRoot"] = json!(false);
            if !task {
                item["isStream"] = json!(false)
            }
        }
        data.push(item);
    }
    drop(rows);
    drop(stmt);
    if tail == "chart" {
        let result = chart(data, &q);
        drop(loading);
        return result;
    }
    drop(loading);
    let summary = (tail == key).then(|| {
        monitoring::spanned(
            if task {
                "loading task stats"
            } else {
                "loading endpoint stats"
            },
            &[],
            || stats(&every, task, (to - from).num_milliseconds() as f64 / 60000.),
        )
    });
    let order = if tail.is_empty() {
        q.sort_direction = "desc".into();
        match q.order_by.as_str() {
            "status_code" if !task => "statusCode",
            "body_size" if !task => "bodySize",
            "duration" => "duration",
            _ => "recordedAt",
        }
    } else {
        match q.order_by.as_str() {
            "statusCode" if !task => "statusCode",
            "duration" => "duration",
            _ => "recordedAt",
        }
    };
    let mut result = q.paginate(data, order)?;
    if let Some(summary) = summary {
        result["stats"] = summary;
        crate::go_json::order(&mut result, &["data", "stats"]);
    }
    Ok(result)
}
// Only formatted UTC timestamps enter this clause, never the supplied string.
pub(crate) fn bounds(c: &Call) -> Result<String> {
    #[derive(Deserialize)]
    struct Request {
        #[serde(rename = "recordedAt")]
        at: Option<DateTime<Utc>>,
    }
    if let Some(t) = parse::<Request>(&c.body)?.at {
        let delta = chrono::Duration::hours(48);
        let (start, end) = (
            t.checked_sub_signed(delta).ok_or_else(invalid)?,
            t.checked_add_signed(delta).ok_or_else(invalid)?,
        );
        if cfg!(feature = "pgch") {
            return Ok(format!(
                " AND recorded_at BETWEEN parseDateTime64BestEffort('{}',9) AND parseDateTime64BestEffort('{}',9)",
                stamp(start),
                stamp(end)
            ));
        }
        return Ok(format!(
            " AND recorded_at BETWEEN '{}' AND '{}'",
            stamp(start),
            stamp(end)
        ));
    }
    Ok(String::new())
}
/// `traced` adds Go's loading spans of the endpoint and task detail pages.
pub(crate) fn detail(db: &telemetry::Connection, row: Value, task: bool, traced: bool) -> Result {
    let name = |n: &'static str| if traced { n } else { "" };
    let text = |k: &str| row[k].as_str().unwrap_or_default();
    let at = date(text("recordedAt"))?;
    let from = stamp(at - chrono::Duration::hours(24));
    let to = stamp(at + chrono::Duration::hours(24));
    let (id, trace, root) = (text("projectId"), text("traceId"), text("spanId"));
    let failing = traced.then(|| monitoring::error_context("error loading spans"));
    let mut result = monitoring::spanned(name("loading spans"), &[], || {
        graph::Graphs::new(db).read(id, trace, root, at)
    })?;
    drop(failing);
    let loading = traced.then(|| monitoring::span("loading exceptions"));
    let _failing = traced.then(|| {
        monitoring::error_context(if task {
            "error loading allExceptions"
        } else {
            "error loading all exceptions"
        })
    });
    let spans = result["spans"].as_array().unwrap();
    let mut subtree = HashSet::from([root]);
    subtree.extend(spans.iter().filter_map(|s| s["spanId"].as_str()));
    let mut messages = vec![];
    let mut exception = None;
    let mut stmt=db.prepare("SELECT exception_hash,stack_trace,recorded_at,is_message,span_id,id,attributes FROM exceptions_v2 WHERE project_id=? AND trace_id=? AND recorded_at BETWEEN ? AND ? ORDER BY recorded_at")?;
    let mut rows = stmt.query(telemetry::params![id, trace, from, to])?;
    while let Some(r) = rows.next()? {
        if trace.is_empty() || !subtree.contains(r.get::<_, String>(4)?.as_str()) {
            continue;
        }
        let at = display_date(r.get(2)?);
        let mut value = json!({"exceptionHash":r.get::<_,String>(0)?,"stackTrace":r.get::<_,String>(1)?,"recordedAt":date(&at)?.to_rfc3339_opts(SecondsFormat::Secs,true)});
        if r.get::<_, bool>(3)? {
            value["id"] = json!(r.get::<_, String>(5)?);
            crate::go_json::order(&mut value, &["id"]);
            let fields: Value = r.get::<_, crate::go_json::Column>(6)?.0;
            if fields.as_object().is_some_and(|o| !o.is_empty()) {
                value["attributes"] = fields
            }
            messages.push(value)
        } else if exception.is_none() {
            exception = Some(value)
        }
    }
    drop(rows);
    drop(stmt);
    drop(loading);
    result["hasSpans"] = json!(!spans.is_empty());
    result["messages"] = json!(messages);
    if let Some(e) = exception {
        result["exception"] = e
    }
    let key = if task { "task" } else { "endpoint" };
    result[key] = row;
    crate::go_json::order(
        &mut result,
        &[
            key,
            "spanGraphStatus",
            "spans",
            "hasSpans",
            "exception",
            "messages",
        ],
    );
    Ok(result)
}

fn nearest<'a>(
    owners: &HashMap<String, Vec<(String, usize)>>,
    parents: &'a HashMap<String, String>,
    project: &str,
    span: &'a str,
) -> Option<usize> {
    let mut visited = HashSet::new();
    let mut current = span;
    for _ in 0..10000 {
        if current.is_empty() || !visited.insert(current) {
            break;
        }
        if let Some(matches) = owners.get(current) {
            return Some(
                matches
                    .iter()
                    .find(|(p, _)| p == project)
                    .unwrap_or(&matches[0])
                    .1,
            );
        }
        current = parents.get(current)?;
    }
    None
}

pub fn distributed(app: &App, c: &Call, user: i64) -> Result {
    use plan::field;
    let trace = gobind::unescape(c.path.trim_start_matches("distributed-traces/"))
        .trim()
        .replace('-', "")
        .to_lowercase();
    if !spans::valid_trace(&trace) {
        return Err(err(400, "Invalid traceId"));
    }
    let at = if c.body.iter().all(u8::is_ascii_whitespace) && gobind::cut().is_none() {
        None
    } else {
        gobind::bind(&c.body, "", &[("recordedAt", Go::Time)])
            .map_err(|_| err(400, "Invalid distributed trace request"))?["recordedAt"]
            .as_str()
            .and_then(|at| gobind::time(at).ok())
            .filter(|at| !gobind::zero(at))
    }
    .unwrap_or_else(Utc::now);
    let projects=app.read()?.prepare("SELECT p.id,p.name FROM projects p JOIN organization_users m ON m.organization_id=p.organization_id WHERE m.user_id=?")?.query_map([user],|r|Ok((r.get::<_,String>(0)?,r.get::<_,String>(1)?)))?.collect::<rusqlite::Result<Vec<_>>>()?;
    let delta = chrono::Duration::hours(48);
    let from = stamp(at.checked_sub_signed(delta).ok_or_else(invalid)?);
    let to = stamp(at.checked_add_signed(delta).ok_or_else(invalid)?);
    let db = app.store()?;
    let mut nodes = vec![];
    let mut times = vec![];
    let mut exceptions = vec![];
    let mut seen = HashSet::new();
    let mut owners = HashMap::<String, Vec<(String, usize)>>::new();
    let scope = "project_id=? AND trace_id=? AND recorded_at BETWEEN ? AND ?";
    for (table, kind, key) in [
        ("endpoints_v2", "endpoint", "endpoint"),
        ("tasks_v2", "task", "task"),
        ("ai_traces_v2", "ai_trace", "aiTrace"),
        ("exceptions_v2", "exception", "exception"),
    ] {
        let filter = if kind == "exception" {
            " AND is_message=0"
        } else {
            ""
        };
        let mut stmt = db.prepare(&format!(
            "SELECT * FROM {table} WHERE {scope}{filter} ORDER BY recorded_at"
        ))?;
        let mut found = vec![];
        for (project, name) in &projects {
            let mut rows = stmt.query(telemetry::params![project, trace, from, to])?;
            while let Some(r) = rows.next()? {
                let span: String = r.get("span_id")?;
                if !seen.insert((project, kind, r.get::<_, String>("id")?, span.clone())) {
                    continue;
                }
                let at = date(&display_date(r.get("recorded_at")?))?;
                let data = match kind {
                    "ai_trace" => ai::row(r)?,
                    "exception" => {
                        json!({"exceptionHash":r.get::<_,String>("exception_hash")?,"stackTrace":r.get::<_,String>("stack_trace")?,"recordedAt":at.to_rfc3339_opts(SecondsFormat::Secs,true)})
                    }
                    _ => run(r, kind == "task", true)?,
                };
                let node = json!({"projectId":project,"projectName":name,"traceType":kind,"traceId":trace,"spanId":span,(key):data,"spans":[]});
                found.push((at, node));
            }
        }
        found.sort_by_key(|(at, _)| *at);
        for (at, node) in found {
            if kind == "exception" {
                exceptions.push((at, node));
                continue;
            }
            owners
                .entry(field(&node, "spanId").to_string())
                .or_default()
                .push((field(&node, "projectId").to_string(), nodes.len()));
            nodes.push(node);
            times.push(at);
        }
    }
    let mut parents = HashMap::<String, String>::new();
    if let Some(&first) = times
        .iter()
        .chain(exceptions.iter().map(|(at, _)| at))
        .min()
    {
        // A service between promoted spans may have no promoted entities of its own.
        let from = stamp(first - chrono::Duration::hours(24));
        let to = stamp(first + chrono::Duration::hours(24));
        let sql = spans::winning(scope);
        let mut stmt = db.prepare(&format!(
            "SELECT span_id,parent_span_id FROM {sql} ORDER BY recorded_at,span_id LIMIT 20000"
        ))?;
        for (project, _) in &projects {
            let mut rows = stmt.query(telemetry::params![project, trace, from, to])?;
            while let Some(r) = rows.next()? {
                let parent: String = r.get(1)?;
                if !parent.is_empty() {
                    parents.insert(r.get(0)?, parent);
                }
            }
        }
    }
    let ids = nodes
        .iter()
        .map(|n| n["spanId"].clone())
        .collect::<Vec<_>>();
    for (i, node) in nodes.iter_mut().enumerate() {
        if let Some(parent) = parents.get(field(node, "spanId"))
            && let Some(owner) = nearest(&owners, &parents, field(node, "projectId"), parent)
            && i != owner
        {
            node["parentEntitySpanId"] = ids[owner].clone()
        }
    }
    for (at, node) in exceptions {
        if let Some(i) = nearest(
            &owners,
            &parents,
            field(&node, "projectId"),
            field(&node, "spanId"),
        ) {
            if nodes[i]["exception"].is_null() {
                nodes[i]["exception"] = node["exception"].clone()
            }
        } else {
            nodes.push(node);
            times.push(at)
        }
    }
    let mut graphs = graph::Graphs::new(&db);
    for (node, at) in nodes.iter_mut().zip(times) {
        let root = field(node, "spanId");
        if !root.is_empty() {
            let graph = graphs.read(field(node, "projectId"), &trace, root, at)?;
            if let Value::Object(data) = graph {
                node.as_object_mut().unwrap().extend(data)
            }
        }
        crate::go_json::order(
            node,
            &[
                "projectId",
                "projectName",
                "traceType",
                "traceId",
                "spanId",
                "endpoint",
                "task",
                "aiTrace",
                "spanGraphStatus",
                "spans",
                "exception",
                "parentEntitySpanId",
            ],
        );
    }
    Ok(json!({"traceId":trace,"nodes":nodes}))
}
