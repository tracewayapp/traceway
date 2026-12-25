//! Times as they are stored and answered: RFC 3339 in UTC, down to nanoseconds.

use chrono::{DateTime, SecondsFormat, Utc};

use crate::error::{Result, err, invalid};

/// The time as text.
pub fn stamp(d: DateTime<Utc>) -> String {
    d.to_rfc3339_opts(SecondsFormat::Nanos, true)
}

pub fn now() -> String {
    stamp(Utc::now())
}

/// A time in milliseconds as the telemetry store keeps it.
pub fn timestamp(milliseconds: i64) -> Result<String> {
    let time = DateTime::from_timestamp_millis(milliseconds);
    time.map(stamp).ok_or_else(|| err(400, "invalid timestamp"))
}

/// A time a client sent.
pub fn date(s: &str) -> Result<DateTime<Utc>> {
    s.parse().map_err(|_| invalid())
}

/// A stored time as answers show it, without trailing zeros. Rows of the Go server on SQLite hold
/// `2006-01-02 15:04:05.9 +0000 UTC`.
pub fn display_date(s: String) -> String {
    let s = s.replace(" +0000 UTC", "Z").replace(' ', "T");
    let s = if s
        .get(19..)
        .is_some_and(|rest| !rest.contains(['Z', '+', '-']))
    {
        format!("{s}Z")
    } else {
        s
    };
    date(&s)
        .map(|d| {
            let t = d.format("%Y-%m-%dT%H:%M:%S%.9f").to_string();
            format!("{}Z", t.trim_end_matches('0').trim_end_matches('.'))
        })
        .unwrap_or(s)
}
