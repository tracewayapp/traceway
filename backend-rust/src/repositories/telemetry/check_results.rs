//! What the runs of the monitors found: their history, charts and uptime.

use std::collections::HashMap;

use chrono::DateTime;

use crate::{
    db::telemetry::{self, Result, params},
    models::{
        check_result::{Aggregates, Bucket, Run, Status},
        check_run::Missed,
        page::Page,
    },
    time::display_date,
};

fn condition(status: Status) -> &'static str {
    match status {
        Status::Any => "",
        Status::Up => "AND status='up'",
        Status::Down => "AND status='down'",
        Status::Missed => "AND status='missed'",
    }
}

/// A page of the runs of a monitor, and how many there are.
pub fn list(
    db: &telemetry::Connection,
    (project, check): (&str, i64),
    (from, to): (&str, &str),
    status: Status,
    page: Page,
) -> Result<(Vec<Run>, i64)> {
    let rows = format!(
        "FROM check_results WHERE project_id=?1 AND check_id=?2 AND recorded_at BETWEEN ?3 AND ?4 {}",
        condition(status)
    );
    let total = db.query_row(
        &format!("SELECT count(*) {rows}"),
        params![project, check, from, to],
        |row| row.get::<_, i64>(0),
    )?;
    let runs = db
        .prepare(&format!(
            "SELECT * {rows} ORDER BY recorded_at DESC LIMIT {} OFFSET {}",
            page.size(),
            page.offset()
        ))?
        .query_map(params![project, check, from, to], |row| {
            Ok(Run {
                run_id: row.get("run_id")?,
                check_type: row.get("check_type")?,
                recorded_at: display_date(row.get("recorded_at")?),
                executed_at: display_date(row.get("executed_at")?),
                status: row.get("status")?,
                latency_ms: row.get("latency_ms")?,
                status_code: row.get("status_code")?,
                error_message: row.get("error_message")?,
                executed_by: row.get("executed_by")?,
                screenshot_key: row.get("screenshot_key")?,
                output_key: row.get("output_key")?,
                tls_days_remaining: row.get("tls_days_remaining")?,
            })
        })?
        .collect::<Result<_>>()?;
    Ok((runs, total))
}

/// How many runs of each kind there were, and how long they took.
const COUNTS: &str = "count(*),
    CAST(sum(CASE WHEN status='up' THEN 1 ELSE 0 END) AS BIGINT),
    CAST(sum(CASE WHEN status='missed' THEN 1 ELSE 0 END) AS BIGINT),
    coalesce(avg(CASE WHEN status<>'missed' THEN latency_ms END),0),
    coalesce(max(CASE WHEN status<>'missed' THEN latency_ms END),0)";

/// The runs of a monitor in steps of so many minutes.
pub fn series(
    db: &telemetry::Connection,
    (project, check): (&str, i64),
    (from, to): (&str, &str),
    minutes: i64,
) -> Result<Vec<Bucket>> {
    let bucket = telemetry::bucket(minutes * 60);
    db.prepare(&format!(
        "SELECT {bucket} AS bucket,{COUNTS} FROM check_results
        WHERE project_id=? AND check_id=? AND recorded_at BETWEEN ? AND ? GROUP BY bucket ORDER BY bucket"
    ))?
    .query_map(params![project, check, from, to], |row| {
        Ok(Bucket {
            bucket: DateTime::from_timestamp(row.get(0)?, 0).unwrap_or_default(),
            total: row.get(1)?,
            up: row.get(2)?,
            missed: row.get(3)?,
            avg_latency_ms: row.get(4)?,
            max_latency_ms: row.get(5)?,
        })
    })?
    .collect()
}

/// The runs of every monitor of a project, by monitor.
pub fn aggregates(
    db: &telemetry::Connection,
    project: &str,
    (from, to): (&str, &str),
) -> Result<HashMap<i64, Aggregates>> {
    db.prepare(&format!(
        "SELECT check_id,{COUNTS} FROM check_results
        WHERE project_id=? AND recorded_at BETWEEN ? AND ? GROUP BY check_id"
    ))?
    .query_map(params![project, from, to], |row| {
        let (total, up, missed): (i64, i64, i64) = (row.get(1)?, row.get(2)?, row.get(3)?);
        let aggregates = Aggregates {
            total,
            up,
            down: total - up - missed,
            missed,
            avg_latency_ms: row.get(4)?,
        };
        Ok((row.get(0)?, aggregates))
    })?
    .collect()
}

/// What a finished run leaves in the history.
pub struct NewResult<'a> {
    pub project: &'a str,
    pub check: i64,
    pub run: i64,
    pub check_type: &'a str,
    pub recorded_at: &'a str,
    pub executed_at: &'a str,
    pub status: &'a str,
    pub latency_ms: f64,
    pub status_code: u16,
    pub error_message: &'a str,
    pub executed_by: &'a str,
    pub tls_days_remaining: i64,
    pub screenshot_key: &'a str,
    pub output_key: &'a str,
}

pub fn insert(db: &telemetry::Connection, new: &NewResult) -> crate::Result<()> {
    db.execute(
        "INSERT INTO check_results(project_id,check_id,run_id,check_type,recorded_at,executed_at,status,
        latency_ms,status_code,error_message,executed_by,tls_days_remaining,screenshot_key,output_key)
        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
        params![
            new.project,
            new.check,
            new.run,
            new.check_type,
            new.recorded_at,
            new.executed_at,
            new.status,
            new.latency_ms,
            new.status_code,
            new.error_message,
            new.executed_by,
            new.tls_days_remaining,
            new.screenshot_key,
            new.output_key
        ],
    )?;
    Ok(())
}

/// Stores a run that nobody executed in time.
pub fn insert_missed(db: &telemetry::Connection, run: &Missed, at: &str) -> crate::Result<()> {
    db.execute(
        "INSERT INTO check_results(run_id,check_id,project_id,check_type,recorded_at,executed_at,status,
        executed_by,tls_days_remaining) VALUES(?,?,?,?,?,?,?,?,?)",
        params![
            run.run,
            run.check,
            run.project,
            run.kind,
            run.scheduled_for,
            at,
            "missed",
            "scheduler",
            -1
        ],
    )?;
    Ok(())
}
