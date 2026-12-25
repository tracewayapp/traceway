//! How a value is written in a table.
use chrono::{DateTime, SecondsFormat};
use serde_json::Value;

const MAX_WIDTH: usize = 160;

/// A value on its own.
pub fn text(value: &Value) -> String {
    match value {
        Value::Null => "-".into(),
        Value::String(text) if text.is_empty() => "-".into(),
        Value::String(text) => text.clone(),
        Value::Array(values) => {
            let values: Vec<_> = values.iter().map(text).collect();
            format!("[{}]", values.join(" "))
        }
        Value::Number(number) if number.is_f64() => number.as_f64().unwrap_or_default().to_string(),
        _ => value.to_string(),
    }
}

/// A field of a row, as its name asks for. `recordedDate` and `startedDate` are the short forms of
/// `recordedAt` and `startedAt`.
pub fn cell(row: &Value, field: &str) -> String {
    let value = &row[field];
    match field {
        "body" => log_line(row),
        "stackTrace" => first_line(value.as_str().unwrap_or_default()).into(),
        "timestamp" | "firstSeen" | "lastSeen" => time(value, "%Y-%m-%d %H:%M:%S"),
        "recordedDate" => time(&row["recordedAt"], "%Y-%m-%d %H:%M:%S"),
        "startedDate" => time(&row["startedAt"], "%Y-%m-%d %H:%M:%S"),
        "startedAt" => {
            let time = DateTime::parse_from_rfc3339(value.as_str().unwrap_or_default());
            time.map(|time| time.to_utc().to_rfc3339_opts(SecondsFormat::Secs, true))
                .unwrap_or_default()
        }
        "duration" | "p50Duration" | "p95Duration" | "p99Duration" => {
            duration(value.as_i64().unwrap_or_default())
        }
        "impact" => format!("{:.2}", value.as_f64().unwrap_or_default()),
        "current" => if value == true { "*" } else { " " }.into(),
        "hasRecording" => if value == true { "yes" } else { "-" }.into(),
        "user" => {
            let names = ["userId", "user.id", "email", "user.email"];
            let mut names = names.iter().map(|name| text(&row["attributes"][name]));
            names.find(|name| name != "-").unwrap_or_else(|| "-".into())
        }
        _ => text(value),
    }
}

pub fn time(value: &Value, format: &str) -> String {
    let time = DateTime::parse_from_rfc3339(value.as_str().unwrap_or_default());
    time.map(|time| time.format(format).to_string())
        .unwrap_or_default()
}

fn first_line(text: &str) -> &str {
    text.split(['\n', '\r']).next().unwrap_or_default()
}

/// The first line of a log's body, or its attributes when it has none.
fn log_line(row: &Value) -> String {
    let body = row["body"].as_str().unwrap_or_default();
    if !body.trim().is_empty() {
        return first_line(body).into();
    }
    let attributes = &row["logAttributes"];
    let event = attributes["event.name"].as_str().unwrap_or_default();
    let mut words = vec![];
    if !event.is_empty() {
        words.push(format!("[{event}]"));
    }
    let mut fields: Vec<_> = attributes.as_object().into_iter().flatten().collect();
    fields.sort_by_key(|(key, _)| *key);
    for (key, value) in fields.into_iter().filter(|(key, _)| *key != "event.name") {
        let value = first_line(value.as_str().unwrap_or_default());
        words.push(format!("{key}={value}"));
    }
    let line = words.join(" ");
    if line.is_empty() {
        return "-".into();
    }
    if line.chars().count() > MAX_WIDTH {
        let start: String = line.chars().take(MAX_WIDTH - 1).collect();
        return start + "…";
    }
    line
}

/// Writes nanoseconds as `1h2m3.5s`, `12.5ms`, `3µs` or `40ns`.
pub fn duration(nanoseconds: i64) -> String {
    let sign = if nanoseconds < 0 { "-" } else { "" };
    let n = nanoseconds.unsigned_abs();
    let decimal = |n: u64, digits: u32| {
        let one = 10u64.pow(digits);
        let fraction = format!("{:0width$}", n % one, width = digits as usize);
        match fraction.trim_end_matches('0') {
            "" => (n / one).to_string(),
            fraction => format!("{}.{fraction}", n / one),
        }
    };
    let text = match n {
        0 => "0".into(),
        1..1_000 => format!("{n}ns"),
        1_000..1_000_000 => decimal(n, 3) + "µs",
        1_000_000..1_000_000_000 => decimal(n, 6) + "ms",
        _ => {
            const MINUTE: u64 = 60_000_000_000;
            let seconds = decimal(n % MINUTE, 9) + "s";
            match (n / MINUTE / 60, n / MINUTE % 60) {
                (0, 0) => seconds,
                (0, minutes) => format!("{minutes}m{seconds}"),
                (hours, minutes) => format!("{hours}h{minutes}m{seconds}"),
            }
        }
    };
    format!("{sign}{text}")
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn durations() {
        for (nanoseconds, expected) in [
            (0, "0"),
            (40, "40ns"),
            (3_000, "3µs"),
            (12_050_000, "12.05ms"),
            (1_500_000_000, "1.5s"),
            (60_000_000_000, "1m0s"),
            (3_723_500_000_000, "1h2m3.5s"),
            (-1_000_000, "-1ms"),
        ] {
            assert_eq!(duration(nanoseconds), expected);
        }
    }

    #[test]
    fn log_lines_fall_back_to_attributes() {
        let row =
            json!({"body": " ", "logAttributes": {"b": "2\n3", "event.name": "click", "a": "1"}});
        assert_eq!(cell(&row, "body"), "[click] a=1 b=2");
        assert_eq!(cell(&json!({"body": "one\ntwo"}), "body"), "one");
        assert_eq!(cell(&json!({}), "body"), "-");
    }
}
