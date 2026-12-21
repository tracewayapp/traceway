use super::*;
use metrics::histogram::{self, Histogram};

pub fn validate(kind: &str, cfg: &Value) -> Result<()> {
    let agg = text(cfg, "aggregation");
    let percentile = matches!(agg, "p50" | "p75" | "p90" | "p95" | "p99");
    let groups = array(cfg, "groupBy");
    let key = |k: &'_ Value| k.as_str().unwrap_or_default().to_owned();
    if kind == "metric_release_regression" {
        if text(cfg, "metricName").trim().is_empty() {
            return Err(validation("Choose the metric to compare between releases."));
        }
        if !(percentile || matches!(agg, "" | "avg")) {
            return Err(validation(
                "A release comparison uses a percentile or the average.",
            ));
        }
        if !(0.0..=1000.).contains(&value(cfg, "thresholdPercent")) {
            return Err(validation(
                "The allowed regression must be between 0 and 1000 percent.",
            ));
        }
        if groups.len() > 2 {
            return Err(validation(
                "A release comparison can be split by at most 2 dimensions.",
            ));
        }
        if groups
            .iter()
            .map(key)
            .any(|k| k.trim().is_empty() || k == "service.version")
        {
            return Err(validation(
                "Split a release comparison by a dimension other than the release.",
            ));
        }
        return Ok(());
    }
    if !(percentile
        || matches!(
            agg,
            "" | "avg" | "max" | "min" | "sum" | "count" | "last" | "good_ratio"
        ))
    {
        return Err(validation(&format!("Unknown aggregation {agg:?}.")));
    }
    if let Some(tags) = cfg["tags"].as_object() {
        if tags.len() > 20 {
            return Err(validation("A metric rule can filter on at most 20 tags."));
        }
        if tags
            .iter()
            .any(|(k, v)| k.trim().is_empty() || v.as_str().is_none_or(|s| s.trim().is_empty()))
        {
            return Err(validation("Every tag filter needs a key and a value."));
        }
    }
    if groups.len() > 5 {
        return Err(validation("A metric rule can group by at most 5 tags."));
    }
    let mut keys = BTreeSet::new();
    for k in groups.iter().map(key) {
        if k.trim().is_empty() {
            return Err(validation("Group by tag keys cannot be empty."));
        }
        if keys.contains(&k) {
            return Err(validation(&format!(
                "The tag {k:?} is listed twice in group by."
            )));
        }
        keys.insert(k);
    }
    Ok(())
}
#[derive(Default)]
struct Samples {
    points: Vec<f64>,
    hist: Histogram,
    last: i64,
}
impl Samples {
    fn aggregate(&mut self, agg: &str, min: usize, good: f64) -> Option<f64> {
        let q = || {
            agg.strip_prefix('p')
                .and_then(|v| v.parse::<f64>().ok())
                .map(|n| n / 100.)
        };
        let h = &self.hist;
        if h.count > 0. {
            if h.count < min as f64 {
                return None;
            }
            return Some(match agg {
                "count" => h.count,
                "sum" => h.total,
                "min" => h.min,
                "max" => h.max,
                "avg" | "" => h.total / h.count,
                "good_ratio" if good > 0. => h.ratio(good),
                _ => h.percentile(q()?),
            });
        }
        let v = &mut self.points;
        if v.len() < min || v.is_empty() {
            return None;
        }
        Some(match agg {
            "count" => v.len() as f64,
            "sum" => v.iter().sum(),
            "avg" | "" => v.iter().sum::<f64>() / v.len() as f64,
            "last" => *v.last()?,
            "min" => v.iter().copied().reduce(f64::min)?,
            "max" => v.iter().copied().reduce(f64::max)?,
            _ => poll::percentile(v, q()?),
        })
    }
}
fn breach(op: &str, v: f64, t: f64) -> bool {
    match op {
        "gt" => v > t,
        "gte" => v >= t,
        "lt" => v < t,
        "lte" => v <= t,
        "eq" => v == t,
        _ => false,
    }
}
pub fn evaluate(app: &App, r: &Rule, from: DateTime<Utc>, to: DateTime<Utc>) -> Result<()> {
    let cfg = &r.cfg;
    let name = text(cfg, "metricName");
    let keys = array(cfg, "groupBy");
    let release = r.kind == "metric_release_regression";
    let agg = match text(cfg, "aggregation") {
        "" if release => "p75",
        "" => "avg",
        a => a,
    };
    let op = text(cfg, "operator");
    let threshold = value(cfg, "thresholdValue");
    let min = positive(cfg, "minCount", if release { 100 } else { 1 }) as usize;
    let mut data = BTreeMap::<String, BTreeMap<String, Samples>>::new();
    let mut scanned = 0;
    let mut truncated = false;
    let db = app.store()?;
    for hist in [true, false] {
        if !hist && (release || !data.is_empty()) {
            break;
        }
        if hist && agg == "last" {
            continue;
        }
        let bucket = if cfg!(feature = "pgch") {
            "toJSONString(mapFromArrays(tupleElement(buckets,1),tupleElement(buckets,2)))"
        } else {
            "buckets"
        };
        let fields = if hist {
            format!(
                "{},cnt,total,min_val,max_val,zero_cnt,{bucket} FROM metric_histograms",
                histogram::dimensions()
            )
        } else {
            "tags,value FROM metric_points".to_owned()
        };
        let mut stmt=db.prepare(&format!("SELECT {},{fields} WHERE project_id=? AND name=? AND recorded_at BETWEEN ? AND ? ORDER BY recorded_at",telemetry::epoch("recorded_at")))?;
        let start = if release { to - Delta::days(7) } else { from };
        let mut rows = stmt.query(telemetry::params![r.project, name, stamp(start), stamp(to)])?;
        while let Some(row) = rows.next()? {
            let tags: Value = row.get::<_, crate::go_json::Column>(1)?.0;
            if cfg["tags"]
                .as_object()
                .is_some_and(|o| o.iter().any(|(k, v)| tags[k] != *v))
            {
                continue;
            }
            let labels = keys
                .iter()
                .filter_map(Value::as_str)
                .map(|key| {
                    let v = text(&tags, key);
                    format!("{key}={}", if v.is_empty() { "(empty)" } else { v })
                })
                .collect::<Vec<_>>();
            let label = if labels.is_empty() {
                name.to_owned()
            } else {
                format!("{name}{{{}}}", labels.join(", "))
            };
            let version = if release { text(&tags, "release") } else { "" };
            if release && version.is_empty() {
                continue;
            }
            if !data.get(&label).is_some_and(|m| m.contains_key(version)) {
                if scanned >= 5000 {
                    truncated = true;
                    if release
                        || data
                            .last_key_value()
                            .is_some_and(|(last, _)| last <= &label)
                    {
                        continue;
                    }
                    data.pop_last();
                }
                scanned += 1;
            }
            let series = data
                .entry(label)
                .or_default()
                .entry(version.into())
                .or_default();
            series.last = row.get(0)?;
            if hist {
                series.hist.merge(Histogram {
                    count: row.get(2)?,
                    total: row.get(3)?,
                    min: row.get(4)?,
                    max: row.get(5)?,
                    zero: row.get(6)?,
                    buckets: crate::go_json::from_str(&row.get::<_, String>(7)?)
                        .map_err(internal)?,
                });
            } else {
                series.points.push(row.get(2)?)
            }
        }
    }
    drop(db);
    let mut messages = vec![];
    let mut series = vec![];
    for (label, versions) in data {
        let mut versions = versions.into_iter().collect::<Vec<_>>();
        versions.sort_by_key(|(_, s)| std::cmp::Reverse(s.last));
        let Some((new, samples)) = versions.first_mut() else {
            continue;
        };
        if samples.last < from.timestamp() {
            continue;
        }
        let sample = samples.aggregate(
            agg,
            if samples.hist.count > 0. { min } else { 1 },
            value(cfg, "goodThreshold"),
        );
        if !release {
            series.push(series::Observation {
                label,
                sample,
                breached: sample.is_some_and(|v| breach(op, v, threshold)),
            });
            continue;
        }
        let Some(v) = sample else {
            continue;
        };
        if release {
            let new = new.clone();
            let Some(baseline) = versions
                .iter_mut()
                .skip(1)
                .find_map(|(_, s)| s.aggregate(agg, min, 0.))
            else {
                continue;
            };
            let change = (v / baseline - 1.) * 100.;
            let mut limit = value(cfg, "thresholdPercent");
            if limit <= 0. {
                limit = 20.
            }
            if baseline > 0. && change > limit {
                messages.push((
                    change,
                    r.message(
                        format!("Release {new} regressed {label} by {change:.0}%"),
                        "/dashboards",
                        &format!("{name}:release:{new}:{label}"),
                        change > limit * 2.,
                    ),
                ))
            }
        }
    }
    if !release {
        return series::evaluate(app, r, series, truncated);
    }
    messages.sort_by(|a, b| b.0.total_cmp(&a.0));
    if messages.len() > 50 {
        let n = messages.len() - 50;
        r.fire(
            app,
            r.message(
                format!(
                    "Metric {name}: {n} more series breach the threshold ({op} {threshold:.2})"
                ),
                "/dashboards?preset=60m",
                &format!("{name}:overflow"),
                false,
            ),
        )?;
    }
    for (_, msg) in messages.into_iter().take(50) {
        r.fire(app, msg)?
    }
    Ok(())
}
