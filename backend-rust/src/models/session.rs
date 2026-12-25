//! Sessions of browsers and apps, and what tells how long they lasted.

use chrono::{DateTime, Duration, Utc};
use serde::{Deserialize, Serialize};
use serde_json::Value;

use super::{attribute_filter::AttributeFilter, filter::Suggest, page::Page};
use crate::json::or_default;

type Time = DateTime<Utc>;

/// The longest a session can last: the SDK's hour and some slack. Older SDKs kept uploading under
/// the id of a session that had ended.
pub const MAX: Duration = Duration::minutes(65);
/// The SDK ends a session after this long without activity.
pub const IDLE: Duration = Duration::minutes(15);

/// Which sessions a list is about.
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionFilter {
    #[serde(default)]
    pub from_date: Time,
    pub to_date: Time,
    pub pagination: Page,
    #[serde(default)]
    pub order_by: String,
    #[serde(default)]
    pub sort_direction: String,
    #[serde(default)]
    pub search: String,
    #[serde(default, deserialize_with = "or_default")]
    pub attribute_filters: Vec<AttributeFilter>,
    /// Only sessions this trigger recorded.
    #[serde(default)]
    pub trigger_id: String,
    /// Only sessions a trigger of this SDK config rule recorded.
    #[serde(default)]
    pub rule_id: i64,
    pub suggest: Option<Suggest>,
}

/// A session as the dashboard shows it. Its stored end is only a hint, since a closing tab may not
/// get to report it: `settle` corrects it from what was recorded.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Session {
    pub id: String,
    pub project_id: String,
    pub started_at: Time,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub ended_at: Option<Time>,
    pub duration: i64,
    #[serde(rename = "clientIP")]
    pub client_ip: String,
    pub attributes: Value,
    pub app_version: String,
    pub server_name: String,
    pub has_recording: bool,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub trace_id: String,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub recording_reasons: Vec<Reason>,
}

impl Session {
    /// Ends the session where its recording says it ended, and tells until when what was recorded
    /// belongs to it. `length` in the store's
    /// `repositories::telemetry` folder computes the same length in SQL.
    pub fn settle(&mut self, recorded: &[Activity]) -> Time {
        let start = self.started_at;
        let limit = later(start, MAX);
        let reported = self.ended_at;
        let Some(last) = recorded.iter().map(|activity| activity.at).max() else {
            self.ended_at = reported.map(|end| end.min(limit));
            let max = MAX.num_nanoseconds().unwrap_or(i64::MAX);
            self.duration = self.duration.min(max);
            return limit;
        };
        self.has_recording = true;
        let past = last > limit;
        let last = recorded
            .iter()
            .map(|activity| activity.at)
            .filter(|at| *at <= limit)
            .max()
            .unwrap_or(start)
            .max(start);
        let end = reported
            .filter(|end| *end > last && *end < later(last, IDLE))
            .unwrap_or(last)
            .min(limit);
        self.duration = (end - start).num_nanoseconds().unwrap_or_default();
        let quiet_since = Utc::now() - IDLE;
        let over = past
            || reported.is_some_and(|end| end >= last - Duration::seconds(1))
            || recorded.iter().all(|a| a.received <= quiet_since);
        self.ended_at = over.then_some(end);
        if past { end } else { limit }
    }
}

/// A sign of life in a recording: when it happened on the device, and when it arrived.
#[derive(Clone, Copy)]
pub struct Activity {
    pub at: Time,
    pub received: Time,
}

/// Why a session was recorded: the trigger that fired in it.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Reason {
    pub trigger_id: String,
    pub name: String,
    pub sequence: String,
    pub revision: String,
    pub fired_at: Option<Time>,
}

/// An error in a session.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Exception {
    pub id: String,
    pub exception_hash: String,
    pub stack_trace: String,
    pub recorded_at: Time,
    pub is_message: bool,
}

/// A stored piece of a recording.
pub struct Segment {
    pub path: String,
    pub activity: Activity,
}

/// `by` after `time`, or as late as a time can be: these times come from clients.
fn later(time: Time, by: Duration) -> Time {
    time.checked_add_signed(by).unwrap_or(Time::MAX_UTC)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn at(minutes: i64) -> Time {
        DateTime::UNIX_EPOCH + Duration::minutes(minutes)
    }

    fn session(ended_at: Option<Time>) -> Session {
        Session {
            id: String::new(),
            project_id: String::new(),
            started_at: at(0),
            ended_at,
            duration: ended_at.map_or(0, |end| (end - at(0)).num_nanoseconds().unwrap()),
            client_ip: String::new(),
            attributes: Value::Null,
            app_version: String::new(),
            server_name: String::new(),
            has_recording: false,
            trace_id: String::new(),
            recording_reasons: Vec::new(),
        }
    }

    fn settled(ended_at: Option<i64>, recorded: &[i64]) -> (Option<Time>, i64, Time) {
        let recorded = recorded.iter().map(|minute| Activity {
            at: at(*minute),
            received: at(*minute),
        });
        let mut session = session(ended_at.map(at));
        let cutoff = session.settle(&recorded.collect::<Vec<_>>());
        (session.ended_at, session.duration / 60_000_000_000, cutoff)
    }

    #[test]
    fn a_session_ends_where_its_recording_says() {
        assert_eq!(settled(None, &[]), (None, 0, at(65)));
        assert_eq!(settled(Some(90), &[]), (Some(at(65)), 65, at(65)));
        assert_eq!(settled(None, &[3, 9]), (Some(at(9)), 9, at(65)));
        assert_eq!(settled(Some(12), &[9]), (Some(at(12)), 12, at(65)));
        assert_eq!(settled(Some(40), &[9]), (Some(at(9)), 9, at(65)));
        assert_eq!(settled(None, &[9, 600]), (Some(at(9)), 9, at(9)));
    }

    #[test]
    fn a_session_whose_recording_goes_on_has_no_end() {
        let mut session = session(None);
        session.started_at = Utc::now() - Duration::minutes(20);
        let at = Utc::now() - Duration::minutes(1);
        session.settle(&[Activity { at, received: at }]);
        assert!(session.has_recording && session.ended_at.is_none());
    }
}
