//! What Go's backend/app/traceway package reports: request, task, child and statement spans,
//! exceptions with their frames, log records and metrics, exported over OTLP/HTTP as gzipped
//! protobuf every five seconds like the Go SDK's batch processors and periodic reader.
use super::unwind::Lock;
use opentelemetry_proto::tonic::{
    collector::{
        logs::v1::ExportLogsServiceRequest, metrics::v1::ExportMetricsServiceRequest,
        trace::v1::ExportTraceServiceRequest,
    },
    common::v1::{AnyValue, InstrumentationScope, KeyValue, any_value::Value as Any},
    logs::v1::{LogRecord, ResourceLogs, ScopeLogs},
    metrics::v1::{
        Gauge, Metric, NumberDataPoint, ResourceMetrics, ScopeMetrics, Sum, metric::Data,
        number_data_point::Value as Number,
    },
    resource::v1::Resource,
    trace::v1::{ResourceSpans, ScopeSpans, Span, Status, span::Event as SpanEvent},
};
use prost::Message;
use std::{
    backtrace::Backtrace,
    cell::RefCell,
    collections::BTreeMap,
    io::Write,
    sync::{
        Arc, Mutex, OnceLock,
        atomic::{AtomicBool, AtomicI64, Ordering},
        mpsc,
    },
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};

pub const SCOPE: &str = "github.com/tracewayapp/traceway/backend/v2";
const GIN_SCOPE: &str =
    "go.opentelemetry.io/contrib/instrumentation/github.com/gin-gonic/gin/otelgin";
const GIN_VERSION: &str = "0.72.0";
const RUNTIME_SCOPE: &str = "github.com/tracewayapp/traceway/backend-rust/runtime";
const INTERVAL: Duration = Duration::from_secs(5);
const BATCH: usize = 512;
const HELD_SPANS: usize = 64;
pub const STACK_ERROR: &str = "*traceway.StackTraceError";
pub const PLAIN_ERROR: &str = "*errors.errorString";

pub const INTERNAL: i32 = 1;
pub const SERVER: i32 = 2;
pub const CLIENT: i32 = 3;
const CONSUMER: i32 = 5;
const ERROR: i32 = 2;

pub fn now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| d.as_nanos() as u64)
}
fn any(value: Any) -> Option<AnyValue> {
    Some(AnyValue { value: Some(value) })
}
pub fn string(key: &str, value: impl Into<String>) -> KeyValue {
    KeyValue {
        key: key.into(),
        value: any(Any::StringValue(value.into())),
        ..Default::default()
    }
}
pub fn int(key: &str, value: i64) -> KeyValue {
    KeyValue {
        key: key.into(),
        value: any(Any::IntValue(value)),
        ..Default::default()
    }
}
pub fn boolean(key: &str, value: bool) -> KeyValue {
    KeyValue {
        key: key.into(),
        value: any(Any::BoolValue(value)),
        ..Default::default()
    }
}
fn random<const N: usize>() -> [u8; N] {
    let mut out = [0; N];
    for chunk in out.chunks_mut(16) {
        chunk.copy_from_slice(&uuid::Uuid::new_v4().into_bytes()[..chunk.len()]);
    }
    out
}

enum Event {
    Span(bool, Span),
    Log(LogRecord),
    Flush(mpsc::Sender<()>),
    Stop(mpsc::Sender<()>),
}
struct Sink {
    tx: mpsc::SyncSender<Event>,
    service: String,
}
static SINK: OnceLock<Sink> = OnceLock::new();

pub fn enabled() -> bool {
    SINK.get().is_some()
}
pub fn service_name() -> &'static str {
    SINK.get().map_or("", |s| s.service.as_str())
}
fn deliver(event: Event) {
    if let Some(sink) = SINK.get() {
        let _ = sink.tx.try_send(event);
    }
}

// OTEL_RESOURCE_ATTRIBUTES is read as Go's resource.WithFromEnv reads it: an entry without
// "=" is skipped, values are trimmed and percent-decoded, and OTEL_SERVICE_NAME wins.
fn resource(service: Option<&str>) -> (Resource, String) {
    let mut attrs = BTreeMap::new();
    let host = std::fs::read_to_string("/proc/sys/kernel/hostname")
        .or_else(|_| std::fs::read_to_string("/etc/hostname"))
        .map(|h| h.trim().to_owned())
        .unwrap_or_default();
    let host = match host.find('.') {
        Some(i) if i > 0 => host[..i].to_owned(),
        _ if host.is_empty() => "unknown".into(),
        _ => host,
    };
    attrs.insert(
        "service.name".to_owned(),
        service
            .filter(|s| !s.is_empty())
            .map_or(host, str::to_owned),
    );
    attrs.insert("telemetry.sdk.language".into(), "rust".into());
    attrs.insert("telemetry.sdk.name".into(), "opentelemetry".into());
    attrs.insert("telemetry.sdk.version".into(), "0.33.1".into());
    let raw = std::env::var("OTEL_RESOURCE_ATTRIBUTES").unwrap_or_default();
    if !raw.trim().is_empty() {
        for pair in raw.trim().split(',') {
            let Some((k, v)) = pair.split_once('=') else {
                continue;
            };
            let key = k.trim();
            if key.is_empty() {
                continue;
            }
            attrs.insert(key.into(), unescape(v.trim()).unwrap_or_else(|| v.into()));
        }
    }
    if let Ok(name) = std::env::var("OTEL_SERVICE_NAME")
        && !name.trim().is_empty()
    {
        attrs.insert("service.name".into(), name.trim().into());
    }
    let service = attrs["service.name"].clone();
    (
        Resource {
            attributes: attrs.iter().map(|(k, v)| string(k, v.as_str())).collect(),
            ..Default::default()
        },
        service,
    )
}
// Go's url.PathUnescape: a malformed escape fails the whole value.
fn unescape(s: &str) -> Option<String> {
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' {
            let hex = s.get(i + 1..i + 3)?;
            out.push(u8::from_str_radix(hex, 16).ok()?);
            i += 3;
        } else {
            out.push(b[i]);
            i += 1;
        }
    }
    Some(String::from_utf8_lossy(&out).into_owned())
}

