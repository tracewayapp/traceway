//! Browser checks: whether this instance can run them, the ones this process runs itself, and what
//! becomes of a report.

use std::{
    env,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    thread,
};

use tokio::time::Instant;

use super::{outcome::Outcome, probe::Measurement, queue};
use crate::{
    app::App,
    browser::{Harness, Job, Report, Status},
    config::cloud_mode,
    error::{Result, validation},
    models::synthetic_check::Check,
    monitoring,
    repositories::transactional::check_runs,
    storage, unwind,
};

const MAX_OUTPUT: usize = 16 << 10;
const HARNESS: &str = "/opt/traceway-playwright";

/// Where browser checks run: `remote`, `embedded` or `off`.
pub fn mode() -> &'static str {
    match env::var("SYNTHETICS_BROWSER_MODE").as_deref() {
        Ok("remote") => "remote",
        Ok("embedded") => "embedded",
        _ => "off",
    }
}

pub fn active() -> bool {
    mode() != "off"
}

static SANDBOX_ACTIVE: AtomicBool = AtomicBool::new(false);

/// How the browser of this process is confined: `bwrap` or `off`.
pub fn sandbox() -> &'static str {
    if SANDBOX_ACTIVE.load(Ordering::Relaxed) {
        return "bwrap";
    }
    match env::var("SYNTHETICS_BROWSER_SANDBOX").as_deref() {
        Ok("bwrap") if mode() == "embedded" => "bwrap",
        _ => "off",
    }
}

pub fn require_browser() -> Result<()> {
    if active() {
        return Ok(());
    }
    Err(validation(
        "This instance is not running in a mode that can execute browser checks. An operator needs to enable SYNTHETICS_BROWSER_MODE=embedded (the :browser image) or connect a runner fleet with SYNTHETICS_BROWSER_MODE=remote. See https://docs.tracewayapp.com/server/runner",
    ))
}

pub fn start(app: &Arc<App>) -> anyhow::Result<()> {
    if mode() == "remote" {
        anyhow::ensure!(
            !secret().is_empty(),
            "remote browser checks require SYNTHETICS_RUNNER_SECRET"
        );
    }
    if mode() != "embedded" {
        return Ok(());
    }
    anyhow::ensure!(
        !cloud_mode(),
        "embedded browser checks are disabled in cloud mode"
    );
    let harness = Arc::new(Harness::load(HARNESS)?);
    SANDBOX_ACTIVE.store(harness.is_isolated(), Ordering::Relaxed);
    let threads = env::var("SYNTHETICS_BROWSER_CONCURRENCY")
        .ok()
        .and_then(|threads| threads.parse().ok())
        .filter(|threads| *threads > 0)
        .unwrap_or(2);
    for _ in 0..threads {
        let app = Arc::downgrade(app);
        let harness = harness.clone();
        thread::spawn(move || {
            while let Some(app) = app.upgrade().filter(|app| !app.executor.stopped()) {
                let next = || {
                    run_next(&app, &harness).unwrap_or_else(|error| {
                        monitoring::capture_error("browser check failed", &error);
                        false
                    })
                };
                while unwind::tick(next).unwrap_or(false) {}
                drop(app);
                queue::SCRIPTS.wait(queue::period());
            }
        });
    }
    Ok(())
}

/// Claims browser scripts for `owner`.
pub fn claim(app: &App, owner: &str, limit: i64) -> Result<Vec<Job>> {
    let claimed = queue::claim_scripts(app, owner, limit)?;
    let job = |(run_id, mut check): (i64, Check)| Job {
        run_id,
        check_id: check.id,
        timeout_seconds: check.timeout_seconds.try_into().unwrap_or_default(),
        script: check.config["script"]
            .as_str()
            .unwrap_or_default()
            .to_owned(),
        env: serde_json::from_value(check.config["env"].take()).unwrap_or_default(),
    };
    Ok(claimed.into_iter().map(job).collect())
}

fn run_next(app: &App, harness: &Harness) -> Result<bool> {
    let Some(_attempt) = app.executor.enter() else {
        return Ok(false);
    };
    let owner = &app.executor.owner;
    let Some(job) = claim(app, owner, 1)?.pop() else {
        return Ok(false);
    };
    let started = Instant::now();
    let report = match harness.run(&job) {
        Ok(Some(report)) => report,
        Ok(None) => return Ok(false),
        Err(error) => Report::not_started(&error, started.elapsed()),
    };
    finish(app, "embedded", owner, job.run_id, report)
}

/// The files of a failed script. A script that passed leaves none.
struct Artifact {
    key: String,
    bytes: Vec<u8>,
}

impl Artifact {
    /// Returns whether there is a file under the key.
    fn store(&self) -> bool {
        !self.key.is_empty()
            && storage::write(&self.key, &self.bytes)
                .inspect_err(|error| {
                    monitoring::capture(format!("failed to store runner artifact: {error}"));
                })
                .is_ok()
    }
}

/// Stores what a script reported. Returns `false` when its run was given to somebody else meanwhile.
pub fn finish(app: &App, executor: &str, owner: &str, run: i64, report: Report) -> Result<bool> {
    let claimed = check_runs::claimed_script(&*app.db()?, run, owner)?;
    let Some(claim) = claimed else {
        return Ok(false);
    };
    let failed = report.status == Status::Down;
    let base = format!("synthetics/{}/{}/{run}", claim.project, claim.check);
    let artifact = |extension: &str, bytes: Vec<u8>| Artifact {
        key: if failed && !bytes.is_empty() {
            format!("{base}.{extension}")
        } else {
            String::new()
        },
        bytes,
    };
    let output = report.output_tail.trim();
    let output = &output.as_bytes()[output.len().saturating_sub(MAX_OUTPUT)..];
    let mut artifacts = [
        artifact("png", report.screenshot),
        artifact("log", output.to_vec()),
    ];
    // A runner's result only names what was stored. The files of this process follow the result, so
    // that a run it lost meanwhile leaves none behind.
    let remote = executor != "embedded";
    if remote {
        for artifact in &mut artifacts {
            if !artifact.store() {
                artifact.key.clear();
            }
        }
    }
    let measured = Measurement {
        latency_ms: report.latency_ms,
        error: failed.then_some(report.error_message),
        ..Measurement::default()
    };
    let outcome = Outcome {
        run: &claim,
        measured: &measured,
        executor,
        screenshot: &artifacts[0].key,
        output: &artifacts[1].key,
    };
    let accepted = outcome.finish(app)?;
    if accepted && !remote {
        for artifact in &artifacts {
            artifact.store();
        }
    }
    Ok(accepted)
}

/// What a runner has to know to get work.
pub fn secret() -> String {
    env::var("SYNTHETICS_RUNNER_SECRET").unwrap_or_default()
}
