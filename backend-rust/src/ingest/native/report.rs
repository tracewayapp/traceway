//! What the SDKs send. They leave out what is empty, and some send null for it.

use std::{cell::Cell, collections::BTreeMap, fmt, marker::PhantomData};

use chrono::{DateTime, Utc};
use serde::{
    Deserialize, Deserializer,
    de::{Error, SeqAccess, Visitor},
};
use uuid::Uuid;

use super::{Attributes, replay::Segment};
use crate::json::or_default;

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Report {
    /// The build of an Android app, which its stack traces are mapped back with.
    #[serde(deserialize_with = "or_default")]
    pub proguard_uuid: String,
    #[serde(deserialize_with = "frames")]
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
    #[serde(deserialize_with = "list")]
    pub stack_traces: Vec<Exception>,
    #[serde(deserialize_with = "list")]
    pub sessions: Vec<Session>,
    #[serde(deserialize_with = "present")]
    pub session_recordings: Vec<Segment>,
}

/// A request or a background task.
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Run {
    #[serde(deserialize_with = "or_default")]
    pub id: String,
    #[serde(deserialize_with = "or_default")]
    pub endpoint: String,
    #[serde(deserialize_with = "or_default")]
    pub is_task: bool,
    pub recorded_at: Option<DateTime<Utc>>,
    #[serde(deserialize_with = "or_default")]
    pub duration: i64,
    #[serde(deserialize_with = "or_default")]
    pub status_code: i64,
    #[serde(deserialize_with = "or_default")]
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
    #[serde(deserialize_with = "or_default")]
    pub id: String,
    /// The run itself when it is left out.
    #[serde(deserialize_with = "or_default")]
    pub parent_span_id: String,
    #[serde(deserialize_with = "or_default")]
    pub name: String,
    #[serde(deserialize_with = "or_default")]
    pub duration: i64,
    pub start_time: Option<DateTime<Utc>>,
    #[serde(deserialize_with = "attributes")]
    pub attributes: Attributes,
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Metric {
    #[serde(deserialize_with = "or_default")]
    pub name: String,
    #[serde(deserialize_with = "or_default")]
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
    #[serde(deserialize_with = "or_default")]
    pub stack_trace: String,
    #[serde(deserialize_with = "attributes")]
    pub debug_ids: Attributes,
    #[serde(deserialize_with = "or_default")]
    pub is_task: bool,
    #[serde(deserialize_with = "or_default")]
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
    #[serde(deserialize_with = "or_default")]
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

/// How many items the lists of a report may have together. Two bytes of it can be an item that takes
/// some hundred bytes of memory.
const MAX_ITEMS: usize = 250_000;

thread_local! {
    /// How many items the report this thread reads may still have.
    static ITEMS_LEFT: Cell<usize> = const { Cell::new(0) };
}

/// The list that has all the others in it.
fn frames<'de, D: Deserializer<'de>>(deserializer: D) -> Result<Vec<Frame>, D::Error> {
    ITEMS_LEFT.set(MAX_ITEMS);
    list(deserializer)
}

/// The items of a list that may be null, and so may they.
fn present<'de, D: Deserializer<'de>, T: Deserialize<'de>>(
    deserializer: D,
) -> Result<Vec<T>, D::Error> {
    let items = list::<D, Option<T>>(deserializer)?;
    Ok(items.into_iter().flatten().collect())
}

/// The items of a list that may be null.
fn list<'de, D: Deserializer<'de>, T: Deserialize<'de>>(
    deserializer: D,
) -> Result<Vec<T>, D::Error> {
    struct Items<T>(PhantomData<T>);

    impl<'de, T: Deserialize<'de>> Visitor<'de> for Items<T> {
        type Value = Vec<T>;

        fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
            f.write_str("a list")
        }

        fn visit_unit<E>(self) -> Result<Vec<T>, E> {
            Ok(vec![])
        }

        fn visit_seq<A: SeqAccess<'de>>(self, mut list: A) -> Result<Vec<T>, A::Error> {
            let mut items = vec![];
            while let Some(item) = list.next_element()? {
                let left = ITEMS_LEFT.get().checked_sub(1);
                ITEMS_LEFT.set(left.ok_or_else(|| Error::custom("too many items"))?);
                items.push(item);
            }
            Ok(items)
        }
    }

    deserializer.deserialize_any(Items(PhantomData))
}

/// Attributes that may be null. One that is null itself is the empty text.
pub fn attributes<'de, D: Deserializer<'de>>(deserializer: D) -> Result<Attributes, D::Error> {
    let entries = Option::<BTreeMap<String, Option<String>>>::deserialize(deserializer)?;
    let entries = entries.into_iter().flatten();
    Ok(entries
        .map(|(key, value)| (key, value.unwrap_or_default()))
        .collect())
}
