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

/// A stored time as answers show it, without trailing zeros. SQLite holds
/// `2006-01-02 15:04:05.9 +0000 UTC`, where Go may add its monotonic clock as ` m=+2.06`.
pub fn display_date(s: String) -> String {
    let s = in_utc(&s).map_or(s, stamp).replace(' ', "T");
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

/// A time as Go prints it, which some it stored in the time zone of its host.
fn in_utc(s: &str) -> Option<DateTime<Utc>> {
    let (time, zone) = s
        .rsplit_once(" m=")
        .map_or(s, |(time, _)| time)
        .rsplit_once(' ')?;
    let time = DateTime::parse_from_str(time, "%Y-%m-%d %H:%M:%S%.f %z").ok()?;
    (!zone.is_empty()).then(|| time.to_utc())
}

/// A stored time in the layout of `stamp`, which telemetry keeps.
pub fn restamp(s: String) -> String {
    let shown = display_date(s);
    date(&shown).map(stamp).unwrap_or(shown)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn stored_times_are_read_in_every_layout() {
        for stored in [
            "2026-12-25T05:47:49.300000000Z",
            "2026-12-25 05:47:49.3 +0000 UTC",
            "2026-12-25 05:47:49.3 +0000 UTC m=+3602.063622361",
            "2026-12-25 05:47:49.3",
            "2026-12-25 06:47:49.3 +0100 CET",
            "2026-12-25 06:47:49.3 +0100 CET m=+3602.063622361",
            "2026-12-24 21:47:49.3 -0800 PST",
            "2026-12-25 11:32:49.3 +0545 +0545",
        ] {
            assert_eq!(display_date(stored.into()), "2026-12-25T05:47:49.3Z");
            assert_eq!(restamp(stored.into()), "2026-12-25T05:47:49.300000000Z");
        }
    }
}
