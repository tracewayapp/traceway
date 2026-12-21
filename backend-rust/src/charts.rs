use super::*;
use std::collections::BTreeMap;

fn finite(v: f64) -> f64 {
    if v.is_nan() {
        0.
    } else {
        v.clamp(-f64::MAX, f64::MAX)
    }
}
fn stats(x: &mut [f64]) -> Value {
    x.sort_unstable_by(f64::total_cmp);
    let n = x.len();
    let sum = finite(x.iter().fold(0., |a, b| a + b));
    let percentile = |q: f64| {
        if n == 0 {
            return 0.;
        }
        let h = (n - 1) as f64 * q;
        let lo = h.floor() as usize;
        let frac = h - lo as f64;
        if lo + 1 >= n || frac == 0. {
            return finite(x[lo]);
        }
        if cfg!(any(feature = "pgch", feature = "duckdb")) {
            // ClickHouse's quantile and DuckDB's quantile_cont weigh both neighbours instead of
            // stepping from the lower one.
            return finite(x[lo] * ((lo + 1) as f64 - h) + x[lo + 1] * frac);
        }
        finite(x[lo] + frac * (x[lo + 1] - x[lo]))
    };
    json!({"sum":sum,"min":x.first().copied().unwrap_or_default(),"max":x.last().copied().unwrap_or_default(),"avg":sum/n.max(1)as f64,"p50":percentile(0.5),"p95":percentile(0.95),"p99":percentile(0.99)})
}
fn distribution(x: &mut [f64], target: usize, duration: bool) -> Value {
    let mut result = stats(x);
    let lo = x.first().copied().unwrap_or_default();
    let hi = x.last().copied().unwrap_or_default();
    let integral = !x.is_empty() && x.iter().all(|v| v.fract() == 0.);
    let log = duration && hi >= 20. * lo.max(0.001);
    let (start, width, n) = if x.is_empty() {
        (0., 0., 0)
    } else if log {
        let low = lo.max(0.001).log10();
        [20., 10., 5., 4., 2., 1.]
            .into_iter()
            .map(|m| {
                let start = (low * m).floor() / m;
                (
                    start,
                    1. / m,
                    ((hi.log10() - start) * m + 1e-9).floor() as usize + 1,
                )
            })
            .find(|v| v.2 <= target || v.1 == 1.)
            .unwrap()
    } else if hi == lo {
        (if integral { lo } else { lo - 0.5 }, 1., 1)
    } else if (hi - lo).is_infinite() {
        (lo, hi / target as f64 - lo / target as f64, target)
    } else {
        let raw = (hi - lo) / target as f64;
        let base = 10f64.powf(raw.log10().floor());
        let mut width = [1., 2., 2.5, 5., 10.]
            .into_iter()
            .map(|m| m * base)
            .find(|v| *v > 0. && raw <= *v * (1. + 1e-9))
            .unwrap_or(1.);
        if integral {
            width = width.max(1.)
        }
        let start = (lo / width).floor() * width;
        let n = (((hi - start) / width).floor() as usize).min(1000) + 1;
        (start, width, n)
    };
    let mut bins = vec![0; n];
    for v in x {
        let value = if log { v.max(0.001).log10() } else { *v };
        let idx = (((value - start) / width).floor() as usize).min(n - 1);
        bins[idx] += 1usize;
    }
    let edge = |i: usize| {
        let v = finite(start + i as f64 * width);
        if log { 10f64.powf(v) } else { v }
    };
    result["scale"] = json!(if log { "log" } else { "linear" });
    result["integral"] = json!(integral);
    result["binWidth"] = json!(if log { 0. } else { width });
    result["bins"] = json!(
        bins.iter()
            .enumerate()
            .map(|(i, count)| json!({"start":edge(i),"end":edge(i+1),"count":count}))
            .collect::<Vec<_>>()
    );
    result
}
pub const LIMIT: Duration = Duration::from_secs(30);

