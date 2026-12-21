//! Copies the trace tables V2 replaced into the V2 tables (`V2_MOVE_OVER`), like Go's
//! `repositories/telemetry/move_over.go`: UTC days newest first, tables in owner order within a day,
//! progress in `v2_move_over_days` so a pass stops and resumes.
use super::*;
use opentelemetry_proto::tonic::{
    common::v1::{AnyValue, InstrumentationScope, KeyValue, any_value::Value as Field},
    resource::v1::Resource,
    trace::v1::{ResourceSpans, ScopeSpans, Span, Status},
};
use prost::Message;
use std::{
    collections::{BTreeMap, HashSet},
    sync::atomic::{AtomicBool, Ordering},
};

#[cfg(feature = "duckdb")]
type Sql = duckdb::types::Value;
#[cfg(not(feature = "duckdb"))]
type Sql = rusqlite::types::Value;
type Fields = BTreeMap<String, String>;
type Outcome<T = ()> = anyhow::Result<T>;
// Project, id, trace, span and time at the destination's precision.
type Occurrence = (Uuid, Uuid, String, String, i64);

const PAGE: usize = 20_000;
const CHUNK: usize = 500;
const PROGRESS: Duration = Duration::from_secs(10);
const INTERVAL: Duration = Duration::from_secs(3600);
const TABLES: [&str; 5] = [
    "endpoints",
    "tasks",
    "ai_traces",
    "exception_stack_traces",
    "spans",
];
const ZERO: &str = "0000000000000000";

fn day() -> chrono::Duration {
    chrono::Duration::days(1)
}
fn text(s: impl Into<String>) -> Sql {
    Sql::Text(s.into())
}
fn int(n: i64) -> Sql {
    #[cfg(feature = "duckdb")]
    return Sql::BigInt(n);
    #[cfg(not(feature = "duckdb"))]
    Sql::Integer(n)
}
fn real(x: f64) -> Sql {
    #[cfg(feature = "duckdb")]
    return Sql::Double(x);
    #[cfg(not(feature = "duckdb"))]
    Sql::Real(x)
}
fn as_int(v: &Sql) -> Option<i64> {
    match v {
        #[cfg(feature = "duckdb")]
        Sql::BigInt(n) => Some(*n),
        #[cfg(not(feature = "duckdb"))]
        Sql::Integer(n) => Some(*n),
        _ => None,
    }
}
fn opt(s: Option<String>) -> Sql {
    s.map_or(Sql::Null, Sql::Text)
}
fn fail(e: Error) -> anyhow::Error {
    anyhow::anyhow!("{} {}", e.0, e.1)
}

// Columns compared, filtered or returned as text the same way on every backend.
fn txt(column: &str) -> String {
    if cfg!(feature = "pgch") {
        format!("toString({column})")
    } else if cfg!(feature = "duckdb") {
        format!("CAST({column} AS VARCHAR)")
    } else {
        column.into()
    }
}
fn coalesce(column: &str) -> String {
    if cfg!(feature = "pgch") {
        format!("ifNull(toString({column}),'')")
    } else {
        format!("COALESCE({},'')", txt(column))
    }
}

fn parse_time(s: &str) -> Option<DateTime<Utc>> {
    let s = s.trim().trim_end_matches(" +0000 UTC");
    if let Ok(t) = DateTime::parse_from_rfc3339(s) {
        return Some(t.with_timezone(&Utc));
    }
    ["%Y-%m-%d %H:%M:%S%.f", "%Y-%m-%dT%H:%M:%S%.f"]
        .iter()
        .find_map(|f| chrono::NaiveDateTime::parse_from_str(s, f).ok())
        .map(|t| t.and_utc())
}
fn nanos(t: DateTime<Utc>) -> i64 {
    t.timestamp_nanos_opt().unwrap_or_default()
}
// Matches the destination column's precision, so a resumed day recognises what it wrote.
fn occurrence_time(table: &str, t: DateTime<Utc>) -> i64 {
    let n = nanos(t);
    let unit = if cfg!(feature = "pgch") && table == "ai_traces" {
        1_000_000
    } else if cfg!(any(feature = "pgch", feature = "duckdb")) {
        1_000
    } else {
        1
    };
    n - n.rem_euclid(unit)
}

fn normalize(id: &str) -> String {
    id.trim().replace('-', "").to_lowercase()
}
fn hex_id(id: Uuid) -> String {
    id.simple().to_string()
}
fn valid_trace(id: &str) -> bool {
    id.len() == 32
        && id != format!("{ZERO}{ZERO}")
        && id
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}
fn span_hex(id: &str) -> String {
    let mut id = normalize(id);
    if id.len() == 32 && id.starts_with(ZERO) {
        id = id[16..].into();
    }
    if id.trim_matches('0').is_empty() {
        return String::new();
    }
    id
}
fn legacy_id(id: Uuid, project: Uuid, at: DateTime<Utc>, duration: i64, name: &str) -> Uuid {
    if !id.is_nil() {
        return id;
    }
    Uuid::new_v5(
        &project,
        format!("{}|{duration}|{name}", nanos(at)).as_bytes(),
    )
}
fn trace_from_legacy(fields: &Fields, distributed: &str, id: Uuid) -> String {
    let source = normalize(fields.get("traceway.otel.trace_id").map_or("", |s| s));
    if valid_trace(&source) {
        return source;
    }
    let source = normalize(distributed);
    if valid_trace(&source) {
        return source;
    }
    hex_id(id)
}
fn without_identity(mut fields: Fields) -> Fields {
    fields.retain(|k, _| !k.starts_with("traceway.otel."));
    fields
}
fn uuid(s: &str) -> Uuid {
    Uuid::parse_str(s).unwrap_or_default()
}

#[derive(Clone, Copy)]
enum Kind {
    Text,
    Nullable,
    Int,
    Real,
}
use Kind::*;

