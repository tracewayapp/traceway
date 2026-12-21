use super::*;
use metrics::histogram::{self, Dims, Histogram};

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
/// A client uploads when its page is hidden or every few minutes, so the last minutes of a
/// distribution are still filling.
const LAG: Delta = Delta::minutes(2);
const SCANNED: usize = 5000;
const NOTIFIED: usize = 50;
const RELEASE: &str = "service.version";
/// What a rollout usually differs in from the release before it, whatever its code does.
const MIX: [&str; 2] = ["device.form_factor", "os.name"];

fn series_label(keys: &[&str], mut values: impl FnMut(&str) -> String) -> String {
    let pairs = keys.iter().map(|key| {
        let value = values(key);
        format!(
            "{key}={}",
            if value.is_empty() { "(empty)" } else { &value }
        )
    });
    format!("{{{}}}", pairs.collect::<Vec<_>>().join(", "))
}
/// good_ratio is a percentage here, because that is how a threshold is typed into the rule form.
fn judge(cfg: &Value, agg: &str, h: &Histogram) -> Option<f64> {
    let min = number(cfg, "minCount");
    let observed = matches!(agg, "count" | "sum") || matches!(agg, "min" | "max") && min <= 0;
    if !observed && h.effective() < if min > 0 { min } else { 10 } as f64 {
        return None;
    }
    if agg == "good_ratio" {
        let good = Some(value(cfg, "goodThreshold")).filter(|t| *t > 0.);
        let good = good.or(client_metrics::good(text(cfg, "metricName")))?;
        return Some(100. * h.ratio(good));
    }
    Some(h.aggregate(agg, 0.))
}
pub fn evaluate(app: &App, r: &Rule, from: DateTime<Utc>, to: DateTime<Utc>) -> Result<()> {
    if r.kind == "metric_release_regression" {
        return release(app, r, to - LAG, (to - from).num_minutes());
    }
    let cfg = &r.cfg;
    let name = text(cfg, "metricName");
    let agg = text(cfg, "aggregation");
    let keys: Vec<_> = array(cfg, "groupBy")
        .iter()
        .filter_map(Value::as_str)
        .collect();
    let label = |dims: &Dims| -> Option<String> {
        if !kept(cfg, dims) {
            return None;
        }
        let value = |key: &str| dims.get(key).cloned().unwrap_or_default();
        Some(if keys.is_empty() {
            name.into()
        } else {
            format!("{name}{}", series_label(&keys, value))
        })
    };
    let threshold = value(cfg, "thresholdValue");
    let observe = |label, sample: Option<f64>| series::Observation {
        label,
        sample,
        breached: sample.is_some_and(|v| breach(text(cfg, "operator"), v, threshold)),
    };
    if agg != "last" {
        let step = (to - from).num_seconds() + 60;
        let range = (from - LAG, to - LAG);
        let (groups, truncated) = histogram::groups(
            &*app.view(None)?,
            &r.project,
            name,
            range,
            step,
            SCANNED,
            |dims| Ok(label(dims)),
        )?;
        // Nothing stored is a distribution without traffic or a metric of points; only the
        // first has nothing to evaluate.
        if !groups.is_empty() || agg == "good_ratio" || client_metrics::distribution(name) {
            let series = groups.into_iter().map(|(label, points)| {
                let mut all = Histogram::default();
                points.into_values().for_each(|(h, _)| all.merge(h));
                observe(label, judge(cfg, agg, &all))
            });
            return series::evaluate(app, r, series.collect(), truncated);
        }
    }
    // One column per tag of the rule, and a constant that keeps them a list without any.
    let path = |key: &str| format!("$.{}", json!(key));
    let mut args: Vec<_> = keys.iter().map(|key| path(key)).collect();
    let mut tags = vec!["''".to_owned()];
    tags.resize(
        keys.len() + 1,
        format!("coalesce({},'')", telemetry::json_value("tags")),
    );
    let mut stored =
        "metric_points WHERE project_id=? AND name=? AND recorded_at BETWEEN ? AND ?".to_owned();
    args.extend([r.project.clone(), name.into(), stamp(from), stamp(to)]);
    for (key, value) in cfg["tags"].as_object().into_iter().flatten() {
        stored += &format!(" AND coalesce({},'')=?", telemetry::json_value("tags"));
        args.extend([path(key), value.as_str().unwrap_or_default().into()]);
    }
    let group = tags.join(&format!("||'{SEPARATOR}'||"));
    let quantile = agg.strip_prefix('p').and_then(|p| p.parse::<f64>().ok());
    let sample = match agg {
        "count" => "CAST(count(*) AS DOUBLE)".into(),
        "sum" | "min" | "max" => format!("{agg}(value)"),
        "last" if cfg!(feature = "pgch") => "argMax(value,recorded_at)".into(),
        "last" if cfg!(feature = "duckdb") => "arg_max(value,recorded_at)".into(),
        _ => quantile.map_or("avg(value)".into(), |p| groups::quantile("value", p / 100.)),
    };
    let db = app.view(None)?;
    let read = |values: &str| {
        db.prepare(values)?
            .query_map(telemetry::params_from_iter(&args), |r| {
                Ok((r.get(0)?, r.get(1)?))
            })?
            .collect::<telemetry::Result<Vec<(String, Option<f64>)>>>()
    };
    #[cfg(any(feature = "duckdb", feature = "pgch"))]
    let samples = read(&format!(
        "SELECT {group} AS k,{sample} FROM {stored} GROUP BY k ORDER BY k LIMIT {SCANNED}"
    ))?;
    #[cfg(not(any(feature = "duckdb", feature = "pgch")))]
    let samples = match (agg, quantile) {
        (_, Some(p)) => telemetry::quantiles::<String>(
            &db,
            &format!("SELECT {group} AS k,value AS v FROM {stored}"),
            &args,
            &[p / 100.],
        )?
        .into_iter()
        .take(SCANNED)
        .map(|(k, q)| (k, Some(q[0])))
        .collect(),
        // SQLite takes the value from the row that holds the maximum.
        ("last", _) => read(&format!(
            "SELECT k,value FROM (SELECT {group} AS k,value,max(recorded_at) FROM {stored} GROUP BY k ORDER BY k LIMIT {SCANNED})"
        ))?,
        _ => read(&format!(
            "SELECT {group} AS k,{sample} FROM {stored} GROUP BY k ORDER BY k LIMIT {SCANNED}"
        ))?,
    };
    drop(db);
    let truncated = samples.len() >= SCANNED;
    let series = samples.into_iter().map(|(group, sample)| {
        let mut values = group.split(SEPARATOR).skip(1);
        let label = if keys.is_empty() {
            name.into()
        } else {
            let label = series_label(&keys, |_| values.next().unwrap_or_default().into());
            format!("{name}{label}")
        };
        observe(label, sample)
    });
    series::evaluate(app, r, series.collect(), truncated)
}
fn kept(cfg: &Value, dims: &Dims) -> bool {
    let tags = cfg["tags"].as_object().into_iter().flatten();
    tags.into_iter()
        .all(|(k, v)| histogram::matches(dims, k, v.as_str().unwrap_or_default()))
}

