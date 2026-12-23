use super::*;
use opentelemetry_proto::tonic::{
    collector::{
        logs::v1::ExportLogsServiceRequest, metrics::v1::ExportMetricsServiceRequest,
        trace::v1::ExportTraceServiceRequest,
    },
    common::v1::{AnyValue, KeyValue, any_value::Value as Field},
    metrics::v1::{metric::Data, number_data_point::Value as Number},
};
use std::collections::BTreeMap;

pub fn otlp_json<T: serde::de::DeserializeOwned>(data: &[u8], hex_ids: bool) -> Result<T> {
    let raw = data.trim_ascii();
    if raw == b"null" || (raw.is_empty() && !hex_ids) {
        let token = if raw.is_empty() { "" } else { "null" };
        return Err(err(
            400,
            &format!(
                "failed to unmarshal JSON: proto: syntax error (line 1:1): unexpected token {token}"
            ),
        ));
    }
    if let Some(message) = refused_shape(raw, hex_ids) {
        return Err(err(400, &message));
    }
    let snake = snake_keys(data);
    let loose = || {
        // protojson skips a number past the f64 range in a field it does not know.
        let finite = crate::gobind::finite(data);
        crate::go_json::from_slice(finite.as_deref().unwrap_or(data)).map(|mut doc: Value| {
            if snake {
                camel_keys(&mut doc)
            }
            enum_numbers(&mut doc);
            serde_json::from_value(doc)
        })
    };
    let read = if snake {
        loose().and_then(|read| read)
    } else {
        crate::go_json::from_slice(data).or_else(|e| {
            if e.is_eof() {
                return Err(e);
            }
            loose().unwrap_or(Err(e))
        })
    };
    read.map_err(|e| {
        if e.is_eof() {
            err(
                400,
                if hex_ids {
                    "failed to decode OTLP JSON: unexpected end of JSON input"
                } else {
                    "failed to unmarshal JSON: proto: unexpected EOF"
                },
            )
        } else {
            shape::<T>(data, hex_ids)
        }
    })
}
/// protojson takes a field by its JSON name or by its name in the .proto file, such as `resource_spans`.
fn snake_keys(data: &[u8]) -> bool {
    let word = |b: &u8| b.is_ascii_alphanumeric() || *b == b'_';
    let mut rest = data;
    while let Some(i) = rest.iter().position(|b| *b == b'_') {
        rest = &rest[i..];
        rest = &rest[rest.iter().take_while(|b| word(b)).count()..];
        if let Some(after) = rest.strip_prefix(b"\"")
            && after.trim_ascii_start().starts_with(b":")
        {
            return true;
        }
    }
    false
}
fn camel_keys(v: &mut Value) {
    match v {
        Value::Array(items) => items.iter_mut().for_each(camel_keys),
        Value::Object(map) => {
            for (key, mut value) in std::mem::take(map) {
                camel_keys(&mut value);
                let mut words = key.split('_');
                let mut name = words.next().unwrap_or_default().to_owned();
                for word in words {
                    let (first, tail) = word.split_at_checked(1).unwrap_or((word, ""));
                    name += &first.to_ascii_uppercase();
                    name += tail
                }
                map.insert(name, value);
            }
        }
        _ => {}
    }
}
/// What Go answers for a body that is JSON but no OTLP object: the traces and logs paths read it
/// into a map first, and protojson refuses invalid UTF-8 and unpaired surrogates in any string.
fn refused_shape(raw: &[u8], hex_ids: bool) -> Option<String> {
    if crate::gobind::syntax(raw).is_some() {
        return None;
    }
    let kind = match raw.first()? {
        b'{' => None,
        b'[' => Some("array"),
        b'"' => Some("string"),
        b't' | b'f' => Some("bool"),
        _ => Some("number"),
    };
    if let Some(kind) = kind {
        if hex_ids {
            return Some(format!(
                "failed to decode OTLP JSON: json: cannot unmarshal {kind} into Go value of type map[string]jsontext.Value"
            ));
        }
        let token = crate::gobind::first_token(raw);
        return Some(format!(
            "failed to unmarshal JSON: proto: syntax error (line 1:1): unexpected token {token}"
        ));
    }
    let (mut i, mut line, mut column) = (0, 1, 0);
    while i < raw.len() {
        if raw[i] == b'\n' {
            (line, column) = (line + 1, i + 1);
        }
        if raw[i] != b'"' {
            i += 1;
            continue;
        }
        let start = i;
        i += 1;
        let mut text = vec![];
        while i < raw.len() && raw[i] != b'"' {
            if raw[i] != b'\\' {
                text.push(raw[i]);
                i += 1;
                continue;
            }
            let hex = |at: usize| {
                raw.get(at..at + 6)
                    .filter(|e| e.starts_with(b"\\u"))
                    .and_then(|e| std::str::from_utf8(&e[2..]).ok())
                    .and_then(|h| u16::from_str_radix(h, 16).ok())
            };
            match hex(i) {
                Some(0xd800..=0xdbff) if matches!(hex(i + 6), Some(0xdc00..=0xdfff)) => i += 12,
                Some(0xd800..=0xdfff) => {
                    return Some("failed to unmarshal JSON: proto: unexpected EOF".into());
                }
                Some(_) => i += 6,
                None => i += 2,
            }
        }
        if std::str::from_utf8(&text).is_err() {
            return Some(format!(
                "failed to unmarshal JSON: proto: syntax error (line {line}:{}): invalid UTF-8 in string",
                start - column + 1
            ));
        }
        i += 1;
    }
    None
}
// Go names what its decoder stopped at. serde gives the place, the token is read back from the text.
pub fn shape<T: serde::de::DeserializeOwned>(data: &[u8], hex_ids: bool) -> Error {
    let Err(e) = crate::go_json::from_slice::<T>(data) else {
        return invalid();
    };
    let message = e.to_string();
    if !e.is_data() || !message.starts_with("invalid type: ") {
        return invalid();
    }
    if hex_ids {
        let kind = [
            ("integer", "number"),
            ("floating point", "number"),
            ("string", "string"),
            ("boolean", "bool"),
            ("map", "object"),
        ]
        .iter()
        .find(|(k, _)| message[14..].starts_with(k));
        return match kind {
            Some((_, kind)) if message.contains("expected a sequence") => err(
                400,
                &format!(
                    "failed to decode OTLP JSON: json: cannot unmarshal {kind} into Go value of type []jsontext.Value"
                ),
            ),
            _ => invalid(),
        };
    }
    let line = data
        .split(|b| *b == b'\n')
        .nth(e.line().saturating_sub(1))
        .unwrap_or_default();
    let end = e.column().min(line.len());
    let mut start = line[..end]
        .iter()
        .rposition(|b| !(b.is_ascii_alphanumeric() || matches!(b, b'.' | b'-' | b'+')))
        .map_or(0, |i| i + 1);
    if start == end && end > 0 && matches!(line[end - 1], b'{' | b'[') {
        start -= 1
    }
    if start == end {
        return invalid();
    }
    err(
        400,
        &format!(
            "failed to unmarshal JSON: proto: syntax error (line {}:{}): unexpected token {}",
            e.line(),
            start + 1,
            String::from_utf8_lossy(&line[start..end])
        ),
    )
}
// Go writes the OTLP answer itself, so the content type carries no charset.
pub fn accepted() -> Response {
    ([("content-type", "application/json")], "{}").into_response()
}
fn plain(mut answer: Response, protobuf: bool) -> Response {
    if !protobuf {
        let json = axum::http::HeaderValue::from_static("application/json");
        answer.headers_mut().insert("content-type", json);
    }
    answer
}
// protojson reads an enum from its name too, and drops a name it does not know.
fn enum_numbers(v: &mut Value) {
    use opentelemetry_proto::tonic::{
        logs::v1::SeverityNumber,
        metrics::v1::AggregationTemporality,
        trace::v1::{span::SpanKind, status::StatusCode},
    };
    match v {
        Value::Array(items) => items.iter_mut().for_each(enum_numbers),
        Value::Object(map) => {
            for (key, value) in map.iter_mut() {
                let lookup: Option<fn(&str) -> Option<i32>> = match key.as_str() {
                    "severityNumber" | "severity_number" => {
                        Some(|s| SeverityNumber::from_str_name(s).map(|e| e as i32))
                    }
                    "kind" => Some(|s| SpanKind::from_str_name(s).map(|e| e as i32)),
                    "code" => Some(|s| StatusCode::from_str_name(s).map(|e| e as i32)),
                    "aggregationTemporality" | "aggregation_temporality" => {
                        Some(|s| AggregationTemporality::from_str_name(s).map(|e| e as i32))
                    }
                    _ => None,
                };
                match (lookup, &*value) {
                    (Some(find), Value::String(name)) => *value = json!(find(name).unwrap_or(0)),
                    (Some(_), Value::Null) => *value = json!(0),
                    _ => enum_numbers(value),
                }
            }
        }
        _ => {}
    }
}
fn decode<T: prost::Message + Default + serde::de::DeserializeOwned>(
    data: &[u8],
    c: &Call,
) -> Result<T> {
    if c.protobuf {
        let schema = match c.path.as_str() {
            "otel/v1/traces" => &protowire::TRACES,
            "otel/v1/logs" => &protowire::LOGS,
            _ => &protowire::METRICS,
        };
        let fail = |e: &str| err(400, &format!("failed to unmarshal protobuf: {e}"));
        let clean = protowire::check(schema, data).map_err(fail)?;
        T::decode(&clean[..]).map_err(|_| fail(protowire::DECODE))
    } else {
        otlp_json(data, !c.path.ends_with("/metrics"))
    }
}
/// The project a telemetry token belongs to.
#[derive(Clone)]
pub struct Project {
    pub id: String,
    /// It uploads source maps or symbols.
    pub symbols: bool,
    /// A browser or mobile project.
    pub client: bool,
    pub org: Option<i64>,
}
pub fn authorize(app: &App, token: &str) -> Result<Project> {
    if token.is_empty() {
        return Err(err(401, ""));
    }
    let project = app.known.tokens.or_last(&auth::hash(token), || {
        app.lookup()?
            .query_row(
                "SELECT id,source_map_token IS NOT NULL,framework IN ('react','svelte','vuejs','jquery','react-native','flutter','ios','android'),organization_id FROM projects WHERE token=?",
                [token],
                |r| Ok(Project { id: r.get(0)?, symbols: r.get(1)?, client: r.get(2)?, org: r.get(3)? }),
            )
            .optional()?
            .ok_or(err(401, ""))
    }).map_err(retryable)?;
    monitoring::request_attr("project_id", &project.id);
    if let Some(org) = project.org {
        monitoring::request_attr("organization_id", &org.to_string());
    }
    Ok(project)
}
/// A store that is briefly unavailable answers 503, which exporters retry and a 500 they do not.
fn retryable(e: Error) -> Error {
    if e.0 == 500 && e.2.is_some() {
        Error(503, String::new(), e.2)
    } else {
        e
    }
}
pub fn export(app: &App, c: &Call) -> Result<Response> {
    let project = c.ingest_project.as_ref().ok_or(err(401, ""))?;
    let Project {
        id,
        symbols: enabled,
        client,
        org,
    } = project;
    let _ingesting = monitoring::ingesting();
    let limit = if *client && c.path.ends_with("/metrics") {
        65536
    } else if matches!(c.path.as_str(), "report" | "recordings" | "profiles/ingest") {
        app.report_limit
    } else {
        10 * 1024 * 1024
    };
    let oversized = || {
        if c.path == "report" {
            monitoring::request_attr("ingest.rejection_reason", "body_too_large");
            monitoring::request_attr("ingest.oversized_discarded", "true");
            monitoring::count(
                "traceway.ingest.oversized_discarded",
                1,
                &[("project_id", id.as_str())],
            );
            Ok((
                [("x-traceway-discarded", "body_too_large")],
                Json(json!({"discarded":"body_too_large"})),
            )
                .into_response())
        } else {
            Err(err(413, "request body exceeds the size limit"))
        }
    };
    if c.body.len() > limit {
        return oversized();
    }
    let native = matches!(c.path.as_str(), "report" | "recordings" | "profiles/ingest");
    let parse = (c.path == "report").then(|| monitoring::span("report.parse_body"));
    let reading = (c.path == "report").then(|| monitoring::span("report.read_body"));
    let gunzip = Instant::now();
    let expanded;
    let data = if c.gzip {
        expanded = match profiles::gunzip(&c.body, limit) {
            Ok(Some(data)) => data,
            Ok(None) => return oversized(),
            Err((true, _)) if native => return Err(err(400, "Invalid gzip")),
            Err((true, e)) => return Err(err(400, &format!("failed to create gzip reader: {e}"))),
            Err(_) if c.path == "profiles/ingest" => {
                return Err(err(400, "failed to read request body"));
            }
            Err((false, e)) => return Err(err(400, &e)),
        };
        if native {
            monitoring::request_attr("ingest.body.decoded_bytes", &expanded.len().to_string());
            monitoring::request_attr(
                "ingest.body.gunzip_ms",
                &gunzip.elapsed().as_millis().to_string(),
            );
        }
        &expanded
    } else {
        &c.body
    };
    drop(reading);
    if matches!(c.path.as_str(), "report" | "recordings") {
        let recordings = c.path == "recordings";
        return native::ingest(app, c.ip, (id, *org), data, recordings, *enabled, parse);
    }
    if matches!(
        c.path.as_str(),
        "profiles/ingest" | "otel/v1development/profiles"
    ) {
        return profiles::ingest(app, c, id, data);
    }
    let upload = ext::Upload::new(*org, id);
    let allowed = upload.allowed;
    let retry = retryable;
    let started = Instant::now();
    if c.path.ends_with("/traces") {
        let batch: ExportTraceServiceRequest = decode(data, c)?;
        let rows = batch
            .resource_spans
            .iter()
            .flat_map(|r| &r.scope_spans)
            .map(|s| s.spans.len())
            .sum();
        let decoded = started.elapsed();
        let _failing = monitoring::error_context("error inserting OTEL spans");
        let answer = spans::export(app, id, batch, c.protobuf, *enabled, *client, &upload)
            .map(|answer| plain(answer, c.protobuf))
            .map_err(retry)?;
        let stored = started.elapsed() - decoded;
        monitoring::ingest_batch("traces", "traces", decoded, stored, rows, data.len());
        if !(allowed.data && allowed.exceptions) {
            upload.limited();
        }
        upload.stored(data.len());
        return Ok(answer);
    }
    if c.path.ends_with("/logs") {
        let mut batch: ExportLogsServiceRequest = decode(data, c)?;
        let decoded = started.elapsed();
        let n: u64 = batch
            .resource_logs
            .iter()
            .flat_map(|r| &r.scope_logs)
            .map(|s| s.log_records.len() as u64)
            .sum();
        monitoring::logs_received(n as usize);
        let outcome = if *client {
            client_logs::throttle(app, id, c.ip, &mut batch)?
        } else {
            client_logs::Outcome::default()
        };
        {
            let _failing = monitoring::error_context("error inserting OTEL log records");
            logs(app, project, batch, c, &outcome, &upload).map_err(retry)?;
        }
        let kept = if allowed.data {
            n as usize - outcome.dropped
        } else {
            0
        };
        if !(allowed.data && allowed.exceptions) {
            upload.limited();
        }
        upload.stored(data.len());
        monitoring::ingest_batch(
            "logs",
            "log_records",
            decoded,
            started.elapsed() - decoded,
            kept,
            data.len(),
        );
        monitoring::logs_accepted(kept);
        if *client {
            monitoring::logs_dropped(outcome.dropped, outcome.saturated);
        }
        return Ok(plain(outcome.response(c.protobuf), c.protobuf));
    } else if *client {
        let batch = decode(data, c)?;
        if !allowed.data {
            upload.limited();
            return Ok(plain(accepted(), c.protobuf));
        }
        let mut pipeline = app.client_metrics.guard();
        let before = pipeline.observed;
        pipeline.ingest(id, c.ip, &c.country, batch);
        let accepted = pipeline.observed - before;
        drop(pipeline);
        monitoring::ingest_batch(
            "metrics",
            "metric_histograms",
            started.elapsed(),
            Duration::ZERO,
            accepted as usize,
            data.len(),
        );
        upload.stored(data.len());
    } else {
        let batch: ExportMetricsServiceRequest = decode(data, c)?;
        if !allowed.data {
            upload.limited();
            return Ok(plain(accepted(), c.protobuf));
        }
        let rows = metric_points(&batch);
        let decoded = started.elapsed();
        {
            let _failing = monitoring::error_context("error inserting OTEL metric points");
            metrics(app, id, batch).map_err(retry)?;
        }
        monitoring::ingest_batch(
            "metrics",
            "metric_points",
            decoded,
            started.elapsed() - decoded,
            rows,
            data.len(),
        );
        upload.stored(data.len());
    }
    if c.protobuf {
        return Ok(([("content-type", "application/x-protobuf")], "").into_response());
    }
    Ok(accepted())
}

