//! What becomes of an upload by its signal, and how its sender is answered.

use std::{
    mem,
    ops::Deref,
    time::{Duration, Instant},
};

use axum::{
    Json,
    http::{StatusCode, header},
    response::{IntoResponse, Response},
};
use opentelemetry_proto::tonic::collector::{
    logs::v1::{ExportLogsPartialSuccess, ExportLogsServiceRequest, ExportLogsServiceResponse},
    metrics::v1::ExportMetricsServiceRequest,
    trace::v1::{ExportTracePartialSuccess, ExportTraceServiceRequest, ExportTraceServiceResponse},
};
use prost::Message;
use serde_json::{Map, json};

use super::{Received, Signal, discarded};
use crate::{
    app::App,
    client_logs,
    compression::{self, Unpacked},
    db::telemetry::Underway,
    error::{Error, Result, err},
    ext,
    ingest::{
        Sender,
        logs::{self, plain::Written},
        metrics, native, otlp, schema,
        spans::{self, Unstored},
    },
    models::{
        otlp::{LogsRequest, MetricsRequest, TracesRequest},
        project::TokenProject,
    },
    monitoring, profiling,
    unwind::Lock,
};

const REJECTED: &str = "Client log rate limit exceeded; excess records discarded";

/// A store that is briefly unavailable answers 503, which exporters retry and a 500 they do not.
pub fn retryable(error: Error) -> Error {
    if error.status() == 500 && error.is_transient() {
        error.with_status(StatusCode::SERVICE_UNAVAILABLE)
    } else {
        error
    }
}

/// What became of an upload.
pub enum Imported {
    Answered(Response),
    /// Its rows are on their way into the store.
    Sent(Sent),
}

pub struct Sent {
    stored: Underway,
    /// What the request does meanwhile.
    step: &'static str,
    span: Option<monitoring::Ctx>,
    /// What is left to do then.
    finish: Box<dyn FnOnce() -> Response + Send>,
}

impl Sent {
    /// Answers the upload once its rows are stored.
    pub async fn answer(self) -> Result<Response> {
        let stored = self.stored.done().await;
        let _step = monitoring::step(self.step);
        if let Some(span) = self.span {
            span.end();
        }
        stored.map_err(|error| retryable(error.into()))?;
        Ok((self.finish)())
    }
}

/// A step in which rows are stored, which may outlast this thread's part in it.
struct Storing {
    step: &'static str,
    guard: monitoring::SpanGuard,
}

impl Storing {
    fn begin(step: &'static str) -> Self {
        Self {
            step,
            guard: monitoring::span(step),
        }
    }

    /// Answers with what `finish` returns as soon as the rows are stored.
    fn then(
        self,
        stored: Underway,
        finish: impl FnOnce() -> Response + Send + 'static,
    ) -> Imported {
        Imported::Sent(Sent {
            stored,
            step: self.step,
            span: self.guard.leave(),
            finish: Box::new(finish),
        })
    }
}

pub fn import(app: &App, upload: &Received) -> Result<Imported> {
    let _ingesting = monitoring::ingesting();
    let project = &upload.project;
    let Some(data) = decompress(app, upload)? else {
        return match upload.signal {
            Signal::Report => Ok(Imported::Answered(discarded(project))),
            _ => Err(err(413, "request body exceeds the size limit")),
        };
    };
    let answer = match upload.signal {
        Signal::Report => report(app, upload, &data),
        Signal::Recordings => recordings(app, project, &data),
        Signal::Pprof | Signal::Profiles => profiles(app, upload, &data),
        Signal::Traces => return traces(app, upload, &data),
        Signal::Logs => return logs(app, upload, &data),
        Signal::Metrics if project.client => client_metrics(app, upload, &data),
        Signal::Metrics => return metrics(app, upload, &data),
    };
    answer.map(Imported::Answered)
}

/// What an upload says.
enum Content<'a> {
    AsSent(&'a [u8]),
    Unpacked(Unpacked),
}

impl Deref for Content<'_> {
    type Target = [u8];

    fn deref(&self) -> &[u8] {
        match self {
            Self::AsSent(bytes) => bytes,
            Self::Unpacked(bytes) => bytes,
        }
    }
}

/// The body as it was before compression, or nothing when that is over the limit.
fn decompress<'a>(app: &App, upload: &'a Received) -> Result<Option<Content<'a>>> {
    if !upload.gzip {
        return Ok(Some(Content::AsSent(&upload.body)));
    }
    let started = Instant::now();
    let limit = upload.signal.limit(app, &upload.project);
    let data = compression::gunzip(&upload.body, limit)
        .map_err(|error| err(400, &format!("Invalid gzip: {error}")))?;
    if let Some(data) = data.as_ref().filter(|_| !upload.signal.is_otlp()) {
        let took = started.elapsed().as_millis().to_string();
        monitoring::request_attr("ingest.body.decoded_bytes", &data.len().to_string());
        monitoring::request_attr("ingest.body.gunzip_ms", &took);
    }
    Ok(data.map(Content::Unpacked))
}

