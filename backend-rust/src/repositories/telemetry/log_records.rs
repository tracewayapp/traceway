//! Log records.

use serde_json::Value;

use crate::db::telemetry::{Connection, Inserter, Result, params};

/// A record to store.
pub struct NewRecord<'a> {
    pub id: String,
    pub project: &'a str,
    pub at: String,
    pub trace: &'a str,
    pub span: &'a str,
    pub trace_flags: u8,
    pub severity_text: String,
    pub severity: u8,
    pub service: &'a str,
    pub body: &'a str,
    pub resource_schema_url: &'a str,
    pub resource: &'a str,
    pub scope_schema_url: &'a str,
    pub scope_name: &'a str,
    pub scope_version: &'a str,
    pub scope: &'a str,
    pub attributes: Value,
}

pub struct Writer<'a>(Inserter<'a>);

impl<'a> Writer<'a> {
    pub fn new(db: &'a Connection) -> Self {
        let columns = "id,project_id,timestamp,trace_id,span_id,trace_flags,severity_text,severity_number,service_name,body,resource_schema_url,resource_attributes,scope_schema_url,scope_name,scope_version,scope_attributes,log_attributes";
        Self(Inserter::new(db, "log_records", columns))
    }

    pub fn add(&mut self, record: NewRecord) -> Result<()> {
        self.0.add(params![
            record.id,
            record.project,
            record.at,
            record.trace,
            record.span,
            record.trace_flags,
            record.severity_text,
            record.severity,
            record.service,
            record.body,
            record.resource_schema_url,
            record.resource,
            record.scope_schema_url,
            record.scope_name,
            record.scope_version,
            record.scope,
            record.attributes
        ])
    }

    pub fn finish(self) -> Result<()> {
        self.0.finish()
    }
}

/// Deletes the oldest records past the newest `rows`, and tells how many those were. Those of one
/// instant stay together.
pub fn cap(db: &Connection, rows: i64) -> Result<usize> {
    const SQL: &str = "DELETE FROM log_records WHERE timestamp <
        (SELECT timestamp FROM log_records ORDER BY timestamp DESC LIMIT 1 OFFSET ?)";
    db.execute(SQL, [rows - 1])
}
