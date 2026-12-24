//! The threads behind monitors, alert rules, pages and the outbox.

use std::{
    env,
    sync::{Arc, Weak},
    thread,
    time::Duration,
};

use super::{
    ESCALATOR, OUTBOX, Signal, delivery, events, outcome::Outcome, paging, probe::Probe, queue,
    rules, runner,
};
use crate::{app::App, error::Result, monitoring, unwind};

/// How many notifications one process sends at a time.
const SENDERS: usize = 8;

pub fn start(app: &Arc<App>) {
    rules::start(app);
    events::start(app);
    start_probes(app);
    start_scheduler(app);
    every(
        app,
        "oncall.escalate",
        ("ONCALL_POLL_SECONDS", 30),
        &ESCALATOR,
        paging::tick,
    );
    for _ in 0..SENDERS {
        every(
            app,
            "outbox.drain",
            ("OUTBOX_POLL_SECONDS", 15),
            &OUTBOX,
            delivery::drain,
        );
    }
}

/// Runs `work` as a task until it finds nothing to do, then again when `signal` or the period in the
/// variable calls for it.
fn every(
    app: &Arc<App>,
    name: &'static str,
    (variable, default): (&str, u64),
    signal: &'static Signal,
    work: fn(&App) -> Result<bool>,
) {
    let period = rules::poll_seconds(variable, default);
    let app = Arc::downgrade(app);
    thread::spawn(move || {
        while let Some(app) = app.upgrade() {
            while unwind::tick(|| task(&app, name, work)).unwrap_or(false) {}
            drop(app);
            signal.wait(period);
        }
    });
}

/// Returns whether there may be more to do.
fn task(app: &App, name: &str, work: fn(&App) -> Result<bool>) -> bool {
    monitoring::task(name, |task| {
        let result = work(app);
        task.outcome(&result);
        result.unwrap_or(false)
    })
}

fn setting(variable: &str) -> Option<u64> {
    env::var(variable).ok()?.parse().ok()
}

fn start_probes(app: &Arc<App>) {
    let threads = setting("SYNTHETICS_HTTP_CONCURRENCY")
        .filter(|threads| *threads >= 1)
        .unwrap_or(8)
        .min(128);
    for _ in 0..threads {
        let app = Arc::downgrade(app);
        thread::spawn(move || {
            while let Some(app) = app.upgrade() {
                if app.executor.stopped() {
                    break;
                }
                let ran = unwind::tick(|| {
                    execute(&app).unwrap_or_else(|error| {
                        let message = error.message();
                        monitoring::capture_error("failed to execute a synthetic run", message);
                        false
                    })
                });
                if !ran.unwrap_or(false) {
                    thread::sleep(Duration::from_millis(150));
                }
            }
        });
    }
}

/// Runs the next probe. Returns whether there was one.
fn execute(app: &App) -> Result<bool> {
    let Some(_attempt) = app.executor.enter() else {
        return Ok(false);
    };
    let Some((run, check)) = queue::claim_probe(app)? else {
        return Ok(false);
    };
    let timeout = Duration::from_secs(check.timeout_seconds.clamp(1, 120).unsigned_abs());
    let measured = match Probe::read(check.check_type, &check.config) {
        Ok(probe) => probe.run(timeout),
        Err(error) => super::probe::Measurement {
            error: Some(error.message().into()),
            ..Default::default()
        },
    };
    let outcome = Outcome {
        run: &run,
        measured: &measured,
        executor: "embedded",
        screenshot: "",
        output: "",
    };
    outcome.finish(app)
}

fn start_scheduler(app: &Arc<App>) {
    let seconds = setting("SYNTHETICS_POLL_SECONDS").filter(|seconds| *seconds >= 5);
    let period = Duration::from_secs(seconds.unwrap_or(15));
    monitoring::log(&format!(
        "Starting synthetics scheduler (interval: {}, browser mode: {}, sandbox: {})",
        monitoring::go_millis(period),
        runner::mode(),
        runner::sandbox()
    ));
    let app: Weak<App> = Arc::downgrade(app);
    thread::spawn(move || {
        loop {
            thread::sleep(period);
            match app.upgrade() {
                Some(app) if !app.executor.stopped() => {
                    unwind::tick(|| task(&app, "synthetics.schedule", queue::schedule));
                }
                _ => break,
            }
        }
    });
}