fn metric_points(batch: &ExportMetricsServiceRequest) -> usize {
    batch
        .resource_metrics
        .iter()
        .flat_map(|r| &r.scope_metrics)
        .flat_map(|s| &s.metrics)
        .map(|m| match &m.data {
            Some(Data::Gauge(g)) => g.data_points.len(),
            Some(Data::Sum(s)) => s.data_points.len(),
            Some(Data::Histogram(h)) => h.data_points.len(),
            Some(Data::ExponentialHistogram(h)) => h.data_points.len(),
            Some(Data::Summary(s)) => s.data_points.len(),
            None => 0,
        })
        .sum()
}
pub fn text(v: &AnyValue) -> String {
    match v.value.as_ref() {
        Some(Field::StringValue(s)) => s.clone(),
        Some(Field::IntValue(x)) => x.to_string(),
        Some(Field::DoubleValue(x)) => go_float(*x),
        Some(Field::BoolValue(x)) => x.to_string(),
        Some(Field::BytesValue(x)) => String::from_utf8_lossy(x).into_owned(),
        Some(Field::ArrayValue(_) | Field::KvlistValue(_)) => go_json(v),
        _ => String::new(),
    }
}
/// strconv.FormatFloat(v, 'g', -1, 64)
pub fn go_float(v: f64) -> String {
    if v.is_nan() {
        return "NaN".into();
    }
    if v.is_infinite() {
        return if v > 0.0 { "+Inf" } else { "-Inf" }.into();
    }
    let sci = format!("{v:e}");
    let (mantissa, exp) = sci.split_once('e').unwrap_or((&sci, "0"));
    let exp: i32 = exp.parse().unwrap_or_default();
    if (-4..6).contains(&exp) {
        return format!("{v}");
    }
    format!(
        "{mantissa}e{}{:02}",
        if exp < 0 { '-' } else { '+' },
        exp.abs()
    )
}
pub fn go_json_float(v: f64) -> String {
    let abs = v.abs();
    if abs != 0.0 && !(1e-6..1e21).contains(&abs) {
        let sci = format!("{v:e}");
        let (mantissa, exp) = sci.split_once('e').unwrap_or((&sci, "0"));
        let exp: i32 = exp.parse().unwrap_or_default();
        format!(
            "{mantissa}e{}{}",
            if exp < 0 { '-' } else { '+' },
            exp.abs()
        )
    } else {
        format!("{v}")
    }
}
/// encoding/json of anyValueToJSON: sorted keys, HTML-safe strings, base64 bytes.
pub fn go_json(v: &AnyValue) -> String {
    use base64::Engine;
    fn string(out: &mut String, s: &str) {
        let encoded = serde_json::to_string(s).unwrap_or_default();
        for c in encoded.chars() {
            match c {
                '<' => out.push_str("\\u003c"),
                '>' => out.push_str("\\u003e"),
                '&' => out.push_str("\\u0026"),
                '\u{2028}' => out.push_str("\\u2028"),
                '\u{2029}' => out.push_str("\\u2029"),
                c => out.push(c),
            }
        }
    }
    fn write(out: &mut String, v: Option<&AnyValue>) {
        match v.and_then(|v| v.value.as_ref()) {
            Some(Field::StringValue(s)) => string(out, s),
            Some(Field::IntValue(x)) => out.push_str(&x.to_string()),
            Some(Field::DoubleValue(x)) if x.is_finite() => out.push_str(&go_json_float(*x)),
            Some(Field::BoolValue(x)) => out.push_str(&x.to_string()),
            Some(Field::BytesValue(x)) => {
                string(out, &base64::engine::general_purpose::STANDARD.encode(x))
            }
            Some(Field::ArrayValue(a)) => {
                out.push('[');
                for (i, item) in a.values.iter().enumerate() {
                    if i > 0 {
                        out.push(',');
                    }
                    write(out, Some(item));
                }
                out.push(']');
            }
            Some(Field::KvlistValue(a)) => {
                let fields: BTreeMap<_, _> = a
                    .values
                    .iter()
                    .map(|kv| (&kv.key, kv.value.as_ref()))
                    .collect();
                out.push('{');
                for (i, (key, value)) in fields.into_iter().enumerate() {
                    if i > 0 {
                        out.push(',');
                    }
                    string(out, key);
                    out.push(':');
                    write(out, value);
                }
                out.push('}');
            }
            _ => out.push_str("null"),
        }
    }
    let mut out = String::new();
    write(&mut out, Some(v));
    out
}
pub fn attrs(kvs: &[KeyValue]) -> BTreeMap<String, String> {
    let mut out = BTreeMap::new();
    for kv in kvs {
        if kv.key == "traceway.debug_ids" {
            continue;
        }
        if let Some(v) = &kv.value
            && matches!(
                v.value,
                Some(
                    Field::StringValue(_)
                        | Field::DoubleValue(_)
                        | Field::BoolValue(_)
                        | Field::IntValue(_)
                )
            )
        {
            let mut s = text(v);
            if kv.key == "session.id"
                && let Ok(id) = Uuid::parse_str(&s)
            {
                s = id.to_string()
            }
            out.insert(kv.key.clone(), s);
        }
    }
    out
}
/// Go's StringAttributes, the span_attributes column: scalars as text, arrays and
/// key/value lists as JSON, bytes as base64.
pub fn stored_attrs(kvs: &[KeyValue]) -> BTreeMap<String, String> {
    let mut out = BTreeMap::new();
    for kv in kvs {
        if kv.key == "exception.stacktrace" {
            continue;
        }
        let value = match kv.value.as_ref().and_then(|v| v.value.as_ref()) {
            Some(v @ (Field::ArrayValue(_) | Field::KvlistValue(_))) => text(&AnyValue {
                value: Some(v.clone()),
            }),
            Some(Field::BytesValue(b)) => {
                base64::Engine::encode(&base64::engine::general_purpose::STANDARD, b)
            }
            Some(Field::DoubleValue(x)) if x.is_nan() => "NaN".into(),
            Some(Field::DoubleValue(x)) if x.is_infinite() => {
                if *x > 0.0 { "+Inf" } else { "-Inf" }.into()
            }
            _ => match attrs(std::slice::from_ref(kv)).pop_first() {
                Some((_, v)) => v,
                None => continue,
            },
        };
        out.insert(kv.key.clone(), value);
    }
    out.remove("traceway.debug_ids");
    out
}
pub fn string_attr<'a>(kvs: &'a [KeyValue], key: &str) -> &'a str {
    kvs.iter()
        .find_map(|kv| match kv.value.as_ref()?.value.as_ref()? {
            Field::StringValue(s) if kv.key == key => Some(s.as_str()),
            _ => None,
        })
        .unwrap_or_default()
}
pub fn otel_time(t: u64) -> String {
    stamp(DateTime::from_timestamp((t / 1_000_000_000) as i64, (t % 1_000_000_000) as u32).unwrap())
}
pub fn otel_id(bytes: &[u8], n: usize) -> String {
    if bytes.len() == n && bytes.iter().any(|b| *b != 0) {
        hex::encode(bytes)
    } else {
        String::new()
    }
}
#[cfg(feature = "duckdb")]
pub struct Writers {
    next: std::sync::atomic::AtomicUsize,
    writers: Vec<Mutex<telemetry::Connection>>,
}

