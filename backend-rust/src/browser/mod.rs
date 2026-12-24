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
            seconds @ 1..=120 => seconds,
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

    /// Runs a script to its end, or to its timeout. It fails when the script could not be started.
    pub fn run(&self, job: &Job) -> Result<Report> {
        let started = Instant::now();
        let directory = tempfile::tempdir_in(self.root.join(".runs"))?;
        let directory = directory.path();
        let mut log = tempfile::tempfile()?;
        let mut child = self.spawn(directory, job, &log)?;
        let killed = !finishes(&mut child, started + job.timeout())?;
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
        Ok(report)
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

/// Whether the child ends in time. One that does not is killed, with the browsers it started.
fn finishes(child: &mut Child, deadline: Instant) -> Result<bool> {
    while child.try_wait()?.is_none() {
        if Instant::now() >= deadline {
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