/// Starts exporting; `service` is the default service name (Go's Options.ServiceName), else the
/// short hostname.
pub fn start(endpoint: String, auth: String, service: Option<&str>) -> String {
    let (tx, rx) = mpsc::sync_channel(8192);
    let (resource, service) = resource(service);
    let _ = SINK.set(Sink {
        tx,
        service: service.clone(),
    });
    std::thread::Builder::new()
        .name("self-monitoring".into())
        .spawn(move || {
            // A panicking export starts over with what is still queued.
            while super::unwind::tick(|| export(&endpoint, &auth, &resource, &rx)).is_none() {}
        })
        .expect("self-monitoring thread");
    service
}

fn signal(event: fn(mpsc::Sender<()>) -> Event, timeout: Duration) {
    let Some(sink) = SINK.get() else { return };
    let (done, wait) = mpsc::channel();
    let until = Instant::now() + timeout;
    let mut event = event(done);
    loop {
        match sink.tx.try_send(event) {
            Ok(()) => {
                let _ = wait.recv_timeout(until.saturating_duration_since(Instant::now()));
                return;
            }
            Err(mpsc::TrySendError::Full(e)) if Instant::now() < until => {
                event = e;
                std::thread::sleep(Duration::from_millis(5));
            }
            Err(_) => return,
        }
    }
}
/// Exports what is buffered and keeps accepting telemetry (Go's ForceFlush).
pub fn flush(timeout: Duration) {
    signal(Event::Flush, timeout)
}
/// Exports what is buffered and stops (Go's Shutdown).
pub fn stop(timeout: Duration) {
    signal(Event::Stop, timeout)
}

fn scope(name: &str, version: &str) -> Option<InstrumentationScope> {
    Some(InstrumentationScope {
        name: name.into(),
        version: version.into(),
        ..Default::default()
    })
}

fn export(base: &str, auth: &str, resource: &Resource, rx: &mpsc::Receiver<Event>) {
    let client = crate::egress::builder()
        .timeout(Duration::from_secs(10))
        .build();
    let Ok(client) = client else { return };
    let post = |signal: &str, body: Vec<u8>| {
        let mut gz = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::default());
        if gz.write_all(&body).is_err() {
            return;
        }
        let Ok(body) = gz.finish() else { return };
        let result = client
            .post(format!("{base}/{signal}"))
            .header("Authorization", auth)
            .header("Content-Type", "application/x-protobuf")
            .header("Content-Encoding", "gzip")
            .body(body)
            .send();
        match result {
            Ok(r) if r.status().is_success() => {}
            Ok(r) => eprintln!("self-monitoring {signal} export failed: {}", r.status()),
            Err(e) => eprintln!("self-monitoring {signal} export failed: {e}"),
        }
    };
    let started = now();
    let mut collected = started;
    let mut spans: Vec<(bool, Span)> = Vec::new();
    let mut logs: Vec<LogRecord> = Vec::new();
    let send_spans = |spans: &mut Vec<(bool, Span)>| {
        if spans.is_empty() {
            return;
        }
        let (gin, own): (Vec<_>, Vec<_>) = std::mem::take(spans).into_iter().partition(|s| s.0);
        let mut scopes = Vec::new();
        for (list, name, version) in [(own, SCOPE, ""), (gin, GIN_SCOPE, GIN_VERSION)] {
            if !list.is_empty() {
                scopes.push(ScopeSpans {
                    scope: scope(name, version),
                    spans: list.into_iter().map(|s| s.1).collect(),
                    ..Default::default()
                });
            }
        }
        post(
            "traces",
            ExportTraceServiceRequest {
                resource_spans: vec![ResourceSpans {
                    resource: Some(resource.clone()),
                    scope_spans: scopes,
                    ..Default::default()
                }],
            }
            .encode_to_vec(),
        );
    };
    let send_logs = |logs: &mut Vec<LogRecord>| {
        if logs.is_empty() {
            return;
        }
        post(
            "logs",
            ExportLogsServiceRequest {
                resource_logs: vec![ResourceLogs {
                    resource: Some(resource.clone()),
                    scope_logs: vec![ScopeLogs {
                        scope: scope(SCOPE, ""),
                        log_records: std::mem::take(logs),
                        ..Default::default()
                    }],
                    ..Default::default()
                }],
            }
            .encode_to_vec(),
        );
    };
    let send_metrics = |collected: &mut u64| {
        let at = now();
        let scopes = collect(started, *collected, at);
        *collected = at;
        if scopes.is_empty() {
            return;
        }
        post(
            "metrics",
            ExportMetricsServiceRequest {
                resource_metrics: vec![ResourceMetrics {
                    resource: Some(resource.clone()),
                    scope_metrics: scopes,
                    ..Default::default()
                }],
            }
            .encode_to_vec(),
        );
    };
    let mut tick = Instant::now() + INTERVAL;
    loop {
        let done = match rx.recv_timeout(tick.saturating_duration_since(Instant::now())) {
            Ok(Event::Span(gin, span)) => {
                spans.push((gin, span));
                if spans.len() >= BATCH {
                    send_spans(&mut spans);
                }
                continue;
            }
            Ok(Event::Log(record)) => {
                logs.push(record);
                if logs.len() >= BATCH {
                    send_logs(&mut logs);
                }
                continue;
            }
            Ok(Event::Flush(done)) => Some((done, false)),
            Ok(Event::Stop(done)) => Some((done, true)),
            Err(mpsc::RecvTimeoutError::Timeout) => None,
            Err(mpsc::RecvTimeoutError::Disconnected) => break,
        };
        send_spans(&mut spans);
        send_logs(&mut logs);
        send_metrics(&mut collected);
        tick = Instant::now() + INTERVAL;
        if let Some((done, last)) = done {
            let _ = done.send(());
            if last {
                break;
            }
        }
    }
}

