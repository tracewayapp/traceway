use super::*;
use std::{
    fs,
    path::{Path, PathBuf},
    time::{Duration, SystemTime},
};

fn days(key: &str) -> i64 {
    env::var(key)
        .ok()
        .and_then(|v| v.trim().parse::<i64>().ok())
        .filter(|v| *v >= 0)
        .unwrap_or(30)
}

// Go's three prune workers: oauth_sessions, auth_tokens and notification_outbox.
fn prune_accounts(app: &App, worker: &str) -> Result<bool> {
    let now = Utc::now();
    let cutoff = |days| stamp(now - chrono::Duration::days(days));
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let mut deleted = 0;
    match worker {
        "oauth_sessions" => {
            deleted += tx.execute(
                "DELETE FROM oauth_sessions WHERE expires_at < ?",
                [cutoff(0)],
            )?;
        }
        "auth_tokens" => {
            for table in [
                "device_authorizations",
                "authorization_codes",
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
        }
        _ => {
            deleted += tx.execute("DELETE FROM notification_outbox WHERE (status IN ('sent','cancelled') AND created_at < ?) OR (status='failed' AND created_at < ?)",params![cutoff(7),cutoff(30)])?;
        }
    }
    tx.commit()?;
    Ok(deleted > 0)
}

fn clean(path: &Path, cutoff: SystemTime, removed: &mut usize) -> std::io::Result<()> {
    let meta = path.symlink_metadata()?;
    if meta.is_symlink() {
        return Ok(());
    }
    if meta.is_dir() {
        for entry in fs::read_dir(path)? {
            let child = entry?.path();
            if let Err(e) = clean(&child, cutoff, removed) {
                monitoring::capture_ctx(format!(
                    "retention: walk error at {}: {e}",
                    child.display()
                ));
            }
            // Only empty directories can be removed. Never follow a symlink.
            if child.symlink_metadata().is_ok_and(|m| m.is_dir()) {
                let _ = fs::remove_dir(child);
            }
        }
    } else if meta.is_file() && meta.modified()? < cutoff {
        fs::remove_file(path)?;
        *removed += 1;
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

// The disk cleanups Go starts for recordings, profile archives and synthetics artifacts.
fn storage_dirs(announce: bool) -> Vec<(&'static str, PathBuf, u64)> {
    let mut out = Vec::new();
    for (name, key, task) in [
        (
            "recordings",
            "SESSION_RECORDING_RETENTION_DAYS",
            "recordings",
        ),
        ("profiles", "PROFILE_RETENTION_DAYS", "profile_archives"),
        (
            "synthetics",
            "SYNTHETICS_SCREENSHOT_RETENTION_DAYS",
            "synthetics_artifacts",
        ),
    ] {
        let age = days(key) as u64;
        if age == 0 {
            if announce && name == "recordings" {
                monitoring::log(
                    "Session recording disk cleanup disabled (SESSION_RECORDING_RETENTION_DAYS=0)",
                );
            } else if announce && name == "profiles" {
                monitoring::log(
                    "Profile raw archive disk cleanup disabled (PROFILE_RETENTION_DAYS=0)",
                );
            }
            continue;
        }
        if env::var("STORAGE_TYPE").is_ok_and(|s| !matches!(s.as_str(), "" | "local"))
            || (name == "profiles" && !profiles::archives())
        {
            continue;
        }
        let root = env::var("STORAGE_PATH")
            .ok()
            .filter(|s| !s.is_empty())
            .unwrap_or("storage".into());
        let Ok(root) = std::path::absolute(root) else {
            continue;
        };
        let path = lexical_clean(&root.join(name));
        if !is_safe_storage_subdir(&path) {
            if announce && name != "profiles" {
                monitoring::capture(format!(
                    "retention: refusing to clean shallow {name} dir {} — set STORAGE_PATH to a dedicated directory",
                    format_args!("{:?}", path.to_string_lossy())
                ));
            }
            continue;
        }
        if announce {
            monitoring::log(&format!(
                "Starting {} disk cleanup worker (TTL: {age} days, dir: {})",
                match name {
                    "recordings" => "session recording",
                    "profiles" => "profile raw archive",
                    _ => "synthetics screenshot",
                },
                path.display()
            ));
        }
        out.push((task, path, age));
    }
    out
}
fn files(dirs: &[(&'static str, PathBuf, u64)]) {
    for (task, path, age) in dirs {
        monitoring::task(&format!("retention.{task}"), |t| {
            let Some(cutoff) =
                SystemTime::now().checked_sub(Duration::from_secs(age.saturating_mul(86400)))
            else {
                return;
            };
            let mut removed = 0;
            match path.symlink_metadata() {
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
                Err(e) => monitoring::capture_ctx(format!(
                    "retention: stat {} failed: {e}",
                    path.display()
                )),
                Ok(m) if !m.is_dir() => monitoring::capture_ctx(format!(
                    "retention: cleanup path {} is not a directory",
                    path.display()
                )),
                Ok(_) => {
                    if let Err(e) = clean(path, cutoff, &mut removed) {
                        monitoring::capture_ctx(format!(
                            "retention: walk {} failed: {e}",
                            path.display()
                        ));
                    }
                }
            }
            if removed > 0 {
                monitoring::log(&format!(
                    "Disk cleanup removed {removed} file(s) older than {age} day(s) under {}",
                    path.display()
                ));
            } else {
                t.skip();
            }
        });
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
            match &result {
                Ok(false) => t.skip(),
                Err(e) => monitoring::capture_ctx(format!(
                    "retention: log_records row cap delete failed: {}",
                    e.message()
                )),
                Ok(true) => {}
            }
        });
    }
    Ok(())
}

#[cfg(not(feature = "pgch"))]
fn telemetry_days() -> (i64, &'static str) {
    if cfg!(feature = "duckdb")
        && env::var("DUCKDB_RETENTION_DAYS").is_ok_and(|v| !v.trim().is_empty())
    {
        (days("DUCKDB_RETENTION_DAYS"), "DUCKDB_RETENTION_DAYS")
    } else {
        (days("SQLITE_RETENTION_DAYS"), "SQLITE_RETENTION_DAYS")
    }
}

#[cfg(not(feature = "pgch"))]
fn prune(app: &App) -> Result<()> {
    let age = telemetry_days().0;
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
                monitoring::capture_ctx(format!(
                    "retention: delete from telemetry.{table} failed: {e}"
                ))
            }
        }
        if let Err(e) = app.store()?.execute(
            "DELETE FROM session_recording_reasons WHERE fired_at < ?",
            [limit.timestamp_millis()],
        ) {
            monitoring::capture_ctx(format!("retention: recording reasons: {e}"))
        }
    }
    loop {
        match compact(app) {
            Ok(true) => {}
            Ok(false) => break,
            Err(e) => {
                monitoring::capture_ctx(format!(
                    "retention: metric_histograms compaction failed: {}",
                    e.message()
                ));
                break;
            }
        }
    }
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
    let mut cells = HashMap::<String, Histogram>::new();
    {
        let mut stmt=tx.prepare(&format!("SELECT dims,cnt,total,min_val,max_val,zero_cnt,buckets,CASE WHEN weight_squares>0 THEN weight_squares ELSE cnt*1000 END FROM metric_histograms WHERE {filter}"))?;
        let mut cursor = stmt.query(telemetry::params![project, name, from, from + 3600])?;
        while let Some(row) = cursor.next()? {
            cells.entry(row.get(0)?).or_default().merge(Histogram {
                count: row.get(1)?,
                total: row.get(2)?,
                min: row.get(3)?,
                max: row.get(4)?,
                zero: row.get(5)?,
                buckets: serde_json::from_str(&row.get::<_, String>(6)?).map_err(internal)?,
                squares: row.get(7)?,
            });
        }
    }
    let at = stamp(DateTime::from_timestamp(from, 0).ok_or_else(invalid)?);
    tx.execute(
        &format!("DELETE FROM metric_histograms WHERE {filter}"),
        telemetry::params![project, name, from, from + 3600],
    )?;
    let mut rows = telemetry::Inserter::new(
        &tx,
        "metric_histograms",
        "project_id,name,recorded_at,dims,cnt,total,min_val,max_val,zero_cnt,buckets,weight_squares,grain_seconds",
    );
    for (dims, h) in cells {
        rows.add(telemetry::params![
            project,
            name,
            at,
            dims,
            h.count,
            h.total,
            h.min,
            h.max,
            h.zero,
            json!(h.buckets).to_string(),
            h.squares,
            3600
        ])?;
    }
    rows.finish()?;
    tx.commit()?;
    Ok(true)
}

