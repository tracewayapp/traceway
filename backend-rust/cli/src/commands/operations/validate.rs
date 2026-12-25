//! Checks a request before it is sent. The server decides in the end: this names the mistakes that
//! need no knowledge of what is stored, and works offline.
use super::{Request, Scope};
use crate::{
    error::{Failure, usage},
    time,
};
use chrono::TimeDelta;
use serde_json::{Map, Value};

type Checked = Result<(), String>;
type Fields = Map<String, Value>;

const SLI_KINDS: [&str; 6] = ["endpoint", "span", "task", "monitor", "metric", "session"];
const MAX_TIMELINE: TimeDelta = TimeDelta::days(62);
const MAX_STEPS: usize = 10;

fn ensure(holds: bool, otherwise: impl Into<String>) -> Checked {
    if holds { Ok(()) } else { Err(otherwise.into()) }
}

/// The length of a period, unless it is not one.
fn period(from: &str, to: &str) -> Option<TimeDelta> {
    let length = time::parse(to).ok()? - time::parse(from).ok()?;
    (length > TimeDelta::zero()).then_some(length)
}

fn contains(words: &str, word: &str) -> bool {
    words.split(' ').any(|known| known == word)
}

fn integer_in(value: &Value, least: i64, most: i64) -> bool {
    value.as_i64().is_some_and(|n| (least..=most).contains(&n))
}

fn is_id(value: &Value) -> bool {
    integer_in(value, 1, i64::MAX)
}

impl Request<'_> {
    pub fn check(&self) -> Result<(), Failure> {
        self.problems().map_err(usage)
    }

    fn problems(&self) -> Checked {
        let operation = self.operation;
        ensure(
            operation.scope != Scope::Organization || self.organization >= 1,
            "organizationId must be a positive integer",
        )?;
        ensure(
            !operation.has_id() || self.id >= 1,
            "id must be a positive integer",
        )?;
        ensure(
            !operation.has_child() || self.child >= 1,
            "childId must be a positive integer",
        )?;
        ensure(
            operation.action != "timeline"
                || period(self.from, self.to).is_some_and(|length| length <= MAX_TIMELINE),
            "timeline requires RFC3339 from/to, ordered and at most 62 days apart",
        )?;
        ensure(self.minutes >= 0, "--minutes must be 0 or greater")?;
        match &self.body {
            Some(Value::Object(fields)) if operation.body => {
                document(operation.resource, operation.action, fields)
            }
            _ if operation.body => Err("body must be a JSON object".into()),
            Some(_) => Err("this operation does not accept a body".into()),
            None => Ok(()),
        }
    }
}

/// The fields a document can have, and those it must have.
fn known_fields(resource: &str, action: &str) -> (&'static str, &'static str) {
    match (resource, action) {
        ("channels", _) => ("name channelType config enabled", "name channelType config"),
        ("alerts", _) => (
            "channelId name ruleType config cooldownMinutes severity",
            "channelId name ruleType config",
        ),
        ("teams", "set-members") => ("userIds", "userIds"),
        ("teams", "set-projects") => ("projectIds", "projectIds"),
        ("teams", _) => ("name description memberUserIds projectIds", "name"),
        ("schedules", "create-override") => ("userId startAt endAt", "userId startAt endAt"),
        ("schedules", _) => (
            "teamId name description timezone definition",
            "teamId name timezone definition",
        ),
        ("escalation-policies", _) => ("name definition", "name definition"),
        ("contact-methods", "update") => ("methodType config enabled", ""),
        ("contact-methods", "verify") => ("code", "code"),
        ("contact-methods", _) => ("methodType config enabled", "methodType config"),
        ("notification-chains", _) => ("high low", "high low"),
        ("notification-history", _) => ("pagination search fromDate toDate", "pagination"),
        ("monitors", "create") => (
            "name checkType intervalSeconds timeoutSeconds failureThreshold config enabled",
            "name intervalSeconds timeoutSeconds failureThreshold checkType config",
        ),
        ("monitors", _) => (
            "name checkType intervalSeconds timeoutSeconds failureThreshold config enabled",
            "name intervalSeconds timeoutSeconds failureThreshold",
        ),
        ("slos", "preview") => ("sliKind sliConfig bucketMinutes", "sliKind sliConfig"),
        ("slos", "series") => ("fromDate toDate intervalMinutes", "fromDate toDate"),
        ("slos", _) => (
            "name description sliKind sliConfig targetPercent windowDays bucketMinutes enabled",
            "name sliKind sliConfig targetPercent windowDays",
        ),
        ("status-pages", "update") => (
            "name slug isPublic checkIds description customDomain expectedUpdatedAt",
            "name slug checkIds expectedUpdatedAt",
        ),
        ("status-pages", _) => (
            "name slug isPublic checkIds description customDomain",
            "name slug checkIds",
        ),
        _ => ("", ""),
    }
}

