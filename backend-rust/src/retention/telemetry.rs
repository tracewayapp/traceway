//! Old telemetry of the embedded stores, which know no expiry of their own.

use std::{sync::Arc, time::Duration};

use chrono::{DateTime, Days, Utc};

use super::{HOUR, every, histograms};
use crate::{app::App, environment, error::Result, monitoring, telemetry, time::stamp};

/// The tables that are pruned, and the column that says how old a row is. `archived_exceptions` and
/// `slow_endpoints` hold what users decided, and stay.
const TABLES: &[(&str, &str)] = &[
    ("endpoints_v2", "recorded_at"),
    ("tasks_v2", "recorded_at"),
    ("exceptions_v2", "recorded_at"),
    ("spans_v2", "recorded_at"),
    ("ai_traces_v2", "recorded_at"),
    ("endpoints", "recorded_at"),
    ("tasks", "recorded_at"),
    ("exception_stack_traces", "recorded_at"),
    ("spans", "recorded_at"),
    ("ai_traces", "recorded_at"),
    ("metric_points", "recorded_at"),
    ("metric_histograms", "recorded_at"),
    ("metric_exemplars", "recorded_at"),
    ("session_recordings", "recorded_at"),
    ("check_results", "recorded_at"),
    ("fired_notifications", "fired_at"),
    ("log_records", "timestamp"),
    ("sessions", "started_at"),
    ("profiling_samples", "start_time"),
    ("profiles", "recorded_at"),
    ("profiling_stacks", "last_seen"),
];

const MINUTE: Duration = Duration::from_secs(60);

/// Gives the space of deleted rows back.
const RECLAIM: &str = if cfg!(feature = "duckdb") {
    "CHECKPOINT"
} else {
    "PRAGMA incremental_vacuum;PRAGMA optimize;PRAGMA wal_checkpoint(TRUNCATE)"
};

/// How long telemetry is kept, and the variable that says so.
pub fn days() -> (Option<u32>, &'static str) {
    const DUCKDB: &str = "DUCKDB_RETENTION_DAYS";
    const SQLITE: &str = "SQLITE_RETENTION_DAYS";
    let is_own = cfg!(feature = "duckdb") && environment::text(DUCKDB).is_some();
    let setting = if is_own { DUCKDB } else { SQLITE };
    (super::days(setting), setting)
}

pub fn start(app: &Arc<App>) {
    if environment::flag("METRIC_ROLLUP_REPAIR") == Some(true) {
        monitoring::log(
            "metric rollup repair: METRIC_ROLLUP_REPAIR only applies to ClickHouse telemetry, nothing to do",
        );
    }
    let (days, setting) = days();
    let name = match days {
        Some(days) => {
            monitoring::log(&format!(
                "Starting telemetry retention worker (TTL: {days} days, interval: 1h0m0s, via {setting})"
            ));
            "retention.telemetry"
        }
        None => {
            monitoring::log(&format!("Telemetry retention disabled ({setting}=0)"));
            "retention.histograms"
        }
    };
    every(app, HOUR, move |app| {
        monitoring::task(name, |_| {
            if let Err(e) = run(app, days) {
                monitoring::capture(format!("retention: {name} failed: {e}"));
            }
        });
    });
    if let Some(rows) = environment::number("LOG_RECORDS_MAX_ROWS").filter(|rows| *rows > 0) {
        monitoring::log(&format!(
            "Starting log_records row cap worker (max rows: {rows}, interval: 1m0s)"
        ));
        every(app, MINUTE, move |app| cap_logs(app, rows));
    }
}

fn run(app: &App, days: Option<u32>) -> Result<()> {
    let limit = days.and_then(|days| Utc::now().checked_sub_days(Days::new(days.into())));
    if let Some(limit) = limit {
        prune(app, limit);
    }
    if let Err(e) = histograms::compact(app) {
        monitoring::capture(format!(
            "retention: metric_histograms compaction failed: {e}"
        ));
    }
    app.store()?.execute_batch(RECLAIM)?;
    Ok(())
}

fn prune(app: &App, limit: DateTime<Utc>) {
    for (table, column) in TABLES {
        let sql = format!("DELETE FROM {table} WHERE {column} < ?");
        report(table, delete(app, &sql, &stamp(limit)));
    }
    let reasons = "DELETE FROM session_recording_reasons WHERE fired_at < ?";
    let deleted = delete(app, reasons, &limit.timestamp_millis());
    report("session_recording_reasons", deleted);
}

fn report(table: &str, deleted: Result<usize>) {
    if let Err(e) = deleted {
        monitoring::capture(format!(
            "retention: delete from telemetry.{table} failed: {e}"
        ));
    }
}

fn delete(app: &App, sql: &str, argument: &dyn telemetry::ToSql) -> Result<usize> {
    Ok(app.store()?.execute(sql, [argument])?)
}

/// Deletes the oldest log records past the newest `rows`. Those of one instant stay together.
fn cap_logs(app: &App, rows: i64) {
    const SQL: &str = "DELETE FROM log_records WHERE timestamp <
        (SELECT timestamp FROM log_records ORDER BY timestamp DESC LIMIT 1 OFFSET ?)";
    monitoring::task("retention.log_cap", |task| {
        match delete(app, SQL, &(rows - 1)) {
            Ok(0) => task.skip(),
            Ok(_) => {}
            Err(e) => {
                monitoring::capture(format!("retention: log_records row cap delete failed: {e}"))
            }
        }
    });
}
