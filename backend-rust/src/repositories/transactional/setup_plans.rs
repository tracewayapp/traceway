//! What setup programs want to create, and what somebody in the dashboard decided on it.

use rusqlite::{OptionalExtension, Result, params};
use serde_json::Value;

use crate::{
    Connection,
    models::setup::{PlanOutcome, SetupPlan},
    time::display_date,
};

/// What was decided on the last plan of a user.
pub fn outcome(db: &Connection, user: i64, organization: i64) -> Result<Option<PlanOutcome>> {
    db.query_row(
        "SELECT status,reject_reason,result FROM setup_plans
             WHERE user_id=? AND organization_id=? ORDER BY created_at DESC LIMIT 1",
        [user, organization],
        |row| {
            Ok(PlanOutcome {
                status: row.get(0)?,
                reject_reason: row.get(1)?,
                result: row.get(2)?,
            })
        },
    )
    .optional()
}

/// The plan an organization has to decide on, else the last one it decided.
pub fn of_organization(db: &Connection, organization: i64) -> Result<Option<SetupPlan>> {
    db.query_row(
        "SELECT p.id,p.status,p.payload,p.created_at,u.email,p.reject_reason,p.result
             FROM setup_plans p JOIN users u ON u.id=p.user_id WHERE p.organization_id=?
             ORDER BY CASE WHEN p.status='pending' THEN 0 ELSE 1 END,p.created_at DESC LIMIT 1",
        [organization],
        |row| {
            Ok(SetupPlan {
                id: row.get(0)?,
                status: row.get(1)?,
                payload: row.get(2)?,
                created_at: display_date(row.get(3)?),
                requested_by_email: row.get(4)?,
                reject_reason: row.get(5)?,
                result: row.get(6)?,
            })
        },
    )
    .optional()
}

/// The organization, the status and the payload of a plan.
pub fn find(db: &Connection, id: &str) -> Result<Option<(i64, String, Value)>> {
    db.query_row(
        "SELECT organization_id,status,payload FROM setup_plans WHERE id=?",
        [id],
        |row| {
            Ok(PlanOutcome {
                status: row.get(0)?,
                reject_reason: row.get(1)?,
                result: row.get(2)?,
            })
        },
    )
    .optional()
}

/// Stores a plan in place of the one the user had for the organization, decided or not.
pub fn replace(
    db: &Connection,
    user: i64,
    organization: i64,
    id: &str,
    payload: &Value,
    at: &str,
) -> Result<()> {
    db.execute(
        "DELETE FROM setup_plans WHERE user_id=? AND organization_id=?",
        [user, organization],
    )?;
    db.execute(
        "INSERT INTO setup_plans(id,user_id,organization_id,payload,status,created_at)
         VALUES(?,?,?,?,'pending',?)",
        params![id, user, organization, payload, at],
    )?;
    Ok(())
}

/// What `user` decided on a plan.
pub struct Decision<'a> {
    pub status: &'a str,
    pub reason: &'a str,
    pub result: Option<Value>,
    pub user: i64,
}

/// Records a decision. Returns whether the plan was still waiting for one.
pub fn decide(db: &Connection, id: &str, decision: &Decision, at: &str) -> Result<bool> {
    let decided = db.execute(
        "UPDATE setup_plans SET status=?,reject_reason=?,result=?,decided_at=?,decided_by=?
         WHERE id=? AND status='pending'",
        params![
            decision.status,
            decision.reason,
            decision.result,
            at,
            decision.user,
            id
        ],
    )?;
    Ok(decided == 1)
}

/// Deletes the plans that were decided on, or proposed, before a time, and tells how many those were.
pub fn prune(db: &Connection, decided_before: &str, created_before: &str) -> Result<usize> {
    db.execute(
        "DELETE FROM setup_plans WHERE (status <> 'pending' AND decided_at < ?)
            OR (status = 'pending' AND created_at < ?)",
        params![decided_before, created_before],
    )
}
