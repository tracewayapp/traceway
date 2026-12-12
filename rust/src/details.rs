use super::*;
use std::collections::{BTreeMap, HashSet};

pub fn read(c: &Call) -> bool {
    if c.method != "POST" {
        return false;
    }
    match c.path.split('/').collect::<Vec<_>>().as_slice() {
        ["sessions" | "endpoints" | "tasks"]
        | ["endpoints", "chart" | "endpoint"]
        | ["tasks", "task"] => true,
        [
            "sessions" | "endpoints" | "tasks" | "distributed-traces",
            id,
        ] => Uuid::parse_str(id).is_ok(),
        _ => false,
    }
}
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Search {
    pub trigger_id: String,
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
        Ok(json!({"data":rows,"pagination":pagination}))
    }
}
fn run(r: &telemetry::Row, task: bool, detail: bool) -> telemetry::Result<Value> {
    let s = |name: &str| r.get::<_, String>(name);
    let mut attrs: Value = r.get("attributes")?;
    if attrs == json!({}) {
        attrs = Value::Null
    }
    let mut row = json!({"id":s("id")?,"projectId":s("project_id")?,"duration":r.get::<_,i64>("duration")?,"recordedAt":display_date(s("recorded_at")?),"clientIP":s("client_ip")?,"attributes":attrs,"appVersion":s("app_version")?,"serverName":s("server_name")?,"traceId":s("trace_id")?,"spanId":s("span_id")?,"isRoot":detail&&r.get::<_,bool>("is_root")?});
    let parent = s("parent_span_id")?;
    if !parent.is_empty() {
        row["parentSpanId"] = json!(parent)
    }
    if task {
        row["taskName"] = json!(s("task_name")?)
    } else {
        row["endpoint"] = json!(s("endpoint")?);
        row["statusCode"] = json!(r.get::<_, i64>("status_code")?);
        row["isStream"] = json!(detail && r.get::<_, bool>("is_stream")?);
        row["bodySize"] = json!(r.get::<_, i64>("body_size")?);
    }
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
        } else if ns <= 750000000 {
            satisfied += 1.
        } else if ns <= 1500000000 {
            satisfied += 0.5
        }
    }
    durations.sort_unstable();
    let n = rows.len().max(1) as f64;
    let mut out = json!({"count":rows.len(),"avgDuration":durations.iter().map(|n|*n as f64).sum::<f64>()/n/1e6,"medianDuration":percentile(&durations,0.5),"p95Duration":percentile(&durations,0.95),"p99Duration":percentile(&durations,0.99),"throughput":rows.len() as f64/minutes.max(1.)});
    if !task {
        out["apdex"] = json!(satisfied / n);
        out["errorRate"] = json!(errors as f64 * 100. / n);
        out["isStream"] = json!(stream)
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
    if !matches!(tail, "" | "chart" | "endpoint" | "task") {
        let id = Uuid::parse_str(tail).map_err(|_| invalid())?.to_string();
        let bounds = bounds(c)?;
        let sql = format!(
            "SELECT * FROM {table} WHERE project_id=? AND id=? {bounds} ORDER BY recorded_at DESC LIMIT 1"
        );
        let mut stmt = db.prepare(&sql)?;
        let mut rows = stmt.query(telemetry::params![p, id])?;
        let row = run(rows.next()?.ok_or(err(404, "Not found"))?, task, true)?;
        return detail(&db, row, task);
    }
    let q: Search = parse(&c.body)?;
    let (from, to) = q.times()?;
    let key = if task { "task" } else { "endpoint" };
    let field = if task { "taskName" } else { "endpoint" };
    let name = get(&c.query, key);
    if tail == key && name.is_empty() {
        return Err(err(400, &format!("{key} is required")));
    }
    let mut stmt=db.prepare(&format!("SELECT * FROM {table} WHERE project_id=? AND recorded_at BETWEEN ? AND ? ORDER BY recorded_at DESC"))?;
    let mut rows = stmt.query(telemetry::params![p, stamp(from), stamp(to)])?;
    let mut data = vec![];
    while let Some(r) = rows.next()? {
        let mut item = run(r, task, true)?;
        let root = item["isRoot"] == true;
        if (tail == key && item[field] != name)
            || (q.root_filter == "root" && !root)
            || (q.root_filter == "non_root" && root)
            || (!q.method_filter.is_empty()
                && !item[field]
                    .as_str()
                    .unwrap_or_default()
                    .starts_with(&format!("{} ", q.method_filter.to_uppercase())))
        {
            continue;
        }
        if !q.matching(
            &item,
            if tail == key {
                &[]
            } else {
                std::slice::from_ref(&field)
            },
        ) {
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
    if tail == "chart" {
        return chart(data, &q);
    }
    let summary =
        (tail == key).then(|| stats(&data, task, (to - from).num_milliseconds() as f64 / 60000.));
    let order = match q.order_by.as_str() {
        "statusCode" if !task => "statusCode",
        "duration" => "duration",
        _ => "recordedAt",
    };
    let mut result = q.paginate(data, order)?;
    if let Some(summary) = summary {
        result["stats"] = summary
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
pub(crate) fn detail(db: &telemetry::Connection, row: Value, task: bool) -> Result {
    let text = |k: &str| row[k].as_str().unwrap_or_default();
    let at = date(text("recordedAt"))?;
    let from = stamp(at - chrono::Duration::hours(24));
    let to = stamp(at + chrono::Duration::hours(24));
    let (id, trace, root) = (text("projectId"), text("traceId"), text("spanId"));
    let sql = spans::winning("project_id=? AND trace_id=? AND recorded_at BETWEEN ? AND ?");
    let mut stmt = db.prepare(&format!(
        "SELECT * FROM {sql} ORDER BY recorded_at,span_id LIMIT 20001"
    ))?;
    let mut rows = stmt.query(telemetry::params![id, trace, from, to])?;
    let mut children: HashMap<String, Vec<Value>> = HashMap::new();
    let mut count = 0;
    let mut present = false;
    let mut remaining = 32 << 20;
    let mut omissions = HashMap::<String, &str>::new();
    while let Some(r) = rows.next()? {
        let mut s = spans::topology(r, true)?;
        count += 1;
        if s["spanId"] == root {
            present = true;
            continue;
        }
        let encoded: String = r.get("span_attributes")?;
        if encoded.len() > remaining || encoded.len() > 256 << 10 {
            omissions.insert(
                r.get("span_id")?,
                if encoded.len() > 256 << 10 {
                    "attribute_size"
                } else {
                    "attribute_budget"
                },
            );
            s["attributesOmitted"] = json!(true);
        } else if encoded != "{}" && encoded != "null" {
            remaining -= encoded.len();
            s["attributes"] = serde_json::from_str(&encoded).map_err(internal)?;
        }
        if let Some(parent) = s["parentSpanId"].as_str() {
            children.entry(parent.into()).or_default().push(s)
        }
    }
    let mut spans = vec![];
    let mut todo = vec![root.to_string()];
    while let Some(parent) = todo.pop() {
        for child in children.remove(&parent).unwrap_or_default() {
            todo.push(child["spanId"].as_str().unwrap_or_default().to_string());
            spans.push(child);
        }
    }
    spans.sort_by_cached_key(|s| s["startTime"].as_str().and_then(|t| date(t).ok()));
    let mut messages = vec![];
    let mut exception = None;
    let mut reasons = vec![];
    if count > 20000 {
        reasons.push("row_limit")
    }
    let mut omitted = 0;
    let mut subtree = HashSet::from([root]);
    for child in &spans {
        let id = child["spanId"].as_str().unwrap_or_default();
        subtree.insert(id);
        if let Some(&reason) = omissions.get(id) {
            omitted += 1;
            if !reasons.contains(&reason) {
                reasons.push(reason)
            }
        }
    }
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
            let fields: Value = r.get(6)?;
            if fields.as_object().is_some_and(|o| !o.is_empty()) {
                value["attributes"] = fields
            }
            messages.push(value)
        } else if exception.is_none() {
            exception = Some(value)
        }
    }
    let state = if !reasons.is_empty() {
        "partial"
    } else if present {
        "complete"
    } else {
        "missing"
    };
    let mut result = json!({"spans":spans,"spanGraphStatus":{"state":state},"hasSpans":!spans.is_empty(),"messages":messages});
    if omitted > 0 {
        result["spanGraphStatus"]["omittedAttributes"] = json!(omitted)
    }
    if !reasons.is_empty() {
        result["spanGraphStatus"]["reasons"] = json!(reasons)
    }
    if let Some(e) = exception {
        result["exception"] = e
    }
    result[if task { "task" } else { "endpoint" }] = row;
    Ok(result)
}
pub fn distributed(app: &App, c: &Call, user: i64) -> Result {
    let trace = Uuid::parse_str(c.path.trim_start_matches("distributed-traces/"))
        .map_err(|_| invalid())?
        .simple()
        .to_string();
    let projects=app.db()?.prepare("SELECT p.id,p.name FROM projects p JOIN organization_users m ON m.organization_id=p.organization_id WHERE m.user_id=?")?.query_map([user],|r|Ok((r.get::<_,String>(0)?,r.get::<_,String>(1)?)))?.collect::<rusqlite::Result<Vec<_>>>()?;
    let range = bounds(c)?;
    let db = app.store()?;
    let mut nodes = vec![];
    let mut seen = HashSet::new();
    for (project, name) in &projects {
        for (table, kind) in [
            ("endpoints_v2", "endpoint"),
            ("tasks_v2", "task"),
            ("ai_traces_v2", "ai_trace"),
        ] {
            let task = kind == "task";
            let mut stmt=db.prepare(&format!("SELECT * FROM {table} WHERE project_id=? AND trace_id=? {range} ORDER BY recorded_at LIMIT 1000"))?;
            let mut rows = stmt.query(telemetry::params![project, trace])?;
            while let Some(r) = rows.next()? {
                let entity = if kind == "ai_trace" {
                    ai::row(r)?
                } else {
                    run(r, task, true)?
                };
                if !seen.insert((project.clone(), kind, r.get::<_, String>("span_id")?)) {
                    continue;
                }
                let mut node = detail(&db, entity, task)?;
                let key = if kind == "ai_trace" {
                    let data = node.as_object_mut().unwrap().remove("endpoint").unwrap();
                    node["aiTrace"] = data;
                    "aiTrace"
                } else {
                    kind
                };
                node["projectId"] = json!(project);
                node["projectName"] = json!(name);
                node["traceType"] = json!(kind);
                for k in ["traceId", "spanId"] {
                    node[k] = node[key][k].clone()
                }
                let obj = node.as_object_mut().unwrap();
                obj.remove("hasSpans");
                obj.remove("messages");
                nodes.push(node)
            }
        }
    }
    let key = |v: &Value| match v["traceType"].as_str() {
        Some("ai_trace") => "aiTrace",
        Some("task") => "task",
        _ => "endpoint",
    };
    let entities: HashSet<String> = nodes
        .iter()
        .filter_map(|n| n["spanId"].as_str().map(String::from))
        .collect();
    let mut parents = HashMap::<String, String>::new();
    for n in &nodes {
        for s in std::iter::once(&n[key(n)]).chain(n["spans"].as_array().into_iter().flatten()) {
            if let (Some(id), Some(parent)) = (s["spanId"].as_str(), s["parentSpanId"].as_str()) {
                parents.insert(id.into(), parent.into());
            }
        }
    }
    for n in &mut nodes {
        let mut current = n["spanId"].as_str().unwrap_or_default();
        let mut visited = HashSet::new();
        while let Some(parent) = parents.get(current) {
            if !visited.insert(parent) || *parent == n["spanId"] {
                break;
            }
            if entities.contains(parent) {
                n["parentEntitySpanId"] = json!(parent);
                break;
            }
            current = parent;
        }
    }
    nodes.sort_by_cached_key(|n| n[key(n)]["recordedAt"].as_str().and_then(|s| date(s).ok()));
    Ok(json!({"traceId":trace,"nodes":nodes}))
}
