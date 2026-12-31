//! What a project reported in a range, for the charts of its dashboard.

use chrono::{DateTime, Utc};

use super::store::project_snapshots::SERVER_NAME;
use crate::{
    db::telemetry,
    error::Result,
    models::project_snapshot::{
        ERROR_RATE, EXCEPTIONS, GC_PAUSE, METRICS, Metric, REQUESTS, RESPONSE_TIME, Snapshot,
    },
    time::stamp,
};

/// Reads the range from `from` to `to`, in intervals of `step` seconds. The series only have the
/// `servers` that are asked for, if any are.
pub fn read(
    db: &telemetry::Connection,
    project: &str,
    [from, to]: [DateTime<Utc>; 2],
    step: i64,
    servers: &str,
) -> Result<Snapshot> {
    let mut found = Snapshot::default();
    let args = [project, &stamp(from), &stamp(to)];
    let interval = telemetry::bucket(step);
    let within = "WHERE project_id=? AND recorded_at BETWEEN ? AND ?";
    let sql = format!(
        "SELECT {interval} AS slot,count(*),avg(CASE WHEN is_stream=0 THEN duration END)/1000000.,
        avg(CASE WHEN status_code>=500 THEN 100. ELSE 0. END) FROM endpoints_v2 {within} GROUP BY slot"
    );
    telemetry::collect(db, &sql, args, |row| {
        let at = row.get(0)?;
        found.count(REQUESTS, at, row.get(1)?);
        found.mean(RESPONSE_TIME, at, row.get(2)?);
        found.mean(ERROR_RATE, at, row.get(3)?);
        Ok(())
    })?;
    let sql =
        format!("SELECT {interval} AS slot,count(*) FROM exceptions_v2 {within} GROUP BY slot");
    telemetry::collect(db, &sql, args, |row| {
        found.count(EXCEPTIONS, row.get(0)?, row.get(1)?);
        Ok(())
    })?;
    let sql = format!(
        "SELECT {interval} AS slot,name,{} AS server,avg(value),count(*) FROM metric_points {within}
        GROUP BY slot,name,server",
        SERVER_NAME
    );
    telemetry::collect(db, &sql, args, |row| {
        let server = row.get::<_, Option<String>>(2)?.unwrap_or_default();
        if !server.is_empty() {
            found.servers.insert(server.clone());
        }
        let name: String = row.get(1)?;
        let named = |metric: &Metric| !name.is_empty() && metric.points == name;
        let Some(metric) = METRICS.iter().position(named) else {
            return Ok(());
        };
        // ClickHouse has no other way to say that it is no number; DuckDB and SQLite can return non-finite floats.
        let Some(mut value) = row.get::<_, Option<f64>>(3)?.filter(|v| v.is_finite()) else {
            return Ok(());
        };
        if metric == GC_PAUSE {
            value /= 1e6;
        }
        let count = row.get(4)?;
        found.values[metric].add(value, count);
        if servers.is_empty() || servers.split(',').any(|wanted| wanted == server) {
            let points = found.series[metric].entry(server).or_default();
            points.entry(row.get(0)?).or_default().add(value, count);
        }
        Ok(())
    })?;
    Ok(found)
}
