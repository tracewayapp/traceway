//! Reads the log records of a project, line by line or counted, for as long as a query may take.

use std::{ops::ControlFlow, time::Instant};

use super::limits::{MAX_BYTES, TIMED_OUT};
use crate::{
    db::telemetry::Connection,
    error::{Result, err},
    models::logql::{Count, Group, Record, Scan},
    repositories::telemetry::log_record_logql,
};

pub struct Reader<'a> {
    pub db: &'a Connection,
    pub project: &'a str,
    pub until: Instant,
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
        each: impl FnMut(Record) -> Result<ControlFlow<()>>,
    ) -> Result<()> {
        log_record_logql::scan(self.db, self.project, scan, || self.check_time(), each)
    }

    /// The groups, or none when they take too much memory.
    pub fn count(&self, count: &Count<'_>) -> Result<Option<Vec<Group>>> {
        let groups = log_record_logql::count(self.db, self.project, count, MAX_BYTES)?;
        if groups.is_some() {
            self.check_time()?;
        }
        Ok(groups)
    }
}
