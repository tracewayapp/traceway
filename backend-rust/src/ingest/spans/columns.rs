//! The JSON columns of `spans_v2`, whose bytes are the same whichever server wrote them.

use opentelemetry_proto::tonic::{
    common::v1::KeyValue,
    trace::v1::span::{Event, Link},
};
use serde::Serialize;
use serde_json::{Value, json};

use crate::{
    error::{Result, internal},
    ingest::typed_attrs,
    json::canonical,
};

pub fn column<T: Serialize>(value: &T) -> Result<String> {
    canonical(value).map_err(internal)
}

pub fn metadata(attributes: &[KeyValue], dropped: u32) -> Value {
    let mut metadata = json!({"attributes": typed_attrs(attributes)});
    if dropped > 0 {
        metadata["droppedAttributesCount"] = json!(dropped);
    }
    metadata
}

pub fn events(events: &[Event]) -> Result<String> {
    let rows = events.iter().map(|event| {
        json!({
            "time_unix_nano": event.time_unix_nano,
            "name": event.name,
            "attributes": typed_attrs(&event.attributes),
            "dropped_attributes_count": event.dropped_attributes_count,
        })
    });
    column(&rows.collect::<Vec<_>>())
}

pub fn links(links: &[Link]) -> Result<String> {
    let rows = links.iter().map(|link| {
        json!({
            "trace_id": hex::encode(&link.trace_id),
            "span_id": hex::encode(&link.span_id),
            "trace_state": link.trace_state,
            "flags": link.flags,
            "attributes": typed_attrs(&link.attributes),
            "dropped_attributes_count": link.dropped_attributes_count,
        })
    });
    column(&rows.collect::<Vec<_>>())
}

#[cfg(test)]
mod tests {
    use opentelemetry_proto::tonic::common::v1::{AnyValue, ArrayValue, any_value::Value as Field};

    use super::*;
    use crate::ingest::stored_attrs;

    fn attribute(key: &str, value: Field) -> KeyValue {
        KeyValue {
            key: key.into(),
            value: Some(AnyValue { value: Some(value) }),
            ..Default::default()
        }
    }

    #[test]
    fn attributes_are_stored_in_one_spelling() {
        let list = [Field::IntValue(1), Field::DoubleValue(f64::NAN)]
            .map(|value| AnyValue { value: Some(value) });
        let attributes = vec![
            attribute("big", Field::DoubleValue(1e6)),
            attribute("small", Field::DoubleValue(1e-7)),
            attribute("inf", Field::DoubleValue(f64::INFINITY)),
            attribute("html", Field::StringValue("<a>".into())),
            attribute(
                "list",
                Field::ArrayValue(ArrayValue {
                    values: list.into(),
                }),
            ),
            attribute("traceway.debug_ids", Field::StringValue("{}".into())),
        ];
        let text =
            r#"{"big":1000000,"html":"\u003ca\u003e","inf":"+Inf","list":[1,"NaN"],"small":1e-7}"#;
        assert_eq!(column(&typed_attrs(&attributes)).unwrap(), text);
        let stored = stored_attrs(&attributes);
        let stored: Vec<_> = stored
            .iter()
            .map(|(key, value)| (key.as_str(), value.as_str()))
            .collect();
        let expected = [
            ("big", "1000000"),
            ("html", "<a>"),
            ("inf", "+Inf"),
            ("list", r#"[1,"NaN"]"#),
            ("small", "1e-7"),
        ];
        assert_eq!(stored, expected);
        let event = Event {
            time_unix_nano: 5,
            name: "e".into(),
            attributes: attributes.clone(),
            dropped_attributes_count: 2,
        };
        assert_eq!(
            events(&[event]).unwrap(),
            format!(
                r#"[{{"time_unix_nano":5,"name":"e","attributes":{text},"dropped_attributes_count":2}}]"#
            )
        );
        let link = Link {
            trace_id: vec![1],
            span_id: vec![2],
            ..Default::default()
        };
        assert_eq!(
            links(&[link]).unwrap(),
            r#"[{"trace_id":"01","span_id":"02","trace_state":"","flags":0,"attributes":{},"dropped_attributes_count":0}]"#
        );
        assert_eq!(
            column(&metadata(&[], 3)).unwrap(),
            r#"{"attributes":{},"droppedAttributesCount":3}"#
        );
    }
}
