//! The ingest endpoints: who may upload, how much, and how many at once.

mod signals;

use std::{
    collections::HashMap,
    mem,
    net::IpAddr,
    sync::{Arc, atomic::Ordering},
    time::Instant,
};

use axum::{
    Json, Router,
    body::{Body, Bytes, HttpBody},
    extract::{Request, State},
    http::{HeaderMap, Method, header},
    response::{IntoResponse, Response},
    routing::post,
};
use serde_json::json;
use tokio::sync::Semaphore;

use crate::{
    app::App,
    client_metrics,
    db::upcoming::Upcoming,
    error::{Error, Result, err, internal},
    middleware::{
        admission::Admission,
        body::{Pace, Parts, too_large},
        cors::{any_origin, cross_origin},
        extract::{ClientIp, Query, bearer, text},
    },
    models::project::TokenProject,
    monitoring,
    repositories::transactional::projects,
    scope::{blocking, detached, reading},
    services::credentials,
};

use signals::{Imported, retryable};

/// How much room an upload gets at once when it says that it is so large.
const EXPECTED: usize = 256 << 10;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Signal {
    Traces,
    Logs,
    Metrics,
    Profiles,
    /// What the Traceway SDKs before OpenTelemetry send.
    Report,
    Recordings,
    Pprof,
}

/// An upload that was read, before it is decompressed and decoded.
pub struct Received {
    pub signal: Signal,
    pub project: TokenProject,
    pub ip: IpAddr,
    pub country: String,
    pub gzip: bool,
    pub protobuf: bool,
    pub query: HashMap<String, String>,
    pub body: Bytes,
}

impl Signal {
    pub fn is_otlp(self) -> bool {
        matches!(
            self,
            Self::Traces | Self::Logs | Self::Metrics | Self::Profiles
        )
    }

    /// Whether most of what such an upload brings are rows of telemetry.
    fn has_rows(self) -> bool {
        matches!(
            self,
            Self::Traces | Self::Logs | Self::Metrics | Self::Report
        )
    }

    /// The most bytes an upload may have, compressed or not.
    pub fn limit(self, app: &App, project: &TokenProject) -> usize {
        match self {
            // A browser or an app sends the metrics of one page or screen.
            Self::Metrics if project.client => 64 << 10,
            signal if signal.is_otlp() => 10 << 20,
            _ => app.report_limit,
        }
    }
}

pub fn routes() -> Router<Arc<App>> {
    let receive = |signal| {
        post(
            move |State(app): State<Arc<App>>, ClientIp(ip): ClientIp, request: Request| {
                receive(app, signal, ip, request)
            },
        )
    };
    let routes = Router::new()
        .route("/api/otel/v1/traces", receive(Signal::Traces))
        .route("/api/otel/v1/logs", receive(Signal::Logs))
        .route("/api/otel/v1/metrics", receive(Signal::Metrics))
        .route(
            "/api/otel/v1development/profiles",
            receive(Signal::Profiles),
        )
        .route("/api/report", receive(Signal::Report))
        .route("/api/recordings", receive(Signal::Recordings))
        .route("/api/profiles/ingest", receive(Signal::Pprof));
    let cors = any_origin([Method::POST])
        .allow_headers([
            header::CONTENT_TYPE,
            header::CONTENT_ENCODING,
            header::AUTHORIZATION,
        ])
        .expose_headers([header::RETRY_AFTER])
        .max_age(std::time::Duration::from_secs(7200));
    cross_origin(routes, cors)
}

