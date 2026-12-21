//! What the Go CLI prints is what its client types make of a server answer: a struct keeps its fields in
//! declaration order (and only those, `omitempty` ones left out when empty), a map or a decoded `any` is
//! written with sorted keys, a `json.RawMessage` verbatim.
use serde_json::{Map, Value};

pub enum T {
    Str,
    Num,
    Bool,
    Time,
    Raw,
    Arr(&'static T),
    Ptr(&'static T),
    Map(&'static T),
    Obj(&'static [F]),
}
/// A struct field: its JSON name, its type and whether it is `omitempty`.
pub struct F(pub &'static str, pub T, pub bool);

pub fn sorted_all(value: Value) -> Value {
    match value {
        Value::Object(map) => {
            let mut items: Vec<_> = map.into_iter().collect();
            items.sort_by(|a, b| a.0.cmp(&b.0));
            Value::Object(items.into_iter().map(|(k, v)| (k, sorted_all(v))).collect())
        }
        Value::Array(items) => Value::Array(items.into_iter().map(sorted_all).collect()),
        v => v,
    }
}

/// Sorts every object's keys the way gopkg.in/yaml.v3 orders a map's string keys: runs of digits
/// compare as numbers.
pub fn yaml_sorted(value: Value) -> Value {
    match value {
        Value::Object(map) => {
            let mut items: Vec<_> = map.into_iter().collect();
            items.sort_by(|a, b| {
                if yaml_less(&a.0, &b.0) {
                    std::cmp::Ordering::Less
                } else if yaml_less(&b.0, &a.0) {
                    std::cmp::Ordering::Greater
                } else {
                    std::cmp::Ordering::Equal
                }
            });
            Value::Object(
                items
                    .into_iter()
                    .map(|(k, v)| (k, yaml_sorted(v)))
                    .collect(),
            )
        }
        Value::Array(items) => Value::Array(items.into_iter().map(yaml_sorted).collect()),
        v => v,
    }
}

fn yaml_less(a: &str, b: &str) -> bool {
    let (ar, br): (Vec<char>, Vec<char>) = (a.chars().collect(), b.chars().collect());
    let mut digits = false;
    for i in 0..ar.len().min(br.len()) {
        if ar[i] == br[i] {
            digits = ar[i].is_numeric();
            continue;
        }
        let (al, bl) = (ar[i].is_alphabetic(), br[i].is_alphabetic());
        if al && bl {
            return ar[i] < br[i];
        }
        if al || bl {
            return if digits { al } else { bl };
        }
        let (mut an, mut bn) = (0i64, 0i64);
        if ar[i] == '0' || br[i] == '0' {
            for j in (0..i).rev() {
                if !ar[j].is_numeric() {
                    break;
                }
                if ar[j] != '0' {
                    (an, bn) = (1, 1);
                    break;
                }
            }
        }
        let number = |r: &[char], n: &mut i64| {
            let mut k = i;
            while k < r.len() && r[k].is_numeric() {
                *n = n
                    .wrapping_mul(10)
                    .wrapping_add(r[k].to_digit(10).unwrap_or(0) as i64);
                k += 1;
            }
            k
        };
        let (ai, bi) = (number(&ar, &mut an), number(&br, &mut bn));
        if an != bn {
            return an < bn;
        }
        if ai != bi {
            return ai < bi;
        }
        return ar[i] < br[i];
    }
    ar.len() < br.len()
}

fn empty(value: &Value, t: &T) -> bool {
    match t {
        T::Str | T::Num | T::Bool => value == "" || value == false || value.as_f64() == Some(0.),
        T::Arr(_) | T::Map(_) => {
            value.is_null()
                || value.as_array().is_some_and(Vec::is_empty)
                || value.as_object().is_some_and(Map::is_empty)
        }
        T::Ptr(_) => value.is_null(),
        T::Time | T::Obj(_) | T::Raw => false,
    }
}

/// The value as a Go program that decoded `value` into a `t` would encode it.
pub fn encode(value: Option<&Value>, t: &T) -> Value {
    let value = value.unwrap_or(&Value::Null);
    match t {
        T::Str => value.as_str().map_or_else(|| Value::from(""), Value::from),
        T::Num => {
            if value.is_number() {
                value.clone()
            } else {
                Value::from(0)
            }
        }
        T::Bool => Value::from(value.as_bool().unwrap_or(false)),
        T::Time => value
            .as_str()
            .map_or_else(|| Value::from("0001-01-01T00:00:00Z"), Value::from),
        T::Raw => value.clone(),
        T::Arr(item) => match value.as_array() {
            Some(items) => items.iter().map(|v| encode(Some(v), item)).collect(),
            None => Value::Null,
        },
        T::Ptr(inner) => {
            if value.is_null() {
                Value::Null
            } else {
                encode(Some(value), inner)
            }
        }
        T::Map(item) => match value.as_object() {
            Some(map) => {
                let mut keys: Vec<_> = map.keys().collect();
                keys.sort();
                Value::Object(
                    keys.into_iter()
                        .map(|k| (k.clone(), encode(map.get(k), item)))
                        .collect(),
                )
            }
            None => Value::Null,
        },
        T::Obj(fields) => {
            let mut out = Map::new();
            fields_into(value, fields, &mut out);
            Value::Object(out)
        }
    }
}

// A field with no name is an embedded struct, whose fields Go writes in its place.
fn fields_into(value: &Value, fields: &[F], out: &mut Map<String, Value>) {
    for F(name, t, omit) in fields.iter() {
        if let (true, T::Obj(inner)) = (name.is_empty(), t) {
            fields_into(value, inner, out);
            continue;
        }
        let given = value.get(*name);
        if *omit && matches!(t, T::Raw) && given.is_none() {
            continue;
        }
        let v = encode(given, t);
        if *omit && empty(&v, t) {
            continue;
        }
        out.insert((*name).into(), v);
    }
}

pub fn shape(value: Value, t: &T) -> Value {
    encode(Some(&value), t)
}

use T::*;
pub const PAGINATION: T = Obj(&[
    F("page", Num, false),
    F("pageSize", Num, false),
    F("total", Num, false),
    F("totalPages", Num, false),
]);
pub const PROJECTS: T = Arr(&Obj(&[
    F("id", Str, false),
    F("name", Str, false),
    F("role", Str, true),
    F("organizationId", Num, true),
]));
const GROUP: T = Obj(&[
    F("exceptionHash", Str, false),
    F("stackTrace", Str, false),
    F("firstSeen", Time, false),
    F("lastSeen", Time, false),
    F("count", Num, false),
    F(
        "hourlyTrend",
        Arr(&Obj(&[F("timestamp", Time, false), F("count", Num, false)])),
        true,
    ),
]);
pub const EXCEPTIONS: T = Obj(&[
    F("data", Arr(&GROUP), false),
    F("pagination", PAGINATION, false),
]);
const OCCURRENCE: T = Obj(&[
    F("id", Str, false),
    F("exceptionHash", Str, false),
    F("stackTrace", Str, false),
    F("recordedAt", Time, false),
    F("traceId", Str, true),
    F("spanId", Str, true),
    F("traceType", Str, true),
    F("serverName", Str, true),
    F("appVersion", Str, true),
    F("isMessage", Bool, true),
    F("attributes", Map(&Str), true),
    F("sessionId", Ptr(&Str), true),
]);
const RELATED: T = Obj(&[
    F("traceType", Str, false),
    F("id", Str, false),
    F("name", Str, false),
    F("statusCode", Num, false),
    F("duration", Num, false),
    F("recordedAt", Time, false),
    F("traceId", Str, false),
]);
pub const EXCEPTION: T = Obj(&[
    F("group", Ptr(&GROUP), false),
    F("occurrences", Arr(&OCCURRENCE), false),
    F("pagination", PAGINATION, false),
    F("relatedEntity", Ptr(&RELATED), true),
]);
pub const OCCURRENCE_DETAIL: T = Obj(&[
    F("exception", Ptr(&OCCURRENCE), false),
    F("relatedEntity", Ptr(&RELATED), true),
    F("sessionId", Ptr(&Str), true),
    F("sessionRecording", Raw, true),
]);
pub const LOGS: T = Obj(&[
    F(
        "data",
        Arr(&Obj(&[
            F("id", Str, false),
            F("timestamp", Time, false),
            F("severityText", Str, false),
            F("severityNumber", Num, false),
            F("serviceName", Str, false),
            F("body", Str, false),
            F("traceId", Str, true),
            F("spanId", Str, true),
            F("resourceAttributes", Map(&Str), true),
            F("scopeName", Str, true),
            F("logAttributes", Map(&Str), true),
        ])),
        false,
    ),
    F("pagination", PAGINATION, false),
]);
pub const METRICS: T = Obj(&[
    F(
        "results",
        Arr(&Obj(&[
            F("name", Str, false),
            F("unit", Str, false),
            F(
                "series",
                Map(&Arr(&Obj(&[
                    F("timestamp", Time, false),
                    F("value", Num, false),
                ]))),
                false,
            ),
            F("truncatedGroups", Bool, true),
        ])),
        false,
    ),
    F("intervalMinutes", Num, true),
]);
pub const ENDPOINTS: T = Obj(&[
    F(
        "data",
        Arr(&Obj(&[
            F("endpoint", Str, false),
            F("count", Num, false),
            F("p50Duration", Num, false),
            F("p95Duration", Num, false),
            F("p99Duration", Num, false),
            F("avgDuration", Num, false),
            F("lastSeen", Time, false),
            F("impact", Num, false),
            F("impactReason", Str, false),
        ])),
        false,
    ),
    F("pagination", PAGINATION, false),
]);
const ENDPOINT: T = Obj(&[
    F("id", Str, false),
    F("projectId", Str, false),
    F("endpoint", Str, false),
    F("duration", Num, false),
    F("recordedAt", Time, false),
    F("statusCode", Num, false),
    F("bodySize", Num, false),
    F("clientIP", Str, false),
    F("attributes", Map(&Str), false),
    F("appVersion", Str, false),
    F("serverName", Str, false),
    F("traceId", Str, false),
    F("spanId", Str, false),
    F("parentSpanId", Str, true),
    F("isStream", Bool, false),
    F("isRoot", Bool, false),
]);
pub const REQUESTS: T = Obj(&[
    F("data", Arr(&ENDPOINT), false),
    F(
        "stats",
        Ptr(&Obj(&[
            F("count", Num, false),
            F("avgDuration", Num, false),
            F("medianDuration", Num, false),
            F("p95Duration", Num, false),
            F("p99Duration", Num, false),
            F("apdex", Num, false),
            F("errorRate", Num, false),
            F("throughput", Num, false),
            F("isStream", Bool, false),
        ])),
        false,
    ),
    F("pagination", PAGINATION, false),
]);
pub const CHART: T = Obj(&[
    F("endpoints", Arr(&Str), false),
    F(
        "series",
        Arr(&Obj(&[
            F("timestamp", Time, false),
            F("endpoint", Str, false),
            F("value", Num, false),
        ])),
        false,
    ),
]);
pub const SLOW: T = Obj(&[F("offsetMs", Num, false), F("reason", Str, false)]);
const SPAN: T = Obj(&[
    F("projectId", Str, false),
    F("traceId", Str, false),
    F("spanId", Str, false),
    F("parentSpanId", Str, true),
    F("name", Str, false),
    F("startTime", Time, false),
    F("duration", Num, false),
    F("recordedAt", Time, false),
    F("spanKind", Num, true),
    F("statusCode", Num, true),
    F("serviceName", Str, true),
    F("scopeName", Str, true),
    F("attributes", Map(&Str), true),
    F("attributesOmitted", Bool, true),
    F("dbStatement", Str, true),
]);
const GRAPH: T = Obj(&[
    F("state", Str, false),
    F("reasons", Arr(&Str), true),
    F("omittedAttributes", Num, true),
]);
const LINKED: T = Obj(&[
    F("exceptionHash", Str, false),
    F("stackTrace", Str, false),
    F("recordedAt", Str, false),
]);
const MESSAGE: T = Obj(&[
    F("id", Str, false),
    F("exceptionHash", Str, false),
    F("stackTrace", Str, false),
    F("recordedAt", Str, false),
    F("attributes", Map(&Str), true),
]);
const TASK: T = Obj(&[
    F("id", Str, false),
    F("projectId", Str, false),
    F("taskName", Str, false),
    F("duration", Num, false),
    F("recordedAt", Time, false),
    F("clientIP", Str, false),
    F("attributes", Map(&Str), false),
    F("appVersion", Str, false),
    F("serverName", Str, false),
    F("traceId", Str, false),
    F("spanId", Str, false),
    F("parentSpanId", Str, true),
    F("isRoot", Bool, false),
]);
const AI: T = Obj(&[
    F("id", Str, false),
    F("projectId", Str, false),
    F("recordedAt", Time, false),
    F("duration", Num, false),
    F("statusCode", Num, false),
    F("model", Str, false),
    F("responseModel", Str, false),
    F("provider", Str, false),
    F("operation", Str, false),
    F("inputTokens", Num, false),
    F("outputTokens", Num, false),
    F("totalTokens", Num, false),
    F("cachedTokens", Num, false),
    F("reasoningTokens", Num, false),
    F("inputCost", Num, false),
    F("outputCost", Num, false),
    F("totalCost", Num, false),
    F("traceName", Str, false),
    F("userId", Str, false),
    F("finishReason", Str, false),
    F("serverName", Str, false),
    F("appVersion", Str, false),
    F("storageKey", Str, false),
    F("attributes", Map(&Str), false),
    F("traceId", Str, false),
    F("spanId", Str, false),
    F("parentSpanId", Str, true),
    F("isRoot", Bool, false),
    F("conversationId", Str, false),
    F("toolCallCount", Num, false),
    F("toolNames", Arr(&Str), false),
    F("flagged", Bool, false),
    F("flaggedTerms", Arr(&Str), false),
]);
pub const ENDPOINT_DETAIL: T = Obj(&[
    F("endpoint", Ptr(&ENDPOINT), false),
    F("spanGraphStatus", Ptr(&GRAPH), true),
    F("spans", Arr(&SPAN), false),
    F("hasSpans", Bool, false),
    F("exception", Ptr(&LINKED), true),
    F("messages", Arr(&MESSAGE), false),
]);
pub const TASK_DETAIL: T = Obj(&[
    F("task", Ptr(&TASK), false),
    F("spanGraphStatus", Ptr(&GRAPH), true),
    F("spans", Arr(&SPAN), false),
    F("hasSpans", Bool, false),
    F("exception", Ptr(&LINKED), true),
    F("messages", Arr(&MESSAGE), false),
]);
pub const AI_DETAIL: T = Obj(&[
    F("aiTrace", Ptr(&AI), false),
    F("spanGraphStatus", Ptr(&GRAPH), true),
    F("spans", Arr(&SPAN), false),
    F("conversation", Raw, true),
]);
const SESSION_FIELDS: [F; 11] = [
    F("id", Str, false),
    F("projectId", Str, false),
    F("startedAt", Time, false),
    F("endedAt", Ptr(&Time), true),
    F("duration", Num, false),
    F("clientIP", Str, false),
    F("attributes", Map(&Str), false),
    F("appVersion", Str, false),
    F("serverName", Str, false),
    F("traceId", Str, true),
    F("hasRecording", Bool, false),
];
pub const SESSIONS: T = Obj(&[
    F(
        "data",
        Arr(&Obj(&[
            F("", Obj(&SESSION_FIELDS), false),
            F(
                "recordingReasons",
                Arr(&Obj(&[
                    F("triggerId", Str, false),
                    F("name", Str, false),
                    F("sequence", Str, false),
                    F("revision", Str, false),
                    F("firedAt", Time, false),
                ])),
                true,
            ),
        ])),
        false,
    ),
    F("pagination", PAGINATION, false),
]);
pub const SESSION_DETAIL: T = Obj(&[
    F("session", Ptr(&Obj(&SESSION_FIELDS)), false),
    F(
        "exceptions",
        Arr(&Obj(&[
            F("id", Str, false),
            F("exceptionHash", Str, false),
            F("stackTrace", Str, false),
            F("recordedAt", Str, false),
            F("isMessage", Bool, false),
        ])),
        false,
    ),
]);
pub const TRACE: T = Obj(&[
    F("traceId", Str, false),
    F(
        "nodes",
        Arr(&Obj(&[
            F("projectId", Str, false),
            F("projectName", Str, false),
            F("traceType", Str, false),
            F("traceId", Str, false),
            F("spanId", Str, false),
            F("endpoint", Ptr(&ENDPOINT), true),
            F("task", Ptr(&TASK), true),
            F("aiTrace", Ptr(&AI), true),
            F("spanGraphStatus", Ptr(&GRAPH), true),
            F("spans", Arr(&SPAN), false),
            F("exception", Ptr(&LINKED), true),
            F("parentEntitySpanId", Str, true),
        ])),
        false,
    ),
]);

pub const SETUP: T = Obj(&[F(
    "projects",
    Arr(&Obj(&[
        F("id", Str, false),
        F("name", Str, false),
        F("framework", Str, false),
        F("status", Str, false),
        F("envFile", Str, true),
        F("envVar", Str, true),
        F("urlEnvVar", Str, true),
        F("envResult", Str, true),
        F("hasUploadToken", Bool, false),
        F("uploadTokenEnvFile", Str, true),
        F("uploadTokenEnvVar", Str, true),
        F("uploadTokenResult", Str, true),
        F("dashboardUrl", Str, false),
        F("connectionUrl", Str, false),
        F("deploymentPlatform", Str, true),
    ])),
    false,
)]);

pub const SRE_STATUS: T = Obj(&[
    F("organizationId", Num, false),
    F("on", Bool, false),
    F("state", Str, false),
    F("freeOnly", Bool, true),
    F("freeFixesLeft", Num, false),
    F("monthSpentCents", Num, false),
    F("monthlyMaxCents", Num, false),
    F("monthResets", Ptr(&Time), true),
    F("bugFixCents", Num, false),
    F("slackAnswerCents", Num, false),
    F("slackChannel", Str, true),
    F(
        "projects",
        Arr(&Obj(&[
            F("projectId", Str, false),
            F("name", Str, false),
            F("repository", Str, true),
            F("pullRequests", Bool, false),
        ])),
        false,
    ),
    F(
        "working",
        Arr(&Obj(&[
            F("issue", Str, false),
            F("subject", Str, false),
            F("projectName", Str, false),
            F("step", Str, false),
            F("started", Time, false),
        ])),
        false,
    ),
    F("pageUrl", Str, false),
]);
pub const SRE_REPORTS: T = Obj(&[
    F(
        "runs",
        Arr(&Obj(&[
            F("id", Str, false),
            F("project", Str, false),
            F("projectName", Str, false),
            F("issue", Str, false),
            F("subject", Str, false),
            F("source", Str, false),
            F("status", Str, false),
            F("phase", Str, false),
            F("step", Str, true),
            F("outcome", Str, false),
            F("title", Str, false),
            F("url", Str, false),
            F("created", Time, false),
            F("completed", Ptr(&Time), false),
        ])),
        false,
    ),
    F("total", Num, false),
    F("page", Num, false),
    F("pageSize", Num, false),
]);
pub const SRE_SWITCH: T = Obj(&[
    F("on", Bool, false),
    F("message", Str, false),
    F("url", Str, true),
]);

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn follows_go_types() {
        let v = shape(
            json!([{"organizationId":1,"role":"","name":"a","id":"x","extra":true}]),
            &PROJECTS,
        );
        assert_eq!(
            v.to_string(),
            r#"[{"id":"x","name":"a","organizationId":1}]"#
        );
        let v = shape(
            json!({"exception":{"recordedAt":"t","id":"i","attributes":{"b":"1","a":"2"},"isMessage":false},"sessionRecording":null}),
            &OCCURRENCE_DETAIL,
        );
        assert_eq!(
            v.to_string(),
            r#"{"exception":{"id":"i","exceptionHash":"","stackTrace":"","recordedAt":"t","attributes":{"a":"2","b":"1"}},"sessionRecording":null}"#
        );
    }

    #[test]
    fn yaml_keys_compare_numbers() {
        let v = yaml_sorted(json!({"a10":1,"a2":2,"b":3,"A":4,"a":5}));
        assert_eq!(v.to_string(), r#"{"A":4,"a":5,"a2":2,"a10":1,"b":3}"#);
    }
}
