//! Turns the exceptions and messages in uploaded spans and logs into occurrences of issues.

use std::collections::BTreeMap;

use opentelemetry_proto::tonic::{
    common::v1::{KeyValue, any_value::Value as Field},
    trace::v1::Span,
};
use serde_json::json;
use uuid::Uuid;

use super::stack;
use crate::{
    db::telemetry::{Inserts, params},
    error::{Result, internal},
    ingest::spans::{classify::has_exception, storable_time},
    ingest::string_attr,
    notifications::Events,
    services::fingerprint,
    symbols,
    time::now,
};

type Fields = BTreeMap<String, String>;

/// The columns of an occurrence, in the order every writer binds them.
pub const EXCEPTION: &str = "id,project_id,trace_id,span_id,trace_type,exception_hash,stack_trace,recorded_at,attributes,app_version,server_name,is_message,session_id";

const TYPE: &str = "exception.type";
const MESSAGE: &str = "exception.message";
const STACK: &str = "exception.stacktrace";
const ID: &str = "traceway.exception.id";
const LANGUAGE: &str = "telemetry.sdk.language";

fn field<'a>(fields: &'a Fields, key: &str) -> &'a str {
    fields.get(key).map(String::as_str).unwrap_or_default()
}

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

/// Whose stacks need symbols, and which.
#[derive(Clone, Copy, PartialEq, Eq)]
enum Platform {
    JavaScript,
    Android,
    Ios,
    Dart,
    Other,
}

/// Where exceptions come from: the resource and the span they were uploaded with.
pub struct Source<'a> {
    pub events: &'a Events<'a>,
    pub symbols_enabled: bool,
    /// Whether the project is a browser's or an app's.
    pub client: bool,
    pub project: &'a str,
    pub scope: &'a str,
    pub trace: &'a str,
    pub span: &'a str,
    pub resource: &'a Fields,
    pub resource_raw: &'a [KeyValue],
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
    fn language(&self) -> &str {
        string_attr(self.resource_raw, LANGUAGE)
    }

    fn platform(&self) -> Platform {
        match self.language().trim().to_lowercase().as_str() {
            "webjs" | "nodejs" | "javascript" | "typescript" => Platform::JavaScript,
            "android" | "java" | "kotlin" => Platform::Android,
            "ios" | "swift" => Platform::Ios,
            "dart" => Platform::Dart,
            _ => Platform::Other,
        }
    }

    fn resolve_js(&self, stack: String, debug_ids: Option<&Fields>) -> String {
        if !symbols::js(self.language(), self.scope) {
            return stack;
        }
        let canonical = symbols::canonicalize(&stack);
        if self.symbols_enabled {
            symbols::resolve(self.project, &canonical, debug_ids)
        } else {
            canonical
        }
    }

    fn resolve_app(&self, stack: String) -> String {
        if !self.symbols_enabled {
            return stack;
        }
        match self.platform() {
            Platform::Android => {
                let build = string_attr(self.resource_raw, "app.debug.proguard_uuid");
                symbols::android(self.project, build, &stack)
            }
            Platform::Dart => symbols::dwarf::resolve(self.project, &stack, "dart"),
            Platform::Ios => symbols::dwarf::resolve(self.project, &stack, "ios"),
            Platform::JavaScript | Platform::Other => stack,
        }
    }

    /// Stores the language with an exception whose stack is shown by language.
    fn mark_language(&self, attributes: &mut Fields) {
        if matches!(self.platform(), Platform::JavaScript | Platform::Android) {
            attributes.insert(LANGUAGE.into(), self.language().to_owned());
        }
    }

    /// A stored log record carries its exception's stack symbolicated, as the issue shows it.
    pub fn symbolicate_record(&self, fields: &mut Fields, debug_ids: Option<&Fields>) {
        let Some(stack) = fields.get_mut(STACK).filter(|stack| !stack.is_empty()) else {
            return;
        };
        let resolved = self.resolve_js(std::mem::take(stack), debug_ids);
        *stack = if self.platform() == Platform::Ios {
            self.resolve_app(resolved)
        } else {
            resolved
        };
    }

    /// R8 retraces the type and the frames of a stored record together; the issue keeps its own
    /// formatted trace. Says whether that changed anything.
    fn retrace_record(&self, fields: &mut Fields) -> bool {
        let stack = field(fields, STACK);
        if stack.is_empty() || !self.symbols_enabled || self.platform() != Platform::Android {
            return false;
        }
        let exception = Some(field(fields, TYPE)).filter(|name| !name.contains(['\r', '\n']));
        let exception = exception.unwrap_or_default();
        let text = format!("{exception}\n{stack}");
        let retraced = self.resolve_app(text.clone());
        let Some((line, trace)) = retraced
            .split_once('\n')
            .filter(|(_, trace)| retraced != text && !trace.is_empty())
        else {
            return false;
        };
        let known_type = !exception.is_empty() && !line.is_empty();
        fields.insert(STACK.into(), trace.into());
        if known_type {
            fields.insert(TYPE.into(), line.into());
        }
        true
    }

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
            "exception" => {
                let [exception, message, stack] =
                    [TYPE, MESSAGE, STACK].map(|key| field(fields, key));
                Some(self.resolve_app(stack::format(exception, message, stack)))
            }
            "traceway.message" => [body, field(fields, MESSAGE)]
                .into_iter()
                .find(|text| !text.is_empty())
                .map(str::to_owned),
            _ => None,
        };
        let Some(stack) = stack else {
            self.retrace_record(fields);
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
        self.mark_language(&mut attributes);
        if self.retrace_record(fields)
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
        let mut attributes = fields.clone();
        if self.client {
            attributes = client_resource(self.resource);
            attributes.extend(fields.clone());
            attributes.remove(ID);
        }
        self.mark_language(&mut attributes);
        let mut recorded = false;
        for event in &span.events {
            if event.name == "exception" {
                recorded = true;
                let raw = &event.attributes;
                self.span_event(
                    rows,
                    span,
                    event.time_unix_nano,
                    raw,
                    trace_type,
                    &attributes,
                )?;
            }
        }
        if !recorded && has_exception(&span.attributes) {
            let (at, raw) = (span.start_time_unix_nano, &span.attributes);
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
        let [exception, message, stack] = [TYPE, MESSAGE, STACK].map(|key| string_attr(raw, key));
        let stack = stack::honeycomb(exception, message, raw).unwrap_or_else(|| {
            let frames = stack::android_frames(raw).filter(|_| stack.is_empty());
            stack::format(exception, message, frames.as_deref().unwrap_or(stack))
        });
        let debug_ids = symbols::ids(&[raw, &span.attributes, self.resource_raw]);
        let stack = self.resolve_app(self.resolve_js(stack, debug_ids.as_ref()));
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
        rows.add(
            "exceptions_v2",
            EXCEPTION,
            params![
                issue.id.to_string(),
                self.project,
                self.trace,
                self.span,
                issue.trace_type,
                issue.hash,
                issue.stack,
                storable_time(issue.at).unwrap_or_else(now),
                json!(issue.attributes),
                issue.version,
                string_attr(self.resource_raw, "service.name"),
                issue.is_message,
                issue.session
            ],
        )?;
        self.events
            .add(issue.hash, &issue.stack, issue.version, issue.is_message);
        Ok(())
    }
}
