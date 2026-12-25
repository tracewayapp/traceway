//! Reads the log records of a project, line by line or counted.

mod sql;

use std::{ops::ControlFlow, time::Instant};

use super::{
    limits::{MAX_BYTES, MAX_GROUPS, TIMED_OUT},
    line::{LEVELS, Record, UNKNOWN_SERVICE},
    plan::{Field, Filter},
};
use crate::{
    db::telemetry::{self, Connection, params_from_iter},
    error::{Result, err, internal},
    query::Labels,
    time::{date, display_date},
};

/// The longest value of a group. A longer one could make the groups take too much memory.
const MAX_VALUE: usize = 256;

pub struct Reader<'a> {
    pub db: &'a Connection,
    pub project: &'a str,
    pub until: Instant,
}

#[derive(Clone, Copy, PartialEq)]
pub enum Order {
    Any,
    OldestFirst,
    NewestFirst,
}

/// The records after a time up to another, both in nanoseconds.
pub struct Scan<'a> {
    pub filter: &'a Filter,
    pub after: i64,
    pub until: i64,
    pub order: Order,
    pub limit: Option<usize>,
}

/// Counts lines in buckets of time and groups of field values.
pub struct Count<'a> {
    pub filter: &'a Filter,
    /// Where the first bucket begins. One holds the lines after its start up to its end.
    pub origin: i64,
    pub until: i64,
    /// How many nanoseconds a bucket is long.
    pub width: i64,
    pub by: &'a [Field],
    /// The most lines to read.
    pub limit: usize,
}

pub struct Group {
    /// The end of the bucket, in nanoseconds.
    pub at: i64,
    pub values: Vec<String>,
    pub lines: usize,
    pub bytes: usize,
}

impl Reader<'_> {
    pub fn check_time(&self) -> Result<()> {
        if Instant::now() > self.until {
            return Err(err(504, TIMED_OUT));
        }
        Ok(())
    }

    /// Hands the records to `each` one at a time, until it breaks off.
    pub fn scan(
        &self,
        scan: &Scan<'_>,
        mut each: impl FnMut(Record) -> Result<ControlFlow<()>>,
    ) -> Result<()> {
        let mut args = vec![];
        let sql = sql::scan(scan, self.project, &mut args);
        let mut statement = self.db.prepare(&sql)?;
        let mut rows = statement.query(params_from_iter(args))?;
        let mut read = 0usize;
        while let Some(row) = rows.next()? {
            read += 1;
            if read.is_multiple_of(1024) {
                self.check_time()?;
            }
            if each(record(row)?)?.is_break() {
                break;
            }
        }
        self.check_time()
    }

    /// The groups, or none when they take too much memory.
    pub fn count(&self, count: &Count<'_>) -> Result<Option<Vec<Group>>> {
        let mut args = vec![];
        let sql = sql::count(count, self.project, &mut args);
        let mut statement = self.db.prepare(&sql)?;
        let mut rows = statement.query(params_from_iter(args))?;
        let mut groups = vec![];
        let mut left = MAX_BYTES;
        while let Some(row) = rows.next()? {
            let mut values = vec![];
            for (i, field) in count.by.iter().enumerate() {
                let value: String = row.get(1 + i)?;
                let rest = left.checked_sub(value.len() + 16);
                let (true, Some(rest)) = (value.len() <= MAX_VALUE, rest) else {
                    return Ok(None);
                };
                left = rest;
                values.push(label(field, value));
            }
            if groups.len() == MAX_GROUPS {
                return Ok(None);
            }
            let bucket: i64 = row.get(0)?;
            let number = |column| row.get::<_, i64>(column).map(|n| n as usize);
            groups.push(Group {
                at: count.origin + bucket * count.width,
                lines: number(values.len() + 1)?,
                bytes: number(values.len() + 2)?,
                values,
            });
        }
        self.check_time()?;
        Ok(Some(groups))
    }
}

fn record(row: &telemetry::Row) -> Result<Record> {
    let at = date(&display_date(row.get(0)?))?.timestamp_nanos_opt();
    Ok(Record {
        at: at.ok_or_else(|| internal("a log record is outside the nanosecond range"))?,
        service: row.get(1)?,
        body: row.get(2)?,
        trace_id: row.get(3)?,
        span_id: row.get(4)?,
        scope_name: row.get(5)?,
        severity_text: row.get(6)?,
        severity_number: row.get(7)?,
        resource: attributes(&row.get::<_, String>(8)?)?,
        log: attributes(&row.get::<_, String>(9)?)?,
        scope: attributes(&row.get::<_, String>(10)?)?,
    })
}

fn attributes(json: &str) -> Result<Labels> {
    if json.is_empty() {
        return Ok(Labels::new());
    }
    serde_json::from_str(json).map_err(internal)
}

/// The value of a label from what SQL stores for it.
fn label(field: &Field, stored: String) -> String {
    match field {
        Field::Service if stored.is_empty() => UNKNOWN_SERVICE.to_owned(),
        Field::Level => {
            let level = stored.parse().ok().and_then(|code: usize| LEVELS.get(code));
            (*level.unwrap_or(&LEVELS[0])).to_owned()
        }
        _ => stored,
    }
}