// Go's traceway.ParseConnectionString: `<project token>@<instance URL>`, read the way every
// Traceway SDK reads it, plus the /api/otel suffix the backend's own strings were documented with.
pub fn parse(raw: &str) -> std::result::Result<(String, String), String> {
    let s = raw.trim();
    let Some((token, url)) = s.split_once('@').filter(|(t, _)| !t.trim().is_empty()) else {
        return Err(
            "self-monitoring connection string must look like <project token>@<instance URL>"
                .into(),
        );
    };
    let invalid = || {
        format!(
            "self-monitoring connection string has an invalid instance URL {}",
            go_quote(url)
        )
    };
    let mut s = url.trim().to_owned();
    if s.is_empty() {
        return Err(invalid());
    }
    let has_scheme = s.find("://").is_some_and(|i| {
        let scheme = &s[..i];
        scheme.starts_with(|c: char| c.is_ascii_alphabetic())
            && scheme
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || matches!(c, '+' | '.' | '-'))
    });
    if !has_scheme {
        let host = s.split(['/', '?', '#']).next().unwrap_or_default();
        let host = if host.starts_with('[') {
            host.find(']').map_or(host, |end| &host[..=end])
        } else {
            host.rfind(':').map_or(host, |i| &host[..i])
        };
        let plain = matches!(
            host.to_ascii_lowercase().as_str(),
            "localhost" | "127.0.0.1" | "10.0.2.2" | "[::1]"
        );
        s = format!("{}://{s}", if plain { "http" } else { "https" });
    }
    if let Some(i) = s.find(['?', '#']) {
        s.truncate(i);
    }
    match url::Url::parse(&s) {
        Ok(u)
            if matches!(u.scheme(), "http" | "https")
                && u.host_str().is_some_and(|h| !h.is_empty()) => {}
        _ => return Err(invalid()),
    }
    let scheme_end = s.find("://").unwrap_or_default() + 3;
    let (host, tail) = s[scheme_end..]
        .split_once('/')
        .unwrap_or((&s[scheme_end..], ""));
    let authority = format!("{}{host}", &s[..scheme_end]);
    let mut path = format!("/{tail}");
    path.truncate(path.trim_end_matches('/').len());
    for suffix in ["/api/report", "/api/otel", "/api"] {
        if let Some(rest) = path.strip_suffix(suffix) {
            path = rest.to_owned();
            break;
        }
    }
    Ok((
        token.trim().to_owned(),
        format!("{authority}{}", path.trim_end_matches('/')),
    ))
}

// Go's strconv.Quote.
fn go_quote(s: &str) -> String {
    let mut out = String::from('"');
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            '\u{7}' => out.push_str("\\a"),
            '\u{8}' => out.push_str("\\b"),
            '\u{c}' => out.push_str("\\f"),
            '\u{b}' => out.push_str("\\v"),
            c if (c as u32) < 0x20 || c == '\u{7f}' => {
                out.push_str(&format!("\\x{:02x}", c as u32))
            }
            c => out.push(c),
        }
    }
    out.push('"');
    out
}

// ---- metrics ----

type Tags = Vec<(String, String)>;
#[derive(Default)]
struct Instruments {
    gauges: BTreeMap<(String, Tags), f64>,
    maxes: BTreeMap<(String, Tags), f64>,
    counts: BTreeMap<(String, Tags), i64>,
}
static INSTRUMENTS: Mutex<Instruments> = Mutex::new(Instruments {
    gauges: BTreeMap::new(),
    maxes: BTreeMap::new(),
    counts: BTreeMap::new(),
});
type Observer = Box<dyn Fn(u64, u64, u64) -> Vec<Metric> + Send>;
static OBSERVERS: Mutex<Vec<Observer>> = Mutex::new(Vec::new());

fn tags(t: &[(&str, &str)]) -> Tags {
    let mut t: Tags = t
        .iter()
        .map(|(k, v)| (k.to_string(), v.to_string()))
        .collect();
    t.sort();
    t.dedup_by(|a, b| a.0 == b.0);
    t
}
/// CaptureMetricWithTags: the last value per tag set in an export interval.
pub fn gauge(name: &str, value: f64, t: &[(&str, &str)]) {
    if enabled()
        && let mut m = INSTRUMENTS.guard()
    {
        m.gauges.insert((name.into(), tags(t)), value);
    }
}
/// CaptureMetricMax: the largest value per tag set in an export interval.
pub fn max(name: &str, value: f64, t: &[(&str, &str)]) {
    if enabled()
        && let mut m = INSTRUMENTS.guard()
    {
        let slot = m.maxes.entry((name.into(), tags(t))).or_insert(value);
        if value > *slot {
            *slot = value;
        }
    }
}
/// CaptureCount: a delta counter.
pub fn count(name: &str, n: i64, t: &[(&str, &str)]) {
    if enabled()
        && let mut m = INSTRUMENTS.guard()
    {
        *m.counts.entry((name.into(), tags(t))).or_default() += n;
    }
}
/// Adds metrics read at each collection (start of the process, previous collection, now).
pub fn observe(f: impl Fn(u64, u64, u64) -> Vec<Metric> + Send + 'static) {
    {
        let mut o = OBSERVERS.guard();
        o.push(Box::new(f));
    }
}
fn point(t: &Tags, start: u64, at: u64, value: Number) -> NumberDataPoint {
    NumberDataPoint {
        attributes: t.iter().map(|(k, v)| string(k, v.as_str())).collect(),
        start_time_unix_nano: start,
        time_unix_nano: at,
        value: Some(value),
        ..Default::default()
    }
}
pub fn sum_metric(
    name: &str,
    unit: &str,
    monotonic: bool,
    cumulative: bool,
    points: Vec<NumberDataPoint>,
) -> Metric {
    Metric {
        name: name.into(),
        unit: unit.into(),
        data: Some(Data::Sum(Sum {
            data_points: points,
            aggregation_temporality: if cumulative { 2 } else { 1 },
            is_monotonic: monotonic,
        })),
        ..Default::default()
    }
}
pub fn number(start: u64, at: u64, value: f64, t: &[(&str, &str)]) -> NumberDataPoint {
    point(&tags(t), start, at, Number::AsDouble(value))
}
pub fn integer(start: u64, at: u64, value: i64, t: &[(&str, &str)]) -> NumberDataPoint {
    point(&tags(t), start, at, Number::AsInt(value))
}
fn grouped<V>(
    series: BTreeMap<(String, Tags), V>,
    mut make: impl FnMut(&Tags, V) -> NumberDataPoint,
) -> BTreeMap<String, Vec<NumberDataPoint>> {
    let mut out = BTreeMap::<String, Vec<_>>::new();
    for ((name, t), v) in series {
        out.entry(name).or_default().push(make(&t, v));
    }
    out
}
fn collect(started: u64, previous: u64, at: u64) -> Vec<ScopeMetrics> {
    let Instruments {
        gauges,
        maxes,
        counts,
    } = std::mem::take(&mut *INSTRUMENTS.guard());
    let gauge = |points| {
        Data::Gauge(Gauge {
            data_points: points,
        })
    };
    let mut metrics = Vec::new();
    for (name, points) in grouped(gauges, |t, v| point(t, previous, at, Number::AsDouble(v))) {
        metrics.push(Metric {
            name,
            data: Some(gauge(points)),
            ..Default::default()
        });
    }
    for (name, points) in grouped(maxes, |t, v| point(t, started, at, Number::AsDouble(v))) {
        metrics.push(Metric {
            name,
            data: Some(gauge(points)),
            ..Default::default()
        });
    }
    for (name, points) in grouped(counts, |t, v| point(t, previous, at, Number::AsInt(v))) {
        metrics.push(sum_metric(&name, "", true, false, points));
    }
    let mut scopes = Vec::new();
    if !metrics.is_empty() {
        scopes.push(ScopeMetrics {
            scope: scope(SCOPE, ""),
            metrics,
            ..Default::default()
        });
    }
    let runtime: Vec<Metric> = OBSERVERS
        .guard()
        .iter()
        .flat_map(|f| f(started, previous, at))
        .collect();
    if !runtime.is_empty() {
        scopes.push(ScopeMetrics {
            scope: scope(RUNTIME_SCOPE, ""),
            metrics: runtime,
            ..Default::default()
        });
    }
    scopes
}

