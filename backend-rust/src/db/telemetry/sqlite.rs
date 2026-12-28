//! Telemetry in a SQLite file next to the main database.

use std::collections::BTreeMap;

use rusqlite::{functions::FunctionFlags, types::FromSql};

use super::{Connection, DURATION_BUCKETS, Result, params_from_iter, rows::KEYS};
use crate::{SQLITE_TELEMETRY, db::embedded, monitoring::sql};

fn file(path: &str) -> String {
    format!("{}_telemetry.db", path.strip_suffix(".db").unwrap_or(path))
}

/// Opens the telemetry of the main database at `path`.
pub fn open_store(path: &str) -> anyhow::Result<Connection> {
    embedded::connect(&file(path), true)
}

/// How many uploads that only append rows are stored side by side.
pub fn writers() -> usize {
    1
}

/// What the rows of a table are sorted by before they are stored. Each index then gets them in its own
/// order, or nearly, and writes a page of it once instead of for every row.
pub fn sorted_by(table: &str) -> Option<[&'static str; KEYS]> {
    Some(match table {
        "log_records" => ["project_id", "timestamp", "service_name"],
        "spans_v2" | "endpoints_v2" | "tasks_v2" => ["project_id", "recorded_at", "trace_id"],
        "metric_points" => ["project_id", "name", "recorded_at"],
        _ => return None,
    })
}

pub fn migrate(db: &mut Connection) -> anyhow::Result<()> {
    embedded::migrate(db, "sqlite_telemetry", SQLITE_TELEMETRY)
}

/// Opens further connections of the database for reads.
pub fn reader(
    _: &Connection,
    path: &str,
) -> anyhow::Result<impl Fn() -> anyhow::Result<Connection> + Send + Sync + 'static> {
    let file = file(path);
    Ok(move || {
        sql::before_open();
        let db = Connection::open(&file)?;
        embedded::telemetry_settings(&db)?;
        // What must not wait for a writer must not be one.
        db.execute_batch("PRAGMA query_only=ON")?;
        define_duration_bucket(&db)?;
        sql::hook(&db, true);
        Ok(db)
    })
}

fn define_duration_bucket(db: &Connection) -> Result<()> {
    let flags = FunctionFlags::SQLITE_UTF8 | FunctionFlags::SQLITE_DETERMINISTIC;
    db.create_scalar_function("duration_bucket", 1, flags, |call| {
        let nanos: i64 = call.get(0)?;
        let doublings = (nanos.max(1) as f64).log2();
        Ok((doublings * f64::from(DURATION_BUCKETS)).floor() as i64)
    })
}

/// The values around the quantiles of one group, by their position in it.
#[derive(Default)]
struct Group {
    size: i64,
    values: Vec<(i64, f64)>,
}

impl Group {
    fn quantile(&self, q: f64) -> f64 {
        let position = (self.size - 1) as f64 * q;
        let at = |wanted: i64| {
            let found = self.values.iter().find(|(position, _)| *position == wanted);
            found.map(|(_, value)| *value)
        };
        let below = position as i64;
        let low = at(below).unwrap_or_default();
        match at(below + 1) {
            Some(high) => low + position.fract() * (high - low),
            None => low,
        }
    }
}

/// The quantiles of `v` in each group `k` of `values`, which selects both; NULLs are left out.
/// SQLite has no function for them: it reads the values at the two positions around each one.
pub fn quantiles<K: FromSql + Ord>(
    db: &Connection,
    values: &str,
    args: &[String],
    qs: &[f64],
) -> Result<BTreeMap<K, Vec<f64>>> {
    let positions: Vec<_> = qs
        .iter()
        .map(|q| format!("CAST((n-1)*{q} AS INTEGER),CAST((n-1)*{q} AS INTEGER)+1"))
        .collect();
    let mut statement = db.prepare(&format!(
        "SELECT k,n,i,v FROM (
            SELECT k,v,row_number() OVER (PARTITION BY k ORDER BY v)-1 AS i,
                count(*) OVER (PARTITION BY k) AS n
            FROM ({values}) WHERE v IS NOT NULL
         ) WHERE i IN ({})",
        positions.join(",")
    ))?;
    let mut rows = statement.query(params_from_iter(args))?;
    let mut groups = BTreeMap::<K, Group>::new();
    while let Some(row) = rows.next()? {
        let group = groups.entry(row.get(0)?).or_default();
        group.size = row.get(1)?;
        group.values.push((row.get(2)?, row.get(3)?));
    }
    let quantiles = |group: Group| qs.iter().map(|q| group.quantile(*q)).collect();
    Ok(groups
        .into_iter()
        .map(|(k, group)| (k, quantiles(group)))
        .collect())
}
