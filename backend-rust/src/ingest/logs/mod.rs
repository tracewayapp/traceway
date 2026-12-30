//! Log records, and what the browser and app SDKs report as events among them: errors, sessions
//! and page performance.

pub mod plain;

use std::{borrow::Cow, cell::OnceCell};

use uuid::Uuid;

use super::{
    Sender,
    attributes::{attrs, otel_id, otel_nanos, string_attr, text},
    sessions,
};
use crate::{
    app::App,
    client_logs, client_metrics,
    db::telemetry::{Common, Inserts, Map, Shared, Target},
    error::Result,
    ext,
    ingest::exceptions::{
        self, STACK,
        stacks::{Resolved, Stacks},
    },
    models::{
        otlp::{InstrumentationScope, KeyValue, LogRecord, LogsRequest, ResourceLogs},
        project::TokenProject,
    },
    monitoring,
    notifications::Events,
    repositories::telemetry::logs::{Logger, NewRecord, Writer},
    sdk::{self, progress::CAPTURE_IDS},
};

type Fields = std::collections::BTreeMap<String, String>;

/// Stores the records that `outcome` left in `batch`.
pub fn store(
    app: &App,
    sender: &Sender,
    batch: &LogsRequest,
    outcome: &client_logs::Outcome,
    meter: &ext::Upload,
) -> Result<()> {
    let project = sender.project;
    let events = Events::new(meter);
    let resolved = Resolved::default();
    look_up_stacks(&resolved, project, batch);
    let only_appends = !outcome.has_review() && !has_events(batch);
    let import = |target: Target| -> Result<_> {
        let rows = Inserts::new(target);
        let mut vitals = vec![];
        let mut import = Import {
            project,
            resolved: &resolved,
            kept: meter.allowed.data,
            events: &events,
            rows: &rows,
            logs: Writer::new(target),
            captures: Default::default(),
            sessions: Default::default(),
        };
        for resource in &batch.resource_logs {
            vitals.extend(import.resource(resource)?);
        }
        let (captures, sessions) = (import.captures, import.sessions);
        import.logs.finish()?;
        outcome.record(&rows, &project.id, &events)?;
        rows.finish()?;
        Ok((vitals, captures, sessions))
    };
    const TABLES: [&str; 4] = [
        "session_recording_reasons",
        "log_records",
        "sessions",
        "exceptions_v2",
    ];
    let (vitals, captures) = match only_appends {
        true => app.append(&TABLES, |target| {
            let (vitals, captures, _) = import(target)?;
            Ok((vitals, captures))
        }),
        false => app.write(&TABLES, |transaction| {
            let (vitals, captures, sessions) = import(transaction.into())?;
            sessions.write(transaction, &project.id, sender.ip)?;
            events.before_commit(transaction, &project.id);
            Ok((vitals, captures))
        }),
    }?;
    // Only once the upload is stored: a client resends one that failed.
    client_metrics::observe(app, &project.id, sender.ip, sender.country, vitals);
    captures.commit(app, &project.id);
    events.publish(app, &project.id);
    Ok(())
}

fn look_up_stacks(resolved: &Resolved, project: &TokenProject, batch: &LogsRequest) {
    for resource in &batch.resource_logs {
        let about = resource.resource.as_ref();
        for group in &resource.scope_logs {
            let stacks = Stacks {
                resolved,
                symbols_enabled: project.symbols,
                project: &project.id,
                scope: group.scope.as_ref().map_or("", |scope| scope.name),
                resource: about.map(|about| &*about.attributes).unwrap_or_default(),
            };
            for record in &group.log_records {
                let event = match record.event_name {
                    "" => string_attr(&record.attributes, "event.name"),
                    name => name,
                };
                stacks.look_up_record(event, &record.attributes);
            }
        }
    }
}

struct Import<'a, 'db> {
    project: &'a TokenProject,
    resolved: &'a Resolved,
    /// Whether the plan stores telemetry. Errors and sessions are stored without it too.
    kept: bool,
    events: &'a Events<'a>,
    rows: &'a Inserts<'db>,
    logs: Writer<'db>,
    captures: sdk::progress::Captures,
    sessions: sessions::Batch,
}

/// The program that logged.
struct Origin<'a> {
    raw: &'a [KeyValue<'a>],
    attributes: Shared<'a>,
    fields: OnceCell<Fields>,
    service: &'a str,
}

impl<'a> Origin<'a> {
    fn of(resource: &'a ResourceLogs<'a>) -> Self {
        let about = resource.resource.as_ref();
        let raw = about.map(|about| &*about.attributes).unwrap_or_default();
        Self {
            raw,
            attributes: attrs(raw).into(),
            fields: OnceCell::new(),
            service: string_attr(raw, "service.name"),
        }
    }

    fn fields(&self) -> &Fields {
        self.fields.get_or_init(|| self.attributes.map.to_fields())
    }
}

impl Import<'_, '_> {
    /// Answers the page performance that a browser reported, with the attributes of its resource.
    fn resource(
        &mut self,
        resource: &ResourceLogs,
    ) -> Result<Option<(Fields, Vec<client_metrics::Vital>)>> {
        let origin = Origin::of(resource);
        let mut vitals = vec![];
        for group in &resource.scope_logs {
            let unnamed = InstrumentationScope::default();
            let scope = group.scope.as_ref().unwrap_or(&unnamed);
            let scope_attributes = attrs(&scope.attributes).into();
            let logger = Logger {
                project: &self.project.id,
                service: origin.service,
                resource_schema_url: resource.schema_url,
                resource: &origin.attributes,
                scope_schema_url: group.schema_url,
                scope_name: scope.name,
                scope_version: scope.version,
                scope: &scope_attributes,
            };
            let logger = logger.into();
            for record in &group.log_records {
                vitals.extend(self.record(&origin, scope, &logger, record)?);
            }
        }
        Ok((!vitals.is_empty()).then(|| (origin.fields().clone(), vitals)))
    }