// Columns a V2 row takes over from its legacy row unchanged.
fn carried(table: &str) -> &'static [(&'static str, Kind)] {
    match table {
        "endpoints" => &[
            ("status_code", Int),
            ("body_size", Int),
            ("client_ip", Text),
            ("app_version", Text),
            ("server_name", Text),
            ("is_stream", Int),
            ("is_root", Int),
        ],
        "tasks" => &[
            ("client_ip", Text),
            ("app_version", Text),
            ("server_name", Text),
            ("is_root", Int),
        ],
        "ai_traces" => &[
            ("status_code", Int),
            ("model", Text),
            ("response_model", Text),
            ("provider", Text),
            ("operation", Text),
            ("input_tokens", Int),
            ("output_tokens", Int),
            ("total_tokens", Int),
            ("cached_tokens", Int),
            ("reasoning_tokens", Int),
            ("input_cost", Real),
            ("output_cost", Real),
            ("total_cost", Real),
            ("user_id", Text),
            ("finish_reason", Text),
            ("server_name", Text),
            ("app_version", Text),
            ("storage_key", Text),
            ("is_root", Int),
            ("conversation_id", Text),
            ("tool_call_count", Int),
            ("tool_names", Text),
            ("flagged", Int),
            ("flagged_terms", Text),
        ],
        "exception_stack_traces" => &[
            ("exception_hash", Text),
            ("stack_trace", Text),
            ("app_version", Text),
            ("server_name", Text),
            ("is_message", Int),
            ("session_id", Nullable),
        ],
        _ => &[],
    }
}
fn name_column(table: &str) -> &'static str {
    match table {
        "endpoints" => "endpoint",
        "tasks" => "task_name",
        "ai_traces" => "trace_name",
        _ => "name",
    }
}
fn destination(table: &str) -> &'static str {
    match table {
        "endpoints" => "endpoints_v2",
        "tasks" => "tasks_v2",
        "ai_traces" => "ai_traces_v2",
        "exception_stack_traces" => "exceptions_v2",
        _ => "spans_v2",
    }
}
// Legacy history is immutable: a stable full-row order makes offsets inside one overfull second repeatable.
fn page_order(table: &str) -> String {
    let columns = match table {
        "endpoints" => {
            "id, project_id, endpoint, duration, recorded_at, status_code, body_size, client_ip, attributes, app_version, server_name, distributed_trace_id, span_id, is_stream, is_root"
        }
        "tasks" => {
            "id, project_id, task_name, duration, recorded_at, client_ip, attributes, app_version, server_name, distributed_trace_id, span_id, is_root"
        }
        "ai_traces" => {
            "id, project_id, recorded_at, duration, status_code, model, response_model, provider, operation, input_tokens, output_tokens, total_tokens, cached_tokens, reasoning_tokens, input_cost, output_cost, total_cost, trace_name, user_id, finish_reason, server_name, app_version, storage_key, attributes, distributed_trace_id, is_root, conversation_id, tool_call_count, tool_names, flagged, flagged_terms"
        }
        "exception_stack_traces" => {
            "id, project_id, trace_id, trace_type, exception_hash, stack_trace, recorded_at, attributes, app_version, server_name, is_message, distributed_trace_id, session_id"
        }
        _ => {
            "project_id, id, trace_id, parent_span_id, name, start_time, duration, recorded_at, attributes"
        }
    };
    if cfg!(feature = "pgch") {
        format!("toJSONString(tuple({columns}))")
    } else {
        columns.into()
    }
}
fn select(table: &str) -> String {
    let mut columns = vec![
        format!("{} AS id_t", txt("id")),
        format!("{} AS project_id_t", txt("project_id")),
        format!("{} AS recorded_at_t", txt("recorded_at")),
        if table == "exception_stack_traces" {
            "0 AS duration".into()
        } else {
            "duration".into()
        },
        "attributes".into(),
    ];
    match table {
        "spans" => columns.extend([
            format!("{} AS trace_id_t", txt("trace_id")),
            format!("{} AS parent_span_id_t", coalesce("parent_span_id")),
            "name".into(),
            format!("{} AS start_time_t", txt("start_time")),
        ]),
        "exception_stack_traces" => columns.extend([
            format!("{} AS trace_id_t", coalesce("trace_id")),
            "trace_type".into(),
            format!(
                "{} AS distributed_trace_id_t",
                coalesce("distributed_trace_id")
            ),
        ]),
        _ => {
            columns.push(name_column(table).into());
            columns.push(format!(
                "{} AS distributed_trace_id_t",
                coalesce("distributed_trace_id")
            ));
            columns.push(if table == "ai_traces" {
                "'' AS span_id_t".into()
            } else {
                format!("{} AS span_id_t", coalesce("span_id"))
            });
        }
    }
    for (column, kind) in carried(table) {
        columns.push(match kind {
            Nullable => format!("{} AS {column}_t", txt(column)),
            _ => column.to_string(),
        });
    }
    columns.join(",")
}

#[derive(Clone)]
struct Legacy {
    id: Uuid,
    project: Uuid,
    at: DateTime<Utc>,
    duration: i64,
    fields: Fields,
    name: String,
    trace: String,
    span: String,
    distributed: String,
    trace_type: String,
    parent: String,
    start: DateTime<Utc>,
    carried: Vec<Sql>,
}

// Selected expressions carry a suffix: ClickHouse resolves an alias before a column of the same name.
const ALIASED: [&str; 9] = [
    "id",
    "project_id",
    "recorded_at",
    "trace_id",
    "parent_span_id",
    "start_time",
    "distributed_trace_id",
    "span_id",
    "session_id",
];
fn key(column: &str) -> String {
    if ALIASED.contains(&column) {
        format!("{column}_t")
    } else {
        column.into()
    }
}

