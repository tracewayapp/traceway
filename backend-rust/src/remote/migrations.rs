//! Migrates both databases, or refuses to when an older server could then no longer be started.

use std::{
    thread,
    time::{Duration, Instant},
};

use anyhow::{Context, ensure};
use chrono::Utc;
use flate2::Crc;
use rusqlite::Error;

use super::{clickhouse::Store as ClickHouse, postgres::Store as Postgres, setting};
use crate::{
    CH, PG,
    ext::{self, MigrationSet},
};

/// The table that holds the version of a database's schema.
const LEDGER: &str = "schema_migrations";
/// Held while the servers of this binary migrate both databases.
const LOCK: i64 = 824_737_010;

/// A server that migrates ClickHouse first may be on its way to PostgreSQL.
const HISTORY_PATIENCE: Duration = Duration::from_secs(60);
const HISTORY_POLL: Duration = Duration::from_millis(250);

type Migration = (&'static str, &'static str);

/// Brings both databases to the latest version.
pub fn run(postgres: &Postgres, clickhouse: &ClickHouse) -> anyhow::Result<()> {
    let may_upgrade = setting("RUST_ALLOW_SCHEMA_UPGRADE", "") == "true";
    let since = Instant::now();
    while !try_run(postgres, clickhouse, may_upgrade)? {
        ensure!(
            since.elapsed() < HISTORY_PATIENCE,
            "Only one of PostgreSQL and ClickHouse has a migration history. Check both database names before upgrading"
        );
        thread::sleep(HISTORY_POLL);
    }
    Ok(())
}

/// False, with nothing changed, when only one of the databases has been migrated.
fn try_run(
    postgres: &Postgres,
    clickhouse: &ClickHouse,
    may_upgrade: bool,
) -> anyhow::Result<bool> {
    // One transaction keeps the ledgers of the server and of its extensions together, and gives the
    // locks back when anything fails.
    postgres.begin()?;
    let result = migrate(postgres, clickhouse, may_upgrade).and_then(|migrated| {
        if migrated {
            postgres.commit()?;
        } else {
            postgres.rollback();
        }
        Ok(migrated)
    });
    if result.is_err() {
        postgres.rollback();
    }
    result
}

fn migrate(
    postgres: &Postgres,
    clickhouse: &ClickHouse,
    may_upgrade: bool,
) -> anyhow::Result<bool> {
    lock_ledger(postgres, LEDGER)?;
    postgres.command(&format!("SELECT pg_advisory_xact_lock({LOCK})"))?;
    let telemetry = telemetry_version(clickhouse, may_upgrade)?;
    let is_new = main_version(postgres, LEDGER)? == 0;
    if !may_upgrade && is_new != (telemetry == 0) {
        return Ok(false);
    }
    migrate_main(postgres, LEDGER, PG, may_upgrade)?;
    for MigrationSet { table, files } in ext::pg_migrations() {
        lock_ledger(postgres, table)?;
        migrate_main(postgres, table, files, may_upgrade)?;
    }
    migrate_telemetry(clickhouse, telemetry)?;
    Ok(true)
}

/// Takes the lock that golang-migrate, which other servers migrate with, takes for a ledger.
fn lock_ledger(postgres: &Postgres, table: &str) -> anyhow::Result<()> {
    let rows = postgres.query("SELECT current_schema(), current_database()", vec![])?;
    let names = rows.first().ok_or(Error::QueryReturnedNoRows)?;
    let schema: Option<String> = names.get(0)?;
    let database: String = names.get(1)?;
    let lock = ledger_lock(schema.as_deref().unwrap_or("public"), table, &database);
    postgres.command(&format!("SELECT pg_advisory_xact_lock({lock})"))?;
    Ok(())
}

fn ledger_lock(schema: &str, table: &str, database: &str) -> u32 {
    let mut crc = Crc::new();
    crc.update(format!("{schema}\0{table}\0{database}").as_bytes());
    crc.sum().wrapping_mul(1_486_364_155)
}

fn migrate_main(
    postgres: &Postgres,
    table: &str,
    files: &[Migration],
    may_upgrade: bool,
) -> anyhow::Result<()> {
    let applied = main_version(postgres, table)?;
    check(table, files, applied, may_upgrade)?;
    for (name, sql) in files {
        let version = version(name)?;
        if version > applied {
            postgres
                .command(sql)
                .with_context(|| format!("{table}/{name}"))?;
            postgres.command(&format!("DELETE FROM {table}"))?;
            postgres.command(&format!("INSERT INTO {table} VALUES ({version},false)"))?;
        }
    }
    Ok(())
}

