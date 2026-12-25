//! Log records, and what the browser and app SDKs report as events among them: errors, sessions
//! and page performance.

#[cfg(feature = "duckdb")]
use std::sync::{
    Mutex, MutexGuard,
    atomic::{AtomicUsize, Ordering},
};

use opentelemetry_proto::tonic::{
    collector::logs::v1::ExportLogsServiceRequest,
    common::v1::KeyValue,
    logs::v1::{LogRecord, ResourceLogs},
};
use serde_json::json;
use uuid::Uuid;

use super::{
    Sender,
    attributes::{attrs, otel_id, otel_time, string_attr, text},
};
use crate::{
    app::App,
    client_logs, client_metrics,
    controllers::sessions,
    db::telemetry::{self, Inserter, Inserts},
    error::Result,
    ext,
    ingest::exceptions::source::Source,
    models::project::TokenProject,
    monitoring,
    notifications::Events,
    sdk, symbols,
};

type Fields = std::collections::BTreeMap<String, String>;

const COLUMNS: &str = "id,project_id,timestamp,trace_id,span_id,trace_flags,severity_text,severity_number,service_name,body,resource_schema_url,resource_attributes,scope_schema_url,scope_name,scope_version,scope_attributes,log_attributes";

/// Stores the records that `outcome` left in `batch`.
pub fn store(
    app: &App,
    sender: &Sender,
    batch: ExportLogsServiceRequest,
    outcome: &client_logs::Outcome,
    meter: &ext::Upload,
) -> Result<()> {
    let project = sender.project;
    let events = Events::new(meter);
    #[cfg(feature = "duckdb")]
    let mut db = connection(app, &batch)?;
    #[cfg(not(feature = "duckdb"))]
    let mut db = app.store()?;
    let transaction = db.transaction()?;
    let rows = Inserts::new(&transaction);
    let mut vitals = vec![];
    let (logs, captures, sessions) = {
        let mut import = Import {
            project,
            kept: meter.allowed.data,
            events: &events,
            rows: &rows,
            logs: Inserter::new(&transaction, "log_records", COLUMNS),
            captures: Default::default(),
            sessions: Default::default(),
        };
        for resource in batch.resource_logs {
            vitals.extend(import.resource(resource)?);
        }
        (import.logs, import.captures, import.sessions)
    };
    logs.finish()?;
    sessions.write(&transaction, &project.id, sender.ip)?;
    outcome.record(&rows, &project.id, &events)?;
    rows.finish()?;
    #[cfg(feature = "pgch")]
    transaction.commit_in_order(&[
        "session_recording_reasons",
        "log_records",
        "sessions",
        "exceptions_v2",
    ])?;
    #[cfg(not(feature = "pgch"))]
    transaction.commit()?;
    drop(db);
    // Only once the upload is stored: a client resends one that failed.
    client_metrics::observe(app, &project.id, sender.ip, sender.country, vitals);
    captures.commit(app, &project.id);
    events.publish(app, &project.id);
    Ok(())
}

struct Import<'a, 'db> {
    project: &'a TokenProject,
    /// Whether the plan stores telemetry. Errors and sessions are stored without it too.
    kept: bool,
    events: &'a Events<'a>,
    rows: &'a Inserts<'db>,
    logs: Inserter<'db>,
    captures: sdk::progress::Captures,
    sessions: sessions::Batch,
}

/// The program that logged.
struct Origin {
    raw: Vec<KeyValue>,
    fields: Fields,
    json: String,
    schema_url: String,
    service: String,
    version: String,
}

/// The library it logged through.
struct Scope {
    name: String,
    version: String,
    attributes: String,
    schema_url: String,
}

impl Import<'_, '_> {
    /// Answers the page performance that a browser reported, with the attributes of its resource.
    fn resource(
        &mut self,
        resource: ResourceLogs,
    ) -> Result<Option<(Fields, Vec<client_metrics::Vital>)>> {
        let raw = resource.resource.unwrap_or_default().attributes;
        let fields = attrs(&raw);
        let origin = Origin {
            json: json!(fields).to_string(),
            schema_url: resource.schema_url,
            service: string_attr(&raw, "service.name").into(),
            version: string_attr(&raw, "service.version").into(),
            fields,
            raw,
        };
        let mut vitals = vec![];
        for group in resource.scope_logs {
            let scope = group.scope.unwrap_or_default();
            let scope = Scope {
                attributes: json!(attrs(&scope.attributes)).to_string(),
                name: scope.name,
                version: scope.version,
                schema_url: group.schema_url,
            };
            for record in group.log_records {
                vitals.extend(self.record(&origin, &scope, record)?);
            }
        }
        Ok((!vitals.is_empty()).then_some((origin.fields, vitals)))
    }