fn read(row: &telemetry::Row, table: &str) -> telemetry::Result<Legacy> {
    let time = |c: &str| -> telemetry::Result<DateTime<Utc>> {
        Ok(parse_time(&row.get::<_, String>(key(c).as_str())?).unwrap_or_default())
    };
    let raw: String = row.get("attributes")?;
    let fields = crate::go_json::from_str::<Fields>(&raw).unwrap_or_default();
    let at = time("recorded_at")?;
    let string = |c: &str| {
        row.get::<_, Option<String>>(key(c).as_str())
            .map(Option::unwrap_or_default)
    };
    let mut values = vec![];
    for (column, kind) in carried(table) {
        values.push(match kind {
            Text => text(string(column)?),
            Nullable => opt(row.get(key(column).as_str())?),
            Int => int(row.get::<_, Option<i64>>(*column)?.unwrap_or_default()),
            Real => real(row.get::<_, Option<f64>>(*column)?.unwrap_or_default()),
        });
    }
    let spans = table == "spans";
    Ok(Legacy {
        id: uuid(&string("id")?),
        project: uuid(&string("project_id")?),
        at,
        duration: row.get::<_, Option<i64>>("duration")?.unwrap_or_default(),
        fields,
        name: if table == "exception_stack_traces" {
            String::new()
        } else {
            string(name_column(table))?
        },
        trace: if spans || table == "exception_stack_traces" {
            string("trace_id")?
        } else {
            String::new()
        },
        span: if spans || table == "exception_stack_traces" {
            String::new()
        } else {
            string("span_id")?
        },
        distributed: if spans {
            String::new()
        } else {
            string("distributed_trace_id")?
        },
        trace_type: if table == "exception_stack_traces" {
            string("trace_type")?
        } else {
            String::new()
        },
        parent: if spans {
            string("parent_span_id")?
        } else {
            String::new()
        },
        start: if spans { time("start_time")? } else { at },
        carried: values,
    })
}

#[derive(Clone)]
struct Owner {
    trace: String,
    span: String,
    server: String,
    at: DateTime<Utc>,
}
#[derive(Default)]
struct Owners(HashMap<(Uuid, Uuid), Vec<Owner>>);
impl Owners {
    // An OTel id was a span id, which repeats across traces, so the owner is the one recorded nearest.
    fn nearest(&self, project: Uuid, id: Uuid, at: DateTime<Utc>) -> Option<&Owner> {
        let mut best: Option<&Owner> = None;
        for candidate in self.0.get(&(project, id)).into_iter().flatten() {
            if best.is_none_or(|b| (candidate.at - at).abs() < (b.at - at).abs()) {
                best = Some(candidate);
            }
        }
        best
    }
}

struct Entity {
    id: Uuid,
    project: Uuid,
    trace: String,
    span: String,
    at: DateTime<Utc>,
    fields: Fields,
    trace_type: String,
    row: Legacy,
}
struct SpanRow {
    project: Uuid,
    trace: String,
    span: String,
    parent: String,
    name: String,
    start: DateTime<Utc>,
    duration: i64,
    kind: i32,
    status: i32,
    service: String,
    fields: Fields,
}

fn server(row: &Legacy, table: &str) -> String {
    carried(table)
        .iter()
        .zip(&row.carried)
        .find_map(|((c, _), v)| match (c, v) {
            (&"server_name", Sql::Text(s)) => Some(s.clone()),
            _ => None,
        })
        .unwrap_or_default()
}

fn map_entity(table: &str, row: &Legacy) -> (Entity, SpanRow) {
    let id = legacy_id(row.id, row.project, row.at, row.duration, &row.name);
    let trace = trace_from_legacy(&row.fields, &row.distributed, id);
    let mut at = row.at;
    let (span, kind) = match table {
        "ai_traces" => (span_hex(&id.to_string()), 3),
        _ => {
            let span = span_hex(&row.span);
            if span.is_empty() {
                (hex_id(id), if table == "tasks" { 1 } else { 2 })
            } else {
                // The old ingest recorded an OTel task at its end; V2 records every span at its start.
                if table == "tasks" {
                    at -= chrono::Duration::nanoseconds(row.duration);
                }
                (span, if table == "tasks" { 5 } else { 2 })
            }
        }
    };
    let fields = without_identity(row.fields.clone());
    let status = match (table, row.carried.first().and_then(as_int)) {
        ("endpoints", Some(code)) if code >= 500 => 2,
        _ => 0,
    };
    let span_row = SpanRow {
        project: row.project,
        trace: trace.clone(),
        span: span.clone(),
        parent: String::new(),
        name: row.name.clone(),
        start: at,
        duration: row.duration,
        kind,
        status,
        service: server(row, table),
        fields: fields.clone(),
    };
    (
        Entity {
            id,
            project: row.project,
            trace,
            span,
            at,
            fields,
            trace_type: String::new(),
            row: row.clone(),
        },
        span_row,
    )
}

fn map_exception(row: &Legacy, owners: &Owners) -> Entity {
    let mut distributed = normalize(&row.distributed);
    if !valid_trace(&distributed) {
        distributed.clear();
    }
    let owner = Uuid::parse_str(&row.trace);
    let found = owner
        .as_ref()
        .ok()
        .and_then(|o| owners.nearest(row.project, *o, row.at));
    let (trace, span, trace_type) = match (owner, found) {
        (Err(_), _) => (distributed, String::new(), String::new()),
        (Ok(o), None) if o.is_nil() => (distributed, String::new(), String::new()),
        (Ok(_), Some(f)) => (f.trace.clone(), f.span.clone(), row.trace_type.clone()),
        (Ok(o), None) => (hex_id(o), String::new(), String::new()),
    };
    Entity {
        id: row.id,
        project: row.project,
        trace,
        span,
        at: row.at,
        fields: without_identity(row.fields.clone()),
        trace_type,
        row: row.clone(),
    }
}

