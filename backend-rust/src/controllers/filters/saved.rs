//! Saved filters: named sets of filters of a page, which its project shares or one member keeps.

use std::{collections::BTreeMap, sync::Arc};

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{get, put},
};
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize, de::IgnoredAny};
use serde_json::{Value, json};

use super::chips;
use crate::{
    Connection, Row,
    app::App,
    controllers::account::Project,
    error::{Result, err, validation},
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::{Body, Query},
    },
    monitoring,
    time::{display_date, now},
};

const MAX_PER_PAGE: usize = 100;
const MAX_QUERY: usize = 8192;

const UNKNOWN_PAGE: &str = "Unsupported saved filter page";

pub fn routes() -> Router<Arc<App>> {
    use Role::Project;
    Router::new()
        .route(
            "/api/saved-filters",
            get(allow(Project, list)).post(allow(Project, create)),
        )
        .route(
            "/api/saved-filters/{id}",
            put(allow(Project, update)).delete(allow(Project, delete)),
        )
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct SavedFilter {
    id: i64,
    project_id: String,
    /// Who keeps it for themselves, or nobody when the project shares it.
    owner_id: Option<i64>,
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
            owner_id: row.get("owner_id")?,
            page: row.get("page")?,
            name: row.get("name")?,
            query: row.get("query")?,
            created_by: row.get("created_by")?,
            created_at: display_date(row.get("created_at")?),
            updated_at: display_date(row.get("updated_at")?),
        })
    }

    /// A filter `user` sees: to anyone else one that is kept private does not exist.
    fn find(db: &Connection, project: &Project, user: &Identity, id: i64) -> Result<Self> {
        db.query_row(
            "SELECT * FROM saved_filters
            WHERE project_id=? AND id=? AND (owner_id IS NULL OR owner_id=?)",
            params![project.id, id, user.id],
            Self::read,
        )
        .optional()?
        .ok_or_else(|| err(404, "Saved filter not found"))
    }

    /// `find` of a filter that is about to be changed.
    fn find_writable(db: &Connection, project: &Project, user: &Identity, id: i64) -> Result<Self> {
        let filter = Self::find(db, project, user, id)?;
        check_write(project, filter.owner_id)?;
        Ok(filter)
    }
}

