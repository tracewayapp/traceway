//! Hands telemetry to one thread, which posts it as OTLP over HTTP every five seconds.

use std::{
    collections::VecDeque,
    io::Write,
    sync::{OnceLock, mpsc},
    thread,
    time::{Duration, Instant},
};

use flate2::{Compression, write::GzEncoder};
use opentelemetry_proto::tonic::{
    collector::{
        logs::v1::ExportLogsServiceRequest, metrics::v1::ExportMetricsServiceRequest,
        trace::v1::ExportTraceServiceRequest,
    },
    logs::v1::{LogRecord, ResourceLogs, ScopeLogs},
    metrics::v1::{ResourceMetrics, ScopeMetrics},
    resource::v1::Resource,
    trace::v1::{ResourceSpans, ScopeSpans, Span},
};
use prost::Message;
use reqwest::blocking::Client;

use super::{metrics, settings, wire};
use crate::{egress, unwind};

const INTERVAL: Duration = Duration::from_secs(5);
/// Spans or log records in one upload.
const BATCH: usize = 512;
/// What waits for the exporter; more is dropped.
const QUEUE: usize = 8192;
/// For how long an upload is tried again when the collector does not answer or has no time for it.
const PATIENCE: Duration = Duration::from_secs(60);
/// How many bytes wait for that; the oldest are dropped.
const WAITING: usize = 16 << 20;

pub enum Event {
    Span(Span),
    Log(LogRecord),
    Flush(mpsc::Sender<()>),
    Stop(mpsc::Sender<()>),
}

pub struct Sink {
    pub queue: mpsc::SyncSender<Event>,
    pub service: String,
}
pub static SINK: OnceLock<Sink> = OnceLock::new();

pub fn enabled() -> bool {
    SINK.get().is_some()
}

pub fn service_name() -> &'static str {
    SINK.get().map_or("", |sink| sink.service.as_str())
}

pub fn deliver(event: Event) {
    if let Some(sink) = SINK.get() {
        let _ = sink.queue.try_send(event);
    }
}

/// Starts exporting to the endpoint; `service` is the service name where the environment sets none.
pub fn start(endpoint: String, auth: String, service: Option<&str>) -> &'static str {
    let (queue, events) = mpsc::sync_channel(QUEUE);
    let (resource, service) = settings::resource(service);
    let _ = SINK.set(Sink { queue, service });
    thread::Builder::new()
        .name("self-monitoring".into())
        .spawn(move || {
            // An export that panics starts over with what is still queued.
            while unwind::tick(|| Exporter::new(&endpoint, &auth, &resource)?.run(&events))
                .is_none()
            {}
        })
        .expect("self-monitoring thread");
    service_name()
}

/// Exports what is buffered and keeps accepting telemetry.
pub fn flush(timeout: Duration) {
    signal(Event::Flush, timeout)
}

/// Exports what is buffered and stops.
pub fn stop(timeout: Duration) {
    signal(Event::Stop, timeout)
}

fn signal(event: fn(mpsc::Sender<()>) -> Event, timeout: Duration) {
    let Some(sink) = SINK.get() else { return };
    let (done, wait) = mpsc::channel();
    let until = Instant::now() + timeout;
    let mut event = event(done);
    loop {
        match sink.queue.try_send(event) {
            Ok(()) => {
                let _ = wait.recv_timeout(until.saturating_duration_since(Instant::now()));
                return;
            }
            Err(mpsc::TrySendError::Full(rejected)) if Instant::now() < until => {
                event = rejected;
                thread::sleep(Duration::from_millis(5));
            }
            Err(_) => return,
        }
    }
}

/// An upload the collector has not taken yet.
struct Upload {
    signal: &'static str,
    body: Vec<u8>,
    /// When it is given up.
    until: Instant,
}

struct Exporter<'a> {
    client: Client,
    endpoint: &'a str,
    auth: &'a str,
    resource: &'a Resource,
    started: u64,
    collected: u64,
    spans: Vec<Span>,
    logs: Vec<LogRecord>,
    waiting: VecDeque<Upload>,
    /// When a collector that failed is asked again.
    again: Instant,
}

impl<'a> Exporter<'a> {
    fn new(endpoint: &'a str, auth: &'a str, resource: &'a Resource) -> Option<Self> {
        let client = egress::builder().timeout(Duration::from_secs(10)).build();
        let now = wire::now();
        Some(Self {
            client: client.ok()?,
            endpoint,
            auth,
            resource,
            started: now,
            collected: now,
            spans: Vec::new(),
            logs: Vec::new(),
            waiting: VecDeque::new(),
            again: Instant::now(),
        })
    }

