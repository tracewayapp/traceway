//! Storing sessions in ClickHouse.

use chrono::{DateTime, Duration, Utc};

use crate::{
    db::telemetry,
    error::Result,
    repositories::telemetry::sessions::{Ends, NewSession},
    time::stamp,
};

/// The column that says which row of a session counts, and its placeholder.
pub const VERSION: (&str, &str) = (",version", ",?");

/// ClickHouse keeps both times as DateTime and refuses to compare one with a time it cannot hold.
pub fn held(time: DateTime<Utc>) -> DateTime<Utc> {
    time.clamp(
        DateTime::UNIX_EPOCH,
        DateTime::UNIX_EPOCH + Duration::seconds(u32::MAX.into()),
    )
}

/// What ClickHouse, which has no upsert, already holds for the sessions that arrive without an end.
pub fn recorded_ends(
    db: &telemetry::Connection,
    project: &str,
    sessions: &[NewSession],
) -> Result<Ends> {
    let open: Vec<_> = sessions.iter().filter(|s| s.end.is_none()).collect();
    let starts = || open.iter().map(|session| session.start);
    let (Some(first), Some(last)) = (starts().min(), starts().max()) else {
        return Ok(Ends::new());
    };
    let sql = format!(
        "SELECT toString(id),toUnixTimestamp(started_at),argMax(assumeNotNull(ended_at),version),argMax(duration,version) FROM sessions
         WHERE project_id=? AND started_at BETWEEN ? AND ? AND id IN ({}) AND ended_at IS NOT NULL GROUP BY id,started_at",
        vec!["?"; open.len()].join(",")
    );
    let window = [
        project.into(),
        stamp(first - Duration::seconds(1)),
        stamp(last),
    ];
    let args = window.into_iter().chain(open.iter().map(|s| s.id.clone()));
    let ends = telemetry::collect(db, &sql, args, |row| {
        Ok(((row.get(0)?, row.get(1)?), (row.get(2)?, row.get(3)?)))
    })?;
    Ok(ends.into_iter().collect())
}
