//! The embedded SQLite databases: opening and migrating them.

use super::*;

fn cache_kib() -> i32 {
    env::var("SQLITE_CACHE_SIZE_MB")
        .ok()
        .and_then(|v| v.parse::<i32>().ok())
        .filter(|v| *v > 0)
        .and_then(|v| v.checked_mul(1024))
        .unwrap_or(512 * 1024)
}
pub fn telemetry_settings(db: &Connection) -> rusqlite::Result<()> {
    db.busy_timeout(Duration::from_secs(5))?;
    db.pragma_update(None, "cache_size", -cache_kib())?;
    db.execute_batch(
        "PRAGMA auto_vacuum=INCREMENTAL; PRAGMA synchronous=NORMAL;
         PRAGMA temp_store=MEMORY; PRAGMA mmap_size=1073741824; PRAGMA wal_autocheckpoint=50000;",
    )
}
pub fn connect(path: &str, telemetry: bool) -> anyhow::Result<Connection> {
    monitoring::sql::before_open();
    let db = Connection::open(path)?;
    db.busy_timeout(Duration::from_secs(5))?;
    if telemetry {
        telemetry_settings(&db)?;
    } else {
        db.execute_batch("PRAGMA synchronous=FULL; PRAGMA foreign_keys=ON;")?;
    }
    db.execute_batch("PRAGMA journal_mode=WAL;
        CREATE TABLE IF NOT EXISTS schema_migrations(version TEXT PRIMARY KEY, applied_at DATETIME DEFAULT (datetime('now')))")?;
    monitoring::sql::hook(&db, telemetry);
    monitoring::log(&if telemetry {
        format!(
            "SQLite telemetry database opened at {path} (page cache: {} MB per connection)",
            cache_kib() / 1024
        )
    } else {
        format!("SQLite database opened at {path}")
    });
    Ok(db)
}
pub fn migrate(
    db: &mut rusqlite::Connection,
    dir: &str,
    migrations: &[(&str, &str)],
) -> anyhow::Result<()> {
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
            .map_err(|e| anyhow::anyhow!("{name}: {e}"))?;
        tx.execute("INSERT INTO schema_migrations(version) VALUES (?)", [name])?;
        tx.commit()?;
        monitoring::log(&format!(
            "migrations: applied {dir}/{name} in {}",
            monitoring::go_millis(started.elapsed())
        ));
    }
    Ok(())
}
