//! Rules about background tasks.

use serde::Deserialize;

use super::{Window, critical_if};
use crate::{
    app::App,
    error::Result,
    models::{
        message::{Alert, Severity, window},
        notification_rule::Rule,
    },
    repositories::telemetry::tasks::{self, Runs},
};

const PAGE: &str = "/tasks?preset=60m";

/// The runs of `task`, or of all tasks, and what an alert calls them.
fn runs(rule: &Rule, task: String, period: &Window) -> (String, Runs) {
    let one = (!matches!(task.as_str(), "" | "*")).then_some(task.as_str());
    let runs = Runs::during(&rule.project, one, period.from, period.to);
    let name = if one.is_some() {
        task
    } else {
        "all tasks".into()
    };
    (name, runs)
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
    let (task, runs) = runs(rule, settings.task_name, &period);
    let p95 = tasks::percentile(&*app.view(None)?, &runs, 0.95)?;
    let Some(p95) = p95.filter(|p95| *p95 >= limit) else {
        return Ok(());
    };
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
    let (task, runs) = runs(rule, settings.task_name, &period);
    let (total, failed) = {
        let db = app.view(None)?;
        let total = tasks::count(&db, &runs)?;
        if total < least {
            return Ok(());
        }
        (total, tasks::count_failed(&db, &runs)?)
    };
    let rate = 100. * failed as f64 / total as f64;
    if rate < limit {
        return Ok(());
    }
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
