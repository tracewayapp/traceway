//! Browser checks, which run in this process or on a fleet of runners that ask for work.

use std::{env, sync::Arc, thread, time::Duration};

use axum::{
    Json, Router,
    extract::{FromRequest, Path, Request, State},
    http::{HeaderMap, header},
    response::IntoResponse,
    routing::{get, post},
};
use base64::{Engine, engine::general_purpose::STANDARD};
use rusqlite::params;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use subtle::ConstantTimeEq;
use tokio::time::Instant;

use super::{checks::Check, outcome::Outcome, probe::Measurement, queue};
use crate::{
    account::Project,
    app::App,
    browser::Harness,
    cloud_mode,
    error::{Result, err, internal, validation},
    http::{
        body::{self, Pace},
        endpoint::{Role, allow},
        extract::{self, Query, Raw, bearer},
        scope::blocking,
    },
    monitoring, now, storage, unwind,
};

/// Room for a screenshot in base64.
const MAX_REPORT: usize = 6 << 20;
const MAX_OUTPUT: usize = 16 << 10;
/// How long a runner's request for work is held open.
const HOLD: Duration = Duration::from_secs(25);
const HARNESS: &str = "/opt/traceway-playwright";

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route("/api/runners/poll", post(poll))
        .route("/api/runners/results/{runId}", post(report))
        .route("/api/synthetics/output", get(allow(Role::Project, output)))
        .route(
            "/api/synthetics/screenshot",
            get(allow(Role::Project, screenshot)),
        )
}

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

/// How the browser of this process is confined: `bwrap` or `off`.
pub fn sandbox() -> &'static str {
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
    let threads = env::var("SYNTHETICS_BROWSER_CONCURRENCY")
        .ok()
        .and_then(|threads| threads.parse().ok())
        .filter(|threads| *threads > 0)
        .unwrap_or(2);
    for _ in 0..threads {
        let app = Arc::downgrade(app);
        let harness = harness.clone();
        thread::spawn(move || {
            while let Some(app) = app.upgrade() {
                if app.executor.stopped() {
                    break;
                }
                match unwind::tick(|| run_next(&app, &harness)) {
                    Some(Ok(true)) => continue,
                    Some(Err(error)) => {
                        monitoring::capture_error("browser check failed", error.message());
                    }
                    _ => (),
                }
                thread::sleep(Duration::from_millis(200));
            }
        });
    }
    Ok(())
}

/// A browser script for a runner.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Job {
    run_id: i64,
    check_id: i64,
    timeout_seconds: i64,
    script: Value,
    env: Value,
}

impl Job {
    fn claim(app: &App, owner: &str, limit: i64) -> Result<Vec<Self>> {
        let claimed = queue::claim_scripts(app, owner, limit)?;
        let job = |(run_id, mut check): (i64, Check)| Self {
            run_id,
            check_id: check.id,
            timeout_seconds: check.timeout_seconds,
            script: check.config["script"].take(),
            env: check.config["env"].take(),
        };
        Ok(claimed.into_iter().map(job).collect())
    }
}

/// How a script ended.
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Report {
    status: String,
    latency_ms: f64,
    error_message: String,
    screenshot_base64: String,
    output_tail: String,
}

