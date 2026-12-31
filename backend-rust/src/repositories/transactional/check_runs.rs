//! The runs of monitors that wait for an executor, and those that are under way.

use rusqlite::{OptionalExtension, Result, params};

use super::synthetic_checks;
use crate::{
    Connection,
    db::dialect::{self, time_column},
    models::{
        check_run::{Claim, Missed},
        synthetic_check::Check,
    },
    time::{now, restamp},
};

const READY: &str = "SELECT c.*,r.id AS run,r.scheduled_for FROM check_runs r
    JOIN synthetic_checks c ON c.id=r.check_id AND c.project_id=r.project_id
    WHERE r.status='queued' AND c.enabled=true AND r.expires_at>?1";

/// Lets one server at a time queue runs.
pub fn lock_schedule(tx: &Connection) -> Result<()> {
    dialect::take_turn(tx, "SELECT pg_advisory_xact_lock(824737004)", &[])
}

pub fn waiting(db: &Connection, check: i64) -> Result<bool> {
    db.prepare("SELECT 1 FROM check_runs WHERE check_id=?")?
        .exists([check])
}

pub fn insert(tx: &Connection, check: &Check, at: &str, expires: &str) -> Result<()> {
    tx.execute(
        "INSERT INTO check_runs(check_id,project_id,check_type,scheduled_for,expires_at,created_at)
        VALUES(?,?,?,?,?,?4)",
        params![
            check.id,
            check.project_id,
            check.check_type.as_str(),
            time_column(at),
            time_column(expires)
        ],
    )?;
    Ok(())
}

/// Drops the runs that wait, and keeps those under way from being started again.
pub fn pause(tx: &Connection, check: i64, at: &str) -> Result<()> {
    tx.execute(
        "DELETE FROM check_runs WHERE check_id=? AND status='queued' AND claimed_by=''",
        [check],
    )?;
    tx.execute(
        "UPDATE check_runs SET expires_at=created_at,status='claimed',claimed_at=coalesce(claimed_at,?)
        WHERE check_id=? AND claimed_by<>''",
        params![time_column(at), check],
    )?;
    Ok(())
}

/// The next HTTP or TCP probe: the run, when it was due, and its monitor.
pub fn next_probe(db: &Connection) -> Result<Option<(i64, String, Check)>> {
    db.query_row(
        &format!("{READY} AND r.check_type IN ('http','tcp') ORDER BY r.scheduled_for LIMIT 1"),
        [time_column(&now())],
        |row| {
            let scheduled = restamp(row.get("scheduled_for")?);
            Ok((row.get("run")?, scheduled, synthetic_checks::read(row)?))
        },
    )
    .optional()
}

/// The browser scripts that wait.
pub fn scripts(tx: &Connection, limit: i64) -> Result<Vec<(i64, Check)>> {
    tx.prepare(&format!(
        "{READY} AND r.check_type='browser' ORDER BY r.scheduled_for,r.id LIMIT ?2"
    ))?
    .query_map(params![time_column(&now()), limit], |row| {
        Ok((row.get("run")?, synthetic_checks::read(row)?))
    })?
    .collect()
}

/// Claims a run unless somebody else was faster. One that is not `repeatable` can never be claimed
/// again, even if its executor is lost.
pub fn claim(tx: &Connection, run: i64, owner: &str, repeatable: bool) -> Result<bool> {
    let claimed = tx.execute(
        "UPDATE check_runs SET status='claimed',claimed_by=?1,claimed_at=?2,
            expires_at=CASE WHEN ?3 THEN expires_at ELSE created_at END
        WHERE id=?4 AND status='queued' AND expires_at>?2
        AND EXISTS(SELECT 1 FROM synthetic_checks WHERE id=check_runs.check_id AND enabled=true)",
        params![owner, time_column(&now()), repeatable, run],
    )?;
    Ok(claimed == 1)
}

/// A claimed browser script, while its owner still holds it.
pub fn claimed_script(db: &Connection, id: i64, owner: &str) -> Result<Option<Claim>> {
    db.query_row(
        "SELECT check_id,project_id,scheduled_for FROM check_runs
        WHERE id=? AND claimed_by=? AND status='claimed' AND check_type='browser'",
        params![id, owner],
        |row| {
            Ok(Claim {
                id,
                owner: owner.into(),
                check: row.get(0)?,
                project: row.get(1)?,
                scheduled_for: restamp(row.get(2)?),
            })
        },
    )
    .optional()
}

/// Removes a finished run. Returns whether its executor still held it.
pub fn finish(tx: &Connection, run: &Claim) -> Result<bool> {
    let held = tx.execute(
        "DELETE FROM check_runs WHERE id=? AND claimed_by=? AND claimed_by<>''",
        params![run.id, run.owner],
    )?;
    Ok(held > 0)
}

/// Queues the runs again that `owner` claimed and may be repeated.
pub fn hand_over(db: &Connection, owner: &str) -> Result<()> {
    // The run keeps its owner until somebody else claims it, so a late result still counts.
    db.execute(
        "UPDATE check_runs SET status='queued',claimed_at=NULL
        WHERE status='claimed' AND claimed_by=? AND expires_at>? AND expires_at>created_at
        AND EXISTS(SELECT 1 FROM synthetic_checks WHERE id=check_runs.check_id AND enabled=true)",
        params![owner, time_column(&now())],
    )?;
    Ok(())
}

/// Queues the runs again that were claimed before `claimed_before`.
pub fn requeue_lost(tx: &Connection, claimed_before: &str) -> Result<()> {
    tx.execute(
        "UPDATE check_runs SET status='queued',claimed_by='',claimed_at=NULL
        WHERE status='claimed' AND claimed_at<?",
        [time_column(claimed_before)],
    )?;
    Ok(())
}

/// Takes the runs that waited too long out of the queue.
pub fn take_missed(tx: &Connection, at: &str) -> Result<Vec<Missed>> {
    let expired = tx
        .prepare(
            "SELECT id,check_id,project_id,check_type,scheduled_for FROM check_runs
            WHERE status='queued' AND expires_at<=?",
        )?
        .query_map([time_column(at)], |row| {
            Ok(Missed {
                run: row.get(0)?,
                check: row.get(1)?,
                project: row.get(2)?,
                kind: row.get(3)?,
                scheduled_for: restamp(row.get(4)?),
            })
        })?
        .collect::<Result<Vec<_>>>()?;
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
