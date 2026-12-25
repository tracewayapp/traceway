//! Credentials that expired, plans nobody decided on, and notifications that were sent.

use std::sync::Arc;

use chrono::{TimeDelta, Utc};

use super::{DAY, every};
use crate::{
    Connection,
    app::App,
    error::Result,
    monitoring,
    repositories::transactional::{
        agent_write_events, authorization_codes, device_authorizations, oauth_clients,
        oauth_sessions, outbox, personal_access_tokens, refresh_tokens, setup_plans, setup_tokens,
    },
    time::stamp,
};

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
    Ok(oauth_sessions::prune(db, &days_ago(0))?)
}

fn auth_tokens(db: &Connection) -> Result<usize> {
    let now = days_ago(0);
    let month_ago = days_ago(30);
    let mut deleted = 0;
    deleted += device_authorizations::prune(db, &now)?;
    deleted += authorization_codes::prune(db, &now)?;
    deleted += setup_tokens::prune(db, &now)?;
    deleted += personal_access_tokens::prune(db, &now)?;
    deleted += refresh_tokens::prune(db, &now, &month_ago)?;
    deleted += oauth_clients::prune(db, &month_ago)?;
    deleted += setup_plans::prune(db, &days_ago(7), &days_ago(1))?;
    deleted += agent_write_events::prune(db, &days_ago(90))?;
    Ok(deleted)
}

fn notification_outbox(db: &Connection) -> Result<usize> {
    Ok(outbox::prune(db, &days_ago(7), &days_ago(30))?)
}
