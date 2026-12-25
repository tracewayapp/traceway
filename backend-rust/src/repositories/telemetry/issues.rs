//! Issues: exceptions and messages by the hash they have in common, and which are archived.

use std::collections::{BTreeMap, HashMap, HashSet};

use chrono::{TimeDelta, Utc};
#[cfg(feature = "duckdb")]
use duckdb::OptionalExt;
#[cfg(not(feature = "duckdb"))]
use rusqlite::OptionalExtension;
use serde_json::{Map, Value};

use super::store::issues::{GROUPED, STACK, already_known};
use crate::{
    db::telemetry::{self, Inserts, params, params_from_iter},
    error::Result,
    models::{
        issue::{Hour, Issue, IssueFilter, Occurrence, ReportedOccurrence, State},
        page::Page,
    },
    time::{display_date, stamp},
};

/// The issues that match `filter` from `offset` on, and how many there are.
pub fn list(
    db: &telemetry::Connection,
    project: &str,
    filter: &IssueFilter,
    size: usize,
    offset: usize,
) -> Result<(Vec<Issue>, usize)> {
    let (from, to) = (stamp(filter.from_date), stamp(filter.to_date));
    let is_message = match filter.search_type.as_str() {
        "messages" => Some(true),
        "issues" => Some(false),
        _ => None,
    };
    let (order, direction) = match filter.order_by.strip_suffix("_asc") {
        Some(order) => (order, "ASC"),
        None => (filter.order_by.as_str(), "DESC"),
    };
    let column = match order {
        "last_seen" => "last_seen",
        "first_seen" => "first_seen",
        _ => "n",
    };
    let archived = filter.include_archived;
    let total = db.query_row(
        &format!("SELECT COUNT(*) FROM (SELECT 1 {GROUPED})"),
        params![project, from, to, filter.search, is_message, archived],
        |row| row.get(0),
    )?;
    let sql = format!(
        "SELECT exception_hash,{STACK},MIN(recorded_at) AS first_seen,MAX(recorded_at) AS last_seen,COUNT(*) AS n
        {GROUPED} ORDER BY {column} {direction}, exception_hash LIMIT ?7 OFFSET ?8"
    );
    let groups = db
        .prepare_cached(&sql)?
        .query_map(
            params![
                project,
                from,
                to,
                filter.search,
                is_message,
                archived,
                size,
                offset
            ],
            |row| {
                Ok(Issue {
                    exception_hash: row.get(0)?,
                    stack_trace: row.get(1)?,
                    first_seen: display_date(row.get(2)?),
                    last_seen: display_date(row.get(3)?),
                    count: row.get(4)?,
                    hourly_trend: None,
                })
            },
        )?
        .collect::<telemetry::Result<_>>()?;
    Ok((groups, total))
}

/// Adds the hours of the last day to `groups`.
pub fn add_trends(
    db: &telemetry::Connection,
    project: &str,
    mut groups: Vec<&mut Issue>,
) -> Result<()> {
    let hashes = groups.iter().map(|group| group.exception_hash.as_str());
    let mut trends = hourly(db, project, &hashes.collect::<Vec<_>>())?;
    for group in &mut groups {
        group.hourly_trend = trends.remove(&group.exception_hash);
    }
    Ok(())
}

/// The last day of each issue by hour. Issues without an occurrence in it are left out.
fn hourly(
    db: &telemetry::Connection,
    project: &str,
    hashes: &[&str],
) -> Result<HashMap<String, Vec<Hour>>> {
    let mut trends = HashMap::<_, Vec<_>>::new();
    if hashes.is_empty() {
        return Ok(trends);
    }
    let now = Utc::now();
    let (from, to) = (stamp(now - TimeDelta::days(1)), stamp(now));
    let marks = vec!["?"; hashes.len()].join(",");
    let mut args = vec![project, &from, &to];
    args.extend(hashes);
    let mut statement = db.prepare(&format!(
        "SELECT exception_hash,replace(substr(CAST(recorded_at AS VARCHAR),1,13),' ','T') AS hour,COUNT(*) FROM exceptions_v2
        WHERE project_id=? AND recorded_at BETWEEN ? AND ? AND exception_hash IN ({marks}) GROUP BY exception_hash,hour ORDER BY exception_hash,hour"
    ))?;
    let mut rows = statement.query(params_from_iter(args))?;
    while let Some(row) = rows.next()? {
        trends.entry(row.get(0)?).or_default().push(Hour {
            timestamp: format!("{}:00:00Z", row.get::<_, String>(1)?),
            count: row.get(2)?,
        });
    }
    Ok(trends)
}

pub fn find(db: &telemetry::Connection, project: &str, hash: &str) -> Result<Option<Issue>> {
    let issue = db
        .query_row(
            &format!(
                "SELECT {STACK}, MAX(recorded_at), MIN(recorded_at), COUNT(*)
            FROM exceptions_v2 WHERE project_id=? AND exception_hash=? GROUP BY exception_hash"
            ),
            params![project, hash],
            |row| {
                Ok(Issue {
                    exception_hash: hash.to_owned(),
                    stack_trace: row.get(0)?,
                    last_seen: display_date(row.get(1)?),
                    first_seen: display_date(row.get(2)?),
                    count: row.get(3)?,
                    hourly_trend: None,
                })
            },
        )
        .optional()?;
    Ok(issue)
}

