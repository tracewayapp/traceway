//! Issues: the exceptions and messages of a project, grouped by what they have in common.

mod archive;
mod legacy;
mod owner;
mod source;
mod stack;

use std::{collections::HashMap, sync::Arc};

use axum::{
    Json, Router,
    extract::{Path, State},
    routing::post,
};
use chrono::{DateTime, TimeDelta, Utc};
#[cfg(feature = "duckdb")]
use duckdb::OptionalExt;
#[cfg(not(feature = "duckdb"))]
use rusqlite::OptionalExtension;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use uuid::Uuid;

use crate::{
    account::Project,
    app::App,
    details::{has_members, recorded_at},
    display_date,
    error::{Result, err},
    http::{
        endpoint::{Role, allow},
        extract::{Body, Raw, json},
        page::{Page, Paginated, Pagination},
    },
    monitoring,
    sessions::{self, Playback},
    stamp,
    telemetry::{self, params, params_from_iter},
};
use owner::Owner;

pub use legacy::owner;
pub use source::{EXCEPTION, Source, client_resource, session_id};

/// The latest stack trace of a group.
const STACK: &str = if cfg!(feature = "pgch") {
    "argMax(stack_trace,recorded_at)"
} else if cfg!(feature = "duckdb") {
    "arg_max(stack_trace,recorded_at)"
} else {
    // SQLite reads other columns from the row MAX(recorded_at) found.
    "stack_trace"
};

/// The groups of occurrences that match ?1 to ?6: project, from, to, search, kind and whether
/// archived ones count, which otherwise return with the first occurrence after their archiving.
const GROUPED: &str = if cfg!(feature = "pgch") {
    "FROM exceptions_v2 e LEFT JOIN (SELECT exception_hash,MAX(archived_at) AS cutoff
    FROM archived_exceptions WHERE project_id=?1 GROUP BY exception_hash) a USING (exception_hash)
    WHERE e.project_id=?1 AND e.recorded_at BETWEEN ?2 AND ?3
      AND (?4='' OR position(lower(e.stack_trace),lower(?4))>0)
      AND (?5 IS NULL OR e.is_message=?5) GROUP BY exception_hash
    HAVING ?6 OR MAX(e.recorded_at)>MAX(a.cutoff)"
} else {
    "FROM exceptions_v2 e
    WHERE project_id=?1 AND recorded_at BETWEEN ?2 AND ?3
      AND (?4='' OR instr(lower(stack_trace),lower(?4))>0)
      AND (?5 IS NULL OR is_message=?5) GROUP BY exception_hash
    HAVING ?6 OR MAX(recorded_at)>COALESCE((SELECT MAX(a.archived_at) FROM archived_exceptions a
        WHERE a.project_id=?1 AND a.exception_hash=e.exception_hash),'0001-01-01')"
};

