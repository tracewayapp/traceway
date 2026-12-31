//! The ids of the V2 tables, which are hex as on the wire, for rows that were stored under UUIDs. They
//! follow from the old row alone: a day that is moved again finds what it has written before.

use chrono::{DateTime, Utc};
use uuid::Uuid;

use crate::repositories::telemetry::legacy_traces::Attributes;

/// Attributes with which the old ingest kept the ids of a span from OpenTelemetry.
const KEPT_IDS: &str = "traceway.otel.";
const KEPT_TRACE: &str = "traceway.otel.trace_id";

/// The left half of a UUID that stands for a span id of 16 digits.
const PADDING: &str = "0000000000000000";

pub fn hex(id: Uuid) -> String {
    id.simple().to_string()
}

fn normalize(id: &str) -> String {
    id.trim().replace('-', "").to_lowercase()
}

/// A trace id in its V2 form, if it is one.
pub fn trace_id(id: &str) -> Option<String> {
    let id = normalize(id);
    let is_valid = id.len() == 32
        && id.bytes().all(|byte| byte.is_ascii_hexdigit())
        && id.bytes().any(|byte| byte != b'0');
    is_valid.then_some(id)
}

/// A span id in its V2 form: 16 digits for one from OpenTelemetry, 32 for a native one, and nothing for
/// none.
pub fn span_id(id: &str) -> String {
    let id = normalize(id);
    if id.bytes().all(|byte| byte == b'0') {
        return String::new();
    }
    match id.strip_prefix(PADDING) {
        Some(short) if id.len() == 32 => short.into(),
        _ => id,
    }
}

/// The id of a row. One that was stored without gets an id made of what it holds.
pub fn row_id(id: Uuid, project: Uuid, at: DateTime<Utc>, duration: i64, name: &str) -> Uuid {
    if !id.is_nil() {
        return id;
    }
    let content = format!("{}|{duration}|{name}", nanoseconds(at));
    Uuid::new_v5(&project, content.as_bytes())
}

/// The trace a run belongs to: the one it came with, the one it was linked to, or one of its own.
pub fn trace_of(attributes: &Attributes, distributed: &str, id: Uuid) -> String {
    attributes
        .get(KEPT_TRACE)
        .and_then(|id| trace_id(id))
        .or_else(|| trace_id(distributed))
        .unwrap_or_else(|| hex(id))
}

/// The attributes without the ids, which have columns of their own now.
pub fn without_ids(mut attributes: Attributes) -> Attributes {
    attributes.retain(|key, _| !key.starts_with(KEPT_IDS));
    attributes
}

pub fn nanoseconds(time: DateTime<Utc>) -> i64 {
    time.timestamp_nanos_opt().unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn span_ids_lose_their_padding() {
        for (id, expected) in [
            ("00000000-0000-0000-1234-56789abcdef0", "123456789abcdef0"),
            ("00000000000000000000000000000000", ""),
            ("", ""),
            (
                "6F9619FF-8B86-D011-B42D-00C04FC964FF",
                "6f9619ff8b86d011b42d00c04fc964ff",
            ),
        ] {
            assert_eq!(span_id(id), expected, "{id}");
        }
    }

    #[test]
    fn a_row_without_an_id_always_gets_the_same() {
        let project = Uuid::parse_str("11111111-2222-3333-4444-555555555555").unwrap();
        let at = DateTime::from_timestamp(1_714_557_600, 123).unwrap();
        assert_eq!(
            row_id(Uuid::nil(), project, at, 5, "GET /"),
            Uuid::new_v5(&project, b"1714557600000000123|5|GET /")
        );
        assert_eq!(row_id(project, project, at, 5, "GET /"), project);
    }

    #[test]
    fn a_run_keeps_the_trace_it_came_with() {
        const TRACE: &str = "ABCDEF0123456789ABCDEF0123456789";
        let id = Uuid::new_v4();
        let attributes = Attributes::from([(KEPT_TRACE.into(), TRACE.into())]);
        assert_eq!(trace_of(&attributes, "", id), TRACE.to_lowercase());
        assert_eq!(
            trace_of(&Attributes::new(), TRACE, id),
            TRACE.to_lowercase()
        );
        assert_eq!(trace_of(&Attributes::new(), "bad", id), hex(id));
        assert_eq!(trace_id(&"0".repeat(32)), None);
        assert!(without_ids(attributes).is_empty());
    }
}
