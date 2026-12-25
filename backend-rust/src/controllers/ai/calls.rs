//! The calls themselves: grouped by the name of their trace, those of one name, and one of them.

use std::sync::Arc;

use axum::{
    Json,
    extract::{Path, State},
};
use chrono::{DateTime, Duration, Utc};
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use super::{
    Call, Payload, Search,
    grouped::{Grouped, number, quantiles, whole_sum},
};
use crate::{
    app::App,
    controllers::{
        details::graph::{Graphs, Status},
        groups,
        spans::SpanRow,
    },
    db::telemetry,
    error::{Result, err},
    middleware::extract::{Body, Query, Raw},
    models::{
        page::{Paginated, Pagination},
        project::Project,
    },
    monitoring,
    time::stamp,
};

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct GroupedSearch {
    #[serde(flatten)]
    base: Search,
    #[serde(default)]
    root_filter: String,
}

/// The calls of one trace name.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Group {
    trace_name: String,
    count: i64,
    p50_duration: i64,
    p95_duration: i64,
    avg_duration: i64,
    total_tokens: i64,
    total_cost: f64,
    avg_input_tokens: f64,
    avg_output_tokens: f64,
    last_seen: DateTime<Utc>,
    has_root: bool,
    has_non_root: bool,
}

impl Group {
    fn read(row: &telemetry::Row) -> Result<Self> {
        Ok(Self {
            trace_name: row.get("trace_name")?,
            count: row.get("count")?,
            p50_duration: number(row, "p50_duration")? as i64,
            p95_duration: number(row, "p95_duration")? as i64,
            avg_duration: number(row, "avg_duration")? as i64,
            total_tokens: row.get("total_tokens")?,
            total_cost: number(row, "total_cost")?,
            avg_input_tokens: number(row, "avg_input_tokens")?,
            avg_output_tokens: number(row, "avg_output_tokens")?,
            last_seen: telemetry::time(row.get("last_seen")?)?,
            has_root: row.get("has_root")?,
            has_non_root: row.get("has_non_root")?,
        })
    }
}

pub(super) fn grouped(
    State(app): State<Arc<App>>,
    project: Project,
    Body(GroupedSearch { base, root_filter }): Body<GroupedSearch>,
) -> Result<Json<Paginated<Group>>> {
    let page = base.pagination.check()?;
    let _loading = monitoring::span("loading ai trace stats");
    let mut scope = base.scope(&project.id);
    scope.filter("e.trace_name", &base.search, &root_filter, "");
    let groups = Grouped {
        columns: vec![
            ("trace_name", "e.trace_name".into()),
            ("count", "count(*)".into()),
            ("p50_duration", telemetry::quantile("e.duration", 0.5)),
            ("p95_duration", telemetry::quantile("e.duration", 0.95)),
            ("avg_duration", "avg(e.duration)".into()),
            ("total_tokens", whole_sum("e.total_tokens")),
            ("total_cost", "sum(e.total_cost)".into()),
            ("avg_input_tokens", "avg(e.input_tokens)".into()),
            ("avg_output_tokens", "avg(e.output_tokens)".into()),
            ("last_seen", "max(e.recorded_at)".into()),
            ("has_root", "max(e.is_root)".into()),
            (
                "has_non_root",
                "max(CASE WHEN e.is_root=0 THEN 1 ELSE 0 END)".into(),
            ),
        ],
        from: format!("{} GROUP BY e.trace_name", scope.from),
        args: scope.args.clone(),
        orders: &[
            ("total_cost", |a: &Group, b| {
                a.total_cost.total_cmp(&b.total_cost)
            }),
            ("count", |a, b| a.count.cmp(&b.count)),
            ("p50_duration", |a, b| a.p50_duration.cmp(&b.p50_duration)),
            ("p95_duration", |a, b| a.p95_duration.cmp(&b.p95_duration)),
            ("avg_duration", |a, b| a.avg_duration.cmp(&b.avg_duration)),
            ("total_tokens", |a, b| a.total_tokens.cmp(&b.total_tokens)),
            ("last_seen", |a, b| a.last_seen.cmp(&b.last_seen)),
        ],
        read: Group::read,
    };
    let db = app.view(None)?;
    if cfg!(feature = "pgch") {
        return Ok(Json(Paginated {
            data: groups.page(&db, &base)?,
            pagination: page.of(scope.count(&db, "uniq(e.trace_name)")?),
        }));
    }
    let mut all = groups.all(&db)?;
    if !telemetry::QUANTILES {
        let durations = format!("SELECT 0,e.trace_name,e.duration {}", scope.from);
        let mut found = quantiles(&db, &durations, &scope.args, [0.5, 0.95])?;
        for group in &mut all {
            let [p50, p95] = found.remove(&group.trace_name).unwrap_or_default();
            group.p50_duration = p50 as i64;
            group.p95_duration = p95 as i64;
        }
    }
    Ok(Json(Paginated {
        pagination: page.of(all.len()),
        data: groups.cut(all, &base),
    }))
}

