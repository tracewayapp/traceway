//! What each user's conversations add up to.

use std::sync::Arc;

use axum::{Json, extract::State};
use chrono::{DateTime, Utc};
use serde::Serialize;

use super::{
    Search,
    grouped::{Grouped, number, quantiles, whole_sum},
};
use crate::{
    app::App,
    controllers::groups,
    db::telemetry,
    error::Result,
    middleware::extract::Body,
    models::{page::Paginated, project::Project},
    monitoring,
};

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct User {
    user_id: String,
    conversation_count: i64,
    total_calls: i64,
    avg_turns: f64,
    min_turns: i64,
    median_turns: f64,
    avg_cost_per_conversation: f64,
    total_cost: f64,
    flagged_conversation_count: i64,
    total_tokens: i64,
    last_seen: DateTime<Utc>,
}

impl User {
    fn read(row: &telemetry::Row) -> Result<Self> {
        Ok(Self {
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
}

pub(super) fn grouped(
    State(app): State<Arc<App>>,
    project: Project,
    Body(search): Body<Search>,
) -> Result<Json<Paginated<User>>> {
    let page = search.pagination.check()?;
    let _loading = monitoring::span("loading ai user stats");
    let mut scope = search.scope(&project.id);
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
            ("median_turns", groups::quantile("u.calls", 0.5)),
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
        read: User::read,
    };
    let db = app.view(None)?;
    if cfg!(feature = "pgch") {
        return Ok(Json(Paginated {
            data: users.page(&db, &search)?,
            pagination: page.of(scope.count(&db, "uniq(e.user_id)")?),
        }));
    }
    let mut all = users.all(&db)?;
    if !groups::QUANTILES {
        let turns = format!(
            "SELECT 0,e.user_id,count(*) {} {by_conversation}",
            scope.from
        );
        let mut found = quantiles(&db, &turns, &scope.args, [0.5])?;
        for user in &mut all {
            [user.median_turns] = found.remove(&user.user_id).unwrap_or_default();
        }
    }
    Ok(Json(Paginated {
        pagination: page.of(all.len()),
        data: users.cut(all, &search),
    }))
}
