//! The protocol of the SDKs from before OpenTelemetry: `/api/report`, and the session recordings
//! that newer ones still upload beside it.

mod healthcheck;
mod replay;
mod report;
mod rows;
mod span;

use std::{
    collections::{BTreeMap, BTreeSet, HashMap, HashSet},
    net::IpAddr,
    time::Instant,
};

use axum::{
    Json,
    response::{IntoResponse, Response},
};
use serde::de::DeserializeOwned;
use serde_json::Value;
use uuid::Uuid;

use crate::{
    app::App,
    client_logs,
    error::{Result, err},
    ext,
    ingest::{self, Project},
    json, monitor, monitoring, sdk, telemetry,
};
use report::{Exception, Report, Run, id};
use rows::{Rows, Stacks};

pub use healthcheck::is_healthcheck;
pub use span::{Span, export_id};

type Attributes = BTreeMap<String, String>;

const MAX_SEGMENTS: usize = 100;

/// What ingest asks of a project besides its token, as it is remembered between uploads.
pub type Settings = (bool, Value, String);

fn settings(app: &App, project: &str) -> Result<Settings> {
    app.known.native.or_last(project, || {
        Ok(app.lookup()?.query_row(
            "SELECT drop_healthy_healthchecks,healthcheck_paths,framework FROM projects WHERE id=?",
            [project],
            |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
        )?)
    })
}

/// Whether the stack traces of a project like this name positions in bundled JavaScript.
fn is_javascript(framework: &str) -> bool {
    matches!(
        framework,
        "react"
            | "svelte"
            | "vuejs"
            | "jquery"
            | "nextjs"
            | "nestjs"
            | "express"
            | "remix"
            | "react-native"
    )
}

fn decode<T: DeserializeOwned>(data: &[u8]) -> Result<T> {
    json::from_client(data).map_err(|error| err(400, &format!("Invalid request body: {error}")))
}

/// The health checks a project asked to leave out.
struct Healthchecks {
    patterns: Vec<String>,
    /// Traces with an exception, whose requests are worth keeping.
    failing: HashSet<Uuid>,
}

impl Healthchecks {
    fn contain(&self, run: &Run, trace: &Uuid) -> bool {
        !run.is_task
            && run.status_code < 400
            && !self.failing.contains(trace)
            && is_healthcheck(&run.endpoint, &self.patterns)
    }
}

