//! SQLite and DuckDB keep no rollups of metrics: there is nothing to repair.

use crate::{Connection, db::telemetry, repositories::telemetry::metric_rollup_repair::Guard};

pub const HAS_ROLLUPS: bool = false;

pub struct Rollups;

impl Rollups {
    pub fn of(_: &telemetry::Connection) -> anyhow::Result<Self> {
        Ok(Self)
    }

    pub fn repair(&self, _: Guard) -> anyhow::Result<Vec<String>> {
        Ok(vec![])
    }
}

pub fn lock(_: &Connection) -> anyhow::Result<bool> {
    Ok(false)
}

pub fn holds_lock(_: &Connection) -> anyhow::Result<bool> {
    Ok(false)
}

pub fn unlock(_: &Connection) -> anyhow::Result<bool> {
    Ok(false)
}
