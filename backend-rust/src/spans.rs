use super::*;
#[cfg(feature = "duckdb")]
use duckdb::OptionalExt;
use gobind::Go;
use ingest::{attrs, otel_id, otel_time, string_attr};
use opentelemetry_proto::tonic::common::v1::{KeyValue, any_value::Value as Field};
use opentelemetry_proto::tonic::{
    collector::trace::v1::{
        ExportTracePartialSuccess, ExportTraceServiceRequest, ExportTraceServiceResponse,
    },
    trace::v1::{
        ResourceSpans, ScopeSpans, Span,
        span::{Event, Link},
    },
};
use prost::Message;
use std::collections::HashSet;
use telemetry::params_from_iter;

fn http(span: &Span) -> bool {
    span.attributes.iter().any(|a| {
        matches!(
            a.key.as_str(),
            "http.request.method" | "http.method" | "http.route" | "url.path"
        )
    })
}
type Index<'a> = HashMap<(&'a [u8], &'a [u8]), &'a Span>;
fn entry<'a>(mut span: &'a Span, index: &Index<'a>) -> bool {
    for _ in 0..64 {
        if span.parent_span_id.is_empty() || span.flags & 0x300 == 0x300 {
            return true;
        }
        let Some(parent) = index.get(&(span.trace_id.as_slice(), span.parent_span_id.as_slice()))
        else {
            return true;
        };
        if matches!(parent.kind, 3 | 4) {
            return true;
        }
        if parent.kind == 2 && http(parent) {
            return false;
        }
        span = parent;
    }
    true
}
pub fn has_exception(kvs: &[KeyValue]) -> bool {
    [
        "exception.type",
        "exception.message",
        "exception.stacktrace",
    ]
    .iter()
    .any(|k| !string_attr(kvs, k).is_empty())
}
fn carries_exception(s: &Span) -> bool {
    s.events.iter().any(|e| e.name == "exception") || has_exception(&s.attributes)
}
fn int_attr(kvs: &[KeyValue], key: &str) -> Option<i64> {
    kvs.iter()
        .find_map(|kv| match kv.value.as_ref()?.value.as_ref()? {
            Field::IntValue(n) if kv.key == key => Some(*n),
            _ => None,
        })
}
#[derive(Clone, Copy, PartialEq)]
enum Kind {
    None,
    Endpoint,
    Task,
    Ai,
}
fn classify(s: &Span, index: &Index) -> Kind {
    let root = s.parent_span_id.is_empty();
    if s.kind == 1 && has_exception(&s.attributes) {
        Kind::None
    } else if http(s) && ((s.kind == 2 && entry(s, index)) || (s.kind == 1 && root)) {
        Kind::Endpoint
    } else if s.kind == 5
        || (s.kind == 1 && root && !string_attr(&s.attributes, "console.command").is_empty())
    {
        Kind::Task
    } else if ai::ingest::is_model(s) {
        Kind::Ai
    } else {
        Kind::None
    }
}
struct Endpoint {
    name: String,
    code: i16,
}
fn endpoint(s: &Span) -> Endpoint {
    let a = &s.attributes;
    let code = int_attr(a, "http.response.status_code")
        .or_else(|| int_attr(a, "http.status_code"))
        .unwrap_or_default() as i16;
    let mut method = string_attr(a, "http.request.method");
    if method.is_empty() {
        method = string_attr(a, "http.method");
    }
    let route = string_attr(a, "http.route");
    let path = if route.starts_with('/') {
        route
    } else {
        string_attr(a, "url.path")
    };
    let name =
        if code == 404 && (!route.starts_with('/') || route.trim_matches(['/', '*']).is_empty()) {
            "UNMATCHED".to_string()
        } else if method.is_empty() {
            s.name.clone()
        } else {
            format!("{method} {}", if path.is_empty() { &s.name } else { path })
        };
    Endpoint { name, code }
}
fn streaming(a: &[KeyValue], code: i16) -> bool {
    code == 101
        || a.iter().any(|kv| {
            kv.key == "traceway.is_stream"
                && matches!(
                    kv.value.as_ref().and_then(|v| v.value.as_ref()),
                    Some(Field::BoolValue(true))
                )
        })
        || a.iter()
            .filter(|kv| kv.key == "http.response.header.content-type")
            .filter_map(|kv| kv.value.as_ref()?.value.as_ref())
            .flat_map(|v| match v {
                Field::StringValue(s) => vec![s.as_str()],
                Field::ArrayValue(items) => items
                    .values
                    .iter()
                    .filter_map(|i| match i.value.as_ref()? {
                        Field::StringValue(s) => Some(s.as_str()),
                        _ => None,
                    })
                    .collect(),
                _ => vec![],
            })
            .any(|ct| ct.trim().to_lowercase().starts_with("text/event-stream"))
}
type Key = (Vec<u8>, Vec<u8>);
// Healthy healthcheck requests are dropped with the spans under them, unless their trace failed in this payload.
fn healthchecks(
    app: &App,
    id: &str,
    batch: &ExportTraceServiceRequest,
    suppress: bool,
) -> Result<HashSet<Key>> {
    let (enabled, custom) = app.known.probes.or_last(id, || {
        Ok(app.lookup()?.query_row(
            "SELECT drop_healthy_healthchecks,healthcheck_paths FROM projects WHERE id=?",
            [id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )?)
    })?;
    let mut removed = HashSet::new();
    if !enabled || suppress {
        return Ok(removed);
    }
    let custom: Vec<String> = serde_json::from_value(custom).unwrap_or_default();
    let mut failing = HashSet::new();
    let mut dropped = vec![];
    let mut retained = HashSet::new();
    let mut children: HashMap<Key, Vec<&Span>> = HashMap::new();
    for resource in &batch.resource_spans {
        let res = resource.resource.clone().unwrap_or_default().attributes;
        let frontend = string_attr(&res, "traceway.sdk.name") == "@tracewayapp/frontend";
        let valid: Vec<&Span> = resource
            .scope_spans
            .iter()
            .flat_map(|g| &g.spans)
            .filter(|s| valid_ids(s))
            .collect();
        let index: Index = valid
            .iter()
            .map(|s| ((s.trace_id.as_slice(), s.span_id.as_slice()), *s))
            .collect();
        for s in valid {
            let key = (s.trace_id.clone(), s.span_id.clone());
            if !s.parent_span_id.is_empty() {
                children
                    .entry((s.trace_id.clone(), s.parent_span_id.clone()))
                    .or_default()
                    .push(s);
            }
            let kind = if frontend
                || string_attr(&s.attributes, "traceway.collection.source") == "diagnostic"
            {
                Kind::None
            } else {
                classify(s, &index)
            };
            if kind == Kind::None && !carries_exception(s) {
                continue;
            }
            if carries_exception(s) {
                failing.insert(s.trace_id.clone());
            }
            if kind == Kind::Endpoint {
                let e = endpoint(s);
                if e.code < 400 && native::probe(&e.name, &custom) {
                    dropped.push(key);
                    continue;
                }
            }
            if kind != Kind::None {
                retained.insert(key);
            }
        }
    }
    let mut pending: Vec<Key> = dropped
        .into_iter()
        .filter(|(trace, _)| !failing.contains(trace))
        .collect();
    if !pending.is_empty() {
        monitoring::count(
            "traceway.ingest.healthchecks_dropped",
            pending.len() as i64,
            &[("signal", "traces")],
        );
    }
    while let Some(key) = pending.pop() {
        if retained.contains(&key) || !removed.insert(key.clone()) {
            continue;
        }
        for child in children.get(&key).into_iter().flatten() {
            pending.push((child.trace_id.clone(), child.span_id.clone()));
        }
    }
    Ok(removed)
}
fn valid_ids(s: &Span) -> bool {
    !otel_id(&s.trace_id, 16).is_empty()
        && !otel_id(&s.span_id, 8).is_empty()
        && matches!(s.parent_span_id.len(), 0 | 8)
}

fn span_time(start: u64) -> Option<String> {
    (start != 0 && start <= 4_294_967_295_000_000_000).then(|| otel_time(start))
}
/// The daily partition a span lands in: a span without a usable time is stored under the current one.
fn day(s: &Span) -> u64 {
    let start = span_time(s.start_time_unix_nano).map(|_| s.start_time_unix_nano / 1_000_000_000);
    start.unwrap_or_else(|| Utc::now().timestamp() as u64) / 86_400
}
const DAYS_PER_INSERT: usize = 100;
const INSERTS: usize = 8;
/// ClickHouse takes 100 daily partitions in one insert, so an export over more days is written as several,
/// each day in one of them (Go's partitionedInserts). Days past the last insert are refused.
fn inserts(batch: &ExportTraceServiceRequest) -> HashMap<u64, usize> {
    if !cfg!(feature = "pgch") {
        return HashMap::new();
    }
    let scopes = batch.resource_spans.iter().flat_map(|r| &r.scope_spans);
    let days = scopes
        .flat_map(|g| &g.spans)
        .filter(|s| valid_ids(s))
        .map(day)
        .collect::<std::collections::BTreeSet<_>>();
    let days = days.into_iter().enumerate();
    days.map(|(i, day)| (day, i / DAYS_PER_INSERT))
        .filter(|(_, insert)| *insert > 0)
        .collect()
}

// The JSON columns of a span are written as the Go server writes them: whoever queries the table
// finds one shape, whichever server stored the span.
fn column<T: serde::Serialize>(value: &T) -> Result<String> {
    String::from_utf8(crate::go_json::encode(value).map_err(internal)?).map_err(internal)
}
fn metadata(attributes: &[KeyValue], dropped: u32) -> Value {
    let mut out = json!({"attributes":ingest::typed_attrs(attributes)});
    if dropped > 0 {
        out["droppedAttributesCount"] = json!(dropped);
    }
    out
}
fn events_json(events: &[Event]) -> Result<String> {
    let rows = events.iter().map(|e| {
        json!({"time_unix_nano":e.time_unix_nano,"name":e.name,
            "attributes":ingest::typed_attrs(&e.attributes),"dropped_attributes_count":e.dropped_attributes_count})
    });
    column(&rows.collect::<Vec<_>>())
}
fn links_json(links: &[Link]) -> Result<String> {
    let rows = links.iter().map(|l| {
        json!({"trace_id":hex::encode(&l.trace_id),"span_id":hex::encode(&l.span_id),"trace_state":l.trace_state,
            "flags":l.flags,"attributes":ingest::typed_attrs(&l.attributes),"dropped_attributes_count":l.dropped_attributes_count})
    });
    column(&rows.collect::<Vec<_>>())
}
pub fn export(
    app: &App,
    id: &str,
    batch: ExportTraceServiceRequest,
    protobuf: bool,
    symbols_enabled: bool,
    client: bool,
    upload: &ext::Upload,
) -> Result<Response> {
    let started = Instant::now();
    let kept = upload.allowed.data;
    let mut captures = sdk::progress::Captures::default();
    let project = Uuid::parse_str(id).map_err(internal)?;
    let removed = healthchecks(app, id, &batch, client)?;
    let matcher = if !client
        && kept
        && batch
            .resource_spans
            .iter()
            .flat_map(|r| &r.scope_spans)
            .flat_map(|g| &g.spans)
            .any(ai::ingest::is_model)
    {
        Some(ai::ingest::Matcher::load(app, id)?)
    } else {
        None
    };
    let mut ai_calls = vec![];
    let mut payloads = vec![];
    let inserts = inserts(&batch);
    let issue_events = monitor::Events::new(upload);
    let mut db = app.store()?;
    let mut rejected = 0;
    let mut refused = 0;
    let ingested = now();
    for insert in 0..=inserts.values().copied().max().unwrap_or(0) {
        let tx = db.transaction()?;
        let rows = telemetry::Inserts::new(&tx);
        for resource in &batch.resource_spans {
            let res = resource.resource.clone().unwrap_or_default();
            let data = attrs(&res.attributes);
            let service = string_attr(&res.attributes, "service.name");
            let mut version = string_attr(&res.attributes, "service.version");
            if version.is_empty()
                && let Some((_, v)) =
                    string_attr(&res.attributes, "cloudflare.script_version.id").rsplit_once('-')
            {
                version = v;
            }
            let frontend =
                string_attr(&res.attributes, "traceway.sdk.name") == "@tracewayapp/frontend";
            let index: Index = resource
                .scope_spans
                .iter()
                .flat_map(|group| &group.spans)
                .filter(|s| valid_ids(s))
                .map(|s| ((s.trace_id.as_slice(), s.span_id.as_slice()), s))
                .collect();
            let resource_json = column(&metadata(&res.attributes, res.dropped_attributes_count))?;
            for group in &resource.scope_spans {
                let scope = group.scope.clone().unwrap_or_default();
                let mut about = metadata(&scope.attributes, scope.dropped_attributes_count);
                for (key, text) in [("name", &scope.name), ("version", &scope.version)] {
                    if !text.is_empty() {
                        about[key] = json!(text);
                    }
                }
                let scope_json = column(&about)?;
                for s in &group.spans {
                    if !valid_ids(s) {
                        rejected += i64::from(insert == 0);
                        continue;
                    }
                    let day = day(s);
                    if inserts.get(&day).copied().unwrap_or(0) != insert {
                        continue;
                    }
                    if removed.contains(&(s.trace_id.clone(), s.span_id.clone())) {
                        continue;
                    }
                    if insert >= INSERTS {
                        refused += 1;
                        continue;
                    }
                    let trace = otel_id(&s.trace_id, 16);
                    let span = otel_id(&s.span_id, 8);
                    let parent = otel_id(&s.parent_span_id, 8);
                    let root = parent.is_empty();
                    let start = s.start_time_unix_nano;
                    let end = s.end_time_unix_nano;
                    let at = span_time(start).unwrap_or_else(|| {
                        app.health
                            .span_fallback
                            .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                        ingested.clone()
                    });
                    let duration = end.saturating_sub(start).min(i64::MAX as u64) as i64;
                    let mut fields = attrs(&s.attributes);
                    if kept {
                        captures.observe(&fields);
                    }
                    fields.remove("exception.stacktrace");
                    let status = s.status.clone().unwrap_or_default();
                    if kept {
                        let payload = ResourceSpans {
                            resource: resource.resource.clone(),
                            schema_url: resource.schema_url.clone(),
                            scope_spans: vec![ScopeSpans {
                                scope: group.scope.clone(),
                                schema_url: group.schema_url.clone(),
                                spans: vec![s.clone()],
                            }],
                        }
                        .encode_to_vec();
                        rows.span(id,&trace,"span_id,parent_span_id,name,span_kind,status_code,status_message,service_name,scope_name,scope_version,start_time_unix_nano,end_time_unix_nano,duration,recorded_at,trace_state,flags,dropped_attributes_count,dropped_events_count,dropped_links_count,resource_schema_url,scope_schema_url,span_attributes,resource,scope,events,links,otlp",telemetry::params![span,parent,s.name,s.kind,status.code,status.message,service,scope.name,scope.version,start.to_string(),end.to_string(),duration,at,s.trace_state,s.flags,s.dropped_attributes_count,s.dropped_events_count,s.dropped_links_count,resource.schema_url,group.schema_url,json!(ingest::stored_attrs(&s.attributes)),
                    resource_json,scope_json,events_json(&s.events)?,links_json(&s.links)?,payload])?;
                    }
                    let class = if client
                        || frontend
                        || string_attr(&s.attributes, "traceway.collection.source") == "diagnostic"
                    {
                        Kind::None
                    } else {
                        classify(s, &index)
                    };
                    if class == Kind::None && !carries_exception(s) {
                        continue;
                    }
                    let occurrence = Uuid::new_v5(
                        &project,
                        &[s.trace_id.as_slice(), s.span_id.as_slice()].concat(),
                    )
                    .to_string();
                    let mut client_ip = string_attr(&s.attributes, "client.address");
                    if client_ip.is_empty() {
                        client_ip = string_attr(&s.attributes, "net.peer.ip");
                    }
                    let kind = match class {
                        Kind::Endpoint => {
                            let Endpoint { name, code } = endpoint(s);
                            let size = int_attr(&s.attributes, "http.response.body.size")
                                .or_else(|| int_attr(&s.attributes, "http.response_content_length"))
                                .unwrap_or_default() as i32;
                            let stream = streaming(&s.attributes, code);
                            if kept {
                                upload.endpoint();
                                rows.add("endpoints_v2","id,project_id,trace_id,span_id,parent_span_id,endpoint,duration,recorded_at,status_code,body_size,client_ip,attributes,app_version,server_name,is_stream,is_root",telemetry::params![occurrence,id,trace,span,parent,name,duration,at,code,size,client_ip,json!(fields),version,service,stream,root])?;
                            }
                            "endpoint"
                        }
                        Kind::Task => {
                            if kept {
                                upload.task();
                                rows.add("tasks_v2","id,project_id,trace_id,span_id,parent_span_id,task_name,duration,recorded_at,client_ip,attributes,app_version,server_name,is_root",telemetry::params![occurrence,id,trace,span,parent,s.name,duration,at,client_ip,json!(fields),version,service,root])?;
                            }
                            "task"
                        }
                        Kind::Ai => {
                            if let Some(matcher) = &matcher {
                                ai_calls.push(
                                    ai::ingest::CallData {
                                        project: id,
                                        uuid: &occurrence,
                                        trace: &trace,
                                        span: &span,
                                        parent: &parent,
                                        at: &at,
                                        duration,
                                        status: status.code,
                                        resource: &res.attributes,
                                        service,
                                        version,
                                        matcher,
                                    }
                                    .store(
                                        &rows,
                                        s,
                                        &fields,
                                        &mut payloads,
                                    )?,
                                );
                            }
                            "ai_trace"
                        }
                        Kind::None => "",
                    };
                    issues::Source {
                        symbols_enabled,
                        client,
                        events: &issue_events,
                        scope: &scope.name,
                        project: id,
                        trace: &trace,
                        span: &span,
                        resource: &data,
                        resource_raw: &res.attributes,
                        version,
                    }
                    .span_events(&rows, s, kind, &fields)?;
                }
            }
        }
        rows.finish()?;
        tx.commit()?;
    }
    drop(db);
    ai::ingest::upload(payloads);
    // Go writes each table on its own and notes when each was stored; here one transaction
    // stores them together.
    let stored = format!("{:.1}", started.elapsed().as_secs_f64() * 1000.);
    for table in ["spans", "endpoints", "tasks", "exceptions", "ai_traces"] {
        if table != "ai_traces" || !ai_calls.is_empty() {
            monitoring::request_attr(&format!("ingest.traces.{table}.store_ms"), &stored);
        }
    }
    captures.commit(app, id);
    issue_events.publish(app, id);
    if let Err(e) = monitor::rules::ai(app, id, ai_calls) {
        monitoring::capture_error("AI notification failed", &e.1)
    }
    let mut reasons = vec![];
    if rejected > 0 {
        reasons.push(format!(
            "{rejected} spans need valid non-zero trace and span IDs"
        ))
    }
    if refused > 0 {
        let limit = DAYS_PER_INSERT * INSERTS;
        monitoring::capture(format!(
            "otel span insert: rejected {refused} spans, one request spans more than {limit} daily partitions"
        ));
        reasons.push(format!("{refused} spans could not be stored"))
    }
    let message = reasons.join("; ");
    let rejected = rejected + refused;
    if protobuf {
        let reply = ExportTraceServiceResponse {
            partial_success: (rejected > 0).then_some(ExportTracePartialSuccess {
                rejected_spans: rejected,
                error_message: message,
            }),
        };
        return Ok((
            [("content-type", "application/x-protobuf")],
            reply.encode_to_vec(),
        )
            .into_response());
    }
    Ok(Json(if rejected == 0 {
        json!({})
    } else {
        json!({"partialSuccess":{"rejectedSpans":rejected.to_string(),"errorMessage":message}})
    })
    .into_response())
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Filter {
    key: String,
    value: String,
    exclude: bool,
    contains: bool,
    exists: bool,
}
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Search {
    from_date: Option<DateTime<Utc>>,
    to_date: Option<DateTime<Utc>>,
    service_name: String,
    name: String,
    trace_id: String,
    kind: Option<i32>,
    status: Option<i32>,
    min_duration_ms: f64,
    max_duration_ms: f64,
    attribute_filters: Vec<Filter>,
    order_by: String,
    pagination: groups::Page,
}
pub fn winning(scope: &str) -> String {
    format!(
        "(SELECT *,row_number() OVER (PARTITION BY project_id,trace_id,span_id ORDER BY duration DESC,otlp DESC) AS version FROM spans_v2 WHERE {scope}) WHERE version=1"
    )
}
/// The exact start of a stored span: ClickHouse keeps `recorded_at` in whole seconds.
pub const START: &str = if cfg!(any(feature = "pgch", feature = "duckdb")) {
    "start_time_unix_nano"
} else {
    "CAST(start_time_unix_nano AS INTEGER)"
};
/// Reads a `START` column.
pub fn started(r: &telemetry::Row, column: &str) -> telemetry::Result<DateTime<Utc>> {
    #[cfg(feature = "duckdb")]
    let nanos = r.get::<_, u64>(column)?;
    #[cfg(not(feature = "duckdb"))]
    let nanos = match r.get::<_, rusqlite::types::Value>(column)? {
        rusqlite::types::Value::Text(s) => s.parse().unwrap_or_default(),
        rusqlite::types::Value::Integer(n) => n.max(0) as u64,
        rusqlite::types::Value::Real(n) => n as u64,
        _ => 0,
    };
    Ok(DateTime::from_timestamp(
        (nanos / 1_000_000_000) as i64,
        (nanos % 1_000_000_000) as u32,
    )
    .unwrap_or_default())
}
pub fn topology(r: &telemetry::Row, preview: bool) -> telemetry::Result<Value> {
    let s = |k: &str| r.get::<_, String>(k);
    let at = display_date(s("recorded_at")?);
    let mut row =
        json!({"projectId":s("project_id")?,"traceId":s("trace_id")?,"spanId":s("span_id")?});
    let parent = s("parent_span_id")?;
    if !parent.is_empty() {
        row["parentSpanId"] = json!(parent)
    }
    row["name"] = json!(s("name")?);
    row["startTime"] = json!(display_date(stamp(started(r, "start_time_unix_nano")?)));
    row["duration"] = json!(r.get::<_, i64>("duration")?);
    row["recordedAt"] = json!(at);
    for (col, key) in [("span_kind", "spanKind"), ("status_code", "statusCode")] {
        let val: i32 = r.get(col)?;
        if val != 0 {
            row[key] = json!(val)
        }
    }
    let mut text = vec![("service_name", "serviceName"), ("scope_name", "scopeName")];
    if preview {
        text.extend([
            ("statement_preview", "dbStatement"),
            ("http_status", "httpStatus"),
        ])
    }
    for (col, key) in text {
        let value = s(col)?;
        if !value.is_empty() {
            row[key] = json!(value)
        }
    }
    Ok(row)
}
macro_rules! filter {
    ($($more:expr),*) => {
        &[
            ("fromDate", Go::Time),
            ("toDate", Go::Time),
            ("serviceName", Go::Text),
            ("name", Go::Text),
            ("traceId", Go::Text),
            ("kind", Go::Int32),
            ("status", Go::Int32),
            ("minDurationMs", Go::Float),
            ("maxDurationMs", Go::Float),
            (
                "attributeFilters",
                Go::Rows(
                    "SpanAttributeFilterRequest",
                    &[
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
const SEARCH: gobind::Fields = filter![("orderBy", Go::Text), ("pagination", gobind::PAGE)];
const CHART: gobind::Fields = filter![
    ("attribute", Go::Text),
    ("maxBuckets", Go::Int),
    ("bins", Go::Int)
];
const PATIENCE: Duration = Duration::from_secs(20);
/// What one search or chart may hold in ClickHouse's memory, as in Go's otelSearchSettings.
pub const SETTINGS: &str = if cfg!(feature = "pgch") {
    " SETTINGS max_memory_usage=1073741824"
} else {
    ""
};
pub fn too_slow() -> Error {
    validation("The search took too long. Narrow the time range or add a filter.")
}
/// A search or chart answers its reader even when the store gave up on it.
pub fn unread(e: telemetry::Error, until: Instant) -> Error {
    let slow = Instant::now() >= until || details::graph::over_limit(&e.to_string());
    monitoring::attr("spans.read_limit_hit", &slow.to_string());
    if slow { too_slow() } else { e.into() }
}
pub fn search(app: &App, c: &Call, p: &account::Project) -> Result {
    let req = if c.path == "spans/search" {
        gobind::bind(&c.body, "SpanSearchRequest", SEARCH)?
    } else {
        gobind::bind(&c.body, "SpanChartRequest", CHART)?
    };
    let q: Search = serde_json::from_value(req.clone()).map_err(|_| invalid())?;
    let (Some(from), Some(to)) = (q.from_date, q.to_date) else {
        return Err(validation("A time range is required."));
    };
    if gobind::zero(&from) || gobind::zero(&to) {
        return Err(validation("A time range is required."));
    }
    if to < from {
        return Err(validation("The time range ends before it starts."));
    }
    if to - from > chrono::Duration::days(31) + chrono::Duration::minutes(5) {
        return Err(validation(
            "Span search covers at most 31 days. Narrow the time range.",
        ));
    }
    let trace = q.trace_id.trim().replace('-', "").to_lowercase();
    if !trace.is_empty() && !valid_trace(&trace) {
        return Err(validation("A trace ID is 32 hexadecimal characters."));
    }
    if q.kind.is_some_and(|n| !(0..=5).contains(&n))
        || q.status.is_some_and(|n| !(0..=2).contains(&n))
    {
        return Err(validation("Unknown span kind or status."));
    }
    let filters = q
        .attribute_filters
        .iter()
        .filter(|f| !f.key.is_empty())
        .count();
    if q.attribute_filters.len() > 10 {
        return Err(validation("Too many attribute filters."));
    }
    if [q.min_duration_ms, q.max_duration_ms]
        .iter()
        .any(|v| *v < 0.0 || *v * 1e6 >= i64::MAX as f64)
    {
        return Err(validation(
            "Duration limits must be non-negative and fit within 292 years.",
        ));
    }
    if q.max_duration_ms > 0.0 && q.max_duration_ms < q.min_duration_ms {
        return Err(validation(
            "The maximum duration must be at least the minimum duration.",
        ));
    }

    // Go's traceSpanSearch: the range and which filters narrowed it, never their values.
    let traced = [
        (
            "spans.range_seconds",
            format!("{:.0}", (to - from).num_milliseconds() as f64 / 1000.),
        ),
        ("spans.name_filter", (!q.name.is_empty()).to_string()),
        (
            "spans.service_filter",
            (!q.service_name.is_empty()).to_string(),
        ),
        (
            "spans.trace_filter",
            (!q.trace_id.trim().is_empty()).to_string(),
        ),
        ("spans.kind_filter", q.kind.is_some().to_string()),
        ("spans.status_filter", q.status.is_some().to_string()),
        (
            "spans.duration_filter",
            (q.min_duration_ms > 0.0 || q.max_duration_ms > 0.0).to_string(),
        ),
        ("spans.attribute_filter_count", filters.to_string()),
    ];
    let mut args = vec![p.id.clone(), stamp(from), stamp(to)];
    let mut scope = "project_id=? AND recorded_at BETWEEN ? AND ?".to_string();
    if !trace.is_empty() {
        scope += " AND trace_id=?";
        args.push(trace)
    }
    let mut sql = winning(&scope);
    for (key, v) in [("span_kind", q.kind), ("status_code", q.status)] {
        if let Some(n) = v {
            sql += &format!(" AND {key}=?");
            args.push(n.to_string())
        }
    }
    if !q.service_name.is_empty() {
        sql += " AND service_name=?";
        args.push(q.service_name)
    }
    if !q.name.is_empty() {
        sql += " AND instr(lower(name),lower(?))>0";
        args.push(q.name)
    }
    for (op, limit) in [(">=", q.min_duration_ms), ("<=", q.max_duration_ms)] {
        if limit > 0.0 {
            sql += &format!(" AND duration{op}?");
            args.push(((limit * 1e6) as i64).to_string())
        }
    }
    for f in q.attribute_filters {
        if f.key.is_empty() {
            continue;
        }
        if f.key.len() > 256 || f.key.contains(['"', '\\']) {
            return Err(validation(
                "Attribute keys cannot contain quotes or backslashes.",
            ));
        }
        if !f.exists && f.value.is_empty() {
            return Err(validation(
                "An attribute filter needs a value. To find spans without an attribute, filter on the key not existing.",
            ));
        }
        args.push(format!("$.{}", json!(f.key)));
        sql += if f.exclude { " AND NOT (" } else { " AND (" };
        let attr = telemetry::json_value("span_attributes");
        if f.exists {
            sql += &format!("{})", telemetry::json_has("span_attributes"))
        } else {
            args.push(f.value);
            sql += &if f.contains {
                format!("instr(lower(coalesce({attr},'')),lower(?))>0)")
            } else {
                format!("coalesce({attr},'')=?)")
            };
        }
    }
    let until = Instant::now() + PATIENCE;
    let db = app.view(Some(until))?;
    let traced: Vec<(&str, &str)> = traced.iter().map(|(k, v)| (*k, v.as_str())).collect();
    if c.path != "spans/search" {
        let _failing = monitoring::error_context("error charting spans");
        let attribute = (!req["attribute"].as_str().unwrap_or_default().is_empty()).to_string();
        let mut attrs = traced.clone();
        attrs.push(("spans.chart_attribute", &attribute));
        if c.path == "spans/series" {
            let step = logs::interval(
                from.timestamp(),
                to.timestamp(),
                req["maxBuckets"].as_i64().unwrap_or_default(),
            )
            .to_string();
            attrs.push(("spans.chart_step_seconds", &step));
            return monitoring::spanned("charting spans", &attrs, || {
                charts::query(&db, c, &req, &sql, args, (from, to), until)
            });
        }
        return monitoring::spanned("charting span distribution", &attrs, || {
            charts::query(&db, c, &req, &sql, args, (from, to), until)
        });
    }
    let (page, page_size) = (
        q.pagination.page.to_string(),
        q.pagination.page_size.to_string(),
    );
    let mut attrs = traced.clone();
    attrs.extend([
        ("spans.order_by", q.order_by.as_str()),
        ("spans.page", page.as_str()),
        ("spans.page_size", page_size.as_str()),
    ]);
    let searching = monitoring::span("searching spans");
    let _failing = monitoring::error_context("error searching spans");
    for (k, v) in &attrs {
        monitoring::attr(k, v);
    }
    let offset = q.pagination.offset()?;
    let count = db
        .query_row(
            &format!("SELECT count(*) FROM {sql}{SETTINGS}"),
            params_from_iter(&args),
            |r| r.get::<_, usize>(0),
        )
        .map_err(|e| unread(e, until))?;
    let order = match q.order_by.as_str() {
        "duration desc" => format!("duration DESC,{START} DESC"),
        "duration asc" => format!("duration,{START} DESC"),
        "start_time asc" => format!("{START},span_id"),
        _ => format!("{START} DESC,span_id DESC"),
    };
    let read = || {
        db.prepare(&format!(
            "SELECT * FROM {sql} ORDER BY {order},trace_id,span_id LIMIT {} OFFSET {offset}{SETTINGS}",
            q.pagination.page_size
        ))?
        .query_map(params_from_iter(&args), |r| topology(r, false))?
        .collect::<telemetry::Result<Vec<_>>>()
    };
    let data = read().map_err(|e| unread(e, until))?;
    monitoring::attr("spans.total", &count.to_string());
    drop(searching);
    let list = || {
        db.prepare("SELECT service_name FROM spans_v2 WHERE project_id=? AND recorded_at BETWEEN ? AND ? AND service_name<>'' GROUP BY service_name ORDER BY count(*) DESC LIMIT 100")?
            .query_map(params_from_iter(&args[..3]), |r| r.get::<_, String>(0))?
            .collect::<telemetry::Result<Vec<_>>>()
    };
    // The page can do without the names its filter offers.
    let services = list().unwrap_or_else(|e| {
        let e = e.to_string();
        if Instant::now() < until && !details::graph::over_limit(&e) {
            monitoring::capture_error("error listing span services", &e);
        }
        vec![]
    });
    Ok(json!({"data":data,"pagination":q.pagination.response(count),"services":services}))
}
pub fn graph(app: &App, c: &Call, p: &account::Project) -> Result {
    let path = c.path.split('/').collect::<Vec<_>>();
    let (trace, span) = match path.as_slice() {
        ["spans", "traces", trace] => (*trace, None),
        ["spans", "traces", trace, "spans", span, "attributes"] => {
            (*trace, Some(span.to_ascii_lowercase()))
        }
        _ => return Err(err(404, "")),
    };
    let trace = trace.to_ascii_lowercase();
    let bad = || {
        err(
            400,
            if span.is_some() {
                "Span attributes need a 32 character trace ID, a 16 or 32 character span ID and an RFC 3339 `at` time."
            } else {
                "A trace needs a 32 character hexadecimal ID and an RFC 3339 `at` time."
            },
        )
    };
    if !valid_trace(&trace) || span.as_ref().is_some_and(|s| !valid_span(s)) {
        return Err(bad());
    }
    let (from, to) = window(c).map_err(|_| bad())?;
    if let Some(span) = span {
        let db = app.view(None)?;
        let _clock = details::graph::clock(&db);
        let read = details::graph::attributes(
            &db,
            [&p.id, &trace, &from, &to],
            std::iter::once(span.as_str()),
            32 << 20,
        );
        let fields = match read {
            Err(e) if details::graph::limited(&e) => String::new(),
            read => read?.remove(&span).ok_or(err(404, "Span not found"))?.1,
        };
        if fields.is_empty() {
            return Ok(json!({"attributes":{},"attributesOmitted":true}));
        }
        let attributes: Value = crate::go_json::from_str(&fields).map_err(internal)?;
        return Ok(json!({"attributes":attributes}));
    }
    let projects = app
        .read()?
        .prepare("SELECT id,name FROM projects WHERE organization_id=? ORDER BY created_at")?
        .query_map([p.org], |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let db = app.view(None)?;
    let _clock = details::graph::clock(&db);
    let loading = monitoring::span("loading trace spans");
    let _failing = monitoring::error_context("error loading trace spans");
    let marks = vec!["?"; projects.len()].join(",");
    let sql = winning(&format!(
        "project_id IN ({marks}) AND trace_id=? AND recorded_at BETWEEN ? AND ?"
    ));
    let preview = if cfg!(feature = "pgch") {
        "substringUTF8(if(span_attributes['db.query.text']!='',span_attributes['db.query.text'],span_attributes['db.statement']),1,240) AS statement_preview,
        substringUTF8(if(span_attributes['http.response.status_code']!='',span_attributes['http.response.status_code'],span_attributes['http.status_code']),1,8) AS http_status".to_owned()
    } else {
        let extract = if cfg!(feature = "duckdb") {
            "json_extract_string"
        } else {
            "json_extract"
        };
        format!(
            r#"substr(coalesce({extract}(span_attributes,'$."db.query.text"'),{extract}(span_attributes,'$."db.statement"'),''),1,240) AS statement_preview,
        substr(coalesce(nullif({extract}(span_attributes,'$."http.response.status_code"'),''),{extract}(span_attributes,'$."http.status_code"'),''),1,8) AS http_status"#
        )
    };
    let mut stmt = db.prepare(&format!("SELECT {},{preview} FROM {sql}
        ORDER BY (status_code=2) DESC,(parent_span_id='' OR span_kind IN (2,5)) DESC,duration DESC,span_id LIMIT 20001{}",details::graph::COLUMNS,details::graph::LIMITS))?;
    let mut args = projects
        .iter()
        .map(|(id, _)| id.as_str())
        .collect::<Vec<_>>();
    args.extend([trace.as_str(), &from, &to]);
    let read = stmt
        .query_map(params_from_iter(args), |row| topology(row, true))
        .and_then(|rows| rows.collect());
    let (mut spans, too_large): (Vec<Value>, _) = match read {
        Err(e) if details::graph::limited(&e) => (vec![], true),
        read => (read?, false),
    };
    drop(stmt);
    drop(loading);
    if spans.is_empty() && !too_large {
        return Err(err(404, "Trace not found"));
    }
    let status = if too_large {
        json!({"state":"unavailable","reasons":["read_limit"]})
    } else if spans.len() > 20000 {
        spans.truncate(20000);
        json!({"state":"partial","reasons":["row_limit","most_important"]})
    } else {
        json!({"state":"complete"})
    };
    spans.sort_by_cached_key(|row| {
        (
            date(plan::field(row, "startTime")).ok(),
            plan::field(row, "spanId").to_string(),
        )
    });
    let ids = spans
        .iter()
        .map(|s| plan::field(s, "projectId"))
        .collect::<std::collections::HashSet<_>>();
    let present = projects
        .into_iter()
        .filter(|(id, _)| ids.contains(id.as_str()))
        .map(|(id, name)| json!({"id":id,"name":name}))
        .collect::<Vec<_>>();
    Ok(json!({"spanGraphStatus":status,"spans":spans,"projects":present}))
}

fn valid_span(id: &str) -> bool {
    matches!(id.len(), 16 | 32) && id.bytes().all(|b| b.is_ascii_hexdigit())
}

pub fn valid_trace(id: &str) -> bool {
    id.len() == 32 && valid_span(id) && !id.trim_matches('0').is_empty()
}

fn window(c: &Call) -> Result<(String, String)> {
    let at = date(get(&c.query, "at")).map_err(|_| {
        err(
            400,
            "An RFC 3339 `at` time is required: span reads are held to 24 hours either side of it",
        )
    })?;
    let day = chrono::Duration::days(1);
    Ok((
        stamp(at.checked_sub_signed(day).ok_or_else(invalid)?),
        stamp(at.checked_add_signed(day).ok_or_else(invalid)?),
    ))
}

pub fn raw(app: &App, c: &Call, project: &str) -> Result<Response> {
    let Some((trace, span)) = c
        .path
        .strip_prefix("otel/spans/")
        .and_then(|s| s.split_once('/'))
    else {
        return Err(err(404, ""));
    };
    if !valid_trace(trace) || !valid_span(span) {
        return Err(err(400, "Invalid OTLP trace/span ID"));
    }
    let (from, to) = window(c)?;
    let sql = winning("project_id=? AND trace_id=? AND span_id=? AND recorded_at BETWEEN ? AND ?");
    let payload: Vec<u8> = app
        .view(Some(Instant::now() + Duration::from_secs(10)))?
        .query_row(
            &format!("SELECT otlp FROM {sql}"),
            telemetry::params![
                project,
                trace.to_ascii_lowercase(),
                span.to_ascii_lowercase(),
                from,
                to
            ],
            |r| r.get(0),
        )
        .optional()?
        .filter(|bytes: &Vec<u8>| !bytes.is_empty())
        .ok_or(err(404, "Span not found"))?;
    let resource = ResourceSpans::decode(&payload[..]).map_err(internal)?;
    let response = ExportTraceServiceRequest {
        resource_spans: vec![resource],
    };
    Ok((
        [("content-type", "application/x-protobuf")],
        response.encode_to_vec(),
    )
        .into_response())
}

#[cfg(test)]
mod tests {
    use super::*;
    use opentelemetry_proto::tonic::common::v1::{AnyValue, ArrayValue};

    fn kv(key: &str, value: Field) -> KeyValue {
        KeyValue {
            key: key.into(),
            value: Some(AnyValue { value: Some(value) }),
            ..Default::default()
        }
    }

    #[test]
    fn json_columns_hold_what_the_go_server_writes() {
        let list =
            [Field::IntValue(1), Field::DoubleValue(f64::NAN)].map(|v| AnyValue { value: Some(v) });
        let attributes = vec![
            kv("big", Field::DoubleValue(1e6)),
            kv("small", Field::DoubleValue(1e-7)),
            kv("inf", Field::DoubleValue(f64::INFINITY)),
            kv("html", Field::StringValue("<a>".into())),
            kv(
                "list",
                Field::ArrayValue(ArrayValue {
                    values: list.into(),
                }),
            ),
            kv("traceway.debug_ids", Field::StringValue("{}".into())),
        ];
        let text =
            r#"{"big":1000000,"html":"\u003ca\u003e","inf":"+Inf","list":[1,"NaN"],"small":1e-7}"#;
        assert_eq!(column(&ingest::typed_attrs(&attributes)).unwrap(), text);
        let stored = ingest::stored_attrs(&attributes);
        let stored: Vec<_> = stored
            .iter()
            .map(|(k, v)| (k.as_str(), v.as_str()))
            .collect();
        let want = [
            ("big", "1000000"),
            ("html", "<a>"),
            ("inf", "+Inf"),
            ("list", r#"[1,"NaN"]"#),
            ("small", "1e-7"),
        ];
        assert_eq!(stored, want);
        let event = Event {
            time_unix_nano: 5,
            name: "e".into(),
            attributes: attributes.clone(),
            dropped_attributes_count: 2,
        };
        assert_eq!(
            events_json(&[event]).unwrap(),
            format!(
                r#"[{{"time_unix_nano":5,"name":"e","attributes":{text},"dropped_attributes_count":2}}]"#
            )
        );
        let link = Link {
            trace_id: vec![1],
            span_id: vec![2],
            ..Default::default()
        };
        assert_eq!(
            links_json(&[link]).unwrap(),
            r#"[{"trace_id":"01","span_id":"02","trace_state":"","flags":0,"attributes":{},"dropped_attributes_count":0}]"#
        );
        assert_eq!(
            column(&metadata(&[], 3)).unwrap(),
            r#"{"attributes":{},"droppedAttributesCount":3}"#
        );
    }
}
