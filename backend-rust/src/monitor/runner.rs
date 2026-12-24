use super::*;
use crate::http::{
    body::{self, Pace},
    extract::{self, Raw, bearer},
    scope::blocking,
};
use axum::{
    extract::{FromRequest, Path, State},
    http::HeaderMap,
    routing::post,
};
use base64::Engine;

use subtle::ConstantTimeEq;

/// Go's BrowserMode: anything but the two exact names is off.
pub fn mode() -> &'static str {
    match env::var("SYNTHETICS_BROWSER_MODE").as_deref() {
        Ok("remote") => "remote",
        Ok("embedded") => "embedded",
        _ => "off",
    }
}
pub fn remote() -> bool {
    mode() == "remote"
}
fn embedded() -> bool {
    mode() == "embedded"
}
pub fn active() -> bool {
    remote() || embedded()
}

pub fn start(app: &Arc<App>) -> anyhow::Result<()> {
    anyhow::ensure!(
        !remote() || env::var("SYNTHETICS_RUNNER_SECRET").is_ok_and(|s| !s.is_empty()),
        "remote browser checks require SYNTHETICS_RUNNER_SECRET"
    );
    if !embedded() {
        return Ok(());
    }
    anyhow::ensure!(
        !cloud_mode(),
        "embedded browser checks are disabled in cloud mode"
    );
    let harness = Arc::new(crate::browser::Harness::load("/opt/traceway-playwright")?);
    let count = env::var("SYNTHETICS_BROWSER_CONCURRENCY")
        .ok()
        .and_then(|v| v.parse::<usize>().ok())
        .filter(|n| *n > 0)
        .unwrap_or(2);
    for _ in 0..count {
        let app = Arc::downgrade(app);
        let harness = harness.clone();
        std::thread::spawn(move || {
            while let Some(app) = app.upgrade() {
                if app.executor.stopped() {
                    break;
                }
                match crate::unwind::tick(|| run_next(&app, &app.executor.owner, &harness)) {
                    Some(Ok(true)) => continue,
                    Some(Err(e)) => monitoring::capture_error("browser check failed", &e.message()),
                    _ => {}
                }
                std::thread::sleep(Duration::from_millis(200));
            }
        });
    }
    Ok(())
}
fn run_next(app: &App, owner: &str, harness: &crate::browser::Harness) -> Result<bool> {
    let Some(_attempt) = app.executor.enter() else {
        return Ok(false);
    };
    let Some(job) = claim(app, owner, 1)?.pop() else {
        return Ok(false);
    };
    let run = number(&job, "runId");
    let result = serde_json::from_value(harness.run(&job)).map_err(internal)?;
    finish_browser(app, "embedded", owner, run, result)
}