#[cfg(feature = "duckdb")]
impl Writers {
    pub fn new(db: &telemetry::Connection) -> anyhow::Result<Self> {
        let n = std::thread::available_parallelism()
            .map_or(1, usize::from)
            .min(4);
        let mut writers = Vec::with_capacity(n);
        for _ in 0..n {
            writers.push(Mutex::new(db.try_clone()?));
        }
        Ok(Self {
            writers,
            next: Default::default(),
        })
    }
    fn acquire(&self) -> Result<std::sync::MutexGuard<'_, telemetry::Connection>> {
        let i = self.next.fetch_add(1, std::sync::atomic::Ordering::Relaxed) % self.writers.len();
        Ok(crate::unwind::connection(&self.writers[i]))
    }
}

#[cfg(feature = "duckdb")]
fn log_store<'a>(
    app: &'a App,
    batch: &ExportLogsServiceRequest,
) -> Result<std::sync::MutexGuard<'a, telemetry::Connection>> {
    // Events can upsert sessions or link issues. Keep those transactions serialized.
    if batch
        .resource_logs
        .iter()
        .flat_map(|r| &r.scope_logs)
        .flat_map(|s| &s.log_records)
        .all(|l| l.event_name.is_empty() && !l.attributes.iter().any(|a| a.key == "event.name"))
    {
        return app.log_writers.acquire();
    }
    app.store()
}