fn document(resource: &str, action: &str, fields: &Fields) -> Checked {
    let (known, required) = known_fields(resource, action);
    if let Some(field) = fields.keys().find(|field| !contains(known, field)) {
        return Err(format!("unknown {resource} field {field:?}"));
    }
    for field in required.split_whitespace() {
        let given = fields.get(field).is_some_and(|value| !value.is_null());
        ensure(given, format!("{field} is required"))?;
    }
    for (name, value) in fields {
        field(name, value).map_err(|problem| format!("{name} {problem}"))?;
    }
    let ordered = |from: &str, to: &str| {
        let text = |key: &str| fields[key].as_str().unwrap_or_default();
        ensure(
            period(text(from), text(to)).is_some(),
            format!("{from}/{to} must be ordered RFC3339 timestamps"),
        )
    };
    match (resource, action) {
        ("contact-methods", "update") => {
            ensure(!fields.is_empty(), "at least one field is required")
        }
        ("slos", "series") => ordered("fromDate", "toDate"),
        ("slos", _) => sli(fields),
        ("schedules", "create-override") => ordered("startAt", "endAt"),
        ("notification-chains", _) => {
            chain(&fields["high"]).map_err(|problem| format!("high {problem}"))?;
            chain(&fields["low"]).map_err(|problem| format!("low {problem}"))
        }
        ("notification-history", _) => {
            let page = &fields["pagination"];
            ensure(
                is_id(&page["page"]) && integer_in(&page["pageSize"], 1, 100),
                "pagination requires page >= 1 and pageSize between 1 and 100",
            )
        }
        _ => Ok(()),
    }
}

/// Checks one field, and says what it must be.
fn field(name: &str, value: &Value) -> Checked {
    let ids = |value: &Value| {
        let ids = value.as_array();
        ids.is_some_and(|ids| ids.iter().all(is_id))
    };
    match name {
        "description" | "search" | "severity" | "fromDate" | "toDate" | "customDomain" => {
            ensure(value.is_string(), "must be a string")
        }
        "name" | "checkType" | "channelType" | "ruleType" | "methodType" | "timezone"
        | "startAt" | "endAt" | "sliKind" | "slug" => {
            let text = value.as_str().ok_or("must be a string")?;
            ensure(!text.trim().is_empty(), "must not be empty")
        }
        "code" => {
            let code = value.as_str().unwrap_or_default().as_bytes();
            ensure(
                code.len() == 6 && code.iter().all(u8::is_ascii_digit),
                "must be a string of six digits",
            )
        }
        "config" | "definition" | "sliConfig" => ensure(value.is_object(), "must be a JSON object"),
        "enabled" | "isPublic" => ensure(value.is_boolean(), "must be a boolean"),
        "channelId" | "teamId" | "userId" | "intervalMinutes" => {
            ensure(is_id(value), "must be a positive integer")
        }
        "cooldownMinutes" => ensure(
            integer_in(value, 0, i64::MAX),
            "must be a non-negative integer",
        ),
        "intervalSeconds" => ensure(
            integer_in(value, 30, 86400),
            "must be an integer between 30 and 86400",
        ),
        "timeoutSeconds" => ensure(
            integer_in(value, 1, 120),
            "must be an integer between 1 and 120",
        ),
        "failureThreshold" => ensure(
            integer_in(value, 1, 10),
            "must be an integer between 1 and 10",
        ),
        "targetPercent" => ensure(
            value.as_f64().is_some_and(|n| n > 0. && n < 100.),
            "must be a number above 0 and below 100",
        ),
        "windowDays" => ensure(
            matches!(value.as_i64(), Some(7 | 30 | 90)),
            "must be 7, 30 or 90",
        ),
        "bucketMinutes" => ensure(
            matches!(value.as_i64(), Some(1 | 5 | 15 | 60)),
            "must be 1, 5, 15 or 60",
        ),
        "expectedUpdatedAt" => ensure(
            value.as_str().is_some_and(|text| time::parse(text).is_ok()),
            "must be an RFC3339 timestamp from the status page list",
        ),
        "checkIds" => ensure(
            ids(value)
                && value
                    .as_array()
                    .is_some_and(|ids| (1..=50).contains(&ids.len())),
            "must be an array of 1 to 50 monitor IDs",
        ),
        "userIds" | "memberUserIds" => ensure(ids(value), "must be an array of positive integers"),
        "projectIds" => {
            let is_text = |id: &Value| id.as_str().is_some_and(|id| !id.trim().is_empty());
            ensure(
                value.as_array().is_some_and(|ids| ids.iter().all(is_text)),
                "must be an array of project IDs",
            )
        }
        _ => Ok(()),
    }
}

