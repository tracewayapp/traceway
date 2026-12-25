//! Browser checks, which run in this process or on a fleet of runners that ask for work.

use std::{sync::Arc, time::Duration};

use axum::{
    Json, Router,
    extract::{FromRequest, Path, Request, State},
    http::{HeaderMap, header},
    response::IntoResponse,
    routing::{get, post},
};
use serde::Deserialize;
use serde_json::{Value, json};
use subtle::ConstantTimeEq;
use tokio::time::Instant;

use crate::{
    app::App,
    browser::{Report, Status},
    error::{Result, err, validation},
    middleware::{
        body::{self, Pace},
        endpoint::{Role, allow},
        extract::{self, Query, Raw, bearer},
        scope::blocking,
    },
    models::project::Project,
    monitoring,
    repositories::transactional::synthetic_runners,
    storage,
    synthetics::browser,
    time::now,
};

/// Room for a screenshot in base64.
const MAX_REPORT: usize = 6 << 20;
/// How long a runner's request for work is held open.
const HOLD: Duration = Duration::from_secs(25);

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

fn authorize(token: &str) -> Result<()> {
    let secret = browser::secret();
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
        synthetic_runners::seen(&*app.db()?, &runner, &version, &now())?;
        Ok(())
    });
    if let Err(error) = recorded.await? {
        monitoring::capture_error("failed to register runner", &error);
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
    if browser::mode() != "remote" {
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
        let jobs = blocking(move || browser::claim(&app, &owner, limit)).await??;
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
    if report.status == Status::Unknown {
        return Err(validation("Status must be up or down."));
    }
    let accepted = blocking(move || {
        let owner = format!("runner:{name}");
        browser::finish(&app, &name, &owner, run, report)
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
