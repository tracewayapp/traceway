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

/// How many seconds before 1970 the first time is that SQLite can read, in the year -4713.
const SQLITE_FIRST: i64 = 210_866_760_000;

pub fn bucket(step: i64) -> String {
    bucket_of("recorded_at", step)
}

pub fn bucket_of(column: &str, step: i64) -> String {
    let seconds = epoch(column);
    if cfg!(feature = "duckdb") {
        format!("CAST(floor(epoch({column})/{step}) AS BIGINT)*{step}")
    } else if cfg!(feature = "pgch") {
        format!("CAST(floor({seconds}/{step}) AS BIGINT)*{step}")
    } else {
        // Bundled SQLite lacks floor(), and its division rounds towards zero. Counted from before
        // the first time it can read, no time is negative.
        let before = SQLITE_FIRST / step + 1;
        format!("((({seconds}+{})/{step}-{before})*{step})", before * step)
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

/// `quantile` for several of them, which the store then sorts the values for only once.
pub fn quantiles_of<const N: usize>(column: &str, qs: [f64; N]) -> [String; N] {
    let list = qs.map(|q| q.to_string()).join(",");
    let mut place = 0;
    qs.map(|q| {
        place += 1;
        if cfg!(feature = "pgch") {
            format!("quantiles({list})({column})[{place}]")
        } else if cfg!(feature = "duckdb") {
            format!("quantile_cont({column},[{list}])[{place}]")
        } else {
            quantile(column, q)
        }
    })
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

#[cfg(all(test, not(feature = "pgch")))]
mod tests {
    use super::*;
    use crate::db::telemetry;

    #[test]
    fn a_bucket_starts_at_a_multiple_of_its_step_since_1970() {
        let folder = tempfile::tempdir().unwrap();
        let path = folder.path().join("traceway.db");
        let db = telemetry::open(path.to_str().unwrap()).unwrap();
        let bucket = |time: &str, step| -> i64 {
            let sql = format!("SELECT {}", bucket_of(&format!("TIMESTAMP '{time}'"), step));
            let sql = if cfg!(feature = "duckdb") {
                sql
            } else {
                sql.replace("TIMESTAMP ", "")
            };
            db.query_row(&sql, [], |row| row.get(0)).unwrap()
        };
        assert_eq!(bucket("1970-01-01 00:00:00", 60), 0);
        assert_eq!(bucket("1969-12-31 23:59:59.999999", 60), -60);
        assert_eq!(bucket("2025-06-15 14:59:59.999999", 3600), 1_749_996_000);
        assert_eq!(bucket("2025-06-15 15:00:00", 3600), 1_749_999_600);
        // Seven hours divide neither the day nor the time since 1970.
        assert_eq!(bucket("2025-06-15 15:00:00", 25_200), 1_749_988_800);
        assert_eq!(bucket("0001-01-01 00:00:00", 86_400), -62_135_596_800);
    }
}
