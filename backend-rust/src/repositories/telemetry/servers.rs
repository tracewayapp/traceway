//! What the servers of a project reported about themselves.

use std::collections::BTreeMap;

use chrono::{DateTime, Duration, Utc};
use serde_json::Value;

use super::store::project_snapshots::SERVER_NAME;
use crate::{
    db::telemetry,
    error::Result,
    models::server::{Host, Tags},
    time::stamp,
};

/// The metrics below come from the OpenTelemetry agent, and from the SDKs before it.
const METRICS: &str = "'cpu.used_pcnt','mem.total','mem.used','system.cpu.utilization',
    'system.memory.utilization','system.filesystem.utilization','system.network.io'";
const WINDOW: Duration = Duration::minutes(30);

/// Whether a server reported since then.
pub fn any_since(db: &telemetry::Connection, project: &str, since: DateTime<Utc>) -> Result<bool> {
    let sql = format!(
        "SELECT count(*) FROM (SELECT 1 FROM metric_points
            WHERE project_id=? AND name IN ('system.cpu.utilization','cpu.used_pcnt') AND recorded_at>=?
                AND {SERVER_NAME}<>'' LIMIT 1) found"
    );
    let found: i64 = db.query_row(&sql, [project.to_owned(), stamp(since)], |row| row.get(0))?;
    Ok(found > 0)
}

/// The servers by their names, as of the last half hour.
pub fn hosts(
    db: &telemetry::Connection,
    project: &str,
    now: DateTime<Utc>,
) -> Result<BTreeMap<String, Host>> {
    let sql = format!(
        "SELECT {},name,tags,value,recorded_at FROM metric_points
        WHERE project_id=? AND recorded_at BETWEEN ? AND ? AND name IN ({METRICS})
        ORDER BY metric_points.recorded_at",
        telemetry::epoch("recorded_at")
    );
    let args = [project.to_owned(), stamp(now - WINDOW), stamp(now)];
    let mut hosts = BTreeMap::<_, Host>::new();
    telemetry::collect(db, &sql, args, |row| {
        let tags: Value = row.get(2)?;
        let tags: Tags = serde_json::from_value(tags).unwrap_or_default();
        let Some(server) = tags.get("server_name").filter(|name| !name.is_empty()) else {
            return Ok(());
        };
        let host = hosts.entry(server.clone()).or_default();
        let at: i64 = row.get(0)?;
        // ClickHouse has no other way to say that it is no number; DuckDB and SQLite can return non-finite floats.
        let Some(value) = row.get::<_, Option<f64>>(3)?.filter(|v| v.is_finite()) else {
            return Ok(());
        };
        let name: String = row.get(1)?;
        // The current minute is not over: the last value of its counters is not known yet.
        if name == "system.network.io" && at / 60 >= now.timestamp() / 60 {
            return Ok(());
        }
        let seen = telemetry::time(row.get(4)?)?;
        host.add(&name, seen, at, value, tags);
        Ok(())
    })?;
    Ok(hosts)
}