/// Anyone may keep filters for themselves, whatever they may change in the project.
fn check_write(project: &Project, owner: Option<i64>) -> Result<()> {
    if owner.is_none() && project.readonly {
        return Err(err(
            403,
            "Project write access is required for shared filters",
        ));
    }
    Ok(())
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Listed {
    #[serde(flatten)]
    filter: SavedFilter,
    created_by_name: Option<String>,
}

fn list(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    query: Query,
) -> Result<Json<Value>> {
    let page = query.text("page");
    if !has_filters(page) {
        return Err(err(400, UNKNOWN_PAGE));
    }
    let _loading = monitoring::span("listing saved filters");
    let filters = app
        .read()?
        .prepare(
            "SELECT f.*,u.name AS creator FROM saved_filters f LEFT JOIN users u ON u.id=f.created_by
            WHERE project_id=? AND page=? AND (owner_id IS NULL OR owner_id=?) ORDER BY f.name,f.id",
        )?
        .query_map(params![project.id, page, user.id], |row| {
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
    /// `personal` or `shared`, which clients that know no other leave out.
    visibility: String,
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
        return Err(validation(UNKNOWN_PAGE));
    }
    let owner = match input.visibility.as_str() {
        "personal" => Some(user.id),
        "" | "shared" => None,
        _ => return Err(validation("Visibility must be personal or shared")),
    };
    check_write(&project, owner)?;
    let name = checked_name(&input.name)?;
    let query = canonical_query(&input.page, &input.query)?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let others = names(&tx, &project, &input.page, owner, None)?;
    if others.len() >= MAX_PER_PAGE {
        return Err(validation(
            "A page can have at most 100 filters in this group",
        ));
    }
    refuse_taken(name, &others)?;
    let at = now();
    tx.execute(
        "INSERT INTO saved_filters(project_id,owner_id,page,name,query,created_by,created_at,updated_at)
        VALUES (?,?,?,?,?,?,?,?)",
        params![project.id, owner, input.page, name, query, user.id, at, at],
    )?;
    let created = SavedFilter::find(&tx, &project, &user, tx.last_insert_rowid())?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(created)))
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Update {
    visibility: Option<IgnoredAny>,
    name: Option<String>,
    query: Option<String>,
}

fn update(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    Path(id): Path<i64>,
    Body(input): Body<Update>,
) -> Result<Json<SavedFilter>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let old = SavedFilter::find_writable(&tx, &project, &user, id)?;
    if input.visibility.is_some() {
        return Err(validation("Save a new filter to change visibility"));
    }
    let name = match &input.name {
        Some(name) => {
            let name = checked_name(name)?;
            refuse_taken(
                name,
                &names(&tx, &project, &old.page, old.owner_id, Some(id))?,
            )?;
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
    let updated = SavedFilter::find(&tx, &project, &user, id)?;
    tx.commit()?;
    Ok(Json(updated))
}

fn delete(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    Path(id): Path<i64>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    SavedFilter::find_writable(&tx, &project, &user, id)?;
    tx.execute(
        "DELETE FROM saved_filters WHERE project_id=? AND id=?",
        params![project.id, id],
    )?;
    tx.commit()?;
    Ok(Json(json!({})))
}

fn has_filters(page: &str) -> bool {
    matches!(page, "logs" | "spans") || chips::fields(page).is_some()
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

/// The names in use on `page` among those of `owner` or the shared ones, other than that of the
/// filter `except`.
fn names(
    db: &Connection,
    project: &Project,
    page: &str,
    owner: Option<i64>,
    except: Option<i64>,
) -> Result<Vec<String>> {
    // No user has the number 0, which stands for the shared ones.
    let names = db
        .prepare(
            "SELECT name FROM saved_filters
            WHERE project_id=? AND page=? AND coalesce(owner_id,0)=? AND id<>?",
        )?
        .query_map(
            params![project.id, page, owner.unwrap_or(0), except.unwrap_or(0)],
            |row| row.get(0),
        )?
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
    let mut kept = BTreeMap::<_, Vec<_>>::new();
    for (key, value) in url::form_urlencoded::parse(query.as_bytes()) {
        if keeps(page, &key) && !value.is_empty() {
            kept.entry(key).or_default().push(value)
        }
    }
    if let Some(chips) = kept.get_mut("chip") {
        chips::check(page, chips)?;
    }
    // An order is one of filters.
    if kept.keys().all(|key| key == "filterOrder") {
        return Err(validation(
            "There is nothing to save: add a filter, a search or a chart first",
        ));
    }
    let mut out = url::form_urlencoded::Serializer::new(String::new());
    for (key, values) in kept {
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

/// Whether `key` is one of the parameters that make up the filters of `page`. The project is not:
/// a filter never leads to another one.
fn keeps(page: &str, key: &str) -> bool {
    let on_both = matches!(
        key,
        "preset"
            | "from"
            | "to"
            | "service"
            | "serviceOp"
            | "traceIdOp"
            | "field"
            | "attr"
            | "filterOrder"
            | "chart"
            | "chartView"
            | "chartAgg"
    );
    match page {
        "logs" => {
            on_both
                || matches!(
                    key,
                    "search"
                        | "searchType"
                        | "minSeverity"
                        | "traceId"
                        | "spanId"
                        | "spanIdOp"
                        | "scopeName"
                        | "scopeOp"
                        | "body"
                        | "bodyOp"
                )
        }
        "spans" => {
            on_both
                || matches!(
                    key,
                    "name"
                        | "kind"
                        | "kindOp"
                        | "status"
                        | "statusOp"
                        | "minMs"
                        | "maxMs"
                        | "trace"
                )
        }
        _ => key == "chip",
    }
}
