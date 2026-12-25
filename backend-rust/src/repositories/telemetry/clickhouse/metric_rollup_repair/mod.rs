//! `METRIC_ROLLUP_REPAIR`: merges the ClickHouse rollup rows that unsorted tag maps split into several
//! series, a partition at a time (see `dev-docs/telemetry-internals.md`). Every step can be repeated: the
//! name of the staging table is the only state.

mod delete;
mod event;
mod merge;
mod plan;

use std::time::Instant;

use anyhow::{Context, bail};
use chrono::NaiveDate;
use rusqlite::types::Value;

use crate::{
    db::remote::{ClickHouse as Store, Connection},
    repositories::telemetry::metric_rollup_repair::Guard,
};
use event::Event;
use merge::Merge;
use plan::Work;

/// Held in the main database during a pass, also by the servers of other versions.
const LOCK: i64 = 824_737_009;

pub const HAS_ROLLUPS: bool = true;

/// The rollups, through a client of their own.
pub struct Rollups(Store);

impl Rollups {
    pub fn of(telemetry: &Connection) -> anyhow::Result<Self> {
        match telemetry {
            Connection::Ch(db) => Ok(Self(db.writer())),
            Connection::Pg(_) => bail!("telemetry is not ClickHouse"),
        }
    }

    /// Repairs what is unsorted, and returns the partitions that were skipped.
    pub fn repair(&self, guard: Guard) -> anyhow::Result<Vec<String>> {
        Ok(pass(&self.0, guard)?.skipped)
    }
}

pub fn lock(main: &Connection) -> anyhow::Result<bool> {
    flag(main, "SELECT pg_try_advisory_lock(?)")
}

pub fn holds_lock(main: &Connection) -> anyhow::Result<bool> {
    flag(
        main,
        "SELECT count(*) > 0 FROM pg_locks WHERE locktype = 'advisory' AND objid = ? AND pid = pg_backend_pid() AND granted",
    )
}

pub fn unlock(main: &Connection) -> anyhow::Result<bool> {
    flag(main, "SELECT pg_advisory_unlock(?)")
}

/// The answer of a statement about the lock.
fn flag(main: &Connection, sql: &str) -> anyhow::Result<bool> {
    let Connection::Pg(db) = main else {
        bail!("the main database is not PostgreSQL");
    };
    let rows = db.query(sql, vec![Value::Integer(LOCK)])?;
    let row = rows.first().context("no answer")?;
    Ok(row.get(0)?)
}

#[derive(Default)]
struct Report {
    partitions: u64,
    skipped: Vec<String>,
    rows_before: i64,
    rows_after: i64,
}

/// Repairs every partition that has unsorted rows, or that an earlier pass left halfway.
fn pass(clickhouse: &Store, guard: Guard) -> anyhow::Result<Report> {
    let started = Instant::now();
    let mut report = Report::default();
    let result = repair_all(clickhouse, guard, &mut report);
    let summary = |name| {
        Event::new(name)
            .with("partitions_done", report.partitions)
            .with("partitions_skipped", report.skipped.len())
            .with("rows_in", report.rows_before)
            .with("rows_out", report.rows_after)
            .with("took_ms", started.elapsed().as_millis())
    };
    match result {
        Ok(()) => {
            summary("pass_finished").log();
            Ok(report)
        }
        Err(e) => {
            summary("pass_failed")
                .with("error", format!("{e:#}"))
                .warn();
            Err(e)
        }
    }
}

fn repair_all(clickhouse: &Store, guard: Guard, report: &mut Report) -> anyhow::Result<()> {
    let today = today(clickhouse)?;
    let mut work: Vec<Work> = vec![];
    for table in plan::TABLES {
        work.extend(plan::scan(clickhouse, table, today)?);
    }
    Event::new("pass_started")
        .with("partitions", work.len())
        .with("rows", work.iter().map(Work::rows).sum::<i64>())
        .log();
    for (index, item) in work.iter().enumerate() {
        let position = format!("{}/{}", index + 1, work.len());
        Merge {
            clickhouse,
            guard,
            today,
            work: item,
            position,
        }
        .run(report)
        .with_context(|| format!("{} partition {}", item.table.name, item.partition))?;
    }
    Ok(())
}

/// The date of the server, whose rows are compared with it.
fn today(clickhouse: &Store) -> anyhow::Result<NaiveDate> {
    let rows = clickhouse.query("SELECT toString(today())", &[])?;
    let today: String = rows.first().context("reading the server's date")?.get(0)?;
    Ok(today.parse()?)
}

fn text(value: impl ToString) -> Value {
    Value::Text(value.to_string())
}

/// The number a statement counts.
fn count(clickhouse: &Store, sql: &str, args: &[Value]) -> anyhow::Result<i64> {
    let rows = clickhouse.query(sql, args)?;
    Ok(rows.first().context("no answer")?.get(0)?)
}
