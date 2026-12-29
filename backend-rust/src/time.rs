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
    usual_date(&s).unwrap_or_else(|| any_date(s))
}

/// `display_date` for the layout nearly every stored time has: `2006-01-02 15:04:05.900`, where a `T` may
/// be between the date and the time, and a `Z` behind them.
fn usual_date(s: &str) -> Option<String> {
    let bytes = s.as_bytes().strip_suffix(b"Z").unwrap_or(s.as_bytes());
    let (time, fraction) = bytes.split_at_checked(19)?;
    let shape = b"0000-00-00 00:00:00";
    let fits = |(byte, place): (&u8, &u8)| match place {
        b'0' => byte.is_ascii_digit(),
        b' ' => matches!(byte, b' ' | b'T'),
        mark => byte == mark,
    };
    let number = |at: usize| (time[at] - b'0') * 10 + time[at + 1] - b'0';
    // Whether a February has 29 days is left to the calendar.
    let days = |month| match month {
        2 => 28,
        4 | 6 | 9 | 11 => 30,
        _ => 31,
    };
    let is_time = time.iter().zip(shape).all(fits)
        && (1..=12).contains(&number(5))
        && (1..=days(number(5))).contains(&number(8))
        && number(11) < 24
        && number(14) < 60
        && number(17) < 60;
    let digits = match fraction.split_first() {
        None => 0,
        Some((b'.', digits)) if (1..=9).contains(&digits.len()) => {
            let last = digits.iter().rposition(|digit| *digit != b'0');
            digits
                .iter()
                .all(u8::is_ascii_digit)
                .then_some(last.map_or(0, |last| last + 1))?
        }
        _ => return None,
    };
    if !is_time {
        return None;
    }
    let mut shown = String::with_capacity(30);
    shown.push_str(&s[..10]);
    shown.push('T');
    shown.push_str(&s[11..if digits == 0 { 19 } else { 20 + digits }]);
    shown.push('Z');
    Some(shown)
}

fn any_date(s: String) -> String {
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

    #[test]
    fn the_usual_layout_is_shown_like_any() {
        for (stored, is_usual) in [
            ("2026-12-25 05:47:49", true),
            ("2026-12-25 05:47:49.000", true),
            ("2026-12-25 05:47:49.120", true),
            ("2026-12-25 05:47:49.100000009", true),
            ("2026-12-25T05:47:49.010000000Z", true),
            ("2026-12-25T05:47:49Z", true),
            ("0001-01-01T00:00:00Z", true),
            ("2026-02-28 23:59:59.9", true),
            ("2026-12-31 23:59:59.9", true),
            ("2024-02-29 23:59:59.9", false),
            ("2026-02-29 23:59:59.9", false),
            ("2026-04-31 23:59:59.9", false),
            ("2026-04-00 23:59:59.9", false),
            ("2026-13-01 23:59:59.9", false),
            ("2026-12-25 24:00:00", false),
            ("2026-12-25 23:59:60", false),
            ("2026-12-25 05:47:49.", false),
            ("2026-12-25 05:47:49.1234567891", false),
            ("2026-12-25 05:47:49.12a", false),
            ("2026-12-25T05:47:49+01:00", false),
            ("2026-12-25 05:47", false),
            ("2026-12-25 05:47:4\u{e9}", false),
            ("Z", false),
            ("", false),
        ] {
            let usual = usual_date(stored);
            assert_eq!(usual.is_some(), is_usual, "{stored}");
            assert_eq!(display_date(stored.into()), any_date(stored.into()));
        }
    }
}
