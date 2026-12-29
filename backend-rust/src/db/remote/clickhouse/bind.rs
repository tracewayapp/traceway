//! Arguments as ClickHouse takes them: named parameters for texts, literals for the rest.

use std::{collections::BTreeMap, sync::LazyLock};

use regex::{Captures, Regex};
use rusqlite::{Result, types::Value};

use crate::db::remote::{failure, placeholders};

/// What `DateTime` holds, as whole days: anything earlier or later is taken for its end.
const FIRST_TIME: (&str, &str) = ("1970", "1970-01-01T00:00:00Z");
const LAST_TIME: (&str, &str) = ("2106-02-07", "2106-02-07T06:28:15Z");

/// The columns that hold a time.
const TIMES: [&str; 8] = [
    "recorded_at",
    "bucket_start",
    "fired_at",
    "timestamp",
    "started_at",
    "ended_at",
    "start_time",
    "end_time",
];
/// The functions `telemetry::json_string` and its like write for a map.
const LOOKUPS: [&str; 3] = ["mapValueOrNull(", "mapValue(", "mapHas("];
static MAP_LOOKUP: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"map(ValueOrNull|Value|Has)\(([\w.]+),(\{p[0-9]+:String\})\)")
        .expect("a valid pattern")
});

/// Whether the next argument of a statement that goes so far is compared with a time.
fn is_time_next(before: &str) -> bool {
    let compared = if let Some(range) = before.strip_suffix(" AND ") {
        let start = range.trim_end_matches(|c: char| c.is_ascii_digit());
        start.strip_suffix(" BETWEEN ?")
    } else if let Some(equal) = before.strip_suffix('=') {
        Some(equal.strip_suffix(['<', '>']).unwrap_or(equal))
    } else {
        before
            .strip_suffix(['<', '>'])
            .or_else(|| before.strip_suffix(" BETWEEN "))
    };
    compared.is_some_and(|column| TIMES.iter().any(|time| column.ends_with(time)))
}

/// Whether the next argument is the key of a map, as a path into JSON.
fn is_key_next(before: &str) -> bool {
    let Some(before) = before.strip_suffix(',') else {
        return false;
    };
    let function = before.trim_end_matches(|c: char| c.is_alphanumeric() || matches!(c, '_' | '.'));
    function.len() < before.len() && LOOKUPS.iter().any(|name| function.ends_with(name))
}

/// The statement for the server, and the parameters of its URL.
pub fn bind(sql: &str, args: &[Value]) -> Result<(String, Vec<(String, String)>)> {
    let mut params = BTreeMap::new();
    let mut missing = false;
    let sql = placeholders::replace(sql, |position, before| {
        let value = position.checked_sub(1).and_then(|index| args.get(index));
        match value {
            Some(Value::Text(text)) => {
                let (value, marker) = parameter(position, text, before);
                params.insert(format!("param_p{position}"), value);
                marker
            }
            Some(Value::Real(number)) => number.to_string(),
            Some(Value::Integer(number)) => number.to_string(),
            Some(Value::Null) => "NULL".into(),
            Some(Value::Blob(_)) | None => {
                missing = true;
                String::new()
            }
        }
    });
    if missing {
        return Err(failure("missing SQL argument"));
    }
    let params = params.into_iter().collect();
    if !LOOKUPS.iter().any(|name| sql.contains(name)) {
        return Ok((sql, params));
    }
    let sql = MAP_LOOKUP.replace_all(&sql, |found: &Captures| {
        let (map, key) = (&found[2], &found[3]);
        match &found[1] {
            "Value" => format!("{map}[{key}]"),
            "Has" => format!("mapContains({map},{key})"),
            _ => format!("if(mapContains({map},{key}),{map}[{key}],NULL)"),
        }
    });
    Ok((sql.into_owned(), params))
}

/// The value of a text parameter, and what stands for it in the statement.
fn parameter(position: usize, text: &str, before: &str) -> (String, String) {
    let string = format!("{{p{position}:String}}");
    if is_time_next(before) {
        let marker = format!("parseDateTime64BestEffort({string},9,'UTC')");
        return (escaped(storable(text)), marker);
    }
    if is_key_next(before)
        && let Some(key) = json_key(text)
    {
        return (escaped(&key), string);
    }
    if before.ends_with("LIMIT ") || before.ends_with("OFFSET ") {
        return (escaped(text), format!("{{p{position}:UInt64}}"));
    }
    (escaped(text), string)
}

/// The key of a path such as `$."service.name"`.
fn json_key(path: &str) -> Option<String> {
    serde_json::from_str(path.strip_prefix("$.")?).ok()
}

