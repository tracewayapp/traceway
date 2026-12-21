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

fn accounts(app: &App) -> Result<bool> {
    let now = Utc::now();
    let cutoff = |days| stamp(now - chrono::Duration::days(days));
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let mut deleted = 0;
    for table in [
        "device_authorizations",
        "authorization_codes",
        "oauth_sessions",
        "setup_tokens",
    ] {
        deleted += tx.execute(
            &format!("DELETE FROM {table} WHERE expires_at < ?"),
            [cutoff(0)],
        )?;
    }
    deleted += tx.execute(
        "DELETE FROM personal_access_tokens WHERE revoked=true OR expires_at < ?",
        [cutoff(0)],
    )?;
    deleted += tx.execute("DELETE FROM refresh_tokens WHERE revoked=true OR expires_at < ? OR (used=true AND used_at < ?)",params![cutoff(0),cutoff(30)])?;
    deleted += tx.execute("DELETE FROM oauth_clients WHERE created_at < ? AND NOT EXISTS (SELECT 1 FROM refresh_tokens WHERE refresh_tokens.client_id=oauth_clients.id) AND NOT EXISTS (SELECT 1 FROM authorization_codes WHERE authorization_codes.client_id=oauth_clients.id)",[cutoff(30)])?;
    deleted += tx.execute("DELETE FROM setup_plans WHERE (status <> 'pending' AND decided_at < ?) OR (status = 'pending' AND created_at < ?)",params![cutoff(7),cutoff(1)])?;
    deleted += tx.execute(
        "DELETE FROM agent_write_events WHERE created_at < ?",
        [cutoff(90)],
    )?;
    deleted += tx.execute("DELETE FROM notification_outbox WHERE (status IN ('sent','cancelled') AND created_at < ?) OR (status='failed' AND created_at < ?)",params![cutoff(7),cutoff(30)])?;
    tx.commit()?;
    Ok(deleted > 0)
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
// Go's filepath.Clean: ".." removes the component before it, without touching the disk.
fn lexical_clean(path: &Path) -> std::path::PathBuf {
    use std::path::Component;
    let mut out = std::path::PathBuf::new();
    for part in path.components() {
        match part {
            Component::CurDir => {}
            Component::ParentDir => {
                out.pop();
            }
            other => out.push(other),
        }
    }
    out
}

// The cleanup deletes every old file below the directory, so it must never be
// the filesystem root or a top-level directory.
fn is_safe_storage_subdir(path: &Path) -> bool {
    path.is_absolute()
        && path
            .components()
            .filter(|c| matches!(c, std::path::Component::Normal(_)))
            .count()
            >= 2
}

fn files() {
    if env::var("STORAGE_TYPE").is_ok_and(|s| !matches!(s.as_str(), "" | "local")) {
        return;
    }
    let root = env::var("STORAGE_PATH")
        .ok()
        .filter(|s| !s.is_empty())
        .unwrap_or("storage".into());
    let Ok(root) = std::path::absolute(root) else {
        return;
    };
    for (name, key) in [
        ("recordings", "SESSION_RECORDING_RETENTION_DAYS"),
        ("synthetics", "SYNTHETICS_SCREENSHOT_RETENTION_DAYS"),
        ("profiles", "PROFILE_RETENTION_DAYS"),
    ] {
        if name == "profiles" && env::var("PROFILE_ARCHIVE_RAW").as_deref() != Ok("true") {
            continue;
        }
        let age = days(key) as u64;
        let path = lexical_clean(&root.join(name));
        if !is_safe_storage_subdir(&path) {
            eprintln!(
                "retention: refusing to clean shallow {name} dir {path:?}, set STORAGE_PATH to a dedicated directory"
            );
            continue;
        }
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
        monitoring::task("retention.log_cap", |t| {
            let result = app.store().and_then(|db| Ok(db.execute("DELETE FROM log_records WHERE timestamp < (SELECT timestamp FROM log_records ORDER BY timestamp DESC LIMIT 1 OFFSET ?)",[n-1])?>0));
            t.outcome(&result);
            result
        })?;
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
                buckets: crate::go_json::from_str(&row.get::<_, String>(6)?).map_err(internal)?,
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

fn every(app: &Arc<App>, period: Duration, work: fn(&App)) {
    let weak = Arc::downgrade(app);
    std::thread::spawn(move || {
        loop {
            let Some(app) = weak.upgrade() else { break };
            crate::unwind::tick(|| work(&app));
            drop(app);
            std::thread::sleep(period);
        }
    });
}

// Each pass has its own schedule, so a slow hourly prune never delays the log cap.
pub fn start(app: &Arc<App>) {
    every(app, Duration::from_secs(86400), |app| {
        if let Err(e) = monitoring::task("retention.auth_tokens", |t| {
            let result = accounts(app);
            t.outcome(&result);
            result
        }) {
            eprintln!("account retention failed: {e:?}")
        }
    });
    every(app, Duration::from_secs(3600), |_| files());
    #[cfg(not(feature = "pgch"))]
    every(app, Duration::from_secs(3600), |app| {
        if let Err(e) = monitoring::task("retention.telemetry", |t| {
            let result = prune(app);
            if let Err(e) = &result {
                t.fail(e)
            }
            result
        }) {
            eprintln!("telemetry retention failed: {e:?}")
        }
    });
    #[cfg(not(feature = "pgch"))]
    every(app, Duration::from_secs(60), |app| {
        if let Err(e) = cap_logs(app) {
            eprintln!("log cap failed: {e:?}")
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn storage_cleanup_refuses_shallow_directories() {
        let safe = |p: &str| is_safe_storage_subdir(&lexical_clean(Path::new(p)));
        assert!(!safe("/recordings"));
        assert!(!safe("/tmp/../recordings"));
        assert!(!safe("/"));
        assert!(!safe("recordings/x"));
        assert!(safe("/srv/recordings"));
        assert!(safe("/srv/./storage/../storage/recordings"));
        assert_eq!(
            lexical_clean(Path::new("/a/b/../c/./d")),
            Path::new("/a/c/d")
        );
    }
}
