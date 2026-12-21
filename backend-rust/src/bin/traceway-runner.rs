use anyhow::{Result, ensure};
use reqwest::blocking::Client;
use serde_json::{Value, json};
use std::{env, thread, time::Duration};
use traceway_rust::browser::Harness;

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
    let harness = Harness::load(".")?;
    let client = Client::builder()
        .redirect(reqwest::redirect::Policy::none())
        .build()?;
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
                        let run = || {
                            let result = harness.run(job);
                            for retry in 0..3 {
                                if retry > 0 {
                                    thread::sleep(Duration::from_secs(retry))
                                }
                                if let Ok(resp) = post(&format!("results/{id}"))
                                    .timeout(Duration::from_secs(30))
                                    .json(&result)
                                    .send()
                                {
                                    if resp.status().is_success() {
                                        return;
                                    }
                                    if !resp.status().is_server_error() {
                                        break;
                                    }
                                }
                            }
                            eprintln!("failed to report result for run {id}");
                        };
                        // Like Go's executeGuarded: a panicking job leaves the worker polling.
                        if std::panic::catch_unwind(std::panic::AssertUnwindSafe(run)).is_err() {
                            eprintln!("run {id} (check {}): panicked", job["checkId"]);
                        }
                    });
                }
            });
        }
    }
}
