//! On-call pages and the messages they send.

use rusqlite::params;

use crate::Connection;

/// Resolves the pages that alerts on the issue `hash` opened, stops what they still would send, and
/// says how many there were.
pub fn resolve_for_issue(
    db: &Connection,
    project: &str,
    hash: &str,
    user: i64,
    at: &str,
) -> rusqlite::Result<usize> {
    let pages = db
        .prepare_cached(
            "UPDATE pages SET status='resolved',resolved_by=?1,resolved_at=?2,next_escalation_at=NULL,updated_at=?2
            WHERE project_id=?3 AND status<>'resolved' AND rule_type IN ('new_error','error_regression')
            AND substr(dedup_key,-length(?4)-1)='|'||?4 RETURNING id",
        )?
        .query_map(params![user, at, project, hash], |row| row.get(0))?
        .collect::<rusqlite::Result<Vec<i64>>>()?;
    for page in &pages {
        let notifications = db
            .prepare_cached(
                "UPDATE notification_outbox SET status='cancelled',sent_at=?
                WHERE cancel_key=? AND status IN ('pending','sending') RETURNING page_notification_id",
            )?
            .query_map(params![at, format!("page:{page}")], |row| row.get(0))?
            .collect::<rusqlite::Result<Vec<Option<i64>>>>()?;
        for id in notifications.into_iter().flatten() {
            db.prepare_cached(
                "UPDATE page_notifications SET status='cancelled',sent_at=? WHERE id=? AND status='pending'",
            )?
            .execute(params![at, id])?;
        }
    }
    Ok(pages.len())
}
