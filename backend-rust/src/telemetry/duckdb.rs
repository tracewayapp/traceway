//! Telemetry in a DuckDB file next to the main database.

use std::{env, sync::Mutex, time::Instant};

use anyhow::Context;

use super::{Connection, params};
use crate::{DUCKDB_TELEMETRY, Error, monitoring, unwind};

impl From<duckdb::Error> for Error {
    fn from(error: duckdb::Error) -> Self {
        monitoring::duck::failed(&error);
        Self::storage(error, &["out of memory", "could not set lock on file"])
    }
}

/// Opens the telemetry of the main database at `path`.
pub fn open_store(path: &str) -> anyhow::Result<Connection> {
    // The format every DuckDB from 1.5 reads: the Go server opens the same file.
    let config = duckdb::Config::default().with("storage_compatibility_version", "v1.5.0")?;
    let file = format!(
        "{}_telemetry.duckdb",
        path.strip_suffix(".db").unwrap_or(path)
    );
    let db = Connection::from(duckdb::Connection::open_with_flags(&file, config)?);
    db.execute_batch(
        "SET preserve_insertion_order=false;
         CREATE TABLE IF NOT EXISTS schema_migrations(
            version VARCHAR PRIMARY KEY, applied_at TIMESTAMP DEFAULT now())",
    )?;
    for setting in ["threads", "memory_limit", "checkpoint_threshold"] {
        let variable = format!("DUCKDB_{}", setting.to_ascii_uppercase());
        if let Ok(value) = env::var(variable)
            && !value.is_empty()
        {
            db.execute_batch(&format!("SET {setting}='{}'", value.replace('\'', "''")))?;
        }
    }
    monitoring::log(&format!("DuckDB telemetry database opened at {file}"));
    Ok(db)
}

/// Opens further connections of the database for reads.
pub fn reader(
    db: &Connection,
    _: &str,
) -> anyhow::Result<impl Fn() -> anyhow::Result<Connection> + Send + Sync + 'static> {
    let db = Mutex::new(db.try_clone()?);
    Ok(move || Ok(unwind::connection(&db).try_clone()?))
}

pub fn migrate(db: &mut Connection) -> anyhow::Result<()> {
    for (name, sql) in DUCKDB_TELEMETRY {
        let applied: usize = db.query_row(
            "SELECT count(*) FROM schema_migrations WHERE version=?",
            params![name],
            |row| row.get(0),
        )?;
        if applied > 0 {
            continue;
        }
        monitoring::log(&format!("migrations: applying duckdb_telemetry/{name}"));
        let started = Instant::now();
        let tx = db.transaction()?;
        tx.execute_batch(sql).with_context(|| name.to_string())?;
        tx.execute(
            "INSERT INTO schema_migrations(version) VALUES (?)",
            params![name],
        )?;
        tx.commit()?;
        monitoring::log(&format!(
            "migrations: applied duckdb_telemetry/{name} in {:.1?}",
            started.elapsed()
        ));
    }
    Ok(())
}
