//! AI traces: one row per call of a model, by the name of their trace or one by one.

use chrono::{DateTime, Duration, Utc};
use serde_json::Value;
use uuid::Uuid;

use super::{
    grouped::{self, Grouped, number, quantiles, whole_sum},
    scope::Scope,
};
use crate::{
    db::telemetry::{self, params},
    error::{Result, err},
    models::ai_trace::{Call, CallStats, Group, Search},
    time::stamp,
};

/// Turns of a conversation that are shown.
const MAX_TURNS: usize = 1000;

pub fn scope(search: &Search, project: &str) -> Scope {
    Scope::new("ai_traces_v2", project, search.from_date, search.to_date)
}

/// The calls of the range by the name of their trace.
pub fn groups(
    db: &telemetry::Connection,
    project: &str,
    search: &Search,
    root_filter: &str,
) -> Result<(Vec<Group>, usize)> {
    let mut scope = scope(search, project);
    scope.filter("e.trace_name", &search.search, root_filter, "");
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
        read: read_group,
    };
    let count = || Ok(scope.count(db, "uniq(e.trace_name)")?);
    grouped::list(db, &groups, search, count, |all| {
        if !telemetry::QUANTILES {
            let durations = format!("SELECT 0,e.trace_name,e.duration {}", scope.from);
            let mut found = quantiles(db, &durations, &scope.args, [0.5, 0.95])?;
            for group in all {
                let [p50, p95] = found.remove(&group.trace_name).unwrap_or_default();
                group.p50_duration = p50 as i64;
                group.p95_duration = p95 as i64;
            }
        }
        Ok(())
    })
}

