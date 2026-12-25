//! Runs the Playwright scripts of browser checks, for the server and for `traceway-runner`.

mod playwright;
mod report;
mod sandbox;

use std::{
    collections::HashMap,
    env, fs,
    fs::File,
    io::{Read, Seek, SeekFrom},
    path::{Path, PathBuf},
    process::{Child, Command},
    sync::atomic::{AtomicBool, AtomicUsize, Ordering},
    thread,
    time::{Duration, Instant},
};

use anyhow::{Context, Result, ensure};
use serde::{Deserialize, Serialize};
use serde_json::json;

pub use report::{Report, Status};
use sandbox::Sandbox;

const MAX_OUTPUT: u64 = 16 << 10;
const DEFAULT_TIMEOUT: u64 = 60;

/// Whether this process ends, and how many scripts it runs.
static STOPPING: AtomicBool = AtomicBool::new(false);
static RUNNING: AtomicUsize = AtomicUsize::new(0);

/// Kills the scripts under way, which are in process groups of their own and would outlive this
/// process, and waits up to `patience` until their directories are gone. None starts afterwards.
pub fn stop(patience: Duration) {
    STOPPING.store(true, Ordering::SeqCst);
    let deadline = Instant::now() + patience;
    while RUNNING.load(Ordering::SeqCst) > 0 && Instant::now() < deadline {
        thread::sleep(Duration::from_millis(10));
    }
}

pub fn stopping() -> bool {
    STOPPING.load(Ordering::SeqCst)
}

struct Running;

impl Running {
    /// Counted before it looks, so `stop` either waits for the script or keeps it from starting.
    fn enter() -> Option<Self> {
        RUNNING.fetch_add(1, Ordering::SeqCst);
        let running = Self;
        (!stopping()).then_some(running)
    }
}

impl Drop for Running {
    fn drop(&mut self) {
        RUNNING.fetch_sub(1, Ordering::SeqCst);
    }
}

/// A script to run, as a server hands it to a runner.
#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Job {
    pub run_id: i64,
    pub check_id: i64,
    pub timeout_seconds: u64,
    pub script: String,
    #[serde(default, deserialize_with = "crate::json::or_default")]
    pub env: HashMap<String, String>,
}

impl Job {
    fn timeout(&self) -> Duration {
        let seconds = match self.timeout_seconds {
            // A browser takes seconds to start, so with less every script would fail.
            seconds @ 5..=120 => seconds,
            _ => DEFAULT_TIMEOUT,
        };
        Duration::from_secs(seconds)
    }
}

/// A directory with Playwright installed in it.
pub struct Harness {
    root: PathBuf,
    sandbox: Sandbox,
}

impl Harness {
    /// The harness at `SYNTHETICS_PLAYWRIGHT_DIR`, or else at `default`.
    pub fn load(default: &str) -> Result<Self> {
        let root = env::var("SYNTHETICS_PLAYWRIGHT_DIR")
            .ok()
            .filter(|directory| !directory.is_empty())
            .map_or_else(|| PathBuf::from(default), PathBuf::from)
            .canonicalize()
            .context("missing Playwright harness")?;
        ensure!(
            cli(&root).is_file(),
            "missing @playwright/test in {}",
            root.display()
        );
        let runs = root.join(".runs");
        fs::create_dir_all(&runs)?;
        let sandbox = Sandbox::detect(&root, &runs)?;
        Ok(Self { root, sandbox })
    }