pub fn routes() -> Router<Arc<App>> {
    use Role::{Project, ProjectWriter};
    Router::new()
        .route(
            "/api/exception-stack-traces",
            post(allow(Project, groups).agents_read()),
        )
        .route(
            "/api/exception-stack-traces/archive",
            post(allow(ProjectWriter, archive::archive).agents_write()),
        )
        .route(
            "/api/exception-stack-traces/unarchive",
            post(allow(ProjectWriter, archive::unarchive).agents_write()),
        )
        .route(
            "/api/exception-stack-traces/by-id/{exceptionId}",
            post(allow(Project, occurrence).agents_read()),
        )
        .route(
            "/api/exception-stack-traces/{hash}",
            post(allow(Project, group).agents_read()),
        )
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct List {
    /// The beginning, when it is left out.
    #[serde(default)]
    pub from_date: DateTime<Utc>,
    pub to_date: DateTime<Utc>,
    #[serde(default)]
    pub order_by: String,
    #[serde(default)]
    pub search: String,
    /// `messages`, `issues`, or both when it is something else.
    #[serde(default)]
    pub search_type: String,
    #[serde(default)]
    pub include_archived: bool,
    pub pagination: Page,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Group {
    pub exception_hash: String,
    pub stack_trace: String,
    pub last_seen: String,
    pub first_seen: String,
    pub count: usize,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub hourly_trend: Option<Vec<Hour>>,
}

/// How often an issue occurred in one hour.
#[derive(Serialize)]
pub struct Hour {
    timestamp: String,
    count: u64,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Occurrence {
    id: String,
    project_id: String,
    trace_id: String,
    span_id: String,
    trace_type: String,
    exception_hash: String,
    stack_trace: String,
    recorded_at: String,
    /// `null` when it has none.
    attributes: Option<Value>,
    app_version: String,
    server_name: String,
    is_message: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    session_id: Option<String>,
}

#[derive(Serialize)]
struct GroupDetail {
    group: Group,
    pagination: Pagination,
    /// Of the newest occurrence on the page.
    #[serde(flatten)]
    context: Context,
    occurrences: Vec<Occurrence>,
}

#[derive(Serialize)]
struct OccurrenceDetail {
    exception: Occurrence,
    #[serde(flatten)]
    context: Context,
}

/// What surrounded an occurrence.
#[derive(Default, Serialize)]
#[serde(rename_all = "camelCase")]
struct Context {
    #[serde(skip_serializing_if = "Option::is_none")]
    session_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    related_entity: Option<Owner>,
    #[serde(skip_serializing_if = "Option::is_none")]
    session_recording: Option<Playback>,
}

fn groups(
    State(app): State<Arc<App>>,
    project: Project,
    Body(list): Body<List>,
) -> Result<Json<Paginated<Group>>> {
    let page = list.pagination.check()?;
    let db = app.view(None)?;
    let (mut groups, total) = {
        let _loading = monitoring::span("loading grouped exceptions");
        let _failing = monitoring::error_context("error loading exceptions");
        list.read(&db, &project.id, page.size(), page.offset())?
    };
    if !groups.is_empty() {
        let _loading = monitoring::span("loading hourly trends");
        let _failing = monitoring::error_context("error loading trends");
        add_trends(&db, &project.id, groups.iter_mut().collect())?;
    }
    Ok(Json(Paginated {
        data: groups,
        pagination: page.of(total),
    }))
}

impl List {
    /// The groups in the range from `offset` on, and how many there are.
    pub fn read(
        &self,
        db: &telemetry::Connection,
        project: &str,
        size: usize,
        offset: usize,
    ) -> Result<(Vec<Group>, usize)> {
        let (from, to) = (stamp(self.from_date), stamp(self.to_date));
        let is_message = match self.search_type.as_str() {
            "messages" => Some(true),
            "issues" => Some(false),
            _ => None,
        };
        let (order, direction) = match self.order_by.strip_suffix("_asc") {
            Some(order) => (order, "ASC"),
            None => (self.order_by.as_str(), "DESC"),
        };
        let column = match order {
            "last_seen" => "last_seen",
            "first_seen" => "first_seen",
            _ => "n",
        };
        let archived = self.include_archived;
        let total = db.query_row(
            &format!("SELECT COUNT(*) FROM (SELECT 1 {GROUPED})"),
            params![project, from, to, self.search, is_message, archived],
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
                    self.search,
                    is_message,
                    archived,
                    size,
                    offset
                ],
                |row| {
                    Ok(Group {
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
}

/// Adds the hours of the last day to `groups`.
pub fn add_trends(
    db: &telemetry::Connection,
    project: &str,
    mut groups: Vec<&mut Group>,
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

fn group(
    State(app): State<Arc<App>>,
    project: Project,
    Path(hash): Path<String>,
    Raw(body): Raw,
) -> Result<Json<GroupDetail>> {
    #[derive(Deserialize)]
    struct Request {
        pagination: Page,
    }
    // The dashboard links to an issue without saying which page of it.
    let page = json::<Request>(&body)
        .and_then(|request| request.pagination.check())
        .unwrap_or(Page::new(1, 20));
    let (group, occurrences) = {
        let db = app.view(None)?;
        let _loading = monitoring::span("loading exception by hash");
        let _failing = monitoring::error_context("error loading the group");
        let group = db
            .query_row(
                &format!(
                    "SELECT {STACK}, MAX(recorded_at), MIN(recorded_at), COUNT(*)
                    FROM exceptions_v2 WHERE project_id=? AND exception_hash=? GROUP BY exception_hash"
                ),
                params![project.id, hash],
                |row| {
                    Ok(Group {
                        exception_hash: hash.clone(),
                        stack_trace: row.get(0)?,
                        last_seen: display_date(row.get(1)?),
                        first_seen: display_date(row.get(2)?),
                        count: row.get(3)?,
                        hourly_trend: None,
                    })
                },
            )
            .optional()?
            .ok_or_else(|| err(404, "Exception not found"))?;
        let occurrences = db
            .prepare_cached("SELECT * FROM exceptions_v2 WHERE project_id=? AND exception_hash=? ORDER BY recorded_at DESC LIMIT ? OFFSET ?")?
            .query_map(
                params![project.id, hash, page.size(), page.offset()],
                Occurrence::read,
            )?
            .collect::<telemetry::Result<Vec<_>>>()?;
        (group, occurrences)
    };
    let newest = occurrences.first();
    Ok(Json(GroupDetail {
        context: newest
            .map(|newest| Context::of(&app, newest))
            .unwrap_or_default(),
        pagination: page.of(group.count),
        group,
        occurrences,
    }))
}

fn occurrence(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<Uuid>,
    Raw(body): Raw,
) -> Result<Json<OccurrenceDetail>> {
    // A client's id may repeat; the time says which of them is meant.
    let at = recorded_at(&body).map(stamp);
    let exception = {
        let db = app.view(None)?;
        let _loading = monitoring::span("loading exception by id");
        let _failing = monitoring::error_context("error loading the exception");
        db.query_row(
            "SELECT * FROM exceptions_v2 WHERE project_id=? AND id=? ORDER BY recorded_at=? DESC LIMIT 1",
            params![project.id, id.to_string(), at],
            Occurrence::read,
        )
        .optional()?
        .ok_or_else(|| err(404, "Exception not found"))?
    };
    Ok(Json(OccurrenceDetail {
        context: Context::of(&app, &exception),
        exception,
    }))
}

impl Occurrence {
    fn read(row: &telemetry::Row) -> telemetry::Result<Self> {
        let attributes: Value = row.get("attributes")?;
        Ok(Self {
            id: row.get("id")?,
            project_id: row.get("project_id")?,
            trace_id: row.get("trace_id")?,
            span_id: row.get("span_id")?,
            trace_type: row.get("trace_type")?,
            exception_hash: row.get("exception_hash")?,
            stack_trace: row.get("stack_trace")?,
            recorded_at: display_date(row.get("recorded_at")?),
            attributes: Some(attributes).filter(has_members),
            app_version: row.get("app_version")?,
            server_name: row.get("server_name")?,
            is_message: row.get("is_message")?,
            session_id: row.get("session_id")?,
        })
    }
}

impl Context {
    /// An occurrence is worth showing without the rest, so what fails to load is left out.
    fn of(app: &App, item: &Occurrence) -> Self {
        let related_entity = owner::find(
            app,
            &item.project_id,
            &item.trace_id,
            &item.span_id,
            &item.recorded_at,
        );
        Self {
            session_id: item.session_id.clone(),
            related_entity: related_entity.unwrap_or_else(|error| {
                monitoring::capture_error(
                    &format!("failed to find the related entity of exception {}", item.id),
                    &error.message(),
                );
                None
            }),
            session_recording: sessions::clip(app, &item.project_id, &item.id).unwrap_or_else(
                |error| {
                    monitoring::capture_error(
                        &format!("failed to load the recording of exception {}", item.id),
                        &error.message(),
                    );
                    None
                },
            ),
        }
    }
}
