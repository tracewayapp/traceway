use super::*;
use plan::field;
use std::collections::{BTreeMap, BTreeSet};
use std::sync::atomic::{AtomicU64, Ordering};
use telemetry::params as bind;
#[derive(Default)]
pub struct Health {
    pub executed: AtomicU64,
    pub missed: AtomicU64,
    pub failures: AtomicU64,
    pub span_fallback: AtomicU64,
    pub sent: AtomicU64,
    pub terminal: AtomicU64,
    pub slo_computed: AtomicU64,
    pub slo_errors: AtomicU64,
    pub slo_timeouts: AtomicU64,
    pub slo_owned: AtomicU64,
    pub slo_started: std::sync::atomic::AtomicI64,
    pub slo_tick: Mutex<Option<Value>>,
}
pub fn health(app: &App, c: &Call) -> Result<Response> {
    use subtle::ConstantTimeEq;
    let secret = env::var("HEALTH_DEEP_TOKEN").unwrap_or_default();
    if secret.is_empty() {
        return Err(err(
            401,
            "The deep health endpoint is disabled: set HEALTH_DEEP_TOKEN",
        ));
    }
    if !bool::from(c.token.as_bytes().ct_eq(secret.as_bytes())) {
        return Err(err(401, "Invalid health token"));
    }
    Ok(health_snapshot(app)?.into_response())
}
pub fn health_snapshot(app: &App) -> Result<(StatusCode, Json<Value>)> {
    let backend = if cfg!(feature = "pgch") {
        "clickhouse"
    } else if cfg!(feature = "duckdb") {
        "duckdb"
    } else {
        "sqlite"
    };
    let mut data = json!({"telemetryBackend":backend,"chReachable":false,"chUptimeSec":0,"partsCount":0,"activeMerges":0,"longestMergeSec":0,"droppedRows":{},"droppedRowsTotal":0,
 "insertFailures":app.health.failures.load(Ordering::Relaxed),"spanPartitionTimeFallbacks":app.health.span_fallback.load(Ordering::Relaxed),"ingestRejected":app.gate.rejected.load(Ordering::Relaxed)});
    #[cfg(feature = "pgch")]
    let mut status = StatusCode::OK;
    #[cfg(not(feature = "pgch"))]
    let status = StatusCode::OK;
    #[cfg(feature = "pgch")]
    {
        let db = app.view(Some(Instant::now() + Duration::from_secs(5)))?;
        match db.query_row("SELECT uptime()", [], |r| r.get::<_, i64>(0)) {
            Ok(n) => {
                data["chReachable"] = json!(true);
                data["chUptimeSec"] = json!(n);
                // Each part is best effort, as in Go.
                let parts = || -> rusqlite::Result<Vec<Value>> {
                    db.prepare("SELECT table, toInt64(sum(rows > 0)) AS parts FROM system.parts WHERE active GROUP BY table ORDER BY parts DESC")?
                        .query_map([], |r| Ok(json!({"table":r.get::<_, String>(0)?,"parts":r.get::<_, i64>(1)?})))?
                        .collect()
                };
                if let Ok(parts) = parts() {
                    data["partsCount"] = json!(
                        parts
                            .iter()
                            .filter_map(|p| p["parts"].as_i64())
                            .sum::<i64>()
                    );
                    if !parts.is_empty() {
                        data["partsByTable"] = json!(parts);
                    }
                }
                if let Ok((merges, longest)) = db.query_row(
                    "SELECT count(), coalesce(max(elapsed), 0) FROM system.merges",
                    [],
                    |r| Ok((r.get::<_, i64>(0)?, r.get::<_, f64>(1)?)),
                ) {
                    data["activeMerges"] = json!(merges);
                    data["longestMergeSec"] = slo::compute::whole(longest);
                }
                let errors = || -> rusqlite::Result<Vec<Value>> {
                    db.prepare("SELECT name, value, toString(last_error_time) FROM system.errors WHERE value > 0 ORDER BY last_error_time DESC LIMIT 20")?
                        .query_map([], |r| Ok(json!({"name":r.get::<_, String>(0)?,"value":r.get::<_, i64>(1)?,"lastErrorTime":r.get::<_, String>(2)?})))?
                        .collect()
                };
                if let Ok(errors) = errors()
                    && !errors.is_empty()
                {
                    data["errorsRecent"] = json!(errors);
                }
                for (name, metric) in [
                    ("memoryUsageBytes", "MemoryResident"),
                    ("memoryTotalBytes", "OSMemoryTotal"),
                ] {
                    if let Ok(bytes) = db.query_row(
                        "SELECT toInt64(value) FROM system.asynchronous_metrics WHERE metric = ?",
                        [metric],
                        |r| r.get::<_, i64>(0),
                    ) && bytes != 0
                    {
                        data[name] = json!(bytes);
                    }
                }
            }
            Err(_) => status = StatusCode::SERVICE_UNAVAILABLE,
        }
    }
    #[cfg(feature = "duckdb")]
    {
        let path = env::var("SQLITE_PATH").unwrap_or_else(|_| "./traceway.db".into());
        let dbfile = format!(
            "{}_telemetry.duckdb",
            path.strip_suffix(".db").unwrap_or(&path)
        );
        let size = |name: &str| std::fs::metadata(name).map_or(0, |m| m.len());
        let memory = app
            .view(None)?
            .query_row(
                "SELECT CAST(SUM(memory_usage_bytes) AS BIGINT) FROM duckdb_memory()",
                [],
                |r| r.get::<_, i64>(0),
            )
            .ok();
        let (in_use, waits, wait_ms) = monitoring::TELEMETRY_POOL.stats(&app.telemetry);
        data["engine"] = json!({"dbSizeBytes":size(&dbfile),"walSizeBytes":size(&format!("{dbfile}.wal")),"memoryUsedBytes":memory.unwrap_or(0),
            "readPoolInUse":in_use,"readPoolWaitCount":waits,"readPoolWaitMs":wait_ms});
    }
    if let Ok(db) = app.read() {
        let number = |sql: &str| db.query_row(sql, [], |r| r.get::<_, i64>(0));
        let age = |sql: &str| -> rusqlite::Result<i64> {
            let first = db.query_row(sql, [], |r| r.get::<_, Option<String>>(0))?;
            let first = first.and_then(|s| date(&display_date(s)).ok());
            Ok(first.map_or(0, |t| (Utc::now() - t).num_seconds().max(0)))
        };
        let total = |n: &AtomicU64| n.load(Ordering::Relaxed);
        let outbox = || -> rusqlite::Result<Value> {
            rusqlite::Result::Ok(
                json!({"pending":number("SELECT count(*) FROM notification_outbox WHERE status='pending'")?,
                "sending":number("SELECT count(*) FROM notification_outbox WHERE status='sending'")?,
                "oldestPendingAgeSec":age("SELECT MIN(next_attempt_at) FROM notification_outbox WHERE status='pending'")?,
                "failedRows":number("SELECT count(*) FROM notification_outbox WHERE status='failed'")?,
                "sentTotal":total(&app.health.sent),"terminalFailuresTotal":total(&app.health.terminal)}),
            )
        };
        let synthetics = || -> rusqlite::Result<Value> {
            let seen = stamp(Utc::now() - chrono::Duration::minutes(2));
            let online = "SELECT count(*) FROM synthetic_runners WHERE last_seen_at>=?";
            rusqlite::Result::Ok(
                json!({"browserMode":env::var("SYNTHETICS_BROWSER_MODE").unwrap_or_else(|_| "off".into()),
                "queuedRuns":number("SELECT count(*) FROM check_runs WHERE status='queued'")?,
                "claimedRuns":number("SELECT count(*) FROM check_runs WHERE status='claimed'")?,
                "oldestQueuedAgeSec":age("SELECT MIN(scheduled_for) FROM check_runs WHERE status='queued'")?,
                "checksDown":number("SELECT count(*) FROM synthetic_checks WHERE enabled=true AND current_status='down'")?,
                "runnersOnline":db.query_row(online, [seen], |r| r.get::<_, i64>(0))?,
                "executedTotal":total(&app.health.executed),"missedTotal":total(&app.health.missed)}),
            )
        };
        // Best effort, as in Go: a section that cannot be read is left out of the answer.
        for (name, section) in [("outbox", outbox()), ("synthetics", synthetics())] {
            match section {
                Ok(section) => data[name] = section,
                Err(e) => monitoring::capture_error(
                    &format!("failed to load {name} health"),
                    &e.to_string(),
                ),
            }
        }
        data["slo"] = json!({"freshness":{"enabled":number("SELECT count(*) FROM slos WHERE enabled=true").ok()}});
        let now = Utc::now();
        let (mut stale, mut max_staleness, mut backfilling) = (0, 0f64, 0);
        if let Ok(mut stmt) = db.prepare("SELECT created_at,computed_at,history_from,last_bucket_at,window_days,gap_from IS NULL FROM slos WHERE enabled=true")
            && let Ok(rows) = stmt.query_map([], |r| {
                let time = |i| r.get::<_, Option<String>>(i);
                let times = [time(1)?, time(2)?, time(3)?];
                Ok((r.get::<_, String>(0)?, times, r.get(4)?, r.get::<_, bool>(5)?))
            })
        {
            for (created, times, days, whole) in rows.flatten() {
                let [computed, history, latest] =
                    times.map(|s| s.and_then(|s| date(&display_date(s)).ok()));
                let window = chrono::Duration::days(days);
                let read = history.zip(latest).is_some_and(|(h, l)| h <= l - window);
                backfilling += i64::from(!whole || !read);
                if let Some(last) = computed.or_else(|| date(&display_date(created)).ok()) {
                    max_staleness =
                        max_staleness.max(((now - last).num_milliseconds() as f64 / 1000.).max(0.));
                }
                if computed.is_none_or(|t| now - t > chrono::Duration::minutes(5)) {
                    stale += 1;
                }
            }
        }
        data["slo"]["freshness"]["stale"] = json!(stale);
        data["slo"]["freshness"]["backfillPending"] = json!(backfilling);
        data["slo"]["freshness"]["maxStalenessSec"] = slo::compute::whole(max_staleness);
        let started = app.health.slo_started.load(Ordering::Relaxed);
        data["slo"]["runningForSec"] = slo::compute::whole(if started > 0 {
            (Utc::now().timestamp_millis() - started) as f64 / 1000.
        } else {
            0.
        });
        data["slo"]["computedTotal"] = json!(app.health.slo_computed.load(Ordering::Relaxed));
        data["slo"]["errorsTotal"] = json!(app.health.slo_errors.load(Ordering::Relaxed));
        data["slo"]["timeoutsTotal"] = json!(app.health.slo_timeouts.load(Ordering::Relaxed));
        data["slo"]["ownedShards"] = json!(if cfg!(feature = "pgch") {
            app.health.slo_owned.load(Ordering::Relaxed)
        } else {
            64
        });
        data["slo"]["instances"] = json!(if cfg!(feature = "pgch") {
            number("SELECT count(DISTINCT owner) FROM slo_shard_leases WHERE expires_at>now()").ok()
        } else {
            Some(1)
        });
        let tick = app.health.slo_tick.guard().clone();
        data["slo"]["lastTickAt"] = json!(
            tick.as_ref()
                .and_then(|t| date(field(t, "at")).ok())
                .map(|t| t.format("%Y-%m-%dT%H:%M:%SZ").to_string())
        );
        data["slo"]["lastTick"] = tick.unwrap_or(Value::Null);
    }
    data["clientMetrics"] = app.client_metrics.guard().health();
    use crate::go_json::order;
    order(
        &mut data,
        &[
            "chReachable",
            "chUptimeSec",
            "partsCount",
            "partsByTable",
            "activeMerges",
            "longestMergeSec",
            "errorsRecent",
            "memoryUsageBytes",
            "memoryTotalBytes",
            "telemetryBackend",
            "droppedRows",
            "droppedRowsTotal",
            "insertFailures",
            "ingestRejected",
            "spanPartitionTimeFallbacks",
            "engine",
            "outbox",
            "synthetics",
            "slo",
            "clientMetrics",
        ],
    );
    if let Some(outbox) = data.get_mut("outbox") {
        order(
            outbox,
            &[
                "pending",
                "sending",
                "oldestPendingAgeSec",
                "failedRows",
                "sentTotal",
                "terminalFailuresTotal",
            ],
        );
    }
    if let Some(synthetics) = data.get_mut("synthetics") {
        order(
            synthetics,
            &[
                "browserMode",
                "queuedRuns",
                "claimedRuns",
                "oldestQueuedAgeSec",
                "checksDown",
                "runnersOnline",
                "executedTotal",
                "missedTotal",
            ],
        );
    }
    if let Some(slo) = data.get_mut("slo") {
        order(
            slo,
            &[
                "computedTotal",
                "errorsTotal",
                "timeoutsTotal",
                "lastTickAt",
                "runningForSec",
                "ownedShards",
                "instances",
                "lastTick",
                "freshness",
            ],
        );
        order(
            &mut slo["freshness"],
            &["enabled", "stale", "maxStalenessSec", "backfillPending"],
        );
    }
    Ok((status, Json(data)))
}
pub fn home(app: &App, p: &str) -> Result {
    let to = Utc::now();
    let from = to - chrono::Duration::days(1);
    let body=json!({"fromDate":from,"toDate":to,"pagination":{"page":1,"pageSize":10},"orderBy":"last_seen","searchType":"issues"}).to_string();
    monitoring::request_attr("project_id", p);
    let failing = monitoring::error_context("error loading recent issues");
    let mut recent = monitoring::spanned("loading recent issues", &[], || {
        issues::list(app, "exception-stack-traces", body.as_bytes(), p, false)
    })?["data"]
        .take();
    for item in recent.as_array_mut().into_iter().flatten() {
        item.as_object_mut().unwrap().shift_remove("hourlyTrend");
    }
    drop(failing);
    let _failing = monitoring::error_context("error loading worst endpoints");
    let endpoints = monitoring::spanned("loading worst endpoints", &[], || {
        groups::worst(app, p, from, to)
    })?;
    let mut has_data = recent.as_array().is_some_and(|r| !r.is_empty()) || !endpoints.is_null();
    if !has_data {
        let _checking = monitoring::span("checking project data");
        let created=app.read()?.query_row("SELECT o.created_at FROM organizations o JOIN projects p ON p.organization_id=o.id WHERE p.id=?",[p],|r|r.get::<_,String>(0))?;
        has_data = date(&display_date(created))? <= to - chrono::Duration::hours(72);
        if !has_data {
            // A failed check must not replace a working home page with the setup guide.
            has_data = stored(app, p, to).unwrap_or_else(|e| {
                monitoring::capture_error(
                    &format!("dashboard overview: checking whether project {p} has data"),
                    &e.1,
                );
                true
            });
        }
    }
    Ok(json!({"recentIssues":recent,"worstEndpoints":endpoints,"hasData":has_data}))
}
/// Whether the project reported anything in the days its setup guide may show.
fn stored(app: &App, p: &str, to: DateTime<Utc>) -> Result<bool> {
    let db = app.view(Some(Instant::now() + Duration::from_secs(10)))?;
    for (table, name) in [
        ("endpoints_v2", "dashboard.count_endpoints"),
        ("exceptions_v2", "dashboard.count_exceptions"),
    ] {
        let _counting = monitoring::span(name);
        let mut stmt = db.prepare(&format!(
            "SELECT 1 FROM {table} WHERE project_id=? AND recorded_at BETWEEN ? AND ? LIMIT 1"
        ))?;
        let found = stmt
            .query(bind![p, stamp(to - chrono::Duration::hours(72)), stamp(to)])?
            .next()?
            .is_some();
        monitoring::attr("dashboard.found", &found.to_string());
        if found {
            return Ok(true);
        }
    }
    Ok(false)
}
const METRICS: [(&str, &str, &str, &str, f64, f64); 11] = [
    ("requests", "Requests", "count", "", 100., 10.),
    ("exceptions", "Exceptions", "count", "", 10., 50.),
    (
        "avg_response_time",
        "Avg Response Time (ms)",
        "ms",
        "",
        200.,
        500.,
    ),
    ("error_rate", "Error Rate (%)", "%", "", 2., 5.),
    ("cpu_usage", "CPU Usage (%)", "%", "cpu.used_pcnt", 70., 90.),
    (
        "memory_usage",
        "Memory Usage (MB)",
        "MB",
        "mem.used",
        700.,
        900.,
    ),
    (
        "memory_total",
        "Total Memory (MB)",
        "MB",
        "mem.total",
        f64::MAX,
        f64::MAX,
    ),
    (
        "go_routines",
        "Go Routines",
        "",
        "go.go_routines",
        5000.,
        10000.,
    ),
    (
        "heap_objects",
        "Heap Objects",
        "",
        "go.heap_objects",
        500000.,
        1000000.,
    ),
    ("num_gc", "GC Cycles", "", "go.num_gc", f64::MAX, f64::MAX),
    (
        "gc_pause",
        "GC Pause (ms)",
        "ms",
        "go.gc_pause",
        f64::MAX,
        f64::MAX,
    ),
];
#[derive(Default, Clone)]
struct Average(f64, i64);
impl Average {
    fn add(&mut self, v: f64, n: i64) {
        self.0 += v * n as f64;
        self.1 += n
    }
    fn get(&self) -> f64 {
        self.0 / self.1.max(1) as f64
    }
}
type Points = BTreeMap<i64, Average>;
type Series = BTreeMap<String, Points>;
fn time(t: i64) -> Value {
    json!(DateTime::from_timestamp(t, 0))
}
fn trend(points: &Points) -> Vec<Value> {
    points
        .iter()
        .map(|(t, v)| json!({"timestamp":time(*t),"value":v.get()}))
        .collect()
}
fn change(v: f64, prev: f64) -> f64 {
    if prev > 0. {
        100. * (v - prev) / prev
    } else {
        0.
    }
}
fn server_key() -> &'static str {
    if cfg!(feature = "pgch") {
        "tags['server_name']"
    } else if cfg!(feature = "duckdb") {
        "json_extract_string(tags,'$.server_name')"
    } else {
        "json_extract(tags,'$.server_name')"
    }
}
struct Snapshot {
    series: Vec<Series>,
    values: [Average; 11],
    servers: BTreeSet<String>,
}
fn snapshot(
    db: &telemetry::Connection,
    p: &str,
    from: DateTime<Utc>,
    to: DateTime<Utc>,
    step: i64,
    filter: &str,
) -> Result<Snapshot> {
    let mut data = Snapshot {
        series: vec![Series::new(); 11],
        values: Default::default(),
        servers: Default::default(),
    };
    let from = stamp(from);
    let to = stamp(to);
    let bucket = telemetry::bucket(step);
    for (table, cols) in [
        (
            "endpoints_v2",
            "COUNT(*),AVG(CASE WHEN is_stream=0 THEN duration END)/1000000.,AVG(CASE WHEN status_code>=500 THEN 100. ELSE 0. END)",
        ),
        ("exceptions_v2", "COUNT(*)"),
    ] {
        let sql = format!(
            "SELECT {bucket} AS slot,{cols} FROM {table} WHERE project_id=? AND recorded_at BETWEEN ? AND ? GROUP BY slot ORDER BY slot"
        );
        let mut stmt = db.prepare(&sql)?;
        let mut rows = stmt.query(bind![p, from, to])?;
        while let Some(row) = rows.next()? {
            let at: i64 = row.get(0)?;
            let count = row.get::<_, i64>(1)? as f64;
            let index = usize::from(table == "exceptions_v2");
            data.values[index].0 += count;
            data.values[index].1 = 1;
            data.series[index]
                .entry(String::new())
                .or_default()
                .insert(at, Average(count, 1));
            if index == 0 {
                for i in [2, 3] {
                    if let Some(v) = row.get::<_, Option<f64>>(i)? {
                        data.series[i]
                            .entry(String::new())
                            .or_default()
                            .insert(at, Average(v, 1));
                        data.values[i].add(v, 1)
                    }
                }
            }
        }
    }
    let sql = format!(
        "SELECT {bucket} AS slot,name,{} AS server,AVG(value),COUNT(*) FROM metric_points WHERE project_id=? AND recorded_at BETWEEN ? AND ? GROUP BY slot,name,server ORDER BY slot",
        server_key()
    );
    let mut stmt = db.prepare(&sql)?;
    let mut rows = stmt.query(bind![p, from, to])?;
    while let Some(row) = rows.next()? {
        let host = row.get::<_, Option<String>>(2)?.unwrap_or_default();
        if !host.is_empty() {
            data.servers.insert(host.clone());
        }
        let name = row.get::<_, String>(1)?;
        let Some(i) = METRICS.iter().position(|v| v.3 == name && !name.is_empty()) else {
            continue;
        };
        let v = row.get::<_, f64>(3)? / if i == 10 { 1e6 } else { 1. };
        let n = row.get(4)?;
        data.values[i].add(v, n);
        if filter.is_empty() || filter.split(',').any(|s| s == host) {
            data.series[i]
                .entry(host)
                .or_default()
                .entry(row.get(0)?)
                .or_default()
                .add(v, n);
        }
    }
    Ok(data)
}
pub fn metrics(app: &App, c: &Call, p: &str) -> Result {
    let now = Utc::now();
    let from = date(get(&c.query, "fromDate")).unwrap_or(now - chrono::Duration::days(1));
    let to = date(get(&c.query, "toDate")).unwrap_or(now);
    let step = match (to - from).num_hours() {
        ..2 => 60,
        2..12 => 300,
        12..48 => 900,
        48..168 => 3600,
        _ => 14400,
    };
    let db = app.view(None)?;
    let current = snapshot(&db, p, from, to, step, get(&c.query, "servers"))?;
    let prev = snapshot(
        &db,
        p,
        from.checked_sub_signed(to - from).ok_or_else(invalid)?,
        from,
        step,
        "",
    )?;
    if c.path == "stats" {
        let mut result = json!({});
        for (i, key, span) in [
            (0, "requests", "loading requests stats"),
            (1, "exceptions", "loading exceptions stats"),
            (5, "memoryUsage", "loading ram usage"),
            (4, "cpuUsage", "loading cpu usage"),
        ] {
            let _loading = monitoring::span(span);
            let (a, b) = (current.values[i].get(), prev.values[i].get());
            result[key] = json!({"current":a,"previous":b,"percentChange":change(a,b)});
        }
        return Ok(result);
    }
    let mut metrics = vec![];
    for i in match c.path.as_str() {
        "metrics/application" => 7..11,
        "metrics/stats" => 0..4,
        "metrics/server" => 4..7,
        _ => 0..11,
    } {
        let (id, name, unit, _, warning, critical) = METRICS[i];
        let _loading = monitoring::span(
            [
                "loading requests trend",
                "loading exceptions trend",
                "loading avg response time",
                "loading error rate",
                "loading cpu usage",
                "loading memory usage",
                "loading total memory",
                "loading go routines",
                "loading heap objects",
                "loading gc cycles",
                "loading gc pause",
            ][i],
        );
        let mut servers = vec![];
        let mut points = Points::new();
        let mut last = Average::default();
        for (server, values) in &current.series[i] {
            let value = values.last_key_value().unwrap().1.get();
            last.add(value, 1);
            for (&t, v) in values {
                points.entry(t).or_default().add(v.get(), 1)
            }
            if i >= 4 {
                servers.push(json!({"serverName":server,"value":value,"trend":trend(values)}))
            }
        }
        let v = if i < 2 {
            current.values[i].get()
        } else {
            last.get()
        };
        let status = if if i == 0 { v < critical } else { v > critical } {
            "critical"
        } else if if i == 0 { v < warning } else { v > warning } {
            "warning"
        } else {
            "healthy"
        };
        let mut item = json!({"id":id,"name":name,"value":v,"unit":unit,"trend":trend(&points)});
        if !servers.is_empty() {
            item["servers"] = json!(servers)
        } else if i >= 4 {
            item["trend"] = Value::Null
        }
        item["change24h"] = json!(change(v, prev.values[i].get()));
        item["status"] = json!(status);
        metrics.push(item)
    }
    if c.path == "metrics/stats" {
        return Ok(json!({"metrics":metrics,"lastUpdated":now}));
    }
    Ok(
        json!({"metrics":metrics,"availableServers":go_list(current.servers.into_iter().map(Value::from).collect()),"lastUpdated":now}),
    )
}
pub fn org_path(c: &Call) -> bool {
    matches!(
        (
            c.method.as_str(),
            c.path.split('/').collect::<Vec<_>>().as_slice()
        ),
        ("GET", ["organizations", _, "overview", "servers"])
            | ("POST", ["organizations", _, "overview", "issues"])
    )
}
// The listing itself lives in monitor::status; this is the body check Go runs first.
pub fn incidents(app: &App, c: &Call, user: i64) -> Result<()> {
    use monitor::paging::{instant, string};
    let parts = c.path.split('/').collect::<Vec<_>>();
    let ["organizations", org, "overview", "incidents"] = parts[..] else {
        return Ok(());
    };
    let member = match org.parse::<i64>() {
        Ok(org) => members::role(&*app.read()?, org, user)?.is_some(),
        Err(_) => false,
    };
    if c.method != "POST" || !member {
        return Ok(());
    }
    let input: Value = decode(&c.body).map_err(|_| invalid())?;
    if !(input.is_object() || input.is_null()) {
        return Err(invalid());
    }
    string(&input, "search")?;
    let from = instant(&input, "fromDate")?;
    let to = instant(&input, "toDate")?;
    serde_json::from_value::<groups::Page>(input["pagination"].clone())
        .map_err(|_| invalid())?
        .offset()?;
    if let (Some(from), Some(to)) = (from, to)
        && to < from
    {
        return Err(validation(
            "The end of the range must not be before its start",
        ));
    }
    Ok(())
}
pub fn organization(app: &App, c: &Call, user: i64) -> Result {
    let org = c
        .path
        .split('/')
        .nth(1)
        .unwrap()
        .parse::<i64>()
        .map_err(|_| invalid())?;
    let projects = {
        let db = app.read()?;
        if members::role(&db, org, user)?.is_none() {
            return Err(err(403, "Access denied"));
        }
        db.prepare("SELECT p.id,p.name,(SELECT d.id FROM dashboards d JOIN project_dashboards a ON d.id=a.dashboard_id WHERE a.project_id=p.id AND d.template_key='traceway-otel-agent' ORDER BY a.position,d.id LIMIT 1) FROM projects p WHERE p.organization_id=? ORDER BY p.name")?.query_map([org],|r|Ok((r.get::<_,String>(0)?,r.get::<_,String>(1)?,r.get::<_,Option<i64>>(2)?)))?.collect::<rusqlite::Result<Vec<_>>>()?
    };
    let mut partial = false;
    let mut data = vec![];
    if c.method == "GET" {
        let now = Utc::now();
        for (p, name, dashboard) in projects {
            let loaded =
                monitoring::spanned(&format!("org overview servers: project {p}"), &[], || {
                    servers(app, &p, &name, dashboard, now)
                });
            match loaded {
                Ok(rows) => data.extend(rows),
                Err(e) => {
                    monitoring::capture_error(
                        &format!("failed to load server metrics for project {p}"),
                        &e.1,
                    );
                    partial = true
                }
            }
        }
        data.sort_by_cached_key(|s: &Value| {
            std::cmp::Reverse(date(field(s, "lastReportedAt")).ok())
        });
        return Ok(json!({"partial":partial,"refreshedAt":now,"servers":data}));
    }
    use monitor::paging::{instant, string, zero};
    let input: Value = decode(&c.body).map_err(|_| invalid())?;
    if !(input.is_object() || input.is_null()) {
        return Err(invalid());
    }
    let from = instant(&input, "fromDate")?.unwrap_or_else(zero);
    let to = instant(&input, "toDate")?.unwrap_or_else(zero);
    let mut req = json!({"fromDate":stamp(from),"toDate":stamp(to)});
    for key in ["search", "searchType"] {
        req[key] = json!(string(&input, key)?);
    }
    let order = string(&input, "orderBy")?;
    let (key, order) = match order.trim_end_matches("_asc") {
        "first_seen" => ("firstSeen", order),
        "last_seen" => ("lastSeen", order),
        "count" => ("count", order),
        _ => ("lastSeen", "last_seen"),
    };
    req["orderBy"] = json!(order);
    let page: groups::Page =
        serde_json::from_value(input["pagination"].clone()).map_err(|_| invalid())?;
    let offset = page.offset()?;
    if to < from {
        return Err(validation(
            "The end of the range must not be before its start",
        ));
    }
    if page.page > 1000 / page.page_size {
        return Err(validation(
            "Only the first 1000 issues can be paged; narrow the time range or search",
        ));
    }
    req["pagination"] = json!({"page":1,"pageSize":offset+page.page_size});
    let body = req.to_string();
    let mut total = 0;
    for (p, name, _) in projects {
        let listed = monitoring::spanned(&format!("org overview issues: project {p}"), &[], || {
            issues::list(app, "exception-stack-traces", body.as_bytes(), &p, true)
        });
        match listed {
            Ok(mut result) => {
                total += result["pagination"]["total"].as_u64().unwrap_or_default() as usize;
                let rows = result["data"].as_array_mut().map(std::mem::take);
                for mut item in rows.unwrap_or_default() {
                    item["projectId"] = json!(p);
                    item["projectName"] = json!(name);
                    data.push(item)
                }
            }
            Err(e) if e.0 < 500 => return Err(e),
            Err(e) => {
                monitoring::capture_error(&format!("failed to load issues for project {p}"), &e.1);
                partial = true
            }
        }
    }
    data.sort_by_cached_key(|v| {
        let seen = date(field(v, key)).map_or(0, |t| t.timestamp_micros());
        let rank = v[key].as_i64().unwrap_or(seen);
        let rank = if order.ends_with("_asc") { rank } else { -rank };
        let tie = ["exceptionHash", "projectId"].map(|k| field(v, k).to_owned());
        (rank, tie)
    });
    let mut data: Vec<Value> = data.into_iter().skip(offset).take(page.page_size).collect();
    // Go reads the trends of the page's issues only, a project at a time.
    let mut projects = BTreeMap::<String, Vec<String>>::new();
    for item in &data {
        projects
            .entry(field(item, "projectId").into())
            .or_default()
            .push(field(item, "exceptionHash").into());
    }
    for (p, hashes) in projects {
        let read = monitoring::spanned(
            &format!("org overview issue trends: project {p}"),
            &[],
            || {
                let hashes: Vec<&str> = hashes.iter().map(String::as_str).collect();
                issues::hourly(&*app.view(None)?, &p, &hashes)
            },
        );
        match read {
            Ok(trends) => {
                for item in data.iter_mut().filter(|i| field(i, "projectId") == p) {
                    if let Some(points) = trends.get(field(item, "exceptionHash")) {
                        // Go's row embeds the group, whose hourlyTrend comes before the project.
                        let row = item.as_object_mut().unwrap();
                        let project = row.shift_remove("projectId");
                        let name = row.shift_remove("projectName");
                        row.insert("hourlyTrend".into(), json!(points));
                        row.extend(
                            [("projectId".into(), project), ("projectName".into(), name)]
                                .into_iter()
                                .filter_map(|(k, v)| Some((k, v?))),
                        );
                    }
                }
            }
            Err(e) => {
                monitoring::capture_error(
                    &format!("failed to load issue trends for project {p}"),
                    &e.1,
                );
                partial = true
            }
        }
    }
    let mut pagination = page.response(total);
    pagination["totalPages"] = json!(total.div_ceil(page.page_size).min(1000 / page.page_size));
    Ok(json!({"data":data,"pagination":pagination,"partial":partial}))
}
const HOST_FIELDS: [(&str, &str); 9] = [
    ("hostName", "host.name"),
    ("hostId", "host.id"),
    ("hostArch", "host.arch"),
    ("osType", "os.type"),
    ("osDescription", "os.description"),
    ("cloudProvider", "cloud.provider"),
    ("cloudRegion", "cloud.region"),
    ("k8sClusterName", "k8s.cluster.name"),
    ("k8sNodeName", "k8s.node.name"),
];
/// The latest report of a CPU metric: what lists a server, dates it and describes its host.
type Report = Option<(String, Value)>;
#[derive(Default)]
struct Host {
    otel: Report,
    sdk: Report,
    points: BTreeMap<&'static str, Points>,
    // The last value of each minute of `system.network.io`, a counter per direction and device.
    network: BTreeMap<(String, String), BTreeMap<i64, f64>>,
}
impl Host {
    fn last(&self, key: &str) -> Option<f64> {
        let (_, value) = self.points.get(key)?.last_key_value()?;
        Some(value.get())
    }
    fn rate(&self, direction: &str) -> Option<f64> {
        let devices = self.network.iter().filter(|((d, _), _)| d == direction);
        let rates = devices.filter_map(|(_, minutes)| {
            let mut latest = minutes.iter().rev();
            let ((b, x), (a, y)) = (latest.next()?, latest.next()?);
            Some((x - y).max(0.) / (60 * (b - a)) as f64)
        });
        rates.reduce(|a, b| a + b)
    }
}
/// A fraction, or what some collectors already send as a percentage.
fn percent(v: f64) -> f64 {
    (if v <= 1. { v * 100. } else { v }).clamp(0., 100.)
}
fn servers(
    app: &App,
    p: &str,
    name: &str,
    dashboard: Option<i64>,
    now: DateTime<Utc>,
) -> Result<Vec<Value>> {
    let db = app.view(None)?;
    let mut stmt=db.prepare(&format!("SELECT {},name,tags,value,recorded_at FROM metric_points WHERE project_id=? AND recorded_at BETWEEN ? AND ? AND name IN ('cpu.used_pcnt','mem.total','mem.used','system.cpu.utilization','system.memory.utilization','system.filesystem.utilization','system.network.io') ORDER BY metric_points.recorded_at",telemetry::epoch("recorded_at")))?;
    let mut rows = stmt.query(bind![
        p,
        stamp(now - chrono::Duration::minutes(30)),
        stamp(now)
    ])?;
    let mut hosts = BTreeMap::<String, Host>::new();
    while let Some(row) = rows.next()? {
        let tags: Value = row.get::<_, crate::go_json::Column>(2)?.0;
        let server = field(&tags, "server_name");
        if server.is_empty() {
            continue;
        }
        let t = row.get::<_, i64>(0)?;
        let v = row.get::<_, f64>(3)?;
        let host = hosts.entry(server.into()).or_default();
        let key = match row.get::<_, String>(1)?.as_str() {
            "system.cpu.utilization" => {
                let idle = tags["state"] == "idle";
                host.otel = Some((display_date(row.get(4)?), tags));
                if !idle {
                    continue;
                }
                "idle"
            }
            "cpu.used_pcnt" => {
                host.sdk = Some((display_date(row.get(4)?), tags));
                "cpu"
            }
            "system.memory.utilization" if tags["state"] == "used" => "memory",
            "system.filesystem.utilization" if tags["mode"] == "rw" => "rw",
            "system.filesystem.utilization" => "fs",
            // The current minute is not over: its last value is not known yet.
            "system.network.io" if t / 60 < now.timestamp() / 60 => {
                let series = ["direction", "device"].map(|k| field(&tags, k).to_owned());
                let minutes = host.network.entry(series.into()).or_default();
                minutes.insert(t / 60, v);
                continue;
            }
            "mem.total" => "mem.total",
            "mem.used" => "mem.used",
            _ => continue,
        };
        let points = host.points.entry(key).or_default();
        let avg = points.entry(t.div_euclid(120) * 120).or_default();
        if matches!(key, "rw" | "fs") {
            *avg = Average(if avg.1 == 0 { v } else { avg.0.max(v) }, 1)
        } else {
            avg.add(v, 1)
        }
    }
    let mut result = vec![];
    for (server, h) in hosts {
        let otel = h.otel.is_some();
        let Some((mut seen, tags)) = h.otel.clone().or_else(|| h.sdk.clone()) else {
            continue;
        };
        let mut item = json!({"serverName":server,"projectId":p,"projectName":name,"cpuPct":null,"memoryPct":null,"diskPct":null,
            "networkRxBps":null,"networkTxBps":null,"lastReportedAt":null,"trend":[],"telemetrySource":if otel{"otel"}else{"sdk"},"dashboardId":dashboard});
        if otel {
            let mut idle = h.points.get("idle").cloned().unwrap_or_default();
            for v in idle.values_mut() {
                *v = Average(100. - percent(v.get()), 1)
            }
            item["cpuPct"] = json!(idle.last_key_value().map(|(_, v)| v.get()));
            item["trend"] = json!(trend(&idle));
            item["memoryPct"] = json!(h.last("memory").map(percent));
            item["diskPct"] = json!(h.last("rw").or_else(|| h.last("fs")).map(percent));
            item["networkRxBps"] = json!(h.rate("receive"));
            item["networkTxBps"] = json!(h.rate("transmit"));
        }
        if let Some((at, _)) = &h.sdk {
            if date(at)? > date(&seen)? {
                seen = at.clone()
            }
            if item["cpuPct"].is_null() {
                item["trend"] = json!(h.points.get("cpu").map(trend));
                item["cpuPct"] = json!(h.last("cpu").map(|v| v.clamp(0., 100.)));
            }
            let total = h.last("mem.total").filter(|n| *n > 0.);
            if item["memoryPct"].is_null()
                && let Some((used, total)) = h.last("mem.used").zip(total)
            {
                item["memoryPct"] = json!((used / total * 100.).clamp(0., 100.))
            }
        }
        item["lastReportedAt"] = json!(seen);
        for (k, label) in HOST_FIELDS {
            item[k] = json!(field(&tags, label))
        }
        result.push(item)
    }
    Ok(result)
}
