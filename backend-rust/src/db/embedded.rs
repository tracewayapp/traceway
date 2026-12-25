//! The embedded SQLite databases: opening and migrating them.

use std::{
    env,
    time::{Duration, Instant},
};

use anyhow::Context;
use rusqlite::Connection;

use crate::monitoring;

/// The page cache of each telemetry connection, in KiB.
fn cache_size() -> i32 {
    let megabytes = env::var("SQLITE_CACHE_SIZE_MB").ok();
    megabytes
        .and_then(|megabytes| megabytes.parse::<i32>().ok())
        .filter(|megabytes| *megabytes > 0)
        .and_then(|megabytes| megabytes.checked_mul(1024))
        .unwrap_or(512 * 1024)
}

/// How many statements of `prepare_cached` a connection keeps. `rusqlite` keeps 16.
const STATEMENTS: usize = 100;

pub fn telemetry_settings(db: &Connection) -> rusqlite::Result<()> {
    db.busy_timeout(Duration::from_secs(5))?;
    db.pragma_update(None, "cache_size", -cache_size())?;
    db.execute_batch(
        "PRAGMA synchronous=NORMAL;
         PRAGMA temp_store=MEMORY; PRAGMA mmap_size=1073741824; PRAGMA wal_autocheckpoint=50000;",
    )
}

pub fn connect(path: &str, telemetry: bool) -> anyhow::Result<Connection> {
    monitoring::sql::before_open();
    let db = Connection::open(path)?;
    db.busy_timeout(Duration::from_secs(5))?;
    if telemetry {
        // A database takes this only while it is empty, and before it has a journal. Only the
        // connection that creates it asks: that takes the lock for writing.
        db.execute_batch("PRAGMA auto_vacuum=INCREMENTAL")?;
        telemetry_settings(&db)?;
    } else {
        db.execute_batch("PRAGMA synchronous=FULL; PRAGMA foreign_keys=ON;")?;
    }
    db.execute_batch("PRAGMA journal_mode=WAL;
        CREATE TABLE IF NOT EXISTS schema_migrations(version TEXT PRIMARY KEY, applied_at DATETIME DEFAULT (datetime('now')))")?;
    db.set_prepared_statement_cache_capacity(STATEMENTS);
    monitoring::sql::hook(&db, telemetry);
    monitoring::log(&if telemetry {
        format!(
            "SQLite telemetry database opened at {path} (page cache: {} MB per connection)",
            cache_size() / 1024
        )
    } else {
        format!("SQLite database opened at {path}")
    });
    if telemetry {
        warn_if_it_cannot_shrink(&db, path)?;
    }
    Ok(db)
}

/// Older releases created the file without auto-vacuum. Only rewriting all of it turns that on,
/// which is left to whoever runs the server.
fn warn_if_it_cannot_shrink(db: &Connection, path: &str) -> rusqlite::Result<()> {
    let (mode, unused): (i64, i64) = db.query_row(
        "SELECT auto_vacuum,freelist_count*page_size FROM pragma_auto_vacuum,pragma_freelist_count,pragma_page_size",
        [],
        |row| Ok((row.get(0)?, row.get(1)?)),
    )?;
    if mode == 0 {
        monitoring::log(&format!(
            "WARNING: {path} was created without auto-vacuum, so the file does not shrink when retention deletes rows ({} MB unused now). Convert it once: https://docs.tracewayapp.com/server/sqlite#reclaiming-disk-space",
            unused / (1024 * 1024)
        ));
    }
    Ok(())
}

/// Applies the `migrations` the database does not have yet, each with its name.
pub fn migrate(db: &mut Connection, dir: &str, migrations: &[(&str, &str)]) -> anyhow::Result<()> {
    for (name, sql) in migrations {
        if db
            .prepare_cached("SELECT 1 FROM schema_migrations WHERE version=?")?
            .exists([name])?
        {
            continue;
        }
        monitoring::log(&format!("migrations: applying {dir}/{name}"));
        let started = Instant::now();
        let tx = db.transaction()?;
        tx.execute_batch(sql)
            .with_context(|| format!("{name} failed"))?;
        tx.execute("INSERT INTO schema_migrations(version) VALUES (?)", [name])?;
        tx.commit()?;
        monitoring::log(&format!(
            "migrations: applied {dir}/{name} in {:.1?}",
            started.elapsed()
        ));
    }
    Ok(())
}