/// The occurrences of an issue, the newest first.
pub fn occurrences(
    db: &telemetry::Connection,
    project: &str,
    hash: &str,
    page: Page,
) -> Result<Vec<Occurrence>> {
    let occurrences = db
    .prepare_cached("SELECT * FROM exceptions_v2 WHERE project_id=? AND exception_hash=? ORDER BY recorded_at DESC LIMIT ? OFFSET ?")?
    .query_map(
        params![project, hash, page.size(), page.offset()],
        read,
    )?
        .collect::<telemetry::Result<_>>()?;
    Ok(occurrences)
}

/// A client's id may repeat; `at` says which of them is meant.
pub fn occurrence(
    db: &telemetry::Connection,
    project: &str,
    id: &str,
    at: Option<&str>,
) -> Result<Option<Occurrence>> {
    let occurrence = db
        .query_row(
            "SELECT * FROM exceptions_v2 WHERE project_id=? AND id=? ORDER BY recorded_at=? DESC LIMIT 1",
            params![project, id, at],
            read,
        )
        .optional()?;
    Ok(occurrence)
}

fn read(row: &telemetry::Row) -> telemetry::Result<Occurrence> {
    Ok(Occurrence {
        id: row.get("id")?,
        project_id: row.get("project_id")?,
        trace_id: row.get("trace_id")?,
        span_id: row.get("span_id")?,
        trace_type: row.get("trace_type")?,
        exception_hash: row.get("exception_hash")?,
        stack_trace: row.get("stack_trace")?,
        recorded_at: display_date(row.get("recorded_at")?),
        attributes: row.get("attributes")?,
        app_version: row.get("app_version")?,
        server_name: row.get("server_name")?,
        is_message: row.get("is_message")?,
        session_id: row.get("session_id")?,
    })
}

/// The newest occurrence of an issue, which has one.
pub fn newest(db: &telemetry::Connection, project: &str, hash: &str) -> Result<ReportedOccurrence> {
    let newest = db.query_row(
        "SELECT id,trace_id,span_id,stack_trace,recorded_at,app_version,server_name,attributes
        FROM exceptions_v2 WHERE project_id=? AND exception_hash=? ORDER BY recorded_at DESC LIMIT 1",
        params![project, hash],
        |row| {
            Ok(ReportedOccurrence {
                attributes: match row.get("attributes")? {
                    Value::Object(attributes) => attributes,
                    _ => Map::new(),
                },
                id: row.get("id")?,
                stack_trace: row.get("stack_trace")?,
                app_version: row.get("app_version")?,
                server_name: row.get("server_name")?,
                trace_id: row.get("trace_id")?,
                span_id: row.get("span_id")?,
                recorded_at: display_date(row.get("recorded_at")?),
            })
        },
    )?;
    Ok(newest)
}

/// What `arrived` means for its issues, each a hash and how often it occurs in the transaction `tx`,
/// which stored them and has not committed.
pub fn states(
    tx: &telemetry::Connection,
    project: &str,
    arrived: &[(&str, i64)],
) -> Result<BTreeMap<String, State>> {
    if arrived.is_empty() {
        return Ok(BTreeMap::new());
    }
    let hashes: Vec<_> = arrived.iter().map(|(hash, _)| *hash).collect();
    let marks = vec!["?"; hashes.len()].join(",");
    let sql = format!(
        "SELECT DISTINCT exception_hash FROM archived_exceptions
        WHERE project_id=? AND exception_hash IN ({marks})"
    );
    let args = [project].into_iter().chain(hashes);
    let archived: HashSet<String> = tx
        .prepare(&sql)?
        .query_map(params_from_iter(args), |row| row.get(0))?
        .collect::<telemetry::Result<_>>()?;
    let mut known = already_known(tx, project, arrived, &archived)?;
    let state = |(hash, _): &(&str, i64)| {
        let state = State {
            new: !known.remove(*hash),
            archived: archived.contains(*hash),
        };
        ((*hash).to_owned(), state)
    };
    Ok(arrived.iter().map(state).collect())
}

/// Hides an issue until it occurs again.
pub fn archive(db: &telemetry::Connection, project: &str, hash: &str, at: &str) -> Result<()> {
    db.prepare_cached("INSERT OR REPLACE INTO archived_exceptions(project_id,exception_hash,archived_at) VALUES(?,?,?)")?
        .execute(params![project, hash, at])?;
    Ok(())
}

pub fn unarchive(db: &telemetry::Connection, project: &str, hash: &str) -> Result<()> {
    db.prepare_cached("DELETE FROM archived_exceptions WHERE project_id=? AND exception_hash=?")?
        .execute(params![project, hash])?;
    Ok(())
}

/// An occurrence to store.
pub struct NewOccurrence<'a> {
    pub id: String,
    pub project: &'a str,
    pub trace: &'a str,
    pub span: &'a str,
    pub trace_type: &'a str,
    pub hash: &'a str,
    pub stack: &'a str,
    pub recorded_at: String,
    pub attributes: Value,
    pub version: &'a str,
    pub server: &'a str,
    pub is_message: bool,
    pub session: Option<String>,
}

pub fn insert(rows: &Inserts, occurrence: NewOccurrence) -> telemetry::Result<()> {
    rows.add(
        "exceptions_v2",
        "id,project_id,trace_id,span_id,trace_type,exception_hash,stack_trace,recorded_at,attributes,app_version,server_name,is_message,session_id",
        params![
            occurrence.id,
            occurrence.project,
            occurrence.trace,
            occurrence.span,
            occurrence.trace_type,
            occurrence.hash,
            occurrence.stack,
            occurrence.recorded_at,
            occurrence.attributes,
            occurrence.version,
            occurrence.server,
            occurrence.is_message,
            occurrence.session
        ],
    )
}
