//! Which parts of the server's answers are passed on, by the commands and the tools alike.
use serde_json::{Value, json};

/// Keeps some fields of an object, in this order.
pub fn select(row: &mut Value, fields: &[&str]) {
    let Some(object) = row.as_object_mut() else {
        return;
    };
    let mut all = std::mem::take(object);
    let kept = fields.iter().filter_map(|field| all.remove_entry(*field));
    object.extend(kept);
}

/// Adds the fields of `defaults` that an object does not have, so that scripts always find them.
pub fn complete(row: &mut Value, defaults: &Value) {
    let (Some(object), Some(defaults)) = (row.as_object_mut(), defaults.as_object()) else {
        return;
    };
    for (field, value) in defaults {
        object.entry(field).or_insert_with(|| value.clone());
    }
}

/// Drops the fields that say nothing, except for some that every row has.
fn drop_empty(row: &mut Value, always: &[&str]) {
    let Some(object) = row.as_object_mut() else {
        return;
    };
    object.retain(|field, value| {
        let empty = match value {
            Value::Null | Value::Bool(false) => true,
            Value::String(text) => text.is_empty(),
            Value::Object(object) => object.is_empty(),
            _ => false,
        };
        !empty || always.contains(&field.as_str())
    });
}

pub fn rows<'a>(answer: &'a mut Value, key: &str) -> impl Iterator<Item = &'a mut Value> {
    let rows = answer.get_mut(key).and_then(Value::as_array_mut);
    rows.into_iter().flatten()
}

pub fn projects(answer: &mut Value, fields: &[&str]) {
    let rows = answer.as_array_mut().into_iter().flatten();
    rows.for_each(|row| select(row, fields));
}

pub fn logs(page: &mut Value) {
    for row in rows(page, "data") {
        select(
            row,
            &[
                "id",
                "timestamp",
                "severityText",
                "severityNumber",
                "serviceName",
                "body",
                "traceId",
                "spanId",
                "resourceAttributes",
                "scopeName",
                "logAttributes",
            ],
        );
        drop_empty(row, &["serviceName", "body", "severityText"]);
    }
}

pub fn endpoints(page: &mut Value) {
    for row in rows(page, "data") {
        select(
            row,
            &[
                "endpoint",
                "count",
                "p50Duration",
                "p95Duration",
                "p99Duration",
                "avgDuration",
                "lastSeen",
                "impact",
                "impactReason",
            ],
        );
    }
}

pub fn ai_trace(answer: &mut Value) {
    complete(answer, &json!({"spans": null}));
}

/// An exception group and a page of its occurrences.
pub fn exception(answer: &mut Value) {
    select(
        answer,
        &["group", "occurrences", "pagination", "relatedEntity"],
    );
    rows(answer, "occurrences").for_each(occurrence);
}

pub fn occurrence(row: &mut Value) {
    select(
        row,
        &[
            "id",
            "exceptionHash",
            "stackTrace",
            "recordedAt",
            "traceId",
            "spanId",
            "traceType",
            "serverName",
            "appVersion",
            "isMessage",
            "attributes",
            "sessionId",
        ],
    );
    drop_empty(row, &["stackTrace", "exceptionHash", "id", "recordedAt"]);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn selects_in_order() {
        let mut row = json!({"a": 1, "b": 2, "c": 3});
        select(&mut row, &["c", "a", "x"]);
        assert_eq!(row.to_string(), r#"{"c":3,"a":1}"#);
    }

    #[test]
    fn completes_an_object() {
        let mut row = json!({"a": null, "b": 2});
        complete(&mut row, &json!({"a": 1, "c": false}));
        assert_eq!(row, json!({"a": null, "b": 2, "c": false}));
    }

    #[test]
    fn drops_what_is_empty() {
        let mut page =
            json!({"data": [{"body": "", "traceId": "", "scopeName": "s", "secret": 1}]});
        logs(&mut page);
        assert_eq!(page, json!({"data": [{"body": "", "scopeName": "s"}]}));
    }
}
