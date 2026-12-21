use super::*;
pub mod graph;
use gobind::Go;
use std::collections::HashSet;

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
    pub key: String,
    pub value: String,
    pub exclude: bool,
    pub contains: bool,
}
/// Go's search of the values of `map`, a JSON column or a ClickHouse Map; binds the text once.
pub fn any_value(map: &str) -> String {
    if cfg!(feature = "pgch") {
        format!("arrayExists(v -> positionCaseInsensitiveUTF8(v,?)>0,mapValues({map}))")
    } else {
        format!(
            "EXISTS (SELECT 1 FROM json_each({map}) AS attr WHERE instr(lower({VALUE}),lower(?))>0)"
        )
    }
}
const VALUE: &str = if cfg!(feature = "duckdb") {
    "json_extract_string(attr.value,'$')"
} else {
    "attr.value"
};
impl Filter {
    pub fn test(&self, map: &str) -> (String, Vec<String>) {
        let not = if self.exclude { "NOT " } else { "" };
        let (key, value) = (self.key.clone(), self.value.clone());
        if cfg!(feature = "pgch") {
            let value_test = if self.contains {
                format!("positionCaseInsensitiveUTF8({map}[?],?)>0")
            } else {
                format!("{map}[?]=?")
            };
            let test = format!("{not}(mapContains({map},?) AND {value_test})");
            return (test, vec![key.clone(), key, value]);
        }
        let value_test = if self.contains {
            format!("instr(lower({VALUE}),lower(?))>0")
        } else {
            format!("{VALUE}=?")
        };
        let test = format!(
            "{not}EXISTS (SELECT 1 FROM json_each({map}) AS attr WHERE attr.key=? AND {value_test})"
        );
        (test, vec![key, value])
    }
}
impl Search {
    pub fn times(&self) -> Result<(DateTime<Utc>, DateTime<Utc>)> {
        Ok((
            self.from_date.ok_or_else(invalid)?,
            self.to_date.ok_or_else(invalid)?,
        ))
    }
    /// The page of `scope` this asks for and the total, read as Go's list repositories do.
    pub fn page(
        &self,
        db: &telemetry::Connection,
        scope: &groups::Scope,
        orders: &[&str],
        read: impl Fn(&telemetry::Row) -> telemetry::Result<Value>,
    ) -> Result {
        let offset = self.pagination.offset()?;
        let total = scope.count(db, "count(*)")?;
        let order = orders
            .iter()
            .find(|o| **o == self.order_by)
            .unwrap_or(&"recorded_at");
        let direction = if self.sort_direction == "asc" {
            "ASC"
        } else {
            "DESC"
        };
        let rows = db
            .prepare(&format!(
                "SELECT e.* {} ORDER BY e.{order} {direction} LIMIT {} OFFSET {offset}",
                scope.from, self.pagination.page_size
            ))?
            .query_map(telemetry::params_from_iter(scope.args.iter()), |r| read(r))?
            .collect::<telemetry::Result<Vec<_>>>()?;
        Ok(json!({"data":go_list(rows),"pagination":self.pagination.response(total)}))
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
/// Go's GetEndpointStats and GetTaskStats: every run of the name in the range, whatever the
/// list's filters; an endpoint that streams reports no durations or Apdex.
fn stats(db: &telemetry::Connection, scope: &groups::Scope, task: bool, minutes: f64) -> Result {
    let (status, stream) = if task {
        ("0", "0")
    } else {
        ("e.status_code", "max(e.is_stream)")
    };
    let [p50, p95, p99] = [0.5, 0.95, 0.99].map(|q| groups::quantile("e.duration", q));
    let sql = format!(
        "SELECT count(*),avg(e.duration),{p50},{p95},{p99},{stream},{},{},{} {}",
        groups::tally(&format!("{status}>=500")),
        groups::tally(&format!("e.duration<=500000000 AND {status}<500")),
        groups::tally(&format!(
            "e.duration>500000000 AND e.duration<=2000000000 AND {status}<500"
        )),
        scope.from
    );
    let args = telemetry::params_from_iter(scope.args.iter());
    let mut v = db.prepare(&sql)?.query_row(args, |r| {
        (0..9)
            .map(|i| r.get::<_, Option<f64>>(i).map(Option::unwrap_or_default))
            .collect::<telemetry::Result<Vec<_>>>()
    })?;
    if !groups::QUANTILES {
        let sql = format!("SELECT 0,'',e.duration {}", scope.from);
        groups::runs(db, &sql, &scope.args, |_, _, sorted| {
            for (i, q) in [(2, 0.5), (3, 0.95), (4, 0.99)] {
                v[i] = groups::percentile(sorted, q)
            }
        })?;
    }
    let (count, stream) = (v[0], v[5] != 0.);
    let n = count.max(1.);
    let measure = |v: f64| if stream { 0. } else { v };
    let ms = |i: usize| measure(v[i] / 1e6);
    let mut out = json!({"count":count as i64,"avgDuration":ms(1),"medianDuration":ms(2),"p95Duration":ms(3),"p99Duration":ms(4)});
    if !task {
        out["apdex"] = json!(measure((v[7] + v[8] * 0.5) / n));
        out["errorRate"] = json!(v[6] * 100. / n);
    }
    out["throughput"] = json!(count / minutes.max(1.));
    if !task {
        out["isStream"] = json!(stream)
    }
    Ok(out)
}
/// Go's GetEndpointStackedChart: the five endpoints highest in the metric and the rest as "Other".
fn chart(db: &telemetry::Connection, mut scope: groups::Scope, q: &Search) -> Result {
    scope.and("e.is_stream=0", []);
    let step = match q.interval_minutes {
        ..1 => 300,
        n => n.checked_mul(60).ok_or_else(invalid)?,
    };
    let quantile = match q.metric_type.as_str() {
        "p50" => Some(0.5),
        "p95" => Some(0.95),
        "p99" => Some(0.99),
        _ => None,
    };
    let measured = |bucket: &str, name: &str, before: &[String], tail: &str| {
        let args = [before, &scope.args].concat();
        let mut points = vec![];
        if let Some(q) = quantile
            && !groups::QUANTILES
        {
            let sql = format!("SELECT {bucket},{name},e.duration {}", scope.from);
            groups::runs(db, &sql, &args, |at, name, sorted| {
                points.push((at, name, groups::percentile(sorted, q) / 1e6))
            })?;
            return Ok::<_, Error>(points);
        }
        let metric = match quantile {
            Some(q) => groups::quantile("e.duration", q),
            None if cfg!(feature = "pgch") => "count(*)*quantile(0.5)(e.duration)".into(),
            None => "count(*)*avg(e.duration)".into(),
        };
        let sql = format!(
            "SELECT {bucket} AS b,{name} AS c,{metric}/1000000.0 AS v {} GROUP BY b,c {tail}",
            scope.from
        );
        let mut stmt = db.prepare(&sql)?;
        let mut rows = stmt.query(telemetry::params_from_iter(args.iter()))?;
        while let Some(r) = rows.next()? {
            points.push((r.get(0)?, r.get(1)?, r.get(2)?))
        }
        Ok(points)
    };
    let mut top = measured("0", "e.endpoint", &[], "ORDER BY v DESC LIMIT 5")?;
    if top.is_empty() {
        return Ok(json!({"endpoints":[],"series":[]}));
    }
    top.sort_by(|a, b| b.2.total_cmp(&a.2));
    top.truncate(5);
    let mut names = top.into_iter().map(|(_, name, _)| name).collect::<Vec<_>>();
    let category = format!(
        "CASE {}ELSE 'Other' END",
        "WHEN e.endpoint=? THEN ? ".repeat(names.len())
    );
    let before = names
        .iter()
        .flat_map(|n| [n.clone(), n.clone()])
        .collect::<Vec<_>>();
    let points = measured(&telemetry::bucket(step), &category, &before, "ORDER BY b,c")?;
    if !names.iter().any(|n| n == "Other") && points.iter().any(|(_, name, _)| name == "Other") {
        names.push("Other".into())
    }
    let series = points
        .into_iter()
        .map(|(t, name, value)| json!({"timestamp":DateTime::from_timestamp(t,0),"endpoint":name,"value":value}))
        .collect::<Vec<_>>();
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
    let mut scope = groups::Scope::new(table, p, from, to);
    let column = if task { "e.task_name" } else { "e.endpoint" };
    if tail == "chart" {
        scope.filter(column, &q.search, &q.root_filter, &q.method_filter);
        return chart(&db, scope, &q);
    }
    let summary = if tail == key {
        scope.and(&format!("{column}=?"), [name]);
        let all = groups::Scope {
            from: scope.from.clone(),
            args: scope.args.clone(),
        };
        let map = if cfg!(feature = "pgch") {
            "JSONExtract(e.attributes,'Map(String, String)')"
        } else {
            "e.attributes"
        };
        let search = q.search.trim();
        if !search.is_empty() {
            scope.and(&any_value(map), [search.into()])
        }
        for (test, args) in q
            .attribute_filters
            .iter()
            .filter(|f| !f.key.is_empty())
            .map(|f| f.test(map))
        {
            scope.and(&test, args)
        }
        Some(all)
    } else {
        // FindAll lists every run in the range, newest or largest first, whatever else is asked.
        q.sort_direction.clear();
        None
    };
    let orders: &[&str] = if task {
        &["duration"]
    } else {
        &["duration", "status_code", "body_size"]
    };
    let mut result = q.page(&db, &scope, orders, |r| run(r, task, false))?;
    drop(loading);
    if let Some(all) = summary {
        let name = if task {
            "loading task stats"
        } else {
            "loading endpoint stats"
        };
        let minutes = (to - from).num_milliseconds() as f64 / 60000.;
        result["stats"] = monitoring::spanned(name, &[], || stats(&db, &all, task, minutes))?;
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
