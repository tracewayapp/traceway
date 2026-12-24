//! Pieces of the OTLP messages.

use std::time::{SystemTime, UNIX_EPOCH};

use opentelemetry_proto::tonic::common::v1::{
    AnyValue, InstrumentationScope, KeyValue, any_value::Value,
};
use uuid::Uuid;

/// Nanoseconds since 1970.
pub fn now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |elapsed| elapsed.as_nanos() as u64)
}

pub fn value(value: Value) -> Option<AnyValue> {
    Some(AnyValue { value: Some(value) })
}

fn attribute(key: &str, of: Value) -> KeyValue {
    KeyValue {
        key: key.into(),
        value: value(of),
        ..Default::default()
    }
}

pub fn string(key: &str, value: impl Into<String>) -> KeyValue {
    attribute(key, Value::StringValue(value.into()))
}

pub fn int(key: &str, value: i64) -> KeyValue {
    attribute(key, Value::IntValue(value))
}

pub fn double(key: &str, value: f64) -> KeyValue {
    attribute(key, Value::DoubleValue(value))
}

pub fn boolean(key: &str, value: bool) -> KeyValue {
    attribute(key, Value::BoolValue(value))
}

pub fn scope() -> Option<InstrumentationScope> {
    Some(InstrumentationScope {
        name: "traceway".into(),
        version: crate::VERSION.into(),
        ..Default::default()
    })
}

pub fn trace_id() -> [u8; 16] {
    Uuid::new_v4().into_bytes()
}

pub fn span_id() -> [u8; 8] {
    std::array::from_fn({
        let id = trace_id();
        move |i| id[i]
    })
}
