//! `METRIC_ROLLUP_REPAIR`: merges the ClickHouse rollup rows that unsorted tag maps split into several
//! series, a partition at a time (see `dev-docs/telemetry-internals.md`). Every step can be repeated: the
//! name of the staging table is the only state.

mod delete;
mod event;
mod merge;
mod plan;

use std::{
    sync::Arc,
    thread,
    time::{Duration, Instant},
};

use anyhow::{Context, bail, ensure};
use chrono::NaiveDate;
use rusqlite::types::Value;

use super::{Connection, clickhouse::Store, postgres};
use crate::{app::App, monitoring, unwind::tick};
use event::Event;
use merge::Merge;
use plan::Work;

const TASK: &str = "retention.metric_rollup_repair";
const INTERVAL: Duration = Duration::from_secs(3600);
const INTERVAL_TEXT: &str = "1h0m0s";
/// Held in the main database during a pass, also by the servers of other versions.
const LOCK: i64 = 824_737_009;

/// Asked before every step that changes data. An error stops the pass.
type Guard<'a> = &'a dyn Fn(&str) -> anyhow::Result<()>;

/// Repairs the rollups in the background, once an hour until a pass leaves nothing behind.
pub fn start(app: &Arc<App>) {
    let weak = Arc::downgrade(app);
    thread::spawn(move || {
        while let Some(app) = weak.upgrade() {
            let is_complete = tick(|| {
                monitoring::task(TASK, |task| {
                    let outcome = run(&app);
                    if matches!(outcome, Ok(Outcome::RunsElsewhere)) {
                        task.skip();
                    }
                    conclude(outcome)
                })
            });
            if is_complete == Some(true) {
                return;
            }
            drop(app);
            thread::sleep(INTERVAL);
        }
    });
}

enum Outcome {
    /// Another server holds the lock.
    RunsElsewhere,
    Stopped(anyhow::Error),
    Finished(Report),
}

/// Tells how a pass went, and whether it was the last.
fn conclude(outcome: anyhow::Result<Outcome>) -> bool {
    let warn = |message: String| {
        monitoring::log(&format!("WARNING: metric rollup repair: {message}"));
    };
    match outcome {
        Err(e) => {
            warn(format!(
                "could not take the lock, retrying in {INTERVAL_TEXT}: {e:#}"
            ));
            monitoring::capture(format!("metric rollup repair: taking the lock: {e:#}"));
        }
        Ok(Outcome::RunsElsewhere) => monitoring::log(&format!(
            "metric rollup repair: another instance is running it, checking again in {INTERVAL_TEXT}"
        )),
        Ok(Outcome::Stopped(e)) => {
            warn(format!("stopped, retrying in {INTERVAL_TEXT}: {e:#}"));
            monitoring::capture(format!("metric rollup repair stopped: {e:#}"));
        }
        Ok(Outcome::Finished(report)) if !report.skipped.is_empty() => warn(format!(
            "{} partitions were skipped, retrying in {INTERVAL_TEXT}: {}",
            report.skipped.len(),
            report.skipped.join("; ")
        )),
        Ok(Outcome::Finished(_)) => {
            monitoring::log("metric rollup repair: complete, METRIC_ROLLUP_REPAIR can be unset");
            return true;
        }
    }
    false
}

/// One pass, under the lock.
fn run(app: &App) -> anyhow::Result<Outcome> {
    let clickhouse = match &*app.store()? {
        Connection::Ch(db) => db.writer(),
        Connection::Pg(_) => bail!("telemetry is not ClickHouse"),
    };
    let locked = with_main(app, |db| flag(db, "SELECT pg_try_advisory_lock(?)", LOCK))?;
    if !locked {
        return Ok(Outcome::RunsElsewhere);
    }
    // The lock belongs to the session of the main database, and is lost when that has to be opened again.
    let guard = |step: &str| {
        let holds = with_main(app, |db| {
            flag(
                db,
                "SELECT count(*) > 0 FROM pg_locks WHERE locktype = 'advisory' AND objid = ? AND pid = pg_backend_pid() AND granted",
                LOCK,
            )
        });
        ensure!(
            holds.unwrap_or_default(),
            "lost the repair lock before {step}"
        );
        Ok(())
    };
    let result = pass(&clickhouse, &guard);
    // A lock that cannot be given back went with its session.
    drop(with_main(app, |db| {
        flag(db, "SELECT pg_advisory_unlock(?)", LOCK)
    }));
    Ok(result.map_or_else(Outcome::Stopped, Outcome::Finished))
}

fn with_main<T>(
    app: &App,
    work: impl FnOnce(&postgres::Store) -> anyhow::Result<T>,
) -> anyhow::Result<T> {
    match &*app.db()? {
        Connection::Pg(db) => work(db),
        Connection::Ch(_) => bail!("the main database is not PostgreSQL"),
    }
}

/// The answer of a statement that is either true or false.
fn flag(db: &postgres::Store, sql: &str, arg: i64) -> anyhow::Result<bool> {
    let rows = db.query(sql, vec![Value::Integer(arg)])?;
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