/// What one release reported lately, by segment: the rule's groups, or the device mix.
struct Version {
    name: String,
    first: i64,
    recent: BTreeMap<String, Histogram>,
}
impl Version {
    fn total(&self) -> Histogram {
        let mut all = Histogram::default();
        self.recent.values().for_each(|h| all.merge(h.clone()));
        all
    }
    /// First appearances are read by the hour, so two releases of one hour are told apart by
    /// their version numbers.
    fn newer(&self, other: &Self) -> bool {
        let version = || crate::sdk::compare_versions(&self.name, &other.name);
        let by_version = || version().unwrap_or(std::cmp::Ordering::Equal);
        self.first
            .cmp(&other.first)
            .then_with(by_version)
            .then_with(|| other.name.cmp(&self.name))
            .is_gt()
    }
}
/// The recent observations of the new release and of the busiest one before it. With `mix`, each
/// stratum of the old release weighs what it weighs in the new one, so a rollout that reached
/// phones first is compared with the old release on phones. Strata that cover less than half of the
/// new release say little about it, and the releases are then compared as they are.
fn mixed(new: &Version, old: &Version) -> (Histogram, Histogram, bool) {
    let (mut a, mut b) = (Histogram::default(), Histogram::default());
    for (segment, h) in &new.recent {
        if let Some(before) = old.recent.get(segment) {
            let mut before = before.clone();
            before.scale(h.count / before.count);
            a.merge(h.clone());
            b.merge(before);
        }
    }
    let total = new.total();
    if a.count >= total.count * 0.5 && new.recent.len() > 1 {
        return (a, b, true);
    }
    let mut before = Histogram::default();
    let shared = old
        .recent
        .iter()
        .filter(|(k, _)| new.recent.contains_key(*k));
    shared.for_each(|(_, h)| before.merge(h.clone()));
    (total, before, false)
}
/// Worse by more than the rule allows and, for a percentile, by more than chance explains.
fn regressed(
    new: &Histogram,
    old: &Histogram,
    agg: &str,
    min: f64,
    limit: f64,
) -> Option<(f64, f64)> {
    if new.effective() < min || old.effective() < min {
        return None;
    }
    let (current, baseline) = (new.aggregate(agg, 0.), old.aggregate(agg, 0.));
    if baseline <= 0. || current <= baseline * (1. + limit / 100.) {
        return None;
    }
    if let Some(q) = agg.strip_prefix('p').and_then(|q| q.parse::<f64>().ok())
        && new.interval(q / 100.).0 <= old.interval(q / 100.).1
    {
        return None;
    }
    Some((current, baseline))
}

