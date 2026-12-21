use super::*;
use std::cell::{Cell, RefCell};
use std::collections::BTreeMap;
use std::sync::{
    MutexGuard, OnceLock, TryLockError,
    atomic::{AtomicU64, Ordering},
    mpsc::{self, Receiver, SyncSender},
};

static SINK: OnceLock<SyncSender<Event>> = OnceLock::new();
type Series = (String, Vec<(String, String)>);
static GAUGES: Mutex<BTreeMap<Series, f64>> = Mutex::new(BTreeMap::new());

pub fn metric(name: &str, value: f64) {
    metric_tags(name, value, &[])
}
pub fn metric_tags(name: &str, value: f64, tags: &[(&str, &str)]) {
    if SINK.get().is_none() || !value.is_finite() {
        return;
    }
    let mut tags: Vec<_> = tags
        .iter()
        .map(|(k, v)| (k.to_string(), v.to_string()))
        .collect();
    tags.sort();
    crate::unwind::Lock::guard(&GAUGES).insert((name.into(), tags), value);
}
fn take_gauges() -> Vec<Value> {
    let gauges = std::mem::take(&mut *crate::unwind::Lock::guard(&GAUGES));
    let mut grouped = BTreeMap::<String, Vec<Value>>::new();
    let at = nanos().to_string();
    for ((name, tags), value) in gauges {
        grouped
            .entry(name)
            .or_default()
            .push(json!({"timeUnixNano":at,"asDouble":value,
            "attributes":tags.iter().map(|(k,v)|attribute(k,v)).collect::<Vec<_>>()}));
    }
    grouped
        .into_iter()
        .map(|(name, points)| json!({"name":name,"gauge":{"dataPoints":points}}))
        .collect()
}

#[derive(Default)]
pub struct Task {
    idle: Cell<bool>,
    failure: RefCell<Option<String>>,
}
impl Task {
    pub fn skip(&self) {
        self.idle.set(true)
    }
    pub fn fail(&self, e: impl std::fmt::Debug) {
        self.failure.replace(Some(format!("{e:?}")));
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
// A background tick reported like Go's traceway.RunTask: a CONSUMER root span,
// dropped when the tick was skipped and did not fail.
pub fn task<T>(name: &'static str, f: impl FnOnce(&Task) -> T) -> T {
    let task = Task::default();
    let Some(sink) = SINK.get() else {
        return f(&task);
    };
    let start = nanos();
    let out = f(&task);
    let failure = task.failure.take();
    if task.idle.get() && failure.is_none() {
        return out;
    }
    let _ = sink.try_send(Event::Task(name, start, nanos(), failure));
    out
}

#[derive(Default)]
pub struct Pool {
    waits: AtomicU64,
    wait_ns: AtomicU64,
}
pub static MAIN_POOL: Pool = Pool {
    waits: AtomicU64::new(0),
    wait_ns: AtomicU64::new(0),
};
pub static TELEMETRY_POOL: Pool = Pool {
    waits: AtomicU64::new(0),
    wait_ns: AtomicU64::new(0),
};
impl Pool {
    // Each database is one connection behind a mutex; a contended lock is a pool wait.
    pub fn lock<'a, T: crate::unwind::Reset>(&self, m: &'a Mutex<T>) -> Result<MutexGuard<'a, T>> {
        if let Err(TryLockError::WouldBlock) = m.try_lock() {
            let started = Instant::now();
            let g = crate::unwind::connection(m);
            self.waits.fetch_add(1, Ordering::Relaxed);
            self.wait_ns
                .fetch_add(started.elapsed().as_nanos() as u64, Ordering::Relaxed);
            return Ok(g);
        }
        Ok(crate::unwind::connection(m))
    }
    pub fn stats<T>(&self, m: &Mutex<T>) -> (u64, u64, u64) {
        (
            u64::from(matches!(m.try_lock(), Err(TryLockError::WouldBlock))),
            self.waits.load(Ordering::Relaxed),
            self.wait_ns.load(Ordering::Relaxed) / 1_000_000,
        )
    }
}

