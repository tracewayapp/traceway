//! `METRIC_ROLLUP_REPAIR`: the worker that repairs the rollups of metrics.

use std::{sync::Arc, thread, time::Duration};

use anyhow::ensure;

use crate::{
    app::App,
    monitoring,
    repositories::telemetry::metric_rollup_repair::{self as repair, Rollups},
    unwind::tick,
};

const TASK: &str = "retention.metric_rollup_repair";
const INTERVAL: Duration = Duration::from_secs(3600);
const INTERVAL_TEXT: &str = "1h0m0s";
/// Repairs the rollups in the background, once an hour until a pass leaves nothing behind.
pub fn start(app: &Arc<App>) {
    let weak = Arc::downgrade(app);
    thread::spawn(move || {
        while let Some(app) = weak.upgrade() {
            let is_complete = tick(|| {
                monitoring::task(TASK, |task| {
                    let outcome = run(&app);
                    if matches!(outcome, Ok(Outcome::RunsElsewhere)) {
                        task.skip();
                    }
                    conclude(outcome)
                })
            });
            if is_complete == Some(true) {
                return;
            }
            drop(app);
            thread::sleep(INTERVAL);
        }
    });
}

enum Outcome {
    /// Another server holds the lock.
    RunsElsewhere,
    Stopped(anyhow::Error),
    /// The partitions it skipped.
    Finished(Vec<String>),
}

/// Tells how a pass went, and whether it was the last.
fn conclude(outcome: anyhow::Result<Outcome>) -> bool {
    let warn = |message: String| {
        monitoring::log(&format!("WARNING: metric rollup repair: {message}"));
    };
    match outcome {
        Err(e) => {
            warn(format!(
                "could not take the lock, retrying in {INTERVAL_TEXT}: {e:#}"
            ));
            monitoring::capture(format!("metric rollup repair: taking the lock: {e:#}"));
        }
        Ok(Outcome::RunsElsewhere) => monitoring::log(&format!(
            "metric rollup repair: another instance is running it, checking again in {INTERVAL_TEXT}"
        )),
        Ok(Outcome::Stopped(e)) => {
            warn(format!("stopped, retrying in {INTERVAL_TEXT}: {e:#}"));
            monitoring::capture(format!("metric rollup repair stopped: {e:#}"));
        }
        Ok(Outcome::Finished(skipped)) if !skipped.is_empty() => warn(format!(
            "{} partitions were skipped, retrying in {INTERVAL_TEXT}: {}",
            skipped.len(),
            skipped.join("; ")
        )),
        Ok(Outcome::Finished(_)) => {
            monitoring::log("metric rollup repair: complete, METRIC_ROLLUP_REPAIR can be unset");
            return true;
        }
    }
    false
}

/// One pass, under the lock.
fn run(app: &App) -> anyhow::Result<Outcome> {
    let rollups = Rollups::of(&*app.store()?)?;
    // The lock belongs to the session, and is gone with it.
    let main = app.apart()?;
    if !repair::lock(&main)? {
        return Ok(Outcome::RunsElsewhere);
    }
    let guard = |step: &str| {
        ensure!(
            repair::holds_lock(&main).unwrap_or_default(),
            "lost the repair lock before {step}"
        );
        Ok(())
    };
    let result = rollups.repair(&guard);
    Ok(result.map_or_else(Outcome::Stopped, Outcome::Finished))
}
