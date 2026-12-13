use super::*;
use std::collections::BTreeMap;
use std::sync::{
    atomic::{AtomicU64, Ordering},
    mpsc::{self, Receiver, SyncSender},
};

pub struct Reporter {
    auth: String,
    tx: SyncSender<Event>,
    received: Arc<AtomicU64>,
    accepted: Arc<AtomicU64>,
    pub dropped: Arc<AtomicU64>,
}
enum Event {
    Request(RequestSpan, u16, bool),
    Stop(std::sync::mpsc::Sender<()>),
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
        let reporter = Self {
            auth: auth.clone(),
            received: received.clone(),
            accepted: accepted.clone(),
            dropped: dropped.clone(),
            tx,
        };
        std::thread::spawn(move || {
            if let Err(e) = export(base, auth, rx, received, accepted, dropped) {
                eprintln!("self-monitoring exporter stopped: {e}")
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
    pub fn stop(&self) {
        let (tx, rx) = mpsc::channel();
        let until = Instant::now() + Duration::from_secs(5);
        let mut stop = Event::Stop(tx);
        loop {
            match self.tx.try_send(stop) {
                Ok(()) => {
                    let _ = rx.recv_timeout(until.saturating_duration_since(Instant::now()));
                    return;
                }
                Err(mpsc::TrySendError::Full(event)) if Instant::now() < until => {
                    stop = event;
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
    base: String,
    auth: String,
    rx: Receiver<Event>,
    received: Arc<AtomicU64>,
    accepted: Arc<AtomicU64>,
    dropped: Arc<AtomicU64>,
) -> anyhow::Result<()> {
    let client = reqwest::blocking::Client::builder()
        .redirect(reqwest::redirect::Policy::none())
        .timeout(Duration::from_secs(3))
        .build()?;
    let send = |kind: &str, payload: Value| {
        let result = client
            .post(format!("{base}/{kind}"))
            .header("Authorization", &auth)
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
            Ok(Event::Stop(done)) => Some(done),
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
            let mut metrics = vec![];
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
        if let Some(done) = stop {
            let _ = done.send(());
            break;
        }
    }
    Ok(())
}
