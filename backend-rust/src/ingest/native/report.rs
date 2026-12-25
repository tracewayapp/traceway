//! What the SDKs send. They leave out what is empty, and some send null for it.

use std::collections::BTreeMap;

use chrono::{DateTime, Utc};
use serde::{Deserialize, Deserializer};
use uuid::Uuid;

use super::{Attributes, replay::Segment};
use crate::json::or_default;

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Report {
    /// The build of an Android app, which its stack traces are mapped back with.
    #[serde(deserialize_with = "or_default")]
    pub proguard_uuid: String,
    #[serde(deserialize_with = "or_default")]
    pub collection_frames: Vec<Frame>,
    #[serde(deserialize_with = "or_default")]
    pub server_name: String,
    #[serde(deserialize_with = "or_default")]
    pub app_version: String,
}

/// What an SDK collected in one interval.
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Frame {
    #[serde(deserialize_with = "present")]
    pub traces: Vec<Run>,
    #[serde(deserialize_with = "present")]
    pub metrics: Vec<Metric>,
    #[serde(deserialize_with = "or_default")]
    pub stack_traces: Vec<Exception>,
    #[serde(deserialize_with = "or_default")]
    pub sessions: Vec<Session>,
    #[serde(deserialize_with = "present")]
    pub session_recordings: Vec<Segment>,
}

/// A request or a background task.
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Run {
    pub id: String,
    pub endpoint: String,
    pub is_task: bool,
    pub recorded_at: Option<DateTime<Utc>>,
    pub duration: i64,
    pub status_code: i64,
    pub body_size: i64,
    #[serde(rename = "clientIP", deserialize_with = "or_default")]
    pub client_ip: String,
    #[serde(deserialize_with = "attributes")]
    pub attributes: Attributes,
    #[serde(deserialize_with = "present")]
    pub spans: Vec<Step>,
}

/// A step of a run.
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Step {
    pub id: String,
    /// The run itself when it is left out.
    #[serde(deserialize_with = "or_default")]
    pub parent_span_id: String,
    pub name: String,
    pub duration: i64,
    pub start_time: Option<DateTime<Utc>>,
    #[serde(deserialize_with = "attributes")]
    pub attributes: Attributes,
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Metric {
    pub name: String,
    pub value: f64,
    #[serde(deserialize_with = "attributes")]
    pub tags: Attributes,
    pub recorded_at: Option<DateTime<Utc>>,
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Exception {
    pub trace_id: Option<String>,
    pub session_id: Option<String>,
    pub stack_trace: String,
    #[serde(deserialize_with = "attributes")]
    pub debug_ids: Attributes,
    pub is_task: bool,
    pub is_message: bool,
    pub recorded_at: Option<DateTime<Utc>>,
    #[serde(deserialize_with = "attributes")]
    pub attributes: Attributes,
    /// Names the recording of this report that shows it.
    pub session_recording_id: Option<String>,
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Session {
    pub id: String,
    pub started_at: Option<DateTime<Utc>>,
    pub ended_at: Option<DateTime<Utc>>,
    #[serde(deserialize_with = "attributes")]
    pub attributes: Attributes,
}

/// An id, unless it is no UUID or all zeros.
pub fn id(text: &str) -> Option<Uuid> {
    Uuid::parse_str(text).ok().filter(|id| !id.is_nil())
}

/// The items of a list that may be null, and so may they.
pub fn present<'de, D: Deserializer<'de>, T: Deserialize<'de>>(
    deserializer: D,
) -> Result<Vec<T>, D::Error> {
    let items = Option::<Vec<Option<T>>>::deserialize(deserializer)?;
    Ok(items.into_iter().flatten().flatten().collect())
}

/// Attributes that may be null. One that is null itself is the empty text.
pub fn attributes<'de, D: Deserializer<'de>>(deserializer: D) -> Result<Attributes, D::Error> {
    let entries = Option::<BTreeMap<String, Option<String>>>::deserialize(deserializer)?;
    let entries = entries.into_iter().flatten();
    Ok(entries
        .map(|(key, value)| (key, value.unwrap_or_default()))
        .collect())
}
