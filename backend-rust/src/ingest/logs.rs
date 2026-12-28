//! Log records, and what the browser and app SDKs report as events among them: errors, sessions
//! and page performance.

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
    sessions,
};
use crate::{
    app::App,
    client_logs, client_metrics,
    db::telemetry::{Inserts, Target},
    error::{Result, internal},
    ext,
    ingest::exceptions::{
        source::Source,
        stacks::{Resolved, Stacks},
    },
    models::project::TokenProject,
    monitoring,
    notifications::Events,
    repositories::telemetry::logs::{NewRecord, Writer},
    sdk,
};

type Fields = std::collections::BTreeMap<String, String>;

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
    let resolved = Resolved::default();
    look_up_stacks(&resolved, project, &batch);
    let only_appends = !outcome.has_review() && !has_events(&batch);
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
        for resource in batch.resource_logs {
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

fn look_up_stacks(resolved: &Resolved, project: &TokenProject, batch: &ExportLogsServiceRequest) {
    for resource in &batch.resource_logs {
        let about = resource.resource.as_ref();
        for group in &resource.scope_logs {
            let stacks = Stacks {
                resolved,
                symbols_enabled: project.symbols,
                project: &project.id,
                scope: group.scope.as_ref().map_or("", |scope| &scope.name),
                resource: about.map(|about| &*about.attributes).unwrap_or_default(),
            };
            for record in &group.log_records {
                let event = match record.event_name.as_str() {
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
            stacks: Stacks {
                resolved: self.resolved,
                symbols_enabled: project.symbols,
                project: &project.id,
                scope: &scope.name,
                resource: &origin.raw,
            },
            client: project.client,
            events: self.events,
            project: &project.id,
            trace: &trace,
            span: &span,
            resource: &origin.fields,
            resource_raw: &origin.raw,
            version: &origin.version,
        };
        source
            .stacks
            .symbolicate_record(&mut fields, &record.attributes);

        let mut vitals = vec![];
        if self.kept {
            if project.client && event.starts_with("browser.") {
                vitals.extend(client_metrics::vitals(&event, at, &origin.fields, &fields));
            }
            self.captures.observe(&fields);
            if event == "traceway.trigger.fired"
                && let Some(store) = self.rows.store()
            {
                let saved = sdk::reasons::record(store, &project.id, at, &fields, &origin.fields);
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
        self.logs.add(NewRecord {
            id: Uuid::new_v4().to_string(),
            project: &project.id,
            at: otel_time(at),
            trace: &trace,
            span: &span,
            // The low byte holds the W3C trace flags.
            trace_flags: record.flags as u8,
            severity_text: severity_text(&record.severity_text, severity),
            severity,
            service: &origin.service,
            body: &body,
            resource_schema_url: &origin.schema_url,
            resource: &origin.json,
            scope_schema_url: &scope.schema_url,
            scope_name: &scope.name,
            scope_version: &scope.version,
            scope: &scope.attributes,
            attributes: serde_json::to_string(&fields).map_err(internal)?,
        })?;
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

/// Whether any of the records is an event, which can write sessions and issues.
fn has_events(batch: &ExportLogsServiceRequest) -> bool {
    let scopes = batch.resource_logs.iter().flat_map(|r| &r.scope_logs);
    let mut records = scopes.flat_map(|scope| &scope.log_records);
    records.any(|record| {
        let mut attributes = record.attributes.iter();
        !record.event_name.is_empty() || attributes.any(|a| a.key == "event.name")
    })
}
