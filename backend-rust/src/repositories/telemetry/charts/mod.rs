//! Charts of a number that logs or spans carry: over time, and how its values are spread.

mod bins;

use chrono::{DateTime, Utc};
use serde::Serialize;
use serde_json::json;

use crate::{
    controllers::groups,
    db::telemetry::{self, params_from_iter},
    error::{Error, Result},
};
use bins::Bins;

const QUANTILES: [f64; 3] = [0.5, 0.95, 0.99];
const DEFAULT_BINS: usize = 40;
const DEFAULT_BUCKETS: i64 = 80;

/// The number a chart is about.
pub enum Measure {
    /// How long each span took, in milliseconds.
    Duration,
    /// An attribute, wherever its value is a number.
    Attribute { column: &'static str, key: String },
}

/// What is charted, and where it is read.
pub struct Chart<'a> {
    pub db: &'a telemetry::Connection,
    /// A table and the test of its rows, as the end of a SELECT.
    pub source: String,
    /// What `source` binds.
    pub args: Vec<String>,
    /// The column with the time of a row.
    pub time: &'static str,
    pub measure: Measure,
    /// Appended to each read, to bound it.
    pub settings: &'static str,
    /// What a failed read is to the client.
    pub failed: &'a dyn Fn(telemetry::Error) -> Error,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Series {
    buckets: Vec<Bucket>,
    interval_seconds: i64,
    present: i64,
    numeric: i64,
}

#[derive(Serialize)]
struct Bucket {
    start: Option<DateTime<Utc>>,
    count: i64,
    #[serde(flatten)]
    summary: Summary,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Distribution {
    #[serde(flatten)]
    summary: Summary,
    scale: Scale,
    integral: bool,
    bin_width: f64,
    bins: Vec<Bin>,
    present: i64,
    numeric: i64,
}

#[derive(Clone, Copy, PartialEq, Eq, Debug, Serialize)]
#[serde(rename_all = "lowercase")]
enum Scale {
    Linear,
    Log,
}

#[derive(Serialize)]
struct Bin {
    start: f64,
    end: f64,
    count: i64,
}

#[derive(Clone, Copy, Default, Serialize)]
struct Summary {
    sum: f64,
    min: f64,
    max: f64,
    avg: f64,
    p50: f64,
    p95: f64,
    p99: f64,
}

/// The numbers of one bucket, or of the whole range.
struct Stats {
    bucket: i64,
    /// How many rows have a value, and how many of those values are numbers and whole numbers.
    present: i64,
    numeric: i64,
    integral: i64,
    summary: Summary,
}

impl Chart<'_> {
    pub fn series(mut self, from: DateTime<Utc>, to: DateTime<Utc>, max: i64) -> Result<Series> {
        let interval_seconds = interval(from, to, max);
        let bucket = telemetry::bucket_of(self.time, interval_seconds);
        let values = self.values(&bucket);
        let stats = self.stats(&values).map_err(self.failed)?;
        Ok(Series {
            interval_seconds,
            present: stats.iter().map(|stats| stats.present).sum(),
            numeric: stats.iter().map(|stats| stats.numeric).sum(),
            buckets: stats
                .into_iter()
                .filter(|stats| stats.numeric > 0)
                .map(|stats| Bucket {
                    start: DateTime::from_timestamp(stats.bucket, 0),
                    count: stats.numeric,
                    summary: stats.summary,
                })
                .collect(),
        })
    }

    pub fn distribution(mut self, bins: i64) -> Result<Distribution> {
        let values = self.values("CAST(0 AS BIGINT)");
        let stats = self.stats(&values).map_err(self.failed)?;
        let all = stats.first();
        let mut answer = Distribution {
            summary: Summary::default(),
            scale: Scale::Linear,
            integral: false,
            bin_width: 0.,
            bins: vec![],
            present: all.map_or(0, |all| all.present),
            numeric: all.map_or(0, |all| all.numeric),
        };
        let Some(all) = all.filter(|all| all.numeric > 0) else {
            return Ok(answer);
        };
        answer.summary = all.summary;
        answer.integral = all.integral == all.numeric;
        let Summary { min, max, .. } = all.summary;
        if matches!(self.measure, Measure::Duration) && max >= 20. * min.max(bins::LOWEST_LOG) {
            answer.scale = Scale::Log;
        }
        let target = match bins {
            0 => DEFAULT_BINS,
            wanted => wanted.clamp(5, 200) as usize,
        };
        let split = match answer.scale {
            Scale::Log => Bins::logarithmic(min, max, target),
            Scale::Linear => Bins::linear(min, max, answer.integral, target),
        };
        if answer.scale == Scale::Linear {
            answer.bin_width = split.width();
        }
        let counts = split
            .counts(self.db, &values, &self.args, self.settings)
            .map_err(self.failed)?;
        answer.bins = counts
            .into_iter()
            .enumerate()
            .map(|(at, count)| Bin {
                start: split.edge(at),
                end: split.edge(at + 1),
                count,
            })
            .collect();
        Ok(answer)
    }

    /// Selects (k, v) rows: the group and its number, which is NULL where a value is not one.
    fn values(&mut self, group: &str) -> String {
        let source = &self.source;
        match &self.measure {
            Measure::Duration => {
                format!("SELECT {group} AS k,duration/1e6 AS v FROM {source}")
            }
            Measure::Attribute { column, key } => {
                self.args.insert(0, format!("$.{}", json!(key)));
                format!(
                    "SELECT k,{} AS v FROM (SELECT {group} AS k,{} AS raw FROM {source}) AS y WHERE raw IS NOT NULL",
                    number(),
                    telemetry::json_string(column)
                )
            }
        }
    }

