//! Saved filters: named sets of filters of a page, which its project shares or one member keeps.

use std::{collections::BTreeMap, sync::Arc};

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{get, put},
};
use serde::{Deserialize, de::IgnoredAny};
use serde_json::{Value, json};

use super::chips;
use crate::{
    Connection,
    app::App,
    error::{Result, err, validation},
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::{Body, Query},
    },
    models::{project::Project, saved_filter::SavedFilter},
    monitoring,
    repositories::transactional::saved_filters::{self, NewFilter},
    time::now,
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

/// The filter, or a 404.
fn find(db: &Connection, project: &Project, user: &Identity, id: i64) -> Result<SavedFilter> {
    saved_filters::find(db, &project.id, user.id, id)?
        .ok_or_else(|| err(404, "Saved filter not found"))
}

/// `find` of a filter that is about to be changed.
fn find_writable(
    db: &Connection,
    project: &Project,
    user: &Identity,
    id: i64,
) -> Result<SavedFilter> {
    let filter = find(db, project, user, id)?;
    check_write(project, filter.owner_id)?;
    Ok(filter)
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
    let filters = saved_filters::list(&*app.read()?, &project.id, page, user.id)?;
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
    let others = saved_filters::names(&tx, &project.id, &input.page, owner, None)?;
    if others.len() >= MAX_PER_PAGE {
        return Err(validation(
            "A page can have at most 100 filters in this group",
        ));
    }
    refuse_taken(name, &others)?;
    let new = NewFilter {
        project: &project.id,
        owner,
        page: &input.page,
        name,
        query: &query,
        created_by: user.id,
    };
    let id = saved_filters::insert(&tx, &new, &now())?;
    let created = find(&tx, &project, &user, id)?;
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
    let old = find_writable(&tx, &project, &user, id)?;
    if input.visibility.is_some() {
        return Err(validation("Save a new filter to change visibility"));
    }
    let name = match &input.name {
        Some(name) => {
            let name = checked_name(name)?;
            refuse_taken(
                name,
                &saved_filters::names(&tx, &project.id, &old.page, old.owner_id, Some(id))?,
            )?;
            name
        }
        None => &old.name,
    };
    let query = match &input.query {
        Some(query) => canonical_query(&old.page, query)?,
        None => old.query.clone(),
    };
    saved_filters::update(&tx, &project.id, id, name, &query, &now())?;
    let updated = find(&tx, &project, &user, id)?;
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
    find_writable(&tx, &project, &user, id)?;
    saved_filters::delete(&tx, &project.id, id)?;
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
