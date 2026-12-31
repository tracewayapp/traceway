//! What each user's conversations add up to.

use super::{
    ai_traces::scope,
    grouped::{self, Grouped, number, quantiles, whole_sum},
};
use crate::{
    db::telemetry,
    error::Result,
    models::ai_trace::{Search, User},
};

pub fn list(
    db: &telemetry::Connection,
    project: &str,
    search: &Search,
) -> Result<(Vec<User>, usize)> {
    let mut scope = scope(search, project);
    scope.and("e.user_id!='' AND e.conversation_id!=''", []);
    scope.filter("e.user_id", &search.search, "", "");
    let by_conversation = "GROUP BY e.user_id,e.conversation_id";
    let users = Grouped {
        columns: vec![
            ("user_id", "u.person".into()),
            ("conversation_count", "count(*)".into()),
            ("total_calls", whole_sum("u.calls")),
            ("avg_turns", "avg(u.calls)".into()),
            ("min_turns", "min(u.calls)".into()),
            ("median_turns", telemetry::quantile("u.calls", 0.5)),
            ("avg_conversation_cost", "avg(u.cost)".into()),
            ("total_cost", "sum(u.cost)".into()),
            ("flagged_conversation_count", whole_sum("u.flag")),
            ("total_tokens", whole_sum("u.tokens")),
            ("last_seen", "max(u.seen)".into()),
        ],
        from: format!(
            "FROM (SELECT e.user_id AS person,count(*) AS calls,sum(e.total_cost) AS cost,{} AS tokens,
            max(e.flagged) AS flag,max(e.recorded_at) AS seen {} {by_conversation}) u GROUP BY u.person",
            whole_sum("e.total_tokens"),
            scope.from
        ),
        args: scope.args.clone(),
        orders: &[
            ("total_cost", |a: &User, b| {
                a.total_cost.total_cmp(&b.total_cost)
            }),
            ("user_id", |a, b| a.user_id.cmp(&b.user_id)),
            ("conversation_count", |a, b| {
                a.conversation_count.cmp(&b.conversation_count)
            }),
            ("total_calls", |a, b| a.total_calls.cmp(&b.total_calls)),
            ("avg_turns", |a, b| a.avg_turns.total_cmp(&b.avg_turns)),
            ("min_turns", |a, b| a.min_turns.cmp(&b.min_turns)),
            ("median_turns", |a, b| {
                a.median_turns.total_cmp(&b.median_turns)
            }),
            ("avg_conversation_cost", |a, b| {
                a.avg_cost_per_conversation
                    .total_cmp(&b.avg_cost_per_conversation)
            }),
            ("flagged_conversation_count", |a, b| {
                a.flagged_conversation_count
                    .cmp(&b.flagged_conversation_count)
            }),
            ("total_tokens", |a, b| a.total_tokens.cmp(&b.total_tokens)),
            ("last_seen", |a, b| a.last_seen.cmp(&b.last_seen)),
        ],
        read,
    };
    let count = || Ok(scope.count(db, "uniq(e.user_id)")?);
    grouped::list(db, &users, search, count, |all| {
        if !telemetry::QUANTILES {
            let turns = format!(
                "SELECT 0,e.user_id,count(*) {} {by_conversation}",
                scope.from
            );
            let mut found = quantiles(db, &turns, &scope.args, [0.5])?;
            for user in all {
                [user.median_turns] = found.remove(&user.user_id).unwrap_or_default();
            }
        }
        Ok(())
    })
}

fn read(row: &telemetry::Row) -> Result<User> {
    Ok(User {
        user_id: row.get("user_id")?,
        conversation_count: row.get("conversation_count")?,
        total_calls: row.get("total_calls")?,
        avg_turns: number(row, "avg_turns")?,
        min_turns: row.get("min_turns")?,
        median_turns: number(row, "median_turns")?,
        avg_cost_per_conversation: number(row, "avg_conversation_cost")?,
        total_cost: number(row, "total_cost")?,
        flagged_conversation_count: row.get("flagged_conversation_count")?,
        total_tokens: row.get("total_tokens")?,
        last_seen: telemetry::time(row.get("last_seen")?)?,
    })
}
