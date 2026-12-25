//! The runs that wait for an executor: this process, or a runner for browser scripts.

use std::sync::atomic::Ordering;

use chrono::{DateTime, TimeDelta, Utc};
use rusqlite::{OptionalExtension, params};

use super::probe::{Kind, Probe};
use crate::controllers::{checks::Check, runners};
use crate::{
    Connection,
    app::App,
    db::telemetry,
    error::Result,
    monitoring,
    time::{now, stamp},
};

/// An executor that has not reported back after this long is gone.
const LOST: TimeDelta = TimeDelta::minutes(5);
/// How long a run may wait at most, even if its monitor runs once a day.
const MAX_WAIT: i64 = 300;
const BATCH: usize = 500;

/// A run that an executor claimed.
pub struct Claim {
    pub id: i64,
    pub owner: String,
    pub check: i64,
    pub project: String,
    pub scheduled_for: String,
}

pub fn waiting(db: &Connection, check: i64) -> Result<bool> {
    Ok(db
        .prepare("SELECT 1 FROM check_runs WHERE check_id=?")?
        .exists([check])?)
}

pub fn enqueue(tx: &Connection, check: &Check, at: DateTime<Utc>) -> Result<()> {
    let wait = TimeDelta::seconds(check.interval_seconds.min(MAX_WAIT));
    tx.execute(
        "INSERT INTO check_runs(check_id,project_id,check_type,scheduled_for,expires_at,created_at)
        VALUES(?,?,?,?,?,?4)",
        params![
            check.id,
            check.project_id,
            check.check_type.as_str(),
            stamp(at),
            stamp(at + wait)
        ],
    )?;
    Ok(())
}

/// Drops the runs that wait, and keeps those under way from being started again.
pub fn pause(tx: &Connection, check: i64, at: DateTime<Utc>) -> Result<()> {
    tx.execute(
        "DELETE FROM check_runs WHERE check_id=? AND status='queued' AND claimed_by=''",
        [check],
    )?;
    tx.execute(
        "UPDATE check_runs SET expires_at=created_at,status='claimed',claimed_at=coalesce(claimed_at,?)
        WHERE check_id=? AND claimed_by<>''",
        params![stamp(at), check],
    )?;
    Ok(())
}

/// Claims a run unless somebody else was faster. One that is not `repeatable` can never be claimed
/// again, even if its executor is lost.
fn claim(tx: &Connection, run: i64, owner: &str, repeatable: bool) -> Result<bool> {
    let claimed = tx.execute(
        "UPDATE check_runs SET status='claimed',claimed_by=?1,claimed_at=?2,
            expires_at=CASE WHEN ?3 THEN expires_at ELSE created_at END
        WHERE id=?4 AND status='queued' AND expires_at>?2
        AND EXISTS(SELECT 1 FROM synthetic_checks WHERE id=check_runs.check_id AND enabled=true)",
        params![owner, now(), repeatable, run],
    )?;
    Ok(claimed == 1)
}

const READY: &str = "SELECT c.*,r.id AS run,r.scheduled_for FROM check_runs r
    JOIN synthetic_checks c ON c.id=r.check_id AND c.project_id=r.project_id
    WHERE r.status='queued' AND c.enabled=true AND r.expires_at>?1";

/// Claims the next HTTP or TCP probe for this process.
pub fn claim_probe(app: &App) -> Result<Option<(Claim, Check)>> {
    let db = app.db()?;
    // Read with the database in hand: a shutdown gives the claims of this process back only once.
    if app.executor.stopped() {
        return Ok(None);
    }
    let next = db
        .query_row(
            &format!("{READY} AND r.check_type IN ('http','tcp') ORDER BY r.scheduled_for LIMIT 1"),
            [now()],
            |row| {
                let (run, scheduled) = (row.get("run")?, row.get("scheduled_for")?);
                Ok((run, scheduled, Check::read(row)?))
            },
        )
        .optional()?;
    let Some((id, scheduled_for, check)) = next else {
        return Ok(None);
    };
    let owner = app.executor.owner.clone();
    let repeatable =
        Probe::read(check.check_type, &check.config).is_ok_and(|probe| probe.repeatable());
    if !claim(&db, id, &owner, repeatable)? {
        return Ok(None);
    }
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
    let ready = tx
        .prepare(&format!(
            "{READY} AND r.check_type='browser' ORDER BY r.scheduled_for,r.id LIMIT ?2"
        ))?
        .query_map(params![now(), limit], |row| {
            Ok((row.get("run")?, Check::read(row)?))
        })?
        .collect::<rusqlite::Result<Vec<(i64, Check)>>>()?;
    let repeatable = owner != app.executor.owner;
    let mut claimed = vec![];
    for (run, check) in ready {
        if claim(&tx, run, owner, repeatable)? {
            claimed.push((run, check));
        }
    }
    tx.commit()?;
    Ok(claimed)
}

