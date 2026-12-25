//! Rules that count what arrives: errors, requests, or anything at all.

use serde::Deserialize;

use super::{Window, before, critical_if, endpoints_page};
use crate::{
    app::App,
    db::telemetry::params,
    error::Result,
    models::{
        message::{Alert, Severity, window},
        notification_rule::Rule,
    },
    time::stamp,
};

fn count(app: &App, project: &str, rows: &str, period: &Window) -> Result<i64> {
    Ok(app.view(None)?.query_row(
        &format!("SELECT count(*) FROM {rows} AND project_id=? AND recorded_at BETWEEN ? AND ?"),
        params![project, stamp(period.from), stamp(period.to)],
        |row| row.get(0),
    )?)
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct ErrorCount {
    lookback_minutes: i64,
    threshold_count: i64,
}

pub fn error_count(app: &App, rule: &Rule) -> Result<()> {
    let settings: ErrorCount = rule.settings()?;
    let period = Window::last(settings.lookback_minutes, 60);
    let limit = settings.threshold_count;
    let errors = count(
        app,
        &rule.project,
        "exceptions_v2 WHERE is_message=false",
        &period,
    )?;
    if errors < limit {
        return Ok(());
    }
    let span = window(period.minutes);
    let alert = Alert {
        headline: format!(
            "There have been {errors} errors in the last {span} (threshold: {limit})."
        ),
        observed: format!("{errors} errors"),
        threshold: format!("{limit} errors"),
        window_mins: period.minutes,
        ..Alert::default()
    };
    let severity = critical_if(errors >= limit.saturating_mul(5));
    let subject = format!("{errors} errors in last {span}");
    rule.fire(
        app,
        rule.alert(severity, subject, "/issues?preset=60m", "", alert),
    )
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Silence {
    silence_minutes: i64,
    data_type: String,
}

const SIGNALS: [(&str, &str); 4] = [
    ("endpoints", "endpoints_v2 WHERE true"),
    ("tasks", "tasks_v2 WHERE true"),
    ("exceptions", "exceptions_v2 WHERE true"),
    ("metrics", "metric_points WHERE true"),
];

pub fn silence(app: &App, rule: &Rule) -> Result<()> {
    let settings: Silence = rule.settings()?;
    let period = Window::last(settings.silence_minutes, 10);
    let (signal, minutes) = (settings.data_type.as_str(), period.minutes);
    let mut watched = SIGNALS
        .iter()
        .filter(|(name, _)| matches!(signal, "any") || signal == *name)
        .peekable();
    if watched.peek().is_none() {
        return Ok(());
    }
    for (_, rows) in watched {
        if count(app, &rule.project, rows, &period)? > 0 {
            return Ok(());
        }
    }
    let alert = Alert {
        headline: format!(
            "No {signal} data has been received for the last {}.",
            window(minutes)
        ),
        scope_label: "Signal".into(),
        scope: signal.into(),
        observed: format!("silent for {minutes} minutes"),
        ..Alert::default()
    };
    let subject = format!("No {signal} data for {minutes} minutes");
    rule.fire(
        app,
        rule.alert(Severity::Critical, subject, "/", signal, alert),
    )
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Throughput {
    lookback_minutes: i64,
    baseline_window_minutes: i64,
    drop_percent: f64,
}

pub fn throughput(app: &App, rule: &Rule) -> Result<()> {
    const REQUESTS: &str = "endpoints_v2 WHERE true";
    let settings: Throughput = rule.settings()?;
    let period = Window::last(settings.lookback_minutes, 15);
    let baseline = match settings.baseline_window_minutes {
        ..1 => 60,
        minutes => minutes,
    };
    let baseline = Window {
        from: before(period.from, baseline),
        to: period.from,
        minutes: baseline,
    };
    let requests = count(app, &rule.project, REQUESTS, &period)?;
    let before = count(app, &rule.project, REQUESTS, &baseline)?;
    let expected = before as f64 * period.minutes as f64 / baseline.minutes as f64;
    let drop = (1. - requests as f64 / expected) * 100.;
    if before == 0 || drop < settings.drop_percent {
        return Ok(());
    }
    let alert = Alert {
        headline: format!(
            "Request throughput has dropped by {drop:.0}%: {requests} requests in the last {} vs an expected {expected:.0} based on the baseline window.",
            window(period.minutes)
        ),
        observed: format!("{requests} requests"),
        threshold: format!("{expected:.0} expected"),
        window_mins: period.minutes,
        ..Alert::default()
    };
    let subject = format!("Throughput dropped {drop:.0}% vs baseline");
    let page = endpoints_page(period.to, period.minutes);
    rule.fire(
        app,
        rule.alert(critical_if(drop >= 80.), subject, &page, "", alert),
    )
}