fn map_span(row: &Legacy, owners: &Owners) -> SpanRow {
    let owner = uuid(&row.trace);
    let run = hex_id(legacy_id(owner, row.project, row.at, 0, ""));
    let mut span = SpanRow {
        project: row.project,
        trace: run.clone(),
        span: span_hex(
            &legacy_id(row.id, row.project, row.start, row.duration, &row.name).to_string(),
        ),
        parent: span_hex(&row.parent),
        name: row.name.clone(),
        start: row.start,
        duration: row.duration,
        kind: 0,
        status: 0,
        service: String::new(),
        fields: without_identity(row.fields.clone()),
    };
    let found = owners.nearest(row.project, owner, row.at);
    if let Some(f) = found {
        span.trace = f.trace.clone();
        span.service = f.server.clone();
    }
    if span.parent.is_empty() {
        // Only a native span was stored without a parent: it hangs under its run.
        span.parent = found.map_or(run, |f| f.span.clone());
    }
    span
}

fn attr(key: &str, value: &str) -> KeyValue {
    KeyValue {
        key: key.into(),
        value: Some(AnyValue {
            value: Some(Field::StringValue(value.into())),
        }),
        ..Default::default()
    }
}
// OTLP span ids are eight bytes; a native 16-byte id maps through the same domain-separated hash as ingest.
fn otlp_span_id(id: &str) -> Outcome<Vec<u8>> {
    let raw = hex::decode(id).unwrap_or_default();
    anyhow::ensure!(
        matches!(raw.len(), 8 | 16) && raw.iter().any(|b| *b != 0),
        "invalid span ID {id:?}"
    );
    if raw.len() == 8 {
        return Ok(raw);
    }
    let digest = Sha256::new()
        .chain_update(b"traceway.native.span-id.v1:")
        .chain_update(&raw)
        .finalize();
    let mut result = digest[..8].to_vec();
    if result == [0; 8] {
        result[7] = 1
    }
    Ok(result)
}

fn insert_span(db: &telemetry::Connection, s: &SpanRow) -> Outcome {
    let trace = hex::decode(&s.trace).unwrap_or_default();
    anyhow::ensure!(
        trace.len() == 16 && trace.iter().any(|b| *b != 0),
        "invalid trace ID {:?}",
        s.trace
    );
    let start = nanos(s.start) as u64;
    let end = start.wrapping_add_signed(s.duration);
    let mut attributes: Vec<_> = s
        .fields
        .iter()
        .filter(|(k, _)| {
            !matches!(
                k.as_str(),
                "traceway.native.span_id" | "traceway.native.parent_span_id"
            )
        })
        .map(|(k, v)| attr(k, v))
        .collect();
    if s.span.len() == 32 {
        attributes.push(attr("traceway.native.span_id", &s.span));
    }
    if s.parent.len() == 32 {
        attributes.push(attr("traceway.native.parent_span_id", &s.parent));
    }
    let resource = Resource {
        attributes: if s.service.is_empty() {
            vec![]
        } else {
            vec![attr("service.name", &s.service)]
        },
        ..Default::default()
    };
    let raw = Span {
        trace_id: trace,
        span_id: otlp_span_id(&s.span)?,
        parent_span_id: if s.parent.is_empty() {
            vec![]
        } else {
            otlp_span_id(&s.parent)?
        },
        name: s.name.clone(),
        kind: s.kind,
        start_time_unix_nano: start,
        end_time_unix_nano: end,
        attributes,
        status: (s.status != 0).then_some(Status {
            code: s.status,
            ..Default::default()
        }),
        ..Default::default()
    };
    let metadata = json!({"attributes":ingest::attrs(&resource.attributes)});
    let payload = ResourceSpans {
        resource: Some(resource),
        scope_spans: vec![ScopeSpans {
            scope: Some(InstrumentationScope::default()),
            spans: vec![raw],
            ..Default::default()
        }],
        ..Default::default()
    }
    .encode_to_vec();
    let mut fields = s.fields.clone();
    fields.remove("traceway.debug_ids");
    if let Some(session) = fields.get_mut("session.id")
        && let Ok(id) = Uuid::parse_str(session)
    {
        *session = id.to_string();
    }
    let at = if start == 0 || start > 4_294_967_295_000_000_000 {
        now()
    } else {
        ingest::otel_time(start)
    };
    db.prepare_cached(&telemetry::span_insert(
        "span_id,parent_span_id,name,span_kind,status_code,service_name,start_time_unix_nano,end_time_unix_nano,duration,recorded_at,span_attributes,resource,scope,otlp",
    ))?
    .execute(telemetry::params![
        s.project.to_string(),
        s.trace,
        s.span,
        s.parent,
        s.name,
        s.kind,
        s.status,
        s.service,
        start.to_string(),
        end.to_string(),
        s.duration,
        at,
        json!(fields),
        metadata,
        json!({"attributes":{}}),
        payload
    ])?;
    Ok(())
}

fn insert_entity(db: &telemetry::Connection, table: &str, e: &Entity) -> Outcome {
    let mut columns = vec![
        "id",
        "project_id",
        "trace_id",
        "span_id",
        "recorded_at",
        "attributes",
    ];
    let mut values = vec![
        text(e.id.to_string()),
        text(e.project.to_string()),
        text(e.trace.clone()),
        text(e.span.clone()),
        text(stamp(e.at)),
        text(json!(e.fields).to_string()),
    ];
    if table == "exception_stack_traces" {
        columns.push("trace_type");
        values.push(text(e.trace_type.clone()));
    } else {
        columns.extend(["parent_span_id", name_column(table), "duration"]);
        values.extend([text(""), text(e.row.name.clone()), int(e.row.duration)]);
    }
    columns.extend(carried(table).iter().map(|(c, _)| *c));
    values.extend(e.row.carried.iter().cloned());
    let sql = format!(
        "INSERT INTO {}({}) VALUES({})",
        destination(table),
        columns.join(","),
        vec!["?"; columns.len()].join(",")
    );
    db.prepare_cached(&sql)?
        .execute(telemetry::params_from_iter(values))?;
    Ok(())
}

