//! Why sessions were recorded: the triggers that started their replays.

use super::store::session_recording_reasons::ON_CONFLICT;
use crate::db::telemetry;

pub struct Reason<'a> {
    pub project: &'a str,
    pub session: String,
    pub trigger: &'a str,
    pub revision: String,
    pub name: String,
    pub sequence: String,
    /// In milliseconds.
    pub fired_at: i64,
}

/// Stores a reason. Of a trigger that fired more than once in a session the first time counts.
pub fn insert(db: &telemetry::Connection, reason: Reason) -> telemetry::Result<()> {
    let sql = "INSERT INTO session_recording_reasons(project_id,session_id,trigger_id,revision,
            name,sequence,fired_at)
        VALUES(?,?,?,?,?,?,?)"
        .to_owned()
        + ON_CONFLICT;
    db.execute(
        &sql,
        telemetry::params![
            reason.project,
            reason.session,
            reason.trigger,
            reason.revision,
            reason.name,
            reason.sequence,
            reason.fired_at
        ],
    )?;
    Ok(())
}
