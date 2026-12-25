//! Runs the browser checks of a Traceway server: asks it for work and reports how each script ended.

use std::{
    env, fs, mem,
    panic::{self, AssertUnwindSafe},
    process, ptr,
    sync::{Arc, mpsc},
    thread,
    time::{Duration, Instant},
};

use anyhow::{Result, bail, ensure};
use reqwest::{
    StatusCode,
    blocking::{Client, RequestBuilder},
};
use serde::Deserialize;
use serde_json::json;
use traceway_rust::{
    browser::{self, Harness, Job, Report},
    egress, runner_monitoring as monitoring,
};

const VERSION: &str = "1.0.0";
/// Longer than the server holds a poll open.
const POLL_TIMEOUT: Duration = Duration::from_secs(40);
const REPORT_TIMEOUT: Duration = Duration::from_secs(30);
const RETRY: Duration = Duration::from_secs(3);

struct Runner {
    client: Client,
    server: String,
    secret: String,
    name: String,
    workers: usize,
    harness: Harness,
}

#[derive(Deserialize)]
struct Work {
    #[serde(default)]
    jobs: Option<Vec<Job>>,
}

impl Runner {
    fn from_environment() -> Result<Self> {
        let server = variable("TRACEWAY_URL");
        let secret = variable("TRACEWAY_RUNNER_SECRET");
        ensure!(
            !server.is_empty() && !secret.is_empty(),
            "TRACEWAY_URL and TRACEWAY_RUNNER_SECRET are required"
        );
        Ok(Self {
            client: egress::builder().build()?,
            server: server.trim_end_matches('/').to_owned(),
            secret,
            name: name(),
            workers: variable("RUNNER_WORKERS")
                .parse()
                .ok()
                .filter(|workers| (1..=16).contains(workers))
                .unwrap_or(2),
            harness: Harness::load(".")?,
        })
    }

    fn post(&self, path: &str) -> RequestBuilder {
        self.client
            .post(format!("{}/api/runners/{path}", self.server))
            .bearer_auth(&self.secret)
            .header("X-Traceway-Runner-Name", &self.name)
            .header("X-Traceway-Runner-Version", VERSION)
    }

    /// Asks for a script at a time, until the server refuses the secret or the runner stops.
    fn work(&self) -> Result<()> {
        while !browser::stopping() {
            let answer = self
                .post("poll")
                .timeout(POLL_TIMEOUT)
                .json(&json!({"maxJobs": 1}))
                .send();
            if let Ok(answer) = &answer
                && answer.status() == StatusCode::UNAUTHORIZED
            {
                bail!("the runner secret was rejected");
            }
            match answer.and_then(|answer| answer.error_for_status()?.json::<Work>()) {
                Ok(work) => self.run_all(&work.jobs.unwrap_or_default()),
                Err(_) => thread::sleep(RETRY),
            }
        }
        Ok(())
    }

    fn run_all(&self, jobs: &[Job]) {
        for job in jobs {
            // One job that panics must not end the runner.
            let run = AssertUnwindSafe(|| self.run(job));
            if panic::catch_unwind(run).is_err() {
                log(&format!(
                    "run {} (check {}): panicked",
                    job.run_id, job.check_id
                ));
            }
        }
    }

    fn run(&self, job: &Job) {
        let Job {
            run_id, check_id, ..
        } = job;
        monitoring::task("browser_run", |task| {
            task.set("check_id", &check_id.to_string());
            task.set("run_id", &run_id.to_string());
            let started = Instant::now();
            let report = match self.harness.run(job) {
                Ok(Some(report)) => report,
                // The runner stops. The server gives the run to somebody else.
                Ok(None) => return,
                Err(error) => {
                    monitoring::capture(format!(
                        "browser run {run_id} (check {check_id}) failed to start: {error}"
                    ));
                    Report::not_started(&error, started.elapsed())
                }
            };
            task.set("status", report.status.name());
            if let Err(error) = self.report(*run_id, &report) {
                log(&format!("failed to report result for run {run_id}"));
                monitoring::capture(format!(
                    "failed to report result for run {run_id} (check {check_id}): {error}"
                ));
            }
        });
    }

