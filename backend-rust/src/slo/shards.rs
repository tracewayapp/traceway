//! Which replica computes which objectives: each holds a lease on its share of the shards.
//! Only replicas that share a main database need this.

use std::{
    collections::BTreeSet,
    sync::{
        LazyLock,
        atomic::{AtomicBool, Ordering},
    },
};

use uuid::Uuid;

use super::INSTANCES;
use crate::{app::App, error::Result, repositories::transactional::slo_shards, unwind::Lock};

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
    slo_shards::see_worker(&tx, owner)?;
    slo_shards::forget_workers(&tx, lease * 2)?;
    let instances = slo_shards::workers(&tx, lease)?.max(1);
    INSTANCES.store(instances, Ordering::Relaxed);
    let share = (SHARDS as u64).div_ceil(instances as u64) as i64;
    slo_shards::give_up(&tx, owner, share)?;
    let mut owned = slo_shards::renew(&tx, owner, lease)?;
    let needed = share - owned.len() as i64;
    if needed > 0 {
        owned.extend(slo_shards::take(&tx, owner, lease, needed)?);
    }
    tx.commit()?;
    Ok(owned)
}

/// Whether the objective is still ours. Another replica may have taken over during a slow read.
pub fn owns(app: &App, id: i64) -> Result<bool> {
    let db = app.db()?;
    Ok(!STOP.load(Ordering::Acquire) && slo_shards::owns(&db, OWNER.as_str(), of(id))?)
}

/// Gives everything back, for good: this replica shuts down.
pub fn release(app: &App) -> Result<()> {
    STOP.store(true, Ordering::Release);
    let _publish = app.slo_publish.guard();
    let mut db = app.db()?;
    let tx = db.transaction()?;
    slo_shards::release(&tx, OWNER.as_str())?;
    tx.commit()?;
    Ok(())
}