    fn record(
        &mut self,
        origin: &Origin,
        scope: &InstrumentationScope,
        logger: &Common,
        record: &LogRecord,
    ) -> Result<Vec<client_metrics::Vital>> {
        let at = time(record);
        let mut attributes = attrs(&record.attributes);
        let body = record.body.as_ref().map(text).unwrap_or_default();
        let mut vitals = vec![];
        let mut fields;
        if is_special(record, &attributes) {
            fields = attributes.to_fields();
            vitals = self.special(origin, scope, record, at, &body, &mut fields)?;
            attributes = Map::from(&fields);
        }
        if !self.kept {
            return Ok(vitals);
        }
        add(&mut self.logs, logger, record, &body, &attributes)?;
        Ok(vitals)
    }

    /// What more a record can be than a line of a log. Changes the attributes it is stored with.
    fn special(
        &mut self,
        origin: &Origin,
        scope: &InstrumentationScope,
        record: &LogRecord,
        at: u64,
        body: &str,
        fields: &mut Fields,
    ) -> Result<Vec<client_metrics::Vital>> {
        let project = self.project;
        let event = event_name(record, fields);
        let source = exceptions::source::Source {
            stacks: Stacks {
                resolved: self.resolved,
                symbols_enabled: project.symbols,
                project: &project.id,
                scope: scope.name,
                resource: origin.raw,
            },
            client: project.client,
            events: self.events,
            project: &project.id,
            trace: &hex::encode(otel_id(record.trace_id, 16)),
            span: &hex::encode(otel_id(record.span_id, 8)),
            resource: origin.fields(),
            resource_raw: origin.raw,
            version: string_attr(origin.raw, "service.version"),
        };
        source.stacks.symbolicate_record(fields, &record.attributes);

        let mut vitals = vec![];
        if self.kept {
            if project.client && event.starts_with("browser.") {
                vitals.extend(client_metrics::vitals(&event, at, origin.fields(), fields));
            }
            // What a client says about a capture is not yet what the capture is for.
            if !event.starts_with("traceway.capture.") {
                self.captures
                    .observe(fields.get(CAPTURE_IDS).map(String::as_str));
            }
            if event == "traceway.trigger.fired"
                && let Some(store) = self.rows.store()
            {
                let saved = sdk::reasons::record(store, &project.id, at, fields, origin.fields());
                if let Err(error) = saved {
                    let context = "replay trigger could not be saved";
                    monitoring::capture_error(context, &error);
                }
            }
        }
        self.sessions.record(
            &event,
            at,
            fields,
            origin.fields(),
            scope.name,
            scope.version,
        );
        source.log(self.rows, at, &event, body, fields, &record.attributes)?;
        Ok(vitals)
    }
}

fn time(record: &LogRecord) -> u64 {
    match record.time_unix_nano {
        0 => record.observed_time_unix_nano,
        at => at,
    }
}

fn add(
    logs: &mut Writer,
    logger: &Common,
    record: &LogRecord,
    body: &str,
    attributes: &Map,
) -> Result<()> {
    let severity = u8::try_from(record.severity_number).unwrap_or_default();
    let row = NewRecord {
        id: Uuid::new_v4(),
        at: otel_nanos(time(record)),
        trace: otel_id(record.trace_id, 16),
        span: otel_id(record.span_id, 8),
        // The low byte holds the W3C trace flags.
        trace_flags: record.flags as u8,
        severity_text: &severity_text(record.severity_text, severity),
        severity,
        body,
        attributes,
    };
    Ok(logs.add(logger, row)?)
}

/// The attributes that make more of a record than a line of a log: an event, a stack that symbols may
/// make readable, or a part of a capture.
const SPECIAL: [&str; 3] = ["event.name", STACK, CAPTURE_IDS];

fn is_special(record: &LogRecord, attributes: &Map) -> bool {
    !record.event_name.is_empty() || SPECIAL.iter().any(|key| attributes.get(key).is_some())
}

/// What the record is an event of, which older SDKs put in an attribute. It is stored as one, since
/// the table has no column for it.
fn event_name(record: &LogRecord, fields: &mut Fields) -> String {
    if record.event_name.is_empty() {
        return fields.get("event.name").cloned().unwrap_or_default();
    }
    let stored = fields.entry("event.name".into()).or_default();
    if stored.is_empty() {
        *stored = record.event_name.into();
    }
    record.event_name.into()
}

/// OpenTelemetry gives each level four numbers, from 1 on.
fn severity_text(text: &str, number: u8) -> Cow<'_, str> {
    const LEVELS: [&str; 7] = ["", "TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL"];
    if text.is_empty() {
        LEVELS[usize::from(number.div_ceil(4)).min(LEVELS.len() - 1)].into()
    } else if text.bytes().all(|byte| byte.is_ascii_uppercase()) {
        text.into()
    } else {
        text.to_uppercase().into()
    }
}

/// Whether any of the records is an event, which can write sessions and issues.
fn has_events(batch: &LogsRequest) -> bool {
    let scopes = batch.resource_logs.iter().flat_map(|r| &r.scope_logs);
    let mut records = scopes.flat_map(|scope| &scope.log_records);
    records.any(|record| {
        let mut attributes = record.attributes.iter();
        !record.event_name.is_empty() || attributes.any(|a| a.key == "event.name")
    })
}
