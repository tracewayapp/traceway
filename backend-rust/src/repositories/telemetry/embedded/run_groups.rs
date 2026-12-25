//! Endpoints and tasks by name, a page at a time.

use crate::{
    db::telemetry,
    error::Result,
    models::{
        page::Page,
        run::Kind,
        run_group::{Group, Order, Sort},
    },
    repositories::telemetry::{quantiles::percentile, run_groups::read, scope::Scope},
    time::date,
};

/// The offsets of the endpoints that are expected to be slow.
pub const SLOW: &str = "slow_endpoints";
/// What the requests of an endpoint are grouped by, and whether it streams.
pub const ENDPOINTS: (&str, &str) = ("e.endpoint,s.offset_ms", "max(e.is_stream)");

/// One page of the groups of `scope`, and how many there are.
pub fn page(
    db: &telemetry::Connection,
    kind: Kind,
    scope: &Scope,
    sort: Sort,
    page: Page,
) -> Result<(Vec<Group>, usize)> {
    let mut ranked: Vec<_> = read(db, kind, scope, "", "", percentile)?
        .into_iter()
        .map(|group| (key(&group, sort.order, kind), group))
        .collect();
    ranked.sort_by(|(a, one), (b, other)| {
        let order = if sort.ascending {
            a.total_cmp(b)
        } else {
            b.total_cmp(a)
        };
        order.then_with(|| one.name.cmp(&other.name))
    });
    let count = ranked.len();
    let rows = ranked
        .into_iter()
        .skip(page.offset())
        .take(page.size())
        .map(|(_, group)| group)
        .collect();
    Ok((rows, count))
}

fn key(group: &Group, order: Order, kind: Kind) -> f64 {
    match order {
        Order::Count => group.count as f64,
        Order::LastSeen => date(&group.last).map_or(0., |at| at.timestamp_micros() as f64),
        Order::P50 => group.p50,
        Order::P95 => group.p95,
        Order::P99 => group.p99,
        Order::Average => group.avg,
        Order::Impact if kind == Kind::Task => group.count as f64 * (group.p95 - group.p50),
        Order::Impact => group.impact().score,
    }
}
