//! Which probes this process runs, and handing them over when it stops.

use std::{
    sync::atomic::{AtomicBool, AtomicUsize, Ordering},
    thread,
    time::{Duration, Instant},
};

use rusqlite::params;
use uuid::Uuid;

use crate::{app::App, error::Result, time::now};

/// How long a shutdown waits for the probes that are under way.
const GRACE: Duration = Duration::from_secs(2);

pub struct Executor {
    /// The name this process claims runs under.
    pub owner: String,
    stopped: AtomicBool,
    running: AtomicUsize,
}

impl Default for Executor {
    fn default() -> Self {
        Self {
            owner: format!("embedded:{}", Uuid::new_v4()),
            stopped: AtomicBool::new(false),
            running: AtomicUsize::new(0),
        }
    }
}

/// Keeps a shutdown waiting while it exists.
pub struct Attempt<'a>(&'a Executor);

impl Drop for Attempt<'_> {
    fn drop(&mut self) {
        self.0.running.fetch_sub(1, Ordering::SeqCst);
    }
}

impl Executor {
    pub fn stopped(&self) -> bool {
        self.stopped.load(Ordering::SeqCst)
    }

    /// Counts a probe that is about to start, unless the process stops.
    pub fn enter(&self) -> Option<Attempt<'_>> {
        // Counted before it looks, so `stop` either sees the attempt or stops it here.
        self.running.fetch_add(1, Ordering::SeqCst);
        let attempt = Attempt(self);
        (!self.stopped()).then_some(attempt)
    }

    pub fn stop(&self, app: &App) -> Result<()> {
        self.stopped.store(true, Ordering::SeqCst);
        let deadline = Instant::now() + GRACE;
        while self.running.load(Ordering::SeqCst) > 0 && Instant::now() < deadline {
            thread::sleep(Duration::from_millis(10));
        }
        // The run keeps its owner until somebody else claims it, so a late result still counts.
        app.db()?.execute(
            "UPDATE check_runs SET status='queued',claimed_at=NULL
            WHERE status='claimed' AND claimed_by=? AND expires_at>? AND expires_at>created_at
            AND EXISTS(SELECT 1 FROM synthetic_checks WHERE id=check_runs.check_id AND enabled=true)",
            params![self.owner, now()],
        )?;
        Ok(())
    }
}
