use super::*;
use opentelemetry_proto::tonic::{
    common::v1::{AnyValue, InstrumentationScope, KeyValue, any_value::Value as Field},
    resource::v1::Resource,
    trace::v1::{ResourceSpans, ScopeSpans, Span, Status},
};
use prost::Message;
use serde_json::value::{RawValue, to_raw_value};
use std::collections::{BTreeMap, BTreeSet, HashSet};

type Fields = BTreeMap<String, String>;
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Report {
    proguard_uuid: String,
    collection_frames: Option<Vec<Frame>>,
    server_name: String,
    app_version: String,
}
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Frame {
    traces: Option<Vec<Option<Run>>>,
    metrics: Option<Vec<Option<Metric>>>,
    stack_traces: Option<Vec<Exception>>,
    sessions: Option<Vec<Session>>,
    session_recordings: Option<Vec<Option<Segment>>>,
}
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Run {
    id: String,
    endpoint: String,
    is_task: bool,
    #[serde(deserialize_with = "time")]
    recorded_at: Option<DateTime<Utc>>,
    duration: i64,
    status_code: i64,
    body_size: i64,
    #[serde(rename = "clientIP")]
    client_ip: String,
    #[serde(deserialize_with = "texts")]
    attributes: Option<Fields>,
    spans: Option<Vec<Option<Child>>>,
}
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Child {
    id: String,
    parent_span_id: String,
    name: String,
    duration: i64,
    #[serde(deserialize_with = "time")]
    start_time: Option<DateTime<Utc>>,
    #[serde(deserialize_with = "texts")]
    attributes: Option<Fields>,
}
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Metric {
    name: String,
    value: f64,
    #[serde(deserialize_with = "texts")]
    tags: Option<Fields>,
    #[serde(deserialize_with = "time")]
    recorded_at: Option<DateTime<Utc>>,
}
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Exception {
    trace_id: Option<String>,
    session_id: Option<String>,
    stack_trace: String,
    #[serde(deserialize_with = "texts")]
    debug_ids: Option<Fields>,
    is_task: bool,
    is_message: bool,
    #[serde(deserialize_with = "time")]
    recorded_at: Option<DateTime<Utc>>,
    #[serde(deserialize_with = "texts")]
    attributes: Option<Fields>,
    session_recording_id: Option<String>,
}
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Session {
    id: String,
    #[serde(deserialize_with = "time")]
    started_at: Option<DateTime<Utc>>,
    #[serde(deserialize_with = "time")]
    ended_at: Option<DateTime<Utc>>,
    #[serde(deserialize_with = "texts")]
    attributes: Option<Fields>,
}
#[derive(Default, Deserialize, serde::Serialize)]
#[serde(default, rename_all = "camelCase")]
struct Segment {
    exception_id: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    session_id: String,
    #[serde(skip_serializing_if = "is_zero_index")]
    segment_index: i32,
    #[serde(deserialize_with = "recording_items")]
    events: Option<Box<RawValue>>,
    #[serde(
        deserialize_with = "recording_items",
        skip_serializing_if = "Option::is_none"
    )]
    logs: Option<Box<RawValue>>,
    #[serde(
        deserialize_with = "recording_items",
        skip_serializing_if = "Option::is_none"
    )]
    actions: Option<Box<RawValue>>,
    #[serde(
        skip_serializing_if = "Option::is_none",
        serialize_with = "recording_time"
    )]
    started_at: Option<DateTime<chrono::FixedOffset>>,
    #[serde(
        skip_serializing_if = "Option::is_none",
        serialize_with = "recording_time"
    )]
    ended_at: Option<DateTime<chrono::FixedOffset>>,
}

// ClientSessionRecording uses json.RawMessage. A missing field is omitted,
// whereas an explicit null survives. Re-encoding the opaque rrweb objects
// through floats would change both their contents and their metered size.
fn recording_items<'de, D: serde::Deserializer<'de>>(
    de: D,
) -> std::result::Result<Option<Box<RawValue>>, D::Error> {
    let raw = Box::<RawValue>::deserialize(de)?;
    if raw.get() == "null" {
        return Ok(Some(raw));
    }
    let Ok(mut items) = serde_json::from_str::<Vec<&RawValue>>(raw.get()) else {
        return Ok(None);
    };
    if !items.is_empty() && items.iter().all(|v| v.get().starts_with('{')) {
        return Ok(Some(raw));
    }
    items.retain(|v| v.get().starts_with('{'));
    to_raw_value(&items)
        .map(Some)
        .map_err(serde::de::Error::custom)
}