fn release(app: &App, r: &Rule, to: DateTime<Utc>, lookback: i64) -> Result<()> {
    let cfg = &r.cfg;
    let name = text(cfg, "metricName");
    let agg = match text(cfg, "aggregation") {
        "" => "p75",
        agg => agg,
    };
    let limit = Some(value(cfg, "thresholdPercent")).filter(|n| *n > 0.);
    let limit = limit.unwrap_or(20.);
    let min = positive(cfg, "minCount", 100) as f64;
    let groups: Vec<_> = array(cfg, "groupBy")
        .iter()
        .filter_map(Value::as_str)
        .collect();
    let keys = if groups.is_empty() { &MIX[..] } else { &groups };
    let (series, _) = histogram::groups(
        &*app.view(None)?,
        &r.project,
        name,
        (to - Delta::days(7), to),
        3600,
        SCANNED,
        |dims| {
            let value = |key: &str| dims.get(key).cloned().unwrap_or_default();
            let version = value(RELEASE);
            if !kept(cfg, dims) {
                return Ok(None);
            }
            let segment: Vec<_> = keys.iter().map(|k| value(k)).collect();
            Ok(Some((version, segment.join(SEPARATOR))))
        },
    )?;
    let recent = (to - Delta::minutes(lookback)).timestamp().div_euclid(3600) * 3600;
    let mut versions = BTreeMap::<String, Version>::new();
    for ((version, segment), points) in series {
        let Some((&first, _)) = points.first_key_value() else {
            continue;
        };
        if matches!(version.as_str(), "" | "other") {
            continue;
        }
        let v = versions.entry(version.clone()).or_insert(Version {
            name: version,
            first,
            recent: BTreeMap::new(),
        });
        v.first = v.first.min(first);
        for (_, (h, _)) in points.into_iter().filter(|(at, _)| *at >= recent) {
            v.recent.entry(segment.clone()).or_default().merge(h)
        }
    }
    let versions: Vec<_> = versions.into_values().collect();
    let enough = |v: &&Version| v.total().effective() >= min;
    let Some(new) = versions
        .iter()
        .reduce(|a, b| if b.newer(a) { b } else { a })
        .filter(enough)
    else {
        return Ok(());
    };
    let Some(old) = versions
        .iter()
        .filter(|v| v.name != new.name && enough(v))
        .reduce(|a, b| {
            let busier = b.total().count.total_cmp(&a.total().count);
            if busier.then_with(|| b.newer(a).cmp(&a.newer(b))).is_gt() {
                b
            } else {
                a
            }
        })
    else {
        return Ok(());
    };
    let mut adjusted = false;
    let mut findings = vec![];
    if groups.is_empty() {
        let (a, b, mix) = mixed(new, old);
        adjusted = mix;
        findings.extend(regressed(&a, &b, agg, min, limit).map(|found| (String::new(), found)));
    } else {
        for (segment, a) in &new.recent {
            let found = old.recent.get(segment);
            let found = found.and_then(|b| regressed(a, b, agg, min, limit));
            findings.extend(found.map(|found| (segment.clone(), found)));
        }
    }
    let mut findings = unreported(app, r.id, &new.name, findings)?;
    let ratio = |(_, (current, baseline)): &(String, (f64, f64))| current / baseline;
    findings.sort_by(|a, b| ratio(b).total_cmp(&ratio(a)));
    for (segment, (current, baseline)) in findings.into_iter().take(NOTIFIED) {
        let change = 100. * (current - baseline) / baseline;
        let mut values = segment.split(SEPARATOR);
        let label = if groups.is_empty() {
            String::new()
        } else {
            let pairs: Vec<_> = groups
                .iter()
                .map(|k| (*k, values.next().unwrap_or("")))
                .collect();
            series_label(&groups, |key| {
                let pair = pairs.iter().find(|p| p.0 == key);
                pair.map_or("", |p| p.1).into()
            })
        };
        let (mut place, mut scope) = (String::new(), new.name.clone());
        if !label.is_empty() {
            place = format!(" for {label}");
            scope += &format!(" {label}");
        }
        let (new, old) = (&new.name, &old.name);
        let mut headline = format!(
            "Release {new} has a {name} {agg} of {current:.2}{place}, {change:.0}% worse than release {old} ({baseline:.2}) over the last {}.",
            poll::phrase(lookback)
        );
        if adjusted {
            headline +=
                " The older release is weighted to the same mix of devices and operating systems.";
        }
        let msg = r.alert(
            format!("Release {new} regressed {name}{place} by {change:.0}%"),
            headline,
            if change > 2. * limit { "critical" } else { "warning" },
            "/dashboards?preset=24h",
            &format!("{name}:release:{new}:{label}"),
            json!({"ScopeLabel":"Release","Scope":scope,"Observed":format!("{agg} {current:.2}"),
                "Threshold":format!("at most {limit:.0}% above {baseline:.2} (release {old})"),"WindowMins":lookback}),
        );
        r.fire(app, msg)?
    }
    Ok(())
}
const SEPARATOR: &str = "\u{1f}";
type Finding = (String, (f64, f64));