struct Mover<'a> {
    app: &'a App,
    page: usize,
    started: Instant,
}

impl Mover<'_> {
    fn rows(&self, table: &str, sql: &str, args: Vec<Sql>) -> Outcome<Vec<Legacy>> {
        let db = self.app.view(None).map_err(fail)?;
        let read_all = || -> telemetry::Result<Vec<Legacy>> {
            let mut stmt = db.prepare(sql)?;
            let mut rows = stmt.query(telemetry::params_from_iter(args))?;
            let mut found = vec![];
            while let Some(row) = rows.next()? {
                found.push(read(row, table)?);
            }
            Ok(found)
        };
        read_all().map_err(|e| anyhow::anyhow!("{e} in {sql}"))
    }
    fn window(
        &self,
        table: &str,
        from: DateTime<Utc>,
        to: DateTime<Utc>,
        offset: Option<usize>,
    ) -> Outcome<Vec<Legacy>> {
        let order = offset.map_or(String::new(), |o| {
            format!(
                " ORDER BY {} LIMIT {} OFFSET {o}",
                page_order(table),
                self.page
            )
        });
        let limit = if offset.is_some() {
            String::new()
        } else {
            format!(" LIMIT {}", self.page)
        };
        let sql = format!(
            "SELECT {} FROM {table} WHERE recorded_at>=? AND recorded_at<?{order}{limit}",
            select(table)
        );
        self.rows(table, &sql, vec![text(stamp(from)), text(stamp(to))])
    }
    fn owners(
        &self,
        ids: HashSet<Uuid>,
        from: DateTime<Utc>,
        to: DateTime<Utc>,
    ) -> Outcome<Owners> {
        let mut found = Owners::default();
        let ids: Vec<_> = ids.into_iter().collect();
        for chunk in ids.chunks(CHUNK) {
            for table in ["endpoints", "tasks", "ai_traces"] {
                let sql = format!(
                    "SELECT {} FROM {table} WHERE {} IN ({}) AND recorded_at>=? AND recorded_at<?",
                    select(table),
                    txt("id"),
                    vec!["?"; chunk.len()].join(",")
                );
                let mut args: Vec<_> = chunk.iter().map(|id| text(id.to_string())).collect();
                args.extend([text(stamp(from - day())), text(stamp(to + day()))]);
                for row in self.rows(table, &sql, args)? {
                    let (entity, span) = map_entity(table, &row);
                    found
                        .0
                        .entry((row.project, row.id))
                        .or_default()
                        .push(Owner {
                            trace: entity.trace,
                            span: entity.span,
                            server: span.service,
                            at: row.at,
                        });
                }
            }
        }
        Ok(found)
    }
    fn moved_ids(
        &self,
        table: &str,
        ids: &[Uuid],
        from: DateTime<Utc>,
        to: DateTime<Utc>,
    ) -> Outcome<HashSet<Occurrence>> {
        let mut moved = HashSet::new();
        for chunk in ids.chunks(CHUNK) {
            let sql = format!(
                "SELECT {} AS project_id_t,{} AS id_t,trace_id,span_id,{} AS recorded_at_t FROM {} WHERE recorded_at>=? AND recorded_at<? AND {} IN ({})",
                txt("project_id"),
                txt("id"),
                txt("recorded_at"),
                destination(table),
                txt("id"),
                vec!["?"; chunk.len()].join(",")
            );
            let mut args = vec![text(stamp(truncate(from))), text(stamp(to + second()))];
            args.extend(chunk.iter().map(|id| text(id.to_string())));
            let db = self.app.view(None).map_err(fail)?;
            let mut stmt = db.prepare(&sql)?;
            let mut rows = stmt.query(telemetry::params_from_iter(args))?;
            while let Some(r) = rows.next()? {
                let at = parse_time(&r.get::<_, String>("recorded_at_t")?).unwrap_or_default();
                moved.insert((
                    uuid(&r.get::<_, String>("project_id_t")?),
                    uuid(&r.get::<_, String>("id_t")?),
                    r.get("trace_id")?,
                    r.get("span_id")?,
                    occurrence_time(table, at),
                ));
            }
        }
        Ok(moved)
    }
    // On a resumed day, leaves out the spans the interrupted run already wrote.
    fn unmoved_spans(
        &self,
        spans: Vec<SpanRow>,
        mut from: DateTime<Utc>,
        mut to: DateTime<Utc>,
    ) -> Outcome<Vec<SpanRow>> {
        let mut traces = HashSet::new();
        for s in &spans {
            from = from.min(s.start);
            to = to.max(s.start);
            traces.insert(s.trace.clone());
        }
        let traces = Vec::from_iter(traces);
        let mut moved = HashSet::new();
        for chunk in traces.chunks(CHUNK) {
            let sql = format!(
                "SELECT {} AS project_id_t,trace_id,span_id FROM spans_v2 WHERE recorded_at>=? AND recorded_at<? AND trace_id IN ({})",
                txt("project_id"),
                vec!["?"; chunk.len()].join(",")
            );
            let mut args = vec![text(stamp(truncate(from))), text(stamp(to + second()))];
            args.extend(chunk.iter().cloned().map(text));
            let db = self.app.view(None).map_err(fail)?;
            let mut stmt = db.prepare(&sql)?;
            let mut rows = stmt.query(telemetry::params_from_iter(args))?;
            while let Some(r) = rows.next()? {
                moved.insert((
                    uuid(&r.get::<_, String>("project_id_t")?),
                    r.get::<_, String>("trace_id")?,
                    r.get::<_, String>("span_id")?,
                ));
            }
        }
        Ok(spans
            .into_iter()
            .filter(|s| !moved.contains(&(s.project, s.trace.clone(), s.span.clone())))
            .collect())
    }
    fn write(
        &self,
        table: &str,
        rows: Vec<Legacy>,
        mut from: DateTime<Utc>,
        to: DateTime<Utc>,
        resumed: bool,
    ) -> Outcome {
        let mut entities = vec![];
        let mut spans = vec![];
        match table {
            "spans" => {
                let owners =
                    self.owners(rows.iter().map(|r| uuid(&r.trace)).collect(), from, to)?;
                spans = rows.iter().map(|r| map_span(r, &owners)).collect();
            }
            "exception_stack_traces" => {
                let owners = self.owners(
                    rows.iter()
                        .filter_map(|r| Uuid::parse_str(&r.trace).ok())
                        .collect(),
                    from,
                    to,
                )?;
                entities = rows.iter().map(|r| map_exception(r, &owners)).collect();
            }
            _ => {
                for row in &rows {
                    if table == "tasks" && !row.span.is_empty() {
                        from = from.min(row.at - chrono::Duration::nanoseconds(row.duration));
                    }
                    let (entity, span) = map_entity(table, row);
                    entities.push(entity);
                    spans.push(span);
                }
            }
        }
        if resumed {
            if !entities.is_empty() {
                let ids: Vec<_> = entities.iter().map(|e| e.id).collect();
                let moved = self.moved_ids(table, &ids, from, to)?;
                let mut kept = (vec![], vec![]);
                let paired = table != "exception_stack_traces";
                let mut spans_iter = spans.into_iter();
                for e in entities {
                    let span = if paired { spans_iter.next() } else { None };
                    if moved.contains(&(
                        e.project,
                        e.id,
                        e.trace.clone(),
                        e.span.clone(),
                        occurrence_time(table, e.at),
                    )) {
                        continue;
                    }
                    kept.0.push(e);
                    kept.1.extend(span);
                }
                (entities, spans) = kept;
            }
            if !spans.is_empty() {
                spans = self.unmoved_spans(spans, from, to)?;
            }
        }
        let mut db = self.app.store().map_err(fail)?;
        let tx = db.transaction()?;
        for span in &spans {
            insert_span(&tx, span)?;
        }
        // An entity that is stored vouches for its span when a resumed day skips it.
        #[cfg(feature = "pgch")]
        tx.flush_table("spans_v2")?;
        for entity in &entities {
            insert_entity(&tx, table, entity)?;
        }
        tx.commit()?;
        Ok(())
    }
    // Probes a slice without ordering; only a paged read writes a full page, since a full probe may omit rows.
    fn slice(
        &self,
        table: &str,
        from: DateTime<Utc>,
        to: DateTime<Utc>,
        offset: Option<usize>,
        resumed: bool,
    ) -> Outcome<(usize, bool)> {
        let rows = self.window(table, from, to, offset)?;
        let count = rows.len();
        let full = count >= self.page;
        if count == 0 || (full && offset.is_none()) {
            return Ok((0, full));
        }
        self.write(table, rows, from, to, resumed)?;
        Ok((count, full))
    }
    fn day(
        &self,
        table: &str,
        start: DateTime<Utc>,
        resumed: bool,
        stop: &AtomicBool,
    ) -> Outcome<i64> {
        let label = start.format("%Y-%m-%d").to_string();
        let mut total = 0i64;
        let began = Instant::now();
        let mut last = began;
        let mut report = |total: i64| -> Outcome {
            if last.elapsed() < PROGRESS {
                return Ok(());
            }
            save(self.app, table, &label, "started", total)?;
            log(&format!(
                "{label} {table}: in progress, {total} source rows processed in {:?}",
                began.elapsed()
            ));
            last = Instant::now();
            Ok(())
        };
        let (mut width, end) = (chrono::Duration::hours(1), start + day());
        let mut cursor = start;
        while cursor < end {
            anyhow::ensure!(!stop.load(Ordering::Relaxed), "move-over cancelled");
            let to = (cursor + width).min(end);
            let mut moved = 0;
            if to - cursor > second() {
                let (n, full) = self.slice(table, cursor, to, None, resumed)?;
                if full {
                    width = ((to - cursor) / 2).max(second());
                    width -= chrono::Duration::nanoseconds(width.subsec_nanos() as i64);
                    continue;
                }
                moved = n;
                total += n as i64;
            } else {
                let mut offset = 0;
                loop {
                    anyhow::ensure!(!stop.load(Ordering::Relaxed), "move-over cancelled");
                    let (n, more) = self.slice(table, cursor, to, Some(offset), resumed)?;
                    moved += n;
                    total += n as i64;
                    offset += n;
                    report(total)?;
                    if !more {
                        break;
                    }
                }
            }
            cursor = to;
            report(total)?;
            // A sparse stretch widens the slice again, so one busy second does not slow the rest of the day.
            if moved * 2 <= self.page {
                width = (width * 2).min(day());
            }
        }
        Ok(total)
    }
}