    /// Runs a script to its end, or to its timeout. It fails when the script could not be started,
    /// and there is no report when `stop` ended it.
    pub fn run(&self, job: &Job) -> Result<Option<Report>> {
        let Some(_running) = Running::enter() else {
            return Ok(None);
        };
        let started = Instant::now();
        let directory = tempfile::tempdir_in(self.root.join(".runs"))?;
        let directory = directory.path();
        let mut log = tempfile::tempfile()?;
        let mut child = self.spawn(directory, job, &log)?;
        let killed = !finishes(&mut child, started + job.timeout())?;
        if stopping() {
            return Ok(None);
        }
        let output = tail(&mut log)?;
        let mut report = match sandbox::read(directory, &directory.join("report.json"), 16 << 20) {
            Ok(written) => playwright::Report::parse(&written)?.summary(directory, output),
            Err(_) if killed => Report::down(
                "the test run exceeded its timeout and was killed".into(),
                output,
            ),
            Err(_) => {
                let start: Vec<_> = output.lines().take(5).collect();
                let error = format!("playwright did not produce a report: {}", start.join("\n"));
                Report::down(error, output)
            }
        };
        if report.latency_ms <= 0. {
            report.latency_ms = started.elapsed().as_secs_f64() * 1000.;
        }
        Ok(Some(report))
    }

    fn spawn(&self, directory: &Path, job: &Job, log: &File) -> Result<Child> {
        let tests = directory.join("spec");
        fs::create_dir(&tests)?;
        fs::create_dir(directory.join("home"))?;
        fs::write(tests.join("check.spec.ts"), &job.script)?;
        let config = directory.join("traceway.config.cjs");
        fs::write(&config, configuration(directory, &tests, job.timeout()))?;
        let mut command = self.sandbox.command(directory);
        command
            .arg(cli(&self.root))
            .args(["test", "--config"])
            .arg(&config)
            .stdout(log.try_clone()?)
            .stderr(log.try_clone()?);
        set_environment(&mut command, &job.env);
        Ok(command.spawn()?)
    }
}

fn cli(root: &Path) -> PathBuf {
    root.join("node_modules/@playwright/test/cli.js")
}

/// Playwright's own timeout ends a little before ours, so that it can still report.
fn configuration(directory: &Path, tests: &Path, timeout: Duration) -> String {
    let timeout = if timeout < Duration::from_secs(10) {
        timeout * 4 / 5
    } else {
        timeout - Duration::from_secs(5)
    };
    let options = json!({
        "testDir": tests,
        "outputDir": directory.join("output"),
        "timeout": timeout.as_millis() as u64,
        "retries": 0,
        "workers": 1,
        "reporter": [["json"]],
        "use": {
            "headless": true,
            "screenshot": "only-on-failure",
            "launchOptions": {"args": ["--no-sandbox", "--disable-dev-shm-usage"]},
        },
    });
    format!("module.exports = {options};")
}

fn set_environment(command: &mut Command, variables: &HashMap<String, String>) {
    for (name, value) in variables {
        let name = name.trim();
        if !name.is_empty() && !name.contains(['=', '\0']) && !value.contains('\0') {
            command.env(name, value);
        }
    }
}

/// Whether the child ends in time, and before this process does. If not it is killed, with the
/// browsers it started.
#[expect(unsafe_code)]
fn finishes(child: &mut Child, deadline: Instant) -> Result<bool> {
    while child.try_wait()?.is_none() {
        if stopping() || Instant::now() >= deadline {
            // SAFETY: the child leads a process group of its own and was not waited for yet.
            unsafe { libc::kill(-(child.id() as i32), libc::SIGKILL) };
            child.wait()?;
            return Ok(false);
        }
        thread::sleep(Duration::from_millis(40));
    }
    Ok(true)
}

fn tail(log: &mut File) -> Result<String> {
    let start = log.metadata()?.len().saturating_sub(MAX_OUTPUT);
    log.seek(SeekFrom::Start(start))?;
    let mut bytes = Vec::new();
    log.take(MAX_OUTPUT).read_to_end(&mut bytes)?;
    Ok(String::from_utf8_lossy(&bytes).into_owned())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_script_gets_the_time_a_browser_needs() {
        let timeout = |timeout_seconds| {
            let job = Job {
                run_id: 1,
                check_id: 1,
                timeout_seconds,
                script: String::new(),
                env: HashMap::new(),
            };
            job.timeout().as_secs()
        };
        assert_eq!(
            [0, 1, 4, 5, 120, 121].map(timeout),
            [60, 60, 60, 5, 120, 60]
        );
    }
}
