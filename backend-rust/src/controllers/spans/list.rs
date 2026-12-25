//! The traces that pass through a set of projects, a page at a time.

use std::{cmp::Reverse, collections::HashMap};

use chrono::{DateTime, TimeDelta, Utc};
use serde::Serialize;

use super::{SETTINGS, row::START, scope::Scope, service_map::ENTERS};
use crate::{
    db::telemetry::{self, params_from_iter},
    models::page::Page,
    time::stamp,
};

/// The exact end of a stored span, like `START`.
const END: &str = if cfg!(any(feature = "pgch", feature = "duckdb")) {
    "end_time_unix_nano"
} else {
    "CAST(end_time_unix_nano AS INTEGER)"
};

/// Which traces to list.
pub struct Traces {
    pub projects: Vec<String>,
    pub from: DateTime<Utc>,
    pub to: DateTime<Utc>,
    /// Only those with spans in at least two of the projects.
    pub across: bool,
    /// Only those with a span in this project.
    pub through: Option<String>,
    /// Text in the name of a request.
    pub search: String,
    pub service: String,
    /// One trace, unless it is empty.
    pub trace: String,
    pub failed: Option<bool>,
    /// In nanoseconds, where 0 is no limit.
    pub shortest: i64,
    pub longest: i64,
    pub slowest_first: bool,
}

#[derive(Debug, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Trace {
    trace_id: String,
    started_at: DateTime<Utc>,
    duration_ms: f64,
    /// The name and project of its first span.
    name: String,
    project_id: String,
    spans: i64,
    error: Option<Failure>,
    parts: Vec<Part>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct Failure {
    project_id: String,
    service_name: String,
    message: String,
}

/// The time one service spent in a trace, in milliseconds from its start.
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct Part {
    project_id: String,
    service_name: String,
    start_ms: f64,
    end_ms: f64,
    spans: i64,
    errors: i64,
    /// Nanoseconds since the Unix epoch.
    #[serde(skip)]
    start: i64,
    #[serde(skip)]
    end: i64,
}

impl Traces {
    /// The traces of a page, and how many there are in all.
    pub fn read(
        &self,
        db: &telemetry::Connection,
        page: Page,
    ) -> telemetry::Result<(Vec<Trace>, usize)> {
        if self.projects.is_empty() {
            return Ok((vec![], 0));
        }
        let (ids, total) = self.ids(db, page)?;
        if ids.is_empty() {
            return Ok((vec![], total));
        }
        // A trace may have begun before the range or go on after it.
        let day = TimeDelta::hours(24);
        let from = self.from.checked_sub_signed(day).unwrap_or(self.from);
        let to = self.to.checked_add_signed(day).unwrap_or(self.to);
        let shown = ids.iter().map(String::as_str);
        let scope = Scope::traces(&self.projects, &stamp(from), &stamp(to), shown);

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
        &self,
        db: &telemetry::Connection,
        page: Page,
    ) -> telemetry::Result<(Vec<String>, usize)> {
        let Scope { mut sql, mut args } = Scope::range(&self.projects, self.from, self.to);
        if !self.trace.is_empty() {
            sql += " AND trace_id=?";
            args.push(self.trace.clone());
        }
        let any = |test: &str| format!("max(CASE WHEN {test} THEN 1 ELSE 0 END)=1");
        let start = format!("CAST(min({START}) AS BIGINT)");
        let end = format!("CAST(max({END}) AS BIGINT)");
        let mut tests = vec!["1=1".to_owned()];
        if self.across {
            tests.push("min(project_id)<>max(project_id)".into());
        }
        if let Some(project) = &self.through {
            tests.push(any("project_id=?"));
            args.push(project.clone());
        }
        if !self.service.is_empty() {
            tests.push(any("service_name=?"));
            args.push(self.service.clone());
        }
        if !self.search.is_empty() {
            tests.push(any(&format!(
                "({ENTERS} OR parent_span_id='') AND instr(lower(name),lower(?))>0"
            )));
            args.push(self.search.clone());
        }
        if let Some(failed) = self.failed {
            let not = if failed { "" } else { "NOT " };
            tests.push(format!("{not}({})", any("status_code=2")));
        }
        for (compared, nanos) in [(">=", self.shortest), ("<=", self.longest)] {
            if nanos > 0 {
                tests.push(format!("{end}-{start}{compared}{nanos}"));
            }
        }
        let order = if self.slowest_first {
            "ended-started"
        } else {
            "started"
        };
        let sql = format!(
            "SELECT trace_id,count(*) OVER () FROM (
                SELECT trace_id,{start} AS started,{end} AS ended FROM spans_v2
                WHERE {sql} AND trace_id<>'' GROUP BY trace_id HAVING {}) traces
            ORDER BY {order} DESC,trace_id LIMIT {} OFFSET {}{SETTINGS}",
            tests.join(" AND "),
            page.size(),
            page.offset()
        );
        let mut total = 0;
        let ids = db
            .prepare(&sql)?
            .query_map(params_from_iter(&args), |row| {
                total = row.get(1)?;
                row.get(0)
            })?
            .collect::<telemetry::Result<_>>()?;
        Ok((ids, total))
    }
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

impl Trace {
    fn of(mut parts: Vec<Part>) -> Self {
        parts.sort_by(|a, b| {
            let place = |part: &Part| (part.start, Reverse(part.end));
            let by_place = place(a).cmp(&place(b));
            by_place.then_with(|| a.service_name.cmp(&b.service_name))
        });
        let start = parts.first().map_or(0, |part| part.start);
        let end = parts.iter().map(|part| part.end).max().unwrap_or(start);
        let after = |at: i64| at.saturating_sub(start) as f64 / 1e6;
        for part in &mut parts {
            (part.start_ms, part.end_ms) = (after(part.start), after(part.end));
        }
        Self {
            started_at: DateTime::from_timestamp_nanos(start),
            duration_ms: after(end),
            spans: parts.iter().map(|part| part.spans).sum(),
            parts,
            ..Self::default()
        }
    }
}