/// The findings not yet reported for this release, recorded as reported. The next evaluation
/// compares the same two releases, so the record is what notifies once per release and segment:
/// after a restart too, and of several replicas only the one whose write applies.
fn unreported(
    app: &App,
    rule: i64,
    release: &str,
    mut findings: Vec<Finding>,
) -> Result<Vec<Finding>> {
    if findings.is_empty() {
        return Ok(findings);
    }
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let before: String = tx
        .query_row(
            "SELECT detail FROM notification_rule_states WHERE rule_id=?",
            [rule],
            |r| r.get(0),
        )
        .optional()?
        .unwrap_or_default();
    let mut segments = BTreeSet::<String>::new();
    if let Ok(known) = serde_json::from_str::<Value>(&before)
        && known["release"] == release
    {
        let known = array(&known, "segments").iter().filter_map(Value::as_str);
        segments.extend(known.map(String::from));
    }
    findings.retain(|(segment, _)| !segments.contains(segment));
    if findings.is_empty() {
        return Ok(findings);
    }
    segments.extend(findings.iter().map(|(segment, _)| segment.clone()));
    let segments: Vec<_> = segments.into_iter().take(1000).collect();
    let detail = json!({"release":release,"segments":segments}).to_string();
    let mut changed = tx.execute(
        "UPDATE notification_rule_states SET detail=?,updated_at=? WHERE rule_id=? AND detail=?",
        params![detail, now(), rule, before],
    )?;
    if changed == 0 && before.is_empty() {
        changed = tx.execute("INSERT INTO notification_rule_states(rule_id,firing,updated_at,detail) VALUES(?,false,?,?) ON CONFLICT(rule_id) DO NOTHING", params![rule, now(), detail])?;
    }
    tx.commit()?;
    if changed == 0 {
        findings.clear()
    }
    Ok(findings)
}