    fn record(
        &mut self,
        origin: &Origin,
        scope: &Scope,
        record: LogRecord,
    ) -> Result<Vec<client_metrics::Vital>> {
        let project = self.project;
        let at = match record.time_unix_nano {
            0 => record.observed_time_unix_nano,
            at => at,
        };
        let mut fields = attrs(&record.attributes);
        let event = event_name(&record, &mut fields);
        let trace = otel_id(&record.trace_id, 16);
        let span = otel_id(&record.span_id, 8);
        let body = record.body.as_ref().map(text).unwrap_or_default();
        let source = Source {
            symbols_enabled: project.symbols,
            client: project.client,
            events: self.events,
            scope: &scope.name,
            project: &project.id,
            trace: &trace,
            span: &span,
            resource: &origin.fields,
            resource_raw: &origin.raw,
            version: &origin.version,
        };
        let debug_ids = symbols::ids(&[&record.attributes, &origin.raw]);
        source.symbolicate_record(&mut fields, debug_ids.as_ref());

        let mut vitals = vec![];
        if self.kept {
            if project.client && event.starts_with("browser.") {
                vitals.extend(client_metrics::vitals(&event, at, &origin.fields, &fields));
            }
            self.captures.observe(&fields);
            if event == "traceway.trigger.fired" {
                let saved =
                    sdk::reasons::record(self.rows.db, &project.id, at, &fields, &origin.fields);
                if let Err(error) = saved {
                    let context = "replay trigger could not be saved";
                    monitoring::capture_error(context, &error);
                }
            }
        }
        self.sessions.record(
            &event,
            at,
            &fields,
            &origin.fields,
            &scope.name,
            &scope.version,
        );
        source.log(
            self.rows,
            at,
            &event,
            &body,
            &mut fields,
            &record.attributes,
        )?;
        if !self.kept {
            return Ok(vitals);
        }
        let severity = u8::try_from(record.severity_number).unwrap_or_default();
        self.logs.add(telemetry::params![
            Uuid::new_v4().to_string(),
            project.id,
            otel_time(at),
            trace,
            span,
            // The low byte holds the W3C trace flags.
            record.flags as u8,
            severity_text(&record.severity_text, severity),
            severity,
            origin.service,
            body,
            origin.schema_url,
            origin.json,
            scope.schema_url,
            scope.name,
            scope.version,
            scope.attributes,
            json!(fields)
        ])?;
        Ok(vitals)
    }
}

/// What the record is an event of, which older SDKs put in an attribute. It is stored as one, since
/// the table has no column for it.
fn event_name(record: &LogRecord, fields: &mut Fields) -> String {
    if record.event_name.is_empty() {
        return fields.get("event.name").cloned().unwrap_or_default();
    }
    let stored = fields.entry("event.name".into()).or_default();
    if stored.is_empty() {
        stored.clone_from(&record.event_name);
    }
    record.event_name.clone()
}

/// OpenTelemetry gives each level four numbers, from 1 on.
fn severity_text(text: &str, number: u8) -> String {
    const LEVELS: [&str; 7] = ["", "TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL"];
    if text.is_empty() {
        LEVELS[usize::from(number.div_ceil(4)).min(LEVELS.len() - 1)].into()
    } else {
        text.to_uppercase()
    }
}

/// Connections that only insert log records, which DuckDB does side by side.
#[cfg(feature = "duckdb")]
pub struct Writers {
    next: AtomicUsize,
    connections: Vec<Mutex<telemetry::Connection>>,
}

#[cfg(feature = "duckdb")]
impl Writers {
    pub fn new(db: &telemetry::Connection) -> anyhow::Result<Self> {
        let cores = std::thread::available_parallelism().map_or(1, usize::from);
        let connections = (0..cores.min(4)).map(|_| Ok(Mutex::new(db.try_clone()?)));
        Ok(Self {
            connections: connections.collect::<anyhow::Result<_>>()?,
            next: AtomicUsize::default(),
        })
    }

    fn acquire(&self) -> MutexGuard<'_, telemetry::Connection> {
        let next = self.next.fetch_add(1, Ordering::Relaxed);
        crate::unwind::connection(&self.connections[next % self.connections.len()])
    }
}

/// Events can upsert sessions or link issues, and such transactions must follow one another.
#[cfg(feature = "duckdb")]
fn connection<'a>(
    app: &'a App,
    batch: &ExportLogsServiceRequest,
) -> Result<MutexGuard<'a, telemetry::Connection>> {
    let scopes = batch.resource_logs.iter().flat_map(|r| &r.scope_logs);
    let mut records = scopes.flat_map(|scope| &scope.log_records);
    let has_events = records.any(|record| {
        let mut attributes = record.attributes.iter();
        !record.event_name.is_empty() || attributes.any(|a| a.key == "event.name")
    });
    match has_events {
        true => app.store(),
        false => Ok(app.log_writers.acquire()),
    }
}