/// The answer to an OpenTelemetry upload that was stored whole.
fn accepted(protobuf: bool) -> Response {
    if protobuf {
        ([(header::CONTENT_TYPE, "application/x-protobuf")], "").into_response()
    } else {
        Json(Map::new()).into_response()
    }
}

fn traces(app: &App, upload: &Received, data: &[u8]) -> Result<Imported> {
    let started = Instant::now();
    let encoded = otlp::encoded(&schema::TRACES_REQUEST, data, upload.protobuf)?;
    let rewritten;
    let read = otlp::read::<TracesRequest, ExportTraceServiceRequest>;
    let (mut batch, is_canonical) = read(&encoded)?;
    // Parts of the request are stored as they are, but in one spelling whoever sent them.
    if !is_canonical {
        rewritten = otlp::rewritten::<ExportTraceServiceRequest>(&encoded)?;
        (batch, _) = read(&rewritten)?;
    }
    let rows = spans::spans(&batch).count();
    let decoded = started.elapsed();
    let project = &upload.project;
    let meter = ext::Upload::new(project.org, &project.id);
    let storing = Storing::begin("storing spans");
    let mut exported = spans::export(app, project, &batch, &meter).map_err(retryable)?;
    let (stored, bytes, protobuf) = (mem::take(&mut exported.stored), data.len(), upload.protobuf);
    Ok(storing.then(stored, move || {
        exported.note_time();
        let stored = started.elapsed() - decoded;
        monitoring::ingest_batch("traces", "traces", decoded, stored, rows, bytes);
        if !(meter.allowed.data && meter.allowed.exceptions) {
            meter.limited();
        }
        meter.stored(bytes);
        spans_answer(exported.unstored, protobuf)
    }))
}

fn logs(app: &App, upload: &Received, data: &[u8]) -> Result<Imported> {
    let started = Instant::now();
    let encoded = otlp::encoded(&schema::LOGS_REQUEST, data, upload.protobuf)?;
    let project = &upload.project;
    let meter = ext::Upload::new(project.org, &project.id);
    if !project.client && meter.allowed.data && meter.allowed.exceptions {
        let storing = Storing::begin("storing log records");
        let written = logs::plain::store(app, project, &encoded).map_err(retryable)?;
        if let Some(Written {
            records,
            decoded,
            stored,
        }) = written
        {
            monitoring::logs_received(records);
            let (bytes, protobuf) = (data.len(), upload.protobuf);
            return Ok(storing.then(stored, move || {
                let stored = started.elapsed() - decoded;
                monitoring::ingest_batch("logs", "log_records", decoded, stored, records, bytes);
                monitoring::logs_accepted(records);
                meter.stored(bytes);
                logs_answer(0, protobuf)
            }));
        }
    }
    let (mut batch, _) = otlp::read::<LogsRequest, ExportLogsServiceRequest>(&encoded)?;
    let decoded = started.elapsed();
    let records = client_logs::records(&batch).count();
    monitoring::logs_received(records);
    let outcome = if project.client {
        client_logs::throttle(app, &project.id, upload.ip, &mut batch)
    } else {
        Default::default()
    };
    {
        let _storing = monitoring::span("storing log records");
        let sender = Sender {
            project,
            ip: upload.ip,
            country: &upload.country,
        };
        logs::store(app, &sender, &batch, &outcome, &meter).map_err(retryable)?;
    }
    let kept = match meter.allowed.data {
        true => records - outcome.dropped,
        false => 0,
    };
    let stored = started.elapsed() - decoded;
    monitoring::ingest_batch("logs", "log_records", decoded, stored, kept, data.len());
    monitoring::logs_accepted(kept);
    if project.client {
        monitoring::logs_dropped(outcome.dropped, outcome.saturated);
    }
    if !(meter.allowed.data && meter.allowed.exceptions) {
        meter.limited();
    }
    meter.stored(data.len());
    let answer = logs_answer(outcome.dropped, upload.protobuf);
    Ok(Imported::Answered(answer))
}

fn profiles(app: &App, upload: &Received, data: &[u8]) -> Result<Response> {
    let query = (upload.signal == Signal::Pprof).then_some(&upload.query);
    profiling::ingest(app, &upload.project.id, data, query, upload.protobuf)?;
    Ok(accepted(upload.protobuf && query.is_none()))
}

