use super::*;
use std::{
    fs,
    path::Path,
    time::{Duration, SystemTime},
};

fn days(key: &str) -> i64 {
    env::var(key)
        .ok()
        .and_then(|v| v.trim().parse::<i64>().ok())
        .filter(|v| *v >= 0)
        .unwrap_or(30)
}

fn accounts(app: &App) -> Result<()> {
    let now = Utc::now();
    let cutoff = |days| stamp(now - chrono::Duration::days(days));
    let mut db = app.db()?;
    let tx = db.transaction()?;
    for table in [
        "device_authorizations",
        "authorization_codes",
        "oauth_sessions",
        "setup_tokens",
    ] {
        tx.execute(
            &format!("DELETE FROM {table} WHERE expires_at < ?"),
            [cutoff(0)],
        )?;
    }
    tx.execute(
        "DELETE FROM personal_access_tokens WHERE revoked=true OR expires_at < ?",
        [cutoff(0)],
    )?;
    tx.execute("DELETE FROM refresh_tokens WHERE revoked=true OR expires_at < ? OR (used=true AND used_at < ?)",params![cutoff(0),cutoff(30)])?;
    tx.execute("DELETE FROM oauth_clients WHERE created_at < ? AND NOT EXISTS (SELECT 1 FROM refresh_tokens WHERE refresh_tokens.client_id=oauth_clients.id) AND NOT EXISTS (SELECT 1 FROM authorization_codes WHERE authorization_codes.client_id=oauth_clients.id)",[cutoff(30)])?;
    tx.execute("DELETE FROM setup_plans WHERE (status <> 'pending' AND decided_at < ?) OR (status = 'pending' AND created_at < ?)",params![cutoff(7),cutoff(1)])?;
    tx.execute(
        "DELETE FROM agent_write_events WHERE created_at < ?",
        [cutoff(90)],
    )?;
    tx.execute("DELETE FROM notification_outbox WHERE (status IN ('sent','cancelled') AND created_at < ?) OR (status='failed' AND created_at < ?)",params![cutoff(7),cutoff(30)])?;
    tx.commit()?;
    Ok(())
}

fn clean(path: &Path, cutoff: SystemTime) -> std::io::Result<()> {
    let meta = path.symlink_metadata()?;
    if meta.is_symlink() {
        return Ok(());
    }
    if meta.is_dir() {
        for entry in fs::read_dir(path)? {
            let child = entry?.path();
            if let Err(e) = clean(&child, cutoff) {
                eprintln!("storage retention failed: {e}")
            }
            // Only empty directories can be removed. Never follow a symlink.
            if child.symlink_metadata().is_ok_and(|m| m.is_dir()) {
                let _ = fs::remove_dir(child);
            }
        }
    } else if meta.is_file() && meta.modified()? < cutoff {
        fs::remove_file(path)?;
    }
    Ok(())
}
fn files() {
    if env::var("STORAGE_TYPE").is_ok_and(|s| !matches!(s.as_str(), "" | "local")) {
        return;
    }
    let root = env::var("STORAGE_PATH")
        .ok()
        .filter(|s| !s.is_empty())
        .unwrap_or("storage".into());
    let Ok(root) = fs::canonicalize(root) else {
        return;
    };
    if root.parent().is_none() {
        return;
    }
    for (name, key) in [
        ("recordings", "SESSION_RECORDING_RETENTION_DAYS"),
        ("synthetics", "SYNTHETICS_SCREENSHOT_RETENTION_DAYS"),
        ("profiles", "PROFILE_RETENTION_DAYS"),
    ] {
        if name == "profiles" && env::var("PROFILE_ARCHIVE_RAW").as_deref() != Ok("true") {
            continue;
        }
        let age = days(key) as u64;
        let path = root.join(name);
        if age > 0
            && path.symlink_metadata().is_ok_and(|m| m.is_dir())
            && let Some(cutoff) =
                SystemTime::now().checked_sub(Duration::from_secs(age.saturating_mul(86400)))
            && let Err(e) = clean(&path, cutoff)
        {
            eprintln!("{name} retention failed: {e}")
        }
    }
}

#[cfg(not(feature = "pgch"))]
fn cap_logs(app: &App) -> Result<()> {
    if let Some(n) = env::var("LOG_RECORDS_MAX_ROWS")
        .ok()
        .and_then(|v| v.trim().parse::<i64>().ok())
        .filter(|n| *n > 0)
    {
        app.store()?.execute("DELETE FROM log_records WHERE timestamp < (SELECT timestamp FROM log_records ORDER BY timestamp DESC LIMIT 1 OFFSET ?)",[n-1])?;
    }
    Ok(())
}