// ---- spans ----

struct Hold {
    spans: Vec<Span>,
    released: bool,
}
struct Active {
    trace: [u8; 16],
    id: [u8; 8],
    span: Mutex<Option<Span>>,
    gin: bool,
    statements: bool,
    hold: Option<Arc<Mutex<Hold>>>,
    task_root: bool,
    idle: AtomicBool,
    failed: AtomicBool,
    panicked: AtomicBool,
    root: Option<Ctx>,
    errors: Mutex<Vec<(String, String)>>,
}
/// A span that is still open: the current request, task or child span.
#[derive(Clone)]
pub struct Ctx(Arc<Active>);

thread_local! {
    static STACK: RefCell<Vec<Ctx>> = const { RefCell::new(Vec::new()) };
}
tokio::task_local! {
    static ASYNC: Ctx;
}

pub fn current() -> Option<Ctx> {
    STACK
        .with(|s| s.borrow().last().cloned())
        .or_else(|| ASYNC.try_with(Ctx::clone).ok())
}
pub struct Entered(());
impl Drop for Entered {
    fn drop(&mut self) {
        super::sql::end_batches();
        STACK.with(|s| s.borrow_mut().pop());
    }
}
pub fn enter(ctx: Ctx) -> Entered {
    STACK.with(|s| s.borrow_mut().push(ctx));
    Entered(())
}
/// Runs `f` with `ctx` as the current span of this thread.
pub fn within<T>(ctx: Option<Ctx>, f: impl FnOnce() -> T) -> T {
    let _entered = ctx.map(enter);
    f()
}
/// Runs a future with `ctx` as its current span, wherever it is polled.
pub async fn scoped<F: Future>(ctx: Option<Ctx>, f: F) -> F::Output {
    match ctx {
        Some(ctx) => ASYNC.scope(ctx, f).await,
        None => f.await,
    }
}
pub static BLOCKING: AtomicI64 = AtomicI64::new(0);
/// tokio::task::spawn_blocking that keeps the caller's current span.
pub fn blocking<T: Send + 'static>(
    f: impl FnOnce() -> T + Send + 'static,
) -> tokio::task::JoinHandle<T> {
    let ctx = current();
    BLOCKING.fetch_add(1, Ordering::Relaxed);
    tokio::task::spawn_blocking(move || {
        struct Done;
        impl Drop for Done {
            fn drop(&mut self) {
                BLOCKING.fetch_sub(1, Ordering::Relaxed);
            }
        }
        let _done = Done;
        within(ctx, f)
    })
}

