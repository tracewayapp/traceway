//! Counted slices in ClickHouse, which replaces the ones that are written again when it merges parts.

use crate::{
    db::telemetry::{Connection, params},
    error::Result,
    models::slo::{Slices, instant},
    time::{now, stamp},
};

pub const TABLE: &str = "slo_buckets FINAL";
/// Whether the store deletes old slices by itself.
pub const EXPIRES: bool = true;

pub fn write(db: &mut Connection, (project, id): (&str, i64), slices: &Slices) -> Result<()> {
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
