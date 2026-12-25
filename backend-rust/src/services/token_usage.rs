//! When a personal access token was last used. Recording it never slows down or fails a request.

use std::sync::{
    Arc, OnceLock,
    mpsc::{SyncSender, sync_channel},
};

use chrono::{DateTime, TimeDelta, Utc};
use rusqlite::params;

use crate::{app::App, error::Result, monitoring, time::stamp, unwind};

static TOUCHES: OnceLock<SyncSender<(String, DateTime<Utc>)>> = OnceLock::new();

pub fn start_touches(app: &Arc<App>) {
    let (send, touches) = sync_channel::<(String, DateTime<Utc>)>(1024);
    let app = Arc::downgrade(app);
    std::thread::spawn(move || {
        for (id, at) in touches {
            let Some(app) = app.upgrade() else { break };
            if let Some(Err(error)) = unwind::tick(|| record(&app, &id, at)) {
                monitoring::capture(format!(
                    "failed to record personal access token use: {error}"
                ));
            }
        }
    });
    let _ = TOUCHES.set(send);
}

fn record(app: &App, id: &str, at: DateTime<Utc>) -> Result<()> {
    app.db()?.execute(
        "UPDATE personal_access_tokens SET last_used_at=? WHERE id=?",
        params![stamp(at), id],
    )?;
    Ok(())
}

pub fn touch(id: &str, last_used: Option<&str>) {
    let at = Utc::now();
    if is_due(last_used, at)
        && let Some(send) = TOUCHES.get()
    {
        let _ = send.try_send((id.to_owned(), at));
    }
}

fn is_due(last_used: Option<&str>, at: DateTime<Utc>) -> bool {
    last_used
        .and_then(|used| used.replace(' ', "T").parse::<DateTime<Utc>>().ok())
        .is_none_or(|used| at - used >= TimeDelta::minutes(1))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn token_use_is_recorded_at_most_once_a_minute() {
        let at: DateTime<Utc> = "2026-01-01T00:01:00Z".parse().unwrap();
        assert!(is_due(None, at));
        assert!(is_due(Some("2026-01-01T00:00:00Z"), at));
        assert!(is_due(Some("2026-01-01 00:00:00+00:00"), at));
        assert!(!is_due(Some("2026-01-01T00:00:30.5Z"), at));
        assert!(is_due(Some("garbage"), at));
    }
}