#[derive(Serialize)]
pub(super) struct Calls {
    data: Vec<Call>,
    pagination: Pagination,
    stats: Stats,
}

/// All calls of a trace name in the range. Durations are in milliseconds.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Stats {
    count: i64,
    avg_duration: f64,
    median_duration: f64,
    p95_duration: f64,
    total_tokens: i64,
    total_cost: f64,
    avg_input_tokens: f64,
    avg_output_tokens: f64,
    /// Calls per minute.
    throughput: f64,
}

pub(super) fn list(
    State(app): State<Arc<App>>,
    project: Project,
    query: Query,
    Body(search): Body<Search>,
) -> Result<Json<Calls>> {
    let name = query.text("traceName");
    if name.is_empty() {
        return Err(err(400, "traceName is required"));
    }
    let page = search.pagination.check()?;
    let _loading = monitoring::span("loading ai traces");
    let mut scope = search.scope(&project.id);
    scope.and("e.trace_name=?", [name.to_owned()]);
    let order = match search.order_by.as_str() {
        known @ ("duration" | "total_tokens" | "total_cost" | "input_tokens" | "output_tokens") => {
            known
        }
        _ => "recorded_at",
    };
    let sql = format!(
        "SELECT e.* {} ORDER BY e.{order} {} LIMIT {} OFFSET {}",
        scope.from,
        if search.ascending() { "ASC" } else { "DESC" },
        page.size(),
        page.offset(),
    );
    let db = app.view(None)?;
    let minutes = (search.to_date - search.from_date).as_seconds_f64() / 60.;
    Ok(Json(Calls {
        pagination: page.of(scope.count(&db, "count(*)")?),
        data: telemetry::collect(&db, &sql, &scope.args, Call::read)?,
        stats: Stats::read(&db, &scope, minutes)?,
    }))
}

impl Stats {
    fn read(db: &telemetry::Connection, scope: &groups::Scope, minutes: f64) -> Result<Self> {
        let sql = format!(
            "SELECT count(*) AS calls,avg(e.duration) AS mean,{} AS p50,{} AS p95,sum(e.total_tokens) AS tokens,
            sum(e.total_cost) AS cost,avg(e.input_tokens) AS input,avg(e.output_tokens) AS output {}",
            telemetry::quantile("e.duration", 0.5),
            telemetry::quantile("e.duration", 0.95),
            scope.from
        );
        let read = |row: &telemetry::Row| {
            let count = number(row, "calls")?;
            Ok(Self {
                count: count as i64,
                avg_duration: number(row, "mean")? / 1e6,
                median_duration: number(row, "p50")? / 1e6,
                p95_duration: number(row, "p95")? / 1e6,
                total_tokens: number(row, "tokens")? as i64,
                total_cost: number(row, "cost")?,
                avg_input_tokens: number(row, "input")?,
                avg_output_tokens: number(row, "output")?,
                throughput: count / minutes.max(1.),
            })
        };
        let mut stats = telemetry::collect(db, &sql, &scope.args, read)?
            .pop()
            .ok_or_else(|| err(500, ""))?;
        if !telemetry::QUANTILES {
            let durations = format!("SELECT 0,'',e.duration {}", scope.from);
            let mut found = quantiles(db, &durations, &scope.args, [0.5, 0.95])?;
            let [p50, p95] = found.remove("").unwrap_or_default();
            stats.median_duration = p50 / 1e6;
            stats.p95_duration = p95 / 1e6;
        }
        Ok(stats)
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Detail {
    ai_trace: Call,
    span_graph_status: Status,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    spans: Vec<SpanRow>,
    #[serde(skip_serializing_if = "Option::is_none")]
    conversation: Option<Payload>,
}

/// When the call was made, roughly, which makes it quicker to find.
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Hint {
    recorded_at: Option<DateTime<Utc>>,
}

pub(super) fn read(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<Uuid>,
    Raw(body): Raw,
) -> Result<Json<Detail>> {
    let hint: Hint = serde_json::from_slice(&body).unwrap_or_default();
    let mut args = vec![project.id, id.to_string()];
    let mut bounds = "";
    if let Some(at) = hint.recorded_at {
        let around = [-48, 48].map(|hours| at.checked_add_signed(Duration::hours(hours)));
        if let [Some(from), Some(to)] = around {
            args.extend([stamp(from), stamp(to)]);
            bounds = "AND recorded_at BETWEEN ? AND ?";
        }
    }
    let sql = format!("SELECT * FROM ai_traces_v2 WHERE project_id=? AND id=? {bounds} LIMIT 1");
    let db = app.view(None)?;
    let call = telemetry::collect(&db, &sql, args, Call::read)?
        .pop()
        .ok_or_else(|| err(404, "AI trace not found"))?;
    let graph = Graphs::new(&db).read(
        &call.project_id,
        &call.trace_id,
        &call.span_id,
        call.recorded_at,
    )?;
    drop(db);
    Ok(Json(Detail {
        conversation: call.payload(),
        ai_trace: call,
        span_graph_status: graph.status,
        spans: graph.spans,
    }))
}
