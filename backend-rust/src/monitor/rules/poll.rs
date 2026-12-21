use super::*;
use telemetry::params as bind;

/// A percentile of the durations in milliseconds, or None when nothing ran.
fn slowest(
    db: &telemetry::Connection,
    runs: &str,
    args: &[String],
    q: f64,
) -> telemetry::Result<Option<f64>> {
    #[cfg(not(any(feature = "duckdb", feature = "pgch")))]
    return Ok(telemetry::quantiles::<i64>(
        db,
        &format!("SELECT 0 AS k,duration/1e6 AS v FROM {runs}"),
        args,
        &[q],
    )?
    .into_values()
    .next()
    .map(|q| q[0]));
    #[cfg(any(feature = "duckdb", feature = "pgch"))]
    db.query_row(
        &format!("SELECT {} FROM {runs}", groups::quantile("duration/1e6", q)),
        telemetry::params_from_iter(args),
        |r| r.get(0),
    )
}
pub(crate) fn phrase(n: i64) -> String {
    let (n, unit) = if n >= 2880 && n % 1440 == 0 {
        (n / 1440, "day")
    } else if n >= 60 && n % 60 == 0 {
        (n / 60, "hour")
    } else {
        (n, "minute")
    };
    if n == 1 {
        unit.to_string()
    } else {
        format!("{n} {unit}s")
    }
}
fn window_label(n: i64) -> String {
    if n % 1440 == 0 {
        format!("{}d", n / 1440)
    } else if n % 60 == 0 {
        format!("{}h", n / 60)
    } else {
        format!("{n}m")
    }
}
fn slo_alert(app: &App, r: &Rule) -> Result<()> {
    let cfg = &r.cfg;
    let id = number(cfg, "sloId");
    let Some((name,target,days,step,computed,enabled,remaining))=app.read()?.query_row(
        "SELECT name,target_percent,window_days,bucket_minutes,last_bucket_at IS NOT NULL,enabled,budget_remaining FROM slos WHERE project_id=? AND id=?",
        params![r.project,id], |row|Ok((row.get::<_,String>(0)?,row.get::<_,f64>(1)?,row.get::<_,i64>(2)?,row.get::<_,i64>(3)?,row.get::<_,bool>(4)?,row.get::<_,bool>(5)?,row.get::<_,Option<f64>>(6)?))).optional()? else {return Ok(())};
    let mut alert = json!({"ProjectName":r.project_name,"ScopeLabel":"SLO","Scope":name});
    let mut recovered = true;
    let mut critical = false;
    let mut title = format!("SLO {name:?} recovered");
    let detail = if !enabled {
        "The SLO was disabled.".to_string()
    } else if !computed {
        return Ok(());
    } else if r.kind == "slo_burn_rate" {
        let seconds = step * 60;
        let end = DateTime::<Utc>::from_timestamp(
            Utc::now().timestamp().div_euclid(seconds) * seconds,
            0,
        )
        .ok_or_else(invalid)?;
        let ratio = |minutes: i64| -> Result<(f64, i64)> {
            let minutes = (minutes + step - 1) / step * step;
            let result = slo::compute::series(
                app,
                &r.project,
                id,
                &json!({"fromDate":end-Delta::minutes(minutes),"toDate":end,"intervalMinutes":minutes}),
            )?;
            let (mut good, mut total) = (0., 0.);
            for row in array(&result, "buckets") {
                good += value(row, "good");
                total += value(row, "total");
            }
            Ok((
                if total == 0. {
                    0.
                } else {
                    (1. - good / total) / (1. - target / 100.)
                },
                minutes,
            ))
        };
        let (long, minutes) = ratio(positive(cfg, "longWindowMinutes", 60))?;
        let (short, short_minutes) = ratio(positive(cfg, "shortWindowMinutes", 5))?;
        let (a, b) = (window_label(minutes), window_label(short_minutes));
        let limit = value(cfg, "burnRateThreshold");
        let rates = format!(
            "{long:.1}x over the last {a} and {short:.1}x over the last {b} (threshold {limit:.1}x)."
        );
        if long.min(short) >= limit {
            recovered = false;
            critical = long >= limit * 2.;
            title = format!("SLO {name:?} burn rate {long:.1}x");
            alert["WindowMins"] = json!(minutes);
            alert["Observed"] = json!(format!("{long:.1}x over {a}, {short:.1}x over {b}"));
            alert["Threshold"] = json!(format!("{limit:.1}x"));
            format!("The SLO {name:?} is burning its error budget at {rates}")
        } else {
            format!("The burn rate is back to {rates}")
        }
    } else if let Some(remaining) = remaining {
        let consumed = 100. - remaining;
        let limit = value(cfg, "consumedPercent");
        if consumed >= limit {
            recovered = false;
            critical = consumed >= 100.;
            alert["WindowMins"] = json!(days * 1440);
            alert["Observed"] = json!(format!("{consumed:.1}% consumed"));
            alert["Threshold"] = json!(format!("{limit:.0}%"));
            if critical {
                title = format!("SLO {name:?} error budget exhausted");
                format!(
                    "The SLO {name:?} has exhausted its {days}-day error budget: {consumed:.0}% consumed against a threshold of {limit:.0}%."
                )
            } else {
                title = format!("SLO {name:?} budget {consumed:.0}% consumed");
                format!(
                    "The SLO {name:?} has consumed {consumed:.1}% of its {days}-day error budget (threshold {limit:.0}%)."
                )
            }
        } else {
            format!(
                "{consumed:.1}% of the {days}-day error budget is consumed, below the {limit:.0}% line again."
            )
        }
    } else {
        format!("The SLO has no data in its {days}-day window.")
    };
    let mut msg = r.message(
        title,
        &format!("/slos/{id}"),
        &format!("slo:{id}"),
        critical,
    );
    let headline = if recovered {
        msg["Recovered"] = json!(true);
        format!("The SLO {name:?} recovered. {detail}")
    } else {
        detail
    };
    msg["Body"] = json!(headline);
    alert["Headline"] = json!(headline);
    msg["Email"]["Alert"] = alert;
    r.fire(app, msg)
}
/// Go's t.Add(-time.Duration(minutes) * time.Minute): the product wraps around in int64
/// nanoseconds, so an absurd window is some other window within 292 years, never an error.
pub(crate) fn ago(t: DateTime<Utc>, minutes: i64) -> DateTime<Utc> {
    t + Delta::nanoseconds(minutes.wrapping_neg().wrapping_mul(60_000_000_000))
}
// The endpoints page over the evaluated window, plus a minute for rows still being written.
fn endpoints_url(now: DateTime<Utc>, minutes: i64) -> String {
    let minutes = if minutes <= 0 { 15 } else { minutes };
    let at = |t: DateTime<Utc>| t.to_rfc3339_opts(SecondsFormat::Secs, true);
    format!(
        "/endpoints?from={}&to={}",
        at(ago(now, minutes)),
        at(now + Delta::minutes(1))
    )
}
fn grade(critical: bool) -> &'static str {
    if critical { "critical" } else { "warning" }
}
pub(super) fn evaluate(app: &App, r: &Rule) -> Result<()> {
    let cfg = &r.cfg;
    let kind = r.kind.as_str();
    let default = match kind {
        "apdex_drop" | "throughput_drop" => 15,
        "endpoint_error_rate" => 10,
        "error_count_threshold" | "task_failure_rate" => 60,
        "task_duration_threshold" => 30,
        "metric_release_regression" => 180,
        _ => 5,
    };
    let lookback = positive(cfg, "lookbackMinutes", default);
    let now = Utc::now();
    let from = ago(now, lookback);
    let p = &r.project;
    let window = |n| Ok::<_, Error>(ago(now, n));
    let span = phrase(lookback);
    let endpoint = text(cfg, "endpoint");
    let task = text(cfg, "taskName");
    let threshold = value(cfg, "thresholdPercent");
    let ms = value(cfg, "thresholdMs");
    let count = |table: &str, a: DateTime<Utc>, b: DateTime<Utc>, filter: &str| -> Result<i64> {
        Ok(app.view(None)?.query_row(&format!("SELECT count(*) FROM {table} WHERE project_id=? AND recorded_at BETWEEN ? AND ? {filter}"),bind![p,stamp(a),stamp(b)],|r|r.get(0))?)
    };
    let message = match kind {
        "metric_threshold" | "metric_release_regression" => {
            return metric::evaluate(app, r, from, now);
        }
        "slo_burn_rate" | "slo_budget_consumed" => return slo_alert(app, r),
        "error_count_threshold" => {
            let n = count("exceptions_v2", from, now, "AND is_message=false")?;
            let limit = number(cfg, "thresholdCount");
            if n < limit {
                return Ok(());
            }
            r.alert(
                format!("{n} errors in last {span}"),
                format!("There have been {n} errors in the last {span} (threshold: {limit})."),
                grade(n >= limit.saturating_mul(5)),
                "/issues?preset=60m",
                "",
                json!({"Observed":format!("{n} errors"),"Threshold":format!("{limit} errors"),"WindowMins":lookback}),
            )
        }
        "no_data" => {
            let silence = positive(cfg, "silenceMinutes", 10);
            let data = text(cfg, "dataType");
            let mut selected = false;
            for (key, table) in [
                ("endpoints", "endpoints_v2"),
                ("tasks", "tasks_v2"),
                ("exceptions", "exceptions_v2"),
                ("metrics", "metric_points"),
            ] {
                if data == key || data == "any" {
                    selected = true;
                    if count(table, window(silence)?, now, "")? > 0 {
                        return Ok(());
                    }
                }
            }
            if !selected {
                return Ok(());
            }
            r.alert(
                format!("No {data} data for {silence} minutes"),
                format!(
                    "No {data} data has been received for the last {}.",
                    phrase(silence)
                ),
                "critical",
                "/",
                data,
                json!({"ScopeLabel":"Signal","Scope":data,"Observed":format!("silent for {silence} minutes")}),
            )
        }
        "throughput_drop" => {
            let baseline = positive(cfg, "baselineWindowMinutes", 60);
            let n = count("endpoints_v2", from, now, "")?;
            let prior = count("endpoints_v2", ago(from, baseline), from, "")?;
            let expected = prior as f64 * lookback as f64 / baseline as f64;
            let drop = (1. - n as f64 / expected) * 100.;
            if prior == 0 || drop < value(cfg, "dropPercent") {
                return Ok(());
            }
            r.alert(
                format!("Throughput dropped {drop:.0}% vs baseline"),
                format!(
                    "Request throughput has dropped by {drop:.0}%: {n} requests in the last {span} vs an expected {expected:.0} based on the baseline window."
                ),
                grade(drop >= 80.),
                &endpoints_url(now, lookback),
                "",
                json!({"Observed":format!("{n} requests"),"Threshold":format!("{expected:.0} expected"),"WindowMins":lookback}),
            )
        }
        "task_duration_threshold" | "task_failure_rate" => {
            let mut runs = "tasks_v2 WHERE project_id=? AND recorded_at BETWEEN ? AND ?".to_owned();
            let mut args = vec![p.clone(), stamp(from), stamp(now)];
            let name = if matches!(task, "" | "*") {
                "all tasks"
            } else {
                runs += " AND task_name=?";
                args.push(task.into());
                task
            };
            let db = app.view(None)?;
            if kind == "task_duration_threshold" {
                let Some(p95) = slowest(&db, &runs, &args, 0.95)?.filter(|p95| *p95 >= ms) else {
                    return Ok(());
                };
                r.alert(
                    format!("Task {name} P95 {p95:.0}ms exceeds {ms:.0}ms"),
                    format!(
                        "The task {name} P95 duration is {p95:.0}ms over the last {span} (threshold: {ms:.0}ms)."
                    ),
                    "warning",
                    "/tasks?preset=60m",
                    name,
                    json!({"ScopeLabel":"Task","Scope":name,"Observed":format!("P95 {p95:.0}ms"),"Threshold":format!("{ms:.0}ms"),"WindowMins":lookback}),
                )
            } else {
                let total: i64 = db.query_row(
                    &format!("SELECT count(*) FROM {runs}"),
                    telemetry::params_from_iter(&args),
                    |r| r.get(0),
                )?;
                if total < positive(cfg, "minExecutions", 5) {
                    return Ok(());
                }
                let window = [p.clone(), stamp(from), stamp(now)];
                let failed: i64 = db.query_row(
                    &format!("SELECT count(*) FROM (SELECT DISTINCT trace_id,span_id FROM exceptions_v2 WHERE project_id=? AND trace_type='task' AND recorded_at BETWEEN ? AND ? AND (trace_id,span_id) IN (SELECT trace_id,span_id FROM {runs})) AS x"),
                    telemetry::params_from_iter(window.iter().chain(&args)),
                    |r| r.get(0),
                )?;
                let rate = 100. * failed as f64 / total as f64;
                if rate < threshold {
                    return Ok(());
                }
                r.alert(
                    format!("Task {name} failure rate {rate:.1}% exceeds {threshold:.1}%"),
                    format!(
                        "The task {name} failed {failed} of {total} executions ({rate:.1}%) over the last {span} (threshold: {threshold:.1}%)."
                    ),
                    grade(rate >= 2. * threshold),
                    "/tasks?preset=60m",
                    name,
                    json!({"ScopeLabel":"Task","Scope":name,"Observed":format!("{failed} of {total} failed ({rate:.1}%)"),"Threshold":format!("{threshold:.1}%"),"WindowMins":lookback}),
                )
            }
        }
        k if k.starts_with("impact_score_") => return impact(app, r, now),
        "error_rate_threshold"
        | "endpoint_error_rate"
        | "apdex_drop"
        | "endpoint_p95_threshold"
        | "endpoint_p99_threshold" => {
            let db = app.view(None)?;
            let mut requests =
                "endpoints_v2 WHERE project_id=? AND recorded_at BETWEEN ? AND ?".to_owned();
            let mut args = vec![p.clone(), stamp(from), stamp(now)];
            let everywhere = kind != "endpoint_error_rate" && matches!(endpoint, "" | "*");
            if kind.starts_with("endpoint_") && !everywhere {
                requests += " AND endpoint=?";
                args.push(endpoint.into());
            }
            if kind.starts_with("endpoint_p") {
                requests += " AND is_stream=false";
            }
            let tally = |test: &str| format!("coalesce({},0)", groups::tally(test));
            let (total, failed, satisfied, tolerated): (i64, i64, i64, i64) = db.query_row(
                &format!(
                    "SELECT count(*),{},{},{} FROM {requests}",
                    tally("status_code>=500"),
                    tally("status_code<500 AND duration<=750000000"),
                    tally("status_code<500 AND duration>750000000 AND duration<=1500000000")
                ),
                telemetry::params_from_iter(&args),
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )?;
            if total == 0 || total < number(cfg, "minRequests") {
                return Ok(());
            }
            let rate = 100. * failed as f64 / total as f64;
            match kind {
                "apdex_drop" => {
                    let score = (satisfied as f64 + tolerated as f64 / 2.) / total as f64;
                    let limit = value(cfg, "thresholdApdex");
                    if score >= limit {
                        return Ok(());
                    }
                    r.alert(
                        format!("Apdex dropped to {score:.2} (threshold: {limit:.2})"),
                        format!(
                            "The Apdex score has dropped to {score:.2} across {total} requests over the last {span} (threshold: {limit:.2})."
                        ),
                        grade(score < 0.5),
                        &endpoints_url(now, lookback),
                        "",
                        json!({"Observed":format!("{score:.2} across {total} requests"),"Threshold":format!("{limit:.2}"),"WindowMins":lookback}),
                    )
                }
                "endpoint_p95_threshold" | "endpoint_p99_threshold" => {
                    let pct = if kind == "endpoint_p95_threshold" {
                        "P95"
                    } else {
                        "P99"
                    };
                    let q = if pct == "P95" { 0.95 } else { 0.99 };
                    let latency = slowest(&db, &requests, &args, q)?;
                    let Some(latency) = latency.filter(|latency| *latency >= ms) else {
                        return Ok(());
                    };
                    let name = if everywhere { "all endpoints" } else { endpoint };
                    r.alert(
                        format!("{pct} latency {latency:.0}ms on {name}"),
                        format!(
                            "The {pct} latency for {name} has reached {latency:.0}ms over the last {span} (threshold: {ms:.0}ms)."
                        ),
                        "warning",
                        &endpoints_url(now, lookback),
                        name,
                        json!({"ScopeLabel":"Endpoint","Scope":name,"Observed":format!("{pct} {latency:.0}ms"),"Threshold":format!("{ms:.0}ms"),"WindowMins":lookback}),
                    )
                }
                _ if rate < threshold => return Ok(()),
                "endpoint_error_rate" => r.alert(
                    format!("{endpoint} error rate {rate:.1}%"),
                    format!(
                        "The endpoint {endpoint} has an error rate of {rate:.1}% (threshold: {threshold:.1}%)."
                    ),
                    grade(rate >= threshold * 2.),
                    &endpoints_url(now, 0),
                    endpoint,
                    json!({"ScopeLabel":"Endpoint","Scope":endpoint,"Observed":format!("{rate:.1}% of requests"),"Threshold":format!("{threshold:.1}%")}),
                ),
                _ => r.alert(
                    format!("Error rate {rate:.1}% exceeds {threshold:.1}%"),
                    format!(
                        "The error rate has reached {rate:.1}% over the last {span} (threshold: {threshold:.1}%)."
                    ),
                    grade(rate >= threshold * 2.),
                    "/issues?preset=60m",
                    "",
                    json!({"Observed":format!("{rate:.1}% of requests"),"Threshold":format!("{threshold:.1}%"),"WindowMins":lookback}),
                ),
            }
        }
        _ => return Ok(()),
    };
    r.fire(app, message)
}

