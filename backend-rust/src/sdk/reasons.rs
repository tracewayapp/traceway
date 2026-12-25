//! Why a session was recorded: the trigger that started its replay, as the client reported it.

use std::collections::BTreeMap;

use chrono::Utc;
use serde_json::Value;
use sha2::{Digest, Sha256};
use uuid::Uuid;

use super::{
    matcher::Matcher,
    settings::{Step, check_steps, is_trigger_id},
};
use crate::{
    db::telemetry,
    error::{Result, internal},
    ingest,
    json::canonical,
};

type Fields = BTreeMap<String, String>;

/// Records the trigger of a `traceway.trigger.*` event from `nanoseconds`, if it is a sound one.
pub fn record(
    db: &telemetry::Connection,
    project: &str,
    nanoseconds: u64,
    attributes: &Fields,
    resource: &Fields,
) -> Result<()> {
    let field = |key: &str| attributes.get(key).map_or("", String::as_str);
    let at = (nanoseconds / 1_000_000) as i64;
    let now = Utc::now().timestamp_millis();
    let recent = now - 72 * 3_600_000..=now + 300_000;
    if field("traceway.trigger.replay") != "true" || !recent.contains(&at) {
        return Ok(());
    }
    let session = match field("session.id") {
        "" => resource.get("session.id").map_or("", String::as_str),
        id => id,
    };
    let Ok(session) = Uuid::parse_str(session) else {
        return Ok(());
    };
    let id = field("traceway.trigger.id");
    let Some(steps) = steps(field("traceway.trigger.steps")) else {
        return Ok(());
    };
    if session.is_nil() || !is_trigger_id(id) {
        return Ok(());
    }
    let sequence: Vec<_> = steps
        .iter()
        .filter_map(|step| step.matcher.as_ref().map(label))
        .collect();
    let name = field("traceway.trigger.name");
    let rendered = canonical(&steps).map_err(internal)?;
    let revision = hex::encode(Sha256::digest(format!("{name}\0{rendered}")));
    let name: String = match name {
        "" => id.to_owned(),
        name => name.chars().take(128).collect(),
    };
    let mut sql = "INSERT INTO session_recording_reasons(project_id,session_id,trigger_id,revision,
            name,sequence,fired_at)
        VALUES(?,?,?,?,?,?,?)"
        .to_owned();
    if !cfg!(feature = "pgch") {
        sql.push_str(
            " ON CONFLICT(project_id,trigger_id,session_id,revision) DO UPDATE SET fired_at=
                CASE WHEN excluded.fired_at<session_recording_reasons.fired_at
                THEN excluded.fired_at ELSE session_recording_reasons.fired_at END",
        );
    }
    db.execute(
        &sql,
        telemetry::params![
            project,
            session.to_string(),
            id,
            revision,
            name,
            sequence.join(" → "),
            at
        ],
    )?;
    Ok(())
}

fn steps(text: &str) -> Option<Vec<Step>> {
    if text.len() > 16384 {
        return None;
    }
    let steps: Vec<Step> = serde_json::from_str(text).ok()?;
    (!steps.is_empty() && check_steps(&steps).is_ok()).then_some(steps)
}

fn label(matcher: &Matcher) -> String {
    if let Some(event) = &matcher.event {
        return format!("{}({})", event.kind, event.value);
    }
    if let Some(not) = &matcher.not {
        return format!("not {}", label(not));
    }
    for (matchers, separator) in [(&matcher.any, " or "), (&matcher.all, " and ")] {
        if let Some(matchers) = matchers {
            let labels: Vec<_> = matchers.iter().map(label).collect();
            return format!("({})", labels.join(separator));
        }
    }
    let Matcher {
        key, op, values, ..
    } = matcher;
    match &matcher.value {
        Some(value) if key == "event.name" && op == "eq" => scalar(value),
        Some(value) => format!("{key} {op} {}", scalar(value)),
        None if values.is_empty() => format!("{key} {op}"),
        None => {
            let values: Vec<_> = values.iter().map(scalar).collect();
            format!("{key} {op} [{}]", values.join(" "))
        }
    }
}

fn scalar(value: &Value) -> String {
    match value {
        Value::String(text) => text.clone(),
        Value::Number(number) => ingest::float_text(number.as_f64().unwrap_or_default()),
        other => other.to_string(),
    }
}