fn run_next(app: &App, harness: &Harness) -> Result<bool> {
    let Some(_attempt) = app.executor.enter() else {
        return Ok(false);
    };
    let owner = &app.executor.owner;
    let Some(job) = Job::claim(app, owner, 1)?.pop() else {
        return Ok(false);
    };
    let run = job.run_id;
    let report = harness.run(&serde_json::to_value(job).map_err(internal)?);
    let report = serde_json::from_value(report).map_err(internal)?;
    finish(app, "embedded", owner, run, report)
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

fn finish(app: &App, executor: &str, owner: &str, run: i64, report: Report) -> Result<bool> {
    let Some(claim) = queue::claimed_script(app, run, owner)? else {
        return Ok(false);
    };
    let failed = report.status == "down";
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
    let screenshot = STANDARD
        .decode(report.screenshot_base64)
        .unwrap_or_default();
    let mut artifacts = [
        artifact("png", screenshot),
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

fn secret() -> String {
    env::var("SYNTHETICS_RUNNER_SECRET").unwrap_or_default()
}

fn authorize(token: &str) -> Result<()> {
    let secret = secret();
    if secret.is_empty() {
        return Err(err(
            401,
            "Runner support is not enabled on this instance: set SYNTHETICS_RUNNER_SECRET",
        ));
    }
    if !bool::from(token.as_bytes().ct_eq(secret.as_bytes())) {
        return Err(err(401, "Invalid runner secret"));
    }
    Ok(())
}

/// The name a runner goes by, once it proved to know the shared secret and is on record as alive.
async fn admit(app: &Arc<App>, headers: &HeaderMap) -> Result<String> {
    authorize(bearer(headers))?;
    let name = extract::text(headers, "x-traceway-runner-name").trim();
    let name = if name.is_empty() { "unnamed" } else { name };
    let name = name[..name.floor_char_boundary(200)].to_owned();
    let version = extract::text(headers, "x-traceway-runner-version").to_owned();
    let (app, runner) = (app.clone(), name.clone());
    let recorded = blocking(move || -> Result<()> {
        app.db()?.execute(
            "INSERT INTO synthetic_runners(name,version,first_seen_at,last_seen_at) VALUES(?,?,?3,?3)
            ON CONFLICT(name) DO UPDATE SET last_seen_at=excluded.last_seen_at,
                version=COALESCE(NULLIF(excluded.version,''),synthetic_runners.version)",
            params![runner, version, now()],
        )?;
        Ok(())
    });
    if let Err(error) = recorded.await? {
        monitoring::capture_error("failed to register runner", error.message());
    }
    Ok(name)
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Poll {
    max_jobs: i64,
}

/// Holds the request until there is work.
async fn poll(State(app): State<Arc<App>>, request: Request) -> Result<Json<Value>> {
    let name = admit(&app, request.headers()).await?;
    let Raw(body) = Raw::from_request(request, &app).await?;
    if mode() != "remote" {
        return Err(err(
            403,
            "This instance is not in remote browser mode (SYNTHETICS_BROWSER_MODE=remote).",
        ));
    }
    let Poll { max_jobs } = if body.is_empty() {
        Poll::default()
    } else {
        extract::json(&body)?
    };
    let limit = max_jobs.clamp(1, 5);
    let deadline = Instant::now() + HOLD;
    loop {
        let (app, owner) = (app.clone(), format!("runner:{name}"));
        let jobs = blocking(move || Job::claim(&app, &owner, limit)).await??;
        if !jobs.is_empty() || Instant::now() >= deadline {
            return Ok(Json(json!({"jobs": jobs})));
        }
        tokio::time::sleep(Duration::from_millis(250)).await;
    }
}

async fn report(
    State(app): State<Arc<App>>,
    Path(run): Path<i64>,
    request: Request,
) -> Result<Json<Value>> {
    let name = admit(&app, request.headers()).await?;
    let body = body::read(request.into_body(), MAX_REPORT, Pace::DASHBOARD).await?;
    let report: Report = extract::json(&body)?;
    if !matches!(report.status.as_str(), "up" | "down") {
        return Err(validation("Status must be up or down."));
    }
    let accepted = blocking(move || {
        let owner = format!("runner:{name}");
        finish(&app, &name, &owner, run, report)
    });
    let accepted = accepted.await??;
    Ok(Json(json!({"accepted": accepted})))
}

/// The key a request asks for, if it is a file of the project's monitors.
fn requested(query: &Query, project: &Project) -> Option<String> {
    let key = query.text("key");
    let own = key.starts_with(&format!("synthetics/{}/", project.id)) && !key.contains("..");
    own.then(|| key.to_owned())
}

fn output(project: Project, query: Query) -> Result<impl IntoResponse> {
    let key = requested(&query, &project)
        .filter(|key| key.ends_with(".log"))
        .ok_or_else(|| err(400, "Invalid output key"))?;
    let bytes = storage::read(&key).map_err(|_| err(404, "Output not found"))?;
    let kind = "text/plain; charset=utf-8";
    Ok(([(header::CONTENT_TYPE, kind)], bytes))
}

fn screenshot(project: Project, query: Query) -> Result<impl IntoResponse> {
    let key = requested(&query, &project).ok_or_else(|| err(400, "Invalid screenshot key"))?;
    let bytes = storage::read(&key).map_err(|_| err(404, "Screenshot not found"))?;
    Ok(([(header::CONTENT_TYPE, "image/png")], bytes))
}
