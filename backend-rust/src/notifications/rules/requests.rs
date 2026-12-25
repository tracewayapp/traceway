//! Rules about HTTP requests: how many fail, and how long they take.

use serde::Deserialize;

use super::{Window, critical_if, endpoints_page};
use crate::{
    app::App,
    error::Result,
    models::{
        endpoint::RequestCounts,
        message::{Alert, Severity, window},
        notification_rule::Rule,
    },
    repositories::telemetry::endpoints::{self, Requests},
};

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Settings {
    lookback_minutes: i64,
    min_requests: i64,
    endpoint: String,
    threshold_percent: f64,
    threshold_apdex: f64,
    threshold_ms: f64,
}

fn during(rule: &Rule, period: &Window) -> Requests {
    Requests::during(&rule.project, period.from, period.to)
}

/// `None` when there are too few to judge.
fn count(app: &App, requests: &Requests, least: i64) -> Result<Option<RequestCounts>> {
    let counts = endpoints::count(&*app.view(None)?, requests)?;
    Ok((counts.total >= least.max(1)).then_some(counts))
}

pub fn error_rate(app: &App, rule: &Rule) -> Result<()> {
    let settings: Settings = rule.settings()?;
    let period = Window::last(settings.lookback_minutes, 5);
    let requests = during(rule, &period);
    let Some(counts) = count(app, &requests, settings.min_requests)? else {
        return Ok(());
    };
    let (rate, limit) = (counts.failure_rate(), settings.threshold_percent);
    if rate < limit {
        return Ok(());
    }
    let alert = Alert {
        headline: format!(
            "The error rate has reached {rate:.1}% over the last {} (threshold: {limit:.1}%).",
            window(period.minutes)
        ),
        observed: format!("{rate:.1}% of requests"),
        threshold: format!("{limit:.1}%"),
        window_mins: period.minutes,
        ..Alert::default()
    };
    let subject = format!("Error rate {rate:.1}% exceeds {limit:.1}%");
    let severity = critical_if(rate >= limit * 2.);
    rule.fire(
        app,
        rule.alert(severity, subject, "/issues?preset=60m", "", alert),
    )
}

pub fn endpoint_error_rate(app: &App, rule: &Rule) -> Result<()> {
    let settings: Settings = rule.settings()?;
    let period = Window::last(settings.lookback_minutes, 10);
    let endpoint = settings.endpoint.as_str();
    let requests = during(rule, &period).to(endpoint);
    let Some(counts) = count(app, &requests, settings.min_requests)? else {
        return Ok(());
    };
    let (rate, limit) = (counts.failure_rate(), settings.threshold_percent);
    if rate < limit {
        return Ok(());
    }
    let alert = Alert {
        headline: format!(
            "The endpoint {endpoint} has an error rate of {rate:.1}% (threshold: {limit:.1}%)."
        ),
        scope_label: "Endpoint".into(),
        scope: endpoint.into(),
        observed: format!("{rate:.1}% of requests"),
        threshold: format!("{limit:.1}%"),
        ..Alert::default()
    };
    let subject = format!("{endpoint} error rate {rate:.1}%");
    let severity = critical_if(rate >= limit * 2.);
    let page = endpoints_page(period.to, 15);
    rule.fire(app, rule.alert(severity, subject, &page, endpoint, alert))
}

pub fn apdex(app: &App, rule: &Rule) -> Result<()> {
    let settings: Settings = rule.settings()?;
    let period = Window::last(settings.lookback_minutes, 15);
    let requests = during(rule, &period);
    let Some(counts) = count(app, &requests, settings.min_requests)? else {
        return Ok(());
    };
    let (score, limit, total) = (counts.apdex(), settings.threshold_apdex, counts.total);
    if score >= limit {
        return Ok(());
    }
    let alert = Alert {
        headline: format!(
            "The Apdex score has dropped to {score:.2} across {total} requests over the last {} (threshold: {limit:.2}).",
            window(period.minutes)
        ),
        observed: format!("{score:.2} across {total} requests"),
        threshold: format!("{limit:.2}"),
        window_mins: period.minutes,
        ..Alert::default()
    };
    let subject = format!("Apdex dropped to {score:.2} (threshold: {limit:.2})");
    let page = endpoints_page(period.to, period.minutes);
    rule.fire(
        app,
        rule.alert(critical_if(score < 0.5), subject, &page, "", alert),
    )
}

pub fn latency(app: &App, rule: &Rule, name: &str, quantile: f64) -> Result<()> {
    let settings: Settings = rule.settings()?;
    let period = Window::last(settings.lookback_minutes, 5);
    let limit = settings.threshold_ms;
    let mut requests = during(rule, &period);
    let endpoint = match settings.endpoint.as_str() {
        "" | "*" => "all endpoints",
        endpoint => {
            requests = requests.to(endpoint);
            endpoint
        }
    };
    let requests = requests.without_streams();
    if count(app, &requests, settings.min_requests)?.is_none() {
        return Ok(());
    }
    let latency = endpoints::percentile(&*app.view(None)?, &requests, quantile)?;
    let Some(latency) = latency.filter(|latency| *latency >= limit) else {
        return Ok(());
    };
    let alert = Alert {
        headline: format!(
            "The {name} latency for {endpoint} has reached {latency:.0}ms over the last {} (threshold: {limit:.0}ms).",
            window(period.minutes)
        ),
        scope_label: "Endpoint".into(),
        scope: endpoint.into(),
        observed: format!("{name} {latency:.0}ms"),
        threshold: format!("{limit:.0}ms"),
        window_mins: period.minutes,
        ..Alert::default()
    };
    let subject = format!("{name} latency {latency:.0}ms on {endpoint}");
    let page = endpoints_page(period.to, period.minutes);
    rule.fire(
        app,
        rule.alert(Severity::Warning, subject, &page, endpoint, alert),
    )
}
