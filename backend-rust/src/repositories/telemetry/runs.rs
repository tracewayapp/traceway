//! The requests of endpoints and the runs of tasks, one by one.

use chrono::{DateTime, TimeDelta, Utc};
use uuid::Uuid;

pub use super::store::runs::ATTRIBUTES;
use super::{
    attributes,
    quantiles::{percentile, runs},
    scope::Scope,
};
use crate::{
    db::telemetry::{self, QUANTILES, params_from_iter, quantiles_of, tally},
    error::Result,
    models::{
        attribute_filter::AttributeFilter,
        page::Page,
        run::{EndpointStats, Kind, Name, Run, RunStats},
    },
    time::{display_date, stamp},
};

/// The runs of one name.
pub fn named(
    kind: Kind,
    name: &str,
    project: &str,
    from: DateTime<Utc>,
    to: DateTime<Utc>,
) -> Scope {
    let mut scope = Scope::new(kind.table(), project, from, to);
    scope.and(&format!("{}=?", kind.column()), [name.into()]);
    scope
}

/// Leaves the runs in `scope` with attributes that pass the filters.
pub fn filter(scope: &mut Scope, search: &str, filters: &[AttributeFilter]) {
    let search = search.trim();
    if !search.is_empty() {
        scope.and(&attributes::any_value(ATTRIBUTES), [search.into()]);
    }
    for filter in filters {
        if !filter.key.is_empty() {
            let (test, args) = attributes::test(filter, ATTRIBUTES);
            scope.and(&test, args);
        }
    }
}

/// A page of the runs of `scope`, and how many there are.
pub fn list(
    db: &telemetry::Connection,
    kind: Kind,
    scope: &Scope,
    order_by: &str,
    ascending: bool,
    page: Page,
) -> Result<(Vec<Run>, usize)> {
    let order = match order_by {
        "duration" => "duration",
        "status_code" if kind == Kind::Endpoint => "status_code",
        "body_size" if kind == Kind::Endpoint => "body_size",
        _ => "recorded_at",
    };
    let direction = if ascending { "ASC" } else { "DESC" };
    let total = scope.count(db, "count(*)")?;
    let data = db
        .prepare_cached(&format!(
            "SELECT e.* {} ORDER BY e.{order} {direction},e.recorded_at DESC,e.id LIMIT {} OFFSET {}",
            scope.from,
            page.size(),
            page.offset()
        ))?
        .query_map(params_from_iter(scope.args.iter()), |row| read(row, kind))?
        .collect::<telemetry::Result<_>>()?;
    Ok((data, total))
}

/// Statistics of every run in `scope`, which covers `minutes`.
pub fn stats(
    db: &telemetry::Connection,
    scope: &Scope,
    kind: Kind,
    minutes: f64,
) -> Result<RunStats> {
    let (status, stream) = match kind {
        Kind::Task => ("0", "0"),
        Kind::Endpoint => ("e.status_code", "max(e.is_stream)"),
    };
    let quantiles = [0.5, 0.95, 0.99];
    let [p50, p95, p99] = quantiles_of("e.duration", quantiles);
    let sql = format!(
        "SELECT count(*),avg(e.duration),{p50},{p95},{p99},{stream},{},{},{} {}",
        tally(&format!("{status}>=500")),
        tally(&format!("e.duration<=500000000 AND {status}<500")),
        tally(&format!(
            "e.duration>500000000 AND e.duration<=2000000000 AND {status}<500"
        )),
        scope.from
    );
    let args = params_from_iter(scope.args.iter());
    let [
        count,
        mean,
        mut p50,
        mut p95,
        mut p99,
        stream,
        errors,
        satisfied,
        tolerating,
    ] = db.prepare_cached(&sql)?.query_row(args, |row| {
        let mut numbers = [0.; 9];
        for (column, number) in numbers.iter_mut().enumerate() {
            *number = row.get::<_, Option<f64>>(column)?.unwrap_or_default();
        }
        Ok(numbers)
    })?;
    if !QUANTILES {
        let sql = format!("SELECT 0,'',e.duration {}", scope.from);
        runs(db, &sql, &scope.args, |_, _, sorted| {
            [p50, p95, p99] = quantiles.map(|q| percentile(sorted, q));
        })?;
    }
    let is_stream = stream != 0.;
    let measured = |value: f64| if is_stream { 0. } else { value };
    let millis = |nanos: f64| measured(nanos / 1e6);
    let runs = count.max(1.);
    Ok(RunStats {
        count: count as i64,
        avg_duration: millis(mean),
        median_duration: millis(p50),
        p95_duration: millis(p95),
        p99_duration: millis(p99),
        throughput: count / minutes.max(1.),
        endpoint: (kind == Kind::Endpoint).then(|| EndpointStats {
            apdex: measured((satisfied + tolerating * 0.5) / runs),
            error_rate: errors * 100. / runs,
            is_stream,
        }),
    })
}

/// The run `id`. The time it was recorded, even roughly, spares a look into every day there is.
pub fn find(
    db: &telemetry::Connection,
    kind: Kind,
    project: &str,
    id: Uuid,
    recorded_at: Option<DateTime<Utc>>,
) -> telemetry::Result<Option<Run>> {
    let table = kind.table();
    let mut sql = format!("SELECT * FROM {table} WHERE project_id=? AND id=?");
    let mut args = vec![project.to_owned(), id.to_string()];
    if let Some(bounds) = recorded_at.and_then(near) {
        sql += " AND recorded_at BETWEEN ? AND ?";
        args.extend(bounds);
    }
    sql += " ORDER BY recorded_at DESC LIMIT 1";
    let mut statement = db.prepare(&sql)?;
    let mut rows = statement.query(params_from_iter(args))?;
    rows.next()?.map(|row| read(row, kind)).transpose()
}

/// The two days before and after a time that a client may only know roughly.
fn near(at: DateTime<Utc>) -> Option<[String; 2]> {
    let margin = TimeDelta::hours(48);
    let from = at.checked_sub_signed(margin)?;
    let to = at.checked_add_signed(margin)?;
    Some([stamp(from), stamp(to)])
}

pub fn read(row: &telemetry::Row, kind: Kind) -> telemetry::Result<Run> {
    Ok(Run {
        id: row.get("id")?,
        project_id: row.get("project_id")?,
        name: match kind {
            Kind::Endpoint => Name::Endpoint {
                endpoint: row.get("endpoint")?,
                status_code: row.get("status_code")?,
                body_size: row.get("body_size")?,
                is_stream: row.get("is_stream")?,
            },
            Kind::Task => Name::Task {
                task_name: row.get("task_name")?,
            },
        },
        duration: row.get("duration")?,
        recorded_at: display_date(row.get("recorded_at")?),
        client_ip: row.get("client_ip")?,
        attributes: row.get("attributes")?,
        app_version: row.get("app_version")?,
        server_name: row.get("server_name")?,
        trace_id: row.get("trace_id")?,
        span_id: row.get("span_id")?,
        parent_span_id: row.get("parent_span_id")?,
        is_root: row.get("is_root")?,
    })
}