pub struct Reporter {
    auth: String,
    tx: SyncSender<Event>,
    received: Arc<AtomicU64>,
    accepted: Arc<AtomicU64>,
    pub dropped: Arc<AtomicU64>,
}
enum Event {
    Request(RequestSpan, u16, bool),
    Task(&'static str, i64, i64, Option<String>),
    Stop(std::sync::mpsc::Sender<()>),
    Flush(std::sync::mpsc::Sender<()>),
}
pub struct RequestSpan {
    name: String,
    method: String,
    trace: String,
    parent: String,
    start: i64,
    end: i64,
}
fn nanos() -> i64 {
    Utc::now().timestamp_nanos_opt().unwrap_or_default()
}
fn attribute(key: &str, value: &str) -> Value {
    json!({"key":key,"value":{"stringValue":value}})
}
fn parse(raw: &str) -> Option<(String, String)> {
    let (token, base) = raw.trim().split_once('@')?;
    let token = token.trim();
    if token.is_empty() {
        return None;
    }
    let mut base = base
        .trim()
        .split(['?', '#'])
        .next()?
        .trim_end_matches('/')
        .to_owned();
    if !base.contains("://") {
        let local = base.starts_with("[::1]")
            || matches!(
                base.split([':', '/']).next()?,
                "127.0.0.1" | "localhost" | "0.0.0.0"
            );
        base = format!("{}://{base}", if local { "http" } else { "https" });
    }
    let url = url::Url::parse(&base).ok()?;
    if !matches!(url.scheme(), "http" | "https")
        || !url.has_host()
        || !url.username().is_empty()
        || url.password().is_some()
    {
        return None;
    }
    for suffix in ["/api/report", "/api/otel", "/api"] {
        if url.path().ends_with(suffix) {
            base.truncate(base.len() - suffix.len());
            break;
        }
    }
    Some((
        format!("Bearer {token}"),
        format!("{}/api/otel/v1", base.trim_end_matches('/')),
    ))
}

impl Reporter {
    pub fn start() -> Option<Self> {
        let raw = env::var("MONITORING_TRACEWAY_URL").ok()?;
        let Some((auth, base)) = parse(&raw) else {
            if !raw.is_empty() {
                eprintln!("WARNING: invalid self-monitoring connection string")
            }
            return None;
        };
        let (tx, rx) = mpsc::sync_channel(2048);
        let received = Arc::new(AtomicU64::default());
        let dropped = Arc::new(AtomicU64::default());
        let accepted = Arc::new(AtomicU64::default());
        let _ = SINK.set(tx.clone());
        let reporter = Self {
            auth: auth.clone(),
            received: received.clone(),
            accepted: accepted.clone(),
            dropped: dropped.clone(),
            tx,
        };
        std::thread::spawn(move || {
            let run = || export(&base, &auth, &rx, &received, &accepted, &dropped);
            loop {
                match crate::unwind::tick(run) {
                    Some(Err(e)) => break eprintln!("self-monitoring exporter stopped: {e}"),
                    Some(Ok(())) => break,
                    None => {}
                }
            }
        });
        Some(reporter)
    }

