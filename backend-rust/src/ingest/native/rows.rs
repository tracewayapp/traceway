//! The rows a report is stored as.

use std::net::IpAddr;

use chrono::{DateTime, Utc};
use serde_json::json;
use uuid::Uuid;

use super::{
    report::{self, Exception, Metric, Run, Session, id},
    span::Span,
};
use crate::{
    db::telemetry::{Field, Inserts, Map},
    error::{Result, internal},
    notifications,
    repositories::telemetry::{
        endpoints::{self, NewRequest},
        issues::{self, NewOccurrence},
        metric_points,
        sessions::{self, NewSession},
        tasks::{self, NewRun},
    },
    services::fingerprint,
    symbols,
    time::stamp,
};

/// `SPAN_KIND_INTERNAL` and `SPAN_KIND_SERVER` of OpenTelemetry.
const INTERNAL: i32 = 1;
const SERVER: i32 = 2;
/// `STATUS_CODE_ERROR`.
const FAILED: i32 = 2;

/// How the stack traces of a project become readable.
pub enum Stacks<'a> {
    /// They are, or nothing was uploaded to read them with.
    Readable,
    JavaScript,
    /// `ios` or `flutter`.
    Dwarf(&'a str),
    /// The build whose mapping file names what R8 renamed.
    Android(&'a str),
}

impl Stacks<'_> {
    pub fn resolve(&self, project: &str, exception: &mut Exception) {
        let stack = &exception.stack_trace;
        exception.stack_trace = match self {
            Self::Readable => return,
            Self::JavaScript => symbols::resolve(project, stack, Some(&exception.debug_ids)),
            Self::Dwarf(platform) => symbols::dwarf::resolve(project, stack, platform),
            Self::Android(build) => symbols::android(project, build, stack),
        };
    }
}

pub struct Rows<'a, 'db> {
    pub inserts: &'a Inserts<'db>,
    pub events: &'a notifications::Events<'a>,
    pub project: &'a str,
    pub server: &'a str,
    pub version: &'a str,
    pub ip: IpAddr,
}

impl Rows<'_, '_> {
    /// A run is the root span of a trace, with its steps under it, and an endpoint or a task.
    pub fn run(&self, run: Run, id: Uuid) -> Result<()> {
        let trace = id.simple().to_string();
        let at = recorded(run.recorded_at);
        let attributes = Map::from(&run.attributes);
        let attributes = Field::Map(&attributes);
        if run.is_task {
            tasks::insert(
                self.inserts,
                NewRun {
                    id: Field::Id(id),
                    project: self.project,
                    trace: Field::Text(&trace),
                    span: Field::Text(&trace),
                    parent: None,
                    task: &run.endpoint,
                    duration: run.duration,
                    recorded_at: Field::Text(&at),
                    client_ip: &run.client_ip,
                    attributes,
                    version: self.version,
                    server: self.server,
                },
            )?;
        } else {
            // Scanners ask for any number of paths that do not exist.
            let endpoint = match run.status_code {
                404 => "UNMATCHED",
                _ => &run.endpoint,
            };
            let stream = run.attributes.get("traceway.is_stream");
            endpoints::insert(
                self.inserts,
                NewRequest {
                    id: Field::Id(id),
                    project: self.project,
                    trace: Field::Text(&trace),
                    span: Field::Text(&trace),
                    parent: None,
                    endpoint,
                    duration: run.duration,
                    recorded_at: Field::Text(&at),
                    status: run.status_code.clamp(0, i16::MAX.into()) as i16,
                    body_size: run.body_size.clamp(0, i32::MAX.into()) as i32,
                    client_ip: &run.client_ip,
                    attributes,
                    version: self.version,
                    server: self.server,
                    is_stream: stream.is_some_and(|stream| stream == "true"),
                },
            )?;
        }
        Span {
            trace: &trace,
            id: &trace,
            parent: "",
            name: &run.endpoint,
            kind: if run.is_task { INTERNAL } else { SERVER },
            status: if run.status_code >= 500 { FAILED } else { 0 },
            service: self.server,
            start: nanos(run.recorded_at),
            duration: run.duration,
            attributes: run.attributes,
        }
        .insert(self.inserts, self.project)?;
        for step in run.spans {
            let own = report::id(&step.id).unwrap_or_else(Uuid::new_v4);
            let parent = report::id(&step.parent_span_id).unwrap_or(id);
            Span {
                trace: &trace,
                id: &own.simple().to_string(),
                parent: &parent.simple().to_string(),
                name: &step.name,
                kind: 0,
                status: 0,
                service: self.server,
                start: nanos(step.start_time),
                duration: step.duration,
                attributes: step.attributes,
            }
            .insert(self.inserts, self.project)?;
        }
        Ok(())
    }