/// The version a ledger of the main database is at. A missing one is created.
fn main_version(postgres: &Postgres, table: &str) -> anyhow::Result<i64> {
    let is_name = |byte: u8| byte.is_ascii_alphanumeric() || byte == b'_';
    ensure!(
        !table.is_empty() && table.bytes().all(is_name),
        "invalid migration table name: {table}"
    );
    postgres.command(&format!(
        "CREATE TABLE IF NOT EXISTS {table}(version bigint PRIMARY KEY,dirty boolean NOT NULL)"
    ))?;
    let rows = postgres.query(&format!("SELECT version,dirty FROM {table}"), vec![])?;
    ensure!(rows.len() <= 1, "Multiple PostgreSQL versions in {table}");
    let Some(row) = rows.first() else {
        return Ok(0);
    };
    let is_dirty: bool = row.get(1)?;
    ensure!(!is_dirty, "Postgres migrations ({table}) are dirty");
    Ok(row.get(0)?)
}

/// The version the telemetry is at, once it is certain that this binary may migrate it.
pub fn telemetry_version(clickhouse: &ClickHouse, may_upgrade: bool) -> anyhow::Result<i64> {
    let ledger = clickhouse.query(
        "SELECT name FROM system.tables WHERE database=currentDatabase() AND name='schema_migrations'",
        &[],
    )?;
    if ledger.is_empty() {
        return Ok(0);
    }
    let rows = clickhouse.query(
        "SELECT version,dirty FROM schema_migrations ORDER BY sequence DESC LIMIT 1",
        &[],
    )?;
    let applied = match rows.first() {
        Some(row) => {
            let is_dirty: bool = row.get(1)?;
            ensure!(!is_dirty, "ClickHouse migrations are dirty");
            row.get(0)?
        }
        None => 0,
    };
    check("ClickHouse", CH, applied, may_upgrade)?;
    Ok(applied)
}

fn migrate_telemetry(clickhouse: &ClickHouse, applied: i64) -> anyhow::Result<()> {
    if applied == 0 {
        clickhouse.command(
            "CREATE TABLE IF NOT EXISTS schema_migrations(version Int64, dirty UInt8, sequence UInt64) ENGINE=MergeTree ORDER BY sequence",
        )?;
    }
    for (name, sql) in CH {
        let version = version(name)?;
        if version > applied {
            record(clickhouse, version, true)?;
            clickhouse.command(sql).with_context(|| name.to_string())?;
            record(clickhouse, version, false)?;
        }
    }
    Ok(())
}

/// Notes that a migration of the telemetry starts, which leaves it dirty, or that it is done.
fn record(clickhouse: &ClickHouse, version: i64, is_dirty: bool) -> anyhow::Result<()> {
    let sequence = Utc::now()
        .timestamp_nanos_opt()
        .context("the clock is centuries off")?;
    clickhouse.command(&format!(
        "INSERT INTO schema_migrations VALUES ({version},{},{sequence})",
        u8::from(is_dirty)
    ))?;
    Ok(())
}

/// The number a migration's name starts with.
fn version(name: &str) -> anyhow::Result<i64> {
    let number = name.split('_').next().unwrap_or(name);
    number.parse().with_context(|| format!("migration {name}"))
}

/// Whether a ledger may be brought to the newest of `files`. A server refuses to start on a ledger
/// ahead of its own migrations, so switching to this one must not advance it: an upgrade is a step
/// of its own.
fn check(table: &str, files: &[Migration], applied: i64, may_upgrade: bool) -> anyhow::Result<()> {
    let Some((newest, _)) = files.last() else {
        return Ok(());
    };
    let latest = version(newest)?;
    if applied == 0 {
        return Ok(());
    }
    let is_known = files
        .iter()
        .any(|(name, _)| version(name).is_ok_and(|version| version == applied));
    ensure!(
        is_known,
        "{table} version {applied} is unknown to this binary (latest {latest})"
    );
    ensure!(
        may_upgrade || applied == latest,
        "{table} needs migrations from {applied} to {latest}. Back up both stores and stage a matching Go release first. For an offline migration only, set RUST_ALLOW_SCHEMA_UPGRADE=true"
    );
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_ledger_lock_is_the_one_other_servers_take() {
        assert_eq!(ledger_lock("public", LEDGER, "traceway"), 3_115_116_942);
    }

    #[test]
    fn an_upgrade_has_to_be_asked_for() {
        let files = &[("0183_column", ""), ("0184_index", "")];
        for may_upgrade in [false, true] {
            assert!(check(LEDGER, files, 0, may_upgrade).is_ok());
            assert!(check(LEDGER, files, 184, may_upgrade).is_ok());
            assert_eq!(check(LEDGER, files, 183, may_upgrade).is_ok(), may_upgrade);
            assert!(check(LEDGER, files, 185, may_upgrade).is_err());
        }
        assert!(check(LEDGER, PG, 183, false).is_err());
        assert!(check("ClickHouse", CH, 122, false).is_err());
    }
}
