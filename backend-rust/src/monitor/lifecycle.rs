use super::*;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};

pub struct Executor {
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
    pub fn enter(&self) -> Option<Attempt<'_>> {
        self.running.fetch_add(1, Ordering::SeqCst);
        (!self.stopped()).then_some(Attempt(self))
    }
    pub fn stop(&self, app: &App) -> Result<()> {
        self.stopped.store(true, Ordering::SeqCst);
        let deadline = Instant::now() + Duration::from_secs(2);
        while self.running.load(Ordering::SeqCst) > 0 && Instant::now() < deadline {
            std::thread::sleep(Duration::from_millis(10))
        }
        // Ownership survives release until another worker wins the claim.
        app.db()?.execute(
            "UPDATE check_runs SET status='queued', claimed_at=NULL
        WHERE status='claimed' AND claimed_by=? AND expires_at>? AND expires_at>created_at
        AND EXISTS(SELECT 1 FROM synthetic_checks WHERE id=check_runs.check_id AND enabled=true)",
            params![self.owner, now()],
        )?;
        Ok(())
    }
}
