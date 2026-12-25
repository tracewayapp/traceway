//! What applications upload: OpenTelemetry, and what the Traceway SDKs send besides.

pub mod ai;
mod attributes;
pub mod exceptions;
mod logs;
mod metrics;
pub mod native;
pub mod otlp;
mod registry;
pub mod schema;
pub mod spans;

use std::{
    borrow::Cow,
    time::{Duration, Instant},
};

use axum::{
    Json,
    http::{StatusCode, header},
    response::{IntoResponse, Response},
};
use rusqlite::OptionalExtension;
use serde_json::Map;

use crate::{
    app::App,
    client_logs, compression,
    controllers::profiles,
    error::{Error, Result, err},
    ext,
    middleware::auth,
    monitoring,
    unwind::Lock,
};

pub use crate::controllers::otel::{Received, Signal, authorized, routes};
pub use attributes::{
    attrs, float_text, json_object, otel_id, otel_time, received_at, stored_attrs, string_attr,
    text, typed_attrs,
};
#[cfg(feature = "duckdb")]
pub use logs::Writers;
pub use registry::{Names, Registry};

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

/// `asked` is when the upload began to wait for its turn here.
pub fn authorize(app: &App, token: &str, asked: Instant) -> Result<Project> {
    if token.is_empty() {
        return Err(err(401, ""));
    }
    let find = || {
        app.lookup_asked(asked)?
            .query_row(
                "SELECT id,source_map_token IS NOT NULL,framework IN ('react','svelte','vuejs','jquery','react-native','flutter','ios','android'),organization_id
                FROM projects WHERE token=?",
                [token],
                |row| {
                    Ok(Project {
                        id: row.get(0)?,
                        symbols: row.get(1)?,
                        client: row.get(2)?,
                        org: row.get(3)?,
                    })
                },
            )
            .optional()?
            .ok_or_else(|| err(401, ""))
    };
    let project = app.known.tokens.or_last(&auth::hash(token), find);
    let project = project.map_err(retryable)?;
    monitoring::request_attr("project_id", &project.id);
    if let Some(org) = project.org {
        monitoring::request_attr("organization_id", &org.to_string());
    }
    Ok(project)
}

/// A store that is briefly unavailable answers 503, which exporters retry and a 500 they do not.
fn retryable(error: Error) -> Error {
    if error.status() == 500 && error.is_transient() {
        error.with_status(StatusCode::SERVICE_UNAVAILABLE)
    } else {
        error
    }
}

pub fn import(app: &App, upload: &Received) -> Result<Response> {
    let _ingesting = monitoring::ingesting();
    let project = &upload.project;
    let Some(data) = decompress(app, upload)? else {
        return match upload.signal {
            Signal::Report => Ok(crate::controllers::otel::discarded(project)),
            _ => Err(err(413, "request body exceeds the size limit")),
        };
    };
    match upload.signal {
        Signal::Report => native::report(app, project, upload.ip, &data),
        Signal::Recordings => native::recordings(app, project, &data),
        Signal::Pprof | Signal::Profiles => profiles::ingest(app, upload, &project.id, &data),
        Signal::Traces => traces(app, upload, &data),
        Signal::Logs => logs(app, upload, &data),
        Signal::Metrics if project.client => client_metrics(app, upload, &data),
        Signal::Metrics => metrics(app, upload, &data),
    }
}

/// The body as it was before compression, or nothing when that is over the limit.
fn decompress<'a>(app: &App, upload: &'a Received) -> Result<Option<Cow<'a, [u8]>>> {
    if !upload.gzip {
        return Ok(Some(Cow::Borrowed(&upload.body)));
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
    Ok(data.map(Cow::Owned))
}

/// The answer to an OpenTelemetry upload that was stored whole.
pub fn accepted(protobuf: bool) -> Response {
    if protobuf {
        ([(header::CONTENT_TYPE, "application/x-protobuf")], "").into_response()
    } else {
        Json(Map::new()).into_response()
    }
}

fn traces(app: &App, upload: &Received, data: &[u8]) -> Result<Response> {
    let started = Instant::now();
    let batch = otlp::decode(&schema::TRACES_REQUEST, data, upload.protobuf)?;
    let rows = spans::spans(&batch).count();
    let decoded = started.elapsed();
    let project = &upload.project;
    let meter = ext::Upload::new(project.org, &project.id);
    let answer = {
        let _storing = monitoring::span("storing spans");
        spans::export(app, project, batch, upload.protobuf, &meter).map_err(retryable)?
    };
    let stored = started.elapsed() - decoded;
    monitoring::ingest_batch("traces", "traces", decoded, stored, rows, data.len());
    if !(meter.allowed.data && meter.allowed.exceptions) {
        meter.limited();
    }
    meter.stored(data.len());
    Ok(answer)
}

fn logs(app: &App, upload: &Received, data: &[u8]) -> Result<Response> {
    let started = Instant::now();
    let mut batch = otlp::decode(&schema::LOGS_REQUEST, data, upload.protobuf)?;
    let decoded = started.elapsed();
    let records = client_logs::records(&batch).count();
    monitoring::logs_received(records);
    let project = &upload.project;
    let meter = ext::Upload::new(project.org, &project.id);
    let outcome = if project.client {
        client_logs::throttle(app, &project.id, upload.ip, &mut batch)
    } else {
        Default::default()
    };
    {
        let _storing = monitoring::span("storing log records");
        logs::store(app, upload, batch, &outcome, &meter).map_err(retryable)?;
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
    Ok(outcome.answer(upload.protobuf))
}

fn metrics(app: &App, upload: &Received, data: &[u8]) -> Result<Response> {
    let started = Instant::now();
    let batch = otlp::decode(&schema::METRICS_REQUEST, data, upload.protobuf)?;
    let project = &upload.project;
    let meter = ext::Upload::new(project.org, &project.id);
    if meter.allowed.data {
        let points = metrics::points(&batch);
        let decoded = started.elapsed();
        let _storing = monitoring::span("storing metrics");
        metrics::store(app, &project.id, batch).map_err(retryable)?;
        let stored = started.elapsed() - decoded;
        monitoring::ingest_batch(
            "metrics",
            "metric_points",
            decoded,
            stored,
            points,
            data.len(),
        );
        meter.stored(data.len());
    } else {
        meter.limited();
    }
    Ok(accepted(upload.protobuf))
}

/// Metrics of browsers and apps are summed up over all of them, and stored later.
fn client_metrics(app: &App, upload: &Received, data: &[u8]) -> Result<Response> {
    let started = Instant::now();
    let batch = otlp::decode(&schema::METRICS_REQUEST, data, upload.protobuf)?;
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
