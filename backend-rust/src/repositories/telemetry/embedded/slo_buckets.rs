//! Counted slices in the embedded stores.

use crate::{
    db::telemetry::{Connection, ToSql, params_from_iter},
    error::Result,
    models::slo::{Slices, instant},
    time::{now, stamp},
};

pub const TABLE: &str = "slo_buckets";
/// Whether the store deletes old slices by itself.
pub const EXPIRES: bool = false;

/// A window can hold thousands of empty slices, and a statement for each of them holds the
/// telemetry store for seconds on DuckDB.
pub fn write(db: &mut Connection, (project, id): (&str, i64), slices: &Slices) -> Result<()> {
    let tx = db.transaction()?;
    let at = now();
    let rows: Vec<_> = slices
        .iter()
        .map(|(start, count)| (stamp(instant(*start)), count))
        .collect();
    for rows in rows.chunks(500) {
        let values = vec!["(?,?,?,?,?,?)"; rows.len()].join(",");
        let mut args: Vec<&dyn ToSql> = Vec::with_capacity(rows.len() * 6);
        for (start, count) in rows {
            args.extend([&project, &id, start, &count.good, &count.total, &at] as [&dyn ToSql; 6]);
        }
        tx.execute(
            &format!(
                "INSERT OR REPLACE INTO slo_buckets(project_id,slo_id,bucket_start,good,total,computed_at)
                VALUES {values}"
            ),
            params_from_iter(args),
        )?;
    }
    tx.commit()?;
    Ok(())
}
