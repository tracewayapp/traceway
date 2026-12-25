//! What this server and its stores are up to: the deep health report and the gauges.

use std::sync::{
    Mutex,
    atomic::{AtomicI64, AtomicU64, Ordering},
};

use chrono::Utc;
use serde_json::{Value, json};

use crate::{
    Connection, app::App, error::Result, monitoring, repositories::transactional::backlog,
    synthetics::browser, time::date, unwind::Lock,
};

/// What the workers of this server did since it started.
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
    /// When the pass over the SLOs that is running began, in milliseconds, or 0.
    pub slo_started: AtomicI64,
    pub slo_tick: Mutex<Option<Value>>,
}

const BACKEND: &str = if cfg!(feature = "pgch") {
    "clickhouse"
} else if cfg!(feature = "duckdb") {
    "duckdb"
} else {
    "sqlite"
};

pub fn snapshot(app: &App) -> Result<Value> {
    let health = &app.health;
    let mut report = json!({
        "telemetryBackend": BACKEND,
        "chReachable": false,
        "chUptimeSec": 0,
        "partsCount": 0,
        "activeMerges": 0,
        "longestMergeSec": 0,
        "droppedRows": {},
        "droppedRowsTotal": 0,
        "insertFailures": count(&health.failures),
        "spanPartitionTimeFallbacks": count(&health.span_fallback),
        "ingestRejected": count(&app.gate.rejected),
        "clientMetrics": app.client_metrics.guard().health(),
    });
    #[cfg(feature = "pgch")]
    clickhouse(app, &mut report);
    #[cfg(feature = "duckdb")]
    {
        report["engine"] = duckdb(app)?;
    }
    if let Ok(db) = app.read() {
        for (name, section) in [
            ("outbox", outbox(&db, health)),
            ("synthetics", synthetics(&db, health)),
            ("slo", slos(&db, health)),
        ] {
            match section {
                Ok(section) => report[name] = section,
                Err(e) => {
                    let context = format!("failed to load {name} health");
                    monitoring::capture_error(&context, e.to_string());
                }
            }
        }
    }
    Ok(report)
}

/// Whether the store of the telemetry is another process and does not answer.
pub fn is_store_down(report: &Value) -> bool {
    // The other stores are part of this process.
    cfg!(feature = "pgch") && report["chReachable"] == false
}

fn count(counter: &AtomicU64) -> u64 {
    counter.load(Ordering::Relaxed)
}

/// Fills in what ClickHouse tells about itself. A part it does not tell is left as it is.
#[cfg(feature = "pgch")]
fn clickhouse(app: &App, report: &mut Value) {
    let until = std::time::Instant::now() + std::time::Duration::from_secs(5);
    let Ok(db) = app.view(Some(until)) else {
        return;
    };
    let Ok(uptime) = db.query_row("SELECT uptime()", [], |r| r.get::<_, i64>(0)) else {
        return;
    };
    report["chReachable"] = json!(true);
    report["chUptimeSec"] = json!(uptime);
    let list = |sql: &str, read: fn(&crate::db::telemetry::Row) -> Result<Value>| {
        crate::db::telemetry::collect(&db, sql, [""; 0], read).unwrap_or_default()
    };
    let parts = list(
        "SELECT table,toInt64(sum(rows>0)) AS parts FROM system.parts WHERE active GROUP BY table ORDER BY parts DESC",
        |r| Ok(json!({"table": r.get::<_, String>(0)?, "parts": r.get::<_, i64>(1)?})),
    );
    if !parts.is_empty() {
        let count = parts.iter().filter_map(|part| part["parts"].as_i64());
        report["partsCount"] = json!(count.sum::<i64>());
        report["partsByTable"] = json!(parts);
    }
    let merges = "SELECT count(),coalesce(max(elapsed),0) FROM system.merges";
    if let Ok((merges, longest)) = db.query_row(merges, [], |r| {
        Ok((r.get::<_, i64>(0)?, r.get::<_, f64>(1)?))
    }) {
        report["activeMerges"] = json!(merges);
        report["longestMergeSec"] = json!(longest);
    }
    let errors = list(
        "SELECT name,value,toString(last_error_time) FROM system.errors WHERE value>0 ORDER BY last_error_time DESC LIMIT 20",
        |r| {
            let (name, value): (String, i64) = (r.get(0)?, r.get(1)?);
            Ok(json!({"name": name, "value": value, "lastErrorTime": r.get::<_, String>(2)?}))
        },
    );
    if !errors.is_empty() {
        report["errorsRecent"] = json!(errors);
    }
    for (name, metric) in [
        ("memoryUsageBytes", "MemoryResident"),
        ("memoryTotalBytes", "OSMemoryTotal"),
    ] {
        let sql = "SELECT toInt64(value) FROM system.asynchronous_metrics WHERE metric=?";
        if let Ok(bytes) = db.query_row(sql, [metric], |r| r.get::<_, i64>(0))
            && bytes != 0
        {
            report[name] = json!(bytes);
        }
    }
}