impl Ctx {
    fn new(
        trace: [u8; 16],
        parent: Option<&Ctx>,
        remote_parent: Option<[u8; 8]>,
        name: &str,
        kind: i32,
        start: u64,
    ) -> Self {
        let id = random::<8>();
        let parent_id = parent
            .map(|p| p.0.id.to_vec())
            .or(remote_parent.map(|p| p.to_vec()));
        let span = Span {
            trace_id: trace.to_vec(),
            span_id: id.to_vec(),
            parent_span_id: parent_id.unwrap_or_default(),
            flags: if remote_parent.is_some() {
                0x301
            } else {
                0x101
            },
            name: name.into(),
            kind,
            start_time_unix_nano: start,
            ..Default::default()
        };
        Ctx(Arc::new(Active {
            trace,
            id,
            span: Mutex::new(Some(span)),
            gin: false,
            statements: parent.is_none_or(|p| p.0.statements),
            hold: parent.and_then(|p| p.0.hold.clone()),
            task_root: false,
            idle: AtomicBool::new(false),
            failed: AtomicBool::new(false),
            panicked: AtomicBool::new(false),
            root: parent.and_then(|p| {
                p.0.root
                    .clone()
                    .or_else(|| (p.0.gin || p.0.task_root).then(|| p.clone()))
            }),
            errors: Mutex::default(),
        }))
    }
    fn is_request(&self) -> bool {
        self.0.gin
    }
    pub fn statements(&self) -> bool {
        self.0.statements
    }
    pub fn parent_of(&self) -> ([u8; 16], [u8; 8]) {
        (self.0.trace, self.0.id)
    }
    /// Go's SetAttributes: a key set again replaces its value.
    pub fn set(&self, attr: KeyValue) {
        if let Some(span) = self.0.span.guard().as_mut() {
            match span.attributes.iter_mut().find(|a| a.key == attr.key) {
                Some(existing) => *existing = attr,
                None => span.attributes.push(attr),
            }
        }
    }
    fn exception(&self, attrs: Vec<KeyValue>, message: &str) {
        self.0.failed.store(true, Ordering::Relaxed);
        if let Some(span) = self.0.span.guard().as_mut() {
            span.events.push(SpanEvent {
                time_unix_nano: now(),
                name: "exception".into(),
                attributes: attrs,
                ..Default::default()
            });
            span.status = Some(Status {
                code: ERROR,
                message: message.into(),
            });
        }
    }
    pub fn end_at(&self, end: u64) {
        let Some(mut span) = self.0.span.guard().take() else {
            return;
        };
        span.end_time_unix_nano = end;
        if self.0.gin {
            deliver(Event::Span(true, span));
        } else if self.0.task_root {
            let held = self.0.hold.as_ref().and_then(|h| {
                Some(h.guard()).map(|mut h| (std::mem::take(&mut h.spans), h.released))
            });
            let (spans, released) = held.unwrap_or_default();
            let failed = span.status.as_ref().is_some_and(|s| s.code == ERROR);
            if self.0.idle.load(Ordering::Relaxed) {
                span.attributes.push(boolean("traceway.task.idle", true));
                if !released && !failed {
                    return;
                }
            }
            for s in spans {
                deliver(Event::Span(false, s));
            }
            deliver(Event::Span(false, span));
        } else {
            hold_or_deliver(self.0.hold.as_ref(), span);
        }
    }
    pub fn end(&self) {
        self.end_at(now())
    }
}
fn hold_or_deliver(hold: Option<&Arc<Mutex<Hold>>>, span: Span) {
    if let Some(hold) = hold
        && let mut h = hold.guard()
        && !h.released
    {
        h.spans.push(span);
        if h.spans.len() >= HELD_SPANS {
            h.released = true;
            for s in std::mem::take(&mut h.spans) {
                deliver(Event::Span(false, s));
            }
        }
        return;
    }
    deliver(Event::Span(false, span));
}
/// Records a finished leaf span (a statement) under `parent`.
pub fn finished(
    parent: &Ctx,
    name: &str,
    kind: i32,
    start: u64,
    end: u64,
    attributes: Vec<KeyValue>,
    status: Option<String>,
) {
    let span = Span {
        trace_id: parent.0.trace.to_vec(),
        span_id: random::<8>().to_vec(),
        parent_span_id: parent.0.id.to_vec(),
        flags: 0x101,
        name: name.into(),
        kind,
        start_time_unix_nano: start,
        end_time_unix_nano: end,
        attributes,
        status: status.map(|message| Status {
            code: ERROR,
            message,
        }),
        ..Default::default()
    };
    hold_or_deliver(parent.0.hold.as_ref(), span);
}

/// An INTERNAL child of the current span that is not made current: for work that awaits,
/// whose thread can change. The caller ends it.
pub fn start_span(name: &str) -> Option<Ctx> {
    current().map(|parent| Ctx::new(parent.0.trace, Some(&parent), None, name, INTERNAL, now()))
}

/// A leaf client call under an extension's current request, or the root of its own trace in
/// background work. It can cross awaits without installing a thread-local guard on the executor.
pub struct ClientSpan(Ctx);

impl ClientSpan {
    pub fn start(name: &str) -> Option<Self> {
        if !enabled() {
            return None;
        }
        let parent = current();
        let trace = parent.as_ref().map_or_else(random::<16>, |p| p.0.trace);
        Some(Self(Ctx::new(
            trace,
            parent.as_ref(),
            None,
            name,
            CLIENT,
            now(),
        )))
    }

    pub fn text(&self, key: &str, value: impl Into<String>) {
        self.0.set(string(key, value));
    }

    pub fn integer(&self, key: &str, value: i64) {
        self.0.set(int(key, value));
    }

    pub fn number(&self, key: &str, value: f64) {
        self.0.set(KeyValue {
            key: key.into(),
            value: any(Any::DoubleValue(value)),
            ..Default::default()
        });
    }

    pub fn error(&self, kind: &str, message: &str) {
        self.text("error.type", kind);
        self.0
            .exception(exception_attrs(kind, message, ""), message);
    }
}

impl Drop for ClientSpan {
    fn drop(&mut self) {
        self.0.end();
    }
}
impl Ctx {
    pub fn set_str(&self, key: &str, value: &str) {
        self.set(string(key, value))
    }
}
/// An INTERNAL child of the current span (Go's traceway.StartSpan), current until dropped.
pub struct SpanGuard(Option<(Ctx, Entered)>);
pub fn span(name: &str) -> SpanGuard {
    SpanGuard(start_span(name).map(|ctx| {
        let entered = enter(ctx.clone());
        (ctx, entered)
    }))
}
impl Drop for SpanGuard {
    fn drop(&mut self) {
        if let Some((ctx, entered)) = self.0.take() {
            drop(entered);
            ctx.end();
        }
    }
}
/// Runs `f` inside a child span with these attributes, as Go's StartSpan / SetAttribute / End.
/// An empty name runs `f` without a span.
pub fn spanned<T>(name: &str, attrs: &[(&str, &str)], f: impl FnOnce() -> T) -> T {
    if name.is_empty() {
        return f();
    }
    let guard = span(name);
    for (k, v) in attrs {
        attr(k, v);
    }
    let out = f();
    drop(guard);
    out
}
/// Go's traceway.SetAttribute on the current span.
pub fn attr(key: &str, value: &str) {
    if let Some(ctx) = current() {
        ctx.set(string(key, value))
    }
}
/// A finished INTERNAL child of the current span with these times (ns).
pub fn record_span(name: &str, start: u64, end: u64) {
    if let Some(parent) = current() {
        finished(&parent, name, INTERNAL, start, end, Vec::new(), None);
    }
}
/// SetAttribute on the request's own span, as Go's handlers do with their *gin.Context.
pub fn request_attr(key: &str, value: &str) {
    if let Some(ctx) = current() {
        let root = if ctx.is_request() {
            Some(ctx)
        } else {
            ctx.0.root.clone().filter(Ctx::is_request)
        };
        if let Some(root) = root {
            root.set(string(key, value))
        }
    }
}