    /// `client` says that they are of a browser or an app, whose SDKs came in two generations.
    pub fn sessions(&self, reported: Vec<Session>, client: bool) -> Result<()> {
        let ip = self.ip.to_string();
        let sessions = reported.into_iter().map(|session| {
            let start = session.started_at.unwrap_or_else(Utc::now);
            let lasted = session.ended_at.map(|end| end - start);
            let mut attrs = session.attributes;
            attrs.insert("client.ip".into(), ip.clone());
            if client {
                attrs.insert("traceway.sdk.generation".into(), "1".into());
            }
            NewSession {
                id: Uuid::parse_str(&session.id)
                    .unwrap_or_else(|_| Uuid::new_v4())
                    .to_string(),
                start,
                end: session.ended_at,
                duration: lasted
                    .and_then(|lasted| lasted.num_nanoseconds())
                    .map_or(0, |lasted| lasted.max(0)),
                attrs,
                version: self.version.into(),
                server: self.server.into(),
            }
        });
        let store = self.inserts.store();
        let store = store.ok_or_else(|| internal("sessions replace stored ones"))?;
        sessions::save(store, self.project, sessions.collect(), &ip)
    }

    /// Answers the id of the occurrence.
    pub fn exception(&self, exception: Exception) -> Result<Uuid> {
        let key = Uuid::new_v4();
        let trace = exception.trace_id.as_deref().and_then(id);
        let trace = trace.map_or(String::new(), |id| id.simple().to_string());
        let session = exception
            .session_id
            .and_then(|id| Uuid::parse_str(&id).ok());
        let stack = exception.stack_trace;
        let hash = fingerprint::hash(&stack, exception.is_message);
        issues::insert(
            self.inserts,
            NewOccurrence {
                id: key.to_string(),
                project: self.project,
                trace: &trace,
                span: &trace,
                trace_type: if exception.is_task {
                    "task"
                } else {
                    "endpoint"
                },
                hash: &hash,
                stack: &stack,
                recorded_at: recorded(exception.recorded_at),
                attributes: json!(exception.attributes),
                version: self.version,
                server: self.server,
                is_message: exception.is_message,
                session: session.map(|id| id.to_string()),
            },
        )?;
        self.events
            .add(hash, &stack, self.version, exception.is_message);
        Ok(key)
    }

    pub fn metric(&self, metric: &Metric) -> Result<()> {
        let mut tags = metric.tags.clone();
        if !self.server.is_empty() {
            tags.insert("server_name".into(), self.server.into());
        }
        metric_points::insert(
            self.inserts,
            self.project,
            &metric.name,
            metric.value,
            &tags,
            recorded(metric.recorded_at),
        )
    }
}

/// What does not say when it happened has just happened.
fn recorded(at: Option<DateTime<Utc>>) -> String {
    stamp(at.unwrap_or_else(Utc::now))
}

fn nanos(at: Option<DateTime<Utc>>) -> u64 {
    at.and_then(|at| at.timestamp_nanos_opt())
        .and_then(|nanos| nanos.try_into().ok())
        .unwrap_or_default()
}
