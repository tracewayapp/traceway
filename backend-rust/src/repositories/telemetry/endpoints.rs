//! Requests to the endpoints of an application.

use chrono::{DateTime, Utc};
use serde_json::Value;

use super::store::durations;
use crate::{
    db::telemetry::{self, params_from_iter, tally},
    error::Result,
    models::endpoint::RequestCounts,
    time::stamp,
};

/// What an Apdex score is satisfied with, in nanoseconds. It tolerates twice that.
const SATISFIED: i64 = 750_000_000;

/// Requests of a project, or of one endpoint.
pub struct Requests {
    rows: String,
    values: Vec<String>,
}

impl Requests {
    pub fn during(project: &str, from: DateTime<Utc>, to: DateTime<Utc>) -> Self {
        Self {
            rows: "endpoints_v2 WHERE project_id=? AND recorded_at BETWEEN ? AND ?".into(),
            values: vec![project.to_owned(), stamp(from), stamp(to)],
        }
    }

    pub fn to(mut self, endpoint: &str) -> Self {
        self.rows += " AND endpoint=?";
        self.values.push(endpoint.into());
        self
    }

    /// A stream stays open for as long as somebody listens.
    pub fn without_streams(mut self) -> Self {
        self.rows += " AND is_stream=false";
        self
    }
}

pub fn count(db: &telemetry::Connection, requests: &Requests) -> Result<RequestCounts> {
    let tally = |test: &str| format!("coalesce({},0)", tally(test));
    let counts = db.query_row(
        &format!(
            "SELECT count(*),{},{},{} FROM {}",
            tally("status_code>=500"),
            tally(&format!("status_code<500 AND duration<={SATISFIED}")),
            tally(&format!(
                "status_code<500 AND duration>{SATISFIED} AND duration<={}",
                SATISFIED * 2
            )),
            requests.rows
        ),
        params_from_iter(&requests.values),
        |row| {
            Ok(RequestCounts {
                total: row.get(0)?,
                failed: row.get(1)?,
                satisfied: row.get(2)?,
                tolerated: row.get(3)?,
            })
        },
    )?;
    Ok(counts)
}

/// A percentile of their durations in milliseconds, or `None` without any.
pub fn percentile(
    db: &telemetry::Connection,
    requests: &Requests,
    quantile: f64,
) -> Result<Option<f64>> {
    durations::percentile(db, &requests.rows, &requests.values, quantile)
}

/// A request to store.
pub struct NewRequest<'a> {
    pub id: &'a str,
    pub project: &'a str,
    pub trace: &'a str,
    pub span: &'a str,
    /// The span it is in, empty for the root of a trace. The SDKs before OpenTelemetry know none.
    pub parent: Option<&'a str>,
    pub endpoint: &'a str,
    pub duration: i64,
    pub recorded_at: &'a str,
    pub status: i16,
    pub body_size: i32,
    pub client_ip: &'a str,
    pub attributes: Value,
    pub version: &'a str,
    pub server: &'a str,
    pub is_stream: bool,
}

pub fn insert(rows: &telemetry::Inserts, request: NewRequest) -> telemetry::Result<()> {
    let Some(parent) = request.parent else {
        return rows.add(
            "endpoints_v2",
            "id,project_id,trace_id,span_id,endpoint,duration,recorded_at,status_code,body_size,client_ip,attributes,app_version,server_name,is_stream",
            telemetry::params![
                request.id,
                request.project,
                request.trace,
                request.span,
                request.endpoint,
                request.duration,
                request.recorded_at,
                request.status,
                request.body_size,
                request.client_ip,
                request.attributes,
                request.version,
                request.server,
                request.is_stream
            ],
        );
    };
    rows.add(
        "endpoints_v2",
        "id,project_id,trace_id,span_id,parent_span_id,endpoint,duration,recorded_at,status_code,body_size,client_ip,attributes,app_version,server_name,is_stream,is_root",
        telemetry::params![
            request.id,
            request.project,
            request.trace,
            request.span,
            parent,
            request.endpoint,
            request.duration,
            request.recorded_at,
            request.status,
            request.body_size,
            request.client_ip,
            request.attributes,
            request.version,
            request.server,
            request.is_stream,
            parent.is_empty()
        ],
    )
}
