//! The latencies of every endpoint or task, from the stores that compute quantiles.

use super::{
    scope::Scope,
    store::run_groups::{ENDPOINTS, SLOW},
};
use crate::{
    db::telemetry::{self, params_from_iter, quantiles_of, tally},
    error::Result,
    models::{run::Kind, run_group::Group},
    time::display_date,
};

/// Every group of `scope`. `impact` are more columns, and `tail`
/// orders and cuts the groups.
pub fn grouped(
    db: &telemetry::Connection,
    kind: Kind,
    scope: &Scope,
    impact: &str,
    tail: &str,
) -> Result<Vec<Group>> {
    let name = kind.column();
    let (status, slow) = match kind {
        Kind::Task => ("0", "0"),
        Kind::Endpoint => ("e.status_code", "coalesce(s.offset_ms,0)"),
    };
    let good = format!("750000000+{slow}*1000000");
    let fair = format!("1500000000+{slow}*1000000");
    let [p50, p95, p99] = quantiles_of("e.duration", [0.5, 0.95, 0.99]);
    let with_offsets = |table: &str| {
        let join = format!(" e LEFT JOIN {table} s ON e.endpoint=s.endpoint WHERE");
        scope.from.replacen(" e WHERE", &join, 1)
    };
    // The offsets are those of the project, which is what a scope binds first.
    let project = scope.args.first().filter(|_| kind == Kind::Endpoint);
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
        .prepare_cached(&sql)?
        .query_map(
            params_from_iter(project.into_iter().chain(&scope.args)),
            from_row,
        )?
        .collect::<telemetry::Result<Vec<_>>>()?;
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
