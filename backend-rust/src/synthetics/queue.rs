//! The runs that wait for an executor: this process, or a runner for browser scripts.

use std::{sync::atomic::Ordering, time::Duration};

use chrono::{DateTime, TimeDelta, Utc};

use super::{browser, probe::Probe};
use crate::{
    Connection,
    app::App,
    error::Result,
    models::{
        check_run::Claim,
        synthetic_check::{Check, Kind},
    },
    monitoring,
    notifications::{Signal, rules},
    repositories::{
        telemetry::check_results,
        transactional::{check_runs, synthetic_checks},
    },
    time::stamp,
};

/// An executor that has not reported back after this long is gone.
const LOST: TimeDelta = TimeDelta::minutes(5);
/// How long a run may wait at most, even if its monitor runs once a day.
const MAX_WAIT: i64 = 300;

/// A probe may be waiting for this process.
pub static PROBES: Signal = Signal::new();
/// A browser script may be.
pub static SCRIPTS: Signal = Signal::new();

/// How often this process looks for monitors that are due, and for runs another server queued.
pub fn period() -> Duration {
    rules::poll_seconds("SYNTHETICS_POLL_SECONDS", 15)
}

/// Has the queued runs executed at once, after the commit.
pub fn wake() {
    PROBES.notify();
    SCRIPTS.notify();
}

pub fn enqueue(tx: &Connection, check: &Check, at: DateTime<Utc>) -> Result<()> {
    let wait = TimeDelta::seconds(check.interval_seconds.min(MAX_WAIT));
    check_runs::insert(tx, check, &stamp(at), &stamp(at + wait))?;
    Ok(())
}

/// Claims the next HTTP or TCP probe for this process.
pub fn claim_probe(app: &App) -> Result<Option<(Claim, Check)>> {
    let db = app.db()?;
    // Read with the database in hand: a shutdown gives the claims of this process back only once.
    if app.executor.stopped() {
        return Ok(None);
    }
    let next = check_runs::next_probe(&db)?;
    let Some((id, scheduled_for, check)) = next else {
        return Ok(None);
    };
    let owner = app.executor.owner.clone();
    let repeatable =
        Probe::read(check.check_type, &check.config).is_ok_and(|probe| probe.repeatable());
    if !check_runs::claim(&db, id, &owner, repeatable)? {
        return Ok(None);
    }
    // More may be due. Another thread looks while this one waits for the target.
    PROBES.notify();
    let claim = Claim {
        id,
        owner,
        check: check.id,
        project: check.project_id.clone(),
        scheduled_for,
    };
    Ok(Some((claim, check)))
}

/// Claims browser scripts. A runner may be given one again, this process may not.
pub fn claim_scripts(app: &App, owner: &str, limit: i64) -> Result<Vec<(i64, Check)>> {
    let mut db = app.db()?;
    if app.executor.stopped() {
        return Ok(vec![]);
    }
    let tx = db.transaction()?;
    let ready = check_runs::scripts(&tx, limit)?;
    let repeatable = owner != app.executor.owner;
    let mut claimed = vec![];
    for (run, check) in ready {
        if check_runs::claim(&tx, run, owner, repeatable)? {
            claimed.push((run, check));
        }
    }
    tx.commit()?;
    if !claimed.is_empty() {
        SCRIPTS.notify();
    }
    Ok(claimed)
}

/// Queues the runs that are due. Returns whether there was anything to do.
pub fn schedule(app: &App) -> Result<bool> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    check_runs::lock_schedule(&tx)?;
    let at = Utc::now();
    check_runs::requeue_lost(&tx, &stamp(at - LOST))?;
    let missed = check_runs::take_missed(&tx, &stamp(at))?;
    let due = synthetic_checks::due(&tx, &stamp(at))?;
    let mut queued = false;
    for check in due {
        // Without a runner nobody could claim the run. The monitor moves on all the same, so that it
        // neither fills the batch nor falls due with all the others when runners come back.
        if check.check_type != Kind::Browser || browser::active() {
            enqueue(&tx, &check, at)?;
            queued = true;
        }
        let next = at + TimeDelta::seconds(check.interval_seconds.clamp(30, 86400));
        synthetic_checks::set_next_run(&tx, check.id, &stamp(next))?;
    }
    tx.commit()?;
    drop(db);
    wake();
    let count = missed.len() as u64;
    app.health.missed.fetch_add(count, Ordering::Relaxed);
    for run in &missed {
        let recorded = app
            .store()
            .and_then(|store| check_results::insert_missed(&store, run, &stamp(at)));
        if let Err(error) = recorded {
            let failure = format!(
                "failed to record a missed synthetic run (check={})",
                run.check
            );
            monitoring::capture_error(&failure, &error);
        }
    }
    Ok(queued || !missed.is_empty())
}
