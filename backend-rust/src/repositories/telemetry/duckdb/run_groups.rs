use crate::{
    db::telemetry,
    error::Result,
    models::{run::Kind, run_group::Group},
    repositories::telemetry::{run_groups_query::grouped, scope::Scope},
};

pub use crate::repositories::telemetry::embedded::run_groups::page;

/// The offsets of the endpoints that are expected to be slow.
pub const SLOW: &str = "slow_endpoints";
/// What the requests of an endpoint are grouped by, and whether it streams.
pub const ENDPOINTS: (&str, &str) = ("e.endpoint,s.offset_ms", "max(e.is_stream)");

/// Every group of `scope`.
pub fn read(
    db: &telemetry::Connection,
    kind: Kind,
    scope: &Scope,
    _: fn(&[i64], f64) -> f64,
) -> Result<Vec<Group>> {
    grouped(db, kind, scope, "", "")
}
