use anyhow::{Result, ensure};
use serde_json::{Value, json};
use std::{env, thread, time::Duration};
use traceway_rust::browser::Harness;
use traceway_rust::runner_monitoring as monitoring;

fn log(line: &str) {
    eprintln!(
        "{} {line}",
        chrono::Local::now().format("%Y/%m/%d %H:%M:%S")
    );
}

// SIGTERM and SIGINT wait on their own thread, so the buffered telemetry is sent before the
// signal ends the process as it would have without a handler.
fn flush_on_signal() {
    // SAFETY: plain signal-mask calls on a zeroed set, before any other thread exists.
    unsafe {
        let mut set: libc::sigset_t = std::mem::zeroed();
        libc::sigemptyset(&mut set);
        libc::sigaddset(&mut set, libc::SIGTERM);
        libc::sigaddset(&mut set, libc::SIGINT);
        libc::pthread_sigmask(libc::SIG_BLOCK, &set, std::ptr::null_mut());
        thread::spawn(move || {
            let mut signal = 0;
            if libc::sigwait(&set, &mut signal) == 0 {
                monitoring::stop(Duration::from_secs(5));
                libc::pthread_sigmask(libc::SIG_UNBLOCK, &set, std::ptr::null_mut());
                libc::signal(signal, libc::SIG_DFL);
                libc::raise(signal);
            }
        });
    }
}

fn main() -> Result<()> {
    let url = env::var("TRACEWAY_URL")?;
    let secret = env::var("TRACEWAY_RUNNER_SECRET")?;
    ensure!(
        !url.is_empty() && !secret.is_empty(),
        "TRACEWAY_URL and TRACEWAY_RUNNER_SECRET are required"
    );
    let name = env::var("TRACEWAY_RUNNER_NAME")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .or_else(|| std::fs::read_to_string("/etc/hostname").ok())
        .unwrap_or_else(|| "unnamed".into());
    let workers = env::var("RUNNER_WORKERS")
        .ok()
        .and_then(|n| n.parse::<usize>().ok())
        .filter(|n| (1..=16).contains(n))
        .unwrap_or(2);
    let reporting = env::var("TRACEWAY_RUNNER_MONITORING").unwrap_or_default();
    let harness = Harness::load(".")?;
    if !reporting.trim().is_empty() {
        flush_on_signal();
        match monitoring::start(reporting.trim(), name.trim()) {
            Err(e) => log(&format!("self-monitoring disabled: {e}")),
            Ok(()) => log(&format!(
                "self-monitoring enabled (server name: {})",
                name.trim()
            )),
        }
    }
    let client = traceway_rust::egress::builder().build()?;
    let post = |path: &str| {
        client
            .post(format!("{}/api/runners/{path}", url.trim_end_matches('/')))
            .bearer_auth(&secret)
            .header("X-Traceway-Runner-Name", name.trim())
            .header("X-Traceway-Runner-Version", "1.0.0")
    };
    loop {
        let poll = post("poll")
            .timeout(Duration::from_secs(40))
            .json(&json!({"maxJobs":workers}))
            .send();
        if poll.as_ref().is_ok_and(|r| r.status() == 401) {
            anyhow::bail!("the runner secret was rejected")
        }
        let Ok(response) = poll.and_then(|r| r.error_for_status()?.json::<Value>()) else {
            thread::sleep(Duration::from_secs(3));
            continue;
        };
        let Some(jobs) = response["jobs"].as_array() else {
            continue;
        };
        for batch in jobs.chunks(workers) {
            thread::scope(|scope| {
                for job in batch {
                    scope.spawn(|| {
                        let Some(id) = job["runId"].as_i64() else {
                            return;
                        };
                        let check = job["checkId"].as_i64().unwrap_or_default();
                        let run = || {
                            monitoring::task("browser_run", |t| {
                                t.set("check_id", &check.to_string());
                                t.set("run_id", &id.to_string());
                                let result = harness.run(job);
                                if let Some(e) = result["errorMessage"]
                                    .as_str()
                                    .and_then(|m| m.strip_prefix("browser run failed to start: "))
                                {
                                    monitoring::capture_ctx(format!(
                                        "browser run {id} (check {check}) failed to start: {e}"
                                    ));
                                }
                                t.set("status", result["status"].as_str().unwrap_or_default());
                                let mut failure = String::new();
                                for retry in 0..3 {
                                    if retry > 0 {
                                        thread::sleep(Duration::from_secs(retry))
                                    }
                                    match post(&format!("results/{id}"))
                                        .timeout(Duration::from_secs(30))
                                        .json(&result)
                                        .send()
                                    {
                                        Ok(resp) if resp.status().is_success() => return,
                                        Ok(resp) => {
                                            failure = format!("result rejected: {}", resp.status());
                                            if !resp.status().is_server_error() {
                                                break;
                                            }
                                        }
                                        Err(e) => failure = e.to_string(),
                                    }
                                }
                                eprintln!("failed to report result for run {id}");
                                monitoring::capture_ctx(format!(
                                    "failed to report result for run {id} (check {check}): {failure}"
                                ));
                            })
                        };
                        // Like Go's executeGuarded: a panicking job leaves the worker polling.
                        if std::panic::catch_unwind(std::panic::AssertUnwindSafe(run)).is_err() {
                            eprintln!("run {id} (check {check}): panicked");
                        }
                    });
                }
            });
        }
    }
}
