//! The counted slices of the objectives, kept in the telemetry store.

use std::time::Instant;

use super::count::{Slices, align, instant};
use crate::{
    app::App,
    db::telemetry::{self, params},
    error::Result,
    time::{now, stamp},
};

/// The stored slices in `from..to`, merged into ones of `step` seconds.
pub fn read(
    app: &App,
    (project, id): (&str, i64),
    (from, to): (i64, i64),
    step: i64,
    until: Option<Instant>,
) -> Result<Slices> {
    let table = if cfg!(feature = "pgch") {
        "slo_buckets FINAL"
    } else {
        "slo_buckets"
    };
    let db = app.view(until)?;
    let mut statement = db.prepare(&format!(
        "SELECT {},good,total FROM {table} WHERE project_id=? AND slo_id=? AND bucket_start BETWEEN ? AND ?",
        telemetry::epoch("bucket_start")
    ))?;
    let range = params![project, id, stamp(instant(from)), stamp(instant(to))];
    let mut rows = statement.query(range)?;
    let mut slices = Slices::new();
    while let Some(row) = rows.next()? {
        let at = row.get(0)?;
        if at < to {
            let slice = slices.entry(align(at, step).max(from)).or_default();
            slice.good += row.get::<_, i64>(1)?;
            slice.total += row.get::<_, i64>(2)?;
        }
    }
    Ok(slices)
}

#[cfg(feature = "pgch")]
pub fn write(app: &App, (project, id): (&str, i64), slices: &Slices) -> Result<()> {
    let mut db = app.store()?;
    let tx = db.transaction()?;
    let at = now();
    let mut insert = tx.prepare(
        "INSERT OR REPLACE INTO slo_buckets(project_id,slo_id,bucket_start,good,total,computed_at)
        VALUES(?,?,?,?,?,?)",
    )?;
    for (start, count) in slices {
        insert.execute(params![
            project,
            id,
            stamp(instant(*start)),
            count.good,
            count.total,
            at
        ])?;
    }
    tx.commit()?;
    Ok(())
}

/// A window can hold thousands of empty slices, and a statement for each of them holds the
/// telemetry store for seconds on DuckDB.
#[cfg(not(feature = "pgch"))]
pub fn write(app: &App, (project, id): (&str, i64), slices: &Slices) -> Result<()> {
    if slices.is_empty() {
        return Ok(());
    }
    let mut db = app.store()?;
    let tx = db.transaction()?;
    let at = now();
    let rows: Vec<_> = slices
        .iter()
        .map(|(start, count)| (stamp(instant(*start)), count))
        .collect();
    for rows in rows.chunks(500) {
        let values = vec!["(?,?,?,?,?,?)"; rows.len()].join(",");
        let mut args: Vec<&dyn telemetry::ToSql> = Vec::with_capacity(rows.len() * 6);
        for (start, count) in rows {
            args.extend([&project, &id, start, &count.good, &count.total, &at]
                as [&dyn telemetry::ToSql; 6]);
        }
        tx.execute(
            &format!(
                "INSERT OR REPLACE INTO slo_buckets(project_id,slo_id,bucket_start,good,total,computed_at)
                VALUES {values}"
            ),
            telemetry::params_from_iter(args),
        )?;
    }
    tx.commit()?;
    Ok(())
}

pub fn clear(app: &App, project: &str, id: i64) -> Result<()> {
    app.store()?.execute(
        "DELETE FROM slo_buckets WHERE project_id=? AND slo_id=?",
        params![project, id],
    )?;
    Ok(())
}

/// Deletes slices no objective can reach any more, once a day. ClickHouse does it by itself.
#[cfg(not(feature = "pgch"))]
pub fn prune(app: &App) -> Result<bool> {
    use std::sync::atomic::{AtomicI64, Ordering};

    use chrono::{Duration, Utc};

    const RETENTION_DAYS: i64 = 120;
    static LAST: AtomicI64 = AtomicI64::new(0);
    let now = Utc::now();
    if now.timestamp() - LAST.load(Ordering::Relaxed) < super::compute::DAY {
        return Ok(false);
    }
    app.store()?.execute(
        "DELETE FROM slo_buckets WHERE bucket_start < ?",
        params![stamp(now - Duration::days(RETENTION_DAYS))],
    )?;
    LAST.store(now.timestamp(), Ordering::Relaxed);
    Ok(true)
}
