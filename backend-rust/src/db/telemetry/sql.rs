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

/// How many buckets of `duration_bucket` there are to every doubling.
pub const DURATION_BUCKETS: u32 = 16;

/// The bucket of a duration, each a little wider than the one before. A percentile read from them
/// is within 2.2 % of the exact one.
pub fn duration_bucket(column: &str) -> String {
    if cfg!(any(feature = "duckdb", feature = "pgch")) {
        format!("CAST(floor(log2(greatest({column},1))*{DURATION_BUCKETS}) AS BIGINT)")
    } else {
        // `sqlite::reader` defines it: bundled SQLite has no logarithm.
        format!("duration_bucket({column})")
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

/// `column` contains the bound text, whatever its case.
pub fn contains(column: &str) -> String {
    if cfg!(feature = "pgch") {
        format!("positionCaseInsensitive({column},?)>0")
    } else {
        format!("instr(lower({column}),lower(?))>0")
    }
}

/// How many rows pass `test`.
pub fn tally(test: &str) -> String {
    format!("CAST(sum(CASE WHEN {test} THEN 1 ELSE 0 END) AS BIGINT)")
}

/// Whether the store computes quantiles.
pub const QUANTILES: bool = cfg!(any(feature = "duckdb", feature = "pgch"));

/// SQLite has no quantile function: it selects 0 here and `runs` reads the durations.
pub fn quantile(column: &str, q: f64) -> String {
    if cfg!(feature = "pgch") {
        format!("quantile({q})({column})")
    } else if cfg!(feature = "duckdb") {
        format!("quantile_cont({column},{q})")
    } else {
        "0".into()
    }
}

/// A UUID or a time as the text every store writes for it.
pub fn as_text(expression: &str) -> String {
    if cfg!(feature = "pgch") {
        format!("toString({expression})")
    } else if cfg!(feature = "duckdb") {
        format!("CAST({expression} AS VARCHAR)")
    } else {
        expression.into()
    }
}
