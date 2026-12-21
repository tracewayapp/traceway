use super::*;
use std::sync::atomic::{AtomicBool, Ordering};

static OWNER: std::sync::LazyLock<String> = std::sync::LazyLock::new(|| Uuid::new_v4().to_string());
static STOP: AtomicBool = AtomicBool::new(false);
const SHARDS: i64 = 64;

pub fn claim(app: &App, interval: u64) -> Result<std::collections::BTreeSet<i64>> {
    let mut db = app.db()?;
    if STOP.load(Ordering::Acquire) {
        return Ok(Default::default());
    }
    let tx = db.transaction()?;
    let owner = OWNER.as_str();
    let lease = interval.saturating_mul(3).clamp(300, i32::MAX as u64) as i64;
    tx.execute("INSERT INTO slo_workers(owner,seen_at) VALUES(?,now()) ON CONFLICT(owner) DO UPDATE SET seen_at=now()",[owner])?;
    tx.execute(
        "DELETE FROM slo_workers WHERE seen_at<now()-make_interval(secs => ?)",
        [lease * 2],
    )?;
    let n = tx
        .query_row(
            "SELECT COUNT(*) FROM slo_workers WHERE seen_at>now()-make_interval(secs => ?)",
            [lease],
            |r| r.get::<_, i64>(0),
        )?
        .max(1);
    INSTANCES.store(n, Ordering::Relaxed);
    let target = (SHARDS + n - 1) / n;
    tx.execute("DELETE FROM slo_shard_leases WHERE owner=? AND shard IN (SELECT shard FROM slo_shard_leases WHERE owner=? ORDER BY shard OFFSET ?)",params![owner,owner,target])?;
    let mut owned=tx.prepare("UPDATE slo_shard_leases SET expires_at=now()+make_interval(secs => ?) WHERE owner=? RETURNING shard")?
        .query_map(params![lease,owner],|r|r.get::<_,i64>(0))?.collect::<rusqlite::Result<std::collections::BTreeSet<_>>>()?;
    let needed = target - owned.len() as i64;
    if needed > 0 {
        let mut stmt=tx.prepare("INSERT INTO slo_shard_leases(shard,owner,expires_at)
            SELECT s,?,now()+make_interval(secs => ?) FROM generate_series(0,63) AS s
            WHERE NOT EXISTS (SELECT 1 FROM slo_shard_leases l WHERE l.shard=s AND l.expires_at>now())
            ORDER BY random() LIMIT ?
            ON CONFLICT(shard) DO UPDATE SET owner=excluded.owner,expires_at=excluded.expires_at
            WHERE slo_shard_leases.expires_at<=now() RETURNING shard")?;
        for shard in stmt.query_map(params![owner, lease, needed], |r| r.get::<_, i64>(0))? {
            owned.insert(shard?);
        }
    }
    tx.commit()?;
    Ok(owned)
}

// Another instance may have taken over during a slow telemetry read.
pub fn owns(app: &App, id: i64) -> Result<bool> {
    let db = app.db()?;
    Ok(!STOP.load(Ordering::Acquire)
        && db
            .prepare(
                "SELECT 1 FROM slo_shard_leases WHERE owner=? AND shard=? AND expires_at>now()",
            )?
            .exists(params![OWNER.as_str(), id % SHARDS])?)
}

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