type Impacts = Vec<(String, usize, f64, String)>;
type ImpactCache = HashMap<(String, usize), (Instant, Impacts)>;
static IMPACT_CACHE: std::sync::LazyLock<std::sync::Mutex<ImpactCache>> =
    std::sync::LazyLock::new(Default::default);

// The three impact levels of a project share one 24 hour read for 30 seconds.
fn impacts(app: &App, project: &str, minimum: usize, now: DateTime<Utc>) -> Result<Impacts> {
    let key = (project.to_owned(), minimum);
    if let Some((at, cached)) = IMPACT_CACHE.guard().get(&key)
        && at.elapsed() < Duration::from_secs(30)
    {
        return Ok(cached.clone());
    }
    let fresh = groups::impacts(app, project, now - Delta::hours(24), now)?
        .into_iter()
        .filter(|(_, n, score, _)| *n >= minimum && *score >= 0.25)
        .collect::<Impacts>();
    let mut cache = IMPACT_CACHE.guard();
    cache.retain(|_, (at, _)| at.elapsed() < Duration::from_secs(300));
    cache.insert(key, (Instant::now(), fresh.clone()));
    Ok(fresh)
}

// Impact rules alert on an endpoint entering the level over the last 24 hours; the first pass only learns the set.
fn impact(app: &App, r: &Rule, now: DateTime<Utc>) -> Result<()> {
    let level = &r.kind[13..];
    let (cutoff, severity) = match level {
        "critical" => (0.75, "critical"),
        "high" => (0.50, "warning"),
        _ => (0.25, "info"),
    };
    let minimum = positive(&r.cfg, "minRequests", 50) as usize;
    let current = impacts(app, &r.project, minimum, now)?
        .into_iter()
        .filter(|(_, _, score, _)| *score >= cutoff)
        .collect::<Vec<_>>();
    let names = current.iter().map(|(name, ..)| name.clone()).collect();
    let Some(previous) = IMPACT.guard().insert(r.id, names) else {
        return Ok(());
    };
    for (name, _, score, reason) in current {
        if previous.contains(&name) {
            continue;
        }
        let headline = if level == "critical" {
            format!(
                "The endpoint {name} has become critical (impact score: {score:.2}). Reason: {reason}"
            )
        } else {
            format!(
                "The endpoint {name} has become {level} impact (impact score: {score:.2}). Reason: {reason}"
            )
        };
        r.fire(
            app,
            r.alert(
                format!("Endpoint {name} impact became {level}"),
                headline,
                severity,
                &endpoints_url(now, 0),
                &name,
                json!({"ScopeLabel":"Endpoint","Scope":name,"Observed":format!("impact score {score:.2}"),"Threshold":reason}),
            ),
        )?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn windows_read_like_go() {
        assert_eq!(phrase(5), "5 minutes");
        assert_eq!(phrase(60), "hour");
        assert_eq!(phrase(1440), "24 hours");
        assert_eq!(phrase(2880), "2 days");
        assert_eq!(phrase(30), "30 minutes");
        let at = DateTime::parse_from_rfc3339("2026-01-02T03:04:05Z")
            .unwrap()
            .to_utc();
        assert_eq!(
            endpoints_url(at, 0),
            "/endpoints?from=2026-01-02T02:49:05Z&to=2026-01-02T03:05:05Z"
        );
    }
}
