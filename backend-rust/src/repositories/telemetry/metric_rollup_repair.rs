//! Merging the rollup rows of metrics that unsorted tag maps split into several series. Only ClickHouse
//! has rollups.

pub use super::store::metric_rollup_repair::{HAS_ROLLUPS, Rollups, holds_lock, lock, unlock};

/// Asked before every step that changes data. An error stops the pass.
pub type Guard<'a> = &'a dyn Fn(&str) -> anyhow::Result<()>;
