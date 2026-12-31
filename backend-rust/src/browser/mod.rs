//! Runs the Playwright scripts of browser checks, for the server and for `traceway-runner`.

mod playwright;
mod report;
mod sandbox;

use std::{
    collections::{HashMap, VecDeque},
    env, fs,
    io::Read,
    path::{Path, PathBuf},
    process::{Child, Stdio},
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, AtomicUsize, Ordering},
    },
    thread,
    time::{Duration, Instant},
};

use anyhow::{Context, Result, ensure};
use serde::{Deserialize, Serialize};
use serde_json::json;

pub use report::{Report, Status};
use sandbox::Sandbox;

const MAX_OUTPUT: usize = 16 << 10;
const DEFAULT_TIMEOUT: u64 = 60;
/// How long the output is read after the script ended.
const LAST_OUTPUT: Duration = Duration::from_secs(10);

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

    pub fn is_isolated(&self) -> bool {
        self.sandbox.is_isolated()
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
        let mut child = self.spawn(directory, job)?;
        let buffer = Arc::new(Mutex::new(VecDeque::with_capacity(MAX_OUTPUT)));
        let out_reader = child.stdout.take().map(|r| drain_tail(r, buffer.clone()));
        let err_reader = child.stderr.take().map(|r| drain_tail(r, buffer.clone()));
        let killed = !finishes(
            &mut child,
            started + job.timeout(),
            !self.sandbox.is_isolated(),
        )?;
        // A process the script left behind may still hold them.
        let until = Instant::now() + LAST_OUTPUT;
        for reader in [out_reader, err_reader].into_iter().flatten() {
            while !reader.is_finished() && Instant::now() < until {
                thread::sleep(Duration::from_millis(10));
            }
        }
        if stopping() {
            return Ok(None);
        }
        let output = finish_tail(&buffer);
        let mut report = match sandbox::read(directory, &directory.join("report.json"), 16 << 20) {
            Ok(written) => match playwright::Report::parse(&written) {
                Ok(parsed) => parsed.summary(directory, output),
                Err(error) => Report::down(
                    format!("failed to parse the playwright report: {error}"),
                    output,
                ),
            },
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

    fn spawn(&self, directory: &Path, job: &Job) -> Result<Child> {
        let tests = directory.join("spec");
        fs::create_dir(&tests)?;
        fs::create_dir(directory.join("home"))?;
        fs::write(tests.join("check.spec.ts"), &job.script)?;
        let config = directory.join("traceway.config.cjs");
        fs::write(&config, configuration(directory, &tests, job.timeout()))?;
        let mut command = self.sandbox.command(directory, &job.env);
        command
            .arg(cli(&self.root))
            .args(["test", "--config"])
            .arg(&config)
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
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

/// Whether the child ends in time, and before this process does. If not it is killed, with the
/// browsers it started. When unconfined, any grandchildren left in its process group are killed on
/// normal exit as well.
#[expect(unsafe_code)]
fn finishes(child: &mut Child, deadline: Instant, reap_group: bool) -> Result<bool> {
    let pgid = -(child.id() as i32);
    while child.try_wait()?.is_none() {
        if stopping() || Instant::now() >= deadline {
            // SAFETY: the child leads a process group of its own and was not waited for yet.
            unsafe { libc::kill(pgid, libc::SIGKILL) };
            child.wait()?;
            return Ok(false);
        }
        thread::sleep(Duration::from_millis(40));
    }
    if reap_group {
        // SAFETY: the child led a dedicated process group; killing it cleans up any detached grandchildren.
        unsafe { libc::kill(pgid, libc::SIGKILL) };
    }
    Ok(true)
}

fn drain_tail(
    mut reader: impl Read + Send + 'static,
    buffer: Arc<Mutex<VecDeque<u8>>>,
) -> thread::JoinHandle<()> {
    thread::spawn(move || {
        let mut chunk = [0u8; 4096];
        loop {
            match reader.read(&mut chunk) {
                Ok(0) | Err(_) => break,
                Ok(n) => {
                    let mut guard = buffer.lock().unwrap_or_else(|e| e.into_inner());
                    let slice = if n >= MAX_OUTPUT {
                        guard.clear();
                        &chunk[n - MAX_OUTPUT..n]
                    } else {
                        let excess = guard.len().saturating_add(n).saturating_sub(MAX_OUTPUT);
                        if excess > 0 {
                            guard.drain(..excess);
                        }
                        &chunk[..n]
                    };
                    guard.extend(slice);
                }
            }
        }
    })
}

fn finish_tail(buffer: &Mutex<VecDeque<u8>>) -> String {
    let guard = buffer.lock().unwrap_or_else(|e| e.into_inner());
    let bytes: Vec<u8> = guard.iter().copied().collect();
    String::from_utf8_lossy(&bytes).into_owned()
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
