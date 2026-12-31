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
    header::{AUTHORIZATION, HeaderMap, HeaderValue},
};
use serde::Deserialize;
use serde_json::json;
use tokio::{runtime::Runtime, sync::watch};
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
    /// For the requests for work, which end at once when the runner stops.
    poller: reqwest::Client,
    runtime: Runtime,
    stopped: watch::Receiver<bool>,
    server: String,
    workers: usize,
    harness: Harness,
}

#[derive(Deserialize)]
struct Work {
    #[serde(default)]
    jobs: Option<Vec<Job>>,
}

impl Runner {
    fn from_environment(stopped: watch::Receiver<bool>) -> Result<Self> {
        let server = variable("TRACEWAY_URL");
        let secret = variable("TRACEWAY_RUNNER_SECRET");
        ensure!(
            !server.is_empty() && !secret.is_empty(),
            "TRACEWAY_URL and TRACEWAY_RUNNER_SECRET are required"
        );
        let mut headers = HeaderMap::new();
        headers.insert(
            AUTHORIZATION,
            HeaderValue::from_str(&format!("Bearer {secret}"))?,
        );
        headers.insert(
            "x-traceway-runner-name",
            HeaderValue::from_bytes(name().as_bytes())?,
        );
        headers.insert(
            "x-traceway-runner-version",
            HeaderValue::from_static(VERSION),
        );
        Ok(Self {
            client: egress::builder().default_headers(headers.clone()).build()?,
            poller: reqwest::Client::builder()
                .proxy(egress::proxy())
                .user_agent(egress::USER_AGENT)
                .default_headers(headers)
                .build()?,
            runtime: Runtime::new()?,
            stopped,
            server: server.trim_end_matches('/').to_owned(),
            workers: variable("RUNNER_WORKERS")
                .parse()
                .ok()
                .filter(|workers| (1..=16).contains(workers))
                .unwrap_or(2),
            harness: Harness::load(".")?,
        })
    }

    fn post(&self, path: &str) -> RequestBuilder {
        self.client.post(self.url(path))
    }

    fn url(&self, path: &str) -> String {
        format!("{}/api/runners/{path}", self.server)
    }

    /// Asks for a script. Returns nothing when the runner stops: the server would give work to a request
    /// that is still open, and nobody would do it.
    fn poll(&self) -> Option<reqwest::Result<reqwest::Response>> {
        let request = self
            .poller
            .post(self.url("poll"))
            .timeout(POLL_TIMEOUT)
            .json(&json!({"maxJobs": 1}));
        let mut stopped = self.stopped.clone();
        self.runtime.block_on(async {
            tokio::select! {
                biased;
                _ = stopped.wait_for(|stopped| *stopped) => None,
                answer = request.send() => Some(answer),
            }
        })
    }

    /// Asks for a script at a time, until the server refuses the secret or the runner stops.
    fn work(&self) -> Result<()> {
        while let Some(answer) = self.poll() {
            if let Ok(answer) = &answer
                && answer.status() == StatusCode::UNAUTHORIZED
            {
                bail!("the runner secret was rejected");
            }
            let work = answer.and_then(|answer| {
                let answer = answer.error_for_status()?;
                self.runtime.block_on(answer.json::<Work>())
            });
            match work {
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
fn stop_on_signal() -> watch::Receiver<bool> {
    let (stop, stopped) = watch::channel(false);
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
                stop.send_replace(true);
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
    stopped
}

fn main() -> Result<()> {
    // Before any other thread starts, which has to inherit the blocked signals.
    let stopped = stop_on_signal();
    monitor(&name());
    let runner = Arc::new(Runner::from_environment(stopped)?);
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
