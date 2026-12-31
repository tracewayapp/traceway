//! SQLite sorts all rows to group them and has no quantiles, so they are read once and added up here.

use std::collections::HashMap;

use rusqlite::types::ValueRef;

use crate::{
    db::telemetry::{self, params_from_iter},
    error::Result,
    models::{run::Kind, run_group::Group},
    repositories::telemetry::scope::Scope,
    time::display_date,
};

pub use crate::repositories::telemetry::embedded::run_groups::page;

const MILLISECOND: i64 = 1_000_000;
/// How long a request takes at most that satisfies, and one that is tolerated.
const GOOD: i64 = 750 * MILLISECOND;
const FAIR: i64 = 1500 * MILLISECOND;

/// The runs of one endpoint or task so far.
#[derive(Default)]
struct Runs {
    durations: Vec<i64>,
    /// When the last one was recorded, as it is stored.
    last: Vec<u8>,
    root: bool,
    child: bool,
    stream: bool,
    /// In nanoseconds.
    offset: i64,
    satisfied: i64,
    tolerating: i64,
    client_errors: i64,
    server_errors: i64,
}

impl Runs {
    fn add(&mut self, duration: i64, status: i64) {
        self.durations.push(duration);
        if status < 500 {
            let duration = duration.saturating_sub(self.offset);
            self.satisfied += i64::from(duration <= GOOD);
            self.tolerating += i64::from(duration > GOOD && duration <= FAIR);
        }
        self.client_errors += i64::from((400..500).contains(&status));
        self.server_errors += i64::from(status >= 500);
    }

    fn group(mut self, name: String, quantile_of: fn(&[i64], f64) -> f64) -> Group {
        self.durations.sort_unstable();
        let count = self.durations.len();
        let sum: i128 = self.durations.iter().map(|d| i128::from(*d)).sum();
        let measured = |value: f64| if self.stream { 0. } else { value };
        let quantile = |q| measured(quantile_of(&self.durations, q));
        Group {
            p50: quantile(0.5),
            p95: quantile(0.95),
            p99: quantile(0.99),
            avg: measured(sum as f64 / count.max(1) as f64),
            count: count as i64,
            last: display_date(String::from_utf8_lossy(&self.last).into_owned()),
            root: self.root,
            child: self.child,
            stream: self.stream,
            offset: self.offset,
            satisfied: self.satisfied,
            tolerating: self.tolerating,
            client_errors: self.client_errors,
            server_errors: self.server_errors,
            name,
        }
    }
}

/// Every group of `scope`.
pub fn read(
    db: &telemetry::Connection,
    kind: Kind,
    scope: &Scope,
    quantile_of: fn(&[i64], f64) -> f64,
) -> Result<Vec<Group>> {
    let offsets = match kind {
        Kind::Task => HashMap::new(),
        Kind::Endpoint => offsets(db, scope)?,
    };
    let (status, stream) = match kind {
        Kind::Task => ("0", "0"),
        Kind::Endpoint => ("e.status_code", "e.is_stream"),
    };
    let mut statement = db.prepare(&format!(
        "SELECT {},e.duration,{status},e.recorded_at,e.is_root,{stream} {}",
        kind.column(),
        scope.from
    ))?;
    let mut rows = statement.query(params_from_iter(scope.args.iter()))?;
    let mut groups = HashMap::<Vec<u8>, Runs>::new();
    while let Some(row) = rows.next()? {
        let name = bytes(row.get_ref(0)?);
        if !groups.contains_key(name) {
            let offset = offsets.get(name).copied().unwrap_or_default();
            let runs = Runs {
                offset,
                ..Runs::default()
            };
            groups.insert(name.into(), runs);
        }
        let Some(runs) = groups.get_mut(name) else {
            continue;
        };
        runs.add(row.get(1)?, row.get(2)?);
        let recorded = bytes(row.get_ref(3)?);
        if runs.last.as_slice() < recorded {
            runs.last.clear();
            runs.last.extend_from_slice(recorded);
        }
        match row.get::<_, i64>(4)? {
            0 => runs.child = true,
            _ => runs.root = true,
        }
        runs.stream |= row.get::<_, bool>(5)?;
    }
    let named = |(name, runs): (Vec<u8>, Runs)| {
        let name = String::from_utf8_lossy(&name).into_owned();
        runs.group(name, quantile_of)
    };
    Ok(groups.into_iter().map(named).collect())
}

