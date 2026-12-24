//! Credentials that expired, plans nobody decided on, and notifications that were sent.

use std::sync::Arc;

use chrono::{TimeDelta, Utc};
use rusqlite::params;

use super::{DAY, every};
use crate::{Connection, app::App, error::Result, monitoring, time::stamp};

/// Deletes what is due, and tells how much that was.
type Prune = fn(&Connection) -> Result<usize>;

const WORKERS: &[(&str, Prune)] = &[
    ("oauth_sessions", oauth_sessions),
    ("auth_tokens", auth_tokens),
    ("notification_outbox", notification_outbox),
];

pub fn start(app: &Arc<App>) {
    for (name, prune) in WORKERS {
        monitoring::log(&format!("Starting {name} prune worker (interval: 24h0m0s)"));
        every(app, DAY, move |app| {
            monitoring::task(&format!("retention.{name}"), |task| {
                match run(app, *prune) {
                    Ok(0) => task.skip(),
                    Ok(_) => {}
                    Err(e) => {
                        monitoring::capture(format!("retention: prune {name} failed: {e}"));
                    }
                }
            });
        });
    }
}

fn run(app: &App, prune: Prune) -> Result<usize> {
    let mut db = app.db()?;
    let transaction = db.transaction()?;
    let deleted = prune(&transaction)?;
    transaction.commit()?;
    Ok(deleted)
}

fn days_ago(days: i64) -> String {
    stamp(Utc::now() - TimeDelta::days(days))
}

fn oauth_sessions(db: &Connection) -> Result<usize> {
    let expired = db.execute(
        "DELETE FROM oauth_sessions WHERE expires_at < ?",
        [days_ago(0)],
    )?;
    Ok(expired)
}

fn auth_tokens(db: &Connection) -> Result<usize> {
    let now = days_ago(0);
    let month_ago = days_ago(30);
    let mut deleted = 0;
    for table in [
        "device_authorizations",
        "authorization_codes",
        "setup_tokens",
    ] {
        deleted += db.execute(&format!("DELETE FROM {table} WHERE expires_at < ?"), [&now])?;
    }
    deleted += db.execute(
        "DELETE FROM personal_access_tokens WHERE revoked=true OR expires_at < ?",
        [&now],
    )?;
    // A used one is kept for a while, to notice when it is used again.
    deleted += db.execute(
        "DELETE FROM refresh_tokens
        WHERE revoked=true OR expires_at < ? OR (used=true AND used_at < ?)",
        params![now, month_ago],
    )?;
    deleted += db.execute(
        "DELETE FROM oauth_clients WHERE created_at < ?
            AND NOT EXISTS (SELECT 1 FROM refresh_tokens
                WHERE refresh_tokens.client_id=oauth_clients.id)
            AND NOT EXISTS (SELECT 1 FROM authorization_codes
                WHERE authorization_codes.client_id=oauth_clients.id)",
        [month_ago],
    )?;
    deleted += db.execute(
        "DELETE FROM setup_plans WHERE (status <> 'pending' AND decided_at < ?)
            OR (status = 'pending' AND created_at < ?)",
        params![days_ago(7), days_ago(1)],
    )?;
    deleted += db.execute(
        "DELETE FROM agent_write_events WHERE created_at < ?",
        [days_ago(90)],
    )?;
    Ok(deleted)
}

fn notification_outbox(db: &Connection) -> Result<usize> {
    let settled = db.execute(
        "DELETE FROM notification_outbox
        WHERE (status IN ('sent','cancelled') AND created_at < ?)
            OR (status='failed' AND created_at < ?)",
        params![days_ago(7), days_ago(30)],
    )?;
    Ok(settled)
}