fn metrics(app: &App, upload: &Received, data: &[u8]) -> Result<Imported> {
    let started = Instant::now();
    let encoded = otlp::encoded(&schema::METRICS_REQUEST, data, upload.protobuf)?;
    let (batch, _) = otlp::read::<MetricsRequest, ExportMetricsServiceRequest>(&encoded)?;
    let project = &upload.project;
    let meter = ext::Upload::new(project.org, &project.id);
    if !meter.allowed.data {
        meter.limited();
        return Ok(Imported::Answered(accepted(upload.protobuf)));
    }
    let points = metrics::points(&batch);
    let decoded = started.elapsed();
    let storing = Storing::begin("storing metrics");
    let stored = metrics::store(app, &project.id, &batch).map_err(retryable)?;
    let (bytes, protobuf) = (data.len(), upload.protobuf);
    Ok(storing.then(stored, move || {
        let stored = started.elapsed() - decoded;
        monitoring::ingest_batch("metrics", "metric_points", decoded, stored, points, bytes);
        meter.stored(bytes);
        accepted(protobuf)
    }))
}

/// Metrics of browsers and apps are summed up over all of them, and stored later.
fn client_metrics(app: &App, upload: &Received, data: &[u8]) -> Result<Response> {
    let started = Instant::now();
    let encoded = otlp::encoded(&schema::METRICS_REQUEST, data, upload.protobuf)?;
    let (batch, _) = otlp::read::<MetricsRequest, ExportMetricsServiceRequest>(&encoded)?;
    let project = &upload.project;
    let meter = ext::Upload::new(project.org, &project.id);
    if meter.allowed.data {
        let observed = {
            let mut pipeline = app.client_metrics.guard();
            let before = pipeline.observed;
            pipeline.ingest(&project.id, upload.ip, &upload.country, batch);
            pipeline.observed - before
        };
        monitoring::ingest_batch(
            "metrics",
            "metric_histograms",
            started.elapsed(),
            Duration::ZERO,
            observed as usize,
            data.len(),
        );
        meter.stored(data.len());
    } else {
        meter.limited();
    }
    Ok(accepted(upload.protobuf))
}

/// How many spans were not stored and why, as OTLP says it.
fn spans_answer(Unstored { rejected, refused }: Unstored, protobuf: bool) -> Response {
    let mut reasons = vec![];
    if rejected > 0 {
        reasons.push(format!(
            "{rejected} spans need valid non-zero trace and span IDs"
        ));
    }
    if refused > 0 {
        reasons.push(format!("{refused} spans could not be stored"));
    }
    let rejected = rejected + refused;
    let message = reasons.join("; ");
    if protobuf {
        let answer = ExportTraceServiceResponse {
            partial_success: (rejected > 0).then_some(ExportTracePartialSuccess {
                rejected_spans: rejected,
                error_message: message,
            }),
        };
        let content_type = [("content-type", "application/x-protobuf")];
        (content_type, answer.encode_to_vec()).into_response()
    } else if rejected > 0 {
        // OTLP/JSON writes 64-bit integers as strings.
        let partial = json!({"rejectedSpans": rejected.to_string(), "errorMessage": message});
        Json(json!({"partialSuccess": partial})).into_response()
    } else {
        accepted(false)
    }
}

/// The answer to an OpenTelemetry upload, which says how much of it was not stored.
fn logs_answer(dropped: usize, protobuf: bool) -> Response {
    if dropped == 0 {
        return accepted(protobuf);
    }
    if protobuf {
        let answer = ExportLogsServiceResponse {
            partial_success: Some(ExportLogsPartialSuccess {
                rejected_log_records: dropped as i64,
                error_message: REJECTED.into(),
            }),
        };
        let content = [(header::CONTENT_TYPE, "application/x-protobuf")];
        return (content, answer.encode_to_vec()).into_response();
    }
    Json(json!({"partialSuccess": {
        "rejectedLogRecords": dropped.to_string(),
        "errorMessage": REJECTED,
    }}))
    .into_response()
}

/// Stores a report of the SDKs before OpenTelemetry.
fn report(app: &App, upload: &Received, data: &[u8]) -> Result<Response> {
    let dropped = native::report(app, &upload.project, upload.ip, data)?;
    let mut answer = Json(Map::new()).into_response();
    if dropped > 0 {
        let headers = answer.headers_mut();
        headers.insert("X-Traceway-Dropped-Logs", dropped.into());
    }
    Ok(answer)
}

fn recordings(app: &App, project: &TokenProject, data: &[u8]) -> Result<Response> {
    native::recordings(app, project, data)?;
    Ok(Json(Map::new()).into_response())
}
