//! What an organization names itself to be paged by: escalation policies, schedules and teams.

use rusqlite::{Result, params};

use crate::Connection;

#[derive(Clone, Copy)]
pub enum Named {
    Policy,
    Schedule,
    Team,
}

impl Named {
    fn table(self) -> &'static str {
        match self {
            Self::Policy => "escalation_policies",
            Self::Schedule => "oncall_schedules",
            Self::Team => "teams",
        }
    }
}

pub fn exists(db: &Connection, kind: Named, org: i64, id: i64) -> Result<bool> {
    let table = kind.table();
    let sql = format!("SELECT 1 FROM {table} WHERE organization_id=? AND id=?");
    db.prepare(&sql)?.exists([org, id])
}

/// Whether one other than `id` has this name.
pub fn taken(
    db: &Connection,
    kind: Named,
    org: i64,
    name: &str,
    id: Option<i64>,
) -> Result<bool> {
    let table = kind.table();
    db.prepare(&format!(
        "SELECT 1 FROM {table} WHERE organization_id=? AND lower(name)=lower(?) AND id<>?"
    ))?
    .exists(params![org, name, id.unwrap_or_default()])
}
