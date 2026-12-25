//! Post-mortems: what a project's members write about an incident, with a log of who changed what.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::get,
};
use chrono::{DateTime, Utc};
use rusqlite::{OptionalExtension, ToSql, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use crate::{
    Connection, Row,
    app::App,
    error::{Error, Result, err, internal, validation},
    json::canonical,
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::{Body, Query, QueryPairs},
    },
    models::{
        page::{Page, Paginated},
        project::Project,
    },
    time::{date, display_date, now},
};

pub fn routes() -> Router<Arc<App>> {
    use Role::{Project, ProjectWriter};
    Router::new()
        .route(
            "/api/post-mortems",
            get(allow(Project, list).agents_read())
                .post(allow(ProjectWriter, create).agents_write()),
        )
        .route(
            "/api/post-mortems/{id}",
            get(allow(Project, show).agents_read())
                .put(allow(ProjectWriter, update).agents_write())
                .delete(allow(ProjectWriter, delete)),
        )
        .route(
            "/api/post-mortems/{id}/activity",
            get(allow(Project, activity).agents_read()),
        )
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct PostMortem {
    id: i64,
    organization_id: i64,
    project_id: String,
    incident_id: Option<i64>,
    title: String,
    /// Left out of lists.
    #[serde(skip_serializing_if = "Option::is_none")]
    content_md: Option<String>,
    tags: Vec<String>,
    created_by: Option<i64>,
    updated_by: Option<i64>,
    created_at: String,
    updated_at: String,
    #[serde(flatten)]
    authors: Option<Authors>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Authors {
    created_by_name: Option<String>,
    updated_by_name: Option<String>,
}

const FROM: &str = "FROM post_mortems m LEFT JOIN users u ON m.created_by=u.id
    LEFT JOIN users v ON m.updated_by=v.id";
const COLUMNS: &str = "m.id,m.organization_id,m.project_id,m.incident_id,m.title,m.tags,
    m.created_by,m.updated_by,m.created_at,m.updated_at,u.name AS creator,v.name AS editor";

fn missing() -> Error {
    err(404, "Post-mortem not found")
}

/// A stored list of texts.
fn texts(row: &Row, column: &str) -> rusqlite::Result<Vec<String>> {
    let stored: String = row.get(column)?;
    Ok(serde_json::from_str(&stored).unwrap_or_default())
}

impl PostMortem {
    fn read(row: &Row) -> rusqlite::Result<Self> {
        Ok(Self {
            id: row.get("id")?,
            organization_id: row.get("organization_id")?,
            project_id: row.get("project_id")?,
            incident_id: row.get("incident_id")?,
            title: row.get("title")?,
            content_md: None,
            tags: texts(row, "tags")?,
            created_by: row.get("created_by")?,
            updated_by: row.get("updated_by")?,
            created_at: display_date(row.get("created_at")?),
            updated_at: display_date(row.get("updated_at")?),
            authors: Some(Authors {
                created_by_name: row.get("creator")?,
                updated_by_name: row.get("editor")?,
            }),
        })
    }

    fn find(db: &Connection, project: &Project, id: i64) -> Result<Self> {
        db.query_row(
            &format!("SELECT {COLUMNS},m.content_md {FROM} WHERE m.project_id=? AND m.id=?"),
            params![project.id, id],
            |row| {
                Ok(Self {
                    content_md: Some(row.get("content_md")?),
                    ..Self::read(row)?
                })
            },
        )
        .optional()?
        .ok_or_else(missing)
    }
}

/// A pattern for text that contains `text`.
fn containing(text: &str) -> String {
    let escaped = text
        .replace('\\', "\\\\")
        .replace('%', "\\%")
        .replace('_', "\\_");
    format!("%{escaped}%")
}

/// The rows a list asks for, as a condition and its parameters.
fn filter(
    project: &Project,
    query: &Query,
    repeated: &QueryPairs,
) -> Result<(String, Vec<String>)> {
    let stored = |text: &str| canonical(&text).map_err(internal);
    let mut condition = String::from("m.project_id=?1");
    let mut parameters = vec![project.id.clone()];
    let search = query.text("search").trim().to_lowercase();
    if !search.is_empty() {
        parameters.push(containing(&search));
        parameters.push(containing(stored(&search)?.trim_matches('"')));
        condition += r" AND (lower(m.title) LIKE ?2 ESCAPE '\'
            OR lower(m.content_md) LIKE ?2 ESCAPE '\' OR lower(m.tags) LIKE ?3 ESCAPE '\')";
    }
    for tag in repeated.all("tag") {
        let tag = tag.trim().to_lowercase();
        if !tag.is_empty() {
            parameters.push(containing(&stored(&tag)?));
            let number = parameters.len();
            condition += &format!(r" AND m.tags LIKE ?{number} ESCAPE '\'");
        }
    }
    Ok((condition, parameters))
}

fn list(
    State(app): State<Arc<App>>,
    project: Project,
    query: Query,
    repeated: QueryPairs,
) -> Result<Json<Paginated<PostMortem>>> {
    let page = Page::from_query(query.text("page"), query.text("pageSize"));
    let (condition, parameters) = filter(&project, &query, &repeated)?;
    let parameters: Vec<&dyn ToSql> = parameters.iter().map(|p| p as _).collect();
    let db = app.read()?;
    let data = db
        .prepare(&format!(
            "SELECT {COLUMNS} {FROM} WHERE {condition} ORDER BY m.updated_at DESC,m.id DESC
            LIMIT {} OFFSET {}",
            page.size(),
            page.offset()
        ))?
        .query_map(parameters.as_slice(), PostMortem::read)?
        .collect::<rusqlite::Result<_>>()?;
    let total: i64 = db.query_row(
        &format!("SELECT count(*) FROM post_mortems m WHERE {condition}"),
        parameters.as_slice(),
        |row| row.get(0),
    )?;
    Ok(Json(Paginated {
        data,
        pagination: page.of(total as usize),
    }))
}

fn show(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
) -> Result<Json<PostMortem>> {
    PostMortem::find(&*app.read()?, &project, id).map(Json)
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Event {
    id: i64,
    post_mortem_id: i64,
    user_id: Option<i64>,
    action: String,
    changes: Vec<String>,
    created_at: String,
    user_name: Option<String>,
}

fn activity(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
) -> Result<Json<Value>> {
    let events = app
        .read()?
        .prepare(
            "SELECT e.id,e.user_id,e.action,e.changes,e.created_at,u.name FROM post_mortem_events e
            JOIN post_mortems m ON m.id=e.post_mortem_id LEFT JOIN users u ON u.id=e.user_id
            WHERE e.post_mortem_id=? AND m.project_id=?
            ORDER BY e.created_at DESC,e.id DESC LIMIT 200",
        )?
        .query_map(params![id, project.id], |row| {
            Ok(Event {
                id: row.get("id")?,
                post_mortem_id: id,
                user_id: row.get("user_id")?,
                action: row.get("action")?,
                changes: texts(row, "changes")?,
                created_at: display_date(row.get("created_at")?),
                user_name: row.get("name")?,
            })
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(Json(json!({"events": events})))
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Edit {
    title: String,
    content_md: String,
    tags: Vec<String>,
    incident_id: Option<i64>,
    /// The `updatedAt` of the document an update is based on.
    expected_updated_at: Option<DateTime<Utc>>,
}

impl Edit {
    /// Brings the document into the form it is stored in, or says what is wrong with it.
    fn check(&mut self) -> Result<()> {
        self.title = self.title.trim().to_owned();
        if self.title.is_empty() {
            return Err(validation("Title is required."));
        }
        if self.title.chars().count() > 200 {
            return Err(validation("Title must be 200 characters or fewer."));
        }
        if self.content_md.len() > 200_000 {
            return Err(validation("Content must be 200KB or smaller."));
        }
        let mut tags = vec![];
        for tag in &self.tags {
            let tag = tag.trim().to_lowercase().replace(['"', '\\', ','], "");
            if tag.chars().count() > 50 {
                return Err(validation("Tags must be 50 characters or fewer."));
            }
            if !tag.is_empty() && !tags.contains(&tag) {
                tags.push(tag);
            }
        }
        if tags.len() > 20 {
            return Err(validation("A post-mortem can have at most 20 tags."));
        }
        self.tags = tags;
        Ok(())
    }

    fn stored_tags(&self) -> Result<String> {
        canonical(&self.tags).map_err(internal)
    }

    /// What of `old` this changes, as the activity log names it.
    fn changes(&self, old: &PostMortem) -> Vec<&'static str> {
        [
            ("title", self.title != old.title),
            ("content", Some(&self.content_md) != old.content_md.as_ref()),
            ("tags", self.tags != old.tags),
            ("incident link", self.incident_id != old.incident_id),
        ]
        .into_iter()
        .filter_map(|(name, changed)| changed.then_some(name))
        .collect()
    }
}

/// Refuses an incident that is not the project's or its organization's, or has a post-mortem other
/// than `own`.
fn check_incident(
    db: &Connection,
    project: &Project,
    incident: i64,
    own: Option<i64>,
) -> Result<()> {
    let owner: Option<String> = db
        .query_row(
            "SELECT i.project_id FROM check_incidents i
            LEFT JOIN synthetic_checks c ON c.id=i.check_id LEFT JOIN projects p ON p.id=c.project_id
            LEFT JOIN status_pages s ON s.id=i.status_page_id
            WHERE i.id=? AND (p.organization_id=? OR s.organization_id=?)",
            params![incident, project.org, project.org],
            |row| row.get(0),
        )
        .optional()?
        .ok_or_else(|| validation("The linked incident does not belong to this organization."))?;
    if owner.is_some_and(|owner| owner != project.id) {
        return Err(validation(
            "The linked incident belongs to a different project.",
        ));
    }
    let taken = db
        .prepare("SELECT 1 FROM post_mortems WHERE incident_id=? AND id<>?")?
        .exists([incident, own.unwrap_or(-1)])?;
    if taken {
        return Err(validation("This incident already has a post-mortem."));
    }
    Ok(())
}

fn record(
    db: &Connection,
    id: i64,
    user: i64,
    action: &str,
    changes: &[&str],
    at: &str,
) -> Result<()> {
    let changes = canonical(&changes).map_err(internal)?;
    db.execute(
        "INSERT INTO post_mortem_events(post_mortem_id,user_id,action,changes,created_at)
        VALUES(?,?,?,?,?)",
        params![id, user, action, changes, at],
    )?;
    Ok(())
}

fn create(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    Body(mut edit): Body<Edit>,
) -> Result<(StatusCode, Json<PostMortem>)> {
    edit.check()?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    if let Some(incident) = edit.incident_id {
        check_incident(&tx, &project, incident, None)?;
    }
    let at = now();
    let id = tx.query_row(
        "INSERT INTO post_mortems(organization_id,project_id,title,content_md,tags,incident_id,
            created_by,updated_by,created_at,updated_at)
        VALUES(?,?,?,?,?,?,?,?,?,?) RETURNING id",
        params![
            project.org,
            project.id,
            edit.title,
            edit.content_md,
            edit.stored_tags()?,
            edit.incident_id,
            user.id,
            user.id,
            at,
            at
        ],
        |row| row.get(0),
    )?;
    record(&tx, id, user.id, "created", &[], &at)?;
    let created = PostMortem {
        authors: None,
        ..PostMortem::find(&tx, &project, id)?
    };
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(created)))
}

fn update(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    Path(id): Path<i64>,
    Body(mut edit): Body<Edit>,
) -> Result<Json<PostMortem>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    // Takes the row's lock, so that of two updates at once the second sees the first.
    tx.execute(
        "UPDATE post_mortems SET id=id WHERE id=? AND project_id=?",
        params![id, project.id],
    )?;
    let old = PostMortem::find(&tx, &project, id)?;
    if let Some(expected) = edit.expected_updated_at
        && expected != date(&old.updated_at)?
    {
        return Err(err(
            409,
            "The post-mortem was changed since it was read. Read it again and reapply the change.",
        ));
    }
    edit.check()?;
    if let Some(incident) = edit.incident_id {
        check_incident(&tx, &project, incident, Some(id))?;
    }
    let changes = edit.changes(&old);
    if changes.is_empty() {
        return Ok(Json(old));
    }
    let at = now();
    tx.execute(
        "UPDATE post_mortems SET title=?,content_md=?,tags=?,incident_id=?,updated_by=?,updated_at=?
        WHERE id=? AND project_id=?",
        params![
            edit.title,
            edit.content_md,
            edit.stored_tags()?,
            edit.incident_id,
            user.id,
            at,
            id,
            project.id
        ],
    )?;
    record(&tx, id, user.id, "updated", &changes, &at)?;
    let updated = PostMortem::find(&tx, &project, id)?;
    tx.commit()?;
    Ok(Json(updated))
}

fn delete(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
) -> Result<Json<Value>> {
    let deleted = app.db()?.execute(
        "DELETE FROM post_mortems WHERE project_id=? AND id=?",
        params![project.id, id],
    )?;
    if deleted == 0 {
        return Err(missing());
    }
    Ok(Json(json!({"deleted": true})))
}