// ---- requests ----

pub struct RequestInfo<'a> {
    pub name: String,
    pub method: &'a str,
    pub route: &'a str,
    pub path: &'a str,
    pub traceparent: Option<&'a str>,
    pub host: &'a str,
    pub peer: std::net::SocketAddr,
    pub client: std::net::IpAddr,
    pub user_agent: &'a str,
    pub version: &'a str,
    pub statements: bool,
}
fn traceparent(value: &str) -> Option<([u8; 16], [u8; 8])> {
    let mut fields = value.trim().split('-');
    let (version, trace, span, flags) = (
        fields.next()?,
        fields.next()?,
        fields.next()?,
        fields.next()?,
    );
    let valid = |id: &str, n: usize| {
        id.len() == n
            && id
                .bytes()
                .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
            && id.bytes().any(|b| b != b'0')
    };
    if version.len() != 2
        || version == "ff"
        || !version.bytes().all(|b| b.is_ascii_hexdigit())
        || !valid(trace, 32)
        || !valid(span, 16)
        || flags.len() != 2
        || u8::from_str_radix(flags, 16).is_err()
        || (version == "00" && fields.next().is_some())
    {
        return None;
    }
    let mut t = [0; 16];
    let mut s = [0; 8];
    hex::decode_to_slice(trace, &mut t).ok()?;
    hex::decode_to_slice(span, &mut s).ok()?;
    Some((t, s))
}
pub fn request(info: RequestInfo) -> Option<Ctx> {
    if !enabled() {
        return None;
    }
    let remote = info.traceparent.and_then(traceparent);
    let trace = remote.map_or_else(random::<16>, |r| r.0);
    let method = info.method;
    let name = info.name.clone();
    let ctx = Ctx::new(trace, None, remote.map(|r| r.1), &name, SERVER, now());
    let mut ctx = ctx;
    if let Some(active) = Arc::get_mut(&mut ctx.0) {
        active.gin = true;
        active.statements = info.statements;
    }
    let standard = matches!(
        method,
        "GET" | "HEAD" | "POST" | "PUT" | "PATCH" | "DELETE" | "CONNECT" | "OPTIONS" | "TRACE"
    );
    let mut attrs = vec![
        string("server.address", service_name()),
        string(
            "http.request.method",
            if standard {
                method.to_owned()
            } else if matches!(
                method.to_ascii_uppercase().as_str(),
                "GET"
                    | "HEAD"
                    | "POST"
                    | "PUT"
                    | "PATCH"
                    | "DELETE"
                    | "CONNECT"
                    | "OPTIONS"
                    | "TRACE"
            ) {
                method.to_ascii_uppercase()
            } else {
                "_OTHER".into()
            },
        ),
        string("url.scheme", "http"),
    ];
    if let Some(port) = info
        .host
        .rsplit_once(':')
        .filter(|(h, _)| !h.ends_with(']') || info.host.starts_with('['))
        .and_then(|(_, p)| p.parse::<u16>().ok())
        .filter(|p| *p != 80 && *p != 0)
    {
        attrs.push(int("server.port", port.into()));
    }
    if !standard {
        attrs.push(string("http.request.method_original", method));
    }
    attrs.push(string(
        "network.peer.address",
        info.peer.ip().to_canonical().to_string(),
    ));
    attrs.push(int("network.peer.port", info.peer.port().into()));
    if !info.user_agent.is_empty() {
        attrs.push(string("user_agent.original", info.user_agent));
    }
    attrs.push(string("client.address", info.client.to_string()));
    attrs.push(string(
        "url.path",
        if info.route.contains(":token") {
            info.route.to_owned()
        } else {
            unescape(info.path).unwrap_or_else(|| info.path.into())
        },
    ));
    attrs.push(string("network.protocol.version", info.version));
    attrs.push(string("http.route", info.route));
    if let Some(span) = ctx.0.span.guard().as_mut() {
        span.attributes = attrs;
    }
    Some(ctx)
}
/// Ends a request span the way otelgin and recordRequestOutcome do.
pub fn respond(ctx: Ctx, status: u16, body_size: Option<u64>, stream: bool) {
    if stream {
        ctx.set(boolean("traceway.is_stream", true));
    }
    // A recovered panic is the request's error already, as in Go's recordRequestOutcome.
    let panicked = ctx.0.panicked.load(Ordering::Relaxed);
    let errors = if status >= 500 && !panicked {
        ctx.0
            .errors
            .guard()
            .last()
            .cloned()
            .into_iter()
            .collect::<Vec<_>>()
    } else {
        Vec::new()
    };
    for (message, frames) in &errors {
        ctx.exception(exception_attrs(STACK_ERROR, message, frames), message);
    }
    if let Some(size) = body_size.filter(|s| *s > 0) {
        ctx.set(int("http.response.body.size", size as i64));
    }
    ctx.set(int("http.response.status_code", status.into()));
    if let Some(span) = ctx.0.span.guard().as_mut() {
        if status >= 500 {
            span.status = Some(Status {
                code: ERROR,
                message: String::new(),
            });
        }
        if let Some((message, _)) = errors.last() {
            span.status = Some(Status {
                code: ERROR,
                message: format!("Error #01: {message}\n"),
            });
            span.attributes.push(string("error.type", STACK_ERROR));
        }
    }
    ctx.end();
}

// ---- tasks ----