pub fn require_browser() -> Result<()> {
    if !active() {
        return Err(validation(
            "This instance is not running in a mode that can execute browser checks. An operator needs to enable SYNTHETICS_BROWSER_MODE=embedded (the :browser image) or connect a runner fleet with SYNTHETICS_BROWSER_MODE=remote. See https://docs.tracewayapp.com/server/runner",
        ));
    }
    Ok(())
}
fn authorize(token: &str) -> Result<()> {
    let secret = env::var("SYNTHETICS_RUNNER_SECRET").unwrap_or_default();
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
fn claim(app: &App, owner: &str, limit: i64) -> Result<Vec<Value>> {
    let mut db = app.db()?;
    if app.executor.stopped() {
        return Ok(vec![]);
    }
    let tx = db.transaction()?;
    let at = now();
    let candidates=tx.prepare("SELECT r.id,c.id,c.timeout_seconds,c.config FROM check_runs r JOIN synthetic_checks c ON c.id=r.check_id AND c.project_id=r.project_id WHERE r.status='queued' AND c.enabled=true AND r.expires_at>? AND r.check_type='browser' ORDER BY r.scheduled_for,r.id LIMIT ?")?
        .query_map(params![at,limit],|r|Ok((r.get::<_,i64>(0)?,r.get::<_,i64>(1)?,r.get::<_,i64>(2)?,r.get::<_, Value>(3)?)))?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let mut jobs = vec![];
    for (run, id, timeout, cfg) in candidates {
        if tx.execute("UPDATE check_runs SET status='claimed',claimed_by=?,claimed_at=?,expires_at=CASE WHEN ? THEN created_at ELSE expires_at END WHERE id=? AND status='queued' AND expires_at>? AND EXISTS(SELECT 1 FROM synthetic_checks WHERE id=check_runs.check_id AND enabled=true)",params![owner,at,owner.starts_with("embedded:"),run,at])?==1{
            jobs.push(json!({"runId":run,"checkId":id,"timeoutSeconds":timeout,"script":cfg["script"],"env":cfg["env"]}));
        }
    }
    tx.commit()?;
    Ok(jobs)
}

pub fn routes() -> axum::Router<Arc<App>> {
    axum::Router::new()
        .route("/api/runners/poll", post(poll))
        .route("/api/runners/results/{runId}", post(report))
}

/// The name a runner goes by, once it proved to know the shared secret and is on record as alive.
async fn admit(app: &Arc<App>, headers: &HeaderMap) -> Result<String> {
    authorize(bearer(headers))?;
    let name = extract::text(headers, "x-traceway-runner-name");
    let version = extract::text(headers, "x-traceway-runner-version");
    let name = match name.trim() {
        "" => "unnamed",
        other => other,
    };
    let name = name[..name.floor_char_boundary(200)].to_owned();
    let version = version.to_string();
    let instance = app.clone();
    let runner = name.clone();
    if let Err(e)=blocking(move||->Result<()>{
        instance.db()?.execute("INSERT INTO synthetic_runners(name,version,first_seen_at,last_seen_at) VALUES(?,?,?3,?3)
        ON CONFLICT(name) DO UPDATE SET last_seen_at=excluded.last_seen_at,version=COALESCE(NULLIF(excluded.version,''),synthetic_runners.version)",params![runner,version,now()])?;
        Ok(())
    }).await?{
        monitoring::capture_error("failed to register runner", &e.message());
    }
    Ok(name)
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Poll {
    max_jobs: i64,
}

/// Holds the request until there is work, or for 25 seconds.
async fn poll(State(app): State<Arc<App>>, request: Request) -> Result<Response> {
    let name = admit(&app, request.headers()).await?;
    let Raw(body) = Raw::from_request(request, &app).await?;
    if !remote() {
        return Err(err(
            403,
            "This instance is not in remote browser mode (SYNTHETICS_BROWSER_MODE=remote).",
        ));
    }
    let Poll { max_jobs } = match body.is_empty() {
        true => Poll::default(),
        false => extract::json(&body)?,
    };
    let deadline = tokio::time::Instant::now() + Duration::from_secs(25);
    loop {
        let instance = app.clone();
        let owner = format!("runner:{name}");
        let limit = max_jobs.clamp(1, 5);
        let jobs = blocking(move || claim(&instance, &owner, limit)).await??;
        if !jobs.is_empty() || tokio::time::Instant::now() >= deadline {
            return Ok(Json(json!({ "jobs": jobs })).into_response());
        }
        tokio::time::sleep(Duration::from_millis(250)).await;
    }
}

/// Room for a screenshot in base64.
const MAX_REPORT: usize = 6 << 20;

async fn report(
    State(app): State<Arc<App>>,
    Path(run): Path<i64>,
    request: Request,
) -> Result<Response> {
    let name = admit(&app, request.headers()).await?;
    let body = body::read(request.into_body(), MAX_REPORT, Pace::DASHBOARD).await?;
    if run <= 0 {
        return Err(err(400, "Invalid run id"));
    }
    let result: Report = extract::json(&body)?;
    if !matches!(result.status.as_str(), "up" | "down") {
        return Err(validation("Status must be up or down."));
    }
    let accepted = blocking(move || submit(&app, &name, run, result)).await??;
    Ok(Json(json!({ "accepted": accepted })).into_response())
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Report {
    status: String,
    latency_ms: f64,
    error_message: String,
    screenshot_base64: String,
    output_tail: String,
}
fn save(key: &str, bytes: &[u8]) -> bool {
    storage::write(key, bytes)
        .inspect_err(|e| {
            monitoring::capture(format!("failed to store runner artifact: {e}"));
        })
        .is_ok()
}
pub fn artifact(project: &str, c: &Call) -> Result<Response> {
    let key = get(&c.query, "key");
    let log = c.path == "synthetics/output";
    if !key.starts_with(&format!("synthetics/{project}/"))
        || key.contains("..")
        || (log && !key.ends_with(".log"))
    {
        return Err(err(
            400,
            if log {
                "Invalid output key"
            } else {
                "Invalid screenshot key"
            },
        ));
    }
    let data = storage::read(key).map_err(|_| {
        err(
            404,
            if log {
                "Output not found"
            } else {
                "Screenshot not found"
            },
        )
    })?;
    Ok((
        [(
            "content-type",
            if log {
                "text/plain; charset=utf-8"
            } else {
                "image/png"
            },
        )],
        data,
    )
        .into_response())
}
fn submit(app: &App, name: &str, run: i64, result: Report) -> Result<bool> {
    finish_browser(app, name, &format!("runner:{name}"), run, result)
}
fn finish_browser(app: &App, name: &str, owner: &str, run: i64, result: Report) -> Result<bool> {
    let Some((id,project,scheduled))=app.db()?.query_row("SELECT check_id,project_id,scheduled_for FROM check_runs WHERE id=? AND claimed_by=? AND status='claimed' AND check_type='browser'",
        params![run,owner],|r|Ok((r.get::<_,i64>(0)?,r.get::<_,String>(1)?,r.get::<_,String>(2)?))).optional()? else{return Ok(false)};
    let down = result.status == "down";
    let key = format!("synthetics/{project}/{id}/{run}");
    let screenshot = base64::engine::general_purpose::STANDARD
        .decode(result.screenshot_base64)
        .unwrap_or_default();
    let tail = result.output_tail.trim().as_bytes();
    let screenshot_key = if down && !screenshot.is_empty() {
        format!("{key}.png")
    } else {
        String::new()
    };
    let output_key = if down && !tail.is_empty() {
        format!("{key}.log")
    } else {
        String::new()
    };
    // A runner's result carries a link only to what was stored, as in Go. The embedded browser's files
    // follow its result, so a lost claim leaves none behind.
    let tail = &tail[tail.len().saturating_sub(16384)..];
    let remote = owner.starts_with("runner:");
    let mut keys = [(screenshot_key, &screenshot[..]), (output_key, tail)];
    if remote {
        for (key, bytes) in &mut keys {
            if !key.is_empty() && !save(key, bytes) {
                key.clear();
            }
        }
    }
    let won = worker::finish(
        app,
        worker::Outcome {
            owner,
            run,
            scheduled: &scheduled,
            id,
            project: &project,
            code: 0,
            days: -1,
            latency: result.latency_ms,
            ok: !down,
            error: &result.error_message,
            executor: name,
            screenshot: &keys[0].0,
            output: &keys[1].0,
        },
    )?;
    if won && !remote {
        for (key, bytes) in keys.iter().filter(|(key, _)| !key.is_empty()) {
            save(key, bytes);
        }
    }
    Ok(won)
}
