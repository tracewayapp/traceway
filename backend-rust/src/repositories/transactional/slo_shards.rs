//! The replicas that compute objectives, and the leases they hold on the shards. Only PostgreSQL has
//! them.

use std::collections::BTreeSet;

use rusqlite::{Result, params};

use crate::Connection;

/// Says that a replica is alive.
pub fn see_worker(tx: &Connection, owner: &str) -> Result<()> {
    tx.execute(
        "INSERT INTO slo_workers(owner,seen_at) VALUES(?,now())
        ON CONFLICT(owner) DO UPDATE SET seen_at=now()",
        [owner],
    )?;
    Ok(())
}

/// Forgets the replicas nobody saw for some seconds.
pub fn forget_workers(tx: &Connection, seconds: i64) -> Result<()> {
    tx.execute(
        "DELETE FROM slo_workers WHERE seen_at<now()-make_interval(secs => ?)",
        [seconds],
    )?;
    Ok(())
}

/// How many replicas were seen in the last seconds.
pub fn workers(tx: &Connection, seconds: i64) -> Result<i64> {
    tx.query_row(
        "SELECT COUNT(*) FROM slo_workers WHERE seen_at>now()-make_interval(secs => ?)",
        [seconds],
        |r| r.get::<_, i64>(0),
    )
}

/// Gives back what a replica holds beyond its share.
pub fn give_up(tx: &Connection, owner: &str, share: i64) -> Result<()> {
    tx.execute(
        "DELETE FROM slo_shard_leases WHERE owner=? AND shard IN
            (SELECT shard FROM slo_shard_leases WHERE owner=? ORDER BY shard OFFSET ?)",
        params![owner, owner, share],
    )?;
    Ok(())
}

/// Renews the leases of a replica for some seconds, and says which shards they are on.
pub fn renew(tx: &Connection, owner: &str, lease: i64) -> Result<BTreeSet<i64>> {
    tx.prepare(
        "UPDATE slo_shard_leases SET expires_at=now()+make_interval(secs => ?)
        WHERE owner=? RETURNING shard",
    )?
    .query_map(params![lease, owner], |row| row.get(0))?
    .collect()
}

/// Leases at most `most` free shards for some seconds.
pub fn take(tx: &Connection, owner: &str, lease: i64, most: i64) -> Result<Vec<i64>> {
    tx.prepare(
        "INSERT INTO slo_shard_leases(shard,owner,expires_at)
        SELECT s,?,now()+make_interval(secs => ?) FROM generate_series(0,63) AS s
        WHERE NOT EXISTS (SELECT 1 FROM slo_shard_leases l WHERE l.shard=s AND l.expires_at>now())
        ORDER BY random() LIMIT ?
        ON CONFLICT(shard) DO UPDATE SET owner=excluded.owner,expires_at=excluded.expires_at
        WHERE slo_shard_leases.expires_at<=now() RETURNING shard",
    )?
    .query_map(params![owner, lease, most], |row| row.get(0))?
    .collect()
}

pub fn owns(db: &Connection, owner: &str, shard: i64) -> Result<bool> {
    db.prepare("SELECT 1 FROM slo_shard_leases WHERE owner=? AND shard=? AND expires_at>now()")?
        .exists(params![owner, shard])
}

/// Forgets a replica and gives back its shards.
pub fn release(tx: &Connection, owner: &str) -> Result<()> {
    tx.execute("DELETE FROM slo_shard_leases WHERE owner=?", [owner])?;
    tx.execute("DELETE FROM slo_workers WHERE owner=?", [owner])?;
    Ok(())
}
