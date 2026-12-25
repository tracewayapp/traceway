//! Conversations, a page at a time.

use super::grouped;
use crate::{
    db::telemetry,
    error::{Result, err},
    models::ai_trace::{Conversation, Search, Thresholds},
    repositories::telemetry::grouped::{Grouped, number},
};

pub fn page(
    db: &telemetry::Connection,
    conversations: &Grouped<Conversation>,
    search: &Search,
) -> Result<(Vec<Conversation>, usize, Thresholds)> {
    let (count, thresholds) = thresholds(db, conversations)?;
    let page = grouped::page(conversations, db, search)?;
    Ok((page, count, thresholds))
}

/// The thresholds as ClickHouse computes them, and the number of conversations.
fn thresholds(
    db: &telemetry::Connection,
    conversations: &Grouped<Conversation>,
) -> Result<(usize, Thresholds)> {
    let sql = format!(
        "SELECT count(*) AS conversations,quantile(0.95)(total_cost) AS p95_cost,quantile(0.95)(turns) AS p95_turns FROM ({})",
        conversations.select()
    );
    let found = telemetry::collect(db, &sql, &conversations.args, |row| {
        let thresholds = Thresholds {
            cost: number(row, "p95_cost")?,
            turns: number(row, "p95_turns")?,
        };
        Ok((row.get("conversations")?, thresholds))
    })?;
    found.into_iter().next().ok_or_else(|| err(500, ""))
}
