//! The latencies of every endpoint or task, and how much each endpoint needs attention.

use chrono::{DateTime, Utc};

pub use super::store::run_groups::page;
use super::{scope::Scope, store::run_groups::read};
use crate::{
    db::telemetry,
    error::Result,
    models::{
        page::Page,
        run::Kind,
        run_group::{Group, Impact, Order, Sort},
    },
};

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
    let groups = read(db, Kind::Endpoint, &scope, nearest)?;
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