fn every(app: &Arc<App>, period: Duration, work: impl Fn(&App) + Send + 'static) {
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
    #[cfg(not(feature = "pgch"))]
    {
        let (age, source) = telemetry_days();
        if age == 0 {
            monitoring::log(&format!("Telemetry retention disabled ({source}=0)"));
        } else {
            monitoring::log(&format!(
                "Starting telemetry retention worker (TTL: {age} days, interval: 1h0m0s, via {source})"
            ));
        }
        let name = if age == 0 {
            "retention.histograms"
        } else {
            "retention.telemetry"
        };
        every(app, Duration::from_secs(3600), move |app| {
            monitoring::task(name, |_| {
                if let Err(e) = prune(app) {
                    monitoring::capture_ctx(format!("retention: {name} failed: {}", e.message()))
                }
            })
        });
        if let Some(n) = env::var("LOG_RECORDS_MAX_ROWS")
            .ok()
            .and_then(|v| v.trim().parse::<i64>().ok())
            .filter(|n| *n > 0)
        {
            monitoring::log(&format!(
                "Starting log_records row cap worker (max rows: {n}, interval: 1m0s)"
            ));
        }
        every(app, Duration::from_secs(60), |app| {
            let _ = cap_logs(app);
        });
    }
    let dirs = storage_dirs(true);
    every(app, Duration::from_secs(3600), move |_| files(&dirs));
    for worker in ["oauth_sessions", "auth_tokens", "notification_outbox"] {
        monitoring::log(&format!(
            "Starting {worker} prune worker (interval: 24h0m0s)"
        ));
        every(app, Duration::from_secs(86400), move |app| {
            monitoring::task(&format!("retention.{worker}"), |t| {
                match prune_accounts(app, worker) {
                    Ok(false) => t.skip(),
                    Err(e) => monitoring::capture_ctx(format!(
                        "retention: prune {worker} failed: {}",
                        e.message()
                    )),
                    Ok(true) => {}
                }
            })
        });
    }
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