fn logs(
    app: &App,
    project: &Project,
    batch: ExportLogsServiceRequest,
    c: &Call,
    outcome: &client_logs::Outcome,
    upload: &ext::Upload,
) -> Result<()> {
    let Project {
        id,
        symbols: symbols_enabled,
        client,
        ..
    } = project;
    let (symbols_enabled, client) = (*symbols_enabled, *client);
    let ip = c.ip;
    let kept = upload.allowed.data;
    let events = monitor::Events::new(upload);
    let mut captures = sdk::progress::Captures::default();
    let mut sessions = sessions::Batch::default();
    #[cfg(feature = "duckdb")]
    let mut db = log_store(app, &batch)?;
    #[cfg(not(feature = "duckdb"))]
    let mut db = app.store()?;
    let tx = db.transaction()?;
    #[cfg(feature = "duckdb")]
    let mut stmt = tx.appender("log_records")?;
    #[cfg(not(feature="duckdb"))]
    let mut stmt=tx.prepare_cached("INSERT INTO log_records(id,project_id,timestamp,trace_id,span_id,trace_flags,severity_text,severity_number,service_name,body,resource_schema_url,resource_attributes,scope_schema_url,scope_name,scope_version,scope_attributes,log_attributes) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")?;
    let rows = telemetry::Inserts::new(&tx);
    let mut vitals = vec![];
    for resource in batch.resource_logs {
        let mut found = vec![];
        let resource_fields = resource.resource.unwrap_or_default().attributes;
        let res = attrs(&resource_fields);
        let service = string_attr(&resource_fields, "service.name").to_owned();
        let version = string_attr(&resource_fields, "service.version").to_owned();
        let res_json = json!(res).to_string();
        for group in resource.scope_logs {
            let scope = group.scope.unwrap_or_default();
            let scope_attrs = json!(attrs(&scope.attributes)).to_string();
            for log in group.log_records {
                let ts = if log.time_unix_nano == 0 {
                    log.observed_time_unix_nano
                } else {
                    log.time_unix_nano
                };
                let mut fields = attrs(&log.attributes);
                if !log.event_name.is_empty()
                    && fields.get("event.name").is_none_or(String::is_empty)
                {
                    fields.insert("event.name".into(), log.event_name.clone());
                }
                let trace = otel_id(&log.trace_id, 16);
                let span = otel_id(&log.span_id, 8);
                let body = log.body.as_ref().map(text).unwrap_or_default();
                let event = if log.event_name.is_empty() {
                    fields.get("event.name").cloned().unwrap_or_default()
                } else {
                    log.event_name.clone()
                };
                let source = issues::Source {
                    symbols_enabled,
                    client,
                    events: &events,
                    scope: &scope.name,
                    debug_ids: None,
                    project: id,
                    trace: &trace,
                    span: &span,
                    resource: &res,
                    resource_raw: &resource_fields,
                    version: &version,
                };
                let ids = symbols::ids(&log.attributes).or_else(|| symbols::ids(&resource_fields));
                source.symbolicate_record(&mut fields, ids.as_ref());
                if kept && client && event.starts_with("browser.") {
                    found.extend(client_metrics::vitals(&event, ts, &res, &fields));
                }
                if kept {
                    captures.observe(&fields);
                }
                if kept
                    && event == "traceway.trigger.fired"
                    && let Err(e) = sdk::reasons::record(&tx, id, ts, &fields, &res)
                {
                    monitoring::capture_error("replay trigger could not be saved", &e.1)
                }
                sessions.record(&event, ts, &fields, &res, &scope.name, &scope.version);
                source.log(&rows, ts, &event, &body, &mut fields, &log.attributes)?;
                if !kept {
                    continue;
                }
                let n = log.severity_number as u8;
                let label = if log.severity_text.is_empty() {
                    ["", "TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL"]
                        [n.div_ceil(4).min(6) as usize]
                        .into()
                } else {
                    log.severity_text.to_uppercase()
                };
                let row = telemetry::params![
                    Uuid::new_v4().to_string(),
                    id,
                    otel_time(ts),
                    trace,
                    span,
                    log.flags as u8,
                    label,
                    n,
                    service,
                    body,
                    resource.schema_url,
                    res_json,
                    group.schema_url,
                    scope.name,
                    scope.version,
                    scope_attrs,
                    json!(fields)
                ];
                #[cfg(feature = "duckdb")]
                stmt.append_row(row)?;
                #[cfg(not(feature = "duckdb"))]
                stmt.execute(row)?;
            }
        }
        if !found.is_empty() {
            vitals.push((res, found))
        }
    }
    #[cfg(feature = "duckdb")]
    stmt.flush()?;
    drop(stmt);
    sessions.write(&tx, id, ip)?;
    outcome.record(&rows, id, &events)?;
    rows.finish()?;
    tx.commit()?;
    drop(db);
    // Only once the upload is stored: a client resends one that failed.
    client_metrics::observe(app, id, ip, &c.country, vitals);
    captures.commit(app, id);
    events.publish(app, id);
    Ok(())
}
const TAGS: &[&str] = &[
    "host.name",
    "host.id",
    "host.arch",
    "os.type",
    "os.description",
    "cloud.provider",
    "cloud.region",
    "cloud.availability_zone",
    "process.pid",
    "process.executable.name",
    "process.command_line",
    "process.owner",
    "container.name",
    "container.image.name",
    "k8s.pod.name",
    "k8s.namespace.name",
    "k8s.node.name",
    "k8s.deployment.name",
    "k8s.container.name",
    "k8s.cluster.name",
    "postgresql.database.name",
];

