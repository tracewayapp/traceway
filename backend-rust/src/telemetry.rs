#[cfg(feature = "duckdb")]
pub use super::monitoring::duck::Connection;
#[cfg(feature = "pgch")]
pub use super::remote::{Connection, Row, params_from_iter};
#[cfg(feature = "duckdb")]
pub use duckdb::{Result, Row, ToSql, params, params_from_iter};
#[cfg(not(any(feature = "duckdb", feature = "pgch")))]
pub use rusqlite::{Connection, Result, Row, ToSql, params, params_from_iter};
#[cfg(feature = "pgch")]
pub use rusqlite::{Result, ToSql, params};

#[cfg(not(feature = "pgch"))]
#[cfg_attr(any(not(test), feature = "duckdb"), allow(dead_code))]
pub fn open(path: &str) -> anyhow::Result<Connection> {
    let mut db = open_store(path)?;
    migrate(&mut db)?;
    Ok(db)
}
#[cfg(not(any(feature = "duckdb", feature = "pgch")))]
pub fn open_store(path: &str) -> anyhow::Result<Connection> {
    super::connect(&file(path), true)
}
/// Opens further connections of the database for reads.
#[cfg(not(any(feature = "duckdb", feature = "pgch")))]
pub fn reader(
    _: &Connection,
    path: &str,
) -> anyhow::Result<impl Fn() -> anyhow::Result<Connection> + Send + Sync + 'static> {
    let file = file(path);
    Ok(move || {
        super::monitoring::sql::before_open();
        let db = Connection::open(&file)?;
        super::telemetry_settings(&db)?;
        // What must not wait for a writer must not be one.
        db.execute_batch("PRAGMA query_only=ON")?;
        super::monitoring::sql::hook(&db, true);
        Ok(db)
    })
}
#[cfg(not(any(feature = "duckdb", feature = "pgch")))]
fn file(path: &str) -> String {
    format!("{}_telemetry.db", path.strip_suffix(".db").unwrap_or(path))
}
#[cfg(not(any(feature = "duckdb", feature = "pgch")))]
pub fn migrate(db: &mut Connection) -> anyhow::Result<()> {
    super::migrate(db, "sqlite_telemetry", super::SQLITE_TELEMETRY)
}

#[cfg(feature = "duckdb")]
impl From<duckdb::Error> for super::Error {
    fn from(e: duckdb::Error) -> Self {
        super::monitoring::duck::failed(&e);
        super::storage_error(e, &["out of memory", "could not set lock on file"])
    }
}

#[cfg(feature = "duckdb")]
pub fn open_store(path: &str) -> anyhow::Result<Connection> {
    // Match the Go driver's file format even when linked against DuckDB 2.x.
    let config = duckdb::Config::default().with("storage_compatibility_version", "v1.5.0")?;
    let file = format!(
        "{}_telemetry.duckdb",
        path.strip_suffix(".db").unwrap_or(path)
    );
    let db = Connection::from(duckdb::Connection::open_with_flags(&file, config)?);
    db.execute_batch("SET preserve_insertion_order=false;CREATE TABLE IF NOT EXISTS schema_migrations(version VARCHAR PRIMARY KEY, applied_at TIMESTAMP DEFAULT now())")?;
    for setting in ["threads", "memory_limit", "checkpoint_threshold"] {
        if let Ok(value) = std::env::var(format!("DUCKDB_{}", setting.to_ascii_uppercase()))
            && !value.is_empty()
        {
            db.execute_batch(&format!("SET {setting}='{}'", value.replace('\'', "''")))?;
        }
    }
    super::monitoring::log(&format!("DuckDB telemetry database opened at {file}"));
    Ok(db)
}
/// Opens further connections of the database for reads.
#[cfg(feature = "duckdb")]
pub fn reader(
    db: &Connection,
    _: &str,
) -> anyhow::Result<impl Fn() -> anyhow::Result<Connection> + Send + Sync + 'static> {
    let db = std::sync::Mutex::new(db.try_clone()?);
    Ok(move || Ok(super::unwind::connection(&db).try_clone()?))
}
#[cfg(feature = "duckdb")]
pub fn migrate(db: &mut Connection) -> anyhow::Result<()> {
    for (name, sql) in super::DUCKDB_TELEMETRY {
        if db.query_row(
            "SELECT count(*) FROM schema_migrations WHERE version=?",
            [name],
            |r| r.get::<_, usize>(0),
        )? != 0
        {
            continue;
        }
        super::monitoring::log(&format!("migrations: applying duckdb_telemetry/{name}"));
        let started = std::time::Instant::now();
        let tx = db.transaction()?;
        tx.execute_batch(sql)
            .map_err(|e| anyhow::anyhow!("{name}: {e}"))?;
        tx.execute("INSERT INTO schema_migrations(version) VALUES (?)", [name])?;
        tx.commit()?;
        super::monitoring::log(&format!(
            "migrations: applied duckdb_telemetry/{name} in {}",
            super::monitoring::go_millis(started.elapsed())
        ));
    }
    Ok(())
}

pub fn like_pattern(text: &str) -> String {
    let text = text
        .replace('\\', "\\\\")
        .replace('%', "\\%")
        .replace('_', "\\_");
    format!("%{text}%")
}

pub fn json_string(column: &str) -> String {
    if cfg!(feature = "pgch") {
        // No such function: the ClickHouse client writes the lookup out (`remote::clickhouse::bind`).
        return format!("mapValueOrNull({column},?)");
    }
    let function = if cfg!(feature = "duckdb") {
        "json_extract_string"
    } else {
        "json_extract"
    };
    format!("{function}({column},?)")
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

pub fn span_insert(fields: &str) -> String {
    let args = vec!["?"; fields.split(',').count()].join(",");
    if cfg!(feature = "duckdb") {
        format!(
            "INSERT INTO spans_v2(project_id,trace_id,{fields},trace_key) VALUES(?,?,{args},?1||':'||?2)"
        )
    } else {
        format!("INSERT INTO spans_v2(project_id,trace_id,{fields}) VALUES(?,?,{args})")
    }
}

pub fn bucket(step: i64) -> String {
    let seconds = epoch("recorded_at");
    if cfg!(any(feature = "duckdb", feature = "pgch")) {
        format!("CAST(floor({seconds}/{step}) AS BIGINT)*{step}")
    } else {
        // Bundled SQLite lacks floor(). Also align times before the Unix epoch.
        format!("({seconds}-(({seconds}%{step}+{step})%{step}))")
    }
}
