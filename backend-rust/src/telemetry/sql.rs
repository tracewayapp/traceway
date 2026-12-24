//! The expressions that each store spells in its own way.

pub fn like_pattern(text: &str) -> String {
    let text = text
        .replace('\\', "\\\\")
        .replace('%', "\\%")
        .replace('_', "\\_");
    format!("%{text}%")
}

/// The text at the JSON path it binds. ClickHouse has maps and no such functions: its client writes
/// the lookup out (`remote::clickhouse::bind`).
pub fn json_string(column: &str) -> String {
    if cfg!(feature = "pgch") {
        return format!("mapValueOrNull({column},?)");
    }
    let function = if cfg!(feature = "duckdb") {
        "json_extract_string"
    } else {
        "json_extract"
    };
    format!("{function}({column},?)")
}

/// `json_string` to compare with a value: a missing key reads '' on ClickHouse, whose bloom filters
/// only know this form.
pub fn json_value(column: &str) -> String {
    if cfg!(feature = "pgch") {
        return format!("mapValue({column},?)");
    }
    json_string(column)
}

pub fn json_has(column: &str) -> String {
    if cfg!(feature = "pgch") {
        return format!("mapHas({column},?)");
    }
    format!("({} IS NOT NULL)", json_string(column))
}

pub fn epoch(column: &str) -> String {
    if cfg!(feature = "pgch") {
        return format!("toInt64(toUnixTimestamp({column}))");
    }
    if cfg!(feature = "duckdb") {
        format!("CAST(floor(epoch({column})) AS BIGINT)")
    } else {
        format!("unixepoch({column})")
    }
}

pub fn bucket(step: i64) -> String {
    bucket_of("recorded_at", step)
}

pub fn bucket_of(column: &str, step: i64) -> String {
    let seconds = epoch(column);
    if cfg!(any(feature = "duckdb", feature = "pgch")) {
        format!("CAST(floor({seconds}/{step}) AS BIGINT)*{step}")
    } else {
        // Bundled SQLite lacks floor(). Also align times before the Unix epoch.
        format!("({seconds}-(({seconds}%{step}+{step})%{step}))")
    }
}
