//! Teams: who works together, and which projects are theirs.

use std::{collections::BTreeSet, sync::Arc};

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{get, put},
};
use serde::Deserialize;
use serde_json::{Value, json};
use uuid::Uuid;

use crate::{
    Connection,
    app::App,
    error::{Result, err, validation},
    middleware::{
        endpoint::{Role, allow},
        extract::Body,
    },
    models::team::Team,
    oncall::{self, Named, is_member},
    repositories::transactional::{oncall_schedules, organizations, teams},
    time::now,
};

pub fn routes() -> Router<Arc<App>> {
    use Role::{Admin, Member};
    Router::new()
        .route(
            "/api/organizations/{organizationId}/teams",
            get(allow(Member, list).agents_read()).post(allow(Admin, create).agents_write()),
        )
        .route(
            "/api/organizations/{organizationId}/teams/{teamId}",
            put(allow(Admin, update).agents_write()).delete(allow(Admin, delete).agents_write()),
        )
        .route(
            "/api/organizations/{organizationId}/teams/{teamId}/members",
            put(allow(Admin, replace_members).agents_write()),
        )
        .route(
            "/api/organizations/{organizationId}/teams/{teamId}/projects",
            put(allow(Admin, replace_projects).agents_write()),
        )
}

fn find(db: &Connection, org: i64, id: i64) -> Result<Team> {
    teams::find(db, org, id)?.ok_or_else(|| err(404, "Team not found"))
}

fn list(State(app): State<Arc<App>>, Path(org): Path<i64>) -> Result<Json<Value>> {
    let db = app.read()?;
    let teams = teams::list(&db, org)?;
    Ok(Json(json!({"teams": teams})))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Edit {
    #[serde(default)]
    name: String,
    #[serde(default)]
    description: String,
    /// Left alone when missing.
    member_user_ids: Option<Vec<i64>>,
    project_ids: Option<Vec<Uuid>>,
}

fn check_members(db: &Connection, org: i64, users: &[i64]) -> Result<()> {
    let mut seen = BTreeSet::new();
    for user in users {
        if !is_member(db, org, *user)? {
            return Err(validation(
                "Every team member must be a member of the organization.",
            ));
        }
        if !seen.insert(user) {
            return Err(validation("The same member is listed twice."));
        }
    }
    Ok(())
}

fn check_projects(db: &Connection, org: i64, team: Option<i64>, projects: &[Uuid]) -> Result<()> {
    let mut seen = BTreeSet::new();
    for project in projects {
        if !seen.insert(project) {
            return Err(validation("The same project is listed twice."));
        }
        let found = teams::project(db, org, *project)?;
        let Some((name, owner)) = found else {
            return Err(validation(
                "Every project must belong to this organization.",
            ));
        };
        if owner.is_some() && owner != team {
            return Err(validation(&format!(
                "The project {name:?} is already owned by another team."
            )));
        }
    }
    Ok(())
}

impl Edit {
    fn check(&self, db: &Connection, org: i64, team: Option<i64>) -> Result<()> {
        Named::Team.check(db, org, team, &self.name)?;
        check_members(db, org, self.member_user_ids.as_deref().unwrap_or_default())?;
        check_projects(
            db,
            org,
            team,
            self.project_ids.as_deref().unwrap_or_default(),
        )
    }

    fn assign(&self, db: &Connection, team: i64) -> Result<()> {
        if let Some(users) = &self.member_user_ids {
            teams::set_members(db, team, users)?;
        }
        if let Some(projects) = &self.project_ids {
            teams::set_projects(db, team, projects)?;
        }
        Ok(())
    }
}

fn create(
    State(app): State<Arc<App>>,
    Path(org): Path<i64>,
    Body(input): Body<Edit>,
) -> Result<(StatusCode, Json<Team>)> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    organizations::lock(&tx, org)?;
    input.check(&tx, org, None)?;
    let id = teams::insert(&tx, org, &input.name, &input.description, &now())?;
    input.assign(&tx, id)?;
    let team = find(&tx, org, id)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(team)))
}

fn update(
    State(app): State<Arc<App>>,
    Path((org, id)): Path<(i64, i64)>,
    Body(input): Body<Edit>,
) -> Result<Json<Team>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    organizations::lock(&tx, org)?;
    find(&tx, org, id)?;
    input.check(&tx, org, Some(id))?;
    teams::update(&tx, id, &input.name, &input.description, &now())?;
    input.assign(&tx, id)?;
    let team = find(&tx, org, id)?;
    tx.commit()?;
    Ok(Json(team))
}

fn delete(State(app): State<Arc<App>>, Path((org, id)): Path<(i64, i64)>) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    organizations::lock(&tx, org)?;
    find(&tx, org, id)?;
    oncall::check_unused(&tx, org, "team", &[id], "This team is used by")?;
    let schedules = oncall_schedules::ids_of_team(&tx, org, id)?;
    oncall::check_unused(
        &tx,
        org,
        "schedule",
        &schedules,
        "Deleting this team would delete schedules used by",
    )?;
    teams::delete(&tx, id)?;
    tx.commit()?;
    Ok(Json(json!({"message": "Team deleted"})))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Members {
    #[serde(default)]
    user_ids: Vec<i64>,
}

fn replace_members(
    State(app): State<Arc<App>>,
    Path((org, id)): Path<(i64, i64)>,
    Body(input): Body<Members>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    organizations::lock(&tx, org)?;
    find(&tx, org, id)?;
    check_members(&tx, org, &input.user_ids)?;
    teams::set_members(&tx, id, &input.user_ids)?;
    tx.commit()?;
    Ok(Json(json!({"message": "Members updated"})))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Projects {
    #[serde(default)]
    project_ids: Vec<Uuid>,
}

fn replace_projects(
    State(app): State<Arc<App>>,
    Path((org, id)): Path<(i64, i64)>,
    Body(input): Body<Projects>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    organizations::lock(&tx, org)?;
    find(&tx, org, id)?;
    check_projects(&tx, org, Some(id), &input.project_ids)?;
    teams::set_projects(&tx, id, &input.project_ids)?;
    tx.commit()?;
    Ok(Json(json!({"message": "Projects updated"})))
}
