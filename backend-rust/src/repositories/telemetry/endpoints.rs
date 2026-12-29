//! Requests to the endpoints of an application.

use chrono::{DateTime, Utc};

use super::store::durations;
use crate::{
    db::telemetry::{self, Common, Field, params_from_iter, tally},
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

/// What answers requests and runs tasks.
pub struct Server<'a> {
    pub project: &'a str,
    pub version: &'a str,
    pub name: &'a str,
}

impl<'a> From<Server<'a>> for Common<'a> {
    fn from(server: Server<'a>) -> Self {
        Self::new(vec![
            Field::Text(server.project),
            Field::Text(server.version),
            Field::Text(server.name),
        ])
    }
}

/// A request to store.
pub struct NewRequest<'a> {
    pub id: Field<'a>,
    pub trace: Field<'a>,
    pub span: Field<'a>,
    /// The span it is in, empty for the root of a trace. The SDKs before OpenTelemetry know none.
    pub parent: Option<Field<'a>>,
    pub endpoint: &'a str,
    pub duration: i64,
    pub recorded_at: Field<'a>,
    pub status: i16,
    pub body_size: i32,
    pub client_ip: &'a str,
    pub attributes: Field<'a>,
    pub is_stream: bool,
}

/// Stores a request that a [`Server`] answered.
pub fn insert(
    rows: &telemetry::Inserts,
    server: &Common,
    request: NewRequest,
) -> telemetry::Result<()> {
    const COLUMNS: &str = "project_id,app_version,server_name,id,trace_id,span_id,endpoint,duration,recorded_at,status_code,body_size,client_ip,attributes,is_stream";
    const WITH_PARENT: &str = "project_id,app_version,server_name,id,trace_id,span_id,endpoint,duration,recorded_at,status_code,body_size,client_ip,attributes,is_stream,parent_span_id,is_root";
    let row = [
        request.id,
        request.trace,
        request.span,
        Field::Text(request.endpoint),
        Field::Integer(request.duration),
        request.recorded_at,
        Field::Integer(request.status.into()),
        Field::Integer(request.body_size.into()),
        Field::Text(request.client_ip),
        request.attributes,
        Field::Flag(request.is_stream),
        request.parent.unwrap_or(Field::Text("")),
        Field::Flag(request.parent.is_some_and(Field::is_empty)),
    ];
    match request.parent {
        Some(_) => rows.add_among("endpoints_v2", WITH_PARENT, server, &row),
        None => rows.add_among("endpoints_v2", COLUMNS, server, &row[..row.len() - 2]),
    }
}
