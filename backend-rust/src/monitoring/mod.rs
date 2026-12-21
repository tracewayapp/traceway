//! Self-monitoring (`MONITORING_TRACEWAY_URL`): what Go's traceway package, its middleware and
//! its monitoring reporters export. `otel` holds the spans, exceptions, logs and metrics,
//! `sql` the statement spans, and this module the reporters.
use super::*;
use std::collections::BTreeMap;
use std::sync::{
    MutexGuard, TryLockError,
    atomic::{AtomicI64, AtomicU64, Ordering},
};

#[cfg(feature = "duckdb")]
pub mod duck;
mod otel;
pub mod sql;
pub use otel::{
    Ctx, SpanGuard, attr, blocking, capture, capture_ctx, capture_error, count, enabled, fatal,
    flush, log, log_local, max, now, record_error, record_span, request_attr, scoped, span,
    spanned, start_span, stop, task,
};
#[cfg(feature = "pgch")]
pub use otel::{Task, log_fields};

pub fn metric(name: &str, value: f64) {
    metric_tags(name, value, &[])
}
pub fn metric_tags(name: &str, value: f64, tags: &[(&str, &str)]) {
    if value.is_finite() {
        otel::gauge(name, value, tags)
    }
}

#[derive(Default)]
pub struct Pool {
    #[cfg_attr(feature = "pgch", allow(dead_code))]
    name: &'static str,
    waits: AtomicU64,
    wait_ns: AtomicU64,
}
pub static MAIN_POOL: Pool = Pool {
    name: "main",
    waits: AtomicU64::new(0),
    wait_ns: AtomicU64::new(0),
};
pub static TELEMETRY_POOL: Pool = Pool {
    name: "telemetry",
    waits: AtomicU64::new(0),
    wait_ns: AtomicU64::new(0),
};
impl Pool {
    // Each database is one connection behind a mutex; a contended lock is a pool wait.
    pub fn lock<'a, T>(&self, m: &'a Mutex<T>) -> Result<MutexGuard<'a, T>> {
        #[cfg(not(feature = "pgch"))]
        sql::namespace(self.name);
        match m.try_lock() {
            Ok(g) => Ok(g),
            Err(TryLockError::WouldBlock) => {
                let started = Instant::now();
                let g = m.lock().map_err(internal)?;
                self.waits.fetch_add(1, Ordering::Relaxed);
                self.wait_ns
                    .fetch_add(started.elapsed().as_nanos() as u64, Ordering::Relaxed);
                Ok(g)
            }
            Err(TryLockError::Poisoned(e)) => Err(internal(e)),
        }
    }
    pub fn stats<T>(&self, m: &Mutex<T>) -> (u64, u64, u64) {
        (
            u64::from(matches!(m.try_lock(), Err(TryLockError::WouldBlock))),
            self.waits.load(Ordering::Relaxed),
            self.wait_ns.load(Ordering::Relaxed) / 1_000_000,
        )
    }
}