fn recording_time<S: serde::Serializer>(
    value: &Option<DateTime<chrono::FixedOffset>>,
    serializer: S,
) -> std::result::Result<S::Ok, S::Error> {
    let Some(t) = value else {
        return serializer.serialize_none();
    };
    let mut stamp = t.format("%Y-%m-%dT%H:%M:%S%.9f").to_string();
    stamp.truncate(stamp.trim_end_matches('0').trim_end_matches('.').len());
    if t.offset().local_minus_utc() == 0 {
        stamp.push('Z');
    } else {
        stamp.push_str(&t.offset().to_string());
    }
    serializer.serialize_str(&stamp)
}

fn is_zero_index(index: &i32) -> bool {
    *index == 0
}

#[test]
fn recording_bytes_match_go_omitempty() {
    let mut segment = Segment {
        exception_id: "ex".into(),
        events: Some(to_raw_value(&json!([{"value": "<"}])).unwrap()),
        ..Default::default()
    };
    assert_eq!(
        go_json::encode(&segment).unwrap(),
        br#"{"exceptionId":"ex","events":[{"value":"\u003c"}]}"#
    );
    segment.session_id = "s".into();
    segment.segment_index = 1;
    segment.actions = Some(to_raw_value(&json!([])).unwrap());
    assert_eq!(
        go_json::encode(&segment).unwrap(),
        br#"{"exceptionId":"ex","sessionId":"s","segmentIndex":1,"events":[{"value":"\u003c"}],"actions":[]}"#
    );
}

#[test]
fn recording_preserves_raw_fields_and_go_timestamp_precision() {
    let input = br#"{"segments":[{"endedAt":"2026-12-19T10:00:00.120Z","startedAt":"2026-12-19T10:00:00+01:00","actions":null,"events":[42, { "id": 1.0, "x": "a \"b\" & <" }, null],"logs":[false]}]}"#;
    let records: Recordings = payload(input, "RecordingsRequest").unwrap();
    assert_eq!(
        go_json::encode(&records.segments[0]).unwrap(),
        br#"{"exceptionId":"","events":[{"id":1.0,"x":"a \"b\" \u0026 \u003c"}],"logs":[],"actions":null,"startedAt":"2026-12-19T10:00:00+01:00","endedAt":"2026-12-19T10:00:00.12Z"}"#
    );
}
#[derive(Default, Deserialize)]
#[serde(default)]
struct Recordings {
    #[serde(rename = "debugIds", deserialize_with = "texts")]
    debug_ids: Option<Fields>,
    segments: Vec<Option<Segment>>,
}

/// Go's zero time, which a missing one decodes to.
fn year_one() -> DateTime<Utc> {
    DateTime::from_timestamp_secs(-62_135_596_800).unwrap_or_default()
}
fn recorded(t: Option<DateTime<Utc>>) -> String {
    let t = t.unwrap_or_else(year_one);
    // The Go server's ClickHouse client writes the zero time as 1970.
    if cfg!(feature = "pgch") && t == year_one() {
        return stamp(DateTime::UNIX_EPOCH);
    }
    stamp(t)
}
fn time<'de, D: serde::Deserializer<'de>>(
    de: D,
) -> std::result::Result<Option<DateTime<Utc>>, D::Error> {
    let text = Option::<String>::deserialize(de)?;
    text.map(|s| gobind::time(&s).map_err(serde::de::Error::custom))
        .transpose()
}
/// A `map[string]string`, where a null is the empty string.
fn texts<'de, D: serde::Deserializer<'de>>(de: D) -> std::result::Result<Option<Fields>, D::Error> {
    let fields = Option::<BTreeMap<String, Option<String>>>::deserialize(de)?;
    Ok(fields.map(|f| {
        f.into_iter()
            .map(|(k, v)| (k, v.unwrap_or_default()))
            .collect()
    }))
}
fn id(s: &str) -> Option<Uuid> {
    Uuid::parse_str(s).ok().filter(|v| !v.is_nil())
}

