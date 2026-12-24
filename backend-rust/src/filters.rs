//! Saved filters: named searches of the logs and spans pages, shared by a project's members.

use std::{collections::BTreeMap, sync::Arc};

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{get, put},
};
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use crate::{
    Connection, Row,
    account::Project,
    app::App,
    auth::Identity,
    display_date,
    error::{Result, err, validation},
    http::{
        endpoint::{Role, allow},
        extract::{Body, Query},
    },
    monitoring, now,
};

const MAX_PER_PAGE: usize = 100;
const MAX_QUERY: usize = 8192;

pub fn routes() -> Router<Arc<App>> {
    use Role::{Project, ProjectWriter};
    Router::new()
        .route(
            "/api/saved-filters",
            get(allow(Project, list)).post(allow(ProjectWriter, create)),
        )
        .route(
            "/api/saved-filters/{id}",
            put(allow(ProjectWriter, update)).delete(allow(ProjectWriter, delete)),
        )
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct SavedFilter {
    id: i64,
    project_id: String,
    page: String,
    name: String,
    query: String,
    created_by: Option<i64>,
    created_at: String,
    updated_at: String,
}

impl SavedFilter {
    fn read(row: &Row) -> rusqlite::Result<Self> {
        Ok(Self {
            id: row.get("id")?,
            project_id: row.get("project_id")?,
            page: row.get("page")?,
            name: row.get("name")?,
            query: row.get("query")?,
            created_by: row.get("created_by")?,
            created_at: display_date(row.get("created_at")?),
            updated_at: display_date(row.get("updated_at")?),
        })
    }

    fn find(db: &Connection, project: &Project, id: i64) -> Result<Self> {
        db.query_row(
            "SELECT * FROM saved_filters WHERE project_id=? AND id=?",
            params![project.id, id],
            Self::read,
        )
        .optional()?
        .ok_or_else(|| err(404, "Saved filter not found"))
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Listed {
    #[serde(flatten)]
    filter: SavedFilter,
    created_by_name: Option<String>,
}

fn list(State(app): State<Arc<App>>, project: Project, query: Query) -> Result<Json<Value>> {
    let page = query.text("page");
    if !has_filters(page) {
        return Err(err(400, "page must be logs or spans"));
    }
    let _failing = monitoring::error_context("failed to list saved filters");
    let filters = app
        .read()?
        .prepare(
            "SELECT f.*,u.name AS creator FROM saved_filters f LEFT JOIN users u ON u.id=f.created_by
            WHERE project_id=? AND page=? ORDER BY f.name,f.id",
        )?
        .query_map([&project.id, page], |row| {
            Ok(Listed {
                filter: SavedFilter::read(row)?,
                created_by_name: row.get("creator")?,
            })
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(Json(json!({"data": filters})))
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Create {
    page: String,
    name: String,
    query: String,
}

fn create(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    Body(input): Body<Create>,
) -> Result<(StatusCode, Json<SavedFilter>)> {
    if !has_filters(&input.page) {
        return Err(validation("page must be logs or spans"));
    }
    let name = checked_name(&input.name)?;
    let query = canonical_query(&input.page, &input.query)?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let others = names(&tx, &project, &input.page, None)?;
    if others.len() >= MAX_PER_PAGE {
        return Err(validation(
            "A project can have at most 100 saved filters per page",
        ));
    }
    refuse_taken(name, &others)?;
    let at = now();
    tx.execute(
        "INSERT INTO saved_filters(project_id,page,name,query,created_by,created_at,updated_at)
        VALUES (?,?,?,?,?,?,?)",
        params![project.id, input.page, name, query, user.id, at, at],
    )?;
    let created = SavedFilter::find(&tx, &project, tx.last_insert_rowid())?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(created)))
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Update {
    name: Option<String>,
    query: Option<String>,
}

fn update(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
    Body(input): Body<Update>,
) -> Result<Json<SavedFilter>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let old = SavedFilter::find(&tx, &project, id)?;
    let name = match &input.name {
        Some(name) => {
            let name = checked_name(name)?;
            refuse_taken(name, &names(&tx, &project, &old.page, Some(id))?)?;
            name
        }
        None => &old.name,
    };
    let query = match &input.query {
        Some(query) => canonical_query(&old.page, query)?,
        None => old.query.clone(),
    };
    tx.execute(
        "UPDATE saved_filters SET name=?,query=?,updated_at=? WHERE project_id=? AND id=?",
        params![name, query, now(), project.id, id],
    )?;
    let updated = SavedFilter::find(&tx, &project, id)?;
    tx.commit()?;
    Ok(Json(updated))
}

fn delete(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
) -> Result<Json<Value>> {
    let deleted = app.db()?.execute(
        "DELETE FROM saved_filters WHERE project_id=? AND id=?",
        params![project.id, id],
    )?;
    if deleted == 0 {
        return Err(err(404, "Saved filter not found"));
    }
    Ok(Json(json!({})))
}

fn has_filters(page: &str) -> bool {
    matches!(page, "logs" | "spans")
}

fn checked_name(name: &str) -> Result<&str> {
    let name = name.trim();
    if name.is_empty() {
        return Err(validation("Name is required"));
    }
    if name.chars().count() > 100 {
        return Err(validation("Name must be at most 100 characters"));
    }
    Ok(name)
}

/// The names in use on `page`, other than that of the filter `except`.
fn names(
    db: &Connection,
    project: &Project,
    page: &str,
    except: Option<i64>,
) -> Result<Vec<String>> {
    let names = db
        .prepare("SELECT name FROM saved_filters WHERE project_id=? AND page=? AND id<>?")?
        .query_map(params![project.id, page, except.unwrap_or(0)], |row| {
            row.get(0)
        })?
        .collect::<rusqlite::Result<_>>()?;
    Ok(names)
}

fn refuse_taken(name: &str, others: &[String]) -> Result<()> {
    let taken = same_name(name);
    if others.iter().any(|other| taken.is_match(other)) {
        return Err(validation("A saved filter with this name already exists"));
    }
    Ok(())
}

/// Matches `name` in any case.
pub fn same_name(name: &str) -> regex::Regex {
    let pattern = format!(r"\A(?i:{})\z", regex::escape(name));
    regex::Regex::new(&pattern).expect("an escaped name")
}

/// What of a page's query string is worth keeping, in one order.
fn canonical_query(page: &str, query: &str) -> Result<String> {
    let query = query.trim().trim_start_matches('?');
    if query.contains(';')
        || query.match_indices('%').any(|(i, _)| {
            !query
                .as_bytes()
                .get(i + 1..i + 3)
                .is_some_and(|v| v.iter().all(u8::is_ascii_hexdigit))
        })
    {
        return Err(validation("Query is not a valid URL query string"));
    }
    let mut keys = BTreeMap::<_, Vec<_>>::new();
    for (key, value) in url::form_urlencoded::parse(query.as_bytes()) {
        let allowed = match key.as_ref() {
            "preset" | "from" | "to" | "service" | "attr" | "chart" | "chartView" | "chartAgg" => {
                true
            }
            "search" | "searchType" | "minSeverity" | "traceId" | "spanId" | "scopeName"
            | "body" => page == "logs",
            "name" | "kind" | "status" | "minMs" | "maxMs" | "trace" => page == "spans",
            _ => false,
        };
        if allowed && !value.is_empty() {
            keys.entry(key).or_default().push(value)
        }
    }
    if keys.is_empty() {
        return Err(validation(
            "There is nothing to save: add a filter, a search or a chart first",
        ));
    }
    let mut out = url::form_urlencoded::Serializer::new(String::new());
    for (key, values) in keys {
        for v in values {
            out.append_pair(&key, &v);
        }
    }
    let encoded = out.finish().replace('*', "%2A").replace("%7E", "~");
    if encoded.len() > MAX_QUERY {
        return Err(validation(
            "These filters are too long to save (at most 8 KB)",
        ));
    }
    Ok(encoded)
}
