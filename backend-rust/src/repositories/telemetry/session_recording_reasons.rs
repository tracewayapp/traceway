//! Why sessions were recorded: the triggers that started their replays.

use std::collections::HashMap;

use chrono::DateTime;

use super::{sessions::placeholders, store::session_recording_reasons::ON_CONFLICT};
use crate::{
    db::telemetry,
    error::Result,
    models::session::{self, Session},
};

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

fn read(row: &telemetry::Row) -> Result<session::Reason> {
    Ok(session::Reason {
        trigger_id: row.get(0)?,
        name: row.get(1)?,
        sequence: row.get(2)?,
        revision: row.get(3)?,
        fired_at: DateTime::from_timestamp_millis(row.get(4)?),
    })
}

/// The last reasons that sessions of the project were recorded for.
pub fn latest(db: &telemetry::Connection, project: &str) -> Result<Vec<session::Reason>> {
    telemetry::collect(
        db,
        "SELECT trigger_id,name,sequence,revision,MAX(fired_at) FROM session_recording_reasons
        WHERE project_id=? GROUP BY trigger_id,name,sequence,revision
        ORDER BY MAX(fired_at) DESC LIMIT 200",
        [project],
        read,
    )
}

/// Tells each of the sessions why it was recorded.
pub fn attach(db: &telemetry::Connection, project: &str, sessions: &mut [Session]) -> Result<()> {
    if sessions.is_empty() {
        return Ok(());
    }
    let sql = format!(
        "SELECT trigger_id,MIN(name),MIN(sequence),revision,MIN(fired_at),session_id
        FROM session_recording_reasons WHERE project_id=? AND session_id IN ({})
        GROUP BY session_id,trigger_id,revision ORDER BY MIN(fired_at) LIMIT 2000",
        placeholders(sessions.len())
    );
    let ids = sessions.iter().map(|session| session.id.as_str());
    let mut reasons = HashMap::<String, Vec<session::Reason>>::new();
    for (id, reason) in telemetry::collect(db, &sql, std::iter::once(project).chain(ids), |row| {
        Ok((row.get(5)?, read(row)?))
    })? {
        reasons.entry(id).or_default().push(reason);
    }
    for session in sessions {
        session.recording_reasons = reasons.remove(&session.id).unwrap_or_default();
    }
    Ok(())
}

/// Deletes the reasons from before a time, in milliseconds, and tells how many those were.
pub fn prune(db: &telemetry::Connection, before: i64) -> telemetry::Result<usize> {
    db.execute(
        "DELETE FROM session_recording_reasons WHERE fired_at < ?",
        [before],
    )
}
