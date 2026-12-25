//! Post-mortems: what a project's members write about an incident, with a log of who changed what.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::get,
};
use chrono::{DateTime, Utc};
use serde::Deserialize;
use serde_json::{Value, json};

use crate::{
    Connection,
    app::App,
    error::{Error, Result, err, validation},
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::{Body, Query, QueryPairs},
    },
    models::{
        page::{Page, Paginated},
        post_mortem::{PostMortem, PostMortemFilter},
        project::Project,
    },
    repositories::transactional::{
        check_incidents,
        post_mortems::{self, Content},
    },
    time::{date, now},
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

fn missing() -> Error {
    err(404, "Post-mortem not found")
}

fn find(db: &Connection, project: &Project, id: i64) -> Result<PostMortem> {
    post_mortems::find(db, &project.id, id)?.ok_or_else(missing)
}

fn list(
    State(app): State<Arc<App>>,
    project: Project,
    query: Query,
    repeated: QueryPairs,
) -> Result<Json<Paginated<PostMortem>>> {
    let page = Page::from_query(query.text("page"), query.text("pageSize"));
    let filter = PostMortemFilter {
        search: query.text("search"),
        tags: repeated.all("tag").collect(),
    };
    let (data, total) = post_mortems::list(&*app.read()?, &project.id, &filter, page)?;
    Ok(Json(Paginated {
        data,
        pagination: page.of(total),
    }))
}

fn show(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
) -> Result<Json<PostMortem>> {
    find(&*app.read()?, &project, id).map(Json)
}

fn activity(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
) -> Result<Json<Value>> {
    let events = post_mortems::events(&*app.read()?, &project.id, id)?;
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

    fn content(&self) -> Content<'_> {
        Content {
            title: &self.title,
            content_md: &self.content_md,
            tags: &self.tags,
            incident_id: self.incident_id,
        }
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
    let owner = check_incidents::project(db, project.org, incident)?
        .ok_or_else(|| validation("The linked incident does not belong to this organization."))?;
    if owner.is_some_and(|owner| owner != project.id) {
        return Err(validation(
            "The linked incident belongs to a different project.",
        ));
    }
    check_incidents::lock(db, incident)?;
    if post_mortems::incident_taken(db, incident, own)? {
        return Err(validation("This incident already has a post-mortem."));
    }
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
    let owner = (project.org, project.id.as_str());
    let id = post_mortems::insert(&tx, owner, &edit.content(), user.id, &at)?;
    post_mortems::record(&tx, id, user.id, "created", &[], &at)?;
    let created = PostMortem {
        authors: None,
        ..find(&tx, &project, id)?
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
    post_mortems::lock(&tx, &project.id, id)?;
    let old = find(&tx, &project, id)?;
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
    post_mortems::update(&tx, &project.id, id, &edit.content(), user.id, &at)?;
    post_mortems::record(&tx, id, user.id, "updated", &changes, &at)?;
    let updated = find(&tx, &project, id)?;
    tx.commit()?;
    Ok(Json(updated))
}

fn delete(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
) -> Result<Json<Value>> {
    let deleted = post_mortems::delete(&*app.db()?, &project.id, id)?;
    if !deleted {
        return Err(missing());
    }
    Ok(Json(json!({"deleted": true})))
}