fn metrics(app: &App, id: &str, batch: ExportMetricsServiceRequest) -> Result<()> {
    use metrics::histogram::{Batch, Histogram, Sample};
    let mut names = Names::default();
    let mut register = |name: &str, kind: &'static str, unit: &str| names.see(name, kind, unit);
    let mut db = app.store()?;
    let mut cache = app.histograms.guard();
    let mut histograms = Batch::default();
    let tx = db.transaction()?;
    let mut stored = telemetry::Inserter::new(
        &tx,
        "metric_points",
        "project_id,name,value,tags,recorded_at",
    );
    for resource in batch.resource_metrics {
        let scopes = resource.scope_metrics;
        let resource = resource.resource.unwrap_or_default().attributes;
        let service = string_attr(&resource, "service.name").to_owned();
        let mut res = attrs(&resource);
        res.retain(|k, v| TAGS.contains(&k.as_str()) && !v.is_empty());
        let tags_of = |point: &[KeyValue]| {
            let mut tags = res.clone();
            tags.extend(attrs(point));
            if !service.is_empty() {
                tags.insert("server_name".into(), service.clone());
            }
            tags
        };
        for group in scopes {
            for m in group.metrics {
                let (kind, points) = match m.data {
                    Some(Data::Gauge(g)) => ("gauge", g.data_points),
                    Some(Data::Sum(s)) => (
                        if s.is_monotonic { "counter" } else { "gauge" },
                        s.data_points,
                    ),
                    Some(Data::Histogram(h)) => {
                        register(&m.name, "histogram", &m.unit);
                        let avg = format!("{}.avg", m.name);
                        let count = format!("{}.count", m.name);
                        register(&avg, "gauge", &m.unit);
                        register(&count, "counter", "count");
                        for p in h.data_points {
                            let tags = tags_of(&p.attributes);
                            let ts = otel_time(p.time_unix_nano);
                            if p.count > 0
                                && let Some(sum) = p.sum.filter(|s| s.is_finite())
                            {
                                stored.add(telemetry::params![
                                    id,
                                    avg,
                                    sum / p.count as f64,
                                    json!(tags),
                                    ts
                                ])?;
                            }
                            stored.add(telemetry::params![
                                id,
                                count,
                                p.count as f64,
                                json!(tags),
                                ts
                            ])?;
                            histograms.add(
                                &cache,
                                Sample {
                                    project: id,
                                    name: &m.name,
                                    tags: &tags,
                                    time: p.time_unix_nano,
                                    cumulative: h.aggregation_temporality != 1,
                                },
                                Histogram::explicit(&p),
                            );
                        }
                        continue;
                    }
                    Some(Data::ExponentialHistogram(h)) => {
                        register(&m.name, "histogram", &m.unit);
                        for p in h.data_points {
                            let tags = tags_of(&p.attributes);
                            histograms.add(
                                &cache,
                                Sample {
                                    project: id,
                                    name: &m.name,
                                    tags: &tags,
                                    time: p.time_unix_nano,
                                    cumulative: h.aggregation_temporality != 1,
                                },
                                Histogram::exponential(&p),
                            );
                        }
                        continue;
                    }
                    _ => continue,
                };
                register(&m.name, kind, &m.unit);
                for point in points {
                    let n = match point.value {
                        Some(Number::AsInt(v)) => v as f64,
                        Some(Number::AsDouble(v)) => v,
                        None => 0.0,
                    };
                    if !n.is_finite() {
                        continue;
                    }
                    let tags = tags_of(&point.attributes);
                    stored.add(telemetry::params![
                        id,
                        m.name,
                        n,
                        json!(tags),
                        otel_time(point.time_unix_nano)
                    ])?;
                }
            }
        }
    }
    stored.finish()?;
    histograms.store(&tx, id)?;
    // The next upload of a cumulative series is differenced against this one, so it is remembered
    // before the write, which may take a while, and forgotten again if the write fails.
    let undo = histograms.commit(&mut cache);
    drop(cache);
    if let Err(e) = tx.commit() {
        undo.revert(&mut app.histograms.guard());
        return Err(e.into());
    }
    drop(db);
    names.register(app, id);
    Ok(())
}