fn read_group(row: &telemetry::Row) -> Result<Group> {
    Ok(Group {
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

/// The calls of one trace name, how many there are, and statistics of all of them.
pub fn list(
    db: &telemetry::Connection,
    project: &str,
    name: &str,
    search: &Search,
) -> Result<(Vec<Call>, usize, CallStats)> {
    let mut scope = scope(search, project);
    scope.and("e.trace_name=?", [name.to_owned()]);
    let order = match search.order_by.as_str() {
        known @ ("duration" | "total_tokens" | "total_cost" | "input_tokens" | "output_tokens") => {
            known
        }
        _ => "recorded_at",
    };
    let sql = format!(
        "SELECT e.* {} ORDER BY e.{order} {},e.recorded_at DESC,e.id LIMIT {} OFFSET {}",
        scope.from,
        if search.ascending() { "ASC" } else { "DESC" },
        search.pagination.size(),
        search.pagination.offset(),
    );
    let minutes = (search.to_date - search.from_date).as_seconds_f64() / 60.;
    let count = scope.count(db, "count(*)")?;
    let calls = telemetry::collect(db, &sql, &scope.args, read)?;
    Ok((calls, count, stats(db, &scope, minutes)?))
}

fn stats(db: &telemetry::Connection, scope: &Scope, minutes: f64) -> Result<CallStats> {
    let sql = format!(
        "SELECT count(*) AS calls,avg(e.duration) AS mean,{} AS p50,{} AS p95,sum(e.total_tokens) AS tokens,
        sum(e.total_cost) AS cost,avg(e.input_tokens) AS input,avg(e.output_tokens) AS output {}",
        telemetry::quantile("e.duration", 0.5),
        telemetry::quantile("e.duration", 0.95),
        scope.from
    );
    let read = |row: &telemetry::Row| {
        let count = number(row, "calls")?;
        Ok(CallStats {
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

/// The call `id`. The time it was made, even roughly, makes it quicker to find.
pub fn find(
    db: &telemetry::Connection,
    project: &str,
    id: Uuid,
    recorded_at: Option<DateTime<Utc>>,
) -> Result<Option<Call>> {
    let mut args = vec![project.to_owned(), id.to_string()];
    let mut bounds = "";
    if let Some(at) = recorded_at {
        let around = [-48, 48].map(|hours| at.checked_add_signed(Duration::hours(hours)));
        if let [Some(from), Some(to)] = around {
            args.extend([stamp(from), stamp(to)]);
            bounds = "AND recorded_at BETWEEN ? AND ?";
        }
    }
    let sql = format!("SELECT * FROM ai_traces_v2 WHERE project_id=? AND id=? {bounds} LIMIT 1");
    Ok(telemetry::collect(db, &sql, args, read)?.pop())
}

/// The first calls of a conversation in their order. Without a bound, that side of the range is open.
pub fn of_conversation(
    db: &telemetry::Connection,
    project: &str,
    conversation: &str,
    from: Option<DateTime<Utc>>,
    to: Option<DateTime<Utc>>,
) -> Result<Vec<Call>> {
    let mut sql = "SELECT * FROM ai_traces_v2 WHERE project_id=? AND conversation_id=?".to_owned();
    let mut args = vec![project.to_owned(), conversation.to_owned()];
    for (bound, test) in [(from, " AND recorded_at>=?"), (to, " AND recorded_at<=?")] {
        if let Some(at) = bound {
            sql += test;
            args.push(stamp(at));
        }
    }
    sql += &format!(" ORDER BY recorded_at LIMIT {MAX_TURNS}");
    telemetry::collect(db, &sql, args, read)
}

pub fn read(row: &telemetry::Row) -> Result<Call> {
    Ok(Call {
        id: row.get("id")?,
        project_id: row.get("project_id")?,
        recorded_at: telemetry::time(row.get("recorded_at")?)?,
        duration: row.get("duration")?,
        status_code: row.get("status_code")?,
        model: row.get("model")?,
        response_model: row.get("response_model")?,
        provider: row.get("provider")?,
        operation: row.get("operation")?,
        input_tokens: row.get("input_tokens")?,
        output_tokens: row.get("output_tokens")?,
        total_tokens: row.get("total_tokens")?,
        cached_tokens: row.get("cached_tokens")?,
        reasoning_tokens: row.get("reasoning_tokens")?,
        input_cost: row.get("input_cost")?,
        output_cost: row.get("output_cost")?,
        total_cost: row.get("total_cost")?,
        trace_name: row.get("trace_name")?,
        user_id: row.get("user_id")?,
        finish_reason: row.get("finish_reason")?,
        server_name: row.get("server_name")?,
        app_version: row.get("app_version")?,
        storage_key: row.get("storage_key")?,
        attributes: row.get("attributes")?,
        trace_id: row.get("trace_id")?,
        span_id: row.get("span_id")?,
        parent_span_id: row.get("parent_span_id")?,
        is_root: row.get("is_root")?,
        conversation_id: row.get("conversation_id")?,
        tool_call_count: row.get("tool_call_count")?,
        tool_names: names(&row.get::<_, String>("tool_names")?).collect(),
        flagged: row.get("flagged")?,
        flagged_terms: names(&row.get::<_, String>("flagged_terms")?).collect(),
    })
}

/// The names in a column that holds them separated by commas.
pub fn names(column: &str) -> impl Iterator<Item = String> {
    let names = column.split(',').filter(|name| !name.is_empty());
    names.map(str::to_owned)
}

/// What the calls of a conversation cost between two times, in dollars.
pub fn conversation_cost(
    db: &telemetry::Connection,
    project: &str,
    conversation: &str,
    from: DateTime<Utc>,
    to: DateTime<Utc>,
) -> Result<f64> {
    let cost = db.query_row(
        "SELECT COALESCE(SUM(total_cost),0) FROM ai_traces_v2
        WHERE project_id=? AND conversation_id=? AND recorded_at BETWEEN ? AND ?",
        params![project, conversation, stamp(from), stamp(to)],
        |row| row.get(0),
    )?;
    Ok(cost)
}

/// A call to store.
pub struct NewCall<'a> {
    pub id: &'a str,
    pub project: &'a str,
    pub trace: &'a str,
    pub span: &'a str,
    pub parent: &'a str,
    pub recorded_at: &'a str,
    pub duration: i64,
    pub status_code: u8,
    pub model: &'a str,
    pub response_model: &'a str,
    pub provider: &'a str,
    pub operation: &'a str,
    pub input_tokens: i64,
    pub output_tokens: i64,
    pub total_tokens: i64,
    pub cached_tokens: i64,
    pub reasoning_tokens: i64,
    pub input_cost: f64,
    pub output_cost: f64,
    pub total_cost: f64,
    pub trace_name: &'a str,
    pub user: &'a str,
    pub finish_reason: &'a str,
    pub server: &'a str,
    pub version: &'a str,
    pub storage_key: &'a str,
    pub attributes: Value,
    pub conversation: &'a str,
    pub tool_calls: i64,
    /// Separated by commas, as are the terms.
    pub tool_names: &'a str,
    pub flagged_terms: &'a str,
}

pub fn insert(rows: &telemetry::Inserts, call: NewCall) -> telemetry::Result<()> {
    rows.add(
        "ai_traces_v2",
        "id,project_id,trace_id,span_id,parent_span_id,recorded_at,duration,status_code,model,response_model,provider,operation,input_tokens,output_tokens,total_tokens,cached_tokens,reasoning_tokens,input_cost,output_cost,total_cost,trace_name,user_id,finish_reason,server_name,app_version,storage_key,attributes,is_root,conversation_id,tool_call_count,tool_names,flagged,flagged_terms",
        telemetry::params![
            call.id,
            call.project,
            call.trace,
            call.span,
            call.parent,
            call.recorded_at,
            call.duration,
            call.status_code,
            call.model,
            call.response_model,
            call.provider,
            call.operation,
            call.input_tokens,
            call.output_tokens,
            call.total_tokens,
            call.cached_tokens,
            call.reasoning_tokens,
            call.input_cost,
            call.output_cost,
            call.total_cost,
            call.trace_name,
            call.user,
            call.finish_reason,
            call.server,
            call.version,
            call.storage_key,
            call.attributes,
            call.parent.is_empty(),
            call.conversation,
            call.tool_calls,
            call.tool_names,
            !call.flagged_terms.is_empty(),
            call.flagged_terms
        ],
    )
}
