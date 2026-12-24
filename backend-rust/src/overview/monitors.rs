//! Every monitor of an organization, with what its checks found in the last 30 days.

use std::{collections::HashMap, sync::Arc};

use axum::{
    Json,
    extract::{Path, State},
};
use chrono::{Duration, Utc};
use serde::Serialize;
use serde_json::{Value, json};

use super::{incomplete, projects};
use crate::{app::App, error::Result, monitor, monitoring, stamp, telemetry};

#[derive(Serialize)]
pub(super) struct Monitors {
    checks: Vec<Value>,
    /// Whether the results of some project are missing.
    partial: bool,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Results {
    total: i64,
    up: i64,
    down: i64,
    missed: i64,
    avg_latency_ms: f64,
}

pub(super) fn list(
    State(app): State<Arc<App>>,
    Path(organization): Path<i64>,
) -> Result<Json<Monitors>> {
    let mut monitored = Vec::new();
    {
        let db = app.read()?;
        for (project, name) in projects(&db, organization)? {
            let checks = monitor::list(&db, "synthetics/checks", &project)?["checks"].take();
            if let Value::Array(checks) = checks
                && !checks.is_empty()
            {
                monitored.push((project, name, checks));
            }
        }
    }
    let mut answer = Monitors {
        checks: Vec::new(),
        partial: false,
    };
    for (project, name, checks) in monitored {
        let span = format!("org overview monitors: project {project}");
        let results = monitoring::spanned(&span, &[], || results(&app, &project));
        let mut results = results.unwrap_or_else(|e| {
            incomplete(
                &format!("aggregate check results for project {project}"),
                &e,
            );
            answer.partial = true;
            HashMap::new()
        });
        answer.checks.extend(checks.into_iter().map(|mut check| {
            let id = check["id"].as_i64().unwrap_or_default();
            check["projectName"] = json!(name);
            check["aggregates"] = json!(results.remove(&id));
            check
        }));
    }
    Ok(Json(answer))
}

/// What the checks of a project found, by the id of the check.
fn results(app: &App, project: &str) -> Result<HashMap<i64, Results>> {
    let sql = "SELECT check_id,count(*),
        CAST(sum(CASE WHEN status='up' THEN 1 ELSE 0 END) AS BIGINT),
        CAST(sum(CASE WHEN status='missed' THEN 1 ELSE 0 END) AS BIGINT),
        coalesce(avg(CASE WHEN status<>'missed' THEN latency_ms END),0)
        FROM check_results WHERE project_id=? AND recorded_at BETWEEN ? AND ? GROUP BY check_id";
    let now = Utc::now();
    let args = [
        project.to_owned(),
        stamp(now - Duration::days(30)),
        stamp(now),
    ];
    let results = telemetry::collect(&*app.view(None)?, sql, args, |row| {
        let (total, up, missed): (i64, i64, i64) = (row.get(1)?, row.get(2)?, row.get(3)?);
        let results = Results {
            total,
            up,
            down: total - up - missed,
            missed,
            avg_latency_ms: row.get(4)?,
        };
        Ok((row.get(0)?, results))
    })?;
    Ok(results.into_iter().collect())
}
