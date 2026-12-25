//! Recordings as the player takes them.

use chrono::{DateTime, Utc};
use serde::Serialize;
use serde_json::{Value, json};

type Time = DateTime<Utc>;

#[derive(Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Playback {
    pub events: Vec<Value>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub logs: Vec<Value>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub actions: Vec<Value>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub started_at: Option<Time>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub ended_at: Option<Time>,
    /// The recording is longer than what can be played at once.
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub truncated: bool,
}

impl Playback {
    pub fn is_empty(&self) -> bool {
        self.events.is_empty() && self.logs.is_empty() && self.actions.is_empty()
    }

    /// Adds a segment, which is one of several if they are `merged`.
    pub fn add(&mut self, mut segment: Value, merged: bool) {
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
