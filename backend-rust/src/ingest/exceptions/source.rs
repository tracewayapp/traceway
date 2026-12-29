//! Turns the exceptions and messages in uploaded spans and logs into occurrences of issues.

use std::collections::BTreeMap;

use chrono::DateTime;
use serde_json::json;
use uuid::Uuid;

use super::{
    ID, MESSAGE, STACK, TYPE, field,
    stacks::{Stacks, exceptions},
};
use crate::{
    db::telemetry::Inserts,
    error::{Result, internal},
    ingest::{now_nanos, spans::storable_time, string_attr},
    models::otlp::{KeyValue, Span, Value as Field},
    notifications::Events,
    repositories::telemetry::issues::{self, NewOccurrence},
    services::fingerprint,
    time::stamp,
};

type Fields = BTreeMap<String, String>;

/// The attributes of a client's resource that say who and what it is.
pub fn client_resource(resource: &Fields) -> Fields {
    const PREFIXES: [&str; 8] = [
        "browser.",
        "os.",
        "device.",
        "user_agent.",
        "user.",
        "enduser.",
        "session.",
        "deployment.",
    ];
    resource
        .iter()
        .filter(|(key, _)| {
            *key == "service.instance.id" || PREFIXES.iter().any(|prefix| key.starts_with(prefix))
        })
        .map(|(key, value)| (key.clone(), value.clone()))
        .collect()
}

/// The first non-empty session.id decides: one that is not a UUID names no session.
pub fn session_id(sets: &[&[KeyValue]]) -> Option<String> {
    sets.iter()
        .map(|attributes| string_attr(attributes, "session.id"))
        .find(|id| !id.is_empty())
        .and_then(usable_uuid)
        .map(|id| id.to_string())
}

fn usable_uuid(text: &str) -> Option<Uuid> {
    Uuid::parse_str(text).ok().filter(|id| !id.is_nil())
}

/// The id an SDK gave an exception, by which its recordings find it.
fn exception_id(attributes: &[KeyValue]) -> Option<Uuid> {
    usable_uuid(string_attr(attributes, ID))
}

/// Where exceptions come from: the resource and the span they were uploaded with.
pub struct Source<'a> {
    pub events: &'a Events<'a>,
    pub stacks: Stacks<'a>,
    /// Whether the project is a browser's or an app's.
    pub client: bool,
    pub project: &'a str,
    pub trace: &'a str,
    pub span: &'a str,
    pub resource: &'a Fields,
    pub resource_raw: &'a [KeyValue<'a>],
    pub version: &'a str,
}

struct Issue<'a> {
    id: Uuid,
    /// In nanoseconds since 1970.
    at: u64,
    stack: String,
    hash: String,
    is_message: bool,
    trace_type: &'a str,
    attributes: &'a Fields,
    session: Option<String>,
    version: &'a str,
}

impl Source<'_> {
    /// Stores the log record `fields` as an occurrence if `event` names one.
    pub fn log(
        &self,
        rows: &Inserts<'_>,
        at: u64,
        event: &str,
        body: &str,
        fields: &mut Fields,
        raw: &[KeyValue],
    ) -> Result<()> {
        let is_message = event == "traceway.message";
        let stack = match event {
            "exception" => Some(self.stacks.of_record(fields)),
            "traceway.message" => [body, field(fields, MESSAGE)]
                .into_iter()
                .find(|text| !text.is_empty())
                .map(str::to_owned),
            _ => None,
        };
        let Some(stack) = stack else {
            self.stacks.retrace_record(fields);
            return Ok(());
        };
        let mut attributes = if self.client {
            client_resource(self.resource)
        } else {
            Fields::new()
        };
        attributes.extend(fields.clone());
        for key in ["event.name", STACK, ID] {
            attributes.remove(key);
        }
        self.stacks.mark_language(&mut attributes);
        if self.stacks.retrace_record(fields)
            && !is_message
            && let Some(exception) = fields.get(TYPE)
        {
            attributes.insert(TYPE.into(), exception.clone());
        }
        let hash = fingerprint::hash(&stack, is_message);
        // Without an id of its own, a retried upload must still arrive at the same one.
        let id = match exception_id(raw) {
            Some(id) => id,
            None => Uuid::new_v5(
                &Uuid::parse_str(self.project).map_err(internal)?,
                format!("log|{at}|{}|{}|{hash}", self.trace, self.span).as_bytes(),
            ),
        };
        self.write(
            rows,
            Issue {
                id,
                at,
                stack,
                hash,
                is_message,
                trace_type: "",
                attributes: &attributes,
                session: session_id(&[raw, self.resource_raw]),
                version: string_attr(self.resource_raw, "service.version"),
            },
        )
    }

    /// Stores the exceptions on `span`, whose attributes without the stack are `fields`.
    pub fn span_events(
        &self,
        rows: &Inserts<'_>,
        span: &Span,
        trace_type: &str,
        fields: &Fields,
    ) -> Result<()> {
        if !self.events.allowed() {
            return Ok(());
        }
        let mut attributes = fields.clone();
        if self.client {
            attributes = client_resource(self.resource);
            attributes.extend(fields.clone());
            attributes.remove(ID);
        }
        self.stacks.mark_language(&mut attributes);
        for (at, raw) in exceptions(span) {
            self.span_event(rows, span, at, raw, trace_type, &attributes)?;
        }
        Ok(())
    }

    fn span_event(
        &self,
        rows: &Inserts<'_>,
        span: &Span,
        at: u64,
        raw: &[KeyValue],
        trace_type: &str,
        attributes: &Fields,
    ) -> Result<()> {
        let stack = self.stacks.of_event(span, raw);
        let is_message = raw
            .iter()
            .filter(|attribute| attribute.key == "traceway.is_message")
            .find_map(
                |attribute| match attribute.value.as_ref()?.value.as_ref()? {
                    Field::BoolValue(is_message) => Some(*is_message),
                    _ => None,
                },
            )
            .unwrap_or_default();
        self.write(
            rows,
            Issue {
                id: exception_id(raw).unwrap_or_else(Uuid::new_v4),
                at,
                hash: fingerprint::hash(&stack, is_message),
                stack,
                is_message,
                trace_type,
                attributes,
                session: session_id(&[raw, &span.attributes, self.resource_raw]),
                version: self.version,
            },
        )
    }

    fn write(&self, rows: &Inserts<'_>, issue: Issue<'_>) -> Result<()> {
        if !self.events.allowed() {
            return Ok(());
        }
        issues::insert(
            rows,
            NewOccurrence {
                id: issue.id.to_string(),
                project: self.project,
                trace: self.trace,
                span: self.span,
                trace_type: issue.trace_type,
                hash: &issue.hash,
                stack: &issue.stack,
                recorded_at: stamp(DateTime::from_timestamp_nanos(
                    storable_time(issue.at).unwrap_or_else(now_nanos),
                )),
                attributes: json!(issue.attributes),
                version: issue.version,
                server: string_attr(self.resource_raw, "service.name"),
                is_message: issue.is_message,
                session: issue.session,
            },
        )?;
        self.events
            .add(issue.hash, &issue.stack, issue.version, issue.is_message);
        Ok(())
    }
}