// Go's traceway.ParseConnectionString: `<project token>@<instance URL>`, read the way every
// Traceway SDK reads it, plus the /api/otel suffix the backend's own strings were documented with.
fn parse(raw: &str) -> std::result::Result<(String, String), String> {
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
            sdk::doc::go_quote(url)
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

pub struct Reporter {
    auth: String,
}
impl Reporter {
    pub fn start() -> Option<Self> {
        let raw = env::var("MONITORING_TRACEWAY_URL")
            .ok()
            .filter(|s| !s.is_empty())?;
        let (token, base) = match parse(&raw) {
            Ok(parsed) => parsed,
            Err(e) => {
                log(&format!("WARNING: self-monitoring is off: {e}"));
                return None;
            }
        };
        let auth = format!("Bearer {token}");
        let service = otel::start(format!("{base}/api/otel/v1"), auth.clone());
        otel::install_panic_hook();
        runtime::observe();
        log(&format!(
            "Self-monitoring enabled (service name: {service})"
        ));
        Some(Self { auth })
    }

    pub fn request(&self, req: &Request, peer: SocketAddr, client: IpAddr) -> Option<Ctx> {
        let path = req.uri().path();
        let method = req.method().as_str();
        if req
            .headers()
            .get("authorization")
            .is_some_and(|v| v == self.auth.as_str())
            || matches!(path, "/api/otel/v1/opamp" | "/api/runners/poll")
            || (method == "GET" && (path == "/mcp" || path.starts_with("/mcp/")))
        {
            return None;
        }
        let route = if path.starts_with("/api/") {
            format!("/api{}", routes::pattern(method, &path[4..])?)
        } else if matches!(path, "/health" | "/version" | "/mcp" | "/mcp/write")
            || routes::cors(path).is_some()
        {
            path.to_owned()
        } else {
            return None;
        };
        let header = |k: &str| {
            req.headers()
                .get(k)
                .and_then(|v| v.to_str().ok())
                .unwrap_or_default()
        };
        let standard = matches!(
            method,
            "GET" | "HEAD" | "POST" | "PUT" | "PATCH" | "DELETE" | "CONNECT" | "OPTIONS" | "TRACE"
        );
        otel::request(otel::RequestInfo {
            name: format!("{} {route}", if standard { method } else { "HTTP" }),
            method,
            route: &route,
            path,
            traceparent: req
                .headers()
                .get("traceparent")
                .and_then(|v| v.to_str().ok()),
            host: header("host"),
            peer,
            client,
            user_agent: header("user-agent"),
            version: match req.version() {
                axum::http::Version::HTTP_10 => "1.0",
                axum::http::Version::HTTP_2 => "2",
                axum::http::Version::HTTP_3 => "3",
                _ => "1.1",
            },
            statements: !INGEST_ROUTES.contains(&route.as_str()),
        })
    }
    /// The span ends when the body has been sent, with the bytes the handler wrote, as otelgin
    /// ends it after the handler wrote them (an event stream included).
    pub fn record(&self, ctx: Ctx, response: Response) -> Response {
        let stream = response
            .headers()
            .get("content-type")
            .and_then(|v| v.to_str().ok())
            .is_some_and(|v| {
                v.trim()
                    .to_ascii_lowercase()
                    .starts_with("text/event-stream")
            });
        let status = response.status().as_u16();
        let (parts, body) = response.into_parts();
        Response::from_parts(
            parts,
            axum::body::Body::new(Counted {
                inner: body,
                ctx: Some(ctx),
                status,
                stream,
                bytes: 0,
            }),
        )
    }
    // Exports what is buffered and keeps the exporter running.
    pub fn flush(&self, timeout: Duration) {
        flush(timeout)
    }
    pub fn stop(&self, timeout: Duration) {
        stop(timeout)
    }
}

struct Counted {
    inner: axum::body::Body,
    ctx: Option<Ctx>,
    status: u16,
    stream: bool,
    bytes: u64,
}
impl Counted {
    fn finish(&mut self) {
        if let Some(ctx) = self.ctx.take() {
            otel::respond(ctx, self.status, Some(self.bytes), self.stream);
        }
    }
}
impl http_body::Body for Counted {
    type Data = axum::body::Bytes;
    type Error = axum::Error;
    fn poll_frame(
        self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
    ) -> std::task::Poll<Option<std::result::Result<http_body::Frame<Self::Data>, Self::Error>>>
    {
        let this = self.get_mut();
        let polled = std::pin::Pin::new(&mut this.inner).poll_frame(cx);
        match &polled {
            std::task::Poll::Ready(Some(Ok(frame))) => {
                this.bytes += frame.data_ref().map_or(0, |d| d.len() as u64);
            }
            std::task::Poll::Ready(_) => this.finish(),
            std::task::Poll::Pending => {}
        }
        polled
    }
    fn is_end_stream(&self) -> bool {
        self.inner.is_end_stream()
    }
    fn size_hint(&self) -> http_body::SizeHint {
        self.inner.size_hint()
    }
}
impl Drop for Counted {
    fn drop(&mut self) {
        self.finish()
    }
}

pub const INGEST_ROUTES: [&str; 7] = [
    "/api/report",
    "/api/recordings",
    "/api/profiles/ingest",
    "/api/otel/v1/traces",
    "/api/otel/v1/metrics",
    "/api/otel/v1/logs",
    "/api/otel/v1development/profiles",
];

// Go's ingest volume: per-second buckets of the last 30 seconds, reported every 30s.
#[derive(Default, Clone, Copy)]
struct Volume {
    second: i64,
    counts: [i64; 5],
}
static VOLUME: Mutex<[Volume; 30]> = Mutex::new(
    [Volume {
        second: 0,
        counts: [0; 5],
    }; 30],
);
fn add_volume(i: usize, n: i64) {
    let second = Utc::now().timestamp();
    if let Ok(mut v) = VOLUME.lock() {
        let b = &mut v[second.rem_euclid(30) as usize];
        if b.second != second {
            *b = Volume {
                second,
                counts: [0; 5],
            };
        }
        b.counts[i] += n;
    }
}
fn volume() -> [i64; 5] {
    let now = Utc::now().timestamp();
    let mut total = [0; 5];
    if let Ok(v) = VOLUME.lock() {
        for b in v.iter().filter(|b| b.second > now - 30 && b.second <= now) {
            for (t, c) in total.iter_mut().zip(b.counts) {
                *t += c;
            }
        }
    }
    total
}
pub fn logs_received(n: usize) {
    add_volume(0, n as i64);
    count("traceway.ingest.logs.received", n as i64, &[]);
}
pub fn logs_accepted(n: usize) {
    add_volume(1, n as i64);
    count("traceway.ingest.logs.accepted", n as i64, &[]);
}
pub fn logs_dropped(n: usize, saturated: bool) {
    add_volume(2, n as i64);
    add_volume(3, i64::from(saturated));
    count("traceway.ingest.logs.dropped", n as i64, &[]);
}
pub static IN_FLIGHT: AtomicI64 = AtomicI64::new(0);
/// Go's IngestStarted/IngestFinished around an ingest handler.
pub struct Ingesting(());
pub fn ingesting() -> Ingesting {
    IN_FLIGHT.fetch_add(1, Ordering::Relaxed);
    Ingesting(())
}
impl Drop for Ingesting {
    fn drop(&mut self) {
        IN_FLIGHT.fetch_sub(1, Ordering::Relaxed);
    }
}
/// Go's RecordIngestOutcome, for every request to an ingest route.
pub fn ingest_outcome(route: &str, status: u16, elapsed: Duration) {
    if status >= 400 {
        add_volume(4, 1);
    }
    let class = format!("{}xx", status / 100);
    let tags = [("route", route), ("status_class", class.as_str())];
    count("traceway.ingest.requests", 1, &tags);
    max(
        "traceway.ingest.request.duration_ms",
        elapsed.as_micros() as f64 / 1000.,
        &tags,
    );
}
/// Go's RecordIngestBatch.
pub fn ingest_batch(
    signal: &str,
    table: &str,
    convert: Duration,
    insert: Duration,
    size: usize,
    bytes: usize,
) {
    let (convert, insert) = (convert.as_secs_f64() * 1000., insert.as_secs_f64() * 1000.);
    request_attr(
        &format!("ingest.{table}.convert_ms"),
        &format!("{convert:.1}"),
    );
    request_attr(&format!("ingest.{table}.store_ms"), &format!("{insert:.1}"));
    request_attr(&format!("ingest.{table}.rows"), &size.to_string());
    let tags = [("signal", signal), ("table", table)];
    count("traceway.ingest.batches", 1, &tags);
    count("traceway.ingest.rows", size as i64, &tags);
    max("traceway.ingest.batch.convert_ms", convert, &tags);
    max("traceway.ingest.batch.insert_ms", insert, &tags);
    max("traceway.ingest.batch.size", size as f64, &tags);
    max("traceway.ingest.batch.bytes", bytes as f64, &tags);
}

mod runtime;

/// Go's time.Duration.Round(time.Millisecond).String().
pub fn go_millis(d: Duration) -> String {
    let ms = (d.as_nanos() + 500_000) / 1_000_000;
    if ms == 0 {
        return "0s".into();
    }
    if ms < 1000 {
        return format!("{ms}ms");
    }
    let (h, m, rest) = (ms / 3_600_000, ms / 60_000 % 60, ms % 60_000);
    let seconds = format!("{}.{:03}", rest / 1000, rest % 1000);
    let seconds = seconds.trim_end_matches('0').trim_end_matches('.');
    match (h, m) {
        (0, 0) => format!("{seconds}s"),
        (0, m) => format!("{m}m{seconds}s"),
        (h, m) => format!("{h}h{m}m{seconds}s"),
    }
}

fn delta(previous: &mut BTreeMap<&'static str, u64>, key: &'static str, current: u64) -> f64 {
    let before = previous.insert(key, current);
    before.map_or(f64::NAN, |b| {
        current.checked_sub(b).unwrap_or(current) as f64
    })
}
fn number(v: &Value) -> f64 {
    v.as_f64().unwrap_or_default()
}
fn cpu_time() -> Option<Duration> {
    let mut usage = std::mem::MaybeUninit::<libc::rusage>::zeroed();
    // SAFETY: getrusage fills the struct it is handed.
    if unsafe { libc::getrusage(libc::RUSAGE_SELF, usage.as_mut_ptr()) } != 0 {
        return None;
    }
    // SAFETY: initialized by the successful call above.
    let u = unsafe { usage.assume_init() };
    let time = |t: libc::timeval| Duration::new(t.tv_sec as u64, t.tv_usec as u32 * 1000);
    Some(time(u.ru_utime) + time(u.ru_stime))
}
fn rss_bytes() -> Option<u64> {
    let statm = std::fs::read_to_string("/proc/self/statm").ok()?;
    let pages: u64 = statm.split_whitespace().nth(1)?.parse().ok()?;
    // SAFETY: sysconf has no preconditions.
    let page = unsafe { libc::sysconf(libc::_SC_PAGESIZE) };
    Some(pages * u64::try_from(page).ok()?)
}

#[derive(Default)]
struct Baselines {
    totals: BTreeMap<&'static str, u64>,
    client: Option<Value>,
    cpu: Option<(Duration, Instant)>,
    slo_tick: Option<String>,
    #[cfg(feature = "pgch")]
    replicas: BTreeMap<String, ([u64; 4], Instant)>,
}

// The operational gauges Go's monitoring reporters capture, on the same
// intervals: outbox, synthetics, recordings, client metrics and the telemetry
// engine every 10s, the backend and SLO reports every 30s.
pub fn start(app: &Arc<App>) {
    if !enabled() {
        return;
    }
    let weak = Arc::downgrade(app);
    std::thread::spawn(move || {
        let mut b = Baselines::default();
        for tick in 0u64.. {
            let Some(app) = weak.upgrade() else { break };
            #[cfg(feature = "pgch")]
            if tick.is_multiple_of(6) {
                clickhouse(&app, &mut b.replicas);
            }
            report(&app, &mut b, tick);
            drop(app);
            std::thread::sleep(Duration::from_secs(10));
        }
    });
}

#[cfg(feature = "pgch")]
const CLICKHOUSE_TABLES: [&str; 14] = [
    "traces",
    "log_records",
    "metric_points",
    "metric_histograms",
    "spans_v2",
    "exceptions_v2",
    "endpoints_v2",
    "tasks_v2",
    "ai_traces_v2",
    "spans",
    "exception_stack_traces",
    "endpoints",
    "tasks",
    "ai_traces",
];

#[cfg(feature = "pgch")]
fn reportable_disk(name: &str, total: u64) -> bool {
    total != 0 && total != u64::MAX && !name.starts_with("__tmp_internal_")
}

// system.events is local to the replica that answers, so a delta is only
// taken against the same replica's previous reading.
#[cfg(feature = "pgch")]
fn replica_delta(
    replicas: &mut BTreeMap<String, ([u64; 4], Instant)>,
    host: &str,
    current: [u64; 4],
    now: Instant,
) -> Option<[u64; 4]> {
    replicas.retain(|_, (_, read)| now.duration_since(*read) <= Duration::from_secs(3600));
    let (previous, _) = replicas.insert(host.into(), (current, now))?;
    Some(std::array::from_fn(|i| {
        current[i].checked_sub(previous[i]).unwrap_or(current[i])
    }))
}

// Go's ClickHouse reporter, once a minute. Every column is read as text:
// a UInt64 does not survive the JSON number the HTTP interface returns.
#[cfg(feature = "pgch")]
fn clickhouse(app: &App, replicas: &mut BTreeMap<String, ([u64; 4], Instant)>) {
    let Ok(Ok(db)) = app.store().map(|db| db.try_clone()) else {
        return;
    };
    let read = |sql: &str, args: &[&str]| -> Vec<Vec<String>> {
        db.prepare(sql)
            .and_then(|mut q| {
                q.query_map(telemetry::params_from_iter(args), |r| {
                    Ok((0..)
                        .map_while(|i| r.get::<_, String>(i).ok())
                        .collect::<Vec<_>>())
                })?
                .collect()
            })
            .unwrap_or_default()
    };
    let number = |row: &[String], i: usize| row.get(i).and_then(|v| v.parse::<f64>().ok());
    for table in CLICKHOUSE_TABLES {
        let rows = read(
            "SELECT toString(count()), toString(sum(rows)) FROM system.parts WHERE database = currentDatabase() AND table = ? AND active",
            &[table],
        );
        if let Some((Some(parts), Some(count))) = rows.first().map(|r| (number(r, 0), number(r, 1)))
        {
            metric_tags("traceway.ch.parts.active", parts, &[("table", table)]);
            metric_tags("traceway.ch.parts.rows", count, &[("table", table)]);
        }
    }
    for row in read(
        "SELECT table, toString(max(parts)) FROM (SELECT table, partition, count() AS parts FROM system.parts WHERE database = currentDatabase() AND active GROUP BY table, partition) GROUP BY table",
        &[],
    ) {
        if let Some(parts) = number(&row, 1) {
            metric_tags(
                "traceway.ch.parts.max_per_partition",
                parts,
                &[("table", &row[0])],
            );
        }
    }
    if let Some(merges) = read(
        "SELECT toString(count()) FROM system.merges WHERE database = currentDatabase()",
        &[],
    )
    .first()
    .and_then(|r| number(r, 0))
    {
        metric("traceway.ch.merges.running", merges);
    }
    let mut kinds = BTreeMap::from([("insert".to_string(), [0.; 3]), ("read".into(), [0.; 3])]);
    for row in read(
        r"SELECT if(match(query, '(?i)^\\s*insert'), 'insert', 'read') AS kind, toString(count()), toString(max(elapsed)), toString(sum(memory_usage)) FROM system.processes WHERE current_database = currentDatabase() AND query_id != queryID() GROUP BY kind",
        &[],
    ) {
        if let (Some(count), Some(longest), Some(memory)) =
            (number(&row, 1), number(&row, 2), number(&row, 3))
        {
            kinds.insert(row[0].clone(), [count, longest, memory]);
        }
    }
    for (kind, [count, longest, memory]) in &kinds {
        let tags = [("kind", kind.as_str())];
        metric_tags("traceway.ch.queries.running", *count, &tags);
        metric_tags("traceway.ch.queries.longest_sec", *longest, &tags);
        metric_tags("traceway.ch.queries.memory_bytes", *memory, &tags);
    }
    if let Some(row) = read(
        "SELECT hostName() AS host, toString(sumIf(value, event = 'InsertedRows')), toString(sumIf(value, event = 'FailedInsertQuery')), toString(sumIf(value, event = 'DelayedInserts')), toString(sumIf(value, event = 'RejectedInserts')) FROM system.events GROUP BY host",
        &[],
    )
    .first()
        && let Ok(current) = row[1..]
            .iter()
            .map(|v| v.parse::<u64>())
            .collect::<std::result::Result<Vec<_>, _>>()
        && let Ok(current) = <[u64; 4]>::try_from(current)
        && let Some(delta) = replica_delta(replicas, &row[0], current, Instant::now())
    {
        for (name, value) in [
            "traceway.ch.inserted_rows.delta",
            "traceway.ch.failed_inserts.delta",
            "traceway.ch.delayed_inserts.delta",
            "traceway.ch.rejected_inserts.delta",
        ]
        .into_iter()
        .zip(delta)
        {
            metric(name, value as f64);
        }
    }
    for row in read(
        "SELECT hostName(), name, toString(free_space), toString(total_space) FROM system.disks",
        &[],
    ) {
        let (Some(Ok(free)), Some(Ok(total))) = (
            row.get(2).map(|v| v.parse::<u64>()),
            row.get(3).map(|v| v.parse::<u64>()),
        ) else {
            continue;
        };
        if !reportable_disk(&row[1], total) {
            continue;
        }
        let tags = [("disk", row[1].as_str()), ("replica", row[0].as_str())];
        metric_tags("traceway.ch.disk.free_bytes", free as f64, &tags);
        metric_tags("traceway.ch.disk.total_bytes", total as f64, &tags);
        metric_tags(
            "traceway.ch.disk.used_pcnt",
            total.wrapping_sub(free) as f64 / total as f64 * 100.,
            &tags,
        );
    }
    if let Some(tracking) = read(
        "SELECT toString(sum(value)) FROM system.metrics WHERE metric = 'MemoryTracking'",
        &[],
    )
    .first()
    .and_then(|r| number(r, 0))
    {
        metric("traceway.ch.memory.tracking_bytes", tracking);
    }
    if let Some(available) = read(
        "SELECT toString(sum(value)) FROM system.asynchronous_metrics WHERE metric = 'OSMemoryAvailable'",
        &[],
    )
    .first()
    .and_then(|r| number(r, 0))
        && available > 0.
    {
        metric("traceway.ch.memory.os_available_bytes", available);
    }
}

fn emit_delta(b: &mut Baselines, name: &'static str, current: u64) {
    let d = delta(&mut b.totals, name, current);
    if d.is_finite() {
        metric(name, d)
    }
}

fn report(app: &App, b: &mut Baselines, tick: u64) {
    let Ok((_, health)) = overview::health_snapshot(app) else {
        return;
    };
    let outbox = &health["outbox"];
    metric("traceway.outbox.pending", number(&outbox["pending"]));
    metric("traceway.outbox.sending", number(&outbox["sending"]));
    metric(
        "traceway.outbox.oldest_pending_sec",
        number(&outbox["oldestPendingAgeSec"]),
    );
    metric("traceway.outbox.failed_rows", number(&outbox["failedRows"]));
    emit_delta(
        b,
        "traceway.outbox.sent.delta",
        number(&outbox["sentTotal"]) as u64,
    );
    emit_delta(
        b,
        "traceway.outbox.terminal_failures.delta",
        number(&outbox["terminalFailuresTotal"]) as u64,
    );
    let synthetics = &health["synthetics"];
    for (name, key) in [
        ("traceway.synthetics.queued", "queuedRuns"),
        ("traceway.synthetics.claimed", "claimedRuns"),
        (
            "traceway.synthetics.oldest_queued_sec",
            "oldestQueuedAgeSec",
        ),
        ("traceway.synthetics.checks_down", "checksDown"),
        ("traceway.synthetics.runners_online", "runnersOnline"),
    ] {
        metric(name, number(&synthetics[key]))
    }
    emit_delta(
        b,
        "traceway.synthetics.executed.delta",
        number(&synthetics["executedTotal"]) as u64,
    );
    emit_delta(
        b,
        "traceway.synthetics.missed.delta",
        number(&synthetics["missedTotal"]) as u64,
    );
    let (depth, in_flight, uploaded, dropped, failed) = app.recordings.stats();
    metric("traceway.recordings.queue_depth", depth as f64);
    metric("traceway.recordings.in_flight", in_flight as f64);
    for (name, total) in [
        ("traceway.recordings.uploaded.delta", uploaded),
        ("traceway.recordings.dropped.delta", dropped),
        ("traceway.recordings.failed.delta", failed),
    ] {
        let d = delta(&mut b.totals, name, total);
        metric(name, if d.is_finite() { d } else { total as f64 })
    }
    let client = &health["clientMetrics"];
    if let Some(previous) = &b.client {
        for (name, key) in [
            ("traceway.client_metrics.requests.delta", "requests"),
            ("traceway.client_metrics.observations.delta", "observations"),
            (
                "traceway.client_metrics.folded_dimensions.delta",
                "foldedDimensions",
            ),
        ] {
            let (p, c) = (number(&previous[key]), number(&client[key]));
            metric(name, if c < p { c } else { c - p })
        }
        metric("traceway.client_metrics.cells", number(&client["cells"]));
        metric(
            "traceway.client_metrics.flush_ms",
            number(&client["lastFlushMs"]),
        );
        metric(
            "traceway.client_metrics.flush_rows",
            number(&client["lastFlushRows"]),
        );
        if let Some(dropped) = client["dropped"].as_object() {
            for (reason, total) in dropped {
                let (p, c) = (number(&previous["dropped"][reason]), number(total));
                let d = if c < p { c } else { c - p };
                if d > 0. {
                    metric_tags(
                        "traceway.client_metrics.dropped.delta",
                        d,
                        &[("reason", reason)],
                    )
                }
            }
        }
    }
    b.client = Some(client.clone());
    #[cfg(feature = "duckdb")]
    {
        let engine = &health["engine"];
        emit_delta(b, "traceway.duckdb.rows_dropped.delta", 0);
        emit_delta(
            b,
            "traceway.duckdb.insert_failures.delta",
            number(&health["insertFailures"]) as u64,
        );
        emit_delta(
            b,
            "traceway.duckdb.read_pool.wait_count.delta",
            number(&engine["readPoolWaitCount"]) as u64,
        );
        emit_delta(
            b,
            "traceway.duckdb.read_pool.wait_ms.delta",
            number(&engine["readPoolWaitMs"]) as u64,
        );
        let mb = |key: &str| number(&engine[key]) / 1024. / 1024.;
        metric("traceway.duckdb.db_size_mb", mb("dbSizeBytes"));
        metric("traceway.duckdb.wal_size_mb", mb("walSizeBytes"));
        metric("traceway.duckdb.memory_used_mb", mb("memoryUsedBytes"));
        metric(
            "traceway.duckdb.read_pool.in_use",
            number(&engine["readPoolInUse"]),
        );
    }
    if !tick.is_multiple_of(3) {
        return;
    }
    let [received, accepted, dropped, saturated, failures] = volume();
    metric("traceway.ingest.logs.received_30s", received as f64);
    metric("traceway.ingest.logs.accepted_30s", accepted as f64);
    metric("traceway.ingest.logs.dropped_30s", dropped as f64);
    metric(
        "traceway.ingest.logs.limiter_saturated_30s",
        saturated as f64,
    );
    metric("traceway.ingest.failures_30s", failures as f64);
    metric(
        "traceway.ingest.in_flight",
        IN_FLIGHT.load(Ordering::Relaxed) as f64,
    );
    if let Some((entries, bytes, parse_ms, counts)) = symbols::cache_stats() {
        metric("traceway.sourcemap.entries", entries as f64);
        metric("traceway.sourcemap.bytes", bytes as f64);
        metric("traceway.sourcemap.parse_ms", parse_ms);
        for (name, total) in [
            "traceway.sourcemap.hits.delta",
            "traceway.sourcemap.misses.delta",
            "traceway.sourcemap.evictions.delta",
            "traceway.sourcemap.load_failures.delta",
            "traceway.sourcemap.not_found.delta",
        ]
        .into_iter()
        .zip(counts)
        {
            emit_delta(b, name, total);
        }
    }
    emit_delta(
        b,
        "traceway.ingest.admission_rejected.delta",
        number(&health["ingestRejected"]) as u64,
    );
    emit_delta(
        b,
        "traceway.storage.rows_dropped.delta",
        number(&health["droppedRowsTotal"]) as u64,
    );
    if let Some(rss) = rss_bytes() {
        metric("traceway.proc.rss_mb", rss as f64 / 1024. / 1024.)
    }
    if let Some(cpu) = cpu_time() {
        let now = Instant::now();
        if let Some((before, at)) = b.cpu
            && cpu >= before
            && now > at
        {
            let cores = std::thread::available_parallelism().map_or(1, usize::from) as f64;
            metric(
                "traceway.proc.cpu_pcnt",
                (cpu - before).as_secs_f64() / (now - at).as_secs_f64() / cores * 100.,
            )
        }
        b.cpu = Some((cpu, now));
    }
    for (pool, (busy, waits, wait_ms), keys) in [
        (
            "main",
            MAIN_POOL.stats(&app.main),
            ["main.wait_count", "main.wait_ms"],
        ),
        (
            "telemetry",
            TELEMETRY_POOL.stats(&app.telemetry),
            ["telemetry.wait_count", "telemetry.wait_ms"],
        ),
    ] {
        let tags = [("pool", pool)];
        metric_tags("traceway.db.pool.open", 1., &tags);
        metric_tags("traceway.db.pool.in_use", busy as f64, &tags);
        metric_tags("traceway.db.pool.idle", 1. - busy as f64, &tags);
        metric_tags("traceway.db.pool.max_open", 1., &tags);
        for (key, name, total) in [
            (keys[0], "traceway.db.pool.wait_count.delta", waits),
            (keys[1], "traceway.db.pool.wait_ms.delta", wait_ms),
        ] {
            let d = delta(&mut b.totals, key, total);
            if d.is_finite() {
                metric_tags(name, d, &tags)
            }
        }
    }
    let slo = &health["slo"];
    let freshness = &slo["freshness"];
    for (name, key) in [
        ("traceway.slo.enabled", "enabled"),
        ("traceway.slo.stale", "stale"),
        ("traceway.slo.max_staleness_sec", "maxStalenessSec"),
        ("traceway.slo.backfill_pending", "backfillPending"),
    ] {
        metric(name, number(&freshness[key]))
    }
    metric(
        "traceway.slo.tick.running_sec",
        number(&slo["runningForSec"]),
    );
    metric("traceway.slo.shards_owned", number(&slo["ownedShards"]));
    metric("traceway.slo.instances", number(&slo["instances"]));
    if let Some(last) = slo["lastTick"].as_object()
        && let Some(at) = last.get("at").and_then(Value::as_str)
        && b.slo_tick.as_deref() != Some(at)
    {
        for (name, key) in [
            ("traceway.slo.tick.duration_ms", "durationMs"),
            ("traceway.slo.tick.compute_ms", "computeMs"),
            ("traceway.slo.tick.store_ms", "storeMs"),
            ("traceway.slo.tick.snapshot_ms", "snapshotMs"),
            ("traceway.slo.tick.slos", "slos"),
            ("traceway.slo.tick.buckets", "buckets"),
            ("traceway.slo.tick.full_snapshots", "fullSnapshots"),
        ] {
            metric(name, number(&last[key]))
        }
        if let Some(slowest) = last.get("slowest").and_then(Value::as_object) {
            metric_tags(
                "traceway.slo.tick.slowest_ms",
                number(&slowest["durationMs"]),
                &[("kind", slowest["kind"].as_str().unwrap_or_default())],
            );
        }
        b.slo_tick = Some(at.to_owned());
    }
    for (name, key) in [
        ("traceway.slo.computed.delta", "computedTotal"),
        ("traceway.slo.errors.delta", "errorsTotal"),
        ("traceway.slo.timeouts.delta", "timeoutsTotal"),
    ] {
        emit_delta(b, name, number(&slo[key]) as u64)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn deltas_start_after_the_first_report_and_survive_resets() {
        let mut totals = BTreeMap::new();
        assert!(delta(&mut totals, "x", 5).is_nan());
        assert_eq!(delta(&mut totals, "x", 8), 3.);
        assert_eq!(delta(&mut totals, "x", 2), 2.);
    }

    #[test]
    fn durations_print_like_go() {
        for (ms, text) in [
            (0, "0s"),
            (1, "1ms"),
            (999, "999ms"),
            (1500, "1.5s"),
            (15_000, "15s"),
            (61_250, "1m1.25s"),
            (3_600_000, "1h0m0s"),
            (86_400_000, "24h0m0s"),
        ] {
            assert_eq!(go_millis(Duration::from_millis(ms)), text);
        }
    }

    #[test]
    fn connection_strings_parse_like_go() {
        let ok = |s: &str| {
            parse(s)
                .map(|(t, b)| format!("{t} {b}"))
                .unwrap_or_else(|e| e)
        };
        assert_eq!(
            ok("tok@localhost:8082/api/report"),
            "tok http://localhost:8082"
        );
        assert_eq!(
            ok(" tok @ example.com/api/otel/?x=1#y "),
            "tok https://example.com"
        );
        assert_eq!(ok("tok@10.0.2.2:80/sub/api"), "tok http://10.0.2.2:80/sub");
        assert_eq!(ok("tok@https://api/"), "tok https://api");
        assert_eq!(ok("tok@[::1]:9/x/"), "tok http://[::1]:9/x");
        assert_eq!(
            ok("@host"),
            "self-monitoring connection string must look like <project token>@<instance URL>"
        );
        assert_eq!(
            ok("tok@ftp://host"),
            "self-monitoring connection string has an invalid instance URL \"ftp://host\""
        );
    }

    #[test]
    fn process_readings_are_available() {
        assert!(rss_bytes().is_some_and(|n| n > 0));
        assert!(cpu_time().is_some());
    }

    #[test]
    fn a_contended_lock_counts_one_wait() {
        let pool = Pool::default();
        let m = Arc::new(Mutex::new(()));
        let held = m.lock().unwrap();
        let other = m.clone();
        let pool = Arc::new(pool);
        let waiting = pool.clone();
        let t = std::thread::spawn(move || drop(waiting.lock(&other).unwrap()));
        std::thread::sleep(Duration::from_millis(30));
        assert_eq!(pool.stats(&*m).0, 1);
        drop(held);
        t.join().unwrap();
        let (busy, waits, ms) = pool.stats(&*m);
        assert_eq!((busy, waits), (0, 1));
        assert!(ms >= 20);
        drop(pool.lock(&*m).unwrap());
        assert_eq!(pool.stats(&*m).1, 1);
    }
    #[cfg(feature = "pgch")]
    #[test]
    fn disks_without_a_capacity_are_not_reported() {
        assert!(reportable_disk("default", 1 << 30));
        assert!(!reportable_disk("default", 0));
        assert!(!reportable_disk("s3", u64::MAX));
        assert!(!reportable_disk(
            "__tmp_internal_324081342946782869538999598488311137423",
            1
        ));
    }
    #[cfg(feature = "pgch")]
    #[test]
    fn insert_counters_are_compared_per_replica() {
        let mut replicas = BTreeMap::new();
        let start = Instant::now();
        assert_eq!(
            replica_delta(&mut replicas, "a", [10, 1, 0, 0], start),
            None
        );
        assert_eq!(
            replica_delta(&mut replicas, "b", [500, 0, 0, 0], start),
            None
        );
        assert_eq!(
            replica_delta(&mut replicas, "a", [25, 1, 2, 0], start),
            Some([15, 0, 2, 0])
        );
        assert_eq!(
            replica_delta(&mut replicas, "a", [5, 1, 2, 0], start),
            Some([5, 0, 0, 0])
        );
        let later = start + Duration::from_secs(3601);
        assert_eq!(
            replica_delta(&mut replicas, "b", [700, 0, 0, 0], later),
            None
        );
        assert_eq!(replicas.len(), 1);
    }
}