fn second() -> chrono::Duration {
    chrono::Duration::seconds(1)
}
fn truncate(t: DateTime<Utc>) -> DateTime<Utc> {
    DateTime::from_timestamp(t.timestamp(), 0).unwrap_or(t)
}
fn midnight(t: DateTime<Utc>) -> DateTime<Utc> {
    t.date_naive().and_hms_opt(0, 0, 0).unwrap().and_utc()
}
fn log(message: &str) {
    eprintln!("[tracewaybackend] move-over: {message}");
}

fn save(app: &App, table: &str, day: &str, state: &str, rows: i64) -> Outcome {
    app.db().map_err(fail)?.execute(
        "INSERT INTO v2_move_over_days (source_table, day, state, moved_rows, updated_at) VALUES (?, ?, ?, ?, ?)
         ON CONFLICT (source_table, day) DO UPDATE SET state = excluded.state, moved_rows = excluded.moved_rows, updated_at = excluded.updated_at",
        params![table, day, state, rows, Utc::now().to_rfc3339_opts(SecondsFormat::AutoSi, true)],
    )?;
    Ok(())
}

fn bounds(app: &App, table: &str) -> Outcome<Option<(DateTime<Utc>, DateTime<Utc>)>> {
    let db = app.view(None).map_err(fail)?;
    let (count, low, high) = db.query_row(
        &format!(
            "SELECT count(*), {}, {} FROM {table}",
            txt("min(recorded_at)"),
            txt("max(recorded_at)")
        ),
        [],
        |r| {
            Ok((
                r.get::<_, i64>(0)?,
                r.get::<_, Option<String>>(1)?,
                r.get::<_, Option<String>>(2)?,
            ))
        },
    )?;
    let parsed = |s: Option<String>| s.as_deref().and_then(parse_time);
    Ok(match (count, parsed(low), parsed(high)) {
        (1.., Some(low), Some(high)) => Some((midnight(low), midnight(high))),
        _ => None,
    })
}

