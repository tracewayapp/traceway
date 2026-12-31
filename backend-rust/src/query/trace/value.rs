//! What TraceQL computes with.

use base64::{Engine, engine::general_purpose::STANDARD};
use opentelemetry_proto::tonic::common::v1::{AnyValue, any_value};
use prost::Message;
use serde_json::Value as Json;

use crate::{
    ingest::{self, float_text},
    json,
    models::otlp,
    query::units::duration_text,
};

#[derive(Clone, Debug, Default, PartialEq)]
pub enum Value {
    /// What a span lacks.
    #[default]
    Nil,
    Text(String),
    Integer(i64),
    Float(f64),
    Boolean(bool),
    /// In nanoseconds.
    Duration(i64),
    /// The number OpenTelemetry gives a status or a span kind.
    Status(i64),
    Kind(i64),
    Array(Vec<Value>),
}

const STATUSES: [&str; 3] = ["unset", "ok", "error"];
const KINDS: [&str; 6] = [
    "unspecified",
    "internal",
    "server",
    "client",
    "producer",
    "consumer",
];

impl From<&str> for Value {
    fn from(text: &str) -> Self {
        Self::Text(text.to_owned())
    }
}

impl From<Option<&AnyValue>> for Value {
    fn from(value: Option<&AnyValue>) -> Self {
        use any_value::Value as Sent;
        match value.and_then(|value| value.value.as_ref()) {
            Some(Sent::StringValue(text)) => text.as_str().into(),
            Some(Sent::IntValue(number)) => Self::Integer(*number),
            Some(Sent::DoubleValue(number)) => Self::Float(*number),
            Some(Sent::BoolValue(value)) => Self::Boolean(*value),
            Some(Sent::BytesValue(bytes)) => Self::Text(STANDARD.encode(bytes)),
            Some(Sent::ArrayValue(array)) => {
                let items = array.values.iter().map(|item| Some(item).into());
                Self::Array(items.collect())
            }
            Some(Sent::KvlistValue(list)) => {
                let list = list.encode_to_vec();
                let object = otlp::read::<otlp::KeyValueList>(&list);
                let object = object.map(|(list, _)| ingest::json_object(&list.values));
                Self::Text(json::canonical(&object.unwrap_or_default()).unwrap_or_default())
            }
            Some(Sent::StringValueStrindex(_)) | None => Self::Nil,
        }
    }
}

impl Value {
    /// The value a keyword stands for.
    pub fn keyword(word: &str) -> Option<Self> {
        let number = |names: &[&str]| names.iter().position(|name| *name == word);
        match word {
            "true" => Some(Self::Boolean(true)),
            "false" => Some(Self::Boolean(false)),
            "nil" => Some(Self::Nil),
            _ => number(&STATUSES)
                .map(|number| Self::Status(number as i64))
                .or_else(|| number(&KINDS).map(|number| Self::Kind(number as i64))),
        }
    }

    pub fn is_nil(&self) -> bool {
        *self == Self::Nil
    }

    pub fn is_true(&self) -> bool {
        *self == Self::Boolean(true)
    }

    /// The number to compute with, a duration in nanoseconds.
    pub fn number(&self) -> Option<f64> {
        match self {
            Self::Integer(number) | Self::Duration(number) => Some(*number as f64),
            Self::Float(number) => Some(*number),
            _ => None,
        }
    }

    /// The number a metric is made of, a duration in seconds.
    pub fn measure(&self) -> Option<f64> {
        match self {
            Self::Duration(duration) => Some(seconds(*duration)),
            _ => self.number(),
        }
    }

    /// The value as a label or a tag has it.
    pub fn text(&self) -> String {
        let name = |names: &[&str], number: i64| {
            let name = usize::try_from(number).ok().and_then(|n| names.get(n));
            name.map_or_else(|| number.to_string(), |name| (*name).to_owned())
        };
        match self {
            Self::Nil => "nil".into(),
            Self::Text(text) => text.clone(),
            Self::Integer(number) => number.to_string(),
            Self::Float(number) => float_text(*number),
            Self::Boolean(value) => value.to_string(),
            Self::Duration(duration) => duration_text(*duration),
            Self::Status(number) => name(&STATUSES, *number),
            Self::Kind(number) => name(&KINDS, *number),
            Self::Array(_) => json::canonical(&self.json()).unwrap_or_default(),
        }
    }

    fn json(&self) -> Json {
        match self {
            Self::Nil => Json::Null,
            Self::Array(items) => items.iter().map(Self::json).collect(),
            Self::Integer(number) => (*number).into(),
            Self::Float(number) if number.is_finite() => (*number).into(),
            Self::Boolean(value) => (*value).into(),
            _ => self.text().into(),
        }
    }

    /// A text no other value has, whatever its type.
    pub fn key(&self) -> String {
        let kind = match self {
            Self::Nil => 'a',
            Self::Text(_) => 'b',
            Self::Integer(_) => 'c',
            Self::Float(_) => 'd',
            Self::Boolean(_) => 'e',
            Self::Duration(_) => 'f',
            Self::Status(_) => 'g',
            Self::Kind(_) => 'h',
            Self::Array(items) => {
                let keys = items.iter().map(Self::key);
                let keys = keys.map(|key| format!("{}:{key}", key.len()));
                return format!("i{}", keys.collect::<String>());
            }
        };
        format!("{kind}{}", self.text())
    }
}

pub fn seconds(nanoseconds: i64) -> f64 {
    // The whole seconds of a long duration and its fraction are exact only apart.
    (nanoseconds / 1_000_000_000) as f64 + (nanoseconds % 1_000_000_000) as f64 / 1e9
}

#[cfg(test)]
mod tests {
    use std::collections::HashSet;

    use super::Value;

    #[test]
    fn keys_tell_values_of_every_type_apart() {
        let values = [
            Value::Float(f64::NAN),
            Value::Float(f64::INFINITY),
            Value::Integer(1),
            Value::Text("NaN".into()),
            Value::Float(1.),
        ];
        let arrays = values.iter().map(|value| Value::Array(vec![value.clone()]));
        let keys: HashSet<String> = values
            .iter()
            .cloned()
            .chain(arrays)
            .map(|v| v.key())
            .collect();
        assert_eq!(keys.len(), 10);
    }

    #[test]
    fn nested_arrays_are_written_as_json() {
        let inner = Value::Array(vec!["a".into(), Value::Nil, Value::Float(f64::INFINITY)]);
        let outer = Value::Array(vec![inner, Value::Integer(2)]);
        assert_eq!(outer.text(), r#"[["a",null,"+Inf"],2]"#);
    }
}