#[cfg(feature = "duckdb")]
fn duckdb(app: &App) -> Result<Value> {
    let path = crate::server::sqlite_path();
    let path = path.strip_suffix(".db").unwrap_or(&path);
    let path = format!("{path}_telemetry.duckdb");
    let size = |name: &str| std::fs::metadata(name).map_or(0, |file| file.len());
    let memory = app.view(None)?.query_row(
        "SELECT CAST(SUM(memory_usage_bytes) AS BIGINT) FROM duckdb_memory()",
        [],
        |r| r.get::<_, i64>(0),
    );
    let (in_use, waits, wait_ms) = monitoring::TELEMETRY_POOL.stats(&app.telemetry);
    Ok(json!({
        "dbSizeBytes": size(&path),
        "walSizeBytes": size(&format!("{path}.wal")),
        "memoryUsedBytes": memory.unwrap_or(0),
        "readPoolInUse": in_use,
        "readPoolWaitCount": waits,
        "readPoolWaitMs": wait_ms,
    }))
}

fn outbox(db: &Connection, health: &Health) -> rusqlite::Result<Value> {
    let outbox = backlog::outbox(db)?;
    Ok(json!({
        "pending": outbox.pending,
        "sending": outbox.sending,
        "oldestPendingAgeSec": outbox.oldest_pending,
        "failedRows": outbox.failed,
        "sentTotal": count(&health.sent),
        "terminalFailuresTotal": count(&health.terminal),
    }))
}

fn synthetics(db: &Connection, health: &Health) -> rusqlite::Result<Value> {
    let checks = backlog::checks(db)?;
    Ok(json!({
        "browserMode": browser::mode(),
        "queuedRuns": checks.queued,
        "claimedRuns": checks.claimed,
        "oldestQueuedAgeSec": checks.oldest_queued,
        "checksDown": checks.down,
        "runnersOnline": checks.runners_online,
        "executedTotal": count(&health.executed),
        "missedTotal": count(&health.missed),
    }))
}

fn slos(db: &Connection, health: &Health) -> rusqlite::Result<Value> {
    let (owned, instances) = if cfg!(feature = "pgch") {
        (count(&health.slo_owned), backlog::slo_instances(db).ok())
    } else {
        (64, Some(1))
    };
    let started = health.slo_started.load(Ordering::Relaxed);
    let running = if started > 0 {
        Utc::now().timestamp_millis() - started
    } else {
        0
    };
    let tick = health.slo_tick.guard().clone();
    let ticked = tick
        .as_ref()
        .and_then(|tick| date(tick["at"].as_str()?).ok());
    Ok(json!({
        "freshness": backlog::freshness(db)?,
        "runningForSec": running as f64 / 1000.,
        "computedTotal": count(&health.slo_computed),
        "errorsTotal": count(&health.slo_errors),
        "timeoutsTotal": count(&health.slo_timeouts),
        "ownedShards": owned,
        "instances": instances,
        "lastTickAt": ticked.map(|at| at.format("%Y-%m-%dT%H:%M:%SZ").to_string()),
        "lastTick": tick,
    }))
}