    fn run(mut self, events: &mpsc::Receiver<Event>) -> Option<()> {
        let mut due = Instant::now() + INTERVAL;
        loop {
            let (done, last) =
                match events.recv_timeout(due.saturating_duration_since(Instant::now())) {
                    Ok(Event::Span(span)) => {
                        self.spans.push(span);
                        if self.spans.len() >= BATCH {
                            self.send_spans();
                        }
                        continue;
                    }
                    Ok(Event::Log(record)) => {
                        self.logs.push(record);
                        if self.logs.len() >= BATCH {
                            self.send_logs();
                        }
                        continue;
                    }
                    Ok(Event::Flush(done)) => (Some(done), false),
                    Ok(Event::Stop(done)) => (Some(done), true),
                    Err(mpsc::RecvTimeoutError::Timeout) => (None, false),
                    Err(mpsc::RecvTimeoutError::Disconnected) => return None,
                };
            self.send_spans();
            self.send_logs();
            self.send_metrics();
            if done.is_some() {
                self.again = Instant::now();
            }
            self.send_waiting();
            due = Instant::now() + INTERVAL;
            if let Some(done) = done {
                let _ = done.send(());
            }
            if last {
                return None;
            }
        }
    }

    fn send_spans(&mut self) {
        if self.spans.is_empty() {
            return;
        }
        let spans = std::mem::take(&mut self.spans);
        let resource_spans = vec![ResourceSpans {
            resource: Some(self.resource.clone()),
            scope_spans: vec![ScopeSpans {
                scope: wire::scope(),
                spans,
                ..Default::default()
            }],
            ..Default::default()
        }];
        self.post("traces", &ExportTraceServiceRequest { resource_spans });
    }

    fn send_logs(&mut self) {
        if self.logs.is_empty() {
            return;
        }
        let log_records = std::mem::take(&mut self.logs);
        let resource_logs = vec![ResourceLogs {
            resource: Some(self.resource.clone()),
            scope_logs: vec![ScopeLogs {
                scope: wire::scope(),
                log_records,
                ..Default::default()
            }],
            ..Default::default()
        }];
        self.post("logs", &ExportLogsServiceRequest { resource_logs });
    }

    fn send_metrics(&mut self) {
        let now = wire::now();
        let metrics = metrics::collect(metrics::Interval {
            process: self.started,
            start: self.collected,
            end: now,
        });
        self.collected = now;
        if metrics.is_empty() {
            return;
        }
        let resource_metrics = vec![ResourceMetrics {
            resource: Some(self.resource.clone()),
            scope_metrics: vec![ScopeMetrics {
                scope: wire::scope(),
                metrics,
                ..Default::default()
            }],
            ..Default::default()
        }];
        self.post("metrics", &ExportMetricsServiceRequest { resource_metrics });
    }

    fn post(&mut self, signal: &'static str, message: &impl Message) {
        let mut body = GzEncoder::new(Vec::new(), Compression::default());
        let written = body.write_all(&message.encode_to_vec());
        let Ok(body) = written.and_then(|()| body.finish()) else {
            return;
        };
        self.waiting.push_back(Upload {
            signal,
            body,
            until: Instant::now() + PATIENCE,
        });
        while self
            .waiting
            .iter()
            .map(|upload| upload.body.len())
            .sum::<usize>()
            > WAITING
        {
            self.waiting.pop_front();
        }
        self.send_waiting();
    }

    /// Sends what waits, up to the first upload the collector has no time for.
    fn send_waiting(&mut self) {
        while Instant::now() >= self.again
            && let Some(upload) = self.waiting.pop_front()
        {
            let Err((error, passing)) = self.send(&upload) else {
                continue;
            };
            if passing {
                self.again = Instant::now() + INTERVAL;
                if Instant::now() < upload.until {
                    self.waiting.push_front(upload);
                    continue;
                }
            }
            // Not through the log, which would be exported in turn.
            eprintln!("self-monitoring {} export failed: {error}", upload.signal);
        }
    }

    /// Posts an upload. A failure comes with whether it may pass.
    fn send(&self, upload: &Upload) -> Result<(), (reqwest::Error, bool)> {
        let answer = self
            .client
            .post(format!("{}/{}", self.endpoint, upload.signal))
            .header("Authorization", self.auth)
            .header("Content-Type", "application/x-protobuf")
            .header("Content-Encoding", "gzip")
            .body(upload.body.clone())
            .send()
            .and_then(|answer| answer.error_for_status());
        match answer {
            Ok(_) => Ok(()),
            Err(error) => {
                let passing = error
                    .status()
                    .is_none_or(|status| matches!(status.as_u16(), 429 | 502 | 503 | 504));
                Err((error.without_url(), passing))
            }
        }
    }
}
