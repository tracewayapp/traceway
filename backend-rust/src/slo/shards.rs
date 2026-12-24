//! Which replica computes which objectives: each holds a lease on its share of the shards.

use std::{
    collections::BTreeSet,
    sync::{
        LazyLock,
        atomic::{AtomicBool, Ordering},
    },
};

use rusqlite::params;
use uuid::Uuid;

use super::INSTANCES;
use crate::{app::App, error::Result, unwind::Lock};

static OWNER: LazyLock<String> = LazyLock::new(|| Uuid::new_v4().to_string());
static STOP: AtomicBool = AtomicBool::new(false);
const SHARDS: i64 = 64;

/// The shard of an objective.
pub fn of(id: i64) -> i64 {
    id % SHARDS
}

/// Renews this replica's leases and takes its share of the free shards.
pub fn claim(app: &App, interval: u64) -> Result<BTreeSet<i64>> {
    let mut db = app.db()?;
    if STOP.load(Ordering::Acquire) {
        return Ok(BTreeSet::new());
    }
    let tx = db.transaction()?;
    let owner = OWNER.as_str();
    let lease = interval.saturating_mul(3).clamp(300, i32::MAX as u64) as i64;
    tx.execute(
        "INSERT INTO slo_workers(owner,seen_at) VALUES(?,now())
        ON CONFLICT(owner) DO UPDATE SET seen_at=now()",
        [owner],
    )?;
    tx.execute(
        "DELETE FROM slo_workers WHERE seen_at<now()-make_interval(secs => ?)",
        [lease * 2],
    )?;
    let instances = tx
        .query_row(
            "SELECT COUNT(*) FROM slo_workers WHERE seen_at>now()-make_interval(secs => ?)",
            [lease],
            |r| r.get::<_, i64>(0),
        )?
        .max(1);
    INSTANCES.store(instances, Ordering::Relaxed);
    let share = (SHARDS as u64).div_ceil(instances as u64) as i64;
    tx.execute(
        "DELETE FROM slo_shard_leases WHERE owner=? AND shard IN
            (SELECT shard FROM slo_shard_leases WHERE owner=? ORDER BY shard OFFSET ?)",
        params![owner, owner, share],
    )?;
    let mut owned = tx
        .prepare(
            "UPDATE slo_shard_leases SET expires_at=now()+make_interval(secs => ?)
            WHERE owner=? RETURNING shard",
        )?
        .query_map(params![lease, owner], |row| row.get(0))?
        .collect::<rusqlite::Result<BTreeSet<i64>>>()?;
    let needed = share - owned.len() as i64;
    if needed > 0 {
        let mut statement = tx.prepare(
            "INSERT INTO slo_shard_leases(shard,owner,expires_at)
            SELECT s,?,now()+make_interval(secs => ?) FROM generate_series(0,63) AS s
            WHERE NOT EXISTS (SELECT 1 FROM slo_shard_leases l WHERE l.shard=s AND l.expires_at>now())
            ORDER BY random() LIMIT ?
            ON CONFLICT(shard) DO UPDATE SET owner=excluded.owner,expires_at=excluded.expires_at
            WHERE slo_shard_leases.expires_at<=now() RETURNING shard",
        )?;
        for shard in statement.query_map(params![owner, lease, needed], |row| row.get(0))? {
            owned.insert(shard?);
        }
    }
    tx.commit()?;
    Ok(owned)
}

/// Whether the objective is still ours. Another replica may have taken over during a slow read.
pub fn owns(app: &App, id: i64) -> Result<bool> {
    let db = app.db()?;
    Ok(!STOP.load(Ordering::Acquire)
        && db
            .prepare(
                "SELECT 1 FROM slo_shard_leases WHERE owner=? AND shard=? AND expires_at>now()",
            )?
            .exists(params![OWNER.as_str(), of(id)])?)
}

/// Gives everything back, for good: this replica shuts down.
pub fn release(app: &App) -> Result<()> {
    STOP.store(true, Ordering::Release);
    let _publish = app.slo_publish.guard();
    let mut db = app.db()?;
    let tx = db.transaction()?;
    tx.execute(
        "DELETE FROM slo_shard_leases WHERE owner=?",
        [OWNER.as_str()],
    )?;
    tx.execute("DELETE FROM slo_workers WHERE owner=?", [OWNER.as_str()])?;
    tx.commit()?;
    Ok(())
}