/// A background tick (Go's traceway.RunTask).
pub struct Task {
    ctx: Option<Ctx>,
}
impl Task {
    /// SkipTask: the tick found nothing to do, so it is dropped with its spans unless it failed.
    pub fn skip(&self) {
        if let Some(ctx) = &self.ctx {
            ctx.0.idle.store(true, Ordering::Relaxed)
        }
    }
    /// CaptureExceptionContext on the task span.
    pub fn fail(&self, e: impl std::fmt::Debug) {
        let Some(ctx) = &self.ctx else { return };
        let recorded = ctx.0.errors.guard().pop();
        let (message, frames) = recorded.unwrap_or_else(|| {
            let text = format!("{e:?}");
            describe(
                text.strip_prefix('"')
                    .and_then(|t| t.strip_suffix('"'))
                    .unwrap_or(&text),
            )
        });
        ctx.exception(exception_attrs(PLAIN_ERROR, &message, &frames), &message);
    }
    /// Go's SetAttribute on the task span (the runner's browser_run).
    #[allow(dead_code)]
    pub fn set(&self, key: &str, value: &str) {
        if let Some(ctx) = &self.ctx {
            ctx.set(string(key, value))
        }
    }
    // Marks the task from a worker tick's outcome: Ok(false) found nothing to do.
    pub fn outcome<E: std::fmt::Debug>(&self, result: &std::result::Result<bool, E>) {
        match result {
            Ok(false) => self.skip(),
            Err(e) => self.fail(e),
            Ok(true) => {}
        }
    }
}
pub fn task<T>(name: &str, f: impl FnOnce(&Task) -> T) -> T {
    if !enabled() {
        return f(&Task { ctx: None });
    }
    let mut ctx = Ctx::new(random::<16>(), None, None, name, CONSUMER, now());
    if let Some(active) = Arc::get_mut(&mut ctx.0) {
        active.task_root = true;
        active.hold = Some(Arc::new(Mutex::new(Hold {
            spans: Vec::new(),
            released: false,
        })));
    }
    struct End(Ctx);
    impl Drop for End {
        fn drop(&mut self) {
            self.0.end()
        }
    }
    let end = End(ctx.clone());
    let task = Task {
        ctx: Some(ctx.clone()),
    };
    let out = within(Some(ctx), || f(&task));
    drop(end);
    out
}

// ---- exceptions ----

fn exception_attrs(kind: &str, message: &str, frames: &str) -> Vec<KeyValue> {
    let mut attrs = vec![
        string("exception.type", kind),
        string("exception.message", message),
    ];
    if !frames.is_empty() {
        attrs.push(string("exception.stacktrace", frames));
    }
    attrs
}
fn standalone(attrs: Vec<KeyValue>, message: &str) {
    let ctx = Ctx::new(random::<16>(), None, None, "exception", INTERNAL, now());
    ctx.exception(attrs, message);
    ctx.end();
}

// Frames of the code that made the error, as Go's formatFrames writes them. Only this crate's
// own frames are kept: the runtime, the libraries and the error plumbing (internal(), the
// From conversions, this module) would regroup issues whenever they change.
const PLUMBING: [&str; 5] = ["internal", "storage_error", "err", "from", "into"];
// Generic arguments and closure numbers change with unrelated edits, so neither is kept.
fn generic_free(name: &str) -> String {
    let mut out = String::new();
    let mut depth = 0;
    let mut chars = name.chars().peekable();
    while let Some(c) = chars.next() {
        match c {
            '<' => depth += 1,
            '>' => depth -= 1,
            '#' if depth == 0 && out.ends_with("{closure") => {
                while chars.next_if(char::is_ascii_digit).is_some() {}
            }
            _ if depth == 0 => out.push(c),
            _ => {}
        }
    }
    out
}
pub fn frames(bt: &Backtrace) -> String {
    let source = concat!(env!("CARGO_MANIFEST_DIR"), "/src/");
    let text = bt.to_string();
    let mut out = String::new();
    let mut lines = text.lines().peekable();
    while let Some(line) = lines.next() {
        let Some((n, name)) = line.trim_start().split_once(": ") else {
            continue;
        };
        if n.parse::<usize>().is_err() {
            continue;
        }
        let Some(location) = lines
            .peek()
            .and_then(|l| l.trim_start().strip_prefix("at "))
            .map(str::to_owned)
        else {
            continue;
        };
        lines.next();
        let mut parts = location.rsplitn(3, ':');
        let (Some(_), Some(line), Some(file)) = (parts.next(), parts.next(), parts.next()) else {
            continue;
        };
        // std prints a path under the working directory relative to it.
        let file = match file.strip_prefix("./") {
            Some(rest) => std::env::current_dir()
                .map(|d| d.join(rest).to_string_lossy().into_owned())
                .unwrap_or_else(|_| file.to_owned()),
            None => file.to_owned(),
        };
        let Some(relative) = file.strip_prefix(source) else {
            continue;
        };
        let function = generic_free(name.trim());
        let function = function
            .strip_prefix("traceway_rust::")
            .unwrap_or(&function);
        let base = function.rsplit("::").next().unwrap_or(function);
        let plumbing = ["otel.rs", "mod.rs", "sql.rs", "runtime.rs"]
            .iter()
            .any(|f| relative.strip_prefix("monitoring/") == Some(f));
        if plumbing || PLUMBING.contains(&base) {
            continue;
        }
        out.push_str(&format!("{base}()\n    {file}:{line}\n"));
    }
    out
}

