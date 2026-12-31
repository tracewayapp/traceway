//! Telemetry in a DuckDB file next to the main database.

use std::{
    env,
    sync::{
        Mutex, MutexGuard,
        atomic::{AtomicUsize, Ordering},
    },
    time::Instant,
};

use anyhow::Context;

use super::{Connection, over_limit, params, rows::KEYS};
use crate::{DUCKDB_TELEMETRY, Error, db::reset, monitoring};

impl From<duckdb::Error> for Error {
    fn from(error: duckdb::Error) -> Self {
        monitoring::duck::failed(&error);
        let transient = ["out of memory", "could not set lock on file"];
        let message = error.to_string().to_lowercase();
        let is_transient = transient.iter().any(|part| message.contains(part));
        Self::storage(&error, is_transient, over_limit(&error))
    }
}

/// How large the log may get before its rows move into the file, which every upload waits for. DuckDB's
/// own 16 MB are a few seconds of uploads.
const CHECKPOINT_THRESHOLD: &str = "128MB";

/// A statement that is kept prepared also keeps its last result, which should not have more rows.
pub const KEPT_ROWS: usize = 10_000;

/// Opens the telemetry of the main database at `path`.
pub fn open_store(path: &str) -> anyhow::Result<Connection> {
    // The format every DuckDB from 1.5 reads: the Go server opens the same file.
    let config = duckdb::Config::default().with("storage_compatibility_version", "v1.5.0")?;
    let file = format!(
        "{}_telemetry.duckdb",
        path.strip_suffix(".db").unwrap_or(path)
    );
    let db = duckdb::Connection::open_with_flags(&file, config).map_err(|error| {
        let advice = advice(&error.to_string());
        let error = anyhow::Error::from(error);
        match advice {
            Some(advice) => error.context(advice),
            None => error,
        }
    })?;
    let db = Connection::from(db);
    db.execute_batch(&format!(
        "SET preserve_insertion_order=false;
         SET checkpoint_threshold='{CHECKPOINT_THRESHOLD}';
         CREATE TABLE IF NOT EXISTS schema_migrations(
            version VARCHAR PRIMARY KEY, applied_at TIMESTAMP DEFAULT now())"
    ))?;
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

/// What to do about a store that DuckDB does not open. Version 1.5 in the Go server reads its log after two
/// interrupted checkpoints, version 2.0 calls the same log corrupt.
fn advice(error: &str) -> Option<&'static str> {
    error.contains("more than one checkpoint marker").then_some(
        "The Go server was stopped twice while it tidied up its DuckDB file. No data is lost: \
         start the Go server once more, stop it after a minute, and start this one again",
    )
}

/// Opens further connections of the database for reads.
pub fn reader(
    db: &Connection,
    _: &str,
) -> anyhow::Result<impl Fn() -> anyhow::Result<Connection> + Send + Sync + 'static> {
    let db = Mutex::new(db.try_clone()?);
    Ok(move || Ok(reset::connection(&db).try_clone()?))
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

/// DuckDB has no index that would want the rows of a table in an order.
pub fn sorted_by(_: &str) -> Option<[&'static str; KEYS]> {
    None
}

/// How many uploads that only append rows are stored side by side.
pub fn writers() -> usize {
    std::thread::available_parallelism().map_or(1, |cores| cores.get().min(4))
}

/// The connections for those.
pub struct Writers {
    next: AtomicUsize,
    connections: Vec<Mutex<Connection>>,
}

impl Writers {
    pub fn new(db: &Connection) -> anyhow::Result<Self> {
        let connections = (0..writers()).map(|_| Ok(Mutex::new(db.try_clone()?)));
        Ok(Self {
            connections: connections.collect::<anyhow::Result<_>>()?,
            next: AtomicUsize::default(),
        })
    }

    pub fn acquire(&self) -> MutexGuard<'_, Connection> {
        let next = self.next.fetch_add(1, Ordering::Relaxed);
        reset::connection(&self.connections[next % self.connections.len()])
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const POINT: &str = "INSERT INTO metric_points(project_id,name,value,tags,recorded_at)
        VALUES ('p','m',1,'{}',now())";

    #[test]
    fn space_is_reclaimed_while_uploads_are_stored() {
        let folder = tempfile::tempdir().unwrap();
        let path = folder.path().join("traceway.db");
        let db = super::super::open(path.to_str().unwrap()).unwrap();
        let writers = Writers::new(&db).unwrap();
        let mut writer = writers.acquire();
        let upload = writer.transaction().unwrap();
        upload.execute(POINT, []).unwrap();
        db.execute(POINT, []).unwrap();
        db.execute("DELETE FROM metric_points", []).unwrap();
        db.execute_batch("CHECKPOINT").unwrap();
        upload.commit().unwrap();
        let points: i64 = db
            .query_row("SELECT count(*) FROM metric_points", [], |row| row.get(0))
            .unwrap();
        assert_eq!(points, 1);
    }
}