#[cfg(not(feature = "pgch"))]
fn prune(app: &App) -> Result<()> {
    let age = if cfg!(feature = "duckdb")
        && env::var("DUCKDB_RETENTION_DAYS").is_ok_and(|v| !v.trim().is_empty())
    {
        days("DUCKDB_RETENTION_DAYS")
    } else {
        days("SQLITE_RETENTION_DAYS")
    };
    if age > 0
        && let Some(limit) = Utc::now().checked_sub_days(chrono::Days::new(age as u64))
    {
        for table in [
            "endpoints_v2",
            "tasks_v2",
            "exceptions_v2",
            "spans_v2",
            "ai_traces_v2",
            "endpoints",
            "tasks",
            "exception_stack_traces",
            "spans",
            "metric_points",
            "metric_histograms",
            "metric_exemplars",
            "session_recordings",
            "fired_notifications",
            "check_results",
            "ai_traces",
            "log_records",
            "sessions",
            "profiling_samples",
            "profiles",
            "profiling_stacks",
        ] {
            let col = match table {
                "log_records" => "timestamp",
                "sessions" => "started_at",
                "profiling_samples" => "start_time",
                "profiling_stacks" => "last_seen",
                "fired_notifications" => "fired_at",
                _ => "recorded_at",
            };
            if let Err(e) = app.store()?.execute(
                &format!("DELETE FROM {table} WHERE {col} < ?"),
                [stamp(limit)],
            ) {
                eprintln!("retention of {table} failed: {e}")
            }
        }
        app.store()?.execute(
            "DELETE FROM session_recording_reasons WHERE fired_at < ?",
            [limit.timestamp_millis()],
        )?;
    }
    while compact(app)? {}
    #[cfg(feature = "duckdb")]
    app.store()?.execute_batch("CHECKPOINT")?;
    #[cfg(not(feature = "duckdb"))]
    app.store()?.execute_batch(
        "PRAGMA incremental_vacuum;PRAGMA optimize;PRAGMA wal_checkpoint(TRUNCATE)",
    )?;
    Ok(())
}

#[cfg(not(feature = "pgch"))]
fn compact(app: &App) -> Result<bool> {
    use metrics::histogram::Histogram;
    let hour = |seconds: i64| seconds.div_euclid(3600) * 3600;
    let cutoff = hour(Utc::now().timestamp()) - 6 * 3600;
    let mut db = app.store()?;
    let tx = db.transaction()?;
    let epoch = telemetry::epoch("recorded_at");
    let mut stmt=tx.prepare(&format!("SELECT project_id,name,{epoch} FROM metric_histograms WHERE grain_seconds=60 AND {epoch}<? ORDER BY recorded_at LIMIT 1"))?;
    let mut cursor = stmt.query([cutoff])?;
    let Some(row) = cursor.next()? else {
        return Ok(false);
    };
    let project = row.get::<_, String>(0)?;
    let name = row.get::<_, String>(1)?;
    let from = hour(row.get(2)?);
    drop(cursor);
    drop(stmt);
    let filter =
        format!("project_id=? AND name=? AND grain_seconds=60 AND {epoch}>=? AND {epoch}<?");
    let mut cells = HashMap::<String, (Histogram, f64)>::new();
    {
        let mut stmt=tx.prepare(&format!("SELECT dims,cnt,total,min_val,max_val,zero_cnt,buckets,weight_squares FROM metric_histograms WHERE {filter}"))?;
        let mut cursor = stmt.query(telemetry::params![project, name, from, from + 3600])?;
        while let Some(row) = cursor.next()? {
            let (h, squares) = cells.entry(row.get(0)?).or_default();
            h.merge(Histogram {
                count: row.get(1)?,
                total: row.get(2)?,
                min: row.get(3)?,
                max: row.get(4)?,
                zero: row.get(5)?,
                buckets: serde_json::from_str(&row.get::<_, String>(6)?).map_err(internal)?,
            });
            *squares += row.get::<_, f64>(7)?;
        }
    }
    let at = stamp(DateTime::from_timestamp(from, 0).ok_or_else(invalid)?);
    tx.execute(
        &format!("DELETE FROM metric_histograms WHERE {filter}"),
        telemetry::params![project, name, from, from + 3600],
    )?;
    for (dims, (h, squares)) in cells {
        tx.execute("INSERT INTO metric_histograms(project_id,name,recorded_at,dims,cnt,total,min_val,max_val,zero_cnt,buckets,weight_squares,grain_seconds) VALUES(?,?,?,?,?,?,?,?,?,?,?,3600)",telemetry::params![project,name,at,dims,h.count,h.total,h.min,h.max,h.zero,json!(h.buckets).to_string(),squares])?;
    }
    tx.commit()?;
    Ok(true)
}

pub fn start(app: &Arc<App>) {
    let weak = Arc::downgrade(app);
    std::thread::spawn(move || {
        for tick in 0u64.. {
            let Some(app) = weak.upgrade() else { break };
            if tick % 1440 == 0
                && let Err(e) = accounts(&app)
            {
                eprintln!("account retention failed: {e:?}")
            }
            if tick % 60 == 0 {
                files();
                #[cfg(not(feature = "pgch"))]
                if let Err(e) = prune(&app) {
                    eprintln!("telemetry retention failed: {e:?}")
                }
            }
            #[cfg(not(feature = "pgch"))]
            if let Err(e) = cap_logs(&app) {
                eprintln!("log cap failed: {e:?}")
            }
            drop(app);
            std::thread::sleep(Duration::from_secs(60));
        }
    });
}