/// Stores a report, all of it or nothing.
pub fn report(app: &App, project: &Project, ip: IpAddr, data: &[u8]) -> Result<Response> {
    let started = Instant::now();
    let report: Report = monitoring::spanned("report.decode", &[], || decode(data))?;
    let decoded = started.elapsed();
    let (drop_healthchecks, patterns, framework) = settings(app, &project.id)?;
    let client = sdk::is_client(&framework);
    let exceptions = || {
        report
            .collection_frames
            .iter()
            .flat_map(|frame| &frame.stack_traces)
    };

    let messages = exceptions()
        .filter(|exception| exception.is_message)
        .count();
    monitoring::logs_received(messages);
    let mut quota = if client {
        client_logs::Messages::admit(app, &project.id, ip, messages)
    } else {
        Default::default()
    };
    let healthchecks = drop_healthchecks.then(|| Healthchecks {
        patterns: serde_json::from_value(patterns).unwrap_or_default(),
        failing: exceptions()
            .filter_map(|exception| id(exception.trace_id.as_deref()?))
            .collect(),
    });
    let upload = ext::Upload::new(project.org, &project.id);
    let allowed = upload.allowed;
    if !(allowed.data && allowed.exceptions) {
        upload.limited();
    }

    let storing = monitoring::span("report.store");
    let events = monitor::Events::new(&upload);
    let mut db = app.store()?;
    let transaction = db.transaction()?;
    let inserts = telemetry::Inserts::new(&transaction);
    let rows = Rows {
        inserts: &inserts,
        events: &events,
        project: &project.id,
        server: &report.server_name,
        version: &report.app_version,
        ip,
        stacks: match framework.as_str() {
            "android" => Stacks::Android(&report.proguard_uuid),
            _ if !project.symbols => Stacks::Readable,
            "flutter" | "ios" => Stacks::Dwarf(&framework),
            framework if is_javascript(framework) => Stacks::JavaScript,
            _ => Stacks::Readable,
        },
    };
    let mut stored = 0;
    let mut metrics = BTreeSet::new();
    let mut clips = HashMap::new();
    let mut recordings = vec![];
    let mut recorded_bytes = 0;
    for frame in report.collection_frames {
        for run in frame.traces {
            let trace = id(&run.id).unwrap_or_else(Uuid::new_v4);
            if healthchecks
                .as_ref()
                .is_some_and(|checks| checks.contain(&run, &trace))
            {
                let signal = [("signal", "native")];
                monitoring::count("traceway.ingest.healthchecks_dropped", 1, &signal);
                continue;
            }
            if !allowed.data {
                continue;
            }
            if run.is_task {
                upload.task();
            } else {
                upload.endpoint();
            }
            stored += 2 + run.spans.len();
            let _failing = monitoring::error_context("storing a trace");
            rows.run(run, trace)?;
        }
        if !frame.sessions.is_empty() {
            let _failing = monitoring::error_context("storing sessions");
            rows.sessions(frame.sessions, client)?;
        }
        for exception in frame.stack_traces {
            let Exception {
                session_id,
                attributes,
                is_message,
                ..
            } = &exception;
            let over_quota =
                client && *is_message && !quota.keep(ip, session_id.as_deref(), Some(attributes));
            if over_quota || !allowed.exceptions {
                continue;
            }
            stored += 1;
            let clip = exception.session_recording_id.clone();
            let _failing = monitoring::error_context("storing an exception");
            let key = rows.exception(exception)?;
            clips.extend(clip.map(|clip| (clip, key)));
        }
        if allowed.data {
            let _failing = monitoring::error_context("storing metrics");
            for metric in frame.metrics {
                stored += 1;
                rows.metric(&metric)?;
                metrics.insert(metric.name);
            }
        }
        for mut segment in frame.session_recordings {
            let exception = clips.get(&segment.exception_id).copied();
            if matches!(rows.stacks, Stacks::JavaScript) {
                segment.resolve_logs(&project.id, &Attributes::new())?;
            }
            if let Some(job) = segment.into_job(&project.id, exception)? {
                recorded_bytes += job.body.len();
                if allowed.replay {
                    upload.recording(job.body.len());
                    recordings.push(job);
                }
            }
        }
    }
    let outcome = quota.outcome;
    outcome.record(&inserts, &project.id, &events)?;
    inserts.finish()?;
    #[cfg(feature = "pgch")]
    transaction.commit_in_order(&[
        "spans_v2",
        "endpoints_v2",
        "tasks_v2",
        "sessions",
        "exceptions_v2",
        "metric_points",
    ])?;
    #[cfg(not(feature = "pgch"))]
    transaction.commit()?;
    drop(db);
    drop(storing);

    if client {
        monitoring::logs_dropped(outcome.dropped, outcome.saturated);
    }
    if allowed.exceptions {
        monitoring::logs_accepted(messages - outcome.dropped);
    }
    let storing = started.elapsed() - decoded;
    monitoring::ingest_batch("native", "report", decoded, storing, stored, data.len());
    for recording in recordings {
        app.recordings.enqueue(recording);
    }
    register(app, &project.id, metrics);
    events.publish(app, &project.id);
    // Recordings are metered on their own.
    upload.stored(data.len().saturating_sub(recorded_bytes));
    let mut answer = Json(serde_json::Map::new()).into_response();
    if outcome.dropped > 0 {
        let headers = answer.headers_mut();
        headers.insert("X-Traceway-Dropped-Logs", outcome.dropped.into());
    }
    Ok(answer)
}

/// Hands the segments of an upload to the workers that write them.
pub fn recordings(app: &App, project: &Project, data: &[u8]) -> Result<Response> {
    let upload: replay::Upload = decode(data)?;
    if !(1..=MAX_SEGMENTS).contains(&upload.segments.len()) {
        let message = "segments must hold between 1 and 100 recording segments";
        return Err(err(400, message));
    }
    let meter = ext::Upload::new(project.org, &project.id);
    let allowed = meter.allowed;
    if !allowed.replay {
        meter.limited();
        return Ok(Json(serde_json::Map::new()).into_response());
    }
    let (.., framework) = settings(app, &project.id)?;
    let resolve = project.symbols && is_javascript(&framework);
    for mut segment in upload.segments.into_iter().flatten() {
        let exception = id(&segment.exception_id);
        if resolve {
            segment.resolve_logs(&project.id, &upload.debug_ids)?;
        }
        let job = segment.into_job(&project.id, exception)?;
        // Without exceptions on the plan nothing leads to the clip of one outside a session.
        if let Some(job) = job.filter(|job| allowed.exceptions || job.session.is_some()) {
            meter.recording(job.body.len());
            app.recordings.enqueue(job);
        }
    }
    meter.stored(0);
    Ok(Json(serde_json::Map::new()).into_response())
}

/// The types and units of the metrics these SDKs collect themselves.
fn register(app: &App, project: &str, metrics: BTreeSet<String>) {
    let mut names = ingest::Names::default();
    for name in metrics {
        let (kind, unit) = match name.as_str() {
            "go.num_gc" => ("counter", "count"),
            "go.gc_pause" => ("counter", "ns"),
            "cpu.used_pcnt" => ("gauge", "%"),
            "mem.used" | "mem.total" => ("gauge", "MB"),
            "go.go_routines" | "go.heap_objects" => ("gauge", "count"),
            _ => ("gauge", ""),
        };
        names.see(&name, kind, unit);
    }
    names.register(app, project);
}
