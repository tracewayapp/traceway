//! Segments of session recordings, which are kept as files.

use std::collections::BTreeMap;

use chrono::{DateTime, Utc};
use serde::{Deserialize, Deserializer, Serialize};
use serde_json::value::{RawValue, to_raw_value};
use uuid::Uuid;

use super::{Attributes, report::attributes};
use crate::{
    error::{Result, internal},
    json::or_default,
    recordings, symbols,
    time::{now, stamp},
};

/// The body of a recordings upload.
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Upload {
    #[serde(deserialize_with = "attributes")]
    pub debug_ids: Attributes,
    /// A null counts as one.
    #[serde(deserialize_with = "or_default")]
    pub segments: Vec<Option<Segment>>,
}

/// It is stored as it is sent. The events are the recorder's own, so they are not read.
#[derive(Default, Deserialize, Serialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Segment {
    #[serde(deserialize_with = "or_default")]
    pub exception_id: String,
    #[serde(
        deserialize_with = "or_default",
        skip_serializing_if = "String::is_empty"
    )]
    session_id: String,
    segment_index: i32,
    #[serde(deserialize_with = "objects")]
    events: Vec<Box<RawValue>>,
    #[serde(deserialize_with = "objects", skip_serializing_if = "Vec::is_empty")]
    logs: Vec<Box<RawValue>>,
    #[serde(deserialize_with = "objects", skip_serializing_if = "Vec::is_empty")]
    actions: Vec<Box<RawValue>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    started_at: Option<DateTime<Utc>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    ended_at: Option<DateTime<Utc>>,
}

impl Segment {
    /// The file it is stored as. Nothing when it is empty, or belongs to no session and no exception.
    pub fn into_job(
        self,
        project: &str,
        exception: Option<Uuid>,
    ) -> Result<Option<recordings::Job>> {
        let session = Uuid::parse_str(&self.session_id).ok();
        let key = match (session, exception) {
            (Some(session), _) => format!(
                "recordings/{project}/sessions/{session}/{}.json",
                self.segment_index
            ),
            (None, Some(exception)) => format!("recordings/{project}/{exception}.json"),
            (None, None) => return Ok(None),
        };
        if self.events.is_empty() && self.logs.is_empty() && self.actions.is_empty() {
            return Ok(None);
        }
        Ok(Some(recordings::Job {
            project: project.into(),
            exception: exception.unwrap_or_default(),
            key,
            body: serde_json::to_vec(&self).map_err(internal)?,
            recorded: now(),
            session: session.map(|id| id.to_string()),
            index: self.segment_index,
            end: self.ended_at.map(stamp),
        }))
    }

    /// Resolves the stack traces that a browser's console printed.
    pub fn resolve_logs(&mut self, project: &str, debug_ids: &Attributes) -> Result<()> {
        for log in &mut self.logs {
            let Ok(mut entry) = serde_json::from_str::<BTreeMap<String, &RawValue>>(log.get())
            else {
                continue;
            };
            let text = |key| serde_json::from_str::<String>(entry.get(key)?.get()).ok();
            if !text("level").is_some_and(|level| level.eq_ignore_ascii_case("error")) {
                continue;
            }
            let Some(message) = text("message") else {
                continue;
            };
            let resolved = symbols::recording(project, &message, Some(debug_ids));
            if resolved != message {
                let resolved = to_raw_value(&resolved).map_err(internal)?;
                entry.insert("message".into(), &resolved);
                let resolved = to_raw_value(&entry).map_err(internal)?;
                *log = resolved;
            }
        }
        Ok(())
    }
}

/// The items of a list that are objects. Anything else in it would break the player, and something
/// that is no list is an empty one.
fn objects<'de, D: Deserializer<'de>>(
    deserializer: D,
) -> std::result::Result<Vec<Box<RawValue>>, D::Error> {
    let raw = <&RawValue>::deserialize(deserializer)?;
    let mut items: Vec<Box<RawValue>> = serde_json::from_str(raw.get()).unwrap_or_default();
    items.retain(|item| item.get().starts_with('{'));
    Ok(items)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn events_stay_as_they_came() {
        let upload: Upload = serde_json::from_str(
            r#"{"segments":[{"endedAt":"2026-12-19T10:00:00.120Z","actions":null,
                "events":[42, { "id": 1.0, "x": "a \"b\" & <" }, null],"logs":[false]}]}"#,
        )
        .unwrap();
        assert_eq!(
            serde_json::to_string(&upload.segments[0]).unwrap(),
            r#"{"exceptionId":"","segmentIndex":0,"events":[{ "id": 1.0, "x": "a \"b\" & <" }],"endedAt":"2026-12-19T10:00:00.120Z"}"#
        );
    }

    #[test]
    fn a_segment_belongs_to_something() {
        let segment = |session: &str, events: &str| -> Segment {
            serde_json::from_str(&format!(r#"{{"sessionId":"{session}","events":{events}}}"#))
                .unwrap()
        };
        let id = Uuid::from_u128(7);
        let job = |segment: Segment, exception| segment.into_job("p", exception).unwrap();
        assert!(job(segment("", "[{}]"), None).is_none());
        assert!(job(segment("", "[1]"), Some(id)).is_none());
        let clip = job(segment("", "[{}]"), Some(id)).unwrap();
        assert_eq!(clip.key, format!("recordings/p/{id}.json"));
        let part = job(segment(&id.to_string(), "[{}]"), None).unwrap();
        assert_eq!(part.key, format!("recordings/p/sessions/{id}/0.json"));
    }
}
