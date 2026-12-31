//! The counted slices of the objectives.

use chrono::{DateTime, Utc};

use super::store::slo_buckets::TABLE;
pub use super::store::slo_buckets::{EXPIRES, write};
use crate::{
    db::telemetry::{self, Connection, params},
    error::Result,
    models::slo::{Slices, align, instant},
    time::stamp,
};

/// The stored slices in `from..to`, merged into ones of `step` seconds.
pub fn read(
    db: &Connection,
    (project, id): (&str, i64),
    (from, to): (i64, i64),
    step: i64,
) -> Result<Slices> {
    let mut statement = db.prepare(&format!(
        "SELECT {},good,total FROM {TABLE} WHERE project_id=? AND slo_id=? AND bucket_start BETWEEN ? AND ?",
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

pub fn clear(db: &Connection, project: &str, id: i64) -> Result<()> {
    db.execute(
        "DELETE FROM slo_buckets WHERE project_id=? AND slo_id=?",
        params![project, id],
    )?;
    Ok(())
}

pub fn delete_before(db: &Connection, time: DateTime<Utc>) -> Result<()> {
    db.execute(
        "DELETE FROM slo_buckets WHERE bucket_start < ?",
        params![stamp(time)],
    )?;
    Ok(())
}
