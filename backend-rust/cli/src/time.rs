//! Points and spans of time as the flags and tools take them.
use crate::error::{Failure, Kind, Result, usage};
use chrono::{DateTime, SecondsFormat, TimeDelta, Utc};
use serde_json::Value;

pub type Time = DateTime<Utc>;
type Parsed<T> = std::result::Result<T, String>;

pub fn parse(text: &str) -> Parsed<Time> {
    DateTime::parse_from_rfc3339(text)
        .map(|time| time.to_utc())
        .map_err(|_| format!("{text:?} is not an RFC 3339 time"))
}

/// As the API takes a time in a query string or a body.
pub fn stamp(time: Time) -> String {
    time.to_rfc3339_opts(SecondsFormat::AutoSi, true)
}

/// Reads spans such as `90s`, `1.5h` and `1h30m`, and whole days such as `7d`.
pub fn parse_duration(text: &str) -> Parsed<TimeDelta> {
    let invalid = || format!("{text:?} is not a duration such as 30m, 1h30m or 7d");
    if let Some(days) = text.strip_suffix('d') {
        let days = days.parse::<u16>().map_err(|_| invalid())?;
        return Ok(TimeDelta::days(days.into()));
    }
    let mut rest = text;
    let mut nanoseconds = 0.0;
    while !rest.is_empty() {
        let number_end = rest.find(|c: char| !c.is_ascii_digit() && c != '.');
        let (number, tail) = rest.split_at(number_end.ok_or_else(invalid)?);
        let unit_end = tail.find(|c: char| c.is_ascii_digit() || c == '.');
        let (unit, tail) = tail.split_at(unit_end.unwrap_or(tail.len()));
        let scale = match unit {
            "ns" => 1.0,
            "us" | "µs" => 1e3,
            "ms" => 1e6,
            "s" => 1e9,
            "m" => 60e9,
            "h" => 3600e9,
            _ => return Err(invalid()),
        };
        nanoseconds += number.parse::<f64>().map_err(|_| invalid())? * scale;
        rest = tail;
    }
    if text.is_empty() {
        return Err(invalid());
    }
    if nanoseconds >= i64::MAX as f64 {
        return Err(format!("{text:?} is too long"));
    }
    Ok(TimeDelta::nanoseconds(nanoseconds as i64))
}

// The period a query covers: the last hour unless told otherwise. A doc comment here would become
// the description of the commands that take it.
#[derive(clap::Args, Default)]
pub struct Range {
    /// Relative time range, e.g. 1h, 24h, 7d (default: 1h, mutually exclusive with --from/--to)
    #[arg(long, allow_hyphen_values = true)]
    since: Option<String>,
    /// Start of explicit time range, RFC3339 (mutually exclusive with --since)
    #[arg(long, allow_hyphen_values = true)]
    from: Option<String>,
    /// End of explicit time range, RFC3339 (required with --from)
    #[arg(long, allow_hyphen_values = true)]
    to: Option<String>,
}

impl Range {
    fn parse(&self) -> Parsed<(Time, Time)> {
        let given = |value: &'_ Option<String>| value.clone().filter(|text| !text.is_empty());
        match (given(&self.since), given(&self.from), given(&self.to)) {
            (Some(_), None, None) | (None, None, None) => {
                let since = given(&self.since).unwrap_or_else(|| "1h".into());
                let length = parse_duration(&since)?;
                if length.is_zero() {
                    return Err("since must be longer than nothing".into());
                }
                let now = Utc::now();
                Ok((now - length, now))
            }
            (None, Some(from), Some(to)) => {
                let (from, to) = (parse(&from)?, parse(&to)?);
                if to < from {
                    return Err("from must not be after to".into());
                }
                Ok((from, to))
            }
            (None, _, _) => Err("from and to must be used together".into()),
            (Some(_), _, _) => Err("since cannot be combined with from and to".into()),
        }
    }

    pub fn resolve(&self) -> Result<(Time, Time)> {
        self.parse().map_err(|problem| {
            Failure::new(
                Kind::InvalidTimeRange,
                format!("invalid time range: {problem}"),
            )
            .hint("use --since DURATION (e.g. 1h, 24h, 7d) or --from RFC3339 --to RFC3339")
        })
    }

    /// The period in the arguments of a tool.
    pub fn of_tool(arguments: &Value) -> Result<(Time, Time)> {
        let text = |key: &str| arguments[key].as_str().map(String::from);
        let range = Self {
            since: text("since"),
            from: text("from"),
            to: text("to"),
        };
        range.parse().map_err(|problem| {
            usage(format!(
                "invalid time range: {problem}. Use since like 30m, 1h, 7d, or from+to as RFC3339; not both"
            ))
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_durations() {
        for (text, milliseconds) in [
            ("250ms", 250),
            ("90s", 90_000),
            ("1.5h", 5_400_000),
            ("1h30m", 5_400_000),
            ("7d", 604_800_000),
            (".5s", 500),
            ("0s", 0),
        ] {
            let expected = TimeDelta::milliseconds(milliseconds);
            assert_eq!(parse_duration(text), Ok(expected), "{text}");
        }
        assert_eq!(parse_duration("3us"), Ok(TimeDelta::microseconds(3)));
        for text in [
            "",
            "5",
            "h",
            "-1h",
            "1w",
            "1h ",
            "1.2.3s",
            ".s",
            "1hh",
            "7d2h",
            "1.5d",
            "99999999d",
        ] {
            assert!(parse_duration(text).is_err(), "{text}");
        }
    }

    #[test]
    fn reads_times() {
        let time = parse("2026-03-08T16:00:00+02:00").unwrap();
        assert_eq!(stamp(time), "2026-03-08T14:00:00Z");
        assert_eq!(
            parse("yesterday"),
            Err(r#""yesterday" is not an RFC 3339 time"#.into())
        );
    }

    #[test]
    fn resolves_ranges() {
        let range = |since: &str, from: &str, to: &str| {
            let text = |value: &str| (!value.is_empty()).then(|| value.to_owned());
            Range {
                since: text(since),
                from: text(from),
                to: text(to),
            }
            .parse()
        };
        let (from, to) = range("", "", "").unwrap();
        assert_eq!(to - from, TimeDelta::hours(1));
        let (early, late) = ("2026-01-01T00:00:00Z", "2026-01-02T00:00:00Z");
        assert!(range("", early, late).is_ok());
        assert!(range("", late, early).is_err());
        assert!(range("", early, "").is_err());
        assert!(range("1h", early, late).is_err());
        assert!(range("0d", "", "").is_err());
    }
}
