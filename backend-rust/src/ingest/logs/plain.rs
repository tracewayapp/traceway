//! The logs of a server program, which are lines and nothing else as a rule. Each is stored as soon as
//! it is read, where [`super::store`] needs all of them first.

use std::time::{Duration, Instant};

use super::{SPECIAL, add};
use crate::{
    app::App,
    db::telemetry::{Map, Target, Underway},
    error::{Result, err},
    ingest::{Orders, attrs, string_attr, text},
    models::{
        otlp::{Invalid, LogRecord, LogsOutline, read, read_record},
        project::TokenProject,
    },
    repositories::telemetry::logs::{Logger, Writer},
};

pub struct Written {
    pub records: usize,
    /// How long it took until they were ready to be stored.
    pub decoded: Duration,
    pub stored: Underway,
}

/// Stores the records of `data`, or none of them when one is more than a line, or when they cannot be
/// read. Then it is for [`super::store`] to say what they are.
pub fn store(app: &App, project: &TokenProject, data: &[u8]) -> Result<Option<Written>> {
    let started = Instant::now();
    let Ok((outline, _)) = read::<LogsOutline>(data) else {
        return Ok(None);
    };
    let mut decoded = None;
    let written = app.append_later(&[], |target| {
        let records = insert(target, project, &outline)?.ok_or_else(|| err(500, "unlike lines"))?;
        decoded = Some(started.elapsed());
        Ok(records)
    });
    let Some(decoded) = decoded else {
        return Ok(None);
    };
    let (records, stored) = written?;
    Ok(Some(Written {
        records,
        decoded,
        stored,
    }))
}

/// How many records there were, unless one was more than a line.
fn insert(target: Target, project: &TokenProject, outline: &LogsOutline) -> Result<Option<usize>> {
    let mut rows = Writer::new(target);
    let mut count = 0;
    // One after the other, in the same room.
    let mut record = LogRecord::default();
    let mut attributes = Map::default();
    let mut orders = Orders::new(&SPECIAL);
    for resource in &outline.resource_logs {
        let about = resource.resource.as_ref();
        let raw = about.map(|about| &*about.attributes).unwrap_or_default();
        let resource_attributes = attrs(raw).into();
        for group in &resource.scope_logs {
            let scope = group.scope.clone().unwrap_or_default();
            let scope_attributes = attrs(&scope.attributes).into();
            let logger = Logger {
                project: &project.id,
                service: string_attr(raw, "service.name"),
                resource_schema_url: resource.schema_url,
                resource: &resource_attributes,
                scope_schema_url: group.schema_url,
                scope_name: scope.name,
                scope_version: scope.version,
                scope: &scope_attributes,
            };
            let logger = logger.into();
            count += group.log_records.len();
            for sent in &group.log_records {
                if let Err(Invalid) = read_record(sent, &mut record) {
                    return Ok(None);
                }
                if !orders.sort(&record.attributes, &mut attributes) {
                    attributes = attrs(&record.attributes);
                }
                if !record.event_name.is_empty() || orders.has_wanted {
                    return Ok(None);
                }
                let body = record.body.as_ref().map(text).unwrap_or_default();
                add(&mut rows, &logger, &record, &body, &attributes)?;
            }
        }
    }
    rows.finish()?;
    Ok(Some(count))
}

#[cfg(test)]
mod tests;