/// By how much the endpoints of the project may be slower than others, in nanoseconds.
fn offsets(db: &telemetry::Connection, scope: &Scope) -> Result<HashMap<Vec<u8>, i64>> {
    let mut statement =
        db.prepare_cached("SELECT endpoint,offset_ms FROM slow_endpoints WHERE project_id=?")?;
    let offsets = statement.query_map([&scope.args[0]], |row| {
        let milliseconds: i64 = row.get(1)?;
        Ok((bytes(row.get_ref(0)?).into(), milliseconds * MILLISECOND))
    })?;
    Ok(offsets.collect::<telemetry::Result<_>>()?)
}

fn bytes(value: ValueRef<'_>) -> &[u8] {
    value.as_bytes().unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{repositories::telemetry::quantiles::percentile, time::date};

    #[test]
    fn runs_add_up() {
        let folder = tempfile::tempdir().unwrap();
        let path = folder.path().join("traceway.db");
        let db = telemetry::open(path.to_str().unwrap()).unwrap();
        db.execute(
            "INSERT INTO slow_endpoints(project_id,endpoint,offset_ms) VALUES ('p','GET /slow',1000),('q','GET /',9000)",
            [],
        )
        .unwrap();
        let add = |project: &str,
                   name: &str,
                   milliseconds: i64,
                   status: i64,
                   root: bool,
                   stream: bool| {
            let second = 10 + db.last_insert_rowid() % 40;
            db.execute(
                "INSERT INTO endpoints_v2(id,project_id,trace_id,span_id,endpoint,duration,status_code,is_root,is_stream,recorded_at)
                VALUES (?,?,'t','s',?,?,?,?,?,?)",
                telemetry::params![
                    uuid::Uuid::new_v4().to_string(),
                    project,
                    name,
                    milliseconds * MILLISECOND,
                    status,
                    root,
                    stream,
                    format!("2026-03-01T10:00:{second}.000000000Z")
                ],
            )
            .unwrap();
        };
        for (milliseconds, status) in [
            (100, 200),
            (750, 404),
            (751, 200),
            (1500, 200),
            (1501, 200),
            (10, 500),
        ] {
            add("p", "GET /", milliseconds, status, true, false);
            add("p", "GET /slow", milliseconds + 1000, status, false, false);
        }
        add("p", "GET /events", 60_000, 200, true, true);
        add("q", "GET /", 100, 200, true, false);
        let day = |at: &str| date(at).unwrap();
        let (from, to) = (day("2026-03-01T00:00:00Z"), day("2026-03-02T00:00:00Z"));
        let scope = Scope::new(Kind::Endpoint.table(), "p", from, to);
        let mut groups = read(&db, Kind::Endpoint, &scope, percentile).unwrap();
        groups.sort_by(|a, b| a.name.cmp(&b.name));
        let names: Vec<_> = groups.iter().map(|group| group.name.as_str()).collect();
        assert_eq!(names, ["GET /", "GET /events", "GET /slow"]);
        let [normal, stream, slow] = &groups[..] else {
            panic!("three groups");
        };
        // The slow one may take a second longer, so both satisfy as often.
        for group in [normal, slow] {
            assert_eq!(group.count, 6);
            assert_eq!((group.satisfied, group.tolerating), (2, 2));
            assert_eq!((group.client_errors, group.server_errors), (1, 1));
        }
        assert_eq!((normal.root, normal.child), (true, false));
        assert_eq!((slow.root, slow.child), (false, true));
        assert_eq!((normal.offset, slow.offset), (0, 1000 * MILLISECOND));
        let durations = [10, 100, 750, 751, 1500, 1501].map(|ms| ms * MILLISECOND);
        assert_eq!(normal.p50, percentile(&durations, 0.5));
        assert_eq!(normal.p99, percentile(&durations, 0.99));
        assert_eq!(normal.avg, durations.iter().sum::<i64>() as f64 / 6.);
        assert_eq!((stream.count, stream.p95, stream.avg), (1, 0., 0.));
        assert!(stream.stream);
    }
}