/// The metrics of an upload, for the registry the dashboard reads types and units from. The first
/// definition of a name stays.
#[derive(Default)]
pub struct Names(BTreeMap<String, (&'static str, String)>);
impl Names {
    pub fn see(&mut self, name: &str, kind: &'static str, unit: &str) {
        if !self.0.contains_key(name) {
            self.0.insert(name.to_owned(), (kind, unit.to_owned()));
        }
    }
    /// After the points are stored, and never a reason to refuse them: the sender would send them again.
    /// A worker writes them, as a goroutine does in Go, so an upload does not hold its ingest slot for a
    /// main database that is stuck. What fails is tried again by the next upload.
    pub fn register(self, app: &App, project: &str) {
        let missing: Vec<_> = {
            let known = app.registered.names.guard();
            self.0
                .into_iter()
                .map(|(name, entry)| ((project.to_owned(), name), entry))
                .filter(|(key, _)| !known.contains(key))
                .collect()
        };
        if missing.is_empty() {
            return;
        }
        let registry = &app.registered;
        let mut queue = registry.queue.guard();
        if queue.names.len() < REMEMBERED {
            queue.names.extend(missing);
        }
        queue.asked += 1;
        let ticket = queue.asked;
        registry.changed.notify_all();
        if queue.behind {
            return;
        }
        let (mut queue, waited) = registry
            .changed
            .wait_timeout_while(queue, Duration::from_secs(1), |q| q.done < ticket)
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        queue.behind |= waited.timed_out();
    }
}

const REMEMBERED: usize = 200_000;
/// Project and name, type and unit.
type Entry = ((String, String), (&'static str, String));

/// The metric names known to be in metric_registry, by project, and those a worker is about to add.
#[derive(Default)]
pub struct Registry {
    pub names: Mutex<std::collections::HashSet<(String, String)>>,
    queue: Mutex<Unregistered>,
    changed: std::sync::Condvar,
}
#[derive(Default)]
struct Unregistered {
    names: BTreeMap<(String, String), (&'static str, String)>,
    asked: u64,
    done: u64,
    /// An upload gave up waiting for the worker, so the next ones do not start to.
    behind: bool,
}
impl Registry {
    pub fn start(app: &Arc<App>) {
        let app = app.clone();
        std::thread::spawn(move || {
            let registry = &app.registered;
            loop {
                let (names, asked) = {
                    let queue = registry.queue.guard();
                    let mut queue = registry
                        .changed
                        .wait_while(queue, |q| q.done == q.asked)
                        .unwrap_or_else(std::sync::PoisonError::into_inner);
                    (std::mem::take(&mut queue.names), queue.asked)
                };
                let names: Vec<_> = names.into_iter().collect();
                // A project deleted meanwhile fails its own names only.
                for names in names.chunk_by(|a, b| a.0.0 == b.0.0) {
                    let written = crate::unwind::tick(|| registry.write(&app, names));
                    if let Some(Err(e)) = written {
                        monitoring::capture_error("failed to auto-register OTLP metrics", &e.1);
                    }
                }
                let mut queue = registry.queue.guard();
                queue.done = asked;
                queue.behind = false;
                drop(queue);
                registry.changed.notify_all();
            }
        });
    }
    fn write(&self, app: &App, names: &[Entry]) -> Result<()> {
        let mut db = app.db()?;
        let tx = db.transaction()?;
        for ((project, name), (kind, unit)) in names {
            tx.execute(
                "INSERT INTO metric_registry(project_id,name,metric_type,unit,created_at) VALUES(?,?,?,?,?) ON CONFLICT DO NOTHING",
                params![project, name, kind, unit, now()],
            )?;
        }
        tx.commit()?;
        drop(db);
        let mut known = self.names.guard();
        if known.len() + names.len() > REMEMBERED {
            known.clear();
        }
        known.extend(names.iter().map(|(key, _)| key.clone()));
        Ok(())
    }
}