/// One pass: returns when history is exhausted, or with the first failure after every worker stopped.
pub fn run(app: &App, oldest: Option<DateTime<Utc>>, workers: usize, page: usize) -> Outcome {
    let mut state = HashMap::new();
    {
        let db = app.db().map_err(fail)?;
        let mut stmt = db.prepare("SELECT source_table, day, state FROM v2_move_over_days")?;
        let mut rows = stmt.query([])?;
        while let Some(r) = rows.next()? {
            state.insert(
                format!("{}|{}", r.get::<_, String>(0)?, r.get::<_, String>(1)?),
                r.get::<_, String>(2)?,
            );
        }
    }
    let mut held = HashMap::new();
    let (mut first, mut last): (Option<DateTime<Utc>>, Option<DateTime<Utc>>) = (None, None);
    for table in TABLES {
        let Some((low, high)) =
            bounds(app, table).map_err(|e| anyhow::anyhow!("move-over bounds of {table}: {e}"))?
        else {
            continue;
        };
        held.insert(table, (low, high));
        first = Some(first.map_or(low, |f| f.min(low)));
        last = Some(last.map_or(high, |l| l.max(high)));
    }
    let (Some(mut first), Some(last)) = (first, last) else {
        log("the old tables are empty, nothing to move");
        return Ok(());
    };
    if let Some(limit) = oldest.map(midnight)
        && limit > first
    {
        first = limit;
    }
    log(&format!(
        "starting pass from {} back to {} with {workers} workers",
        last.format("%Y-%m-%d"),
        first.format("%Y-%m-%d")
    ));
    let mover = Mover {
        app,
        page,
        started: Instant::now(),
    };
    let days = Mutex::new(last);
    let stop = AtomicBool::new(false);
    let failure = Mutex::new(None);
    let move_day = |current: DateTime<Utc>| -> Outcome {
        for table in TABLES {
            let label = current.format("%Y-%m-%d").to_string();
            let key = format!("{table}|{label}");
            let Some((low, high)) = held.get(table) else {
                continue;
            };
            if current < *low || current > *high || state.get(&key).is_some_and(|s| s == "done") {
                continue;
            }
            anyhow::ensure!(!stop.load(Ordering::Relaxed), "move-over cancelled");
            let resumed = state.get(&key).is_some_and(|s| s == "started");
            save(app, table, &label, "started", 0)
                .map_err(|e| anyhow::anyhow!("move-over progress of {table} {label}: {e}"))?;
            let began = Instant::now();
            log(&format!("{label} {table}: starting (resumed={resumed})"));
            let rows = mover
                .day(table, current, resumed, &stop)
                .map_err(|e| anyhow::anyhow!("move-over of {table} {label}: {e}"))?;
            save(app, table, &label, "done", rows)
                .map_err(|e| anyhow::anyhow!("move-over progress of {table} {label}: {e}"))?;
            log(&format!(
                "{label} {table}: {rows} rows in {:?}",
                began.elapsed()
            ));
        }
        Ok(())
    };
    std::thread::scope(|scope| {
        for _ in 0..workers.max(1) {
            scope.spawn(|| {
                loop {
                    if stop.load(Ordering::Relaxed) {
                        return;
                    }
                    let current = {
                        let mut next = days.guard();
                        if *next < first {
                            return;
                        }
                        let current = *next;
                        *next = current - day();
                        current
                    };
                    if let Err(e) = move_day(current) {
                        stop.store(true, Ordering::Relaxed);
                        failure.guard().get_or_insert(e);
                        return;
                    }
                }
            });
        }
    });
    if let Some(e) = failure.into_inner().ok().flatten() {
        return Err(e);
    }
    log(&format!(
        "done, every day from {} back to {} is in the V2 tables ({:?})",
        last.format("%Y-%m-%d"),
        first.format("%Y-%m-%d"),
        mover.started.elapsed()
    ));
    Ok(())
}

pub fn parse_bool(s: &str) -> Option<bool> {
    match s.trim() {
        "1" | "t" | "T" | "TRUE" | "true" | "True" => Some(true),
        "0" | "f" | "F" | "FALSE" | "false" | "False" => Some(false),
        _ => None,
    }
}
fn workers(value: &str) -> usize {
    value
        .trim()
        .parse::<i64>()
        .ok()
        .filter(|n| *n >= 1)
        .map_or(1, |n| n.min(16) as usize)
}
// The embedded stores prune history past the retention window at once, so the move stops there.
fn retention_days() -> i64 {
    if cfg!(feature = "pgch") {
        return 0;
    }
    let key = if cfg!(feature = "duckdb")
        && env::var("DUCKDB_RETENTION_DAYS").is_ok_and(|v| !v.trim().is_empty())
    {
        "DUCKDB_RETENTION_DAYS"
    } else {
        "SQLITE_RETENTION_DAYS"
    };
    env::var(key)
        .ok()
        .and_then(|v| v.trim().parse::<i64>().ok())
        .filter(|v| *v >= 0)
        .unwrap_or(30)
}
fn oldest_for_run(
    oldest: Option<DateTime<Utc>>,
    retention: i64,
    now: DateTime<Utc>,
) -> Option<DateTime<Utc>> {
    if retention <= 0 {
        return oldest;
    }
    let Some(kept) = now.checked_sub_days(chrono::Days::new(retention as u64)) else {
        return oldest;
    };
    Some(oldest.map_or(kept, |o| o.max(kept)))
}

