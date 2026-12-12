use super::*;
use base64::Engine;
use std::path::PathBuf;
use subtle::ConstantTimeEq;

pub fn remote() -> bool {
    env::var("SYNTHETICS_BROWSER_MODE").is_ok_and(|s| s.trim().eq_ignore_ascii_case("remote"))
}
pub fn require_remote() -> Result<()> {
    if !remote() {
        return Err(validation(
            "This instance is not running in a mode that can execute browser checks. An operator needs to enable SYNTHETICS_BROWSER_MODE=embedded (the :browser image) or connect a runner fleet with SYNTHETICS_BROWSER_MODE=remote. See https://docs.tracewayapp.com/server/runner",
        ));
    }
    Ok(())
}
pub fn authorize(token: &str) -> Result<()> {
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
    let tx = db.transaction()?;
    let at = now();
    let candidates=tx.prepare("SELECT r.id,c.id,c.timeout_seconds,c.config FROM check_runs r JOIN synthetic_checks c ON c.id=r.check_id AND c.project_id=r.project_id WHERE r.status='queued' AND c.enabled=true AND r.expires_at>? AND r.check_type='browser' ORDER BY r.scheduled_for,r.id LIMIT ?")?
        .query_map(params![at,limit],|r|Ok((r.get::<_,i64>(0)?,r.get::<_,i64>(1)?,r.get::<_,i64>(2)?,r.get::<_,Value>(3)?)))?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let mut jobs = vec![];
    for (run, id, timeout, cfg) in candidates {
        if tx.execute("UPDATE check_runs SET status='claimed',claimed_by=?,claimed_at=? WHERE id=? AND status='queued'",params![owner,at,run])?==1{
            jobs.push(json!({"runId":run,"checkId":id,"timeoutSeconds":timeout,"script":cfg["script"],"env":cfg["env"]}));
        }
    }
    tx.commit()?;
    Ok(jobs)
}

pub async fn handle(
    app: Arc<App>,
    path: &str,
    name: &str,
    version: &str,
    body: &[u8],
) -> Result<Response> {
    let name = match name.trim() {
        "" => "unnamed",
        other => other,
    };
    let name = name[..name.floor_char_boundary(200)].to_owned();
    let version = version.to_string();
    let instance = app.clone();
    let runner = name.clone();
    if let Err(e)=tokio::task::spawn_blocking(move||->Result<()>{
        instance.db()?.execute("INSERT INTO synthetic_runners(name,version,first_seen_at,last_seen_at) VALUES(?,?,?3,?3)
        ON CONFLICT(name) DO UPDATE SET last_seen_at=excluded.last_seen_at,version=COALESCE(NULLIF(excluded.version,''),synthetic_runners.version)",params![runner,version,now()])?;
        Ok(())
    }).await.map_err(internal)?{
        eprintln!("runner registration failed: {e:?}");
    }
    if path == "runners/poll" {
        if !remote() {
            return Err(err(
                403,
                "This instance is not in remote browser mode (SYNTHETICS_BROWSER_MODE=remote).",
            ));
        }
        #[derive(Deserialize)]
        struct Poll {
            #[serde(default, rename = "maxJobs")]
            max_jobs: i64,
        }
        let limit = if body.is_empty() {
            1
        } else {
            parse::<Poll>(body)?.max_jobs.clamp(1, 5)
        };
        let deadline = tokio::time::Instant::now() + Duration::from_secs(25);
        loop {
            let instance = app.clone();
            let owner = format!("runner:{name}");
            let jobs = tokio::task::spawn_blocking(move || claim(&instance, &owner, limit))
                .await
                .map_err(internal)??;
            if !jobs.is_empty() || tokio::time::Instant::now() >= deadline {
                return Ok(Json(json!({"jobs":jobs})).into_response());
            }
            tokio::time::sleep(Duration::from_millis(250)).await;
        }
    }
    let id = path
        .strip_prefix("runners/results/")
        .and_then(|id| id.parse::<i64>().ok())
        .filter(|n| *n > 0)
        .ok_or(err(400, "Invalid run id"))?;
    let result: Report = parse(body)?;
    if !matches!(result.status.as_str(), "up" | "down") {
        return Err(validation("Status must be up or down."));
    }
    let accepted = tokio::task::spawn_blocking(move || submit(&app, &name, id, result))
        .await
        .map_err(internal)??;
    Ok(Json(json!({"accepted":accepted})).into_response())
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
fn directory() -> PathBuf {
    env::var("STORAGE_PATH")
        .unwrap_or_else(|_| "storage".to_owned())
        .into()
}
fn save(key: String, bytes: &[u8]) -> String {
    let path = directory().join(&key);
    if let Err(e) =
        std::fs::create_dir_all(path.parent().unwrap()).and_then(|_| std::fs::write(path, bytes))
    {
        eprintln!("failed to save browser artifact: {e}");
        return String::new();
    }
    key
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
    let data = std::fs::read(directory().join(key)).map_err(|_| {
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
    let owner = format!("runner:{name}");
    let Some((id,project,scheduled))=app.db()?.query_row("SELECT check_id,project_id,scheduled_for FROM check_runs WHERE id=? AND claimed_by=? AND status='claimed' AND check_type='browser'",
        params![run,owner],|r|Ok((r.get::<_,i64>(0)?,r.get::<_,String>(1)?,r.get::<_,String>(2)?))).optional()? else{return Ok(false)};
    let down = result.status == "down";
    let key = format!(
        "synthetics/{project}/{id}/{}",
        Utc::now().timestamp_nanos_opt().unwrap_or_default()
    );
    let mut screenshot = String::new();
    let mut output = String::new();
    if down {
        if let Ok(bytes) =
            base64::engine::general_purpose::STANDARD.decode(result.screenshot_base64)
            && !bytes.is_empty()
        {
            screenshot = save(format!("{key}.png"), &bytes);
        }
        let tail = result.output_tail.trim().as_bytes();
        if !tail.is_empty() {
            output = save(
                format!("{key}.log"),
                &tail[tail.len().saturating_sub(16384)..],
            )
        }
    }
    worker::finish(
        app,
        worker::Outcome {
            owner: &owner,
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
            screenshot: &screenshot,
            output: &output,
        },
    )
}