/// Checks what an SLO measures.
fn sli(fields: &Fields) -> Checked {
    let kind = fields["sliKind"].as_str().unwrap_or_default();
    ensure(
        SLI_KINDS.contains(&kind),
        format!("sliKind must be one of: {}", SLI_KINDS.join(", ")),
    )?;
    ensure(
        kind != "metric" || fields.contains_key("bucketMinutes"),
        "bucketMinutes is required for a metric SLO (1, 5, 15 or 60)",
    )?;
    let known = match kind {
        "endpoint" => "endpoint good latencyThresholdMs",
        "span" => "serviceName name kind attributes good latencyThresholdMs",
        "task" => "taskName",
        "monitor" => "checkIds",
        "metric" => "metricName aggregation operator threshold tags missingIsBad type query",
        _ => "appVersion includeMessages",
    };
    let mut config = fields["sliConfig"].as_object().into_iter().flatten();
    match config.find(|(field, _)| !contains(known, field)) {
        Some((field, _)) => Err(format!(
            "unknown {kind} sliConfig field {field:?} (allowed: {})",
            known.replace(' ', ", ")
        )),
        None => Ok(()),
    }
}

/// Checks the steps by which one person is notified.
fn chain(steps: &Value) -> Checked {
    let steps = steps.as_array().filter(|steps| steps.len() <= MAX_STEPS);
    let steps = steps.ok_or("must be an array of at most 10 notification steps")?;
    for step in steps {
        let fields = step.as_object().ok_or("must hold notification steps")?;
        let known = "id contactMethodId delayMinutes";
        if let Some(field) = fields.keys().find(|field| !contains(known, field)) {
            return Err(format!("has a step with the unknown field {field:?}"));
        }
        let delay = &step["delayMinutes"];
        ensure(
            is_id(&step["contactMethodId"]) && (delay.is_null() || integer_in(delay, 0, 120)),
            "steps require positive contactMethodId and delayMinutes between 0 and 120",
        )?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn problem(resource: &str, action: &str, body: Value) -> String {
        document(resource, action, body.as_object().unwrap()).unwrap_err()
    }

    #[test]
    fn names_the_field() {
        assert_eq!(
            problem("teams", "create", json!({"name": "a", "lead": 1})),
            r#"unknown teams field "lead""#
        );
        assert_eq!(problem("teams", "create", json!({})), "name is required");
        assert_eq!(
            problem("teams", "create", json!({"name": " "})),
            "name must not be empty"
        );
        assert_eq!(
            problem("teams", "set-members", json!({"userIds": [1, 0]})),
            "userIds must be an array of positive integers"
        );
        let step = json!({"contactMethodId": 1, "delayMinutes": 121});
        assert_eq!(
            problem(
                "notification-chains",
                "replace",
                json!({"high": [], "low": [step]})
            ),
            "low steps require positive contactMethodId and delayMinutes between 0 and 120"
        );
    }

    #[test]
    fn checks_what_an_slo_measures() {
        let slo = |kind: &str, config: Value| json!({"sliKind": kind, "sliConfig": config});
        let preview = |body| problem("slos", "preview", body);
        assert!(preview(slo("disk", json!({}))).starts_with("sliKind must be one of: endpoint,"));
        assert!(preview(slo("metric", json!({}))).starts_with("bucketMinutes is required"));
        assert_eq!(
            preview(slo("task", json!({"name": "x"}))),
            r#"unknown task sliConfig field "name" (allowed: taskName)"#
        );
    }

    #[test]
    fn checks_periods() {
        let day = ["2026-03-08T00:00:00Z", "2026-03-09T00:00:00Z"];
        assert_eq!(period(day[0], day[1]), Some(TimeDelta::days(1)));
        assert_eq!(period(day[1], day[0]), None);
        assert_eq!(period(day[0], "tomorrow"), None);
    }
}
