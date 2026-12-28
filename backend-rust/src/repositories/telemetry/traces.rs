//! The traces that pass through a set of projects, a page at a time.

use std::collections::HashMap;

use chrono::TimeDelta;

use super::{
    span_scope::Scope,
    spans::{END, ENTERS, SETTINGS, START},
};
use crate::{
    db::telemetry::{self, params_from_iter},
    models::{
        page::Page,
        trace::{Failure, Part, Trace, TraceFilter},
    },
    time::stamp,
};

/// The traces of a page, and how many there are in all.
pub fn list(
    db: &telemetry::Connection,
    filter: &TraceFilter,
    page: Page,
) -> telemetry::Result<(Vec<Trace>, usize)> {
    if filter.projects.is_empty() {
        return Ok((vec![], 0));
    }
    let (ids, total) = ids(db, filter, page)?;
    if ids.is_empty() {
        return Ok((vec![], total));
    }
    // A trace may have begun before the range or go on after it.
    let day = TimeDelta::hours(24);
    let from = filter.from.checked_sub_signed(day).unwrap_or(filter.from);
    let to = filter.to.checked_add_signed(day).unwrap_or(filter.to);
    let shown = ids.iter().map(String::as_str);
    let scope = Scope::traces(&filter.projects, &stamp(from), &stamp(to), shown);

    let mut parts = parts(db, &scope)?;
    let mut firsts = one_span_each(
        db,
        &scope,
        "",
        &format!("CASE WHEN parent_span_id='' THEN 0 ELSE 1 END,{START}"),
    )?;
    // The failed span that started last is closest to the cause.
    let mut failures = one_span_each(
        db,
        &scope,
        " AND status_code=2",
        &format!("CASE WHEN status_message='' THEN 1 ELSE 0 END,{START} DESC"),
    )?;
    let traces = ids.into_iter().map(|id| {
        let mut trace = Trace::of(parts.remove(&id).unwrap_or_default());
        if let Some(first) = firsts.remove(&id) {
            (trace.project_id, trace.name) = (first.project, first.name);
        }
        trace.error = failures.remove(&id).map(|failed| Failure {
            project_id: failed.project,
            service_name: failed.service,
            message: Some(failed.message)
                .filter(|message| !message.is_empty())
                .unwrap_or(failed.name),
        });
        trace.trace_id = id;
        trace
    });
    Ok((traces.collect(), total))
}

fn ids(
    db: &telemetry::Connection,
    filter: &TraceFilter,
    page: Page,
) -> telemetry::Result<(Vec<String>, usize)> {
    let Scope { mut sql, mut args } = Scope::range(&filter.projects, filter.from, filter.to);
    if !filter.trace.is_empty() {
        sql += " AND trace_id=?";
        args.push(filter.trace.clone());
    }
    let any = |test: &str| format!("max(CASE WHEN {test} THEN 1 ELSE 0 END)=1");
    let start = format!("CAST(min({START}) AS BIGINT)");
    let end = format!("CAST(max({END}) AS BIGINT)");
    let mut tests = vec!["1=1".to_owned()];
    if filter.across {
        tests.push("min(project_id)<>max(project_id)".into());
    }
    if let Some(project) = &filter.through {
        tests.push(any("project_id=?"));
        args.push(project.clone());
    }
    if !filter.service.is_empty() {
        tests.push(any("service_name=?"));
        args.push(filter.service.clone());
    }
    if !filter.search.is_empty() {
        tests.push(any(&format!(
            "({ENTERS} OR parent_span_id='') AND instr(lower(name),lower(?))>0"
        )));
        args.push(filter.search.clone());
    }
    if let Some(failed) = filter.failed {
        let not = if failed { "" } else { "NOT " };
        tests.push(format!("{not}({})", any("status_code=2")));
    }
    for (compared, nanos) in [(">=", filter.shortest), ("<=", filter.longest)] {
        if nanos > 0 {
            tests.push(format!("{end}-{start}{compared}{nanos}"));
        }
    }
    let order = if filter.slowest_first {
        "ended-started"
    } else {
        "started"
    };
    let having = tests.join(" AND ");
    let query = format!(
        "SELECT trace_id,count(*) OVER () FROM (
            SELECT trace_id,{start} AS started,{end} AS ended FROM spans_v2
            WHERE {sql} AND trace_id<>'' GROUP BY trace_id HAVING {having}) traces
        ORDER BY {order} DESC,trace_id LIMIT {} OFFSET {}{SETTINGS}",
        page.size(),
        page.offset()
    );
    let mut total = 0;
    let ids: Vec<String> = db
        .prepare_cached(&query)?
        .query_map(params_from_iter(&args), |row| {
            total = row.get(1)?;
            row.get(0)
        })?
        .collect::<telemetry::Result<_>>()?;
    if ids.is_empty() && page.offset() > 0 {
        let count_sql = format!(
            "SELECT count(*) FROM (SELECT trace_id FROM spans_v2 WHERE {sql} AND trace_id<>'' GROUP BY trace_id HAVING {having}) traces{SETTINGS}"
        );
        total = db
            .prepare_cached(&count_sql)?
            .query_row(params_from_iter(&args), |row| row.get(0))?;
    }
    Ok((ids, total))
}

fn parts(
    db: &telemetry::Connection,
    scope: &Scope,
) -> telemetry::Result<HashMap<String, Vec<Part>>> {
    let sql = format!(
        "SELECT trace_id,project_id,service_name,CAST(min({START}) AS BIGINT),CAST(max({END}) AS BIGINT),
            count(*),CAST(sum(CASE WHEN status_code=2 THEN 1 ELSE 0 END) AS BIGINT)
        FROM spans_v2 WHERE {} GROUP BY trace_id,project_id,service_name{SETTINGS}",
        scope.sql
    );
    let mut statement = db.prepare(&sql)?;
    let mut rows = statement.query(params_from_iter(&scope.args))?;
    let mut parts = HashMap::<_, Vec<_>>::new();
    while let Some(row) = rows.next()? {
        parts.entry(row.get(0)?).or_default().push(Part {
            project_id: row.get(1)?,
            service_name: row.get(2)?,
            start: row.get(3)?,
            end: row.get(4)?,
            spans: row.get(5)?,
            errors: row.get(6)?,
            start_ms: 0.,
            end_ms: 0.,
        });
    }
    Ok(parts)
}

struct Shown {
    project: String,
    service: String,
    name: String,
    message: String,
}

/// The span of each trace that comes first in `order`.
fn one_span_each(
    db: &telemetry::Connection,
    scope: &Scope,
    filter: &str,
    order: &str,
) -> telemetry::Result<HashMap<String, Shown>> {
    let sql = format!(
        "SELECT trace_id,project_id,service_name,name,status_message FROM (
            SELECT trace_id,project_id,service_name,name,status_message,
                row_number() OVER (PARTITION BY trace_id ORDER BY {order},span_id) AS place
            FROM spans_v2 WHERE {}{filter}) ranked
        WHERE place=1{SETTINGS}",
        scope.sql
    );
    db.prepare(&sql)?
        .query_map(params_from_iter(&scope.args), |row| {
            let shown = Shown {
                project: row.get(1)?,
                service: row.get(2)?,
                name: row.get(3)?,
                message: row.get(4)?,
            };
            Ok((row.get(0)?, shown))
        })?
        .collect()
}
