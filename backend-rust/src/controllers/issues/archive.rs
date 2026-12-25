//! Archiving issues, which hides them until they occur again.

use std::sync::Arc;

use axum::{Json, extract::State};
use rusqlite::params;
use serde::Deserialize;
use serde_json::{Value, json};

use crate::{
    Connection,
    app::App,
    controllers::account::Project,
    db::telemetry,
    error::{Result, err, validation},
    middleware::{auth::Identity, extract::Body},
    time::now,
};

const MAX_ISSUES: usize = 100;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Change {
    #[serde(default)]
    hashes: Vec<String>,
    /// Whether to resolve the pages these issues opened as well.
    #[serde(default)]
    resolve_pages: bool,
}

impl Change {
    fn check(&self, done: &str) -> Result<()> {
        if self.hashes.is_empty() {
            return Err(err(400, "hashes array is required"));
        }
        if self.hashes.len() > MAX_ISSUES {
            return Err(validation(&format!(
                "a maximum of {MAX_ISSUES} issues can be {done} at once"
            )));
        }
        Ok(())
    }
}

pub fn archive(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    Body(change): Body<Change>,
) -> Result<Json<Value>> {
    change.check("archived")?;
    let at = now();
    {
        let mut store = app.store()?;
        let transaction = store.transaction()?;
        for hash in &change.hashes {
            transaction
                .prepare_cached("INSERT OR REPLACE INTO archived_exceptions(project_id,exception_hash,archived_at) VALUES(?,?,?)")?
                .execute(telemetry::params![project.id, hash, at])?;
        }
        transaction.commit()?;
    }
    let mut resolved = 0;
    if change.resolve_pages {
        let mut db = app.db()?;
        let transaction = db.transaction()?;
        for hash in &change.hashes {
            resolved += resolve_pages(&transaction, &project.id, hash, user.id, &at)?;
        }
        transaction.commit()?;
    }
    Ok(Json(
        json!({"archived": change.hashes.len(), "resolvedPages": resolved}),
    ))
}

pub fn unarchive(
    State(app): State<Arc<App>>,
    project: Project,
    Body(change): Body<Change>,
) -> Result<Json<Value>> {
    change.check("unarchived")?;
    let mut store = app.store()?;
    let transaction = store.transaction()?;
    for hash in &change.hashes {
        transaction
            .prepare_cached(
                "DELETE FROM archived_exceptions WHERE project_id=? AND exception_hash=?",
            )?
            .execute(telemetry::params![project.id, hash])?;
    }
    transaction.commit()?;
    Ok(Json(json!({"unarchived": change.hashes.len()})))
}

/// Resolves the pages that alerts on the issue `hash` opened, stops what they still would send, and
/// says how many there were.
fn resolve_pages(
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
