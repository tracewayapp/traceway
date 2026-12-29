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

use serde::de::DeserializeOwned;
use serde_json::Value;
use uuid::Uuid;

use crate::{
    app::App,
    client_logs,
    db::telemetry::{Inserts, Target},
    error::{Result, err},
    ext, ingest, json,
    models::project::TokenProject,
    monitoring, notifications, recordings,
    repositories::{telemetry::endpoints::Server, transactional::projects},
    sdk,
};
use report::{Exception, Report, Run, id};
use rows::{Rows, Stacks};

pub use healthcheck::{is_healthcheck, is_healthcheck_path};
pub use span::{Span, export_id};

type Attributes = BTreeMap<String, String>;

const MAX_SEGMENTS: usize = 100;

/// What ingest asks of a project besides its token, as it is remembered between uploads.
pub type Settings = (bool, Value, String);

fn settings(app: &App, project: &str) -> Result<Settings> {
    app.known.native.or_last(project, || {
        let db = app.lookup()?;
        Ok(projects::healthchecks_and_framework(&db, project)?)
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

/// Stores a report, all of it or nothing, and answers how many of its messages it dropped.
pub fn report(app: &App, project: &TokenProject, ip: IpAddr, data: &[u8]) -> Result<usize> {
    let started = Instant::now();
    let mut report: Report = monitoring::spanned("decoding the report", &[], || decode(data))?;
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

    let stacks = match framework.as_str() {
        "android" => Stacks::Android(&report.proguard_uuid),
        _ if !project.symbols => Stacks::Readable,
        "flutter" | "ios" => Stacks::Dwarf(&framework),
        framework if is_javascript(framework) => Stacks::JavaScript,
        _ => Stacks::Readable,
    };
    // Symbols may have to come from a bucket, and with the store taken every upload waits for them.
    for frame in &mut report.collection_frames {
        frame.stack_traces.retain(|exception| {
            let Exception {
                session_id,
                attributes,
                is_message,
                ..
            } = exception;
            let over_quota =
                client && *is_message && !quota.keep(ip, session_id.as_deref(), attributes);
            !over_quota && allowed.exceptions
        });
        for exception in &mut frame.stack_traces {
            stacks.resolve(&project.id, exception);
        }
        if matches!(stacks, Stacks::JavaScript) {
            for segment in &mut frame.session_recordings {
                segment.resolve_logs(&project.id, &Attributes::new())?;
            }
        }
    }

    let storing = monitoring::span("storing the report");
    let events = notifications::Events::new(&upload);
    let only_appends = !quota.has_review()
        && report.collection_frames.iter().all(|frame| {
            frame.stack_traces.is_empty()
                && frame.sessions.is_empty()
                && frame.session_recordings.is_empty()
        });
    let outcome = quota.outcome;
    let import = |target: Target| -> Result<_> {
        let inserts = Inserts::new(target);
        let server = Server {
            project: &project.id,
            version: &report.app_version,
            name: &report.server_name,
        };
        let rows = Rows {
            inserts: &inserts,
            common: &server.into(),
            events: &events,
            project: &project.id,
            server: &report.server_name,
            version: &report.app_version,
            ip,
        };
        let mut imported = Imported::default();
        let mut clips = HashMap::new();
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
                imported.stored += 2 + run.spans.len();
                rows.run(run, trace)?;
            }
            if !frame.sessions.is_empty() {
                rows.sessions(frame.sessions, client)?;
            }
            for exception in frame.stack_traces {
                imported.stored += 1;
                let clip = exception.session_recording_id.clone();
                let key = rows.exception(exception)?;
                clips.extend(clip.map(|clip| (clip, key)));
            }
            if allowed.data {
                for metric in frame.metrics {
                    imported.stored += 1;
                    rows.metric(&metric)?;
                    imported.metrics.insert(metric.name);
                }
            }
            for segment in frame.session_recordings {
                let exception = clips.get(&segment.exception_id).copied();
                if let Some(job) = segment.into_job(&project.id, exception)? {
                    imported.recorded_bytes += job.body.len();
                    if allowed.replay {
                        upload.recording(job.body.len());
                        imported.recordings.push(job);
                    }
                }
            }
        }
        outcome.record(&inserts, &project.id, &events)?;
        inserts.finish()?;
        Ok(imported)
    };
    const TABLES: [&str; 6] = [
        "spans_v2",
        "endpoints_v2",
        "tasks_v2",
        "sessions",
        "exceptions_v2",
        "metric_points",
    ];
    let Imported {
        stored,
        metrics,
        recordings,
        recorded_bytes,
    } = match only_appends {
        true => app.append(&TABLES, import),
        false => app.write(&TABLES, |transaction| {
            let imported = import(transaction.into())?;
            events.before_commit(transaction, &project.id);
            Ok(imported)
        }),
    }?;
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
    Ok(outcome.dropped)
}

/// What an upload had in it.
#[derive(Default)]
struct Imported {
    /// How many rows it became.
    stored: usize,
    metrics: BTreeSet<String>,
    recordings: Vec<recordings::Job>,
    recorded_bytes: usize,
}

/// Hands the segments of an upload to the workers that write them.
pub fn recordings(app: &App, project: &TokenProject, data: &[u8]) -> Result<()> {
    let upload: replay::Upload = decode(data)?;
    if !(1..=MAX_SEGMENTS).contains(&upload.segments.len()) {
        let message = "segments must hold between 1 and 100 recording segments";
        return Err(err(400, message));
    }
    let meter = ext::Upload::new(project.org, &project.id);
    let allowed = meter.allowed;
    if !allowed.replay {
        meter.limited();
        return Ok(());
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
    Ok(())
}

/// The types and units of the metrics these SDKs collect themselves.
fn register(app: &App, project: &str, metrics: BTreeSet<String>) {
    let mut names = ingest::Names::default();
    for name in &metrics {
        let (kind, unit) = match name.as_str() {
            "go.num_gc" => ("counter", "count"),
            "go.gc_pause" => ("counter", "ns"),
            "cpu.used_pcnt" => ("gauge", "%"),
            "mem.used" | "mem.total" => ("gauge", "MB"),
            "go.go_routines" | "go.heap_objects" => ("gauge", "count"),
            _ => ("gauge", ""),
        };
        names.see(name.as_str(), kind, unit);
    }
    names.register(app, project);
}
