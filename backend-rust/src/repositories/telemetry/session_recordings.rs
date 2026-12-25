//! The stored segments of recordings: which there are, and when what they show happened.

use std::collections::{HashMap, HashSet};

use chrono::{DateTime, Utc};

use super::sessions::{days_around, placeholders};
use crate::{
    db::telemetry,
    error::Result,
    models::session::{Activity, Segment, Session},
};

type Time = DateTime<Utc>;

/// Reads the columns `recorded_at` and `ended_at`. The older rows only have the first.
fn activity(row: &telemetry::Row) -> Result<Activity> {
    let received = telemetry::time(row.get("recorded_at")?)?;
    let ended: Option<String> = row.get("ended_at")?;
    let at = ended.and_then(|ended| telemetry::time(ended).ok());
    Ok(Activity {
        at: at.unwrap_or(received),
        received,
    })
}

/// Ends the sessions, which started within the range, where their recordings say they ended.
pub fn settle(
    db: &telemetry::Connection,
    project: &str,
    (from, to): (Time, Time),
    sessions: &mut [Session],
) -> Result<()> {
    if sessions.is_empty() {
        return Ok(());
    }
    let sql = format!(
        "SELECT session_id,recorded_at,ended_at FROM session_recordings
        WHERE project_id=? AND recorded_at BETWEEN ? AND ? AND session_id IN ({})",
        placeholders(sessions.len())
    );
    let [from, to] = days_around(from, to)?;
    let ids = sessions.iter().map(|session| session.id.as_str());
    let args = [project, &from, &to].into_iter().chain(ids);
    let mut recorded = HashMap::<String, Vec<Activity>>::new();
    for (id, activity) in telemetry::collect(db, &sql, args, |row| {
        Ok((row.get("session_id")?, activity(row)?))
    })? {
        recorded.entry(id).or_default().push(activity);
    }
    for session in sessions {
        session.settle(&recorded.remove(&session.id).unwrap_or_default());
    }
    Ok(())
}

/// The segments of a session in their order.
pub fn of_session(
    db: &telemetry::Connection,
    project: &str,
    session: &Session,
) -> Result<Vec<Segment>> {
    let [from, to] = days_around(session.started_at, session.started_at)?;
    let mut segments = telemetry::collect(
        db,
        "SELECT file_path,recorded_at,ended_at FROM session_recordings
        WHERE project_id=? AND session_id=? AND recorded_at BETWEEN ? AND ?
        ORDER BY segment_index,recorded_at DESC",
        [project, &session.id, &from, &to],
        |row| {
            Ok(Segment {
                path: row.get("file_path")?,
                activity: activity(row)?,
            })
        },
    )?;
    // A retried upload stores the same file twice.
    let mut seen = HashSet::new();
    segments.retain(|segment| seen.insert(segment.path.clone()));
    Ok(segments)
}

/// The file, the session and the place in it of each segment recorded around an exception, the
/// last first.
pub fn of_exception(
    db: &telemetry::Connection,
    project: &str,
    exception: &str,
) -> Result<Vec<(String, Option<String>, i64)>> {
    telemetry::collect(
        db,
        "SELECT file_path,session_id,segment_index FROM session_recordings
        WHERE project_id=? AND exception_id=? ORDER BY recorded_at DESC",
        [project, exception],
        |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
    )
}
