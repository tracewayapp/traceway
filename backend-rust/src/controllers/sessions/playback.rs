//! Recordings as the player takes them: the stored segments of one, put together.

use std::collections::{BTreeSet, HashSet};

use serde::Serialize;
use serde_json::{Value, json};

use super::Time;
use crate::{app::App, db::telemetry, error::Result, json::from_client, storage};

const MAX_SEGMENTS: usize = 2000;
const MAX_BYTES: usize = 64 << 20;

#[derive(Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Playback {
    events: Vec<Value>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    logs: Vec<Value>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    actions: Vec<Value>,
    #[serde(skip_serializing_if = "Option::is_none")]
    started_at: Option<Time>,
    #[serde(skip_serializing_if = "Option::is_none")]
    ended_at: Option<Time>,
    /// The recording is longer than what can be played at once.
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    truncated: bool,
}

impl Playback {
    fn is_empty(&self) -> bool {
        self.events.is_empty() && self.logs.is_empty() && self.actions.is_empty()
    }

    fn add(&mut self, mut segment: Value, merged: bool) {
        // The first SDKs uploaded nothing but the events.
        if segment.is_array() {
            segment = json!({"events": segment});
        }
        let time = |name: &str| {
            segment[name]
                .as_str()
                .and_then(|at| at.parse::<Time>().ok())
        };
        if let Some(at) = time("startedAt") {
            self.started_at = Some(self.started_at.map_or(at, |first| first.min(at)));
        }
        if let Some(at) = time("endedAt") {
            self.ended_at = Some(self.ended_at.map_or(at, |last| last.max(at)));
        }
        let (started, ended) = (segment["startedAt"].clone(), segment["endedAt"].clone());
        let mut take = |name: &str| {
            let items = match segment.get_mut(name).map(Value::take) {
                Some(Value::Array(items)) => items,
                _ => Vec::new(),
            };
            items.into_iter().filter(Value::is_object)
        };
        self.events.extend(take("events").map(|mut event| {
            // A video says when it was taken only through its segment.
            if merged
                && event["type"] == "flutter_video"
                && event.get("startedAt").is_none()
                && !started.is_null()
            {
                event["startedAt"] = started.clone();
                if !ended.is_null() {
                    event["endedAt"] = ended.clone();
                }
            }
            event
        }));
        self.logs.extend(take("logs"));
        self.actions.extend(take("actions"));
    }
}

/// The recording around an exception, if there is one.
pub fn clip(app: &App, project: &str, exception: &str) -> Result<Option<Playback>> {
    let stored: Vec<(String, Option<String>, i64)> = telemetry::collect(
        &*app.view(None)?,
        "SELECT file_path,session_id,segment_index FROM session_recordings
        WHERE project_id=? AND exception_id=? ORDER BY recorded_at DESC",
        [project, exception],
        |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
    )?;
    let mut of_session = BTreeSet::new();
    let mut seen = HashSet::new();
    let mut without_session = None;
    for (file, session, index) in stored {
        if session.is_none() {
            without_session.get_or_insert(file);
        } else if seen.insert(file.clone()) {
            of_session.insert((index, file));
        }
    }
    let files: Vec<String> = of_session
        .into_iter()
        .map(|(_, file)| file)
        .chain(without_session)
        .collect();
    let merged = files.len() > 1;
    let playback = playback(project, files, merged);
    Ok((!playback.is_empty()).then_some(playback))
}

/// Puts the segments in `files` together. One that cannot be read is left out: the rest still shows.
pub(super) fn playback(project: &str, files: Vec<String>, merged: bool) -> Playback {
    let mut playback = Playback {
        truncated: files.len() > MAX_SEGMENTS,
        ..Playback::default()
    };
    let folder = format!("recordings/{project}/");
    let mut left = MAX_BYTES;
    for file in files.into_iter().take(MAX_SEGMENTS) {
        if !file.starts_with(&folder) {
            continue;
        }
        let Ok(content) = storage::read(file) else {
            continue;
        };
        let Some(after) = left.checked_sub(content.len()) else {
            playback.truncated = true;
            break;
        };
        left = after;
        if let Ok(segment @ (Value::Object(_) | Value::Array(_))) = from_client(&content) {
            playback.add(segment, merged);
        }
    }
    playback
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn segments_become_one_recording() {
        let mut playback = Playback::default();
        playback.add(
            json!({"startedAt": "2026-01-01T00:00:05Z", "endedAt": "2026-01-01T00:00:09Z",
                "events": [{"type": "flutter_video"}, 7], "logs": "x"}),
            true,
        );
        playback.add(
            json!({"startedAt": "2026-01-01T00:00:01Z", "logs": [{"level": "info"}]}),
            true,
        );
        playback.add(json!([{"type": 3}]), true);
        assert_eq!(
            serde_json::to_value(playback).unwrap(),
            json!({
                "events": [
                    {"type": "flutter_video", "startedAt": "2026-01-01T00:00:05Z", "endedAt": "2026-01-01T00:00:09Z"},
                    {"type": 3},
                ],
                "logs": [{"level": "info"}],
                "startedAt": "2026-01-01T00:00:01Z",
                "endedAt": "2026-01-01T00:00:09Z",
            })
        );
    }
}
