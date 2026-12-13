use super::*;
use telemetry::params as bind;

pub(super) fn percentile(values: &mut [f64], q: f64) -> f64 {
    if values.is_empty() {
        return f64::NAN;
    }
    values.sort_by(f64::total_cmp);
    let at = (values.len() - 1) as f64 * q;
    let left = values[at as usize];
    left + (values[at.ceil() as usize] - left) * at.fract()
}
pub(super) fn phrase(n: i64) -> String {
    let (n, unit) = if n >= 2880 && n % 1440 == 0 {
        (n / 1440, "day")
    } else if n % 60 == 0 {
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
    let Some((name,target,days,step,computed,enabled,remaining))=app.db()?.query_row(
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
    let from = now
        .checked_sub_signed(Delta::try_minutes(lookback).ok_or_else(invalid)?)
        .ok_or_else(invalid)?;
    let p = &r.project;
    let window = |n| {
        now.checked_sub_signed(Delta::try_minutes(n).ok_or_else(invalid)?)
            .ok_or_else(invalid)
    };
    let endpoint = text(cfg, "endpoint");
    let task = text(cfg, "taskName");
    let threshold = value(cfg, "thresholdPercent");
    let ms = value(cfg, "thresholdMs");
    let count = |table: &str, a: DateTime<Utc>, b: DateTime<Utc>, filter: &str| -> Result<i64> {
        Ok(app.store()?.query_row(&format!("SELECT count(*) FROM {table} WHERE project_id=? AND recorded_at BETWEEN ? AND ? {filter}"),bind![p,stamp(a),stamp(b)],|r|r.get(0))?)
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
            r.message(
                format!("{n} errors in last {}", phrase(lookback)),
                "/issues?preset=60m",
                "",
                n >= limit.saturating_mul(5),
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
            r.message(
                format!("No {data} data for {silence} minutes"),
                "/",
                data,
                true,
            )
        }
        "throughput_drop" => {
            let baseline = positive(cfg, "baselineWindowMinutes", 60);
            let n = count("endpoints_v2", from, now, "")?;
            let prior = count(
                "endpoints_v2",
                window(lookback.saturating_add(baseline))?,
                from,
                "",
            )?;
            let expected = prior as f64 * lookback as f64 / baseline as f64;
            let drop = (1. - n as f64 / expected) * 100.;
            if prior == 0 || drop < value(cfg, "dropPercent") {
                return Ok(());
            }
            r.message(
                format!("Throughput dropped {drop:.0}% vs baseline"),
                "/endpoints",
                "",
                drop >= 80.,
            )
        }
        "task_duration_threshold" | "task_failure_rate" => {
            let mut timings = vec![];
            let mut runs = BTreeSet::new();
            let db = app.store()?;
            let mut stmt=db.prepare("SELECT task_name,duration,trace_id,span_id FROM tasks_v2 WHERE project_id=? AND recorded_at BETWEEN ? AND ?")?;
            let mut rows = stmt.query(bind![p, stamp(from), stamp(now)])?;
            while let Some(row) = rows.next()? {
                if matches!(task, "" | "*") || task == row.get::<_, String>(0)? {
                    timings.push(row.get::<_, i64>(1)? as f64 / 1e6);
                    runs.insert((row.get::<_, String>(2)?, row.get::<_, String>(3)?));
                }
            }
            let name = if task.is_empty() { "*" } else { task };
            if kind == "task_duration_threshold" {
                let p95 = percentile(&mut timings, 0.95);
                if timings.is_empty() || p95 < ms {
                    return Ok(());
                }
                r.message(
                    format!("Task {name} P95 {p95:.0}ms exceeds {ms:.0}ms"),
                    "/tasks?preset=60m",
                    name,
                    false,
                )
            } else {
                if timings.len() < positive(cfg, "minExecutions", 5) as usize {
                    return Ok(());
                }
                let mut stmt=db.prepare("SELECT DISTINCT trace_id,span_id FROM exceptions_v2 WHERE project_id=? AND trace_type='task' AND recorded_at BETWEEN ? AND ?")?;
                let mut rows = stmt.query(bind![p, stamp(from), stamp(now)])?;
                let mut failed = 0;
                while let Some(row) = rows.next()? {
                    if runs.contains(&(row.get(0)?, row.get(1)?)) {
                        failed += 1;
                    }
                }
                let rate = 100. * failed as f64 / timings.len() as f64;
                if rate < threshold {
                    return Ok(());
                }
                r.message(
                    format!("Task {name} failure rate {rate:.1}% exceeds {threshold:.1}%"),
                    "/tasks?preset=60m",
                    name,
                    rate >= 2. * threshold,
                )
            }
        }
        k if k.starts_with("impact_score_") => {
            let level = &k[13..];
            let cutoff = match level {
                "critical" => 0.75,
                "high" => 0.50,
                _ => 0.25,
            };
            let body = json!({"fromDate":window(60)?,"toDate":now,"orderBy":"impact","pagination":{"page":1,"pageSize":100}});
            let result =
                groups::grouped(app, false, &serde_json::to_vec(&body).map_err(internal)?, p)?;
            for item in array(&result, "data") {
                if value(item, "impact") >= cutoff
                    && number(item, "count") >= positive(cfg, "minRequests", 50)
                {
                    let name = text(item, "endpoint");
                    r.fire(
                        app,
                        r.message(
                            format!("Endpoint {name} impact became {level}"),
                            "/endpoints",
                            name,
                            level == "critical",
                        ),
                    )?;
                }
            }
            return Ok(());
        }
        "error_rate_threshold"
        | "endpoint_error_rate"
        | "apdex_drop"
        | "endpoint_p95_threshold"
        | "endpoint_p99_threshold" => {
            let db = app.store()?;
            let mut stmt=db.prepare("SELECT endpoint,status_code,duration,is_stream FROM endpoints_v2 WHERE project_id=? AND recorded_at BETWEEN ? AND ?")?;
            let mut rows = stmt.query(bind![p, stamp(from), stamp(now)])?;
            let mut durations = vec![];
            let mut score = 0.;
            let mut failed = 0;
            while let Some(row) = rows.next()? {
                if kind.starts_with("endpoint_")
                    && !matches!(endpoint, "" | "*")
                    && endpoint != row.get::<_, String>(0)?
                {
                    continue;
                }
                if kind.starts_with("endpoint_p") && row.get::<_, bool>(3)? {
                    continue;
                }
                let ms = row.get::<_, i64>(2)? as f64 / 1e6;
                durations.push(ms);
                if row.get::<_, i64>(1)? >= 500 {
                    failed += 1
                } else if ms <= 750. {
                    score += 1.
                } else if ms <= 1500. {
                    score += 0.5
                }
            }
            if durations.is_empty() || (durations.len() as i64) < number(cfg, "minRequests") {
                return Ok(());
            }
            let total = durations.len() as f64;
            let rate = 100. * failed as f64 / total;
            match kind {
                "apdex_drop" => {
                    let score = score / total;
                    let limit = value(cfg, "thresholdApdex");
                    if score >= limit {
                        return Ok(());
                    }
                    r.message(
                        format!("Apdex dropped to {score:.2} (threshold: {limit:.2})"),
                        "/endpoints",
                        "",
                        score < 0.5,
                    )
                }
                "endpoint_p95_threshold" | "endpoint_p99_threshold" => {
                    let pct = if kind == "endpoint_p95_threshold" {
                        95
                    } else {
                        99
                    };
                    let latency = percentile(&mut durations, pct as f64 / 100.);
                    if latency < ms {
                        return Ok(());
                    }
                    let name = if endpoint.is_empty() { "*" } else { endpoint };
                    r.message(
                        format!("P{pct} latency {latency:.0}ms on {name}"),
                        "/endpoints",
                        name,
                        false,
                    )
                }
                _ if rate < threshold => return Ok(()),
                "endpoint_error_rate" => r.message(
                    format!("{endpoint} error rate {rate:.1}%"),
                    "/endpoints",
                    endpoint,
                    rate >= threshold * 2.,
                ),
                _ => r.message(
                    format!("Error rate {rate:.1}% exceeds {threshold:.1}%"),
                    "/issues?preset=60m",
                    "",
                    rate >= threshold * 2.,
                ),
            }
        }
        _ => return Ok(()),
    };
    r.fire(app, message)
}
