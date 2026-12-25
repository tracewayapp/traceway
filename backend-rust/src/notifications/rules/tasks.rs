//! Rules about background tasks.

use serde::Deserialize;

use super::{Window, critical_if, requests::percentile};
use crate::{
    app::App,
    db::telemetry::params_from_iter,
    error::Result,
    models::{
        message::{Alert, Severity, window},
        notification_rule::Rule,
    },
    time::stamp,
};

const PAGE: &str = "/tasks?preset=60m";

/// The runs of one task, or of all of them.
struct Runs {
    task: String,
    rows: String,
    values: Vec<String>,
}

impl Runs {
    fn of(rule: &Rule, task: String, period: &Window) -> Self {
        let mut rows = "tasks_v2 WHERE project_id=? AND recorded_at BETWEEN ? AND ?".to_owned();
        let mut values = vec![rule.project.clone(), stamp(period.from), stamp(period.to)];
        if matches!(task.as_str(), "" | "*") {
            return Self {
                task: "all tasks".into(),
                rows,
                values,
            };
        }
        rows += " AND task_name=?";
        values.push(task.clone());
        Self { task, rows, values }
    }
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Duration {
    lookback_minutes: i64,
    task_name: String,
    threshold_ms: f64,
}

pub fn duration(app: &App, rule: &Rule) -> Result<()> {
    let settings: Duration = rule.settings()?;
    let period = Window::last(settings.lookback_minutes, 30);
    let limit = settings.threshold_ms;
    let runs = Runs::of(rule, settings.task_name, &period);
    let p95 = percentile(&*app.view(None)?, &runs.rows, &runs.values, 0.95)?;
    let Some(p95) = p95.filter(|p95| *p95 >= limit) else {
        return Ok(());
    };
    let task = runs.task;
    let alert = Alert {
        headline: format!(
            "The task {task} P95 duration is {p95:.0}ms over the last {} (threshold: {limit:.0}ms).",
            window(period.minutes)
        ),
        scope_label: "Task".into(),
        scope: task.clone(),
        observed: format!("P95 {p95:.0}ms"),
        threshold: format!("{limit:.0}ms"),
        window_mins: period.minutes,
        ..Alert::default()
    };
    let subject = format!("Task {task} P95 {p95:.0}ms exceeds {limit:.0}ms");
    rule.fire(
        app,
        rule.alert(Severity::Warning, subject, PAGE, &task, alert),
    )
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct FailureRate {
    lookback_minutes: i64,
    task_name: String,
    min_executions: i64,
    threshold_percent: f64,
}

pub fn failure_rate(app: &App, rule: &Rule) -> Result<()> {
    let settings: FailureRate = rule.settings()?;
    let period = Window::last(settings.lookback_minutes, 60);
    let limit = settings.threshold_percent;
    let least = match settings.min_executions {
        ..1 => 5,
        least => least,
    };
    let runs = Runs::of(rule, settings.task_name, &period);
    let (total, failed): (i64, i64) = {
        let db = app.view(None)?;
        let total = db.query_row(
            &format!("SELECT count(*) FROM {}", runs.rows),
            params_from_iter(&runs.values),
            |row| row.get(0),
        )?;
        if total < least {
            return Ok(());
        }
        let failed = db.query_row(
            &format!(
                "SELECT count(*) FROM (SELECT DISTINCT trace_id,span_id FROM exceptions_v2
                WHERE project_id=? AND trace_type='task' AND recorded_at BETWEEN ? AND ?
                AND (trace_id,span_id) IN (SELECT trace_id,span_id FROM {})) AS x",
                runs.rows
            ),
            params_from_iter(runs.values[..3].iter().chain(&runs.values)),
            |row| row.get(0),
        )?;
        (total, failed)
    };
    let rate = 100. * failed as f64 / total as f64;
    if rate < limit {
        return Ok(());
    }
    let task = runs.task;
    let alert = Alert {
        headline: format!(
            "The task {task} failed {failed} of {total} executions ({rate:.1}%) over the last {} (threshold: {limit:.1}%).",
            window(period.minutes)
        ),
        scope_label: "Task".into(),
        scope: task.clone(),
        observed: format!("{failed} of {total} failed ({rate:.1}%)"),
        threshold: format!("{limit:.1}%"),
        window_mins: period.minutes,
        ..Alert::default()
    };
    let subject = format!("Task {task} failure rate {rate:.1}% exceeds {limit:.1}%");
    let severity = critical_if(rate >= 2. * limit);
    rule.fire(app, rule.alert(severity, subject, PAGE, &task, alert))
}
