//! Sessions to open from the values of a metric. A series keeps a few an hour.

use std::collections::HashMap;

use chrono::{DateTime, Utc};
use serde_json::{Value, json};

use super::store::metric_exemplars::GRAIN;
use crate::{db::telemetry, error::Result, models::metric::Exemplar, time::stamp};

/// The sessions with the highest values of a metric.
pub fn highest(
    db: &telemetry::Connection,
    project: String,
    name: &str,
    (from, to): (DateTime<Utc>, DateTime<Utc>),
    tag_filters: HashMap<String, String>,
) -> Result<Vec<Exemplar>> {
    let mut sql = "SELECT recorded_at,dims,value,session_id,target FROM metric_exemplars
        WHERE project_id=? AND name=? AND recorded_at BETWEEN ? AND ?"
        .to_owned();
    let mut args = vec![project, name.to_owned(), stamp(from), stamp(to)];
    for (key, value) in tag_filters {
        sql += &format!(" AND {}=?", telemetry::json_value("dims"));
        args.extend([format!("$.{}", json!(key)), value]);
    }
    sql += " ORDER BY value DESC LIMIT 20";
    telemetry::collect(db, &sql, args, |row| {
        Ok(Exemplar {
            name: name.to_owned(),
            recorded_at: telemetry::time(row.get(0)?)?,
            dims: row.get(1)?,
            value: row.get(2)?,
            session_id: row.get(3)?,
            target: row.get(4)?,
        })
    })
}

pub struct NewExemplar<'a> {
    pub project: &'a str,
    pub name: &'a str,
    /// When it was measured, in nanoseconds.
    pub at: i64,
    pub dims: Value,
    pub value: f64,
    pub session: &'a str,
    pub target: &'a str,
}

pub struct Writer<'a>(telemetry::Inserter<'a>);

impl<'a> Writer<'a> {
    pub fn new(db: &'a telemetry::Connection) -> Self {
        let columns = "project_id,name,recorded_at,dims,value,session_id,target";
        Self(telemetry::Inserter::new(db, "metric_exemplars", columns))
    }

    pub fn add(&mut self, new: &NewExemplar) -> Result<()> {
        let at = DateTime::from_timestamp_nanos(new.at / GRAIN * GRAIN);
        Ok(self.0.add(telemetry::params![
            new.project,
            new.name,
            stamp(at),
            new.dims,
            new.value,
            new.session,
            new.target
        ])?)
    }

    pub fn finish(self) -> Result<()> {
        Ok(self.0.finish()?)
    }
}