/// Opt in on one instance (`V2_MOVE_OVER`): copying history competes with live ingest for telemetry I/O.
/// Also starts the ClickHouse rollup repair (`METRIC_ROLLUP_REPAIR`), the other opt-in history rewrite.
pub fn start(app: &Arc<App>) {
    if env::var("METRIC_ROLLUP_REPAIR")
        .ok()
        .and_then(|v| parse_bool(&v))
        .unwrap_or(false)
    {
        #[cfg(feature = "pgch")]
        remote::repair::start(app);
        #[cfg(not(feature = "pgch"))]
        monitoring::log(
            "metric rollup repair: METRIC_ROLLUP_REPAIR only applies to ClickHouse telemetry, nothing to do",
        );
    }
    if !env::var("V2_MOVE_OVER")
        .ok()
        .and_then(|v| parse_bool(&v))
        .unwrap_or(false)
    {
        return;
    }
    let count = workers(&env::var("V2_MOVE_OVER_WORKERS").unwrap_or_default());
    let oldest = match env::var("V2_MOVE_OVER_OLDEST").unwrap_or_default().trim() {
        "" => None,
        value => match chrono::NaiveDate::parse_from_str(value, "%Y-%m-%d") {
            Ok(d) => Some(d.and_hms_opt(0, 0, 0).unwrap().and_utc()),
            Err(_) => {
                eprintln!(
                    "[tracewaybackend] move-over: V2_MOVE_OVER_OLDEST {value:?} is not a YYYY-MM-DD date, not starting"
                );
                return;
            }
        },
    };
    let weak = Arc::downgrade(app);
    std::thread::spawn(move || {
        loop {
            let Some(app) = weak.upgrade() else { return };
            let current = oldest_for_run(oldest, retention_days(), Utc::now());
            if let Some(Err(e)) = crate::unwind::tick(|| run(&app, current, count, PAGE)) {
                log(&format!("stopped, retrying in 1h0m0s: {e:#}"));
                monitoring::capture(format!("V2 move-over stopped: {e:#}"));
            }
            drop(app);
            std::thread::sleep(INTERVAL);
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn identity_mapping() {
        assert_eq!(
            span_hex("00000000-0000-0000-1234-56789abcdef0"),
            "123456789abcdef0"
        );
        assert_eq!(span_hex("00000000000000000000000000000000"), "");
        assert_eq!(
            span_hex("6F9619FF-8B86-D011-B42D-00C04FC964FF"),
            "6f9619ff8b86d011b42d00c04fc964ff"
        );
        let project = Uuid::parse_str("11111111-2222-3333-4444-555555555555").unwrap();
        let at = parse_time("2024-05-01T10:00:00.000000123Z").unwrap();
        let id = legacy_id(Uuid::nil(), project, at, 5, "GET /");
        assert_eq!(id, Uuid::new_v5(&project, b"1714557600000000123|5|GET /"));
        let mut fields = Fields::new();
        fields.insert(
            "traceway.otel.trace_id".into(),
            "ABCDEF0123456789ABCDEF0123456789".into(),
        );
        assert_eq!(
            trace_from_legacy(&fields, "", id),
            "abcdef0123456789abcdef0123456789"
        );
        assert_eq!(trace_from_legacy(&Fields::new(), "bad", id), hex_id(id));
        assert!(without_identity(fields).is_empty());
    }

    #[test]
    fn times_and_options() {
        for s in [
            "2024-05-01T10:00:00.5Z",
            "2024-05-01 10:00:00.5",
            "2024-05-01 10:00:00.500000000 +0000 UTC",
        ] {
            assert_eq!(
                parse_time(s).unwrap(),
                parse_time("2024-05-01T10:00:00.500Z").unwrap(),
                "{s}"
            );
        }
        assert_eq!(workers("0"), 1);
        assert_eq!(workers("40"), 16);
        assert_eq!(workers("x"), 1);
        assert_eq!(parse_bool("TRUE"), Some(true));
        assert_eq!(parse_bool("yes"), None);
        let now = parse_time("2024-05-31T12:00:00Z").unwrap();
        let oldest = parse_time("2024-01-01T00:00:00Z");
        assert_eq!(oldest_for_run(oldest, 0, now), oldest);
        assert_eq!(
            oldest_for_run(oldest, 30, now),
            parse_time("2024-05-01T12:00:00Z")
        );
        assert_eq!(oldest_for_run(oldest, i64::MAX, now), oldest);
    }

    #[test]
    fn nearest_owner() {
        let (p, id) = (Uuid::new_v4(), Uuid::new_v4());
        let at = |s| parse_time(s).unwrap();
        let mut owners = Owners::default();
        for (trace, t) in [("a", "2024-05-01T10:00:00Z"), ("b", "2024-05-01T12:00:00Z")] {
            owners.0.entry((p, id)).or_default().push(Owner {
                trace: trace.into(),
                span: String::new(),
                server: String::new(),
                at: at(t),
            });
        }
        assert_eq!(
            owners
                .nearest(p, id, at("2024-05-01T11:30:00Z"))
                .unwrap()
                .trace,
            "b"
        );
        assert!(
            owners
                .nearest(p, Uuid::new_v4(), at("2024-05-01T11:30:00Z"))
                .is_none()
        );
    }
}
