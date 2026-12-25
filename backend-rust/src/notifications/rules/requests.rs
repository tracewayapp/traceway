//! Rules about HTTP requests: how many fail, and how long they take.

use serde::Deserialize;

use super::{Window, critical_if, endpoints_page};
use crate::{
    app::App,
    controllers::groups,
    db::telemetry::{self, params_from_iter},
    error::Result,
    models::{
        message::{Alert, Severity, window},
        notification_rule::Rule,
    },
    time::stamp,
};

/// What an Apdex score is satisfied with, in nanoseconds. It tolerates twice that.
const SATISFIED: i64 = 750_000_000;

/// A percentile of the durations in `rows` in milliseconds, or `None` without any.
pub fn percentile(
    db: &telemetry::Connection,
    rows: &str,
    values: &[String],
    quantile: f64,
) -> Result<Option<f64>> {
    #[cfg(not(any(feature = "duckdb", feature = "pgch")))]
    return Ok(telemetry::quantiles::<i64>(
        db,
        &format!("SELECT 0 AS k,duration/1e6 AS v FROM {rows}"),
        values,
        &[quantile],
    )?
    .into_values()
    .next()
    .map(|quantiles| quantiles[0]));
    #[cfg(any(feature = "duckdb", feature = "pgch"))]
    Ok(db.query_row(
        &format!(
            "SELECT {} FROM {rows}",
            groups::quantile("duration/1e6", quantile)
        ),
        params_from_iter(values),
        |row| row.get(0),
    )?)
}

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

/// Requests of a project, or of one endpoint.
struct Requests {
    rows: String,
    values: Vec<String>,
}

#[derive(Debug, Default)]
struct Counts {
    total: i64,
    failed: i64,
    satisfied: i64,
    tolerated: i64,
}

impl Counts {
    fn failure_rate(&self) -> f64 {
        100. * self.failed as f64 / self.total as f64
    }

    fn apdex(&self) -> f64 {
        (self.satisfied as f64 + self.tolerated as f64 / 2.) / self.total as f64
    }
}

impl Requests {
    fn during(rule: &Rule, period: &Window) -> Self {
        Self {
            rows: "endpoints_v2 WHERE project_id=? AND recorded_at BETWEEN ? AND ?".into(),
            values: vec![rule.project.clone(), stamp(period.from), stamp(period.to)],
        }
    }

    fn to(mut self, endpoint: &str) -> Self {
        self.rows += " AND endpoint=?";
        self.values.push(endpoint.into());
        self
    }

    /// `None` when there are too few to judge.
    fn count(&self, app: &App, least: i64) -> Result<Option<Counts>> {
        let tally = |test: &str| format!("coalesce({},0)", groups::tally(test));
        let counts = app.view(None)?.query_row(
            &format!(
                "SELECT count(*),{},{},{} FROM {}",
                tally("status_code>=500"),
                tally(&format!("status_code<500 AND duration<={SATISFIED}")),
                tally(&format!(
                    "status_code<500 AND duration>{SATISFIED} AND duration<={}",
                    SATISFIED * 2
                )),
                self.rows
            ),
            params_from_iter(&self.values),
            |row| {
                Ok(Counts {
                    total: row.get(0)?,
                    failed: row.get(1)?,
                    satisfied: row.get(2)?,
                    tolerated: row.get(3)?,
                })
            },
        )?;
        Ok((counts.total >= least.max(1)).then_some(counts))
    }
}

pub fn error_rate(app: &App, rule: &Rule) -> Result<()> {
    let settings: Settings = rule.settings()?;
    let period = Window::last(settings.lookback_minutes, 5);
    let requests = Requests::during(rule, &period);
    let Some(counts) = requests.count(app, settings.min_requests)? else {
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
    let requests = Requests::during(rule, &period).to(endpoint);
    let Some(counts) = requests.count(app, settings.min_requests)? else {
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
    let requests = Requests::during(rule, &period);
    let Some(counts) = requests.count(app, settings.min_requests)? else {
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
    let mut requests = Requests::during(rule, &period);
    let endpoint = match settings.endpoint.as_str() {
        "" | "*" => "all endpoints",
        endpoint => {
            requests = requests.to(endpoint);
            endpoint
        }
    };
    // A stream stays open for as long as somebody listens.
    requests.rows += " AND is_stream=false";
    if requests.count(app, settings.min_requests)?.is_none() {
        return Ok(());
    }
    let Requests { rows, values } = requests;
    let latency = percentile(&*app.view(None)?, &rows, &values, quantile)?;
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