/// Called where an internal error is made: its text and frames wait on the current request or
/// task, which reports them if that error ends it (Go's c.AbortWithError, CaptureExceptionContext).
pub fn record_error(message: String) {
    if !enabled() {
        LAST_ERROR.with(|l| l.replace(Some((message, String::new()))));
        return;
    }
    let entry = (message, frames(&Backtrace::force_capture()));
    LAST_ERROR.with(|l| l.replace(Some(entry.clone())));
    if let Some(ctx) = current() {
        let target = ctx.0.root.clone().unwrap_or(ctx);
        {
            let mut errors = target.0.errors.guard();
            errors.push(entry);
        }
    }
}
/// The message with the step it failed in (`error_context`).
pub fn in_context(message: &str) -> String {
    match CONTEXTS.with(|c| c.borrow().last().copied()) {
        Some(prefix) => format!("{prefix}: {message}"),
        None => message.to_owned(),
    }
}
thread_local! {
    static LAST_ERROR: RefCell<Option<(String, String)>> = const { RefCell::new(None) };
    static CONTEXTS: RefCell<Vec<&'static str>> = const { RefCell::new(Vec::new()) };
}
/// Go's `NewStackTraceErrorf("<prefix>: %w", err)` around a handler's step: an internal error
/// made while the guard lives is reported as `<prefix>: <cause>`.
pub struct ErrorContext(());
pub fn error_context(prefix: &'static str) -> ErrorContext {
    CONTEXTS.with(|c| c.borrow_mut().push(prefix));
    ErrorContext(())
}
impl Drop for ErrorContext {
    fn drop(&mut self) {
        CONTEXTS.with(|c| c.borrow_mut().pop());
    }
}
/// The text and frames of an error answered without text (internal() keeps its cause here).
pub fn describe(text: &str) -> (String, String) {
    if text.is_empty()
        && let Some(last) = LAST_ERROR.with(|l| l.borrow().clone())
    {
        return last;
    }
    let frames = if enabled() {
        frames(&Backtrace::force_capture())
    } else {
        String::new()
    };
    (text.to_owned(), frames)
}
/// CaptureExceptionContext of a failed call: `context: <cause>`, with the frames of the cause.
pub fn capture_error(context: &str, text: &str) {
    let (cause, frames) = describe(text);
    let message = if context.is_empty() {
        cause
    } else {
        format!("{context}: {cause}")
    };
    if !enabled() {
        return log_local(&format!("ERROR: {message}"));
    }
    let attrs = exception_attrs(PLAIN_ERROR, &message, &frames);
    match current() {
        Some(ctx) => ctx.exception(attrs, &message),
        None => standalone(attrs, &message),
    }
}
/// Go's CaptureException: a root `exception` span with the frames of the caller.
pub fn capture(e: impl std::fmt::Display) {
    if !enabled() {
        return log_local(&format!("ERROR: {e}"));
    }
    let message = e.to_string();
    standalone(
        exception_attrs(PLAIN_ERROR, &message, &frames(&Backtrace::force_capture())),
        &message,
    );
}
/// Go's CaptureExceptionContext: the exception goes on the current span when there is one.
pub fn capture_ctx(e: impl std::fmt::Display) {
    if !enabled() {
        return log_local(&format!("ERROR: {e}"));
    }
    let message = e.to_string();
    let attrs = exception_attrs(PLAIN_ERROR, &message, &frames(&Backtrace::force_capture()));
    match current() {
        Some(ctx) => ctx.exception(attrs, &message),
        None => standalone(attrs, &message),
    }
}

/// Reports every panic, on the current request or task span when there is one, and still lets
/// the previous hook print it.
pub fn install_panic_hook() {
    let previous = std::panic::take_hook();
    std::panic::set_hook(Box::new(move |info| {
        previous(info);
        if !enabled() {
            return;
        }
        let payload = info.payload();
        let message = payload
            .downcast_ref::<&str>()
            .map(|s| s.to_string())
            .or_else(|| payload.downcast_ref::<String>().cloned())
            .unwrap_or_else(|| "Box<dyn Any>".into());
        let frames = frames(&Backtrace::force_capture());
        let attrs = exception_attrs(PLAIN_ERROR, &message, &frames);
        match current() {
            Some(ctx) => {
                let request = ctx.is_request() || ctx.0.root.as_ref().is_some_and(Ctx::is_request);
                ctx.0.panicked.store(true, Ordering::Relaxed);
                ctx.exception(attrs, &message);
                if request {
                    log(&format!(
                        "ERROR: panic recovered: {PLAIN_ERROR}: {message}\n{frames}"
                    ));
                }
            }
            None => standalone(attrs, &message),
        }
    }));
}

// ---- logs ----

fn severity(msg: &str) -> (i32, &'static str) {
    let upper = msg.get(..7).unwrap_or(msg).to_ascii_uppercase();
    if upper.starts_with("ERROR") || upper.starts_with("FATAL") || upper.starts_with("FAILED") {
        (17, "ERROR")
    } else if upper.starts_with("WARN") {
        (13, "WARN")
    } else {
        (9, "INFO")
    }
}
fn emit(severity: (i32, &str), msg: &str, fields: &[(&str, &str)]) {
    if !enabled() {
        return;
    }
    let at = now();
    let (trace_id, span_id, flags) = match current() {
        Some(ctx) => (ctx.0.trace.to_vec(), ctx.0.id.to_vec(), 1),
        None => (Vec::new(), Vec::new(), 0),
    };
    deliver(Event::Log(LogRecord {
        time_unix_nano: at,
        observed_time_unix_nano: at,
        severity_number: severity.0,
        severity_text: severity.1.into(),
        body: any(Any::StringValue(msg.into())),
        attributes: fields.iter().map(|(k, v)| string(k, *v)).collect(),
        trace_id,
        span_id,
        flags,
        ..Default::default()
    }));
}
fn print(msg: &str) {
    eprintln!(
        "{} [tracewaybackend] {msg}",
        chrono::Local::now().format("%Y/%m/%d %H:%M:%S")
    );
}
/// Go's config.Logf / LogfContext: stderr and an exported record linked to the current span.
pub fn log(msg: &str) {
    print(msg);
    emit(severity(msg), msg, &[]);
}
/// Go's config.LogEvent: the fields become attributes of the exported record.
#[cfg_attr(not(feature = "pgch"), allow(dead_code))]
pub fn log_fields(msg: &str, fields: &[(&str, &str)]) {
    print(msg);
    emit(severity(msg), msg, fields);
}
/// Go's config.LogfLocal: a line carrying a secret is printed and never exported.
pub fn log_local(msg: &str) {
    print(msg);
}
/// The FATAL record exitOnMisconfiguration sends before the process ends.
pub fn fatal(msg: &str) {
    emit((21, "FATAL"), msg, &[]);
}

#[cfg(test)]
#[path = "otel_tests.rs"]
mod tests;