pub fn target(req: &Value) -> Result<(&'static str, &str)> {
    let attr = &req["attribute"];
    let column = match attr["scope"].as_str() {
        Some("log") => "log_attributes",
        Some("resource") => "resource_attributes",
        Some("scope") => "scope_attributes",
        _ => return Err(validation("attribute.scope must be resource, scope or log")),
    };
    let key = attr["key"].as_str().unwrap_or_default();
    if key.is_empty() {
        return Err(validation("attribute.key is required"));
    }
    if key.len() > 256 {
        return Err(validation("attribute.key must be at most 256 bytes"));
    }
    Ok((column, key))
}
pub fn query(
    db: &telemetry::Connection,
    c: &Call,
    req: &Value,
    source: &str,
    mut args: Vec<String>,
    (from, to): (DateTime<Utc>, DateTime<Utc>),
    until: Instant,
) -> Result {
    let span = c.path.starts_with("spans/");
    let series = c.path.ends_with("series");
    let (ts, key, column) = if span {
        let key = req["attribute"].as_str().unwrap_or_default();
        if key.len() > 256 || key.contains(['"', '\\']) {
            return Err(validation(
                "Attribute keys cannot contain quotes or backslashes.",
            ));
        }
        ("recorded_at", key, "span_attributes")
    } else {
        let (column, key) = target(req)?;
        ("timestamp", key, column)
    };
    let duration = span && key.is_empty();
    let value = if duration {
        "duration".into()
    } else {
        args.insert(0, format!("$.{}", json!(key)));
        telemetry::json_string(column)
    };
    let step = logs::interval(
        from.timestamp(),
        to.timestamp(),
        req["maxBuckets"].as_i64().unwrap_or_default(),
    );
    let late = || {
        err(
            504,
            "Charting this attribute took too long. Narrow the time range or add a filter.",
        )
    };
    let unread = |e: telemetry::Error| {
        if span {
            spans::unread(e, until)
        } else {
            overdue(e.into(), until, late())
        }
    };
    let mut stmt = db
        .prepare(&format!(
            "SELECT {},{value} FROM {source}",
            telemetry::epoch(ts)
        ))
        .map_err(unread)?;
    let mut rows = stmt
        .query(telemetry::params_from_iter(args))
        .map_err(unread)?;
    let mut groups = BTreeMap::<i64, Vec<f64>>::new();
    let (mut present, mut numeric) = (0usize, 0usize);
    while let Some(row) = rows.next().map_err(unread)? {
        if Instant::now() > until {
            return Err(if span { spans::too_slow() } else { late() });
        }
        let v = if duration {
            row.get::<_, i64>(1)? as f64 / 1e6
        } else {
            let Some(s) = row.get::<_, Option<String>>(1)? else {
                continue;
            };
            present += 1;
            if s.trim() != s {
                continue;
            }
            let Ok(n) = crate::go_json::from_str::<f64>(&s) else {
                continue;
            };
            if !n.is_finite() {
                continue;
            }
            n
        };
        numeric += 1;
        let t = if series {
            row.get::<_, i64>(0)?.div_euclid(step) * step
        } else {
            0
        };
        groups.entry(t).or_default().push(v);
    }
    let mut result = if series {
        let buckets = groups
            .into_iter()
            .map(|(t, mut values)| {
                let mut stat = stats(&mut values);
                stat["start"] = json!(DateTime::from_timestamp(t, 0));
                stat["count"] = json!(values.len());
                crate::go_json::order(
                    &mut stat,
                    &[
                        "start", "count", "sum", "avg", "min", "max", "p50", "p95", "p99",
                    ],
                );
                stat
            })
            .collect::<Vec<_>>();
        json!({"buckets":buckets,"intervalSeconds":step})
    } else {
        let n = req["bins"].as_i64().unwrap_or_default();
        distribution(
            &mut groups.remove(&0).unwrap_or_default(),
            if n == 0 { 40 } else { n.clamp(5, 200) as usize },
            duration,
        )
    };
    result["present"] = json!(if duration { numeric } else { present });
    result["numeric"] = json!(numeric);
    crate::go_json::order(
        &mut result,
        &[
            "intervalSeconds",
            "present",
            "numeric",
            "integral",
            "min",
            "max",
            "avg",
            "sum",
            "p50",
            "p95",
            "p99",
            "scale",
            "binWidth",
        ],
    );
    Ok(result)
}