async fn receive(app: Arc<App>, signal: Signal, ip: IpAddr, request: Request) -> Result<Response> {
    let (parts, body) = request.into_parts();
    let headers = &parts.headers;
    let project = authorized(&app, bearer(headers)).await?;
    let client_metrics = signal == Signal::Metrics && project.client;
    let limit = signal.limit(&app, &project);
    let length = text(headers, header::CONTENT_LENGTH);
    // A small upload is read before it takes a slot, so that slow senders do not hold any.
    let prefetched = match client_metrics {
        true => None,
        false => app.gate.prefetch(length, limit),
    };
    let gate: &Admission = match client_metrics {
        true => &app.client_slots,
        false => &app.gate,
    };
    let mut slot = match prefetched {
        Some(_) => None,
        None => Some(gate.acquire_for(length.parse().ok()).await?),
    };
    let body = match read(body, signal, limit, prefetched.is_some()).await {
        Ok(Some(body)) => body,
        Ok(None) => return Ok(discarded(&project)),
        Err(error) => {
            record_unread(&error, length);
            return Err(error);
        }
    };
    if slot.is_none() {
        slot = Some(gate.acquire_for(Some(body.len())).await?);
    }
    let serving = accept(&app, headers)?;
    let encoding = text(headers, header::CONTENT_ENCODING);
    let content = text(headers, header::CONTENT_TYPE);
    let upload = Received {
        signal,
        ip,
        country: client_metrics::country(|name| text(headers, name), ip),
        gzip: encoding.eq_ignore_ascii_case("gzip"),
        protobuf: content.contains("application/x-protobuf")
            || content.contains("application/protobuf"),
        query: Query::of(&parts).into_inner(),
        project,
        body,
    };
    let upcoming = signal.has_rows().then(Upcoming::announce);
    // The slot goes with the work, which goes on when the client hangs up.
    detached(async move {
        let _held = (slot, prefetched, serving);
        let result = import(app.clone(), upload, upcoming).await;
        if result.as_ref().is_err_and(|error| error.status() == 500) {
            app.health.failures.fetch_add(1, Ordering::Relaxed);
        }
        result
    })
    .await?
}

/// Stores an upload. While its rows wait for the store, it has no thread.
async fn import(app: Arc<App>, upload: Received, upcoming: Option<Upcoming>) -> Result<Response> {
    let imported = reading(move || {
        let _reading = upcoming.map(Upcoming::read_here);
        signals::import(&app, &upload)
    });
    match imported.await?? {
        Imported::Answered(answer) => Ok(answer),
        Imported::Sent(sent) => sent.answer().await,
    }
}

/// The project a token uploads to. Looking it up can wait for the main database, which has few
/// sessions, so a flood of uploads queues here instead of holding a thread each.
pub async fn authorized(app: &Arc<App>, token: &str) -> Result<TokenProject> {
    static TURNS: Semaphore = Semaphore::const_new(12);
    let key = credentials::hash(token);
    if let Some(project) = app.known.tokens.recent(&key) {
        describe(&project);
        return Ok(project);
    }
    let asked = Instant::now();
    let turn = TURNS.acquire().await.map_err(internal)?;
    let app = app.clone();
    let token = token.to_owned();
    blocking(move || {
        let _turn = turn;
        authorize(&app, &token, &key, asked)
    })
    .await?
}

/// `asked` is when the upload began to wait for its turn here.
fn authorize(app: &App, token: &str, key: &str, asked: Instant) -> Result<TokenProject> {
    if token.is_empty() {
        return Err(err(401, ""));
    }
    let find = || {
        let db = app.lookup_asked(asked)?;
        projects::by_token(&db, token)?.ok_or_else(|| err(401, ""))
    };
    let project = app.known.tokens.or_last(key, find).map_err(retryable)?;
    describe(&project);
    Ok(project)
}

fn describe(project: &TokenProject) {
    monitoring::request_attr("project_id", &project.id);
    if let Some(org) = project.org {
        monitoring::request_attr("organization_id", &org.to_string());
    }
}

/// Holds off the end of the server until the upload is stored. The server's own telemetry is
/// accepted to the last, since shutting down is part of what it reports.
fn accept(
    app: &App,
    headers: &HeaderMap,
) -> Result<Option<tokio::sync::OwnedRwLockReadGuard<bool>>> {
    let own = app.reporter.as_ref();
    if own.is_some_and(|reporter| reporter.own_export(headers)) {
        return Ok(None);
    }
    let draining = app.draining.clone().try_read_owned().ok();
    draining
        .filter(|draining| !**draining)
        .map(Some)
        .ok_or_else(|| err(503, "server shutting down, retry later").retry_after(2))
}