/// A time within what the server can compare. A request without a start asks from the year 1.
fn storable(time: &str) -> &str {
    if !time.starts_with(|c: char| c.is_ascii_digit()) {
        time
    } else if time < FIRST_TIME.0 {
        FIRST_TIME.1
    } else if time > LAST_TIME.0 {
        LAST_TIME.1
    } else {
        time
    }
}

fn escaped(text: &str) -> String {
    let mut escaped = String::with_capacity(text.len());
    for c in text.chars() {
        match c {
            '\0' => escaped.push_str("\\0"),
            '\t' => escaped.push_str("\\t"),
            '\n' => escaped.push_str("\\n"),
            '\r' => escaped.push_str("\\r"),
            '\\' | '\'' => escaped.extend(['\\', c]),
            _ => escaped.push(c),
        }
    }
    escaped
}

#[cfg(test)]
mod tests {
    use super::*;

    fn text(text: &str) -> Value {
        Value::Text(text.into())
    }

    #[test]
    fn times_stay_within_what_the_server_holds() {
        for (at, kept) in [
            ("0001-01-01T00:00:00.000000000Z", "1970-01-01T00:00:00Z"),
            ("9999-12-31T00:00:00.000000000Z", "2106-02-07T06:28:15Z"),
            (
                "2026-01-02T03:04:05.000000006Z",
                "2026-01-02T03:04:05.000000006Z",
            ),
        ] {
            let sql = "SELECT 1 FROM logs WHERE timestamp>=?1 AND body=?2";
            let (_, params) = bind(sql, &[text(at), text(at)]).unwrap();
            assert_eq!(params[0].1, kept);
            assert_eq!(params[1].1, at);
        }
    }

    #[test]
    fn parameters_have_types() {
        let (sql, params) = bind(
            "SELECT '?',?2,?3,?4,?1,?1 FROM logs WHERE timestamp BETWEEN ?5 AND ?6 LIMIT ?7 OFFSET ?8",
            &[
                text("ü?\t\n\\"),
                Value::Null,
                Value::Integer(-9),
                Value::Real(0.25),
                text("2026-01-01"),
                text("2026-01-02"),
                text("3"),
                text("1"),
            ],
        )
        .unwrap();
        assert_eq!(
            sql,
            "SELECT '?',NULL,-9,0.25,{p1:String},{p1:String} FROM logs WHERE timestamp BETWEEN parseDateTime64BestEffort({p5:String},9,'UTC') AND parseDateTime64BestEffort({p6:String},9,'UTC') LIMIT {p7:UInt64} OFFSET {p8:UInt64}"
        );
        assert_eq!(params.len(), 5);
        assert_eq!(params[0].1, "ü?\\t\\n\\\\");
        assert!(bind("SELECT ?2", &[Value::Null]).is_err());
    }

    #[test]
    fn a_time_is_known_by_what_it_is_compared_with() {
        for before in [
            "timestamp>=",
            "s.started_at<",
            "recorded_at=",
            "e.end_time>",
            "recorded_at BETWEEN ",
            "recorded_at BETWEEN ? AND ",
            "recorded_at BETWEEN ?12 AND ",
        ] {
            assert!(is_time_next(before), "{before}");
        }
        for before in [
            "timestamp",
            "timestamp ",
            "timestamp> ",
            "name=",
            "timestamp>=? AND ",
            "count BETWEEN ?1 AND ",
            "timestamp BETWEEN 1 AND ",
            "timestamp=>",
        ] {
            assert!(!is_time_next(before), "{before}");
        }
        assert!(is_key_next("mapHas(x.tags,") && is_key_next("NOT mapValue(tags,"));
        assert!(!is_key_next("mapHas(,") && !is_key_next("map(tags,") && !is_key_next("tags,"));
    }

    #[test]
    fn keys_of_maps_are_no_paths() {
        let (sql, params) = bind(
            "SELECT mapValueOrNull(tags,?1) FROM m WHERE mapValue(tags,?1)=?2 AND NOT mapHas(x.tags,?1)",
            &[text(r#"$."a\"b""#), text("$.v")],
        )
        .unwrap();
        assert_eq!(
            sql,
            "SELECT if(mapContains(tags,{p1:String}),tags[{p1:String}],NULL) FROM m WHERE tags[{p1:String}]={p2:String} AND NOT mapContains(x.tags,{p1:String})"
        );
        let values: Vec<_> = params.iter().map(|(_, value)| value.as_str()).collect();
        assert_eq!(values, ["a\"b", "$.v"]);
    }
}
