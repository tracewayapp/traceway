//! How distributions are stored and read.

use std::{collections::BTreeMap, sync::LazyLock};

use chrono::{DateTime, TimeDelta, Utc};
use serde::de::DeserializeOwned;
use serde_json::json;

use super::Histogram;
use crate::{
    db::telemetry,
    error::{Result, internal, invalid},
    time::stamp,
};

/// The dimensions ClickHouse keeps in columns of their own; the others stay in the tags map.
const COLUMNS: [(&str, &str); 11] = [
    ("service.version", "release"),
    ("deployment.environment.name", "env"),
    ("os.name", "os"),
    ("os.major", "os_major"),
    ("browser.name", "client"),
    ("browser.major", "client_major"),
    ("device.form_factor", "form_factor"),
    ("device.class", "device_class"),
    ("network.type", "network"),
    ("country", "country"),
    ("url.path", "view"),
];

pub(crate) static DIMENSIONS: LazyLock<String> = LazyLock::new(|| {
    if !cfg!(feature = "pgch") {
        return "dims".into();
    }
    let columns = COLUMNS.map(|(key, column)| format!("'{key}',{column}"));
    format!(
        "mapUpdate(tags,CAST(mapFilter((k,v)->v!='',map({})) AS Map(LowCardinality(String),String)))",
        columns.join(",")
    )
});

/// The finest ClickHouse table that still holds a range, and the seconds a row of it covers.
fn table(from: DateTime<Utc>, to: DateTime<Utc>) -> (&'static str, i64) {
    let day = TimeDelta::days;
    let (span, age) = (to - from, Utc::now() - from);
    if span <= day(3) && age < day(7) {
        ("metric_histograms", 60)
    } else if span <= day(60) && age < day(90) {
        ("metric_histograms_1h", 3600)
    } else {
        ("metric_histograms_1d", 86400)
    }
}

/// Where to look up which distributions and dimensions a range has.
pub(crate) fn discovery(from: DateTime<Utc>) -> (&'static str, DateTime<Utc>) {
    if cfg!(feature = "pgch") {
        let hour = from.timestamp().div_euclid(3600) * 3600;
        let from = DateTime::from_timestamp(hour, 0).unwrap_or(from);
        ("metric_histograms_1h", from)
    } else {
        ("metric_histograms", from)
    }
}

pub(crate) type Dims = BTreeMap<String, String>;

/// The stored series of the metrics that have at least `least` of them since `from`, by project and name.
pub(crate) fn busy(
    db: &telemetry::Connection,
    from: DateTime<Utc>,
    least: usize,
    limit: usize,
) -> Result<Vec<(String, String, Vec<Dims>)>> {
    let (table, from) = discovery(from);
    // The grain lets SQLite use its (grain_seconds, recorded_at) index.
    let (series, grain) = if cfg!(feature = "pgch") {
        (format!("mapSort({})", *DIMENSIONS), "")
    } else {
        ("dims".into(), "grain_seconds IN (60,3600) AND ")
    };
    let sql = format!(
        "SELECT CAST(project_id AS TEXT),name FROM {table} WHERE {grain}recorded_at>=?
        GROUP BY project_id,name HAVING COUNT(DISTINCT {series})>={least} LIMIT 200"
    );
    let from = stamp(from);
    let metrics = telemetry::collect(db, &sql, [&from], |row| {
        Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
    })?;
    let sql = format!(
        "SELECT DISTINCT {series} FROM {table} WHERE project_id=? AND name=? AND recorded_at>=?
        LIMIT {limit}"
    );
    let metrics = metrics.into_iter().map(|(project, name)| {
        let dims = telemetry::collect(db, &sql, [&project, &name, &from], |row| {
            read_json(row.get(0)?)
        })?;
        Ok((project, name, dims))
    });
    metrics.collect()
}

fn read_json<T: DeserializeOwned>(stored: String) -> Result<T> {
    serde_json::from_str(&stored).map_err(internal)
}

struct Row {
    at: i64,
    /// The seconds the row covers: the embedded stores fold old minutes into hours.
    grain: i64,
    dims: Dims,
    h: Histogram,
}

fn rows(
    db: &telemetry::Connection,
    id: &str,
    name: &str,
    (from, to): (DateTime<Utc>, DateTime<Utc>),
    mut each: impl FnMut(Row) -> Result<()>,
) -> Result<()> {
    let (table, grain, buckets) = if cfg!(feature = "pgch") {
        let (table, grain) = table(from, to);
        let buckets =
            "toJSONString(mapFromArrays(tupleElement(buckets,1),tupleElement(buckets,2)))";
        (table, grain.to_string(), buckets)
    } else {
        ("metric_histograms", "grain_seconds".into(), "buckets")
    };
    let sql = format!(
        "SELECT {},{grain},{},cnt,total,min_val,max_val,zero_cnt,
            CASE WHEN weight_squares>0 THEN weight_squares ELSE cnt*1000 END,{buckets}
        FROM {table} WHERE project_id=? AND name=? AND recorded_at BETWEEN ? AND ?",
        telemetry::epoch("recorded_at"),
        *DIMENSIONS
    );
    let args = [id.to_owned(), name.to_owned(), stamp(from), stamp(to)];
    telemetry::collect(db, &sql, args, |row| {
        let h = Histogram {
            count: row.get(3)?,
            total: row.get(4)?,
            min: row.get(5)?,
            max: row.get(6)?,
            zero: row.get(7)?,
            squares: row.get(8)?,
            buckets: read_json(row.get(9)?)?,
        };
        if h.count <= 0. {
            return Ok(());
        }
        each(Row {
            at: row.get(0)?,
            grain: row.get(1)?,
            dims: read_json(row.get(2)?)?,
            h,
        })
    })?;
    Ok(())
}