/// The body, or `None` for a report over the limit. Such a report is read on, up to twice the limit,
/// so that its client gets the answer that makes it let go of the batch instead of resending it.
async fn read(body: Body, signal: Signal, limit: usize, timed: bool) -> Result<Option<Bytes>> {
    let span = timed.then(|| monitoring::start_span("ingest.read_body"));
    let read = read_parts(body, signal, limit, timed).await;
    if let Some(span) = span.flatten() {
        span.end();
    }
    read
}

async fn read_parts(
    body: Body,
    signal: Signal,
    limit: usize,
    timed: bool,
) -> Result<Option<Bytes>> {
    let started = Instant::now();
    let pace = match signal.is_otlp() {
        true => Pace::OTLP,
        false => Pace::REPORT,
    };
    let refused = || match signal.is_otlp() {
        true => err(413, "request body exceeds the size limit"),
        false => too_large(),
    };
    let readable = match signal {
        Signal::Report => limit.saturating_mul(2),
        _ => limit,
    };
    let announced = body.size_hint().lower() as usize;
    let mut parts = Parts::new(body, pace);
    let mut received = 0;
    // A small upload comes in one part.
    let mut first = Bytes::new();
    let mut kept = Vec::new();
    while let Some(part) = parts.next().await? {
        received += part.len();
        if received > readable {
            return Err(refused());
        }
        if received > limit {
            (first, kept) = Default::default();
        } else if received == part.len() {
            first = part;
        } else {
            if kept.is_empty() {
                kept.reserve(announced.min(EXPECTED).max(received));
                kept.extend_from_slice(&mem::take(&mut first));
            }
            kept.extend_from_slice(&part);
        }
    }
    if timed {
        let network = started.elapsed().as_millis();
        monitoring::request_attr("ingest.body.prefetched", "true");
        monitoring::request_attr("ingest.body.wire_bytes", &received.to_string());
        monitoring::request_attr("ingest.body.network_ms", &network.to_string());
        monitoring::max("traceway.ingest.body.network_ms", network as f64, &[]);
    }
    let whole = if kept.is_empty() { first } else { kept.into() };
    Ok((received <= limit).then_some(whole))
}

fn record_unread(error: &Error, length: &str) {
    let reason = match error.status() {
        413 => "body_too_large",
        503 => "body_too_slow",
        _ => "client_aborted",
    };
    monitoring::request_attr("ingest.rejection_reason", reason);
    monitoring::request_attr("ingest.content_length", length);
    monitoring::count("traceway.ingest.body_rejected", 1, &[("reason", reason)]);
}

fn discarded(project: &TokenProject) -> Response {
    monitoring::request_attr("ingest.rejection_reason", "body_too_large");
    monitoring::request_attr("ingest.oversized_discarded", "true");
    monitoring::count(
        "traceway.ingest.oversized_discarded",
        1,
        &[("project_id", &project.id)],
    );
    let discarded = "body_too_large";
    (
        [("x-traceway-discarded", discarded)],
        Json(json!({ "discarded": discarded })),
    )
        .into_response()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn an_oversized_report_is_read_but_not_kept() {
        let body = |parts: usize| {
            let parts = (0..parts).map(|_| Ok::<_, std::io::Error>(vec![b'x'; 1000]));
            Body::from_stream(futures_util::stream::iter(parts))
        };
        for (signal, parts, kept) in [
            (Signal::Report, 5, Ok(Some(5000))),
            (Signal::Report, 6, Ok(None)),
            (Signal::Report, 10, Ok(None)),
            (Signal::Report, 11, Err(413)),
            (Signal::Recordings, 5, Ok(Some(5000))),
            (Signal::Traces, 6, Err(413)),
        ] {
            let read = read(body(parts), signal, 5000, false).await;
            let read = read.map(|body| body.map(|body| body.len()));
            assert_eq!(read.map_err(|e| e.status()), kept, "{signal:?} {parts}");
        }
    }
}