fn export_id(id: Uuid) -> Vec<u8> {
    let digest = Sha256::new()
        .chain_update(b"traceway.native.span-id.v1:")
        .chain_update(id.as_bytes())
        .finalize();
    let mut result = digest[..8].to_vec();
    if result == [0; 8] {
        result[7] = 1
    }
    result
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

struct Batch<'a, 't> {
    events: &'a monitor::Events<'a>,
    ip: String,
    js: bool,
    mobile: Option<&'a str>,
    android_build: Option<&'a str>,
    rows: &'a telemetry::Inserts<'t>,
    project: &'a str,
    server: &'a str,
    version: &'a str,
}
struct Node<'a> {
    trace: Uuid,
    id: Uuid,
    parent: Option<Uuid>,
    kind: i32,
    status: i32,
    name: &'a str,
    at: Option<DateTime<Utc>>,
    duration: i64,
    fields: Fields,
}
impl Batch<'_, '_> {
    fn span(&self, mut node: Node<'_>) -> Result<()> {
        let start = node
            .at
            .and_then(|t| t.timestamp_nanos_opt())
            .unwrap_or_default() as u64;
        let end = start.wrapping_add_signed(node.duration);
        let trace = node.trace.simple().to_string();
        let span = node.id.simple().to_string();
        let parent = node
            .parent
            .map(|id| id.simple().to_string())
            .unwrap_or_default();
        let mut attributes: Vec<_> = node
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
        attributes.push(attr("traceway.native.span_id", &span));
        if node.parent.is_some() {
            attributes.push(attr("traceway.native.parent_span_id", &parent))
        }
        let resource = Resource {
            attributes: if self.server.is_empty() {
                vec![]
            } else {
                vec![attr("service.name", self.server)]
            },
            ..Default::default()
        };
        let raw = Span {
            trace_id: node.trace.as_bytes().to_vec(),
            span_id: export_id(node.id),
            parent_span_id: node.parent.map(export_id).unwrap_or_default(),
            name: node.name.to_owned(),
            kind: node.kind,
            start_time_unix_nano: start,
            end_time_unix_nano: end,
            attributes,
            status: (node.status != 0).then_some(Status {
                code: node.status,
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
        node.fields.remove("traceway.debug_ids");
        if let Some(session) = node.fields.get_mut("session.id")
            && let Ok(id) = Uuid::parse_str(session)
        {
            *session = id.to_string()
        }
        let at = if start == 0 || start > 4_294_967_295_000_000_000 {
            now()
        } else {
            ingest::otel_time(start)
        };
        self.rows.span(self.project,&trace,"span_id,parent_span_id,name,span_kind,status_code,service_name,start_time_unix_nano,end_time_unix_nano,duration,recorded_at,span_attributes,resource,scope,otlp",telemetry::params![span,parent,node.name,node.kind,node.status,self.server,start.to_string(),end.to_string(),node.duration,at,json!(node.fields),metadata,r#"{"attributes":{}}"#,payload])?;
        Ok(())
    }
    fn run(&self, run: Run, trace: Uuid) -> Result<()> {
        let hex = trace.simple().to_string();
        let fields = run.attributes.unwrap_or_default();
        let at = recorded(run.recorded_at);
        if run.is_task {
            self.rows.add("tasks_v2","id,project_id,trace_id,span_id,task_name,duration,recorded_at,client_ip,attributes,app_version,server_name",telemetry::params![trace.to_string(),self.project,hex,hex,run.endpoint,run.duration,at,run.client_ip,json!(fields),self.version,self.server])?;
        } else {
            let endpoint = if run.status_code as i16 == 404 {
                "UNMATCHED"
            } else {
                &run.endpoint
            };
            let stream = fields
                .get("traceway.is_stream")
                .is_some_and(|s| s == "true");
            self.rows.add("endpoints_v2","id,project_id,trace_id,span_id,endpoint,duration,recorded_at,status_code,body_size,client_ip,attributes,app_version,server_name,is_stream",telemetry::params![trace.to_string(),self.project,hex,hex,endpoint,run.duration,at,run.status_code as i16,run.body_size as i32,run.client_ip,json!(fields),self.version,self.server,stream])?;
        }
        self.span(Node {
            trace,
            id: trace,
            parent: None,
            kind: if run.is_task { 1 } else { 2 },
            status: if run.status_code >= 500 { 2 } else { 0 },
            name: &run.endpoint,
            at: run.recorded_at,
            duration: run.duration,
            fields,
        })?;
        for s in run.spans.into_iter().flatten().flatten() {
            self.span(Node {
                trace,
                id: id(&s.id).unwrap_or_else(Uuid::new_v4),
                parent: Some(id(&s.parent_span_id).unwrap_or(trace)),
                kind: 0,
                status: 0,
                name: &s.name,
                at: s.start_time,
                duration: s.duration,
                fields: s.attributes.unwrap_or_default(),
            })?;
        }
        Ok(())
    }
    fn sessions(&self, rows: Vec<Session>, client: bool) -> Result<()> {
        let sessions = rows.into_iter().map(|s| {
            let mut attrs = s.attributes.unwrap_or_default();
            attrs.insert("client.ip".into(), self.ip.clone());
            if client {
                attrs.insert("traceway.sdk.generation".into(), "1".into());
            }
            sessions::Session {
                id: Uuid::parse_str(&s.id)
                    .unwrap_or_else(|_| Uuid::new_v4())
                    .to_string(),
                start: s.started_at.unwrap_or_else(year_one),
                end: s.ended_at,
                duration: s.ended_at.zip(s.started_at).map_or(0, |(end, start)| {
                    (end - start).num_nanoseconds().unwrap_or_default().max(0)
                }),
                attrs,
                version: self.version.into(),
                server: self.server.into(),
            }
        });
        sessions::save(self.rows.db, self.project, sessions.collect(), &self.ip)
    }
    fn exception(&self, mut e: Exception) -> Result<Uuid> {
        let trace = e
            .trace_id
            .as_deref()
            .and_then(id)
            .map(|id| id.simple().to_string())
            .unwrap_or_default();
        let session = e
            .session_id
            .and_then(|s| Uuid::parse_str(&s).ok())
            .map(|v| v.to_string());
        if let Some(lang) = self.mobile {
            e.stack_trace = symbols::dwarf::resolve(self.project, &e.stack_trace, lang)
        } else if let Some(build) = self.android_build {
            e.stack_trace = symbols::android(self.project, build, &e.stack_trace);
        } else if self.js {
            e.stack_trace =
                symbols::resolve(self.project, &e.stack_trace, e.debug_ids.as_ref(), false);
        }
        let hash = fingerprint::hash(&e.stack_trace, e.is_message);
        let key = Uuid::new_v4();
        self.rows.add(
            "exceptions_v2",
            issues::EXCEPTION,
            telemetry::params![
                key.to_string(),
                self.project,
                trace,
                trace,
                if e.is_task { "task" } else { "endpoint" },
                hash,
                e.stack_trace,
                recorded(e.recorded_at),
                json!(e.attributes.unwrap_or_default()),
                self.version,
                self.server,
                e.is_message,
                session
            ],
        )?;
        self.events
            .add(hash, &e.stack_trace, self.version, e.is_message);
        Ok(key)
    }
    fn recording(
        &self,
        ids: Option<&Fields>,
        mut item: Segment,
        exception: Uuid,
    ) -> Result<Option<recordings::Job>> {
        let session = Uuid::parse_str(&item.session_id)
            .ok()
            .map(|s| s.to_string());
        let key = if let Some(s) = &session {
            format!(
                "recordings/{}/sessions/{s}/{}.json",
                self.project, item.segment_index
            )
        } else if !exception.is_nil() {
            format!("recordings/{}/{exception}.json", self.project)
        } else {
            return Ok(None);
        };
        if [&item.events, &item.logs, &item.actions]
            .into_iter()
            .flatten()
            .all(|v| matches!(v.get(), "[]" | "null"))
        {
            return Ok(None);
        }
        if self.js
            && let Some(raw) = &item.logs
            && let Ok(mut entries) =
                serde_json::from_str::<Vec<BTreeMap<String, Box<RawValue>>>>(raw.get())
        {
            let mut changed = false;
            for entry in &mut entries {
                let string = |key: &str| serde_json::from_str::<String>(entry.get(key)?.get()).ok();
                if string("level").is_some_and(|s| s.eq_ignore_ascii_case("error"))
                    && let Some(text) = string("message")
                {
                    let resolved = symbols::recording(self.project, &text, ids);
                    if resolved != text {
                        entry.insert(
                            "message".to_owned(),
                            to_raw_value(&resolved).map_err(internal)?,
                        );
                        changed = true;
                    }
                }
            }
            if changed {
                item.logs = Some(to_raw_value(&entries).map_err(internal)?);
            }
        }
        Ok(Some(recordings::Job {
            project: self.project.to_string(),
            exception,
            key,
            // Native ingest subtracts this exact size from the data meter.
            body: go_json::encode(&item).map_err(internal)?,
            recorded: now(),
            session,
            index: item.segment_index,
            end: item.ended_at.map(|t| stamp(t.to_utc())),
        }))
    }
}

pub fn probe(endpoint: &str, custom: &[String]) -> bool {
    let Some(("GET" | "HEAD", path)) = endpoint.split_once(' ') else {
        return false;
    };
    let path = path.trim().trim_end_matches('/').to_lowercase();
    matches!(
        path.as_str(),
        "/health"
            | "/healthz"
            | "/healthcheck"
            | "/health-check"
            | "/health_check"
            | "/ping"
            | "/livez"
            | "/readyz"
            | "/live"
            | "/ready"
            | "/alive"
            | "/up"
            | "/heartbeat"
            | "/status"
            | "/ht"
    ) || path.ends_with("/health")
        || path.starts_with("/actuator/health/")
        || custom.iter().any(|pattern| {
            let p = pattern.trim().to_lowercase();
            match (p.strip_prefix('*'), p.strip_suffix('*')) {
                _ if p.is_empty() || p == "*" => false,
                (Some(x), Some(_)) => path.contains(&x[..x.len() - 1]),
                (Some(x), None) => path.ends_with(x),
                (None, Some(x)) => path.starts_with(x),
                _ => path == p.trim_end_matches('/'),
            }
        })
}
fn payload<T: serde::de::DeserializeOwned + Default>(data: &[u8], go_type: &str) -> Result<T> {
    // serde reads a struct from an array as well; Go refuses one.
    if data.trim_ascii_start().starts_with(b"[") {
        return Err(refusal(data, go_type));
    }
    crate::go_json::reader(data)
        .and_then(|mut decoder| Option::<T>::deserialize(crate::fold::Fold(&mut decoder)))
        .map(Option::unwrap_or_default)
        .or_else(|_| match refusal(data, go_type) {
            // Go reads it, as with keys that fold to one field: the last of them wins.
            Error(400, ref m, _) if m == "Invalid request body" => decode::<Option<T>>(data)
                .map(Option::unwrap_or_default)
                .map_err(|_| invalid()),
            e => Err(e),
        })
}
use gobind::Go::{self, Dict, Duration, Flag, Float, Int, Int32, Raw, Text, Time};
const EXCEPTION: gobind::Fields = &[
    ("traceId", Text),
    ("isTask", Flag),
    ("stackTrace", Text),
    ("recordedAt", Time),
    ("attributes", Dict),
    ("isMessage", Flag),
    ("sessionRecordingId", Text),
    ("sessionId", Text),
    ("debugIds", Dict),
];
const METRIC: gobind::Fields = &[
    ("name", Text),
    ("value", Float),
    ("recordedAt", Time),
    ("tags", Dict),
];
const SPAN: gobind::Fields = &[
    ("parentSpanId", Text),
    ("attributes", Dict),
    ("id", Text),
    ("name", Text),
    ("startTime", Time),
    ("duration", Duration),
];
const TRACE: gobind::Fields = &[
    ("id", Text),
    ("endpoint", Text),
    ("duration", Duration),
    ("recordedAt", Time),
    ("statusCode", Int),
    ("bodySize", Int),
    ("clientIP", Text),
    ("attributes", Dict),
    ("spans", Go::Rows("*clientmodels.ClientSpan", SPAN)),
    ("isTask", Flag),
];
const SEGMENT: gobind::Fields = &[
    ("exceptionId", Text),
    ("sessionId", Text),
    ("segmentIndex", Int32),
    ("events", Raw),
    ("logs", Raw),
    ("actions", Raw),
    ("startedAt", Time),
    ("endedAt", Time),
];
const SESSION: gobind::Fields = &[
    ("id", Text),
    ("startedAt", Time),
    ("endedAt", Time),
    ("clientIP", Text),
    ("attributes", Dict),
];
const FRAME: gobind::Fields = &[
    (
        "stackTraces",
        Go::Rows("*clientmodels.ClientExceptionStackTrace", EXCEPTION),
    ),
    (
        "metrics",
        Go::Rows("*clientmodels.ClientMetricRecord", METRIC),
    ),
    ("traces", Go::Rows("*clientmodels.ClientTrace", TRACE)),
    (
        "sessionRecordings",
        Go::Rows("*clientmodels.ClientSessionRecording", SEGMENT),
    ),
    ("sessions", Go::Rows("*clientmodels.ClientSession", SESSION)),
];
/// Go's ReportRequest and RecordingsRequest, for the decoder's typed errors.
const REPORT: gobind::Fields = &[
    (
        "collectionFrames",
        Go::Rows("*clientmodels.CollectionFrame", FRAME),
    ),
    ("appVersion", Text),
    ("serverName", Text),
    ("proguardUuid", Text),
];
const RECORDINGS: gobind::Fields = &[
    ("debugIds", Dict),
    (
        "segments",
        Go::Rows("*clientmodels.ClientSessionRecording", SEGMENT),
    ),
];
/// Go's answer for a report that does not decode: the decoder's syntax error, a timestamp's
/// parse error, then `CollectionFrame.Validate`.
fn refusal(data: &[u8], go_type: &str) -> Error {
    if let Some(message) = gobind::syntax(data) {
        return err(400, &message);
    }
    let fields = if go_type == "RecordingsRequest" {
        RECORDINGS
    } else {
        REPORT
    };
    let top = format!("clientcontrollers.{go_type}");
    if let Err(e) = gobind::bind_as(data, go_type, go_type, &top, fields) {
        return e;
    }
    let Ok(v) = decode::<Value>(data) else {
        return invalid();
    };
    fn bad_time(v: &Value) -> Option<String> {
        match v {
            Value::Object(m) => m.iter().find_map(|(k, v)| match (k.as_str(), v) {
                ("recordedAt" | "startTime" | "startedAt" | "endedAt", Value::String(s)) => {
                    gobind::time(s).err()
                }
                _ => bad_time(v),
            }),
            Value::Array(items) => items.iter().find_map(bad_time),
            _ => None,
        }
    }
    if let Some(message) = bad_time(&v) {
        return err(400, &message);
    }
    let nulls = |frame: &Value, key: &str| {
        frame[key]
            .as_array()
            .is_some_and(|items| items.iter().any(Value::is_null))
    };
    for frame in v["collectionFrames"].as_array().into_iter().flatten() {
        if frame.is_null() {
            return err(400, "collection frame must not be null");
        }
        if nulls(frame, "stackTraces") {
            return err(400, "exception must not be null");
        }
        if nulls(frame, "sessions") {
            return err(400, "session must not be null");
        }
    }
    invalid()
}
/// `parse` is Go's report.parse_body span, open since the body was read; it ends once decoded.
pub fn ingest(
    app: &App,
    ip: IpAddr,
    (project, org): (&str, Option<i64>),
    data: &[u8],
    recordings: bool,
    symbols_enabled: bool,
    parse: Option<monitoring::SpanGuard>,
) -> Result<Response> {
    let mut ids = None;
    let input: Report = if recordings {
        let Recordings {
            segments,
            debug_ids,
        } = payload(data, "RecordingsRequest")?;
        ids = debug_ids;
        if !(1..=100).contains(&segments.len()) {
            return Err(err(
                400,
                "segments must hold between 1 and 100 recording segments",
            ));
        }
        Report {
            collection_frames: Some(vec![Frame {
                session_recordings: Some(segments),
                ..Default::default()
            }]),
            ..Default::default()
        }
    } else {
        monitoring::spanned(
            "report.decode_json",
            &[("report.body_bytes", &data.len().to_string())],
            || payload(data, "ReportRequest"),
        )?
    };
    drop(parse);
    let frames = input.collection_frames.unwrap_or_default();
    let failing: HashSet<_> = frames
        .iter()
        .flat_map(|f| f.stack_traces.iter().flatten())
        .filter_map(|e| e.trace_id.as_deref().and_then(id))
        .collect();
    let (drop_probes, custom, framework) = app.known.native.or_last(project, || {
        Ok(app.read()?.query_row(
            "SELECT drop_healthy_healthchecks,healthcheck_paths,framework FROM projects WHERE id=?",
            [project],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )?)
    })?;
    let custom: Vec<String> = serde_json::from_value(custom).unwrap_or_default();
    let client = sdk::is_client(&framework);
    let is_message = |e: &&Exception| e.is_message;
    let messages = frames.iter().flat_map(|f| f.stack_traces.iter().flatten());
    let messages = messages.filter(is_message).count();
    if !recordings {
        monitoring::logs_received(messages);
    }
    let mut quota = if client {
        client_logs::Messages::admit(app, project, ip, messages)
    } else {
        Default::default()
    };
    let upload = ext::Upload::new(org, project);
    let allowed = upload.allowed;
    let refused = if recordings {
        !allowed.replay
    } else {
        !(allowed.data && allowed.exceptions)
    };
    if refused {
        upload.limited();
        if recordings {
            return Ok(Json(json!({})).into_response());
        }
    }
    let events = monitor::Events::new(&upload);
    let mut db = app.store()?;
    let tx = db.transaction()?;
    let stored = telemetry::Inserts::new(&tx);
    let batch = Batch {
        events: &events,
        ip: ip.to_string(),
        mobile: (symbols_enabled && matches!(framework.as_str(), "flutter" | "ios"))
            .then_some(framework.as_str()),
        android_build: (framework == "android").then_some(&input.proguard_uuid),
        js: symbols_enabled
            && matches!(
                framework.as_str(),
                "react"
                    | "svelte"
                    | "vuejs"
                    | "jquery"
                    | "nextjs"
                    | "nestjs"
                    | "express"
                    | "remix"
                    | "react-native"
            ),
        rows: &stored,
        project,
        server: &input.server_name,
        version: &input.app_version,
    };
    let mut clips = HashMap::new();
    let mut names = BTreeSet::new();
    let mut replays = vec![];
    let mut replay_bytes = 0;
    // Go converts every frame, then writes; here rows are written as frames convert, so the
    // conversion span covers the writes and the batch's store time is the commit.
    let converting = (!recordings)
        .then(|| monitoring::start_span("report.convert_frames"))
        .flatten();
    let started = Instant::now();
    let begun = monitoring::now();
    let mut rows = 0;
    // Time spent writing spans, endpoints, tasks, sessions, exceptions and metric points.
    let mut writes = [(std::time::Duration::ZERO, false); 6];
    let mut timed = |kind: usize, t: Instant| {
        writes[kind].0 += t.elapsed();
        writes[kind].1 = true;
    };
    let mut points = telemetry::Inserter::new(
        &tx,
        "metric_points",
        "project_id,name,value,tags,recorded_at",
    );
    for frame in frames {
        for run in frame.traces.into_iter().flatten().flatten() {
            let trace = id(&run.id).unwrap_or_else(Uuid::new_v4);
            if drop_probes
                && !run.is_task
                && run.status_code < 400
                && !failing.contains(&trace)
                && probe(&run.endpoint, &custom)
            {
                monitoring::count(
                    "traceway.ingest.healthchecks_dropped",
                    1,
                    &[("signal", "native")],
                );
                continue;
            }
            if !allowed.data {
                continue;
            }
            if run.is_task {
                upload.task()
            } else {
                upload.endpoint()
            }
            rows += 2 + run.spans.as_ref().map_or(0, |s| s.iter().flatten().count());
            let (t, task) = (Instant::now(), run.is_task);
            let _failing = monitoring::error_context(if task {
                "error inserting tasksToInsert"
            } else {
                "error inserting endpointsToInsert"
            });
            batch.run(run, trace)?;
            timed(if task { 2 } else { 1 }, t);
        }
        let sessions = frame.sessions.unwrap_or_default();
        if !sessions.is_empty() {
            let t = Instant::now();
            let _failing = monitoring::error_context("error upserting sessions");
            batch.sessions(sessions, client)?;
            timed(3, t);
        }
        let resolving = (!recordings).then(|| monitoring::span("report.resolve_stack_traces"));
        for e in frame.stack_traces.into_iter().flatten() {
            if client
                && e.is_message
                && !quota.keep(ip, e.session_id.as_deref(), e.attributes.as_ref())
            {
                continue;
            }
            if !allowed.exceptions {
                continue;
            }
            rows += 1;
            let clip = e.session_recording_id.clone();
            let t = Instant::now();
            let _failing = monitoring::error_context("error inserting exceptionStackTraceToInsert");
            let key = batch.exception(e)?;
            timed(4, t);
            if let Some(clip) = clip {
                clips.insert(clip, key);
            }
        }
        drop(resolving);
        for m in frame
            .metrics
            .into_iter()
            .flatten()
            .flatten()
            .filter(|_| allowed.data)
        {
            let mut tags = m.tags.unwrap_or_default();
            if !batch.server.is_empty() {
                tags.insert("server_name".into(), batch.server.to_owned());
            }
            let t = Instant::now();
            let _failing = monitoring::error_context("error inserting metricPointsToInsert");
            points.add(telemetry::params![
                project,
                m.name,
                m.value,
                json!(tags),
                recorded(m.recorded_at)
            ])?;
            timed(5, t);
            names.insert(m.name);
            rows += 1;
        }
        for segment in frame.session_recordings.into_iter().flatten().flatten() {
            let key = if recordings {
                id(&segment.exception_id)
            } else {
                clips.get(&segment.exception_id).copied()
            };
            let Some(job) = batch.recording(ids.as_ref(), segment, key.unwrap_or_default())? else {
                continue;
            };
            replay_bytes += job.body.len();
            // Without exceptions on the plan nothing leads to the clip of one outside a session.
            if allowed.replay && (allowed.exceptions || !recordings || job.session.is_some()) {
                upload.recording(job.body.len());
                replays.push(job);
            }
        }
    }
    {
        let _failing = monitoring::error_context("error inserting metricPointsToInsert");
        points.finish()?;
    }
    let outcome = quota.outcome;
    outcome.record(&stored, project, &events)?;
    stored.finish()?;
    // Go writes each kind after converting every frame: the conversion span ends where the
    // write time starts, and each kind's writes follow in Go's order.
    let written: std::time::Duration = writes.iter().map(|w| w.0).sum();
    let mut at = begun + started.elapsed().saturating_sub(written).as_nanos() as u64;
    if let Some(span) = converting {
        span.end_at(at);
        for (i, name) in [
            "report.insert.spans",
            "report.insert.endpoints",
            "report.insert.tasks",
            "report.upsert.sessions",
            "report.insert.exceptions",
            "report.insert.metric_points",
        ]
        .into_iter()
        .enumerate()
        {
            if writes[i].1 || i == 0 || i == 4 {
                let end = at + writes[i].0.as_nanos() as u64;
                monitoring::record_span(name, at, end);
                at = end;
            }
        }
    }
    let converted = started.elapsed();
    #[cfg(feature = "pgch")]
    tx.commit_in_order(&[
        "spans_v2",
        "endpoints_v2",
        "tasks_v2",
        "sessions",
        "exceptions_v2",
        "metric_points",
    ])?;
    #[cfg(not(feature = "pgch"))]
    tx.commit()?;
    if !recordings {
        if client {
            monitoring::logs_dropped(outcome.dropped, outcome.saturated);
        }
        if allowed.exceptions {
            monitoring::logs_accepted(messages - outcome.dropped);
        }
        monitoring::ingest_batch(
            "native",
            "report",
            converted,
            started.elapsed() - converted,
            rows,
            data.len(),
        );
    }
    drop(db);
    for replay in replays {
        app.recordings.enqueue(replay);
    }
    register(app, project, names);
    events.publish(app, project);
    upload.stored(if recordings {
        0
    } else {
        data.len().saturating_sub(replay_bytes)
    });
    let mut answer = Json(json!({})).into_response();
    if outcome.dropped > 0 {
        let headers = answer.headers_mut();
        headers.insert("X-Traceway-Dropped-Logs", outcome.dropped.into());
    }
    Ok(answer)
}

/// AutoRegisterMetrics: a metric seen for the first time gets a registry entry with its default
/// type and unit. Like Go's background registration, a failure only goes unreported.
fn register(app: &App, project: &str, seen: BTreeSet<String>) {
    let defaults = |name: &str| match name {
        "go.num_gc" => ("counter", "count"),
        "go.gc_pause" => ("counter", "ns"),
        "cpu.used_pcnt" => ("gauge", "%"),
        "mem.used" | "mem.total" => ("gauge", "MB"),
        "go.go_routines" | "go.heap_objects" => ("gauge", "count"),
        _ => ("gauge", ""),
    };
    let mut names = ingest::Names::default();
    for name in seen {
        let (kind, unit) = defaults(&name);
        names.see(&name, kind, unit);
    }
    names.register(app, project);
}