    /// Hands in a result, twice more if the server cannot take it right now.
    fn report(&self, run: i64, report: &Report) -> Result<()> {
        let mut attempt = 0;
        loop {
            let answer = self
                .post(&format!("results/{run}"))
                .timeout(REPORT_TIMEOUT)
                .json(report)
                .send();
            let (error, again) = match answer {
                Ok(answer) if answer.status().is_success() => return Ok(()),
                Ok(answer) => {
                    let status = answer.status();
                    let error = anyhow::anyhow!("result rejected: {status}");
                    (error, status.is_server_error())
                }
                Err(error) => (error.into(), true),
            };
            attempt += 1;
            if !again || attempt == 3 {
                return Err(error);
            }
            thread::sleep(Duration::from_secs(attempt));
        }
    }
}

fn variable(name: &str) -> String {
    env::var(name).unwrap_or_default()
}

fn name() -> String {
    let configured = variable("TRACEWAY_RUNNER_NAME");
    let name = if configured.trim().is_empty() {
        fs::read_to_string("/etc/hostname").unwrap_or_else(|_| "unnamed".into())
    } else {
        configured
    };
    name.trim().to_owned()
}

fn log(line: &str) {
    let time = chrono::Local::now().format("%Y/%m/%d %H:%M:%S");
    eprintln!("{time} {line}");
}

/// Reports the runner itself to the Traceway instance `TRACEWAY_RUNNER_MONITORING` names, if any.
fn monitor(name: &str) {
    let connection = variable("TRACEWAY_RUNNER_MONITORING");
    let connection = connection.trim();
    if connection.is_empty() {
        return;
    }
    match monitoring::start(connection, name) {
        Ok(()) => log(&format!("self-monitoring enabled (server name: {name})")),
        Err(error) => log(&format!("self-monitoring disabled: {error}")),
    }
}

/// SIGTERM and SIGINT wait on a thread of their own, which kills the running scripts and sends the
/// buffered telemetry before the process ends.
#[expect(unsafe_code)]
fn stop_on_signal() {
    // SAFETY: plain signal-mask calls on a zeroed set, before any other thread exists.
    unsafe {
        let mut set: libc::sigset_t = mem::zeroed();
        libc::sigemptyset(&mut set);
        libc::sigaddset(&mut set, libc::SIGTERM);
        libc::sigaddset(&mut set, libc::SIGINT);
        libc::pthread_sigmask(libc::SIG_BLOCK, &set, ptr::null_mut());
        thread::spawn(move || {
            let mut signal = 0;
            if libc::sigwait(&set, &mut signal) == 0 {
                browser::stop(Duration::from_secs(5));
                monitoring::stop(Duration::from_secs(5));
                libc::pthread_sigmask(libc::SIG_UNBLOCK, &set, ptr::null_mut());
                libc::signal(signal, libc::SIG_DFL);
                libc::raise(signal);
                // The first process of a container does not die of its own signals.
                process::exit(128 + signal);
            }
        });
    }
}

fn main() -> Result<()> {
    // Before any other thread starts, which has to inherit the blocked signals.
    stop_on_signal();
    monitor(&name());
    let runner = Arc::new(Runner::from_environment()?);
    let (refused, wait) = mpsc::channel();
    for _ in 0..runner.workers {
        let (runner, refused) = (runner.clone(), refused.clone());
        thread::spawn(move || {
            if let Err(error) = runner.work() {
                let _ = refused.send(error);
            }
        });
    }
    // The workers of a runner that stops end without a word, and the thread that waits for the
    // signal ends the process.
    Err(wait.recv()?)
}
