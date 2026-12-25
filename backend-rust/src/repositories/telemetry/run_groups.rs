//! The latencies of every endpoint or task, and how much each endpoint needs attention.

use std::collections::HashMap;

use chrono::{DateTime, Utc};

pub use super::store::run_groups::page;
use super::{
    quantiles::runs,
    scope::Scope,
    store::run_groups::{ENDPOINTS, SLOW},
};
use crate::{
    db::telemetry::{self, QUANTILES, params_from_iter, quantile, tally},
    error::Result,
    models::{
        page::Page,
        run::Kind,
        run_group::{Group, Impact, Order, Sort},
    },
    time::display_date,
};

/// Every group of `scope`. `impact` are more columns, and `tail` orders and cuts the groups.
pub fn read(
    db: &telemetry::Connection,
    kind: Kind,
    scope: &Scope,
    impact: &str,
    tail: &str,
    quantile_of: fn(&[i64], f64) -> f64,
) -> Result<Vec<Group>> {
    let name = kind.column();
    let (status, slow) = match kind {
        Kind::Task => ("0", "0"),
        Kind::Endpoint => ("e.status_code", "coalesce(s.offset_ms,0)"),
    };
    let good = format!("750000000+{slow}*1000000");
    let fair = format!("1500000000+{slow}*1000000");
    let [p50, p95, p99] = [0.5, 0.95, 0.99].map(|q| quantile("e.duration", q));
    let with_offsets = |table: &str| {
        let join = format!(
            " e LEFT JOIN {table} s ON e.project_id=s.project_id AND e.endpoint=s.endpoint WHERE"
        );
        scope.from.replacen(" e WHERE", &join, 1)
    };
    let (from, groups, stream) = match kind {
        Kind::Task => (scope.from.clone(), "e.task_name", "0"),
        Kind::Endpoint => (with_offsets(SLOW), ENDPOINTS.0, ENDPOINTS.1),
    };
    let sql = format!(
        "SELECT {name} AS name,count(*) AS total,{p50} AS p50,{p95} AS p95,{p99} AS p99,avg(e.duration) AS mean,\
max(e.recorded_at) AS seen,max(e.is_root),max(CASE WHEN e.is_root=0 THEN 1 ELSE 0 END),{stream} AS stream,{slow} AS slow,\
{} AS satisfied,{} AS tolerating,{} AS client,{} AS server{impact} {from} GROUP BY {groups} {tail}",
        tally(&format!("e.duration<={good} AND {status}<500")),
        tally(&format!(
            "e.duration>{good} AND e.duration<={fair} AND {status}<500"
        )),
        tally(&format!("{status}>=400 AND {status}<500")),
        tally(&format!("{status}>=500")),
    );
    let mut groups = db
        .prepare(&sql)?
        .query_map(params_from_iter(scope.args.iter()), from_row)?
        .collect::<telemetry::Result<Vec<_>>>()?;
    if !QUANTILES {
        let mut latencies = HashMap::new();
        let sql = format!("SELECT 0,{name},e.duration {}", scope.from);
        runs(db, &sql, &scope.args, |_, name, sorted| {
            latencies.insert(name, [0.5, 0.95, 0.99].map(|q| quantile_of(sorted, q)));
        })?;
        for group in &mut groups {
            [group.p50, group.p95, group.p99] = latencies.remove(&group.name).unwrap_or_default();
        }
    }
    for group in groups.iter_mut().filter(|group| group.stream) {
        (group.p50, group.p95, group.p99, group.avg) = (0., 0., 0., 0.);
    }
    Ok(groups)
}

fn from_row(row: &telemetry::Row) -> telemetry::Result<Group> {
    let latency = |column| {
        row.get::<_, Option<f64>>(column)
            .map(Option::unwrap_or_default)
    };
    Ok(Group {
        name: row.get(0)?,
        count: row.get(1)?,
        p50: latency(2)?,
        p95: latency(3)?,
        p99: latency(4)?,
        avg: latency(5)?,
        last: display_date(row.get(6)?),
        root: row.get(7)?,
        child: row.get(8)?,
        stream: row.get(9)?,
        offset: row.get::<_, i64>(10)? * 1_000_000,
        satisfied: row.get(11)?,
        tolerating: row.get(12)?,
        client_errors: row.get(13)?,
        server_errors: row.get(14)?,
    })
}

/// The requests of a project that end when they are answered.
fn requests(project: &str, from: DateTime<Utc>, to: DateTime<Utc>) -> Scope {
    let mut scope = Scope::new(Kind::Endpoint.table(), project, from, to);
    scope.and("e.is_stream=0", []);
    scope
}

/// Every endpoint's name, request count, impact score and its reason, for alert rules.
pub fn impacts(
    db: &telemetry::Connection,
    project: &str,
    from: DateTime<Utc>,
    to: DateTime<Utc>,
) -> Result<Vec<(String, usize, f64, String)>> {
    let nearest = |sorted: &[i64], q: f64| sorted[((sorted.len() - 1) as f64 * q) as usize] as f64;
    let scope = requests(project, from, to);
    let groups = read(db, Kind::Endpoint, &scope, "", "", nearest)?;
    Ok(groups
        .into_iter()
        .map(|group| {
            let Impact { score, reason } = group.impact();
            (group.name, group.count as usize, score, reason)
        })
        .collect())
}

/// The ten endpoints with the highest impact.
pub fn worst(
    db: &telemetry::Connection,
    project: &str,
    from: DateTime<Utc>,
    to: DateTime<Utc>,
) -> Result<Vec<Group>> {
    let sort = Sort {
        order: Order::Impact,
        ascending: false,
    };
    let scope = requests(project, from, to);
    let first = Page::new(1, 10);
    let (groups, _) = page(db, Kind::Endpoint, &scope, sort, first)?;
    Ok(groups)
}
