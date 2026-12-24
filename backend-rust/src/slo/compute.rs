use super::*;
use telemetry::{params as bind, params_from_iter};
type Counts = BTreeMap<i64, (i64, i64)>;
fn instant(t: i64) -> DateTime<Utc> {
    DateTime::from_timestamp(t, 0).unwrap()
}
fn align(t: i64, step: i64) -> i64 {
    t.div_euclid(step) * step
}
fn sum(points: &Counts, from: i64) -> (i64, i64) {
    points
        .range(from..)
        .fold((0, 0), |(g, n), (_, x)| (g + x.0, n + x.1))
}
struct Window<'a> {
    p: &'a str,
    kind: &'a str,
    cfg: &'a Value,
    step: i64,
    from: i64,
    to: i64,
    since: i64,
    until: Option<Instant>,
}
impl Window<'_> {
    fn compute(&self, app: &App) -> Result<Counts> {
        let Self {
            p,
            kind,
            cfg: v,
            step,
            from,
            to,
            ..
        } = *self;
        if kind == "metric" {
            return self.metric(app);
        }
        let time = if kind == "session" {
            "started_at"
        } else {
            "recorded_at"
        };
        let mut scope = format!("project_id=? AND {time} BETWEEN ? AND ?");
        let mut args = vec![p.to_owned(), stamp(instant(from)), stamp(instant(to))];
        let mut filter = |key, column: &str| {
            let name = text(v, key);
            if !name.is_empty() {
                scope.push_str(&format!(" AND {column}=?"));
                args.push(name.into());
            }
        };
        // An exception counts against its task or session up to this many hours after the slice.
        let failed_until = |args: &mut Vec<String>, hours: i64| {
            let until = stamp(instant(to + hours * 3600));
            args.extend([p.into(), stamp(instant(from)), until]);
        };
        let latency = v["good"] == "latency";
        let ms = (v["latencyThresholdMs"].as_f64().unwrap_or_default() * 1e6) as i64;
        let (table, good) = match kind {
            "endpoint" => {
                filter("endpoint", "endpoint");
                if latency {
                    scope.push_str(" AND is_stream=0");
                }
                (
                    "endpoints_v2",
                    if latency {
                        format!("duration<={ms}")
                    } else {
                        "status_code<500".into()
                    },
                )
            }
            "task" => {
                filter("taskName", "task_name");
                failed_until(&mut args, 6);
                ("tasks_v2","(trace_id,span_id) NOT IN (SELECT trace_id,span_id FROM exceptions_v2 WHERE project_id=? AND recorded_at BETWEEN ? AND ? AND trace_type='task')".into())
            }
            "session" => {
                filter("appVersion", "app_version");
                let exclude = if v["includeMessages"] == true {
                    ""
                } else {
                    " AND is_message=0"
                };
                failed_until(&mut args, 2);
                (
                    if cfg!(feature = "pgch") {
                        "sessions FINAL"
                    } else {
                        "sessions"
                    },
                    format!(
                        "id NOT IN (SELECT session_id FROM exceptions_v2 WHERE project_id=? AND recorded_at BETWEEN ? AND ? AND session_id IS NOT NULL{exclude})"
                    ),
                )
            }
            "monitor" => {
                let ids = v["checkIds"]
                    .as_array()
                    .ok_or_else(invalid)?
                    .iter()
                    .filter_map(Value::as_i64)
                    .map(|id| id.to_string())
                    .collect::<Vec<_>>()
                    .join(",");
                scope.push_str(&format!(" AND check_id IN ({ids})"));
                ("check_results", "status='up'".into())
            }
            "span" => {
                filter("name", "name");
                filter("serviceName", "service_name");
                if let Some(k) = v["kind"].as_i64() {
                    scope.push_str(&format!(" AND span_kind={k}"))
                }
                for a in v["attributes"].as_array().into_iter().flatten() {
                    scope.push_str(&format!(
                        " AND {}=?",
                        telemetry::json_value("span_attributes")
                    ));
                    args.extend([format!("$.{}", a["key"]), text(a, "value").into()]);
                }
                (
                    "spans_v2",
                    if latency {
                        format!("duration<={ms}")
                    } else {
                        "status_code!=2".into()
                    },
                )
            }
            _ => return Err(invalid()),
        };
        let source = if kind == "span" {
            spans::winning(&scope)
        } else {
            format!("{table} WHERE {scope}")
        };
        // Go stores a monitor slice of only missed runs as a bucket with nothing in it.
        let counts = if matches!(kind, "endpoint" | "task") {
            format!("COUNT(DISTINCT CASE WHEN {good} THEN id END),COUNT(DISTINCT id)")
        } else if kind == "monitor" {
            format!(
                "CAST(SUM(CASE WHEN {good} THEN 1 ELSE 0 END) AS BIGINT),CAST(SUM(CASE WHEN status!='missed' THEN 1 ELSE 0 END) AS BIGINT)"
            )
        } else {
            format!("CAST(SUM(CASE WHEN {good} THEN 1 ELSE 0 END) AS BIGINT),COUNT(*)")
        };
        // The exception subquery occurs in the projection before the outer predicate.
        if matches!(kind, "session" | "task") {
            args.rotate_right(3)
        }
        let bucket = telemetry::bucket(step).replace("recorded_at", time);
        let sql = format!("SELECT {bucket} AS slot,{counts} FROM {source} GROUP BY slot");
        let db = app.view(self.until)?;
        let mut stmt = db.prepare(&sql)?;
        let mut rows = stmt.query(params_from_iter(args.iter()))?;
        let mut points = Counts::new();
        while let Some(row) = rows.next()? {
            let at = row.get(0)?;
            if at >= from && at < to {
                points.insert(at, (row.get(1)?, row.get(2)?));
            }
        }
        Ok(points)
    }
    /// A query is evaluated at the right edge of each slice; buckets are keyed by
    /// their start.
    fn query(&self, app: &App, log: bool) -> Result<BTreeMap<i64, f64>> {
        let Self {
            p,
            cfg: v,
            step,
            from,
            to,
            ..
        } = *self;
        let registry = if log {
            BTreeMap::new()
        } else {
            metrics::registry(app, p)?
        };
        let mut values = BTreeMap::new();
        let mut t = from;
        while t < to {
            let end = (t + 1440 * step).min(to);
            let mut until = Instant::now() + query::TIMEOUT;
            until = self.until.map_or(until, |u| u.min(until));
            let series = query::slo(
                &*app.view(Some(until))?,
                p,
                text(v, "query"),
                log,
                ((t + step) * 1000, end * 1000, step * 1000),
                &registry,
            )
            .map_err(|e| e.or_overdue(until, err(504, "the SLO query timed out")))
            .map_err(|e| {
                if e.status() == 400 {
                    validation(&e.message())
                } else {
                    e
                }
            })?;
            for points in series {
                for (ms, value) in points {
                    let key = ms.div_euclid(1000) - step;
                    if values.insert(key, value).is_some() {
                        return Err(validation(
                            "the query returned multiple values in one slice; aggregate to one value with sum, avg, min or max",
                        ));
                    }
                }
            }
            t = end
        }
        values.retain(|_, v: &mut f64| v.is_finite());
        Ok(values)
    }
    fn distribution(&self, app: &App) -> Result<Counts> {
        let Self {
            p,
            cfg: v,
            step,
            from,
            to,
            ..
        } = *self;
        let op = text(v, "operator");
        let mut threshold = v["threshold"].as_f64().ok_or_else(invalid)?;
        if matches!(op, "lt" | "gte") {
            threshold = threshold.next_down()
        }
        let filters: Vec<_> = v["tags"].as_object().into_iter().flatten().collect();
        let (groups, _) = metrics::histogram::groups(
            &*app.view(self.until)?,
            p,
            text(v, "metricName"),
            (instant(from), instant(to)),
            step,
            1,
            |dims| {
                let kept = |(k, x): &(&String, &Value)| {
                    metrics::histogram::matches(dims, k, x.as_str().unwrap_or_default())
                };
                Ok(filters.iter().all(kept).then(String::new))
            },
        )?;
        Ok(groups
            .into_values()
            .flatten()
            .filter(|(at, _)| (from..to).contains(at))
            .map(|(at, (h, _))| {
                let mut good = h.ratio(threshold) * h.count;
                if matches!(op, "gt" | "gte") {
                    good = h.count - good
                }
                (at, (good.round() as i64, h.count.round() as i64))
            })
            .collect())
    }
    fn metric(&self, app: &App) -> Result<Counts> {
        let Self {
            p,
            cfg: v,
            step,
            from,
            to,
            since,
            ..
        } = *self;
        if v["aggregation"] == "distribution" {
            return self.distribution(app);
        }
        let op = text(v, "operator");
        let threshold = v["threshold"].as_f64().ok_or_else(invalid)?;
        let good = |value: f64| match op {
            "lt" => value < threshold,
            "lte" => value <= threshold,
            "gt" => value > threshold,
            _ => value >= threshold,
        };
        let mut out = Counts::new();
        let mut t = from;
        if let Some(source @ ("promql" | "logql")) = v["type"].as_str() {
            for (at, value) in self.query(app, source == "logql")? {
                out.insert(at, (good(value) as i64, 1));
            }
            t = to;
        }
        while t < to {
            let end = (t + 1440 * step).min(to);
            let item = json!({"name":v["metricName"],"tagFilters":v["tags"],"aggregation":v["aggregation"]});
            let query = json!({"queries":[item],"intervalMinutes":step/60,"from":instant(t),"to":instant(end)-chrono::Duration::nanoseconds(1)});
            let result = metrics::execute(
                app,
                p,
                &serde_json::to_vec(&query).map_err(internal)?,
                false,
            )?;
            for pt in result["results"]
                .as_array()
                .into_iter()
                .flatten()
                .flat_map(|r| r["series"].as_object())
                .flat_map(|m| m.values())
                .flat_map(|s| s.as_array())
                .flatten()
            {
                let at = date(text(pt, "timestamp"))?.timestamp();
                if at >= t && at < end {
                    out.insert(
                        at,
                        (good(pt["value"].as_f64().ok_or_else(invalid)?) as i64, 1),
                    );
                }
            }
            t = end
        }
        // Like Go, every slice of a value metric is a bucket, an empty one when the value is missing.
        let missing_is_bad = v["missingIsBad"] == true;
        for t in (from..to).step_by(step as usize) {
            out.entry(t)
                .or_insert((0, i64::from(missing_is_bad && t >= since)));
        }
        Ok(out)
    }
}
pub fn validate(cfg: &Value, minutes: i64) -> Result<()> {
    match cfg["type"].as_str() {
        Some(source @ ("promql" | "logql")) => {
            query::validate_slo(text(cfg, "query"), source == "logql", minutes * 60000)
        }
        _ => Ok(()),
    }
}
pub fn preview(app: &App, p: &str, kind: &str, cfg: &Value, step: i64) -> Result {
    let to = align(Utc::now().timestamp(), step);
    let from = to - 86400;
    let points = Window {
        p,
        kind,
        cfg,
        step,
        from,
        to,
        since: to,
        until: None,
    }
    .compute(app)
    .map_err(|e| {
        if e.status() == 503 || e.status() == 504 {
            err(504, "SLO preview timed out.")
        } else {
            e
        }
    })?;
    let (g, n) = sum(&points, from);
    Ok(
        json!({"from":instant(from),"good":g,"sli":(n>0).then(||100.*g as f64/n as f64),"to":instant(to),"total":n}),
    )
}
fn stored(
    app: &App,
    (p, id): (&str, i64),
    (from, to): (i64, i64),
    step: i64,
    until: Option<Instant>,
) -> Result<Counts> {
    let table = if cfg!(feature = "pgch") {
        "slo_buckets FINAL"
    } else {
        "slo_buckets"
    };
    let db = app.view(until)?;
    let mut stmt=db.prepare(&format!("SELECT {},good,total FROM {table} WHERE project_id=? AND slo_id=? AND bucket_start BETWEEN ? AND ?",telemetry::epoch("bucket_start")))?;
    let mut rows = stmt.query(bind![p, id, stamp(instant(from)), stamp(instant(to))])?;
    let mut points = Counts::new();
    while let Some(r) = rows.next()? {
        let t = r.get(0)?;
        if t < to {
            let point = points.entry(align(t, step).max(from)).or_default();
            point.0 += r.get::<_, i64>(1)?;
            point.1 += r.get::<_, i64>(2)?
        }
    }
    Ok(points)
}
pub fn series(app: &App, p: &str, id: i64, req: &Value) -> Result {
    if !super::typed(
        req,
        &[
            ("fromDate", super::Ty::Str),
            ("toDate", super::Ty::Str),
            ("intervalMinutes", super::Ty::Int),
        ],
    ) {
        return Err(invalid());
    }
    let now = Utc::now();
    let bound = |k: &str, fallback: DateTime<Utc>| match text(req, k) {
        "" => Ok(fallback),
        raw => DateTime::parse_from_rfc3339(raw)
            .map(|d| d.with_timezone(&Utc))
            .map_err(|_| err(400, &format!("Invalid {k}"))),
    };
    let from = bound("fromDate", now - chrono::Duration::hours(24))?;
    let to = bound("toDate", now)?;
    if to <= from {
        return Err(validation("toDate must be after fromDate."));
    }
    let to = to.timestamp();
    let from = from.timestamp().max(to - 91 * 86400);
    let interval = num(req, "intervalMinutes");
    let step =
        if interval < 1 { 60 } else { interval.min(1440) }.max((to - from + 119999) / 120000) * 60;
    let points = stored(app, (p, id), (from, to), step, None)?
        .into_iter()
        .map(|(at, (g, n))| json!({"bucket":instant(at),"good":g,"total":n}))
        .collect::<Vec<_>>();
    Ok(json!({"buckets":points}))
}
pub fn clear(app: &App, p: &str, id: i64) -> Result<()> {
    app.store()?.execute(
        "DELETE FROM slo_buckets WHERE project_id=? AND slo_id=?",
        bind![p, id],
    )?;
    Ok(())
}
#[derive(Default)]
struct Pass {
    ms: [f64; 3],
    buckets: usize,
    full: bool,
    /// Why older history could not be read. What was read is stored all the same.
    failed: Option<Error>,
}
#[derive(Default)]
struct Tick {
    pass: Pass,
    errors: u64,
    timeouts: u64,
    full: u64,
    slowest: Option<(f64, Value)>,
}
fn millis(since: Instant) -> f64 {
    since.elapsed().as_secs_f64() * 1000.
}
// Go writes a float without a fraction as an integer.
pub fn whole(n: f64) -> Value {
    if n.fract() == 0. && n.abs() < 1e15 {
        json!(n as i64)
    } else {
        json!(n)
    }
}
const HOUR: i64 = 3600;
const DAY: i64 = 24 * HOUR;
/// Whether the SLO's own slot of the interval began since the last pass. The slots are spread by id,
/// so not every SLO reads further back on one tick, and a restart skips none.
fn due(id: i64, interval: i64, last: Option<i64>, now: i64) -> bool {
    let offset = (id as u64).wrapping_mul(2_654_435_761) % interval as u64;
    let slot = |t: i64| (t - offset as i64).div_euclid(interval);
    last.is_none_or(|last| slot(now) > slot(last))
}
/// How far behind its last slice an SLO is computed again, for telemetry that arrived late.
fn horizon(kind: &str, id: i64, last: Option<i64>, now: i64) -> i64 {
    if kind == "session" && due(id, DAY, last, now) {
        return 3 * DAY;
    }
    if !due(id, 900, last, now) {
        return 600;
    }
    match kind {
        "session" => 2 * HOUR + 1500,
        "task" => 6 * HOUR + 1500,
        _ => HOUR + 900,
    }
}
/// Computes the last slices, then as much older history as fits before `deadline`: what is left
/// continues on the next tick.
fn update(app: &App, obj: &Value, timeout: Duration, deadline: Instant) -> Result<Pass> {
    let started = Instant::now();
    let until = started + timeout;
    let p = text(obj, "projectId");
    let id = num(obj, "id");
    // A timed-out SLO keeps its old snapshot and resumes from last_bucket_at next tick.
    let late = || err(504, &format!("SLO {id} timed out after {timeout:?}"));
    let revision = num(obj, "revision");
    let step = 60 * num(obj, "bucketMinutes");
    let kind = text(obj, "sliKind");
    let time = |key| date(text(obj, key)).ok().map(|d| d.timestamp());
    let latest = time("lastBucketAt");
    if latest.is_none() {
        // The buckets of an earlier definition.
        clear(app, p, id)?;
    }
    let clock = Utc::now().timestamp();
    let to = align(clock, step);
    let from = to - num(obj, "windowDays") * DAY;
    let since = time("sliSince").unwrap_or(from);
    let compute = |from, to| {
        let cfg = &obj["sliConfig"];
        Window {
            p,
            kind,
            cfg,
            step,
            from,
            to,
            since,
            until: Some(until),
        }
        .compute(app)
        .map_err(|e| e.or_overdue(until, late()))
    };
    let mut start = align(to - DAY, step);
    let mut gap = time("gapFrom").zip(time("gapTo"));
    if let Some(latest) = latest {
        let resume = align(latest - horizon(kind, id, time("computedAt"), clock), step);
        if resume > start {
            start = resume
        } else if resume < start {
            gap = Some((gap.map_or(resume, |g| g.0.min(resume)), start));
        }
    }
    let mut fresh = Counts::new();
    for at in (start..to).step_by(6 * HOUR as usize) {
        fresh.extend(compute(at, to.min(at + 6 * HOUR))?);
        if Instant::now() > until {
            return Err(late());
        }
    }
    let chunk = if kind == "metric" { DAY } else { 6 * HOUR };
    let mut failed = None;
    let mut backfill = |from: i64, mut to: i64| {
        for _ in 0..48 {
            if to <= from || failed.is_some() || Instant::now() >= deadline {
                break;
            }
            let start = from.max(to - chunk);
            match compute(start, to) {
                Ok(points) => {
                    fresh.extend(points);
                    to = start
                }
                Err(e) => failed = Some(e),
            }
        }
        to
    };
    let gap = gap
        .map(|(a, b)| (a.max(from), backfill(a.max(from), b)))
        .filter(|(a, b)| b > a);
    let history = backfill(from, time("historyFrom").map_or(start, |h| h.min(start)));
    let mut pass = Pass {
        ms: [millis(started), 0., 0.],
        buckets: fresh.len(),
        full: false,
        failed,
    };
    // Never republish buckets from a definition edited during the read.
    let _publish = app.slo_publish.guard();
    #[cfg(feature = "pgch")]
    if !shards::owns(app, id)? {
        return Ok(pass);
    }
    if !app
        .db()?
        .prepare("SELECT 1 FROM slos WHERE id=? AND revision=? AND enabled=true")?
        .exists(params![id, revision])?
    {
        return Ok(pass);
    }
    let phase = Instant::now();
    let until = phase + timeout;
    let mut points = stored(app, (p, id), (from, to), step, Some(until))
        .map_err(|e| e.or_overdue(until, late()))?;
    pass.ms[2] = millis(phase);
    let phase = Instant::now();
    if !fresh.is_empty() {
        let mut db = app.store()?;
        let tx = db.transaction()?;
        let time = now();
        #[cfg(feature = "pgch")]
        {
            let mut insert=tx.prepare("INSERT OR REPLACE INTO slo_buckets(project_id,slo_id,bucket_start,good,total,computed_at) VALUES(?,?,?,?,?,?)")?;
            for (t, (g, n)) in &fresh {
                insert.execute(bind![p, id, stamp(instant(*t)), g, n, time])?;
            }
        }
        // A window can hold thousands of empty slices; one statement per slice
        // holds the telemetry store for seconds on DuckDB.
        #[cfg(not(feature = "pgch"))]
        for chunk in fresh.iter().collect::<Vec<_>>().chunks(500) {
            let rows = vec!["(?,?,?,?,?,?)"; chunk.len()].join(",");
            let mut args: Vec<Box<dyn telemetry::ToSql>> = Vec::with_capacity(chunk.len() * 6);
            for (t, (g, n)) in chunk {
                args.push(Box::new(p.to_string()));
                args.push(Box::new(id));
                args.push(Box::new(stamp(instant(**t))));
                args.push(Box::new(*g));
                args.push(Box::new(*n));
                args.push(Box::new(time.clone()));
            }
            tx.execute(
                &format!("INSERT OR REPLACE INTO slo_buckets(project_id,slo_id,bucket_start,good,total,computed_at) VALUES {rows}"),
                params_from_iter(args.iter().map(|a| a.as_ref())),
            )?;
        }
        tx.commit()?;
    }
    pass.ms[1] = millis(phase);
    let phase = Instant::now();
    points.extend(fresh);
    let (good, total) = sum(&points, from);
    let target = obj["targetPercent"].as_f64().ok_or_else(invalid)? / 100.;
    let sli = (total > 0).then(|| good as f64 / total as f64);
    let budget = sli.map(|s| 100. * (1. - (1. - s) / (1. - target)));
    let burn = |seconds| {
        let (g, n) = sum(&points, to - seconds);
        sli.map(|_| (n - g) as f64 / n.max(1) as f64 / (1. - target))
    };
    let status = match sli {
        None => "no_data",
        Some(s) if s < target => "breached",
        Some(_) => "ok",
    };
    let at = |t: i64| stamp(instant(t));
    app.db()?.execute("UPDATE slos SET status=?,current_sli=?,budget_remaining=?,burn_rate_1h=?,burn_rate_6h=?,computed_at=?,history_from=?,last_bucket_at=?,gap_from=?,gap_to=? WHERE id=? AND revision=? AND enabled=true",params![status,sli.map(|s|100.*s),budget,burn(3600),burn(21600),now(),at(history),at(to),gap.map(|g|at(g.0)),gap.map(|g|at(g.1)),id,revision])?;
    pass.ms[2] += millis(phase);
    pass.full = true;
    Ok(pass)
}
fn refresh(app: &App, _interval: u64) -> Result<bool> {
    #[cfg(feature = "pgch")]
    let owned = shards::claim(app, _interval)?;
    #[cfg(feature = "pgch")]
    app.health
        .slo_owned
        .store(owned.len() as u64, std::sync::atomic::Ordering::Relaxed);
    let objectives = app
        .read()?
        .prepare("SELECT * FROM slos WHERE enabled=true")?
        .query_map([], |r| {
            let mut obj = row(r)?;
            for (key, column) in [("gapFrom", "gap_from"), ("gapTo", "gap_to")] {
                obj[key] = json!(r.get::<_, Option<String>>(column)?.map(display_date))
            }
            Ok(obj)
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let started = Instant::now();
    app.health.slo_started.store(
        Utc::now().timestamp_millis(),
        std::sync::atomic::Ordering::Relaxed,
    );
    #[cfg(feature = "pgch")]
    let objectives = objectives
        .into_iter()
        .filter(|obj| owned.contains(&(num(obj, "id") % 64)))
        .collect::<Vec<_>>();
    let computed = objectives.len();
    // The time for older history is shared, so another SLO comes first on each tick.
    static TICKS: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
    let mut objectives = objectives;
    objectives
        .rotate_left(TICKS.fetch_add(1, std::sync::atomic::Ordering::Relaxed) % computed.max(1));
    let deadline = started + Duration::from_secs(5);
    let timeout = Duration::from_secs(bounded("SLO_COMPUTE_TIMEOUT_SECONDS", 30, 3600));
    let queue = Mutex::new(objectives.into_iter());
    let tick = Mutex::new(Tick::default());
    std::thread::scope(|scope| {
        for _ in 0..bounded("SLO_COMPUTE_WORKERS", 4, 64) {
            scope.spawn(|| {
                while let Some(obj) = queue.guard().next() {
                    let began = Instant::now();
                    let mut outcome = update(app, &obj, timeout, deadline);
                    let took = millis(began);
                    {
                        let mut t = tick.guard();
                        if let Ok(pass) = &mut outcome {
                                for (sum, ms) in t.pass.ms.iter_mut().zip(pass.ms) {
                                    *sum += ms
                                }
                                t.pass.buckets += pass.buckets;
                                t.full += pass.full as u64;
                                if let Some(e) = pass.failed.take() {
                                    outcome = Err(e)
                                }
                        }
                        if let Err(e) = &outcome {
                            t.errors += 1;
                            t.timeouts += (e.status() == 504) as u64;
                        }
                        if t.slowest.as_ref().is_none_or(|s| took > s.0) {
                            t.slowest = Some((
                                took,
                                json!({"id":obj["id"],"projectId":obj["projectId"],"kind":obj["sliKind"],"durationMs":whole(took)}),
                            ));
                        }
                    }
                    let counter = if let Err(e) = outcome {
                        monitoring::capture_error(&format!("failed to compute SLO {} ({})", obj["id"], obj["sliKind"].as_str().unwrap_or_default()), &e.message());
                        if e.status() == 504 {
                            app.health
                                .slo_timeouts
                                .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                        }
                        &app.health.slo_errors
                    } else {
                        &app.health.slo_computed
                    };
                    counter.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                }
            });
        }
    });
    app.health
        .slo_started
        .store(0, std::sync::atomic::Ordering::Relaxed);
    #[cfg(feature = "pgch")]
    let pruned = false;
    #[cfg(not(feature = "pgch"))]
    let pruned = prune(app).unwrap_or_else(|e| {
        monitoring::capture_error("failed to prune slo buckets", &e.message());
        false
    });
    let tick = tick.into_inner().map_err(internal)?;
    *app.health.slo_tick.guard() = Some(json!({"at":now(),
        "durationMs":whole(millis(started)),"computeMs":whole(tick.pass.ms[0]),"storeMs":whole(tick.pass.ms[1]),
        "snapshotMs":whole(tick.pass.ms[2]),"slos":computed,"errors":tick.errors,"timeouts":tick.timeouts,
        "fullSnapshots":tick.full,"buckets":tick.pass.buckets,"slowest":tick.slowest.map(|s| s.1)}));
    Ok(computed > 0 || pruned)
}
// ClickHouse expires slo_buckets with a table TTL; the embedded stores are pruned once a day, as Go does.
#[cfg(not(feature = "pgch"))]
fn prune(app: &App) -> Result<bool> {
    use std::sync::atomic::{AtomicI64, Ordering};
    const BUCKET_RETENTION_DAYS: i64 = 120;
    static LAST: AtomicI64 = AtomicI64::new(0);
    let now = Utc::now();
    if now.timestamp() - LAST.load(Ordering::Relaxed) < 86400 {
        return Ok(false);
    }
    app.store()?.execute(
        "DELETE FROM slo_buckets WHERE bucket_start < ?",
        bind![stamp(now - chrono::Duration::days(BUCKET_RETENTION_DAYS))],
    )?;
    LAST.store(now.timestamp(), Ordering::Relaxed);
    Ok(true)
}
fn bounded(key: &str, fallback: u64, max: u64) -> u64 {
    env::var(key)
        .ok()
        .and_then(|v| v.trim().parse::<i64>().ok())
        .filter(|n| *n >= 1)
        .map_or(fallback, |n| (n as u64).min(max))
}
pub fn start(app: &Arc<App>, wakeups: std::sync::mpsc::Receiver<()>) {
    let interval = env::var("SLO_POLL_SECONDS")
        .ok()
        .and_then(|v| v.parse::<u64>().ok())
        .filter(|n| *n >= 5)
        .unwrap_or(60);
    let weak = Arc::downgrade(app);
    std::thread::spawn(move || {
        loop {
            if let Some(app) = weak.upgrade() {
                let result = crate::unwind::tick(|| {
                    monitoring::task("slo.compute", |t| {
                        let result = refresh(&app, interval);
                        t.outcome(&result);
                        result
                    })
                });
                drop(result);
            } else {
                break;
            }
            if matches!(
                wakeups.recv_timeout(Duration::from_secs(interval)),
                Err(std::sync::mpsc::RecvTimeoutError::Disconnected)
            ) {
                break;
            }
        }
    });
}

#[cfg(test)]
mod settings_tests {
    use super::*;

    #[test]
    fn compute_settings_are_bounded_like_go() {
        let read = |value: &str| {
            unsafe { env::set_var("SLO_TEST_BOUNDED", value) };
            bounded("SLO_TEST_BOUNDED", 4, 64)
        };
        assert_eq!(read("8"), 8);
        assert_eq!(read(" 2 "), 2);
        assert_eq!(read("0"), 4);
        assert_eq!(read("-3"), 4);
        assert_eq!(read("x"), 4);
        assert_eq!(read("1000"), 64);
    }
}