    /// Summarises the rows of `values` by k.
    fn stats(&self, values: &str) -> telemetry::Result<Vec<Stats>> {
        // An infinite sum or percentile is not a JSON number, and reads NULL from ClickHouse.
        let bounded = |number: String| {
            if cfg!(feature = "pgch") {
                format!(
                    "if(isNaN({number}),0,greatest(-1.7976931348623157e308,least(1.7976931348623157e308,{number})))"
                )
            } else {
                number
            }
        };
        let whole = if groups::QUANTILES {
            "floor(v)"
        } else {
            "CAST(v AS INTEGER)"
        };
        let mut columns = vec![bounded("sum(v)".into()), "min(v)".into(), "max(v)".into()];
        columns.extend(QUANTILES.map(|q| bounded(groups::quantile("v", q))));
        let columns: Vec<_> = columns
            .iter()
            .map(|column| format!("coalesce({column},0)"))
            .collect();
        let sql = format!(
            "SELECT k,CAST(count(*) AS BIGINT),CAST(count(v) AS BIGINT),CAST(count(CASE WHEN v={whole} THEN 1 END) AS BIGINT),{} FROM ({values}) AS x GROUP BY k ORDER BY k{}",
            columns.join(","),
            self.settings
        );
        let mut stats = self
            .db
            .prepare(&sql)?
            .query_map(params_from_iter(&self.args), |row| {
                let number = |column| row.get(column).map(finite);
                let numeric: i64 = row.get(2)?;
                let sum = number(4)?;
                Ok(Stats {
                    bucket: row.get(0)?,
                    present: row.get(1)?,
                    numeric,
                    integral: row.get(3)?,
                    summary: Summary {
                        sum,
                        min: number(5)?,
                        max: number(6)?,
                        avg: sum / numeric.max(1) as f64,
                        p50: number(7)?,
                        p95: number(8)?,
                        p99: number(9)?,
                    },
                })
            })?
            .collect::<telemetry::Result<Vec<_>>>()?;
        #[cfg(not(any(feature = "duckdb", feature = "pgch")))]
        {
            let mut quantiles =
                telemetry::quantiles::<i64>(self.db, values, &self.args, &QUANTILES)?;
            for stats in &mut stats {
                if let Some(&[p50, p95, p99]) = quantiles.remove(&stats.bucket).as_deref() {
                    let summary = &mut stats.summary;
                    [summary.p50, summary.p95, summary.p99] = [p50, p95, p99].map(finite);
                }
            }
        }
        stats.retain(|stats| stats.present > 0);
        Ok(stats)
    }
}

/// The seconds between the bars of a chart from `from` to `to` that has at most `max` of them.
pub fn interval(from: DateTime<Utc>, to: DateTime<Utc>, max: i64) -> i64 {
    const DAY: i64 = 86_400;
    const STEPS: [i64; 20] = [
        1, 2, 5, 10, 15, 30, 60, 120, 300, 600, 900, 1800, 3600, 7200, 10800, 21600, 43200, 86400,
        172800, 604800,
    ];
    let (from, to) = (from.timestamp(), to.timestamp());
    let max = match max {
        0 => DEFAULT_BUCKETS,
        max => max.clamp(10, 200),
    };
    let fits = |step: &i64| to.div_euclid(*step) - from.div_euclid(*step) < max;
    let days = (to - from) / DAY / max + 1;
    STEPS
        .into_iter()
        .chain((days..).map(|days| days * DAY))
        .find(fits)
        .unwrap_or(DAY)
}

fn finite(number: f64) -> f64 {
    if number.is_nan() {
        0.
    } else {
        number.clamp(-f64::MAX, f64::MAX)
    }
}

/// The text `raw` as a number, or NULL when it is not a JSON number a float can hold.
fn number() -> String {
    // The grammar is spelled without a ?, which would be a parameter.
    let pattern = "^-{0,1}(0|[1-9][0-9]*)([.][0-9]+){0,1}([eE][-+]{0,1}[0-9]+){0,1}$";
    let limit = "1.7976931348623157e308";
    if cfg!(feature = "pgch") {
        format!(
            "if(match(raw,'{pattern}') AND isFinite(toFloat64OrZero(raw)),toFloat64OrZero(raw),NULL)"
        )
    } else if cfg!(feature = "duckdb") {
        format!(
            "CASE WHEN regexp_full_match(raw,'{pattern}') AND abs(TRY_CAST(raw AS DOUBLE))<={limit} THEN TRY_CAST(raw AS DOUBLE) END"
        )
    } else {
        format!(
            "CASE WHEN raw NOT GLOB '*[^0-9eE.+-]*' AND json_valid(raw) AND json_type(raw) IN ('integer','real') AND abs(CAST(raw AS REAL))<={limit} THEN CAST(raw AS REAL) END"
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_chart_never_has_more_bars_than_asked_for() {
        let step = |seconds: i64, max| {
            let at = |seconds| DateTime::from_timestamp(seconds, 0).unwrap();
            interval(at(0), at(seconds), max)
        };
        assert_eq!(step(0, 0), 1);
        assert_eq!(step(3600, 0), 60);
        assert_eq!(step(3600, 1), 600);
        assert_eq!(step(3600, 1_000_000), 30);
        let decade = 10 * 365 * 86_400;
        let days = step(decade, 0) / 86_400;
        assert_eq!(step(decade, 0) % 86_400, 0);
        assert!(3650 / days < 80);
    }
}