pub(crate) fn matches(dims: &Dims, key: &str, value: &str) -> bool {
    dims.get(key).map_or("", String::as_str) == value
}

/// The histogram of each step, with the seconds the coarsest row in it covers.
pub(crate) type Points = BTreeMap<i64, (Histogram, i64)>;

/// Merges rows by group and step. `group` names a row's group, or leaves the row out. Past `max`
/// groups the busiest are kept, and the answer says so.
pub(crate) fn groups<K: Ord>(
    db: &telemetry::Connection,
    id: &str,
    name: &str,
    range: (DateTime<Utc>, DateTime<Utc>),
    step: i64,
    max: usize,
    mut group: impl FnMut(&Dims) -> Result<Option<K>>,
) -> Result<(BTreeMap<K, Points>, bool)> {
    let mut groups = BTreeMap::<K, (f64, Points)>::new();
    let mut truncated = false;
    rows(db, id, name, range, |row| {
        let Some(key) = group(&row.dims)? else {
            return Ok(());
        };
        if groups.len() >= max.saturating_mul(2).max(max.saturating_add(2000))
            && !groups.contains_key(&key)
        {
            truncated = true;
            return Ok(());
        }
        let (count, points) = groups.entry(key).or_default();
        *count += row.h.count;
        let point = points.entry(row.at.div_euclid(step) * step).or_default();
        point.0.merge(row.h);
        point.1 = point.1.max(row.grain);
        Ok(())
    })?;
    let mut busiest: Vec<_> = groups.into_iter().collect();
    if busiest.len() > max {
        truncated = true;
        busiest.sort_by(|a, b| b.1.0.total_cmp(&a.1.0));
        busiest.truncate(max);
    }
    let groups = busiest.into_iter().map(|(key, (_, points))| (key, points));
    Ok((groups.collect(), truncated))
}

/// Divides what covers more than a step evenly over the steps it covers inside the range, or an
/// hour would stand in the :00 bucket of a 15 minute chart. Only for charts and PromQL's running
/// totals: what counts events (SLOs, alerts) reads the points as stored.
pub(crate) fn spread(points: Points, step: i64, from: i64, to: i64) -> BTreeMap<i64, Histogram> {
    let mut out = BTreeMap::<i64, Histogram>::new();
    let range = from.div_euclid(step) * step..=to;
    for (at, (mut h, grain)) in points {
        let mut steps = vec![at];
        if grain > step {
            steps = (at..at + grain).step_by(step as usize).collect();
            steps.retain(|t| range.contains(t));
            if steps.is_empty() {
                steps.push(at)
            }
            h.scale(1. / steps.len() as f64);
        }
        for t in steps {
            out.entry(t).or_default().merge(h.clone())
        }
    }
    out
}

static FIELDS: LazyLock<String> = LazyLock::new(|| {
    let dims = if cfg!(feature = "pgch") {
        format!("{},tags", COLUMNS.map(|(_, column)| column).join(","))
    } else {
        "dims".into()
    };
    format!(
        "project_id,name,recorded_at,{dims},buckets,cnt,total,min_val,max_val,zero_cnt,weight_squares"
    )
});

pub(crate) struct Writer<'a>(telemetry::Inserter<'a>);

impl<'a> Writer<'a> {
    pub fn new(db: &'a telemetry::Connection) -> Self {
        Self(telemetry::Inserter::new(
            db,
            "metric_histograms",
            FIELDS.as_str(),
        ))
    }

    pub fn add(
        &mut self,
        project: &str,
        name: &str,
        tags: &Dims,
        time: u64,
        h: Histogram,
    ) -> Result<()> {
        let seconds = if time == 0 {
            Utc::now().timestamp()
        } else {
            (time / 1_000_000_000) as i64
        };
        let at = DateTime::from_timestamp(seconds.div_euclid(60) * 60, 0).ok_or_else(invalid)?;
        let mut values = vec![project.to_owned(), name.to_owned()];
        let buckets = if cfg!(feature = "pgch") {
            values.push(at.format("%Y-%m-%d %H:%M:%S").to_string());
            let mut tags = tags.clone();
            values.extend(COLUMNS.map(|(key, _)| tags.remove(key).unwrap_or_default()));
            values.push(json!(tags).to_string());
            format!(
                "({:?},{:?})",
                h.buckets.keys().collect::<Vec<_>>(),
                h.buckets.values().collect::<Vec<_>>()
            )
        } else {
            values.extend([stamp(at), json!(tags).to_string()]);
            json!(h.buckets).to_string()
        };
        values.push(buckets);
        let numbers = [h.count, h.total, h.min, h.max, h.zero, h.squares];
        let row = values.iter().map(|v| v as &dyn telemetry::ToSql);
        let row = row.chain(numbers.iter().map(|n| n as &dyn telemetry::ToSql));
        Ok(self.0.add(&row.collect::<Vec<_>>())?)
    }

    pub fn finish(self) -> Result<()> {
        Ok(self.0.finish()?)
    }
}
