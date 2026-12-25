//! OpenTelemetry's attributes, ids and times as the columns hold them.

use std::collections::BTreeMap;

use base64::{Engine, engine::general_purpose::STANDARD};
use chrono::DateTime;
use opentelemetry_proto::tonic::common::v1::{AnyValue, KeyValue, any_value::Value as Field};
use serde_json::{Value, json};
use uuid::Uuid;

use crate::{
    json::canonical,
    time::{now, stamp},
};

type Attributes = BTreeMap<String, String>;

const DEBUG_IDS: &str = "traceway.debug_ids";
const SESSION: &str = "session.id";

/// The spelling the session lookups compare with, whatever the SDK wrote.
fn canonical_id(id: &mut String) {
    if let Ok(parsed) = Uuid::parse_str(id) {
        *id = parsed.to_string();
    }
}

pub fn text(value: &AnyValue) -> String {
    match value.value.as_ref() {
        Some(Field::StringValue(text)) => text.clone(),
        Some(Field::IntValue(number)) => number.to_string(),
        Some(Field::DoubleValue(number)) => float_text(*number),
        Some(Field::BoolValue(flag)) => flag.to_string(),
        Some(Field::BytesValue(bytes)) => String::from_utf8_lossy(bytes).into_owned(),
        Some(Field::ArrayValue(_) | Field::KvlistValue(_)) => {
            canonical(&json_value(Some(value))).unwrap_or_default()
        }
        _ => String::new(),
    }
}

/// A float as the text of an attribute, spelled as in every row stored so far.
pub fn float_text(value: f64) -> String {
    if value.is_nan() {
        return "NaN".into();
    }
    if value.is_infinite() {
        return if value > 0.0 { "+Inf" } else { "-Inf" }.into();
    }
    let scientific = format!("{value:e}");
    let (digits, power) = scientific.split_once('e').unwrap_or((&scientific, "0"));
    match power.parse::<i32>() {
        Ok(-4..6) => value.to_string(),
        Ok(power) => format!("{digits}e{power:+03}"),
        Err(_) => scientific,
    }
}

/// Bytes are base64, and a number JSON does not know is its text.
pub fn json_value(value: Option<&AnyValue>) -> Value {
    match value.and_then(|value| value.value.as_ref()) {
        Some(Field::StringValue(text)) => json!(text),
        Some(Field::IntValue(number)) => json!(number),
        Some(Field::DoubleValue(number)) if number.is_finite() => json!(number),
        Some(Field::DoubleValue(number)) => json!(float_text(*number)),
        Some(Field::BoolValue(flag)) => json!(flag),
        Some(Field::BytesValue(bytes)) => json!(STANDARD.encode(bytes)),
        Some(Field::ArrayValue(list)) => {
            let items = list.values.iter();
            items.map(|item| json_value(Some(item))).collect()
        }
        Some(Field::KvlistValue(list)) => json_object(&list.values),
        _ => Value::Null,
    }
}

pub fn json_object(attributes: &[KeyValue]) -> Value {
    let fields = attributes.iter();
    let fields: BTreeMap<_, _> = fields
        .map(|field| (field.key.clone(), json_value(field.value.as_ref())))
        .collect();
    fields.into_iter().collect()
}

/// The attributes with one value, as text.
pub fn attrs(attributes: &[KeyValue]) -> Attributes {
    let mut fields = Attributes::new();
    for KeyValue { key, value, .. } in attributes {
        let Some(value) = value.as_ref().filter(|_| key != DEBUG_IDS) else {
            continue;
        };
        let scalar = matches!(
            value.value,
            Some(
                Field::StringValue(_)
                    | Field::DoubleValue(_)
                    | Field::BoolValue(_)
                    | Field::IntValue(_)
            )
        );
        if scalar {
            fields.insert(key.clone(), text(value));
        }
    }
    if let Some(session) = fields.get_mut(SESSION) {
        canonical_id(session);
    }
    fields
}

/// All attributes of a span as text. Lists and maps are JSON, bytes base64.
pub fn stored_attrs(attributes: &[KeyValue]) -> Attributes {
    let Value::Object(fields) = typed_attrs(attributes) else {
        return Attributes::new();
    };
    let fields = fields.into_iter();
    fields
        .filter(|(key, value)| key != "exception.stacktrace" && !value.is_null())
        .map(|(key, value)| match value {
            Value::String(text) => (key, text),
            value => (key, canonical(&value).unwrap_or_default()),
        })
        .collect()
}

/// The attributes with their types.
pub fn typed_attrs(attributes: &[KeyValue]) -> Value {
    let mut out = json_object(attributes);
    if let Some(fields) = out.as_object_mut() {
        fields.shift_remove(DEBUG_IDS);
        if let Some(Value::String(session)) = fields.get_mut(SESSION) {
            canonical_id(session);
        }
    }
    out
}

pub fn string_attr<'a>(attributes: &'a [KeyValue], key: &str) -> &'a str {
    let mut found = attributes.iter().filter(|attribute| attribute.key == key);
    found
        .find_map(
            |attribute| match attribute.value.as_ref()?.value.as_ref()? {
                Field::StringValue(text) => Some(text.as_str()),
                _ => None,
            },
        )
        .unwrap_or_default()
}

/// The time of a record in nanoseconds. Past 2262 no column holds it, and one such row would refuse
/// the whole insert, so it wraps around as it does in a signed number.
pub fn otel_time(nanos: u64) -> String {
    const FIRST_WHOLE_SECOND: i64 = i64::MIN / 1_000_000_000 * 1_000_000_000;
    let nanos = nanos.cast_signed().max(FIRST_WHOLE_SECOND);
    stamp(DateTime::from_timestamp_nanos(nanos))
}

/// When something happened by a device's clock, in nanoseconds. A clock that is not set, or set past
/// what the stores can hold, is no use: then it has just happened.
pub fn received_at(nanos: u64) -> String {
    if nanos == 0 || nanos > u64::from(u32::MAX) * 1_000_000_000 {
        now()
    } else {
        otel_time(nanos)
    }
}

/// An id of `length` bytes as hex. Empty when it is of another length or only zeros.
pub fn otel_id(id: &[u8], length: usize) -> String {
    if id.len() == length && id.iter().any(|byte| *byte != 0) {
        hex::encode(id)
    } else {
        String::new()
    }
}
