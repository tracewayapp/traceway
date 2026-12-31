//! Traces for the tests, made of the rows storage would have.

use std::{collections::HashMap, time::Duration};

use opentelemetry_proto::tonic::{
    common::v1::{AnyValue, ArrayValue, InstrumentationScope, KeyValue, any_value::Value},
    resource::v1::Resource,
    trace::v1::{
        ResourceSpans, ScopeSpans, Span, Status,
        span::{Event, Link, SpanKind},
        status::StatusCode,
    },
};
use prost::Message;

use super::{
    Deadline,
    tree::{Trace, TraceRows},
};
use crate::models::traceql::SpanRow;

pub const BASE: u64 = 1_700_000_000_000_000_000;

pub fn attribute(key: &str, value: Value) -> KeyValue {
    KeyValue {
        key: key.into(),
        value: Some(AnyValue { value: Some(value) }),
        ..Default::default()
    }
}

pub fn text(key: &str, value: &str) -> KeyValue {
    attribute(key, Value::StringValue(value.into()))
}

pub fn integer(key: &str, value: i64) -> KeyValue {
    attribute(key, Value::IntValue(value))
}

pub fn texts(key: &str, values: &[&str]) -> KeyValue {
    let value = |text: &&str| AnyValue {
        value: Some(Value::StringValue((*text).into())),
    };
    let values = values.iter().map(value).collect();
    attribute(key, Value::ArrayValue(ArrayValue { values }))
}

/// A span of a trace, with its parent as an index into the spans of the trace.
#[derive(Clone, Default)]
pub struct TestSpan {
    pub name: &'static str,
    pub service: &'static str,
    pub parent: Option<usize>,
    pub start_ms: u64,
    pub dur_ms: u64,
    pub status: StatusCode,
    pub kind: SpanKind,
    pub attrs: Vec<KeyValue>,
    pub events: Vec<Event>,
    pub links: Vec<Link>,
    pub resource: Vec<KeyValue>,
}

pub fn deadline() -> Deadline {
    Deadline::after(Duration::from_secs(60))
}

fn row(i: usize, span: &TestSpan) -> SpanRow {
    let id = |i: usize| format!("{:016x}", i + 1);
    let start = BASE + span.start_ms * 1_000_000;
    let otlp = Span {
        trace_id: [&[0; 15][..], &[1]].concat(),
        name: span.name.into(),
        kind: span.kind.into(),
        start_time_unix_nano: start,
        end_time_unix_nano: start + span.dur_ms * 1_000_000,
        attributes: span.attrs.clone(),
        events: span.events.clone(),
        links: span.links.clone(),
        status: Some(Status {
            code: span.status.into(),
            ..Default::default()
        }),
        ..Default::default()
    };
    let service = text("service.name", span.service);
    let payload = ResourceSpans {
        resource: Some(Resource {
            attributes: [&[service][..], &span.resource].concat(),
            ..Default::default()
        }),
        scope_spans: vec![ScopeSpans {
            scope: Some(InstrumentationScope {
                name: "test".into(),
                ..Default::default()
            }),
            spans: vec![otlp],
            ..Default::default()
        }],
        ..Default::default()
    };
    SpanRow {
        span_id: id(i),
        parent_span_id: span.parent.map(id).unwrap_or_default(),
        payload: payload.encode_to_vec(),
        ..Default::default()
    }
}

pub fn trace(spans: &[TestSpan]) -> Trace {
    let mut rows = TraceRows::default();
    for (i, span) in spans.iter().enumerate() {
        rows.add(row(i, span));
    }
    rows.into_trace(deadline(), &HashMap::new()).unwrap()
}

/// A request with two queries, one of them failed, a cache read and a job it started.
pub fn request() -> Trace {
    trace(&[
        TestSpan {
            name: "GET /orders",
            service: "api",
            parent: None,
            dur_ms: 300,
            kind: SpanKind::Server,
            attrs: vec![text("http.route", "/orders")],
            resource: vec![text("env", "prod")],
            ..Default::default()
        },
        TestSpan {
            name: "SELECT",
            service: "api",
            parent: Some(0),
            start_ms: 10,
            dur_ms: 30,
            kind: SpanKind::Client,
            attrs: vec![text("db.system", "postgresql")],
            ..Default::default()
        },
        TestSpan {
            name: "SELECT",
            service: "api",
            parent: Some(0),
            start_ms: 50,
            dur_ms: 120,
            kind: SpanKind::Client,
            status: StatusCode::Error,
            attrs: vec![text("db.system", "postgresql")],
            events: vec![Event {
                name: "exception".into(),
                time_unix_nano: BASE + 100_000_000,
                attributes: vec![text("exception.message", "deadlock detected")],
                ..Default::default()
            }],
            ..Default::default()
        },
        TestSpan {
            name: "pool.acquire",
            service: "api",
            parent: Some(2),
            start_ms: 51,
            dur_ms: 5,
            kind: SpanKind::Internal,
            ..Default::default()
        },
        TestSpan {
            name: "cache.get",
            service: "api",
            parent: Some(0),
            start_ms: 200,
            dur_ms: 2,
            kind: SpanKind::Client,
            attrs: vec![integer("http.status_code", 200)],
            ..Default::default()
        },
        TestSpan {
            name: "process",
            service: "worker",
            parent: Some(0),
            start_ms: 250,
            dur_ms: 40,
            kind: SpanKind::Consumer,
            attrs: vec![integer("http.status_code", 500), texts("tags", &["a", "b"])],
            ..Default::default()
        },
    ])
}