/// A claimed browser script, while its owner still holds it.
pub fn claimed_script(app: &App, id: i64, owner: &str) -> Result<Option<Claim>> {
    let claim = app.db()?.query_row(
        "SELECT check_id,project_id,scheduled_for FROM check_runs
        WHERE id=? AND claimed_by=? AND status='claimed' AND check_type='browser'",
        params![id, owner],
        |row| {
            Ok(Claim {
                id,
                owner: owner.into(),
                check: row.get(0)?,
                project: row.get(1)?,
                scheduled_for: row.get(2)?,
            })
        },
    );
    Ok(claim.optional()?)
}

/// A run that nobody executed in time.
struct Missed {
    run: i64,
    check: i64,
    project: String,
    kind: String,
    scheduled_for: String,
}

impl Missed {
    /// Takes the runs that waited too long out of the queue.
    fn take(tx: &Connection, at: DateTime<Utc>) -> Result<Vec<Self>> {
        let expired = tx
            .prepare(
                "SELECT id,check_id,project_id,check_type,scheduled_for FROM check_runs
                WHERE status='queued' AND expires_at<=?",
            )?
            .query_map([stamp(at)], |row| {
                Ok(Self {
                    run: row.get(0)?,
                    check: row.get(1)?,
                    project: row.get(2)?,
                    kind: row.get(3)?,
                    scheduled_for: row.get(4)?,
                })
            })?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        let mut delete = tx.prepare("DELETE FROM check_runs WHERE id=? AND status='queued'")?;
        // A late result can still get ahead of this.
        let mut taken = vec![];
        for run in expired {
            if delete.execute([run.run])? == 1 {
                taken.push(run);
            }
        }
        Ok(taken)
    }

    fn record(&self, app: &App, at: DateTime<Utc>) -> Result<()> {
        app.store()?.execute(
            "INSERT INTO check_results(run_id,check_id,project_id,check_type,recorded_at,executed_at,status,
            executed_by,tls_days_remaining) VALUES(?,?,?,?,?,?,?,?,?)",
            telemetry::params![
                self.run,
                self.check,
                self.project,
                self.kind,
                self.scheduled_for,
                stamp(at),
                "missed",
                "scheduler",
                -1
            ],
        )?;
        Ok(())
    }
}

/// Queues the runs that are due. Returns whether there was anything to do.
pub fn schedule(app: &App) -> Result<bool> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    #[cfg(feature = "pgch")]
    tx.query_row("SELECT pg_advisory_xact_lock(824737004)", [], |_| Ok(()))?;
    let at = Utc::now();
    tx.execute(
        "UPDATE check_runs SET status='queued',claimed_by='',claimed_at=NULL
        WHERE status='claimed' AND claimed_at<?",
        [stamp(at - LOST)],
    )?;
    let missed = Missed::take(&tx, at)?;
    let due = tx
        .prepare(&format!(
            "SELECT * FROM synthetic_checks WHERE enabled=true AND next_run_at<=?
            ORDER BY next_run_at LIMIT {BATCH}"
        ))?
        .query_map([stamp(at)], Check::read)?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let mut queued = false;
    for check in due {
        // Without a runner nobody could claim the run. The monitor moves on all the same, so that it
        // neither fills the batch nor falls due with all the others when runners come back.
        if check.check_type != Kind::Browser || runners::active() {
            enqueue(&tx, &check, at)?;
            queued = true;
        }
        let next = at + TimeDelta::seconds(check.interval_seconds.clamp(30, 86400));
        tx.execute(
            "UPDATE synthetic_checks SET next_run_at=? WHERE id=?",
            params![stamp(next), check.id],
        )?;
    }
    tx.commit()?;
    drop(db);
    let count = missed.len() as u64;
    app.health.missed.fetch_add(count, Ordering::Relaxed);
    for run in &missed {
        if let Err(error) = run.record(app, at) {
            let failure = format!(
                "failed to record a missed synthetic run (check={})",
                run.check
            );
            monitoring::capture_error(&failure, &error);
        }
    }
    Ok(queued || !missed.is_empty())
}
