//! Old telemetry of the embedded stores, which know no expiry of their own.

use std::{sync::Arc, thread, time::Duration};

use chrono::{DateTime, Days, Utc};

use super::{HOUR, every, histograms};
use crate::{
    app::App,
    config,
    db::telemetry,
    error::Result,
    monitoring,
    repositories::telemetry::{expiry, log_records, session_recording_reasons},
    time::stamp,
};

const MINUTE: Duration = Duration::from_secs(60);

/// The pause in which others can write while pages are freed. A writer of another process looks for
/// the lock every 100 ms.
const PAUSE: Duration = Duration::from_millis(150);

/// How long telemetry is kept, and the variable that says so.
pub fn days() -> (Option<u32>, &'static str) {
    let setting = expiry::SETTING
        .filter(|name| config::text(name).is_some())
        .unwrap_or("SQLITE_RETENTION_DAYS");
    (super::days(setting), setting)
}

pub fn start(app: &Arc<App>) {
    if config::flag("METRIC_ROLLUP_REPAIR") == Some(true) {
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
    if let Some(rows) = config::number("LOG_RECORDS_MAX_ROWS").filter(|rows| *rows > 0) {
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
    if let Some(vacuum) = expiry::VACUUM {
        free_pages(app, vacuum)?;
    }
    expiry::reclaim(&*app.store()?)?;
    Ok(())
}

/// Moves the pages of deleted rows out of the file, which gets shorter at the next checkpoint.
fn free_pages(app: &App, vacuum: expiry::Vacuum) -> Result<()> {
    let _freeing = monitoring::span("incremental_vacuum");
    while vacuum(&*app.store()?)? == expiry::PAGES {
        thread::sleep(PAUSE);
    }
    Ok(())
}

fn prune(app: &App, limit: DateTime<Utc>) {
    for table in expiry::TABLES {
        let deleted = delete(app, |db| expiry::prune(db, table, &stamp(limit)));
        report(table.0, deleted);
    }
    let deleted = delete(app, |db| {
        session_recording_reasons::prune(db, limit.timestamp_millis())
    });
    report("session_recording_reasons", deleted);
}

fn report(table: &str, deleted: Result<usize>) {
    if let Err(e) = deleted {
        monitoring::capture(format!(
            "retention: delete from telemetry.{table} failed: {e}"
        ));
    }
}

fn delete(
    app: &App,
    delete: impl FnOnce(&telemetry::Connection) -> telemetry::Result<usize>,
) -> Result<usize> {
    Ok(delete(&*app.store()?)?)
}

/// Deletes the oldest log records past the newest `rows`. Those of one instant stay together.
fn cap_logs(app: &App, rows: i64) {
    monitoring::task("retention.log_cap", |task| {
        match delete(app, |db| log_records::cap(db, rows)) {
            Ok(0) => task.skip(),
            Ok(_) => {}
            Err(e) => {
                monitoring::capture(format!("retention: log_records row cap delete failed: {e}"))
            }
        }
    });
}
