//! Hours of the distributions that clients report, which are stored by the minute first.

use std::collections::HashMap;

use chrono::DateTime;
use serde_json::json;

use crate::{
    db::telemetry::{self, Inserter, epoch, params},
    error::{Result, internal, invalid},
    models::histogram::Histogram,
    time::stamp,
};

const MINUTE: i64 = 60;
pub const HOUR: i64 = 3600;

const COLUMNS: &str = "project_id,name,recorded_at,dims,cnt,total,min_val,max_val,zero_cnt,buckets,weight_squares,grain_seconds";

/// The start of the hour a time is in, both in seconds.
pub fn hour_of(seconds: i64) -> i64 {
    seconds.div_euclid(HOUR) * HOUR
}

/// An hour of a metric that is still in minutes.
pub struct Hour {
    project: String,
    name: String,
    /// In seconds since 1970.
    start: i64,
}

impl Hour {
    /// The oldest one before a time in seconds.
    pub fn find(db: &telemetry::Connection, before: i64) -> Result<Option<Self>> {
        let time = epoch("recorded_at");
        let mut statement = db.prepare(&format!(
            "SELECT project_id,name,{time} FROM metric_histograms
            WHERE grain_seconds={MINUTE} AND {time}<? ORDER BY recorded_at LIMIT 1"
        ))?;
        let mut rows = statement.query([before])?;
        let Some(row) = rows.next()? else {
            return Ok(None);
        };
        Ok(Some(Self {
            project: row.get(0)?,
            name: row.get(1)?,
            start: hour_of(row.get(2)?),
        }))
    }

    fn filter() -> String {
        let time = epoch("recorded_at");
        format!("project_id=? AND name=? AND grain_seconds={MINUTE} AND {time}>=? AND {time}<?")
    }

    /// The histogram of the hour for each combination of dimensions.
    pub fn read(&self, db: &telemetry::Connection) -> Result<HashMap<String, Histogram>> {
        let mut statement = db.prepare(&format!(
            "SELECT dims,cnt,total,min_val,max_val,zero_cnt,buckets,
                CASE WHEN weight_squares>0 THEN weight_squares ELSE cnt*1000 END
            FROM metric_histograms WHERE {}",
            Self::filter()
        ))?;
        let end = self.start + HOUR;
        let mut rows = statement.query(params![self.project, self.name, self.start, end])?;
        let mut histograms = HashMap::<String, Histogram>::new();
        while let Some(row) = rows.next()? {
            let buckets: String = row.get(6)?;
            histograms.entry(row.get(0)?).or_default().merge(Histogram {
                count: row.get(1)?,
                total: row.get(2)?,
                min: row.get(3)?,
                max: row.get(4)?,
                zero: row.get(5)?,
                buckets: serde_json::from_str(&buckets).map_err(internal)?,
                squares: row.get(7)?,
            });
        }
        Ok(histograms)
    }

    /// Stores these histograms in place of the minutes.
    pub fn replace(
        &self,
        db: &telemetry::Connection,
        histograms: HashMap<String, Histogram>,
    ) -> Result<()> {
        db.execute(
            &format!("DELETE FROM metric_histograms WHERE {}", Self::filter()),
            params![self.project, self.name, self.start, self.start + HOUR],
        )?;
        let at = stamp(DateTime::from_timestamp(self.start, 0).ok_or_else(invalid)?);
        let mut rows = Inserter::new(db, "metric_histograms", COLUMNS);
        for (dims, histogram) in histograms {
            rows.add(params![
                self.project,
                self.name,
                at,
                dims,
                histogram.count,
                histogram.total,
                histogram.min,
                histogram.max,
                histogram.zero,
                json!(histogram.buckets).to_string(),
                histogram.squares,
                HOUR
            ])?;
        }
        rows.finish()?;
        Ok(())
    }
}
