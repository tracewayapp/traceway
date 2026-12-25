//! How far behind the workers of the server are.

use chrono::{DateTime, Duration, Utc};

use crate::{
    Connection,
    db::dialect::time_column,
    models::backlog::{Checks, Freshness, Outbox},
    time::{date, display_date, stamp},
};

fn number(db: &Connection, sql: &str) -> rusqlite::Result<i64> {
    db.query_row(sql, [], |r| r.get(0))
}

/// The seconds since the time that `sql` selects, or 0 when there is none.
fn age(db: &Connection, sql: &str) -> rusqlite::Result<i64> {
    let first = db.query_row(sql, [], |r| r.get::<_, Option<String>>(0))?;
    Ok(time(first).map_or(0, |at| (Utc::now() - at).num_seconds().max(0)))
}

fn time(stored: Option<String>) -> Option<DateTime<Utc>> {
    date(&display_date(stored?)).ok()
}

pub fn outbox(db: &Connection) -> rusqlite::Result<Outbox> {
    let with = |status: &str| {
        let sql = format!("SELECT count(*) FROM notification_outbox WHERE status='{status}'");
        number(db, &sql)
    };
    let oldest = "SELECT MIN(next_attempt_at) FROM notification_outbox WHERE status='pending'";
    Ok(Outbox {
        pending: with("pending")?,
        sending: with("sending")?,
        oldest_pending: age(db, oldest)?,
        failed: with("failed")?,
    })
}

pub fn checks(db: &Connection) -> rusqlite::Result<Checks> {
    let queued = "SELECT count(*) FROM check_runs WHERE status='queued'";
    let claimed = "SELECT count(*) FROM check_runs WHERE status='claimed'";
    let oldest = "SELECT MIN(scheduled_for) FROM check_runs WHERE status='queued'";
    let down = "SELECT count(*) FROM synthetic_checks WHERE enabled=true AND current_status='down'";
    let online = "SELECT count(*) FROM synthetic_runners WHERE last_seen_at>=?";
    let lately = time_column(&stamp(Utc::now() - Duration::minutes(2)));
    Ok(Checks {
        queued: number(db, queued)?,
        claimed: number(db, claimed)?,
        oldest_queued: age(db, oldest)?,
        down: number(db, down)?,
        runners_online: db.query_row(online, [lately], |r| r.get::<_, i64>(0))?,
    })
}

/// How many instances share the work on the SLOs.
pub fn slo_instances(db: &Connection) -> rusqlite::Result<i64> {
    let owners = "SELECT count(DISTINCT owner) FROM slo_shard_leases WHERE expires_at>now()";
    number(db, owners)
}

/// How far behind the SLOs are, and how many do not cover their whole window yet.
pub fn freshness(db: &Connection) -> rusqlite::Result<Freshness> {
    let mut statement = db.prepare(
        "SELECT created_at,computed_at,history_from,last_bucket_at,window_days,gap_from IS NULL
        FROM slos WHERE enabled=true",
    )?;
    let mut rows = statement.query([])?;
    let now = Utc::now();
    let (mut enabled, mut stale, mut backfilling, mut staleness) = (0, 0, 0, 0f64);
    while let Some(row) = rows.next()? {
        let (created, computed) = (time(row.get(0)?), time(row.get(1)?));
        let window = time(row.get(2)?).zip(time(row.get(3)?));
        let days = Duration::days(row.get(4)?);
        let covered = window.is_some_and(|(from, to)| from <= to - days);
        let whole: bool = row.get(5)?;
        enabled += 1;
        backfilling += i64::from(!whole || !covered);
        stale += i64::from(computed.is_none_or(|at| now - at > Duration::minutes(5)));
        if let Some(last) = computed.or(created) {
            staleness = staleness.max((now - last).as_seconds_f64());
        }
    }
    Ok(Freshness {
        enabled,
        stale,
        max_staleness_sec: staleness,
        backfill_pending: backfilling,
    })
}