    pub fn request(&self, req: &Request) -> Option<RequestSpan> {
        let path = req.uri().path();
        let method = req.method().as_str();
        if req
            .headers()
            .get("authorization")
            .is_some_and(|v| v == self.auth.as_str())
            || matches!(path, "/api/otel/v1/opamp" | "/api/runners/poll")
            || (method == "GET" && path.starts_with("/mcp"))
        {
            return None;
        }
        let name = if path.starts_with("/api/") {
            format!("/api{}", routes::pattern(method, &path[4..])?)
        } else if matches!(path, "/health" | "/version" | "/mcp" | "/mcp/write")
            || routes::cors(path).is_some()
        {
            path.to_owned()
        } else {
            return None;
        };
        let incoming = req
            .headers()
            .get("traceparent")
            .and_then(|v| v.to_str().ok())
            .and_then(|s| {
                let mut fields = s.split('-');
                let valid = |id: &str, n: usize| {
                    id.len() == n
                        && id.bytes().all(|b| b.is_ascii_hexdigit())
                        && id.bytes().any(|b| b != b'0')
                };
                let (version, trace, span, flags) = (
                    fields.next()?,
                    fields.next()?,
                    fields.next()?,
                    fields.next()?,
                );
                (version == "00"
                    && valid(trace, 32)
                    && valid(span, 16)
                    && flags.len() == 2
                    && u8::from_str_radix(flags, 16).is_ok()
                    && fields.next().is_none())
                .then(|| (trace.to_ascii_lowercase(), span.to_ascii_lowercase()))
            });
        let (trace, parent) =
            incoming.unwrap_or_else(|| (Uuid::new_v4().simple().to_string(), String::new()));
        Some(RequestSpan {
            name,
            method: method.into(),
            trace,
            parent,
            start: nanos(),
            end: 0,
        })
    }
    pub fn record(&self, mut span: RequestSpan, response: &Response) {
        span.end = nanos();
        let stream = response
            .headers()
            .get("content-type")
            .is_some_and(|v| v.as_bytes().starts_with(b"text/event-stream"));
        let _ = self
            .tx
            .try_send(Event::Request(span, response.status().as_u16(), stream));
    }
    pub fn logs(&self, n: u64, accepted: bool) {
        if accepted {
            &self.accepted
        } else {
            &self.received
        }
        .fetch_add(n, Ordering::Relaxed);
    }
    // Exports what is buffered and keeps the exporter running.
    pub fn flush(&self, timeout: Duration) {
        self.signal(Event::Flush, timeout)
    }
    pub fn stop(&self, timeout: Duration) {
        self.signal(Event::Stop, timeout)
    }
    fn signal(&self, event: fn(mpsc::Sender<()>) -> Event, timeout: Duration) {
        let (tx, rx) = mpsc::channel();
        let until = Instant::now() + timeout;
        let mut event = event(tx);
        loop {
            match self.tx.try_send(event) {
                Ok(()) => {
                    let _ = rx.recv_timeout(until.saturating_duration_since(Instant::now()));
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
}
fn resource() -> Value {
    let mut attrs = BTreeMap::<String, String>::new();
    if let Ok(raw) = env::var("OTEL_RESOURCE_ATTRIBUTES") {
        for pair in raw.split(',') {
            if let Some((k, v)) = pair.split_once('=')
                && !k.trim().is_empty()
            {
                attrs.insert(k.trim().to_string(), v.trim().to_string());
            }
        }
    }
    if let Ok(s) = env::var("OTEL_SERVICE_NAME")
        && !s.is_empty()
    {
        attrs.insert("service.name".into(), s);
    }
    attrs.entry("service.name".into()).or_insert_with(|| {
        std::fs::read_to_string("/etc/hostname")
            .ok()
            .and_then(|s| s.trim().split('.').next().map(str::to_owned))
            .unwrap_or_else(|| "traceway".into())
    });
    json!({"attributes":attrs.iter().map(|(k,v)|attribute(k,v)).collect::<Vec<_>>()})
}
fn export(
    base: &str,
    auth: &str,
    rx: &Receiver<Event>,
    received: &AtomicU64,
    accepted: &AtomicU64,
    dropped: &AtomicU64,
) -> anyhow::Result<()> {
    let client = reqwest::blocking::Client::builder()
        .redirect(reqwest::redirect::Policy::none())
        .timeout(Duration::from_secs(3))
        .build()?;
    let send = |kind: &str, payload: Value| {
        let result = client
            .post(format!("{base}/{kind}"))
            .header("Authorization", auth)
            .header("Content-Type", "application/json")
            .body(payload.to_string())
            .send();
        if !result.is_ok_and(|r| r.status().is_success()) {
            eprintln!("self-monitoring {kind} export failed")
        }
    };
    let resource = resource();
    let scope = json!({"name":"traceway.backend"});
    let mut spans = Vec::new();
    let mut logs = vec![
        json!({"timeUnixNano":nanos().to_string(),"severityNumber":9,"severityText":"INFO","body":{"stringValue":"Self-monitoring enabled"}}),
    ];
    let interval = Duration::from_secs(5);
    let mut tick = Instant::now() + interval;
    loop {
        let stop = match rx.recv_timeout(tick.saturating_duration_since(Instant::now())) {
            Ok(Event::Request(s, code, stream)) => {
                let mut attrs = vec![
                    attribute("http.request.method", &s.method),
                    attribute("http.route", &s.name),
                    attribute("url.path", &s.name),
                    json!({"key":"http.response.status_code","value":{"intValue":code.to_string()}}),
                ];
                if stream {
                    attrs.push(attribute("traceway.is_stream", "true"))
                }
                spans.push(json!({"traceId":s.trace,"spanId":&Uuid::new_v4().simple().to_string()[..16],"parentSpanId":s.parent,
                    "name":format!("{} {}",s.method,s.name),"kind":2,"startTimeUnixNano":s.start.to_string(),
                    "endTimeUnixNano":s.end.to_string(),"attributes":attrs,"status":{"code":if code>=500{2}else{0}}}));
                if spans.len() < 512 && Instant::now() < tick {
                    continue;
                }
                None
            }
            Ok(Event::Task(name, start, end, failure)) => {
                let mut span = json!({"traceId":Uuid::new_v4().simple().to_string(),"spanId":&Uuid::new_v4().simple().to_string()[..16],
                    "name":name,"kind":5,"startTimeUnixNano":start.to_string(),"endTimeUnixNano":end.to_string(),"status":{"code":0}});
                if let Some(message) = failure {
                    span["status"] = json!({"code":2,"message":message});
                    span["events"] = json!([{"name":"exception","timeUnixNano":end.to_string(),"attributes":[
                        attribute("exception.type","error"),attribute("exception.message",&message)]}]);
                }
                spans.push(span);
                if spans.len() < 512 && Instant::now() < tick {
                    continue;
                }
                None
            }
            Ok(Event::Stop(done)) => Some((done, true)),
            Ok(Event::Flush(done)) => Some((done, false)),
            Err(mpsc::RecvTimeoutError::Disconnected) => break,
            Err(mpsc::RecvTimeoutError::Timeout) => None,
        };
        if !spans.is_empty() {
            send(
                "traces",
                json!({"resourceSpans":[{"resource":resource,"scopeSpans":[{"scope":scope,"spans":spans}]}]}),
            );
            spans.clear();
        }
        if !logs.is_empty() {
            send(
                "logs",
                json!({"resourceLogs":[{"resource":resource,"scopeLogs":[{"scope":scope,"logRecords":logs}]}]}),
            );
            logs.clear();
        }
        if stop.is_some() || Instant::now() >= tick {
            let mut metrics = take_gauges();
            for (name, counter) in [
                ("traceway.ingest.logs.received", &received),
                ("traceway.ingest.logs.accepted", &accepted),
                ("traceway.ingest.logs.dropped", &dropped),
            ] {
                let n = counter.swap(0, Ordering::Relaxed);
                if n > 0 {
                    metrics.push(json!({"name":name,"sum":{"aggregationTemporality":1,"isMonotonic":true,"dataPoints":[{"timeUnixNano":nanos().to_string(),"asInt":n.to_string()}]}}))
                }
            }
            if !metrics.is_empty() {
                send(
                    "metrics",
                    json!({"resourceMetrics":[{"resource":resource,"scopeMetrics":[{"scope":scope,"metrics":metrics}]}]}),
                );
            }
            tick = Instant::now() + interval;
        }
        if let Some((done, last)) = stop {
            let _ = done.send(());
            if last {
                break;
            }
        }
    }
    Ok(())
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
    if SINK.get().is_none() {
        return;
    }
    let weak = Arc::downgrade(app);
    std::thread::spawn(move || {
        let mut b = Baselines::default();
        for tick in 0u64.. {
            let Some(app) = weak.upgrade() else { break };
            crate::unwind::tick(|| {
                #[cfg(feature = "pgch")]
                if tick.is_multiple_of(6) {
                    clickhouse(&app, &mut b.replicas);
                }
                report(&app, &mut b, tick)
            });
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
        metric("traceway.slo.tick.duration_ms", number(&last["durationMs"]));
        metric("traceway.slo.tick.slos", number(&last["slos"]));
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
    fn idle_ticks_are_skipped_unless_they_fail() {
        let t = Task::default();
        t.outcome::<String>(&Ok(true));
        assert!(!t.idle.get());
        t.outcome::<String>(&Ok(false));
        assert!(t.idle.get() && t.failure.borrow().is_none());
        t.outcome(&Err("broken"));
        assert_eq!(t.failure.borrow().as_deref(), Some("\"broken\""));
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
