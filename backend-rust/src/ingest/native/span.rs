//! Spans whose ids are UUIDs, stored like the ones OpenTelemetry sends.

use opentelemetry_proto::tonic::{
    common::v1::{AnyValue, InstrumentationScope, KeyValue, any_value},
    resource::v1::Resource,
    trace::v1::{self as otlp, ResourceSpans, ScopeSpans, Status},
};
use prost::Message;
use serde_json::json;
use sha2::{Digest, Sha256};
use uuid::Uuid;

use super::Attributes;
use crate::{db::telemetry, error::Result, ingest};

const ID: &str = "traceway.native.span_id";
const PARENT: &str = "traceway.native.parent_span_id";

const COLUMNS: &str = "span_id,parent_span_id,name,span_kind,status_code,service_name,\
    start_time_unix_nano,end_time_unix_nano,duration,recorded_at,span_attributes,resource,scope,otlp";

/// The ids are hex: 32 digits for a UUID, 16 for one that came from OpenTelemetry.
pub struct Span<'a> {
    pub trace: &'a str,
    pub id: &'a str,
    /// Empty for the root of a trace.
    pub parent: &'a str,
    pub name: &'a str,
    pub kind: i32,
    pub status: i32,
    pub service: &'a str,
    /// In nanoseconds since the epoch, 0 when it is not known.
    pub start: u64,
    pub duration: i64,
    pub attributes: Attributes,
}

impl Span<'_> {
    pub fn insert(mut self, rows: &telemetry::Inserts, project: &str) -> Result<()> {
        let end = self.start.saturating_add_signed(self.duration);
        let payload = self.export(end).encode_to_vec();
        self.attributes.remove("traceway.debug_ids");
        if let Some(session) = self.attributes.get_mut("session.id")
            && let Ok(id) = Uuid::parse_str(session)
        {
            *session = id.to_string();
        }
        let mut resource = Attributes::new();
        if !self.service.is_empty() {
            resource.insert("service.name".into(), self.service.into());
        }
        rows.span(
            project,
            self.trace,
            COLUMNS,
            telemetry::params![
                self.id,
                self.parent,
                self.name,
                self.kind,
                self.status,
                self.service,
                self.start.to_string(),
                end.to_string(),
                self.duration,
                ingest::received_at(self.start),
                json!(self.attributes),
                json!({"attributes": resource}),
                r#"{"attributes":{}}"#,
                payload
            ],
        )?;
        Ok(())
    }

    /// The span as OTLP, for those who export it. Its ids are too long there, so they are hashed
    /// and the real ones added as attributes.
    fn export(&self, end: u64) -> ResourceSpans {
        let own = |key: &str| key == ID || key == PARENT;
        let attributes = self.attributes.iter().filter(|(key, _)| !own(key));
        let mut attributes: Vec<_> = attributes
            .map(|(key, value)| attribute(key, value))
            .collect();
        for (key, id) in [(ID, self.id), (PARENT, self.parent)] {
            if id.len() == 32 {
                attributes.push(attribute(key, id));
            }
        }
        let service = (!self.service.is_empty()).then(|| attribute("service.name", self.service));
        ResourceSpans {
            resource: Some(Resource {
                attributes: service.into_iter().collect(),
                ..Default::default()
            }),
            scope_spans: vec![ScopeSpans {
                scope: Some(InstrumentationScope::default()),
                spans: vec![otlp::Span {
                    trace_id: hex::decode(self.trace).unwrap_or_default(),
                    span_id: export_id(self.id).unwrap_or_default(),
                    parent_span_id: export_id(self.parent).unwrap_or_default(),
                    name: self.name.into(),
                    kind: self.kind,
                    start_time_unix_nano: self.start,
                    end_time_unix_nano: end,
                    attributes,
                    status: (self.status != 0).then(|| Status {
                        code: self.status,
                        ..Default::default()
                    }),
                    ..Default::default()
                }],
                ..Default::default()
            }],
            ..Default::default()
        }
    }
}

/// The eight bytes that stand for `id` in OTLP. Nothing when it is no id.
pub fn export_id(id: &str) -> Option<Vec<u8>> {
    let id = hex::decode(id).ok()?;
    if id.iter().all(|byte| *byte == 0) {
        return None;
    }
    match id.len() {
        8 => Some(id),
        16 => {
            let digest = Sha256::new()
                .chain_update("traceway.native.span-id.v1:")
                .chain_update(&id)
                .finalize();
            Some(digest[..8].to_vec())
        }
        _ => None,
    }
}

fn attribute(key: &str, value: &str) -> KeyValue {
    KeyValue {
        key: key.into(),
        value: Some(AnyValue {
            value: Some(any_value::Value::StringValue(value.into())),
        }),
        ..Default::default()
    }
}
